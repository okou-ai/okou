package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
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

    private fun runWithModel(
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

    private suspend fun ActionCardModelEnv<OptionsActionModel>.card(
        r: OptionsActionRequest = request,
    ) = model.observe(r).first()

    private fun ActionCardModelEnv<OptionsActionModel>.activateAndRun(
        r: OptionsActionRequest = request,
    ) = runStep { model.activate(r) }

    private fun ActionCardModelEnv<OptionsActionModel>.confirmAndRun() = runStep {
        model.confirm(request)
    }

    private fun ActionCardModelEnv<OptionsActionModel>.resyncAndRun() = runStep {
        model.onChatChanges(ChatChanges(resync = true))
    }

    @Test
    fun observeInput404MarksCardUnavailableAndResyncCanRecover() = runWithModel {
        var failNotFound = true
        api.observe = { thread, event ->
            if (failNotFound) throw httpError(404, message = "Not found")
            InputObservation(thread, event, disposition = null)
        }
        activateAndRun()
        assertTrue(card().isUnavailable)
        assertTrue(card().controlsDisabled)

        failNotFound = false
        resyncAndRun()
        assertFalse(card().isUnavailable)
        assertEquals(OptionsReadStatus.Pending, card().readStatus)
    }

    @Test
    fun accessLossDiscardsQueuedReadsAndSelectionUntilAuthorizedAgain() = runWithModel {
        activateAndRun()
        model.selectOption(request, "warm")
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }
        resyncAndRun()
        model.onChatChanges(ChatChanges(resync = true))
        runStep { gate.completeExceptionally(httpError(403)) }
        assertEquals(2, api.observations.size)
        assertTrue(card().isUnavailable)

        api.observe = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        model.onChatChanges(ChatChanges(resync = true))
        scope.advanceUntilIdle()
        assertTrue(card().isUnavailable)
        model.selectOption(request, "warm")
        confirmAndRun()
        assertTrue(api.writes.isEmpty())

        api.observe = { thread, event -> InputObservation(thread, event, null) }
        resyncAndRun()
        assertFalse(card().controlsDisabled)
        assertEquals("direct", card().selectedOption.id)
    }

    @Test
    fun retryAfterRespectsDuplicateCardsAndStopsWhenLastCardLeaves() = runWithModel {
        api.observe = { _, _ -> throw httpError(429, retryAfter = 7) }
        model.activate(request)
        activateAndRun()
        model.deactivate(request)
        scope.advanceTimeBy(7_000)
        assertEquals(1, api.observations.size)
        runCurrent()
        assertEquals(2, api.observations.size)
        model.deactivate(request)

        api.observe = { thread, event -> InputObservation(thread, event, null) }
        scope.advanceAndRun(7_000)
        assertEquals(2, api.observations.size)

        activateAndRun()
        assertFalse(card().controlsDisabled)
        scope.advanceUntilIdle()
        assertEquals(3, api.observations.size)
    }

    @Test
    fun observeInputAlreadySubmittedLocksCardWithFallbackLabel() = runWithModel {
        api.observe = { thread, event ->
            InputObservation(thread, event, disposition = TextDisposition.Completed)
        }
        activateAndRun()
        val settled = card()
        assertTrue(settled.isSettled)
        assertEquals(FollowupState.Sent, settled.followup)
        assertNull(settled.confirmedLabel)
        assertTrue(settled.controlsDisabled)
    }

    @Test
    fun observeInputReadFailureKeepsControlsInteractiveForIdempotentConfirm() = runWithModel {
        api.observe = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        activateAndRun()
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
        confirmAndRun()
        val confirmed = card()
        assertEquals(FollowupState.Sent, confirmed.followup)
        assertEquals("warm", confirmed.selectedOption.id)
        assertEquals("Warm intro", confirmed.confirmedLabel)
        assertEquals(listOf(request.threadId), accepted)
    }

    @Test
    fun passiveTranscriptReceiptSkipsStatusApiAndLocksConfirmedOption() = runWithModel {
        val transcript =
            recordTranscript(
                promptRow(
                    id = HISTORY_RUN,
                    run = HISTORY_RUN,
                    revokesId = request.requestId,
                    parts = part("text", warmPrompt),
                ),
            )

        activateAndRun()
        val settled = card()
        assertAllTrue(api.observations.isEmpty(), settled.isSettled)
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
        val transcript = recordTranscript(row)
        activateAndRun()
        val settled = card()
        assertEquals(request.payload.options[1], settled.selectedOption)
        assertEquals("Warm intro", settled.confirmedLabel)
        assertTrue(settled.controlsDisabled)
        confirmAndRun()
        assertTrue(api.writes.isEmpty())

        val message = transcript.messages.single()
        val expected =
            HistoryQuestionAnswerItem("warm", request.payload.title, listOf("Warm intro"))
        assertEquals(expected, message.blocks.single().questionAnswer?.items?.single())
        assertEquals(visibleAnswer, message.blocks.userSummaryText())
        assertTrue(message.eligibleForConversationShare(transcript))
        val hits =
            ConversationFindRows(transcript.messages, listOf(row))
                .results(false, emptyMap(), "Warm intro")
        assertEquals(row.id, hits.single().id)
    }

    @Test
    fun unrelatedOrMalformedContextLeavesOrdinaryTextAlone() {
        val wrongId = warmPrompt.replace(request.requestId, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
        for (context in listOf(wrongId, warmPrompt.replace("\"warm\"", "{"))) {
            val row = promptRow(parts = "${part("additional_info", context)},$answer")
            val transcript = projectEvents(row, threadId = request.threadId)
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
            val transcript = projectEvents(promptRow(parts = parts), threadId = request.threadId)
            assertEquals("warm", transcript.optionsSelections[request.requestId]?.optionId)
            assertEquals(HistoryBlockKind.Text, transcript.messages.single().blocks.single().kind)
        }
    }

    private suspend fun ActionCardModelEnv<OptionsActionModel>.reopenAfterReceipt(
        event: HistoryEvent,
        expected: FollowupState,
    ): HistoryTranscript {
        activateAndRun()
        model.selectOption(request, "warm")
        confirmAndRun()
        assertEquals("Warm intro", card().confirmedLabel)

        val transcript = recordTranscript(promptRow(parts = "$metadata,$answer"), event)
        model.deactivate(request)
        activateAndRun()
        val reopened = card()
        assertEquals(expected, reopened.followup)
        assertEquals("direct", reopened.selectedOption.id)
        assertNull(reopened.confirmedLabel)
        assertTrue(reopened.controlsDisabled)

        val fresh = OptionsActionModel(api, history, {}, { throw it }, scope)
        assertEquals(fresh.currentCard(request), reopened)
        assertEquals(fresh.textSnapshot(request.threadId), model.textSnapshot(request.threadId))
        return transcript
    }

    @Test
    fun revokedTranscriptEventClearsSelectionAndShowsRevokedReceipt() = runWithModel {
        val transcript =
            reopenAfterReceipt(
                revokeRow("ffffffff-ffff-4fff-8fff-ffffffffffff", 2L, request.requestId),
                FollowupState.Revoked,
            )
        assertAllTrue(transcript.optionsSelections.isEmpty(), transcript.messages.isEmpty())
    }

    @Test
    fun rejectionReplacesStructuredConfirmationWithoutKeepingTheSelection() = runWithModel {
        val transcript =
            reopenAfterReceipt(
                promptRow(
                    id = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                    seq = 2L,
                    revokesId = request.requestId,
                    type = "input.rejected",
                    parts = "$metadata,$answer",
                ),
                FollowupState.Rejected,
            )
        assertTrue(transcript.optionsSelections.isEmpty())
        val rejected = transcript.messages.single()
        assertTrue(rejected.rejected)
        assertEquals(visibleAnswer, rejected.blocks.userSummaryText())
    }

    @Test
    fun sessionFailuresForwardToCallbackWithoutMarkingCardFailed() =
        runWithModel(onSessionFailure = null) {
            api.send = { throw ApiFailure.Unauthenticated() }
            activateAndRun()
            confirmAndRun()
            assertEquals(1, sessionFailures.size)
            assertEquals(FollowupState.Idle, card().followup)
        }

    @Test
    fun readSessionFailureForwardsToCallbackWithoutUnlockingControls() =
        runWithModel(onSessionFailure = null) {
            api.observe = { _, _ -> throw ApiFailure.Unauthenticated() }
            activateAndRun()
            assertEquals(1, sessionFailures.size)
            assertEquals(OptionsReadStatus.Loading, card().readStatus)
            assertTrue(card().controlsDisabled)
        }

    @Test
    fun revocationBeforeThePromptClearsTheChoiceForTheCardCopyAndFind() = runWithModel {
        val thread = request.threadId
        val row = testHistoryEvent(thread = thread)
        val reply = testReply("Before\n\n$PlanOptionsFence\n\nAfter", id = row.id)
        val messages = listOf(reply)
        val inline = checkNotNull(parseOptionsFence(PlanOptionsJson, thread, "${row.id}/0", 0))
        activateAndRun(inline)
        model.selectOption(inline, "two")
        val search = ConversationFindRows(messages, listOf(row))
        suspend fun find(query: String) =
            search.results(false, emptyMap(), query, optionsText = model.textSnapshot(thread))
        assertEquals("Plan Long Hidden detail", find("Hidden detail").single().text)

        api.observe = { chat, event -> InputObservation(chat, event, TextDisposition.Revoked) }
        resyncAndRun()

        // The transcript has received the prompt, but not yet its revocation.
        val selection = formatChatOptionsSelectionMessage(inline.requestId, "Plan", "two", "Long")
        val parts = part("additional_info", selection) + "," + part("text", "Plan\nLong")
        recordTranscript(promptRow(id = inline.requestId, parts = parts))
        val visible = card(inline)
        assertEquals(FollowupState.Revoked, visible.followup)
        assertEquals("Brief", visible.selectedOption.label)
        assertNull(visible.confirmedLabel)
        assertTrue(visible.controlsDisabled)
        val copy = messages.copyText("Image", null, null, model.textSnapshot(thread))
        assertEquals("Before\n\nPlan\nBrief\nFirst preview\n\nAfter", copy)
        assertEquals("Plan Brief First preview", find("First preview").single().text)
        assertTrue(find("Hidden detail").isEmpty())
    }

    @Test
    fun unavailableInlineOptionsLeaveOnlyTheSurroundingReplyText() = runWithModel {
        val inline =
            checkNotNull(parseOptionsFence(PlanOptionsJson, request.threadId, "reply/0", 0))
        api.observe = { _, _ -> throw httpError(403) }
        activateAndRun(inline)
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
        activateAndRun()
        confirmAndRun()
        assertEquals("direct", card().selectedOption.id)
        assertEquals("Direct pitch", card().confirmedLabel)

        runStep { recordTranscript(promptRow(parts = "$metadata,$answer")) }
        val reconciled = card()
        assertEquals("warm", reconciled.selectedOption.id)
        assertEquals("Warm intro", reconciled.confirmedLabel)
    }

    private fun ActionCardModelEnv<OptionsActionModel>.recordTranscript(
        vararg rows: HistoryEvent,
    ): HistoryTranscript {
        val transcript = projectEvents(rows.toList(), threadId = request.threadId)
        history.value = ConversationUiState(testConfirmedChat(request.threadId), transcript)
        return transcript
    }

    private fun promptRow(
        id: String = request.requestId,
        seq: Long = 1L,
        run: String? = null,
        revokesId: String? = null,
        type: String = "input.prompt",
        parts: String,
    ): HistoryEvent =
        testHistoryEvent(
            id = id,
            seq = seq,
            thread = request.threadId,
            type = type,
            payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
            run = run,
            revoke = revokesId,
        )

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

class OptionsActionContractTest {
    private val context = ConversationActionContext(CHAT_PERSONAL)

    @Test
    fun rejectsMalformedUrlsCrossThreadClaimsAndOverlongUrls() {
        val link = optionsFixtureLink()
        val encoded = link.substringAfter("payload=").substringBefore('&')
        val oversizedPreview = "a".repeat(3800)
        val oversizedPayload =
            """{"v":1,"title":"T","options":[{"id":"1","label":"L1","preview":"$oversizedPreview"},{"id":"2","label":"L2","preview":"$oversizedPreview"}],"actions":[{"type":"confirm","label":"Go"}]}"""
        val unavailableCases =
            listOf(
                "$link&threadId=$CHAT_PERSONAL",
                "$link&extra=1",
                "$link#hash",
                link.replace(OptionsTestId, "not-a-uuid"),
                link.replace(OptionsTestId, "$OptionsTestId/"),
                link.replace(encoded, "YR"), // non-canonical base64url
                link.replace(encoded, "_w"), // invalid UTF-8
                link.replace(encoded, "$encoded="), // padded base64url
                link.replace(encoded, "A".repeat(8192)),
                optionsFixtureLink(payload = oversizedPayload),
                optionsFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
            )
        for (value in unavailableCases) assertTrue(
            "Expected Unavailable for $value",
            classifyConversationActionUrl(value, context) is ConversationActionBlock.Unavailable,
        )
        assertNull(classifyConversationActionUrl(" $link", context))
        assertNull(classifyConversationActionUrl("https://user:pass@app.okou.ai$link", context))

        val validAbsolute = "https://app.okou.ai$link"
        val validUrl = validAbsolute.toHttpUrl()
        assertNull(parseOptionsRequest(" $validAbsolute", validUrl, CHAT_PERSONAL))
        assertNull(parseOptionsRequest("$validAbsolute\u0007", validUrl, CHAT_PERSONAL))
        assertNull(
            parseOptionsRequest(
                "https://user:pass@app.okou.ai$link",
                "https://user:pass@app.okou.ai$link".toHttpUrl(),
                CHAT_PERSONAL,
            ),
        )
    }

    @Test
    fun resolvesPrefillPlaceholderForAllOccurrences() =
        assertEquals(
            "Adjust Warm intro — keep Warm intro concise.",
            resolveChatOptionsPrefillText(
                "Adjust {{option}} — keep {{option}} concise.",
                "Warm intro",
            ),
        )
}
