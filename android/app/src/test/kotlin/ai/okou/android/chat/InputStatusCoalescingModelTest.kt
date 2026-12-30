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
        onSessionFailure: ((ApiFailure) -> Unit)? = { throw it },
        block: suspend ActionCardModelEnv<OptionsActionModel>.() -> Unit,
    ) =
        runComposerActionCardModel(
            key = "options",
            onSessionFailure = onSessionFailure,
            buildStores = { api, history, onAccepted, fail, scope ->
                val optionsActions = OptionsActionModel(api, history, onAccepted, fail, scope)
                ConversationActionCardStores(optionsActions = optionsActions)
            },
            selectModel = { it.optionsActions },
            block = block,
        )

    private suspend fun ActionCardModelEnv<OptionsActionModel>.optionsCard(
        r: OptionsActionRequest = optionsRequest,
    ) = model.observe(r).first()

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

    @Test
    fun optionsPauseAndResumeKeepRetryAfterDeadline() = runOptionsModel {
        val times = mutableListOf<Long>()
        api.observe = { _, _ ->
            times += scope.testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }
        runStep { model.activate(optionsRequest) }
        scope.advanceTimeBy(1_000L)
        runStep { model.deactivate(optionsRequest) }
        scope.advanceTimeBy(500L)
        runStep {
            history.value =
                historyWithInput(optionsRequest.threadId, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        }
        scope.advanceTimeBy(500L)
        runStep { model.activate(optionsRequest) }
        scope.advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        val settled = optionsCard()
        assertEquals(OptionsReadStatus.LoadFailed, settled.readStatus)
        assertFalse(settled.controlsDisabled)
    }

    @Test
    fun optionsSelectionSurvivesPausedRefreshFailure() = runOptionsModel {
        runStep { model.activate(optionsRequest) }
        model.selectOption(optionsRequest, "warm")
        val times = mutableListOf<Long>()
        api.observe = { _, _ ->
            times += scope.testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }
        runStep { model.onChatChanges(ChatChanges(resync = true)) }
        scope.advanceTimeBy(1_000L)
        runStep { model.deactivate(optionsRequest) }
        scope.advanceTimeBy(1_000L)
        runStep { model.activate(optionsRequest) }
        scope.advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        val settled = optionsCard()
        assertEquals(OptionsReadStatus.LoadFailed, settled.readStatus)
        assertEquals("warm", settled.selectedOption.id)
        assertFalse(settled.controlsDisabled)
    }

    @Test
    fun optionsResyncDuringLastAttemptSettlesWithoutAnotherBudgetAndFollowsSuccess() {
        for (succeeds in listOf(false, true)) runOptionsModel {
            val times = mutableListOf<Long>()
            val last = SuspendGate()
            api.observe = { thread, event ->
                times += scope.testScheduler.currentTime
                if (times.size == 3) last.hold()
                if (times.size < 3 || times.size == 3 && !succeeds) {
                    throw httpError(429, retryAfter = 9)
                }
                InputObservation(thread, event, disposition = null)
            }
            completeOnExit(last.release) {
                runStep { model.activate(optionsRequest) }
                scope.advanceAndRun(18_000L)
                assertTrue(last.started.isCompleted)
                assertEquals(listOf(0L, 9_000L, 18_000L), times)
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                last.release.complete(Unit)
                scope.advanceUntilIdle()
            }
            if (succeeds) {
                assertEquals(listOf(0L, 9_000L, 18_000L, 18_000L), times)
                assertEquals(OptionsReadStatus.Pending, optionsCard().readStatus)
            } else {
                assertEquals(listOf(0L, 9_000L, 18_000L), times)
                assertEquals(OptionsReadStatus.LoadFailed, optionsCard().readStatus)
                assertFalse(optionsCard().controlsDisabled)

                val other = optionsRequest.copy(requestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
                runStep { model.activate(other) }
                assertEquals(OptionsReadStatus.Pending, optionsCard(other).readStatus)
                runStep { model.onChatChanges(ChatChanges(resync = true)) }
                assertEquals(OptionsReadStatus.Pending, optionsCard().readStatus)
            }
        }
    }

    @Test
    fun optionsPauseRetiresOnReceiptOrClearAndPreservesUnavailable() {
        runOptionsModel {
            val times = mutableListOf<Long>()
            api.observe = { _, _ ->
                times += scope.testScheduler.currentTime
                throw httpError(429, retryAfter = 9)
            }
            runStep { model.activate(optionsRequest) }
            scope.advanceTimeBy(1_000L)
            runStep { model.deactivate(optionsRequest) }
            runStep {
                history.value =
                    historyWithInput(
                        optionsRequest.threadId,
                        optionsRequest.requestId,
                        FollowupDelivery.Revoked,
                    )
            }
            scope.advanceAndRun(9_000L)
            assertEquals(listOf(0L), times)
            assertEquals(FollowupState.Revoked, optionsCard().followup)
            assertTrue(optionsCard().controlsDisabled)
        }
        runOptionsModel {
            val times = mutableListOf<Long>()
            api.observe = { _, _ ->
                times += scope.testScheduler.currentTime
                throw httpError(429, retryAfter = 9)
            }
            runStep { model.activate(optionsRequest) }
            scope.advanceTimeBy(1_000L)
            runStep { model.deactivate(optionsRequest) }
            runStep { model.clear() }
            scope.advanceAndRun(9_000L)
            assertEquals(listOf(0L), times)
        }
        runOptionsModel {
            api.observe = { _, _ -> throw httpError(403) }
            runStep { model.activate(optionsRequest) }
            assertTrue(optionsCard().isUnavailable)

            val times = mutableListOf<Long>()
            api.observe = { _, _ ->
                times += scope.testScheduler.currentTime
                throw httpError(429, retryAfter = 9)
            }
            runStep { model.onChatChanges(ChatChanges(resync = true)) }
            scope.advanceTimeBy(1_000L)
            runStep { model.deactivate(optionsRequest) }
            scope.advanceTimeBy(1_000L)
            runStep { model.activate(optionsRequest) }
            scope.advanceUntilIdle()

            assertEquals(listOf(0L, 9_000L, 18_000L), times)
            assertTrue(optionsCard().isUnavailable)
            assertTrue(optionsCard().controlsDisabled)
        }
    }

    @Test
    fun ordinaryQuestionPauseAndResumeKeepRetryAfterDraftAndRetireOnReceiptOrClear() {
        runElicitationModel {
            activateReady(formRequest)
            assertTrue(model.open(formRequest))
            model.edit(formRequest, "name", JsonPrimitive("Ada"))
            val times = mutableListOf<Long>()
            api.observe = { _, _ ->
                times += scope.testScheduler.currentTime
                throw httpError(429, retryAfter = 9)
            }
            formResync()
            scope.advanceTimeBy(1_000L)
            runStep { model.deactivate(formRequest) }
            scope.advanceTimeBy(500L)
            runStep {
                history.value =
                    historyWithInput(formRequest.threadId, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
            }
            scope.advanceTimeBy(500L)
            runStep { model.activate(formRequest) }
            scope.advanceUntilIdle()

            assertEquals(listOf(0L, 9_000L, 18_000L), times)
            val settled = formCard()
            assertEquals(ElicitationReadStatus.LoadFailed, settled.readStatus)
            assertEquals("Ada", settled.editor?.textInputs?.get("name")?.state?.text?.toString())
        }
        runElicitationModel {
            val times = mutableListOf<Long>()
            api.observe = { _, _ ->
                times += scope.testScheduler.currentTime
                throw httpError(429, retryAfter = 9)
            }
            runStep { model.activate(formRequest) }
            scope.advanceTimeBy(1_000L)
            runStep { model.deactivate(formRequest) }
            runStep {
                history.value = historyWithInput(formRequest.threadId, formRequest.requestId)
            }
            scope.advanceAndRun(9_000L)
            assertEquals(listOf(0L), times)
            assertEquals(FollowupState.Sent, formCard().entry)
        }
        runElicitationModel {
            val times = mutableListOf<Long>()
            api.observe = { _, _ ->
                times += scope.testScheduler.currentTime
                throw httpError(429, retryAfter = 9)
            }
            runStep { model.activate(formRequest) }
            scope.advanceTimeBy(1_000L)
            runStep { model.deactivate(formRequest) }
            runStep { model.clear() }
            scope.advanceAndRun(9_000L)
            assertEquals(listOf(0L), times)
        }
    }

    @Test
    fun ordinaryQuestionResyncDuringLastAttemptSettlesOrFollowsSuccess() {
        for (succeeds in listOf(false, true)) runElicitationModel {
            val times = mutableListOf<Long>()
            val last = SuspendGate()
            api.observe = { thread, event ->
                times += scope.testScheduler.currentTime
                if (times.size == 3) last.hold()
                if (times.size < 3 || times.size == 3 && !succeeds) {
                    throw httpError(429, retryAfter = 9)
                }
                InputObservation(thread, event, disposition = null)
            }
            completeOnExit(last.release) {
                runStep { model.activate(formRequest) }
                scope.advanceAndRun(18_000L)
                assertTrue(last.started.isCompleted)
                assertEquals(listOf(0L, 9_000L, 18_000L), times)
                formResync()
                last.release.complete(Unit)
                scope.advanceUntilIdle()
            }
            if (succeeds) {
                assertEquals(listOf(0L, 9_000L, 18_000L, 18_000L), times)
                assertEquals(ElicitationReadStatus.Pending, formCard().readStatus)
            } else {
                assertEquals(listOf(0L, 9_000L, 18_000L), times)
                assertEquals(ElicitationReadStatus.LoadFailed, formCard().readStatus)
            }
        }
    }
}
