package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.chat.BrowserAuthorizationModel.ApprovalState
import ai.okou.android.completeOnExit
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserCardRefreshTest {
    private class Cards(
        private val scope: TestScope,
        state: BrowserUserActionState = BrowserUserActionState.PENDING,
    ) : BrowserAuthorizationService, BrowserUserActionService {
        val target = BrowserAuthorizationTarget("token", BROWSER_TEST_THREAD, "Continue")
        val continuation = FakeBrowserContinuation()
        val request = browserInputRequest
        private val input =
            browserInputResponse(
                browserInputField(
                    "password",
                    BrowserUserActionFieldKind.PASSWORD,
                    BrowserUserActionInputType.PASSWORD,
                ),
                state = state,
            )
        private val authorizationTimes = mutableListOf<Long>()
        private val inputTimes = mutableListOf<Long>()
        val authorizationFailures = mutableListOf<ApiFailure>()
        val inputFailures = mutableListOf<ApiFailure>()
        var beforeRead: suspend (Int) -> Unit = {}
        var beforeCommand: suspend () -> Unit = {}

        val authorization =
            BrowserAuthorizationModel(this, continuation, {}, ::authorizationFailed, scope)
        val actions = BrowserUserActionModel(this, continuation, {}, ::inputFailed, scope)

        val approval
            get() = authorization.currentEntry(target)

        val entry
            get() = checkNotNull(actions.currentEntry(request))

        private fun authorizationFailed(error: ApiFailure) {
            assertNull(approval.browserId)
            assertEquals(ApprovalState.Unavailable, approval.approval)
            authorizationFailures += error
        }

        private fun inputFailed(error: ApiFailure) {
            assertNull(entry.action)
            assertNull(entry.editor)
            inputFailures += error
        }

        override suspend fun browserRequest(token: String): BrowserAuthorizationSnapshot {
            authorizationTimes += scope.testScheduler.currentTime
            beforeRead(authorizationTimes.size)
            return BrowserAuthorizationSnapshot(
                "id",
                BROWSER_TEST_THREAD,
                "2026-12-08T01:00:00Z",
                null,
                false,
            )
        }

        override suspend fun read(request: BrowserUserActionRequest): BrowserUserAction {
            inputTimes += scope.testScheduler.currentTime
            beforeRead(inputTimes.size)
            return input
        }

        override suspend fun allowBrowser(token: String) = beforeCommand()

        override suspend fun preflight(request: BrowserUserActionRequest): BrowserUserAction {
            beforeCommand()
            return input
        }

        override suspend fun apply(
            request: BrowserUserActionRequest,
            body: BrowserUserActionApplyPayload,
        ): BrowserUserAction = error("Unexpected apply")

        override suspend fun cancel(request: BrowserUserActionRequest): BrowserUserAction =
            error("Unexpected cancellation")

        override suspend fun inspectFiles(
            uris: List<Uri>,
            multiple: Boolean,
        ): List<PickedBrowserFile> = error("Unexpected file selection")

        override suspend fun uploadFiles(
            request: BrowserUserActionRequest,
            key: String,
            selection: List<PickedBrowserFile>,
        ): Unit = error("Unexpected upload")

        fun activate() {
            authorization.activate(target)
            actions.activate(request)
            scope.runCurrent()
        }

        fun deactivate() {
            authorization.deactivate(target)
            actions.deactivate(request)
            scope.runCurrent()
        }

        fun resync() {
            val changes = ChatChanges(resync = true)
            authorization.onChatChanges(changes)
            actions.onChatChanges(changes)
            scope.runCurrent()
        }

        fun assertReads(vararg times: Long) {
            assertEquals("Authorization", times.toList(), authorizationTimes)
            assertEquals("Input", times.toList(), inputTimes)
        }

        fun assertReady() {
            assertEquals(BrowserAuthorizationModel.Entry(ApprovalState.Ready, "id"), approval)
            assertTrue(entry.canStart)
        }

        fun openEditor(): BrowserTextEditor {
            assertTrue(actions.open(request))
            scope.runCurrent()
            val text = checkNotNull(entry.editor).textInputs.getValue("password")
            actions.edit(request, "password", BrowserFieldEdit.Text("draft"))
            assertEquals("draft", text.input.text.toString())
            return text
        }
    }

    @Test
    fun retryAbsorbsRefreshRequestedDuringBackoff() = runTest {
        val cards = Cards(this)
        cards.beforeRead = { if (it == 1) throw ApiFailure.Network(IOException("offline")) }
        cards.activate()
        advanceTimeBy(1_000)
        cards.resync()
        advanceUntilIdle()
        cards.assertReads(0, 3_000)
        cards.assertReady()
    }

    @Test
    fun persistentRateLimitHonorsRetryAfterWithoutStartingAnotherBudget() = runTest {
        val cards = Cards(this)
        cards.beforeRead = { throw httpError(429, retryAfter = 9) }
        cards.activate()
        advanceTimeBy(1_000)
        cards.resync()
        advanceUntilIdle()
        cards.assertReads(0, 9_000, 18_000)
        assertEquals(ApprovalState.ReadFailed, cards.approval.approval)
        assertEquals(BrowserActionProblem.ReadFailed, cards.entry.problem)
        assertNull(cards.entry.operation)
    }

    @Test
    fun burstAfterTheRetryStartsTriggersOneMoreRead() = runTest {
        val cards = Cards(this)
        val retry = SuspendGate()
        cards.beforeRead = {
            if (it == 1) throw httpError(503)
            if (it == 2) retry.hold()
        }
        completeOnExit(retry.release) {
            cards.activate()
            advanceTimeBy(3_500)
            cards.assertReads(0, 3_000)
            repeat(3) { cards.resync() }
            retry.release.complete(Unit)
            advanceUntilIdle()
            cards.assertReads(0, 3_000, 3_500)
            cards.assertReady()
        }
    }

    @Test
    fun deniedInitialReadsDropQueuedResync() {
        assertAccessLoss(httpError(403), session = false, cached = false)
        assertAccessLoss(httpError(401), session = true, cached = false)
    }

    @Test
    fun losingAccessClearsCachedCardsAndLiveTextBeforeSessionNotification() {
        for (status in listOf(403, 404, 410)) {
            assertAccessLoss(httpError(status), session = false, cached = true)
        }
        assertAccessLoss(httpError(401), session = true, cached = true)
        assertAccessLoss(ApiFailure.Unauthenticated(), session = true, cached = true)
        assertAccessLoss(
            ApiFailure.UpdateRequired(RequiredUpdate("0.4.0")),
            session = true,
            cached = true,
        )
    }

    private fun assertAccessLoss(error: ApiFailure, session: Boolean, cached: Boolean) = runTest {
        val cards = Cards(this)
        val text =
            if (cached) {
                cards.activate()
                cards.assertReady()
                cards.openEditor()
            } else null
        val gate = SuspendGate()
        cards.beforeRead = {
            gate.hold()
            throw error
        }
        completeOnExit(gate.release) {
            if (cached) cards.resync() else cards.activate()
            advanceTimeBy(1_000)
            cards.resync()
            gate.release.complete(Unit)
            advanceUntilIdle()
        }
        if (cached) cards.assertReads(0, 0) else cards.assertReads(0)
        assertEquals(BrowserAuthorizationModel.Entry(ApprovalState.Unavailable), cards.approval)
        val problem =
            if (error is ApiFailure.Http && error.status == 410) BrowserActionProblem.Expired
            else BrowserActionProblem.Unavailable
        assertEquals(BrowserActionEntry(cards.request, problem = problem), cards.entry)
        if (text != null) assertEquals("", text.input.text.toString())
        val expected = if (session) listOf(error) else emptyList()
        assertEquals(expected, cards.authorizationFailures)
        assertEquals(expected, cards.inputFailures)
    }

    @Test
    fun sessionLossDuringFollowupClearsBothCardsWithoutRereading() = runTest {
        val cards = Cards(this, BrowserUserActionState.SUCCEEDED)
        val gate = SuspendGate()
        val failure = httpError(401)
        cards.continuation.onSend = {
            gate.hold()
            throw failure
        }
        completeOnExit(gate.release) {
            cards.activate()
            cards.authorization.allow(cards.target)
            cards.actions.continueRequest(cards.request)
            cards.resync()
            gate.release.complete(Unit)
            advanceUntilIdle()
        }
        cards.assertReads(0)
        assertEquals(listOf(failure), cards.authorizationFailures)
        assertEquals(listOf(failure), cards.inputFailures)
        assertFalse(cards.entry.canContinue)
    }

    @Test
    fun ordinaryRefreshFailurePreservesTheOpenEditorAndReadyApproval() = runTest {
        val cards = Cards(this)
        cards.activate()
        val text = cards.openEditor()
        cards.beforeRead = { throw httpError(400) }
        cards.resync()
        assertEquals(BrowserAuthorizationModel.Entry(ApprovalState.Ready, "id"), cards.approval)
        assertEquals(BrowserActionProblem.ReadFailed, cards.entry.problem)
        assertEquals(text, cards.entry.editor?.textInputs?.get("password"))
        assertEquals("draft", text.input.text.toString())
    }

    @Test
    fun onlyFinalDetachCancelsTheReadAndItsQueuedRefresh() = runTest {
        val cards = Cards(this)
        var cancelled = 0
        cards.beforeRead = {
            try {
                awaitCancellation()
            } finally {
                cancelled++
            }
        }
        cards.activate()
        cards.activate()
        cards.resync()
        cards.deactivate()
        assertEquals(0, cancelled)
        cards.deactivate()
        assertEquals(2, cancelled)
        cards.assertReads(0)
        cards.beforeRead = {}
        cards.activate()
        cards.assertReady()
        cards.assertReads(0, 0)
    }

    @Test
    fun commandsCannotOverlapReadsAndDeniedCommandsDropDeferredRefreshes() = runTest {
        val cards = Cards(this)
        cards.activate()
        val gate = SuspendGate()
        cards.beforeRead = { gate.hold() }
        completeOnExit(gate.release) {
            cards.resync()
            cards.authorization.allow(cards.target)
            assertFalse(cards.actions.open(cards.request))
            gate.release.complete(Unit)
            advanceUntilIdle()
            cards.assertReady()
        }
        val command = SuspendGate()
        cards.beforeCommand = {
            command.hold()
            throw httpError(403)
        }
        completeOnExit(command.release) {
            cards.authorization.allow(cards.target)
            assertTrue(cards.actions.open(cards.request))
            cards.resync()
            cards.assertReads(0, 0)
            command.release.complete(Unit)
            advanceUntilIdle()
        }
        cards.assertReads(0, 0)
        assertEquals(BrowserAuthorizationModel.Entry(ApprovalState.Unavailable), cards.approval)
        assertEquals(BrowserActionProblem.Unavailable, cards.entry.problem)
        assertNull(cards.entry.editor)
        assertNull(cards.entry.action)
    }
}
