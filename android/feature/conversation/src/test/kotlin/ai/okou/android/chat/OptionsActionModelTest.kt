package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OptionsActionModelTest {
    private val request = optionsFixtureRequest()
    private val fixture = OptionsSelectionFixture(request)

    private suspend fun OptionsModelFixture.card(
        r: OptionsActionRequest = request,
    ) = model.observe(r).first()

    private fun OptionsModelFixture.activateAndRun(
        r: OptionsActionRequest = request,
    ) = runStep { model.activate(r) }

    private fun OptionsModelFixture.confirmAndRun() = runStep {
        model.confirm(request)
    }

    private fun OptionsModelFixture.resyncAndRun() = runStep {
        model.onChatChanges(ChatChanges(resync = true))
    }

    @Test
    fun observeInput404MarksCardUnavailableAndResyncCanRecover() = runOptionsModel {
        var failNotFound = true
        continuation.observe = {
            if (failNotFound) throw httpError(404, message = "Not found")
            null
        }
        activateAndRun()
        assertEquals(listOf(request.threadId to request.requestId), continuation.observations)
        assertTrue(card().isUnavailable)
        assertTrue(card().controlsDisabled)

        failNotFound = false
        resyncAndRun()
        assertFalse(card().isUnavailable)
        assertEquals(OptionsReadStatus.Pending, card().readStatus)
    }

    @Test
    fun accessLossDiscardsQueuedReadsAndSelectionUntilAuthorizedAgain() = runOptionsModel {
        activateAndRun()
        model.selectOption(request, "warm")
        val gate = CompletableDeferred<FollowupState?>()
        continuation.observe = { gate.await() }
        resyncAndRun()
        model.onChatChanges(ChatChanges(resync = true))
        runStep { gate.completeExceptionally(httpError(403)) }
        assertEquals(2, continuation.observations.size)
        assertTrue(card().isUnavailable)

        continuation.observe = { throw ApiFailure.Network(IOException("offline")) }
        model.onChatChanges(ChatChanges(resync = true))
        scope.advanceUntilIdle()
        assertTrue(card().isUnavailable)
        model.selectOption(request, "warm")
        confirmAndRun()
        assertTrue(continuation.writes.isEmpty())

        continuation.observe = { null }
        resyncAndRun()
        assertFalse(card().controlsDisabled)
        assertEquals("direct", card().selectedOption.id)
    }

    @Test
    fun retryAfterRespectsDuplicateCardsAndStopsWhenLastCardLeaves() = runOptionsModel {
        continuation.observe = { throw httpError(429, retryAfter = 7) }
        model.activate(request)
        activateAndRun()
        model.deactivate(request)
        scope.advanceTimeBy(7_000)
        assertEquals(1, continuation.observations.size)
        runCurrent()
        assertEquals(2, continuation.observations.size)
        model.deactivate(request)

        continuation.observe = { null }
        scope.advanceAndRun(7_000)
        assertEquals(2, continuation.observations.size)

        activateAndRun()
        assertFalse(card().controlsDisabled)
        scope.advanceUntilIdle()
        assertEquals(3, continuation.observations.size)
    }

    @Test
    fun observeInputAlreadySubmittedLocksCardWithFallbackLabel() = runOptionsModel {
        continuation.observe = {
            FollowupState.Sent
        }
        activateAndRun()
        val settled = card()
        assertTrue(settled.isSettled)
        assertEquals(FollowupState.Sent, settled.followup)
        assertNull(settled.confirmedLabel)
        assertTrue(settled.controlsDisabled)
    }

    @Test
    fun observeInputReadFailureKeepsControlsInteractiveForIdempotentConfirm() = runOptionsModel {
        continuation.observe = { throw ApiFailure.Network(IOException("offline")) }
        activateAndRun()
        repeat(2) { retry ->
            scope.advanceTimeBy(3_000)
            assertEquals(retry + 1, continuation.observations.size)
            // Collecting observe().first() here lets the retry due at this instant run.
            assertEquals(OptionsReadStatus.Loading, model.currentCard(request).readStatus)
            runCurrent()
        }
        assertEquals(3, continuation.observations.size)
        val failed = card()
        assertEquals(OptionsReadStatus.LoadFailed, failed.readStatus)
        assertFalse(failed.controlsDisabled)

        model.selectOption(request, "warm")
        confirmAndRun()
        val confirmed = card()
        assertEquals(FollowupState.Sent, confirmed.followup)
        assertEquals("warm", confirmed.selectedOption.id)
        assertEquals("Warm intro", confirmed.confirmedLabel)
        assertEquals(listOf(request.threadId), accepted)
        val sent = continuation.writes.single()
        assertEquals(request.threadId, sent.threadId)
        assertEquals(request.requestId, sent.actionId)
        assertEquals(request.requestId, sent.sortEventId)
        assertEquals(fixture.warmPrompt, sent.prompt)
        assertEquals(
            questionAnswerDocument(fixture.warmPrompt, fixture.visibleAnswer),
            sent.userMessage,
        )
    }

    @Test
    fun passiveTranscriptReceiptSkipsStatusApiAndLocksConfirmedOption() = runOptionsModel {
        val transcript =
            recordTranscript(
                fixture.promptRow(
                    id = HISTORY_RUN,
                    run = HISTORY_RUN,
                    revokesId = request.requestId,
                    parts = fixture.part("text", fixture.warmPrompt),
                ),
            )

        activateAndRun()
        val settled = card()
        assertAllTrue(continuation.observations.isEmpty(), settled.isSettled)
        assertEquals(FollowupState.Sent, settled.followup)
        assertEquals("warm", settled.selectedOption.id)
        assertEquals("Warm intro", settled.confirmedLabel)
        assertEquals(fixture.warmPrompt, transcript.messages.single().blocks.userSummaryText())
    }

    private suspend fun OptionsModelFixture.reopenAfterReceipt(
        event: HistoryEvent,
        expected: FollowupState,
    ): HistoryTranscript {
        activateAndRun()
        model.selectOption(request, "warm")
        confirmAndRun()
        assertEquals("Warm intro", card().confirmedLabel)

        val transcript =
            recordTranscript(
                fixture.promptRow(parts = "${fixture.metadata},${fixture.answer}"),
                event,
            )
        model.deactivate(request)
        activateAndRun()
        val reopened = card()
        assertEquals(expected, reopened.followup)
        assertEquals("direct", reopened.selectedOption.id)
        assertNull(reopened.confirmedLabel)
        assertTrue(reopened.controlsDisabled)

        val fresh = OptionsActionModel(continuation, history, {}, { throw it }, scope)
        try {
            assertEquals(fresh.currentCard(request), reopened)
            assertEquals(fresh.textSnapshot(request.threadId), model.textSnapshot(request.threadId))
        } finally {
            fresh.clear()
        }
        return transcript
    }

    @Test
    fun revokedTranscriptEventClearsSelectionAndShowsRevokedReceipt() = runOptionsModel {
        val transcript =
            reopenAfterReceipt(
                revokeRow("ffffffff-ffff-4fff-8fff-ffffffffffff", 2L, request.requestId),
                FollowupState.Revoked,
            )
        assertAllTrue(transcript.optionsSelections.isEmpty(), transcript.messages.isEmpty())
    }

    @Test
    fun rejectionReplacesStructuredConfirmationWithoutKeepingTheSelection() = runOptionsModel {
        val transcript =
            reopenAfterReceipt(
                fixture.promptRow(
                    id = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                    seq = 2L,
                    revokesId = request.requestId,
                    type = "input.rejected",
                    parts = "${fixture.metadata},${fixture.answer}",
                ),
                FollowupState.Rejected,
            )
        assertTrue(transcript.optionsSelections.isEmpty())
        val rejected = transcript.messages.single()
        assertTrue(rejected.rejected)
        assertEquals(fixture.visibleAnswer, rejected.blocks.userSummaryText())
    }

    @Test
    fun sessionFailuresForwardToCallbackWithoutMarkingCardFailed() =
        runOptionsModel(expectSessionFailure = true) {
            continuation.onSend = { throw ApiFailure.Unauthenticated() }
            activateAndRun()
            confirmAndRun()
            assertEquals(1, sessionFailures.size)
            assertEquals(FollowupState.Idle, card().followup)
        }

    @Test
    fun readSessionFailureForwardsToCallbackWithoutUnlockingControls() =
        runOptionsModel(expectSessionFailure = true) {
            continuation.observe = { throw ApiFailure.Unauthenticated() }
            activateAndRun()
            assertEquals(1, sessionFailures.size)
            assertEquals(OptionsReadStatus.Loading, card().readStatus)
            assertTrue(card().controlsDisabled)
        }

    @Test
    fun authoritativeTranscriptSelectionOverridesOptimisticLocalChoice() = runOptionsModel {
        activateAndRun()
        confirmAndRun()
        assertEquals("direct", card().selectedOption.id)
        assertEquals("Direct pitch", card().confirmedLabel)

        runStep {
            recordTranscript(fixture.promptRow(parts = "${fixture.metadata},${fixture.answer}"))
        }
        val reconciled = card()
        assertEquals("warm", reconciled.selectedOption.id)
        assertEquals("Warm intro", reconciled.confirmedLabel)
    }

    private fun OptionsModelFixture.recordTranscript(
        vararg rows: HistoryEvent,
    ): HistoryTranscript {
        val transcript = projectEvents(rows.toList(), threadId = request.threadId)
        history.value = ConversationUiState(testConfirmedChat(request.threadId), transcript)
        return transcript
    }

    private fun revokeRow(id: String, seq: Long, revokesId: String): HistoryEvent =
        testHistoryEvent(
            id = id,
            seq = seq,
            thread = request.threadId,
            type = "control.revoke",
            payload = "{}",
            run = null,
            revoke = revokesId,
        )
}
