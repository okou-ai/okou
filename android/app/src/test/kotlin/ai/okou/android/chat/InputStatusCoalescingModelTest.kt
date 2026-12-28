package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InputStatusCoalescingModelTest {
    private val optionsRequest = optionsFixtureRequest()
    private val formRequest =
        elicitationFixtureRequest(
            """"name":{"type":"string","title":"Display name"}""",
            """"name"""",
        )

    private fun runOptionsModel(
        block: suspend ActionCardModelEnv<OptionsActionModel>.() -> Unit,
    ) =
        runComposerActionCardModel(
            key = "options-coalescing",
            buildStores = { api, history, onAccepted, fail, scope ->
                val optionsActions = OptionsActionModel(api, history, onAccepted, fail, scope)
                ConversationActionCardStores(optionsActions = optionsActions)
            },
            selectModel = { it.optionsActions },
            block = block,
        )

    private suspend fun ActionCardModelEnv<OptionsActionModel>.optionsCard() =
        model.observe(optionsRequest).first()

    private suspend fun ActionCardModelEnv<ElicitationActionModel>.formCard() =
        model.observe(formRequest).first()

    private fun ActionCardModelEnv<ElicitationActionModel>.formResync() = runStep {
        model.onChatChanges(ChatChanges(resync = true))
    }

    @Test
    fun failedRefreshKeepsTheSelectedOptionReadyToConfirm() = runOptionsModel {
        runStep { model.activate(optionsRequest) }
        model.selectOption(optionsRequest, "warm")
        api.observe = { _, _ -> throw httpError(503) }
        scope.settleAfter { model.onChatChanges(ChatChanges(resync = true)) }

        val failed = optionsCard()
        assertEquals(OptionsReadStatus.LoadFailed, failed.readStatus)
        assertEquals("warm", failed.selectedOption.id)
        assertFalse(failed.controlsDisabled)
        runStep { model.confirm(optionsRequest) }
        assertEquals(FollowupState.Sent, optionsCard().followup)
        assertEquals("warm", optionsCard().selectedOption.id)
    }

    @Test
    fun failedRefreshKeepsTheDraftReadyToSubmit() = runElicitationModel {
        activateReady(formRequest)
        assertTrue(model.open(formRequest))
        model.edit(formRequest, "name", JsonPrimitive("Ada"))
        api.observe = { _, _ -> throw httpError(503) }
        scope.settleAfter { model.onChatChanges(ChatChanges(resync = true)) }

        assertEquals(ElicitationReadStatus.LoadFailed, formCard().readStatus)
        runStep { model.submit(formRequest) }
        assertEquals(FollowupState.Sent, formCard().entry)
        assertNull(formCard().editor)
        assertTrue(api.writes.single().prompt.orEmpty().contains(""""name":"Ada""""))
    }

    @Test
    fun submittedElsewhereClosesTheDraftAndBlocksAnotherSubmit() = runElicitationModel {
        activateReady(formRequest)
        assertTrue(model.open(formRequest))
        model.edit(formRequest, "name", JsonPrimitive("Ada"))
        api.observe = { thread, event ->
            InputObservation(thread, event, disposition = TextDisposition.Completed)
        }
        formResync()

        assertEquals(FollowupState.Sent, formCard().entry)
        assertNull(formCard().editor)
        runStep { model.submit(formRequest) }
        assertTrue(api.writes.isEmpty())
    }

    @Test
    fun formSessionLossDropsQueuedRefreshAndKeepsEditingLocked() {
        val sessionErrors =
            listOf(
                httpError(401),
                ApiFailure.Unauthenticated(),
                ApiFailure.UpdateRequired(RequiredUpdate("0.4.0")),
            )
        for (failure in sessionErrors) {
            runElicitationModel(onSessionFailure = null) {
                val gate = SuspendGate()
                api.observe = { _, _ ->
                    gate.hold()
                    throw failure
                }
                completeOnExit(gate.release) {
                    runStep { model.activate(formRequest) }
                    assertTrue(gate.started.isCompleted)
                    formResync()
                    runStep { gate.release.complete(Unit) }
                }
                scope.advanceUntilIdle()
                assertEquals(1, api.observations.size)
                assertEquals(1, sessionFailures.size)
                assertEquals(ElicitationReadStatus.Loading, formCard().readStatus)
                assertTrue(formCard().isCheckingStatus)
            }
        }
    }

    private fun RecordingChatComposerService.holdStatusRead(): Deferred<Unit> {
        val cancelled = CompletableDeferred<Unit>()
        observe = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        return cancelled
    }

    @Test
    fun transcriptReceiptCancelsActiveAndQueuedOptionReads() = runOptionsModel {
        val cancelled = api.holdStatusRead()
        runStep { model.activate(optionsRequest) }
        runStep { model.onChatChanges(ChatChanges(resync = true)) }
        assertEquals(1, api.observations.size)
        assertFalse(cancelled.isCompleted)

        val receipt = historyWithInput(optionsRequest.threadId, optionsRequest.requestId)
        scope.settleAfter { history.value = receipt }
        assertTrue(cancelled.isCompleted)
        assertEquals(1, api.observations.size)
        assertEquals(FollowupState.Sent, optionsCard().followup)
    }

    @Test
    fun onlyTheLastFormDismissalCancelsTheRead() = runElicitationModel {
        val cancelled = api.holdStatusRead()
        runStep {
            model.activate(formRequest)
            model.activate(formRequest)
        }
        runStep { model.deactivate(formRequest) }
        assertEquals(1, api.observations.size)
        assertFalse(cancelled.isCompleted)

        runStep { model.deactivate(formRequest) }
        assertTrue(cancelled.isCompleted)
    }

    @Test
    fun submittingTheDraftCancelsTheQueuedFormRead() = runElicitationModel {
        activateReady(formRequest)
        assertTrue(model.open(formRequest))
        model.edit(formRequest, "name", JsonPrimitive("Ada"))
        val refresh = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> refresh.await() }
        formResync()
        formResync()
        val cancelled = api.holdStatusRead()
        runStep { refresh.completeExceptionally(ApiFailure.IncompatibleResponse()) }
        assertEquals(3, api.observations.size)
        assertFalse(cancelled.isCompleted)
        assertEquals(ElicitationReadStatus.Pending, formCard().readStatus)

        runStep { model.submit(formRequest) }
        assertTrue(cancelled.isCompleted)
        assertEquals(FollowupState.Sent, formCard().entry)
        assertNull(formCard().editor)
        assertTrue(api.writes.single().prompt.orEmpty().contains(""""name":"Ada""""))
    }

    @Test
    fun transcriptReceiptClosesTheEditorAndCancelsFormReads() = runElicitationModel {
        activateReady(formRequest)
        assertTrue(model.open(formRequest))
        model.edit(formRequest, "name", JsonPrimitive("Ada"))
        val cancelled = api.holdStatusRead()
        formResync()
        formResync()
        assertEquals(2, api.observations.size)
        assertFalse(cancelled.isCompleted)

        val receipt = historyWithInput(formRequest.threadId, formRequest.requestId)
        scope.settleAfter { history.value = receipt }
        assertTrue(cancelled.isCompleted)
        assertEquals(2, api.observations.size)
        assertEquals(FollowupState.Sent, formCard().entry)
        assertNull(formCard().editor)
    }
}
