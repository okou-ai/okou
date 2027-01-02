package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.chat.BrowserUserActionState as ActionState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

internal class BrowserUserActionModelTest : BrowserUserActionModelFixture() {
    @Test
    fun rejectedAppliesPreserveDraftAndAllowDirectRetry() = modelTest { api, model, _ ->
        model.openEditor()
        model.edit(request, "password", BrowserFieldEdit.Text("fixture input"))
        for (status in listOf(429, 422, 413)) {
            api.apply = { httpStatusResponse(status) }
            model.submit(request)
            model.assertWriteFailedDraft(
                "fixture input",
                checkCannotStart = true,
                label = "HTTP $status",
            )
        }
        assertEquals(3, api.requestCount("/apply"))
        model.dismissAndAssertReady()
    }

    @Test
    fun connectionFailurePreservesDraftAndDismissRestoresCardActions() =
        modelTest { api, model, _ ->
            val preflight = api.preflight
            api.preflight = { preflight().setHeader("Connection", "close") }
            model.openEditor()
            model.edit(request, "password", BrowserFieldEdit.Text("fixture input"))
            api.server.shutdown()
            model.submit(request)
            model.assertWriteFailedDraft("fixture input")
            model.dismissAndAssertReady()
            assertEquals(0, api.requestCount("/apply"))
        }

    @Test
    fun lostApplyStillPendingPreservesDraftUntilDismissWithoutReplayingApply() =
        modelTest { api, model, _ ->
            api.apply = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            model.editPasswordAndSubmit()
            model.assertWriteFailedDraft("fixture secret", checkCannotStart = true)
            assertEquals(1, api.requestCount("/apply"))
            model.dismissAndAssertReady()
            assertTrue(model.openEditor().editor!!.form!!.edits.isEmpty())
            assertEquals(1, api.requestCount("/apply"))
        }

    @Test
    fun mismatchedResponsesNeverOpenTheFormOrContinue() = modelTest { api, model, _ ->
        api.response = api.response.copy(threadId = "55555555-5555-4555-8555-555555555555")
        model.open(request)
        model.settled { it.problem == BrowserActionProblem.Unavailable }
        model.continueRequest(request)
        assertTrue(api.continuation.sends.isEmpty())
        assertEquals(1, api.methodCount("POST"))
    }

    @Test
    fun recordedRevocationTakesPrecedenceOverTheBrowserDeliveryFlag() = runTest {
        val accepted = mutableListOf<String>()
        val continuation = FakeBrowserContinuation()
        withModel(onAccepted = { accepted += it }, continuation = continuation) { api, model, _ ->
            api.response =
                api.response.copy(state = ActionState.SUCCEEDED, callbackDelivered = true)
            model.reactivate()
            assertEquals(FollowupState.Sent, model.settled { true }.followup)

            val id = api.response.callbackIds.success.clientEventId
            continuation.setReceipt(request.threadId, id, FollowupDelivery.Revoked)
            val recorded = model.settled { it.followup == FollowupState.Revoked }
            assertEquals(FollowupState.Revoked, recorded.followup)
            assertFalse(recorded.canContinue)

            model.reactivate()
            val refreshed = model.settled { true }
            assertEquals(FollowupState.Revoked, refreshed.followup)
            assertNull(refreshed.problem)
            assertFalse(refreshed.showsCheck)
            model.continueRequest(request)
            assertAllTrue(continuation.sends.isEmpty(), accepted.isEmpty())
        }
    }

    @Test
    fun nonInvalidConflictRefreshesStaleStateAndFollowupSessionLossClearsAction() = runTest {
        withModel { api, model, _ ->
            api.apply = {
                api.response = api.response.copy(state = ActionState.STALE)
                errorJson("BROWSER_USER_ACTION_CONFLICT", "Claimed", 409)
            }
            model.editPasswordAndSubmit()
            val reconciled = model.settled { it.action?.state == ActionState.STALE }
            assertAllNull(reconciled.editor, reconciled.problem)
        }
        val sessionFailures = mutableListOf<ApiFailure>()
        withModel(
            initialState = ActionState.SUCCEEDED,
            onSessionFailure = { sessionFailures += it },
        ) { api, model, _ ->
            api.continuation.onSend = {
                throw httpError(401)
            }
            model.continueRequest(request)
            val lost = model.settled { it.problem == BrowserActionProblem.Unavailable }
            assertNull(lost.action)
            assertFalse(lost.canContinue)
            assertEquals(401, (sessionFailures.single() as ApiFailure.Http).status)
        }
    }

    @Test
    fun pendingLinkCanBeReplacedOnlyAfterItsLastPresentationCloses() = modelTest { _, model, _ ->
        val updated = request.copy(callbackPrompt = "Resume with the updated prompt")
        model.mount(request)
        model.activate(request)
        model.deactivate(request)
        model.unmount(request)
        model.deactivate(request)
        assertEquals(BrowserActionProblem.Unavailable, model.currentEntry(updated)?.problem)
        model.unmount(request)
        model.mount(updated)
        model.activate(updated)
        val loaded = model.observe(updated).first { it != null && it.operation == null }
        assertTrue(checkNotNull(loaded).canStart)
        assertEquals(updated, loaded.request)
    }

