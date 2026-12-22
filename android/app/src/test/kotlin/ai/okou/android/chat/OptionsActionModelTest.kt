package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.HISTORY_RUN
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.historyEventWire
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OptionsActionModelTest {
    private val request = optionsFixtureRequest()
    private val warmPrompt =
        formatChatOptionsSelectionMessage(
            request.requestId,
            request.payload.title,
            "warm",
            "Warm intro",
        )
    private val visibleAnswer = "${request.payload.title}\nWarm intro"

    private fun part(type: String, text: String) =
        """{"type":"$type","text":${JsonPrimitive(text)}}"""

    private val metadata = part("additional_info", warmPrompt)
    private val answer = part("text", visibleAnswer)

    private inner class Env(
        val scope: TestScope,
        val api: RecordingChatComposerService,
        val model: OptionsActionModel,
        val history: MutableStateFlow<ConversationUiState>,
        val accepted: List<String>,
    ) {
        fun runCurrent() = scope.runCurrent()

        suspend fun card(r: OptionsActionRequest = request) = model.observe(r).first()
    }

    private fun runWithModel(
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        block: suspend Env.() -> Unit,
    ) {
        val api = RecordingChatComposerService()
        val history = MutableStateFlow(ConversationUiState())
        val accepted = mutableListOf<String>()
        runActionCardModelTest(
            key = "options",
            build = { scope ->
                ConversationActionCardStores(
                    optionsActions =
                        OptionsActionModel(
                            api,
                            history,
                            { accepted += it },
                            onSessionFailure,
                            scope,
                        ),
                )
            },
        ) { cards ->
            Env(this, api, checkNotNull(cards.optionsActions), history, accepted).block()
        }
    }

    @Test
    fun activateChecksInputStatusAndUnlocksControlsWhenPending() = runWithModel {
        val gate = CompletableDeferred<Unit>()
        api.observe = { thread, event ->
            gate.await()
            InputObservation(thread, event, disposition = null)
        }
        model.activate(request)
        runCurrent()
        val loading = card()
        assertEquals(OptionsReadStatus.Loading, loading.readStatus)
        assertTrue(loading.controlsDisabled)

        gate.complete(Unit)
        runCurrent()
        val pending = card()
        assertEquals(OptionsReadStatus.Pending, pending.readStatus)
        assertFalse(pending.controlsDisabled)
        assertEquals("direct", pending.selectedOption.id)
        assertEquals(listOf(request.threadId to request.requestId), api.observations)
    }

    @Test
    fun observeInput404MarksCardUnavailableAndResyncCanRecover() = runWithModel {
        var failNotFound = true
        api.observe = { thread, event ->
            if (failNotFound) throw ApiFailure.Http(404, null, "Not found", null)
            InputObservation(thread, event, disposition = null)
        }
        model.activate(request)
        runCurrent()
        assertTrue(card().isUnavailable)
        assertTrue(card().controlsDisabled)

        failNotFound = false
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        assertFalse(card().isUnavailable)
        assertEquals(OptionsReadStatus.Pending, card().readStatus)
    }

    @Test
    fun accessLossDiscardsQueuedReadsAndSelectionUntilAuthorizedAgain() = runWithModel {
        model.activate(request)
        runCurrent()
        model.selectOption(request, "warm")
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        model.onChatChanges(ChatChanges(resync = true))
        gate.completeExceptionally(ApiFailure.Http(403, null, null, null))
        runCurrent()
        assertEquals(2, api.observations.size)
        assertTrue(card().isUnavailable)

        api.observe = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        model.onChatChanges(ChatChanges(resync = true))
        scope.advanceUntilIdle()
        assertTrue(card().isUnavailable)
        model.selectOption(request, "warm")
        model.confirm(request)
        runCurrent()
        assertTrue(api.writes.isEmpty())

        api.observe = { thread, event -> InputObservation(thread, event, null) }
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        assertFalse(card().controlsDisabled)
        assertEquals("direct", card().selectedOption.id)
    }

    @Test
    fun retryAfterRespectsDuplicateCardsAndStopsWhenLastCardLeaves() = runWithModel {
        api.observe = { _, _ -> throw ApiFailure.Http(429, null, null, 7) }
        model.activate(request)
        model.activate(request)
        runCurrent()
        model.deactivate(request)
        scope.advanceTimeBy(7_000)
        assertEquals(1, api.observations.size)
        runCurrent()
        assertEquals(2, api.observations.size)
        model.deactivate(request)

        api.observe = { thread, event -> InputObservation(thread, event, null) }
        model.activate(request)
        runCurrent()
        assertFalse(card().controlsDisabled)
        scope.advanceUntilIdle()
        assertEquals(3, api.observations.size)
    }

    @Test
    fun observeInputAlreadySubmittedLocksCardWithFallbackLabel() = runWithModel {
        api.observe = { thread, event ->
            InputObservation(thread, event, disposition = TextDisposition.Completed)
        }
        model.activate(request)
        runCurrent()
        val settled = card()
        assertTrue(settled.isSettled)
        assertEquals(FollowupState.Sent, settled.followup)
        assertNull(settled.confirmedLabel)
        assertTrue(settled.controlsDisabled)
    }

    @Test
    fun observeInputReadFailureKeepsControlsInteractiveForIdempotentConfirm() = runWithModel {
        api.observe = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        model.activate(request)
        runCurrent()
        repeat(2) { retry ->
            scope.advanceTimeBy(3_000)
            assertEquals(retry + 1, api.observations.size)
            assertEquals(OptionsReadStatus.Loading, card().readStatus)
            runCurrent()
        }
        assertEquals(3, api.observations.size)
        val failed = card()
        assertEquals(OptionsReadStatus.LoadFailed, failed.readStatus)
        assertFalse(failed.controlsDisabled)

        model.selectOption(request, "warm")
        model.confirm(request)
        runCurrent()
        val confirmed = card()
        assertEquals(FollowupState.Sent, confirmed.followup)
        assertEquals("warm", confirmed.selectedOption.id)
        assertEquals("Warm intro", confirmed.confirmedLabel)
        assertEquals(listOf(request.threadId), accepted)
    }

    @Test
    fun passiveTranscriptReceiptSkipsStatusApiAndLocksConfirmedOption() = runWithModel {
        val transcript =
            projectHistory(
                checkpoint(
                    promptRow(
                        id = HISTORY_RUN,
                        run = HISTORY_RUN,
                        revokesId = request.requestId,
                        parts = part("text", warmPrompt),
                    ),
                ),
            )
        history.value = uiStateWithTranscript(request.threadId, transcript)

        model.activate(request)
        runCurrent()
        val settled = card()
        assertTrue(api.observations.isEmpty())
        assertTrue(settled.isSettled)
        assertEquals(FollowupState.Sent, settled.followup)
        assertEquals("warm", settled.selectedOption.id)
        assertEquals("Warm intro", settled.confirmedLabel)
        assertEquals(warmPrompt, transcript.messages.single().blocks.userSummaryText())
    }

    @Test
    fun webReplacementRestoresPreviewAndReadableAnswerWithTrailingMetadata() = runWithModel {
        val row =
            promptRow(
                id = HISTORY_RUN,
                run = HISTORY_RUN,
                revokesId = request.requestId,
                parts = "$metadata,$answer,${part("additional_info", "Presentation preferences")}",
            )
        val transcript = projectHistory(checkpoint(row))
        history.value = uiStateWithTranscript(request.threadId, transcript)
        model.activate(request)
        runCurrent()
        val settled = card()
        assertEquals(request.payload.options[1], settled.selectedOption)
        assertEquals("Warm intro", settled.confirmedLabel)
        assertTrue(settled.controlsDisabled)
        model.confirm(request)
        runCurrent()
        assertTrue(api.writes.isEmpty())

        val message = transcript.messages.single()
        assertEquals(
            HistoryQuestionAnswerItem("warm", request.payload.title, listOf("Warm intro")),
            message.blocks.single().questionAnswer?.items?.single(),
        )
        assertEquals(visibleAnswer, message.blocks.userSummaryText())
        assertTrue(message.eligibleForConversationShare(transcript))
        val hits =
            conversationFindResults(
                messages = transcript.messages,
                rows = listOf(row),
                artifactCards = false,
                imageNames = emptyMap(),
                keyword = "Warm intro",
            )
        assertEquals(row.id, hits.single().id)
    }

    @Test
    fun unrelatedOrMalformedContextLeavesOrdinaryTextAlone() {
        val wrongId = warmPrompt.replace(request.requestId, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
        for (context in listOf(wrongId, warmPrompt.replace("\"warm\"", "{"))) {
            val row = promptRow(parts = "${part("additional_info", context)},$answer")
            val transcript = projectHistory(checkpoint(row))
            assertTrue(transcript.optionsSelections.isEmpty())
            assertEquals(HistoryBlockKind.Text, transcript.messages.single().blocks.single().kind)
            assertEquals(visibleAnswer, transcript.messages.single().blocks.userSummaryText())
        }
    }

    @Test
    fun receiptDoesNotRestyleMismatchedOrNonAdjacentProse() {
        val edited = part("text", "Ordinary text")
        val other = part("additional_info", "Other context")
        for (parts in listOf("$metadata,$edited", "$metadata,$other,$answer")) {
            val transcript = projectHistory(checkpoint(promptRow(parts = parts)))
            assertEquals("warm", transcript.optionsSelections[request.requestId]?.optionId)
            assertEquals(HistoryBlockKind.Text, transcript.messages.single().blocks.single().kind)
        }
    }

    @Test
    fun revokedTranscriptEventClearsSelectionAndShowsRevokedReceipt() = runWithModel {
        val transcript =
            projectHistory(
                checkpoint(
                    promptRow(parts = "$metadata,$answer"),
                    revokeRow(
                        id = "ffffffff-ffff-4fff-8fff-ffffffffffff",
                        seq = 2L,
                        revokesId = request.requestId,
                    ),
                ),
            )
        assertTrue(transcript.optionsSelections.isEmpty())
        assertTrue(transcript.messages.isEmpty())
        history.value = uiStateWithTranscript(request.threadId, transcript)

        model.activate(request)
        runCurrent()
        val revoked = card()
        assertEquals(FollowupState.Revoked, revoked.followup)
        assertNull(revoked.confirmedLabel)
        assertTrue(revoked.controlsDisabled)
    }

    @Test
    fun rejectionReplacesStructuredConfirmationWithoutKeepingTheSelection() = runWithModel {
        val transcript =
            projectHistory(
                checkpoint(
                    promptRow(parts = "$metadata,$answer"),
                    promptRow(
                        id = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                        seq = 2L,
                        revokesId = request.requestId,
                        type = "input.rejected",
                        parts = "$metadata,$answer",
                    ),
                ),
            )
        history.value = uiStateWithTranscript(request.threadId, transcript)
        model.activate(request)
        runCurrent()
        assertTrue(transcript.optionsSelections.isEmpty())
        val rejected = transcript.messages.single()
        assertTrue(rejected.rejected)
        assertEquals(visibleAnswer, rejected.blocks.userSummaryText())
        assertEquals(FollowupState.Rejected, card().followup)
        assertNull(card().confirmedLabel)
        assertTrue(card().controlsDisabled)
    }

    @Test
    fun confirmUsesDeterministicIdsRejectsDuplicateTapsAndRetriesAfterFailure() = runWithModel {
        val gate = CompletableDeferred<Unit>()
        var failNext = true
        api.send = {
            gate.await()
            if (failNext) throw ApiFailure.Network(IOException("timeout"))
        }
        model.activate(request)
        runCurrent()
        model.selectOption(request, "warm")
        model.confirm(request)
        model.confirm(request)
        model.selectOption(request, "direct")
        runCurrent()
        assertEquals(FollowupState.Sending, card().followup)
        assertEquals("warm", card().selectedOption.id)
        assertEquals(1, api.writes.size)

        model.deactivate(request)
        gate.complete(Unit)
        runCurrent()
        model.activate(request)
        runCurrent()
        assertEquals(FollowupState.Failed, card().followup)
        assertEquals("warm", card().selectedOption.id)
        assertFalse(card().controlsDisabled)

        failNext = false
        model.confirm(request)
        runCurrent()
        val confirmed = card()
        assertEquals(FollowupState.Sent, confirmed.followup)
        assertEquals("Warm intro", confirmed.confirmedLabel)
        assertEquals(2, api.writes.size)
        val sent = api.writes.last()
        assertEquals(request.requestId, sent.clientEventId)
        assertEquals(request.requestId, sent.chatThreadSortEventId)
        assertEquals(warmPrompt, sent.prompt)
        assertEquals(
            Json.parseToJsonElement("""{"version":1,"parts":[$metadata,$answer]}"""),
            Json.encodeToJsonElement(SendRequestVariant1UserMessage.serializer(), sent.userMessage),
        )
    }

    @Test
    fun sessionFailuresForwardToCallbackWithoutMarkingCardFailed() {
        val sessionErrors = mutableListOf<ApiFailure>()
        runWithModel(onSessionFailure = { sessionErrors += it }) {
            api.send = { throw ApiFailure.Unauthenticated() }
            model.activate(request)
            runCurrent()
            model.confirm(request)
            runCurrent()
            assertEquals(1, sessionErrors.size)
            assertEquals(FollowupState.Idle, card().followup)
        }
    }

    @Test
    fun readSessionFailureForwardsToCallbackWithoutUnlockingControls() {
        val sessionErrors = mutableListOf<ApiFailure>()
        runWithModel(onSessionFailure = { sessionErrors += it }) {
            api.observe = { _, _ -> throw ApiFailure.Unauthenticated() }
            model.activate(request)
            runCurrent()
            assertEquals(1, sessionErrors.size)
            assertEquals(OptionsReadStatus.Loading, card().readStatus)
            assertTrue(card().controlsDisabled)
        }
    }

    @Test
    fun confirmCancelsInFlightStatusResyncAndSubmitsSelectedOption() = runWithModel {
        val resyncGate = CompletableDeferred<Unit>()
        var failFirstRead = true
        api.observe = { thread, event ->
            if (failFirstRead) {
                failFirstRead = false
                throw ApiFailure.IncompatibleResponse()
            }
            resyncGate.await()
            InputObservation(thread, event, disposition = null)
        }
        model.activate(request)
        runCurrent()
        assertEquals(OptionsReadStatus.LoadFailed, card().readStatus)

        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        assertEquals(2, api.observations.size)

        model.selectOption(request, "warm")
        model.confirm(request)
        runCurrent()
        val confirmed = card()
        assertEquals(FollowupState.Sent, confirmed.followup)
        assertEquals("warm", confirmed.selectedOption.id)
        assertEquals("Warm intro", confirmed.confirmedLabel)
        assertEquals(1, api.writes.size)
        resyncGate.complete(Unit)
        runCurrent()
        assertEquals(FollowupState.Sent, card().followup)
    }

    @Test
    fun replyCopyUsesEachFenceSelectionAndReplayedReceiptWithoutActivatingOtherCards() =
        runWithModel {
            val thread = request.threadId
            val message =
                HistoryMessage(
                    "reply",
                    HISTORY_RUN,
                    HistoryRole.Assistant,
                    listOf(
                        HistoryBlock(
                            HistoryBlockKind.Text,
                            "Choose\n\n$PlanOptionsFence\n\nThen\n\n$PlanOptionsFence\n\nEnd",
                        ),
                    ),
                )
            val second = checkNotNull(parseOptionsFence(PlanOptionsJson, thread, "reply/0", 1))
            suspend fun copy() =
                listOf(message).copyText("Image", null, null, model.textSnapshot(thread))
            val brief = "Plan\nBrief\nFirst preview"
            val bothBrief = "Choose\n\n$brief\n\nThen\n\n$brief\n\nEnd"
            assertEquals(bothBrief, copy())
            assertTrue(api.observations.isEmpty())

            model.activate(second)
            runCurrent()
            model.selectOption(second, "two")
            assertEquals("Choose\n\n$brief\n\nThen\n\nPlan\nLong\nHidden detail\n\nEnd", copy())
            val selection =
                formatChatOptionsSelectionMessage(second.requestId, "Plan", "one", "Brief")
            val parts = part("additional_info", selection) + "," + part("text", "Plan\nBrief")
            val transcript =
                projectHistory(checkpoint(promptRow(id = second.requestId, parts = parts)))
            history.value = uiStateWithTranscript(thread, transcript)
            assertEquals(bothBrief, copy())
            assertEquals(listOf(thread to second.requestId), api.observations)
        }

    @Test
    fun inlineOptionsCopyMatchesTheCardWhenRevocationArrivesBeforeThePrompt() = runWithModel {
        val thread = request.threadId
        val inline = checkNotNull(parseOptionsFence(PlanOptionsJson, thread, "reply/0", 0))
        api.observe = { chat, event -> InputObservation(chat, event, TextDisposition.Revoked) }
        model.activate(inline)
        runCurrent()

        // The transcript has received the prompt, but not yet its revocation.
        val selection = formatChatOptionsSelectionMessage(inline.requestId, "Plan", "two", "Long")
        val parts = part("additional_info", selection) + "," + part("text", "Plan\nLong")
        val transcript = projectHistory(checkpoint(promptRow(id = inline.requestId, parts = parts)))
        history.value = uiStateWithTranscript(thread, transcript)
        val visible = card(inline)
        assertEquals(FollowupState.Revoked, visible.followup)
        assertEquals("Brief", visible.selectedOption.label)
        assertEquals(
            "Plan\nBrief\nFirst preview",
            conversationMarkdownForCopy(
                PlanOptionsFence,
                "Image",
                messageKey = "reply/0",
                optionsText = model.textSnapshot(thread),
            ),
        )
    }

    @Test
    fun unavailableInlineOptionsLeaveOnlyTheSurroundingReplyText() = runWithModel {
        val inline =
            checkNotNull(parseOptionsFence(PlanOptionsJson, request.threadId, "reply/0", 0))
        api.observe = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
        model.activate(inline)
        runCurrent()
        val copy =
            conversationMarkdownForCopy(
                "Choose\n\n$PlanOptionsFence",
                "Image",
                messageKey = "reply/0",
                optionsText = model.textSnapshot(request.threadId),
            )
        assertEquals("Choose", copy)
        assertEquals(1, api.observations.size)
    }

    @Test
    fun authoritativeTranscriptSelectionOverridesOptimisticLocalChoice() = runWithModel {
        model.activate(request)
        runCurrent()
        model.confirm(request)
        runCurrent()
        assertEquals("direct", card().selectedOption.id)
        assertEquals("Direct pitch", card().confirmedLabel)

        val transcript = projectHistory(checkpoint(promptRow(parts = "$metadata,$answer")))
        history.value = uiStateWithTranscript(request.threadId, transcript)
        runCurrent()
        val reconciled = card()
        assertEquals("warm", reconciled.selectedOption.id)
        assertEquals("Warm intro", reconciled.confirmedLabel)
    }

    private fun checkpoint(vararg rows: HistoryEvent): HistoryCheckpoint =
        HistoryCheckpoint(
            request.threadId,
            rows.toList(),
            HistoryCursor(rows.last().id, rows.last().seqId),
        )

    private fun promptRow(
        id: String = request.requestId,
        seq: Long = 1L,
        run: String? = null,
        revokesId: String? = null,
        type: String = "input.prompt",
        parts: String,
    ): HistoryEvent =
        HistoryEvent.decode(
            historyEventWire(
                id = id,
                seq = seq,
                thread = request.threadId,
                type = type,
                payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
                run = run,
                revoke = revokesId,
            ),
        )

    private fun revokeRow(id: String, seq: Long, revokesId: String): HistoryEvent =
        HistoryEvent.decode(
            historyEventWire(
                id = id,
                seq = seq,
                thread = request.threadId,
                type = "control.revoke",
                payload = "{}",
                run = null,
                revoke = revokesId,
            ),
        )

    private fun uiStateWithTranscript(
        threadId: String,
        transcript: HistoryTranscript,
    ): ConversationUiState =
        ConversationUiState(
            thread =
                ConfirmedChat(
                    id = threadId,
                    title = "Chat",
                    sortAt = CHAT_DATE,
                    createdAt = CHAT_DATE,
                    updatedAt = CHAT_DATE,
                    pinnedAt = null,
                    archived = false,
                    renamedAt = null,
                    projectId = null,
                ),
            transcript = transcript,
        )
}
