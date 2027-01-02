package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserCardRefreshTest {
    private class Cards(
        private val scope: TestScope,
        state: BrowserUserActionState = BrowserUserActionState.PENDING,
        includeSession: Boolean = false,
    ) : BrowserUserActionService, BrowserSessionService {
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
        private val inputTimes = mutableListOf<Long>()
        private val sessionTimes = mutableListOf<Long>()
        val inputFailures = mutableListOf<ApiFailure>()
        var beforeRead: suspend (Int) -> Unit = {}
        var beforeCommand: suspend () -> Unit = {}

        val actions = BrowserUserActionModel(this, continuation, {}, ::inputFailed, scope)
        private val sessions =
            if (includeSession) BrowserSessionModel(this, { throw it }, scope) else null

        val session
            get() = checkNotNull(sessions).currentEntry(BROWSER_TEST_THREAD)

        val entry
            get() = checkNotNull(actions.currentEntry(request))

        private fun inputFailed(error: ApiFailure) {
            assertNull(entry.action)
            assertNull(entry.editor)
            inputFailures += error
        }

        override suspend fun read(request: BrowserUserActionRequest): BrowserUserAction {
            inputTimes += scope.testScheduler.currentTime
            beforeRead(inputTimes.size)
            return input
        }

        override suspend fun read(threadId: String): BrowserSessionSummary {
            sessionTimes += scope.testScheduler.currentTime
            beforeRead(sessionTimes.size)
            return BrowserSessionSummary(BrowserSessionStatus.Live)
        }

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

        fun mount() {
            actions.mount(request)
            sessions?.mount(BROWSER_TEST_THREAD)
            activate()
        }

        fun unmount() {
            actions.unmount(request)
            sessions?.unmount(BROWSER_TEST_THREAD)
            scope.runCurrent()
        }

        fun activate() {
            actions.activate(request)
            sessions?.activate(BROWSER_TEST_THREAD)
            scope.runCurrent()
        }

        fun deactivate() {
            actions.deactivate(request)
            sessions?.deactivate(BROWSER_TEST_THREAD)
            scope.runCurrent()
        }

        fun resync() {
            val changes = ChatChanges(resync = true)
            actions.onChatChanges(changes)
            sessions?.onChatChanges(changes)
            scope.runCurrent()
        }

        fun assertReads(vararg times: Long) {
            assertEquals("Input", times.toList(), inputTimes)
            if (sessions != null) assertEquals("Session", times.toList(), sessionTimes)
        }

        fun assertReady() {
            assertTrue(entry.canStart)
            if (sessions != null) {
                assertEquals(BrowserSessionStatus.Live, session.summary?.status)
                assertFalse(session.reading)
                assertFalse(session.failed)
            }
        }

        fun assertReadFailed() {
            assertEquals(BrowserActionProblem.ReadFailed, entry.problem)
            assertNull(entry.operation)
            assertTrue(session.failed)
            assertFalse(session.reading)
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
        val cards = Cards(this, includeSession = true)
        cards.beforeRead = { throw httpError(429, retryAfter = 9) }
        cards.activate()
        advanceTimeBy(1_000)
        cards.resync()
        advanceUntilIdle()
        cards.assertReads(0, 9_000, 18_000)
        cards.assertReadFailed()
    }

    @Test
    fun pauseAndResumeKeepTheOriginalRetryDeadlineAndBudget() {
        checkPause(1_000, 2_000, 0, 9_000, 18_000)
        checkPause(1_000, 11_000, 0, 11_000, 20_000)
        checkPause(10_000, 20_000, 0, 9_000, 20_000)
    }

    private fun checkPause(pauseAt: Long, resumeAt: Long, vararg expected: Long) = runTest {
        val cards = Cards(this, includeSession = true)
        cards.beforeRead = { throw httpError(429, retryAfter = 9) }
        cards.mount()
        advanceTimeBy(pauseAt)
        cards.deactivate()
        advanceTimeBy(resumeAt - pauseAt)
        cards.resync()
        cards.assertReads(*expected.filter { it < pauseAt }.toLongArray())
        cards.activate()
        if (resumeAt < expected.last()) {
            assertEquals(BrowserActionOperation.Reading, cards.entry.operation)
            assertTrue(cards.session.reading)
        }
        advanceUntilIdle()
        cards.assertReads(*expected)
        cards.assertReadFailed()
    }

    @Test
    fun resyncDuringLastFailureSettlesBeforeAnIndependentRefresh() = runTest {
        val cards = Cards(this, includeSession = true)
        val last = SuspendGate()
        cards.beforeRead = {
            if (it == 3) last.hold()
            throw httpError(429, retryAfter = 9)
        }
        completeOnExit(last.release) {
            cards.activate()
            advanceUntilIdle()
            cards.assertReads(0, 9_000, 18_000)
            cards.resync()
            last.release.complete(Unit)
            advanceUntilIdle()
        }
        cards.assertReads(0, 9_000, 18_000)
        cards.assertReadFailed()
        advanceTimeBy(1_000)
        cards.beforeRead = {}
        cards.resync()
        cards.assertReads(0, 9_000, 18_000, 19_000)
        cards.assertReady()
    }

    @Test
    fun lastUnmountRetiresTheWaitAndRemountStartsWithAllAttempts() = runTest {
        val cards = Cards(this, includeSession = true)
        cards.beforeRead = { throw httpError(429, retryAfter = 9) }
        cards.mount()
        cards.mount()
        cards.deactivate()
        cards.unmount()
        advanceTimeBy(10_000)
        cards.assertReads(0, 9_000)
        cards.deactivate()
        cards.unmount()
        assertNull(cards.actions.currentEntry(cards.request))
        cards.mount()
        advanceUntilIdle()
        cards.assertReads(0, 9_000, 10_000, 19_000, 28_000)
        cards.assertReadFailed()
    }

    @Test
    fun inputSettledWhileHiddenDoesNotRetryOnResume() = runTest {
        val cards = Cards(this, BrowserUserActionState.SUCCEEDED)
        val request = cards.request
        cards.mount()
        assertTrue(cards.entry.canContinue)
        val eventId = checkNotNull(cards.entry.followupEventId)
        cards.beforeRead = { throw httpError(429, retryAfter = 9) }
        cards.actions.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        cards.deactivate()
        advanceTimeBy(11_000)
        assertEquals(BrowserActionOperation.Reading, cards.entry.operation)
        cards.continuation.setReceipt(request.threadId, eventId, FollowupDelivery.Sent)
        runCurrent()
        assertNull(cards.entry.operation)
        cards.beforeRead = { error("Unexpected read after the follow-up was delivered") }
        cards.activate()
        advanceUntilIdle()
        assertEquals(FollowupState.Sent, cards.entry.followup)
        assertNull(cards.entry.operation)
    }

    @Test
    fun replacingAPausedPromptStartsANewReadForTheSameToken() = runTest {
        val cards = Cards(this)
        cards.mount()
        cards.beforeRead = { if (it == 2) throw httpError(429, retryAfter = 9) }
        cards.resync()
        cards.deactivate()
        advanceTimeBy(11_000)
        cards.unmount()

        val replacement = cards.request.copy(callbackPrompt = "Continue the updated request")
        cards.actions.mount(replacement)
        cards.actions.activate(replacement)
        advanceUntilIdle()
        cards.assertReads(0, 0, 11_000)
        assertTrue(checkNotNull(cards.actions.currentEntry(replacement)).canStart)
        assertEquals(BrowserActionProblem.Unavailable, cards.entry.problem)
    }

    @Test
    fun receiptAfterResumeSettlesInputBeforeTheRetry() = runTest {
        val cards = Cards(this, BrowserUserActionState.SUCCEEDED)
        cards.activate()
        val eventId = checkNotNull(cards.entry.followupEventId)
        cards.beforeRead = {
            if (it == 2) throw httpError(429, retryAfter = 9)
            throw httpError(403)
        }
        cards.resync()
        advanceTimeBy(1_000)
        cards.deactivate()
        advanceTimeBy(1_000)
        cards.activate()
        advanceTimeBy(1_000)
        cards.continuation.setReceipt(BROWSER_TEST_THREAD, eventId, FollowupDelivery.Sent)
        advanceUntilIdle()
        assertEquals(FollowupState.Sent, cards.entry.followup)
        assertNull(cards.entry.operation)
        cards.assertReads(0, 0)
    }

    @Test
    fun resyncAfterReceiptPreservesSessionLossFromDispatchedReads() = runTest {
        val cards = Cards(this, BrowserUserActionState.SUCCEEDED)
        cards.activate()
        val eventId = checkNotNull(cards.entry.followupEventId)
        val retry = SuspendGate()
        val failure = httpError(401)
        cards.beforeRead = {
            if (it == 2) throw httpError(429, retryAfter = 9)
            retry.hold()
            throw failure
        }
        completeOnExit(retry.release) {
            cards.resync()
            advanceUntilIdle()
            cards.assertReads(0, 0, 9_000)
            cards.continuation.setReceipt(BROWSER_TEST_THREAD, eventId, FollowupDelivery.Sent)
            cards.resync()
            assertEquals(FollowupState.Sent, cards.entry.followup)
            retry.release.complete(Unit)
            advanceUntilIdle()
        }
        cards.assertReads(0, 0, 9_000)
        assertEquals(listOf(failure), cards.inputFailures)
        assertEquals(BrowserActionProblem.Unavailable, cards.entry.problem)
        assertNull(cards.entry.action)
    }

    @Test
    fun pausedRetryBlocksCommandsWithoutMutatingEditorState() = runTest {
        val cards = Cards(this)
        cards.activate()
        cards.beforeRead = { if (it == 2) throw httpError(429, retryAfter = 9) }
        cards.resync()
        cards.deactivate()

        assertFalse(cards.actions.open(cards.request))
        assertNull(cards.entry.editor)

        cards.activate()
        advanceUntilIdle()
        cards.assertReady()

        assertTrue(cards.actions.open(cards.request))
        runCurrent()
        assertNotNull(cards.entry.editor?.form)
        cards.beforeRead = { if (it == 4) throw httpError(429, retryAfter = 9) }
        cards.resync()
        cards.deactivate()

        cards.actions.submit(cards.request)
        cards.actions.cancel(cards.request)
        val editor = checkNotNull(cards.entry.editor)
        assertEquals(0, editor.validationAttempt)
        assertTrue(editor.invalidFields.isEmpty())

        cards.activate()
        advanceUntilIdle()
        assertNotNull(cards.entry.editor?.form)
        cards.assertReads(0, 0, 9_000, 9_000, 18_000)
    }

    @Test
    fun onlyLastDetachCancelsDispatchedReads() = runTest {
        val cards = Cards(this, includeSession = true)
        val first = SuspendGate()
        cards.beforeRead = { if (it == 1) first.hold() }
        completeOnExit(first.release) {
            cards.mount()
            cards.mount()
            cards.deactivate()
            cards.unmount()
            cards.resync()
            cards.assertReads(0)
            cards.deactivate()
            cards.unmount()
            cards.mount()
            cards.assertReads(0, 0)
            cards.assertReady()
        }
    }

    @Test
    fun burstDuringSuccessfulLastAttemptTriggersOneMoreRead() = runTest {
        val cards = Cards(this, includeSession = true)
        val retry = SuspendGate()
        cards.beforeRead = {
            if (it < 3) throw httpError(503)
            if (it == 3) retry.hold()
        }
        completeOnExit(retry.release) {
            cards.activate()
            advanceTimeBy(6_500)
            cards.assertReads(0, 3_000, 6_000)
            repeat(3) { cards.resync() }
            retry.release.complete(Unit)
            advanceUntilIdle()
            cards.assertReads(0, 3_000, 6_000, 6_500)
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
        val problem =
            if (error is ApiFailure.Http && error.status == 410) BrowserActionProblem.Expired
            else BrowserActionProblem.Unavailable
        assertEquals(BrowserActionEntry(cards.request, problem = problem), cards.entry)
        if (text != null) assertEquals("", text.input.text.toString())
        val expected = if (session) listOf(error) else emptyList()
        assertEquals(expected, cards.inputFailures)
    }

    @Test
    fun sessionLossDuringFollowupClearsInputWithoutRereading() = runTest {
        val cards = Cards(this, BrowserUserActionState.SUCCEEDED)
        val gate = SuspendGate()
        val failure = httpError(401)
        cards.continuation.onSend = {
            gate.hold()
            throw failure
        }
        completeOnExit(gate.release) {
            cards.activate()
            cards.actions.continueRequest(cards.request)
            cards.resync()
            gate.release.complete(Unit)
            advanceUntilIdle()
        }
        cards.assertReads(0)
        assertEquals(listOf(failure), cards.inputFailures)
        assertFalse(cards.entry.canContinue)
    }

    @Test
    fun ordinaryRefreshFailurePreservesTheOpenEditor() = runTest {
        val cards = Cards(this)
        cards.activate()
        val text = cards.openEditor()
        cards.beforeRead = { throw httpError(400) }
        cards.resync()
        assertEquals(BrowserActionProblem.ReadFailed, cards.entry.problem)
        assertEquals(text, cards.entry.editor?.textInputs?.get("password"))
        assertEquals("draft", text.input.text.toString())
    }

    @Test
    fun commandsCannotOverlapReadsAndDeniedCommandsDropDeferredRefreshes() = runTest {
        val cards = Cards(this)
        cards.activate()
        val gate = SuspendGate()
        cards.beforeRead = { gate.hold() }
        completeOnExit(gate.release) {
            cards.resync()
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
            assertTrue(cards.actions.open(cards.request))
            cards.resync()
            cards.assertReads(0, 0)
            command.release.complete(Unit)
            advanceUntilIdle()
        }
        cards.assertReads(0, 0)
        assertEquals(BrowserActionProblem.Unavailable, cards.entry.problem)
        assertNull(cards.entry.editor)
        assertNull(cards.entry.action)
    }
}
