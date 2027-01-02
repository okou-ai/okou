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

    private suspend fun OptionsModelFixture.optionsCard(
        r: OptionsActionRequest = optionsRequest,
    ) = model.observe(r).first()

    private suspend fun ElicitationModelFixture.formCard() = model.observe(formRequest).first()

    private fun ElicitationModelFixture.formResync() = runStep {
        model.onChatChanges(ChatChanges(resync = true))
    }

    @Test
    fun failedRefreshKeepsTheDraftReadyToSubmit() = runElicitationModel {
        activateReady(formRequest)
        assertTrue(model.open(formRequest))
        model.edit(formRequest, "name", JsonPrimitive("Ada"))
        continuation.observe = { throw httpError(503) }
        model.onChatChanges(ChatChanges(resync = true))
        scope.advanceUntilIdle()

        assertEquals(ElicitationReadStatus.LoadFailed, formCard().readStatus)
        runStep { model.submit(formRequest) }
        assertEquals(FollowupState.Sent, formCard().entry)
        assertNull(formCard().editor)
        assertTrue(continuation.writes.single().prompt.contains(""""name":"Ada""""))
        assertEquals(listOf(formRequest.threadId), accepted)
    }

    @Test
    fun submittedElsewhereClosesTheDraftAndBlocksAnotherSubmit() = runElicitationModel {
        activateReady(formRequest)
        assertTrue(model.open(formRequest))
        model.edit(formRequest, "name", JsonPrimitive("Ada"))
        continuation.observe = {
            FollowupState.Sent
        }
        formResync()

        assertEquals(FollowupState.Sent, formCard().entry)
        assertNull(formCard().editor)
        runStep { model.submit(formRequest) }
        assertTrue(continuation.writes.isEmpty())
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
            runElicitationModel(expectSessionFailure = true) {
                val gate = SuspendGate()
                continuation.observe = {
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
                assertEquals(1, continuation.observations.size)
                assertEquals(listOf(failure), sessionFailures)
                assertEquals(ElicitationReadStatus.Loading, formCard().readStatus)
                assertTrue(formCard().isCheckingStatus)
            }
        }
    }

    @Test
    fun statusReadsKeepTheDeadlineAndRemainingAttemptsUntilFailure() {
        checkPause(1_000, 2_000, listOf(0L, 9_000L, 18_000L))
        checkPause(1_000, 11_000, listOf(0L, 11_000L, 20_000L))
        checkPause(10_000, 20_000, listOf(0L, 9_000L, 20_000L))
    }

    private fun checkPause(pauseAt: Long, resumeAt: Long, expected: List<Long>) {
        runOptionsModel {
            model.mount(optionsRequest)
            checkStatusRetry(pauseAt, resumeAt, expected, { model.activate(optionsRequest) }) {
                model.deactivate(optionsRequest)
            }
            val settled = optionsCard()
            assertEquals(OptionsReadStatus.LoadFailed, settled.readStatus)
            assertFalse(settled.controlsDisabled)
        }
        runElicitationModel {
            model.mount(formRequest)
            checkStatusRetry(pauseAt, resumeAt, expected, { model.activate(formRequest) }) {
                model.deactivate(formRequest)
            }
            assertEquals(ElicitationReadStatus.LoadFailed, formCard().readStatus)
        }
    }

    private fun ActionModelFixture.checkStatusRetry(
        pauseAt: Long,
        resumeAt: Long,
        expected: List<Long>,
        activate: () -> Unit,
        deactivate: () -> Unit,
    ) {
        val times = mutableListOf<Long>()
        continuation.observe = {
            times += scope.testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }
        runStep(activate)
        scope.advanceTimeBy(pauseAt)
        runStep(deactivate)
        scope.advanceAndRun(resumeAt - pauseAt)
        assertEquals(expected.filter { it < pauseAt }, times)
        runStep(activate)
        scope.advanceUntilIdle()
        assertEquals(expected, times)
        assertEquals(0, history.subscriptionCount.value)
    }

    @Test
    fun onlyLastUnmountRetiresAnOverdueReadAndItsReceiptWatcher() = runOptionsModel {
        val times = mutableListOf<Long>()
        continuation.observe = {
            times += scope.testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }
        repeat(2) {
            model.mount(optionsRequest)
            runStep { model.activate(optionsRequest) }
        }
        model.deactivate(optionsRequest)
        model.unmount(optionsRequest)
        scope.advanceAndRun(10_000)
        assertEquals(listOf(0L, 9_000L), times)
        model.deactivate(optionsRequest)
        scope.advanceAndRun(10_000)
        assertTrue(history.subscriptionCount.value > 0)
        runStep { model.unmount(optionsRequest) }
        assertEquals(0, history.subscriptionCount.value)
        model.mount(optionsRequest)
        runStep { model.activate(optionsRequest) }
        scope.advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 20_000L, 29_000L, 38_000L), times)
        assertEquals(OptionsReadStatus.LoadFailed, optionsCard().readStatus)
    }

    @Test
    fun optionsSelectionSurvivesPausedRefreshFailure() = runOptionsModel {
        model.mount(optionsRequest)
        runStep { model.activate(optionsRequest) }
        model.selectOption(optionsRequest, "warm")
        val times = mutableListOf<Long>()
        continuation.observe = {
            times += scope.testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }
        runStep { model.onChatChanges(ChatChanges(resync = true)) }
        scope.advanceTimeBy(1_000L)
        runStep { model.deactivate(optionsRequest) }
        runStep {
            history.value =
                historyWithInput(optionsRequest.threadId, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        }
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
            continuation.observe = {
                times += scope.testScheduler.currentTime
                if (times.size == 3) last.hold()
                if (times.size < 3 || times.size == 3 && !succeeds) {
                    throw httpError(429, retryAfter = 9)
                }
                null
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
            model.mount(optionsRequest)
            val times = mutableListOf<Long>()
            continuation.observe = {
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
            assertEquals(0, history.subscriptionCount.value)
            assertEquals(FollowupState.Revoked, optionsCard().followup)
            assertTrue(optionsCard().controlsDisabled)
        }
        runOptionsModel {
            val times = mutableListOf<Long>()
            continuation.observe = {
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
            continuation.observe = { throw httpError(403) }
            runStep { model.activate(optionsRequest) }
            assertTrue(optionsCard().isUnavailable)

            val times = mutableListOf<Long>()
            continuation.observe = {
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
            model.mount(formRequest)
            activateReady(formRequest)
            assertTrue(model.open(formRequest))
            model.edit(formRequest, "name", JsonPrimitive("Ada"))
            val times = mutableListOf<Long>()
            continuation.observe = {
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
            model.mount(formRequest)
            val times = mutableListOf<Long>()
            continuation.observe = {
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
            assertEquals(0, history.subscriptionCount.value)
            assertEquals(FollowupState.Sent, formCard().entry)
        }
        runElicitationModel {
            val times = mutableListOf<Long>()
            continuation.observe = {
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
            continuation.observe = {
                times += scope.testScheduler.currentTime
                if (times.size == 3) last.hold()
                if (times.size < 3 || times.size == 3 && !succeeds) {
                    throw httpError(429, retryAfter = 9)
                }
                null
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
