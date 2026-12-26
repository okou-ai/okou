package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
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
            key = "options-coalescing",
            onSessionFailure = onSessionFailure,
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

    private fun ActionCardModelEnv<OptionsActionModel>.optionsResync() = runStep {
        model.onChatChanges(ChatChanges(resync = true))
    }

    private fun ActionCardModelEnv<ElicitationActionModel>.formResync() = runStep {
        model.onChatChanges(ChatChanges(resync = true))
    }

    @Test
    fun optionsResyncBurstCoalescesAcrossRetryBackoffAndPreservesOneFollowUpAfterRetryStarts() {
        // Timing 1: three resync events during the 3-second retry delay are covered by the retry.
        runOptionsModel {
            val retryGate = SuspendGate()
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1 -> throw ApiFailure.Network(IOException("offline"))
                    2 -> {
                        retryGate.hold()
                        InputObservation(thread, event, disposition = null)
                    }
                    else -> error("Unexpected extra read #$reads")
                }
            }

            runStep {
                model.activate(optionsRequest)
                model.activate(optionsRequest)
            }
            assertEquals(1, api.observations.size)
            assertEquals(OptionsReadStatus.Loading, optionsCard().readStatus)
            assertFalse(retryGate.started.isCompleted)

            runStep { repeat(3) { model.onChatChanges(ChatChanges(resync = true)) } }
            assertEquals(1, api.observations.size)

            completeOnExit(retryGate.release) {
                scope.advanceAndRun(3_000L)
                assertTrue(retryGate.started.isCompleted)
                assertEquals(2, api.observations.size)
                runStep { retryGate.release.complete(Unit) }
            }
            scope.advanceAndRun(3_000L)
            assertEquals(2, api.observations.size)
            assertEquals(OptionsReadStatus.Pending, optionsCard().readStatus)
            assertFalse(optionsCard().controlsDisabled)
        }

        // Timing 2: three resync events after the retry starts coalesce into one follow-up read.
        runOptionsModel {
            val retryGate = SuspendGate()
            val followUpGate = SuspendGate()
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1 -> throw httpError(503)
                    2 -> {
                        retryGate.hold()
                        InputObservation(thread, event, disposition = null)
                    }
                    3 -> {
                        followUpGate.hold()
                        InputObservation(thread, event, disposition = TextDisposition.Completed)
                    }
                    else -> error("Unexpected extra read #$reads")
                }
            }

            runStep {
                model.activate(optionsRequest)
                model.activate(optionsRequest)
            }
            assertEquals(1, api.observations.size)

            completeOnExit(retryGate.release, followUpGate.release) {
                scope.advanceAndRun(3_000L)
                assertTrue(retryGate.started.isCompleted)
                assertEquals(2, api.observations.size)

                runStep { repeat(3) { model.onChatChanges(ChatChanges(resync = true)) } }
                assertEquals(2, api.observations.size)

                runStep { retryGate.release.complete(Unit) }
                assertTrue(followUpGate.started.isCompleted)
                assertEquals(3, api.observations.size)
                assertEquals(OptionsReadStatus.Pending, optionsCard().readStatus)

                runStep { followUpGate.release.complete(Unit) }
            }
            scope.advanceAndRun(3_000L)
            assertEquals(3, api.observations.size)
            assertEquals(FollowupState.Sent, optionsCard().followup)
            assertTrue(optionsCard().controlsDisabled)
        }
    }

    @Test
    fun elicitationResyncBurstCoalescesAcrossRetryBackoffAndPreservesOneFollowUpAfterRetryStarts() {
        // Timing 1: three resync events during the 3-second retry delay are covered by the retry.
        runElicitationModel {
            val retryGate = SuspendGate()
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1 -> throw ApiFailure.Network(IOException("offline"))
                    2 -> {
                        retryGate.hold()
                        InputObservation(thread, event, disposition = null)
                    }
                    else -> error("Unexpected extra read #$reads")
                }
            }

            runStep {
                model.activate(formRequest)
                model.activate(formRequest)
            }
            assertEquals(1, api.observations.size)
            assertEquals(ElicitationReadStatus.Loading, formCard().readStatus)
            assertFalse(retryGate.started.isCompleted)

            runStep { repeat(3) { model.onChatChanges(ChatChanges(resync = true)) } }
            assertEquals(1, api.observations.size)

            completeOnExit(retryGate.release) {
                scope.advanceAndRun(3_000L)
                assertTrue(retryGate.started.isCompleted)
                assertEquals(2, api.observations.size)
                runStep { retryGate.release.complete(Unit) }
            }
            scope.advanceAndRun(3_000L)
            assertEquals(2, api.observations.size)
            assertEquals(ElicitationReadStatus.Pending, formCard().readStatus)
            assertFalse(formCard().isCheckingStatus)
        }

        // Timing 2: three resync events after the retry starts coalesce into one follow-up read.
        runElicitationModel {
            val retryGate = SuspendGate()
            val followUpGate = SuspendGate()
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1 -> throw httpError(503)
                    2 -> {
                        retryGate.hold()
                        InputObservation(thread, event, disposition = null)
                    }
                    3 -> {
                        followUpGate.hold()
                        InputObservation(thread, event, disposition = TextDisposition.Completed)
                    }
                    else -> error("Unexpected extra read #$reads")
                }
            }

            runStep {
                model.activate(formRequest)
                model.activate(formRequest)
            }
            assertEquals(1, api.observations.size)

            completeOnExit(retryGate.release, followUpGate.release) {
                scope.advanceAndRun(3_000L)
                assertTrue(retryGate.started.isCompleted)
                assertEquals(2, api.observations.size)

                runStep { repeat(3) { model.onChatChanges(ChatChanges(resync = true)) } }
                assertEquals(2, api.observations.size)

                runStep { retryGate.release.complete(Unit) }
                assertTrue(followUpGate.started.isCompleted)
                assertEquals(3, api.observations.size)
                assertEquals(ElicitationReadStatus.Pending, formCard().readStatus)

                runStep { followUpGate.release.complete(Unit) }
            }
            scope.advanceAndRun(3_000L)
            assertEquals(3, api.observations.size)
            assertEquals(FollowupState.Sent, formCard().entry)
        }
    }

    @Test
    fun optionsDeferredTemporaryFailureWithholdsLoadFailedUntilQueuedFollowUpSettles() =
        runOptionsModel {
            val firstFinalGate = SuspendGate()
            val recoveryFollowUpGate = SuspendGate()
            val secondFinalGate = SuspendGate()
            val failingFollowUpGate = SuspendGate()
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1,
                    2 -> throw ApiFailure.Network(IOException("offline"))
                    3 -> {
                        firstFinalGate.hold()
                        throw ApiFailure.Network(IOException("offline"))
                    }
                    4 -> {
                        recoveryFollowUpGate.hold()
                        InputObservation(thread, event, disposition = null)
                    }
                    5,
                    6 -> throw httpError(503)
                    7 -> {
                        secondFinalGate.hold()
                        throw httpError(503)
                    }
                    8 -> {
                        failingFollowUpGate.hold()
                        throw httpError(503)
                    }
                    9,
                    10 -> throw httpError(503)
                    else -> error("Unexpected extra read #$reads")
                }
            }

            val observedStatuses = mutableListOf<OptionsReadStatus>()
            val collector =
                scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                    model.observe(optionsRequest).collect { observedStatuses += it.readStatus }
                }
            try {
                // Sequence 1: cold load fails 3 attempts with a queued resync, then recovers.
                completeOnExit(firstFinalGate.release, recoveryFollowUpGate.release) {
                    runStep {
                        model.activate(optionsRequest)
                        model.activate(optionsRequest)
                    }
                    assertEquals(1, api.observations.size)
                    scope.advanceAndRun(3_000L)
                    assertEquals(2, api.observations.size)
                    scope.advanceAndRun(3_000L)
                    assertTrue(firstFinalGate.started.isCompleted)
                    assertEquals(3, api.observations.size)

                    optionsResync()
                    runStep { firstFinalGate.release.complete(Unit) }
                    assertTrue(recoveryFollowUpGate.started.isCompleted)
                    assertEquals(4, api.observations.size)
                    val held = optionsCard()
                    assertEquals(OptionsReadStatus.Loading, held.readStatus)
                    assertTrue(held.controlsDisabled)
                    assertFalse(OptionsReadStatus.LoadFailed in observedStatuses)

                    runStep { recoveryFollowUpGate.release.complete(Unit) }
                }
                assertEquals(4, api.observations.size)
                assertEquals(OptionsReadStatus.Pending, optionsCard().readStatus)
                assertFalse(optionsCard().controlsDisabled)
                assertFalse(OptionsReadStatus.LoadFailed in observedStatuses)

                // Sequence 2: loaded card with a selection fails its queued follow-up and keeps
                // the choice ready to submit once all retries settle.
                model.selectOption(optionsRequest, "warm")
                observedStatuses.clear()
                completeOnExit(secondFinalGate.release, failingFollowUpGate.release) {
                    optionsResync()
                    assertEquals(5, api.observations.size)
                    scope.advanceAndRun(3_000L)
                    assertEquals(6, api.observations.size)
                    scope.advanceAndRun(3_000L)
                    assertTrue(secondFinalGate.started.isCompleted)
                    assertEquals(7, api.observations.size)

                    optionsResync()
                    runStep { secondFinalGate.release.complete(Unit) }
                    assertTrue(failingFollowUpGate.started.isCompleted)
                    assertEquals(8, api.observations.size)
                    assertEquals(OptionsReadStatus.Pending, optionsCard().readStatus)
                    assertFalse(OptionsReadStatus.LoadFailed in observedStatuses)

                    runStep { failingFollowUpGate.release.complete(Unit) }
                }
                scope.advanceAndRun(3_000L)
                assertEquals(9, api.observations.size)
                assertFalse(OptionsReadStatus.LoadFailed in observedStatuses)
                scope.advanceAndRun(3_000L)
                assertEquals(10, api.observations.size)
                val failed = optionsCard()
                assertEquals(OptionsReadStatus.LoadFailed, failed.readStatus)
                assertEquals("warm", failed.selectedOption.id)
                assertFalse(failed.controlsDisabled)

                runStep { model.confirm(optionsRequest) }
                assertEquals(FollowupState.Sent, optionsCard().followup)
                assertEquals("warm", optionsCard().selectedOption.id)
                assertEquals(1, api.writes.size)
            } finally {
                collector.cancel()
            }
        }

    @Test
    fun elicitationDeferredTemporaryFailureWithholdsLoadFailedUntilQueuedFollowUpSettles() =
        runElicitationModel {
            val firstFinalGate = SuspendGate()
            val recoveryFollowUpGate = SuspendGate()
            val secondFinalGate = SuspendGate()
            val failingFollowUpGate = SuspendGate()
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1,
                    2 -> throw ApiFailure.Network(IOException("offline"))
                    3 -> {
                        firstFinalGate.hold()
                        throw ApiFailure.Network(IOException("offline"))
                    }
                    4 -> {
                        recoveryFollowUpGate.hold()
                        InputObservation(thread, event, disposition = null)
                    }
                    5,
                    6 -> throw httpError(503)
                    7 -> {
                        secondFinalGate.hold()
                        throw httpError(503)
                    }
                    8 -> {
                        failingFollowUpGate.hold()
                        throw httpError(503)
                    }
                    9,
                    10 -> throw httpError(503)
                    else -> error("Unexpected extra read #$reads")
                }
            }

            val observedStatuses = mutableListOf<ElicitationReadStatus?>()
            val collector =
                scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                    model.observe(formRequest).collect { observedStatuses += it.readStatus }
                }
            try {
                // Sequence 1: cold load fails 3 attempts with a queued resync, then recovers.
                completeOnExit(firstFinalGate.release, recoveryFollowUpGate.release) {
                    runStep {
                        model.activate(formRequest)
                        model.activate(formRequest)
                    }
                    assertEquals(1, api.observations.size)
                    scope.advanceAndRun(3_000L)
                    assertEquals(2, api.observations.size)
                    scope.advanceAndRun(3_000L)
                    assertTrue(firstFinalGate.started.isCompleted)
                    assertEquals(3, api.observations.size)

                    formResync()
                    runStep { firstFinalGate.release.complete(Unit) }
                    assertTrue(recoveryFollowUpGate.started.isCompleted)
                    assertEquals(4, api.observations.size)
                    val held = formCard()
                    assertEquals(ElicitationReadStatus.Loading, held.readStatus)
                    assertTrue(held.isCheckingStatus)
                    assertFalse(model.open(formRequest))
                    assertFalse(ElicitationReadStatus.LoadFailed in observedStatuses)

                    runStep { recoveryFollowUpGate.release.complete(Unit) }
                }
                assertEquals(4, api.observations.size)
                assertEquals(ElicitationReadStatus.Pending, formCard().readStatus)
                assertFalse(formCard().isCheckingStatus)
                assertFalse(ElicitationReadStatus.LoadFailed in observedStatuses)

                // Sequence 2: open form with a draft fails its queued follow-up and keeps the
                // draft ready to submit once all retries settle.
                assertTrue(model.open(formRequest))
                model.edit(formRequest, "name", JsonPrimitive("Ada"))
                observedStatuses.clear()
                completeOnExit(secondFinalGate.release, failingFollowUpGate.release) {
                    formResync()
                    assertEquals(5, api.observations.size)
                    scope.advanceAndRun(3_000L)
                    assertEquals(6, api.observations.size)
                    scope.advanceAndRun(3_000L)
                    assertTrue(secondFinalGate.started.isCompleted)
                    assertEquals(7, api.observations.size)

                    formResync()
                    runStep { secondFinalGate.release.complete(Unit) }
                    assertTrue(failingFollowUpGate.started.isCompleted)
                    assertEquals(8, api.observations.size)
                    assertEquals(ElicitationReadStatus.Pending, formCard().readStatus)
                    assertFalse(ElicitationReadStatus.LoadFailed in observedStatuses)

                    runStep { failingFollowUpGate.release.complete(Unit) }
                }
                scope.advanceAndRun(3_000L)
                assertEquals(9, api.observations.size)
                assertFalse(ElicitationReadStatus.LoadFailed in observedStatuses)
                scope.advanceAndRun(3_000L)
                assertEquals(10, api.observations.size)
                val failed = formCard()
                assertEquals(ElicitationReadStatus.LoadFailed, failed.readStatus)
                val nameInput = checkNotNull(failed.editor?.textInputs?.get("name"))
                assertEquals("Ada", nameInput.state.text.toString())

                runStep { model.submit(formRequest) }
                assertEquals(FollowupState.Sent, formCard().entry)
                assertNull(formCard().editor)
                assertTrue(api.writes.single().prompt.orEmpty().contains(""""name":"Ada""""))
            } finally {
                collector.cancel()
            }
        }

    @Test
    fun optionsQueuedResyncStopsOnAccessLossMissingTargetAndSessionFailure() {
        for (status in listOf(403, 404, 410)) {
            runOptionsModel {
                val gate = SuspendGate()
                api.observe = { _, _ ->
                    gate.hold()
                    throw httpError(status)
                }
                completeOnExit(gate.release) {
                    runStep { model.activate(optionsRequest) }
                    assertTrue(gate.started.isCompleted)
                    optionsResync()
                    runStep { gate.release.complete(Unit) }
                }
                scope.advanceUntilIdle()
                assertEquals(1, api.observations.size)
                assertTrue(optionsCard().isUnavailable)
                assertTrue(optionsCard().controlsDisabled)
            }
        }

        val sessionErrors =
            listOf(
                httpError(401),
                ApiFailure.Unauthenticated(),
                ApiFailure.UpdateRequired(RequiredUpdate("0.4.0")),
            )
        for (failure in sessionErrors) {
            runOptionsModel(onSessionFailure = null) {
                val gate = SuspendGate()
                api.observe = { _, _ ->
                    gate.hold()
                    throw failure
                }
                completeOnExit(gate.release) {
                    runStep { model.activate(optionsRequest) }
                    assertTrue(gate.started.isCompleted)
                    optionsResync()
                    runStep { gate.release.complete(Unit) }
                }
                scope.advanceUntilIdle()
                assertEquals(1, api.observations.size)
                assertEquals(1, sessionFailures.size)
                assertEquals(OptionsReadStatus.Loading, optionsCard().readStatus)
                assertTrue(optionsCard().controlsDisabled)
            }
        }
    }

    @Test
    fun elicitationQueuedResyncStopsOnAccessLossMissingTargetAndSessionFailure() {
        for (status in listOf(403, 404, 410)) {
            runElicitationModel {
                activateReady(formRequest)
                assertTrue(model.open(formRequest))
                model.edit(formRequest, "name", JsonPrimitive("Ada"))
                val input = checkNotNull(formCard().editor?.textInputs?.get("name"))
                val gate = SuspendGate()
                api.observe = { _, _ ->
                    gate.hold()
                    throw httpError(status)
                }
                completeOnExit(gate.release) {
                    formResync()
                    assertTrue(gate.started.isCompleted)
                    formResync()
                    runStep { gate.release.complete(Unit) }
                }
                scope.advanceUntilIdle()
                assertEquals(2, api.observations.size)
                assertTrue(formCard().isUnavailable)
                assertNull(formCard().editor)
                assertEquals("", input.state.text.toString())
            }
        }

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
    fun optionsDuplicateVisibilityRetryAfterAndCancelOnDismissalSubmissionOrReceipt() {
        // Duplicate mount preserves Retry-After across one unmount; final unmount cancels it.
        runOptionsModel {
            val retryGate = SuspendGate()
            var cancelled = false
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1 -> throw httpError(429, retryAfter = 7)
                    else -> {
                        try {
                            retryGate.hold()
                            InputObservation(thread, event, disposition = null)
                        } catch (error: CancellationException) {
                            cancelled = true
                            throw error
                        }
                    }
                }
            }
            completeOnExit(retryGate.release) {
                runStep {
                    model.activate(optionsRequest)
                    model.activate(optionsRequest)
                }
                assertEquals(1, api.observations.size)
                model.deactivate(optionsRequest)
                scope.advanceAndRun(6_999L)
                assertEquals(1, api.observations.size)
                scope.advanceAndRun(1L)
                assertTrue(retryGate.started.isCompleted)
                assertEquals(2, api.observations.size)

                runStep { model.deactivate(optionsRequest) }
                assertTrue(cancelled)
            }
            scope.advanceUntilIdle()
            assertEquals(2, api.observations.size)
        }

        // Confirm cancels a held queued follow-up read and submits the selected choice.
        runOptionsModel {
            val thirdGate = SuspendGate()
            val followUpGate = SuspendGate()
            var followUpCancelled = false
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1 -> InputObservation(thread, event, disposition = null)
                    2,
                    3 -> throw httpError(503)
                    4 -> {
                        thirdGate.hold()
                        throw httpError(503)
                    }
                    else -> {
                        try {
                            followUpGate.hold()
                            InputObservation(thread, event, disposition = null)
                        } catch (error: CancellationException) {
                            followUpCancelled = true
                            throw error
                        }
                    }
                }
            }
            completeOnExit(thirdGate.release, followUpGate.release) {
                runStep { model.activate(optionsRequest) }
                model.selectOption(optionsRequest, "warm")
                optionsResync()
                scope.advanceAndRun(3_000L)
                scope.advanceAndRun(3_000L)
                assertTrue(thirdGate.started.isCompleted)
                optionsResync()
                runStep { thirdGate.release.complete(Unit) }
                assertTrue(followUpGate.started.isCompleted)

                runStep { model.confirm(optionsRequest) }
                assertTrue(followUpCancelled)
                assertEquals(FollowupState.Sent, optionsCard().followup)
                assertEquals("warm", optionsCard().selectedOption.id)
                assertEquals(1, api.writes.size)
            }
        }

        // A transcript receipt in history cancels an in-flight status read immediately.
        runOptionsModel {
            val readGate = SuspendGate()
            var cancelled = false
            api.observe = { thread, event ->
                try {
                    readGate.hold()
                    InputObservation(thread, event, disposition = null)
                } catch (error: CancellationException) {
                    cancelled = true
                    throw error
                }
            }
            completeOnExit(readGate.release) {
                runStep { model.activate(optionsRequest) }
                assertTrue(readGate.started.isCompleted)
                optionsResync()

                val receipt = historyWithInput(optionsRequest.threadId, optionsRequest.requestId)
                runStep { history.value = receipt }
                assertTrue(cancelled)
                assertEquals(FollowupState.Sent, optionsCard().followup)
            }
            scope.advanceUntilIdle()
            assertEquals(1, api.observations.size)
        }
    }

    @Test
    fun elicitationDuplicateVisibilityRetryAfterAndCancelOnDismissalSubmissionOrReceipt() {
        // Duplicate mount preserves Retry-After across one unmount; final unmount cancels it.
        runElicitationModel {
            val retryGate = SuspendGate()
            var cancelled = false
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1 -> throw httpError(429, retryAfter = 7)
                    else -> {
                        try {
                            retryGate.hold()
                            InputObservation(thread, event, disposition = null)
                        } catch (error: CancellationException) {
                            cancelled = true
                            throw error
                        }
                    }
                }
            }
            completeOnExit(retryGate.release) {
                runStep {
                    model.activate(formRequest)
                    model.activate(formRequest)
                }
                assertEquals(1, api.observations.size)
                model.deactivate(formRequest)
                scope.advanceAndRun(6_999L)
                assertEquals(1, api.observations.size)
                scope.advanceAndRun(1L)
                assertTrue(retryGate.started.isCompleted)
                assertEquals(2, api.observations.size)

                runStep { model.deactivate(formRequest) }
                assertTrue(cancelled)
            }
            scope.advanceUntilIdle()
            assertEquals(2, api.observations.size)
        }

        // Submit cancels a held queued follow-up read and sends the form draft.
        runElicitationModel {
            val thirdGate = SuspendGate()
            val followUpGate = SuspendGate()
            var followUpCancelled = false
            var reads = 0
            api.observe = { thread, event ->
                when (++reads) {
                    1 -> InputObservation(thread, event, disposition = null)
                    2,
                    3 -> throw httpError(503)
                    4 -> {
                        thirdGate.hold()
                        throw httpError(503)
                    }
                    else -> {
                        try {
                            followUpGate.hold()
                            InputObservation(thread, event, disposition = null)
                        } catch (error: CancellationException) {
                            followUpCancelled = true
                            throw error
                        }
                    }
                }
            }
            completeOnExit(thirdGate.release, followUpGate.release) {
                activateReady(formRequest)
                assertTrue(model.open(formRequest))
                model.edit(formRequest, "name", JsonPrimitive("Ada"))
                formResync()
                scope.advanceAndRun(3_000L)
                scope.advanceAndRun(3_000L)
                assertTrue(thirdGate.started.isCompleted)
                formResync()
                runStep { thirdGate.release.complete(Unit) }
                assertTrue(followUpGate.started.isCompleted)

                runStep { model.submit(formRequest) }
                assertTrue(followUpCancelled)
                assertEquals(FollowupState.Sent, formCard().entry)
                assertNull(formCard().editor)
                assertTrue(api.writes.single().prompt.orEmpty().contains(""""name":"Ada""""))
            }
        }

        // A transcript receipt in history cancels an in-flight status read and closes the editor.
        runElicitationModel {
            activateReady(formRequest)
            assertTrue(model.open(formRequest))
            model.edit(formRequest, "name", JsonPrimitive("Ada"))
            val readGate = SuspendGate()
            var cancelled = false
            api.observe = { thread, event ->
                try {
                    readGate.hold()
                    InputObservation(thread, event, disposition = null)
                } catch (error: CancellationException) {
                    cancelled = true
                    throw error
                }
            }
            completeOnExit(readGate.release) {
                formResync()
                assertTrue(readGate.started.isCompleted)
                formResync()

                val receipt = historyWithInput(formRequest.threadId, formRequest.requestId)
                runStep { history.value = receipt }
                assertTrue(cancelled)
                assertEquals(FollowupState.Sent, formCard().entry)
                assertNull(formCard().editor)
            }
            scope.advanceUntilIdle()
            assertEquals(2, api.observations.size)
        }
    }
}