    @Test
    fun failedFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() {
        val continuation = FakeBrowserContinuation()
        modelTest(initialState = ActionState.SUCCEEDED, continuation = continuation) { api, model, _
            ->
            val requestGate = SuspendGate()
            continuation.onSend = {
                requestGate.hold()
                throw httpError(503)
            }
            completeOnExit(requestGate.release) {
                model.continueRequest(request)
                requestGate.started.await()
                continuation.setReceipt(
                    request.threadId,
                    api.response.callbackIds.success.clientEventId,
                    FollowupDelivery.Revoked,
                )
                requestGate.release.complete(Unit)
                val settled = model.settled { it.followup == FollowupState.Revoked }
                assertEquals(FollowupState.Revoked, settled.followup)
                continuation.clearReceipts()
                assertEquals(FollowupState.Revoked, model.currentEntry(request)?.followup)
                assertEquals(FollowupState.Revoked, model.observe(request).first()?.followup)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelDuringPreflightPreemptsQueuedResyncWhileDismissalAndWritesStayProtected() = runTest {
        withModel { api, model, changes ->
            val openedEditor = checkNotNull(model.openEditor().editor)
            val secretInput = checkNotNull(openedEditor.textInputs["password"])
            secretInput.input.setTextAndPlaceCursorAtEnd("top-secret")
            val preflightEntered = CompletableDeferred<Unit>()
            val releasePreflight = CountDownLatch(1)
            val readGate = CountDownLatch(1)
            val readsBefore = api.methodCount("GET")
            api.preflight = {
                preflightEntered.complete(Unit)
                releasePreflight.await(5, TimeUnit.SECONDS)
                api.jsonState()
            }
            api.beforeRead = { check(readGate.await(5, TimeUnit.SECONDS)) }
            releaseLatches(releasePreflight, readGate) {
                model.preflight(request)
                preflightEntered.await()
                changes.emit(ChatChanges(resync = true))
                runCurrent()
                model.cancel(request)
                val cancelling = checkNotNull(model.currentEntry(request))
                assertNull(cancelling.editor)
                assertEquals(BrowserActionOperation.Cancelling, cancelling.operation)
                assertEquals("", secretInput.input.text.toString())
                val settled = model.settled {
                    it.action?.state == ActionState.CANCELLED && it.followup == FollowupState.Sent
                }
                assertEquals(ActionState.CANCELLED, settled.action?.state)
                assertEquals(ActionState.CANCELLED, api.response.state)
                assertEquals(1, api.requestCount("/cancel"))
                assertEquals(readsBefore, api.methodCount("GET"))
                val expectedId = listOf(api.response.callbackIds.cancellation.clientEventId)
                assertEquals(expectedId, api.continuation.sends.map { it.actionId })
                assertEquals(
                    "The user cancelled the browser input request.",
                    api.continuation.sends.single().prompt,
                )
            }
        }
        withModel { api, model, changes ->
            val preflightEntered = CompletableDeferred<Unit>()
            val releasePreflight = CountDownLatch(1)
            api.preflight = {
                preflightEntered.complete(Unit)
                releasePreflight.await(5, TimeUnit.SECONDS)
                api.jsonState()
            }
            releaseLatches(releasePreflight) {
                model.open(request)
                preflightEntered.await()
                api.response = api.response.copy(title = "Refreshed after dismiss")
                changes.emit(ChatChanges(resync = true))
                runCurrent()
                assertTrue(model.dismiss(request))
                val refreshed = model.settled { it.action?.title == "Refreshed after dismiss" }
                assertNull(refreshed.editor)
                assertEquals(0, api.requestCount("/cancel"))
            }
        }
        withModel { api, model, _ ->
            val applyEntered = CompletableDeferred<Unit>()
            val releaseApply = CountDownLatch(1)
            api.apply = {
                applyEntered.complete(Unit)
                check(releaseApply.await(5, TimeUnit.SECONDS))
                api.jsonState(ActionState.SUCCEEDED)
            }
            releaseLatches(releaseApply) {
                model.editPasswordAndSubmit("fixture secret")
                applyEntered.await()
                model.cancel(request)
                val applying = checkNotNull(model.currentEntry(request))
                assertNotNull(applying.editor)
                assertEquals(BrowserActionOperation.Applying, applying.operation)
                releaseApply.countDown()
                val settled = model.settled { it.followup == FollowupState.Sent }
                assertEquals(ActionState.SUCCEEDED, settled.action?.state)
                assertEquals(0, api.requestCount("/cancel"))
                assertEquals(1, api.requestCount("/apply"))
            }
        }
        withModel { api, model, changes ->
            model.openEditor()
            val readEntered = CompletableDeferred<Unit>()
            val releaseRead = CountDownLatch(1)
            api.beforeRead = {
                readEntered.complete(Unit)
                check(releaseRead.await(5, TimeUnit.SECONDS))
            }
            releaseLatches(releaseRead) {
                changes.emit(ChatChanges(resync = true))
                readEntered.await()
                model.cancel(request)
                val reading = checkNotNull(model.currentEntry(request))
                assertNotNull(reading.editor)
                assertEquals(BrowserActionOperation.Reading, reading.operation)
                releaseRead.countDown()
                model.settled { it.editor != null }
                assertEquals(0, api.requestCount("/cancel"))
            }
        }
    }
}

private fun errorJson(code: String, message: String, status: Int) =
    errorResponse(code, message, status)

private fun BrowserUserActionTestFixture.requestCount(suffix: String) = requests.count {
    it.path.orEmpty().endsWith(suffix)
}

private fun BrowserUserActionTestFixture.methodCount(method: String) = requests.count {
    it.method == method
}

internal suspend fun BrowserUserActionModel.settled(
    predicate: (BrowserActionEntry) -> Boolean,
): BrowserActionEntry =
    checkNotNull(
        observe(browserInputRequest).first { it != null && it.operation == null && predicate(it) },
    )

private suspend fun BrowserUserActionModel.openEditor(): BrowserActionEntry {
    open(browserInputRequest)
    return settled { it.editor?.form != null }
}

private suspend fun BrowserUserActionModel.editPasswordAndSubmit(value: String = "fixture secret") {
    openEditor()
    edit(browserInputRequest, "password", BrowserFieldEdit.Text(value))
    submit(browserInputRequest)
}

private suspend fun BrowserUserActionModel.assertWriteFailedDraft(
    expectedPassword: String,
    checkCannotStart: Boolean = false,
    label: String = "",
) {
    val failed = settled { it.problem == BrowserActionProblem.WriteFailed }
    val prefix = if (label.isEmpty()) "" else "$label: "
    assertEquals("${prefix}problem", BrowserActionProblem.WriteFailed, failed.problem)
    assertNotNull("${prefix}keeps editor open", failed.editor)
    assertEquals(
        "${prefix}preserves draft",
        BrowserFieldEdit.Text(expectedPassword),
        failed.editor?.form?.edits?.get("password"),
    )
    assertFalse("${prefix}hides check", failed.showsCheck)
    if (checkCannotStart) assertFalse("${prefix}cannot start", failed.canStart)
}

private suspend fun BrowserUserActionModel.dismissAndAssertReady() {
    assertTrue(dismiss(browserInputRequest))
    assertTrue(settled { it.editor == null }.canStart)
}

private fun BrowserUserActionModel.reactivate() {
    deactivate(browserInputRequest)
    activate(browserInputRequest)
}

@OptIn(ExperimentalCoroutinesApi::class)
abstract class BrowserUserActionModelFixture {
    internal val request = browserInputRequest
    private val password = browserInputField("password", FieldKind.PASSWORD, InputType.PASSWORD)

    internal fun modelTest(
        initialState: ActionState = ActionState.PENDING,
        onAccepted: (String) -> Unit = {},
        continuation: FakeBrowserContinuation = FakeBrowserContinuation(),
        block:
            suspend (
                BrowserUserActionTestFixture,
                BrowserUserActionModel,
                MutableSharedFlow<ChatChanges>,
            ) -> Unit,
    ) = runTest {
        withModel(initialState, onAccepted, continuation = continuation, test = block)
    }

    internal suspend fun TestScope.withModel(
        initialState: ActionState = ActionState.PENDING,
        onAccepted: (String) -> Unit = {},
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        continuation: FakeBrowserContinuation = FakeBrowserContinuation(),
        configure: (BrowserUserActionTestFixture) -> Unit = {},
        test:
            suspend (
                BrowserUserActionTestFixture,
                BrowserUserActionModel,
                MutableSharedFlow<ChatChanges>,
            ) -> Unit,
    ) {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        val ownerJob = SupervisorJob()
        val ownerScope = CoroutineScope(ownerJob + mainDispatcher)
        var model: BrowserUserActionModel? = null
        try {
            BrowserUserActionTestFixture(continuation = continuation).use { api ->
                api.response = browserInputResponse(password, state = initialState)
                configure(api)
                val changes = MutableSharedFlow<ChatChanges>()
                val activeModel =
                    BrowserUserActionModel(
                        api.service,
                        api.continuation,
                        onAccepted,
                        onSessionFailure,
                        ownerScope,
                    )
                model = activeModel
                ownerScope.launch { changes.collect(activeModel::onChatChanges) }
                try {
                    activeModel.mount(request)
                    activeModel.activate(request)
                    activeModel.settled { it.action != null }
                    test(api, activeModel, changes)
                } finally {
                    activeModel.clear()
                    ownerJob.cancel()
                }
            }
        } finally {
            model?.clear()
            ownerJob.cancel()
            ownerJob.join()
            Dispatchers.resetMain()
        }
    }
}
