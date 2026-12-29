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
    private val formRequest =
        elicitationFixtureRequest(
            """"name":{"type":"string","title":"Display name"}""",
            """"name"""",
        )

    private suspend fun ActionCardModelEnv<ElicitationActionModel>.formCard() =
        model.observe(formRequest).first()

    private fun ActionCardModelEnv<ElicitationActionModel>.formResync() = runStep {
        model.onChatChanges(ChatChanges(resync = true))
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
}
