package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.httpError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class OptionsActionIntegrationTest {
    private val request = optionsFixtureRequest()
    private val fixture = OptionsSelectionFixture(request)

    private val api = RecordingChatComposerService()
    private val history = MutableStateFlow(ConversationUiState())

    private fun runWithModel(block: suspend TestScope.(OptionsActionModel) -> Unit) =
        runActionCardModelTest(
            build = { scope ->
                ConversationActionCardStores(
                    optionsActions = OptionsActionModel(api, history, {}, { throw it }, scope),
                )
            },
        ) { cards ->
            block(checkNotNull(cards.optionsActions))
        }

    @Test
    fun webReplacementRestoresPreviewAndReadableAnswerWithTrailingMetadata() =
        runWithModel { model ->
            val row =
                fixture.promptRow(
                    id = HISTORY_RUN,
                    run = HISTORY_RUN,
                    revokesId = request.requestId,
                    parts =
                        "${fixture.metadata},${fixture.answer},${fixture.part("additional_info", "Presentation preferences")}",
                )
            val transcript = recordTranscript(row)
            runStep { model.activate(request) }
            val settled = model.observe(request).first()
            assertEquals(request.payload.options[1], settled.selectedOption)
            assertEquals("Warm intro", settled.confirmedLabel)
            assertTrue(settled.controlsDisabled)
            runStep { model.confirm(request) }
            assertTrue(api.writes.isEmpty())

            val message = transcript.messages.single()
            val expected =
                HistoryQuestionAnswerItem("warm", request.payload.title, listOf("Warm intro"))
            assertEquals(expected, message.blocks.single().questionAnswer?.items?.single())
            assertEquals(fixture.visibleAnswer, message.blocks.userSummaryText())
            assertTrue(message.eligibleForConversationShare(transcript))
            val hits =
                ConversationFindRows(transcript.messages, listOf(row))
                    .results(false, emptyMap(), "Warm intro")
            assertEquals(row.id, hits.single().id)
        }

    @Test
    fun unrelatedOrMalformedContextLeavesOrdinaryTextAlone() {
        val wrongId =
            fixture.warmPrompt.replace(request.requestId, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee")
        for (context in listOf(wrongId, fixture.warmPrompt.replace("\"warm\"", "{"))) {
            val row =
                fixture.promptRow(
                    parts = "${fixture.part("additional_info", context)},${fixture.answer}",
                )
            val transcript = projectEvents(row, threadId = request.threadId)
            assertTrue(transcript.optionsSelections.isEmpty())
            assertEquals(HistoryBlockKind.Text, transcript.messages.single().blocks.single().kind)
            assertEquals(
                fixture.visibleAnswer,
                transcript.messages.single().blocks.userSummaryText(),
            )
        }
    }

    @Test
    fun receiptDoesNotRestyleMismatchedOrNonAdjacentProse() {
        val edited = fixture.part("text", "Ordinary text")
        val other = fixture.part("additional_info", "Other context")
        for (parts in
            listOf("${fixture.metadata},$edited", "${fixture.metadata},$other,${fixture.answer}")) {
            val transcript =
                projectEvents(fixture.promptRow(parts = parts), threadId = request.threadId)
            assertEquals("warm", transcript.optionsSelections[request.requestId]?.optionId)
            assertEquals(HistoryBlockKind.Text, transcript.messages.single().blocks.single().kind)
        }
    }

    @Test
    fun revocationBeforeThePromptClearsTheChoiceForTheCardCopyAndFind() = runWithModel { model ->
        val thread = request.threadId
        val row = testHistoryEvent(thread = thread)
        val reply = testReply("Before\n\n$PlanOptionsFence\n\nAfter", id = row.id)
        val messages = listOf(reply)
        val inline = checkNotNull(parseOptionsFence(PlanOptionsJson, thread, "${row.id}/0", 0))
        runStep { model.activate(inline) }
        model.selectOption(inline, "two")
        val search = ConversationFindRows(messages, listOf(row))
        suspend fun find(query: String) =
            search.results(false, emptyMap(), query, optionsText = model.textSnapshot(thread))
        assertEquals("Plan Long Hidden detail", find("Hidden detail").single().text)

        api.observe = { chat, event -> InputObservation(chat, event, TextDisposition.Revoked) }
        runStep { model.onChatChanges(ChatChanges(resync = true)) }

        // The transcript has received the prompt, but not yet its revocation.
        val selection = formatChatOptionsSelectionMessage(inline.requestId, "Plan", "two", "Long")
        val parts =
            fixture.part("additional_info", selection) + "," + fixture.part("text", "Plan\nLong")
        recordTranscript(fixture.promptRow(id = inline.requestId, parts = parts))
        val visible = model.observe(inline).first()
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
    fun unavailableInlineOptionsLeaveOnlyTheSurroundingReplyText() = runWithModel { model ->
        val inline =
            checkNotNull(parseOptionsFence(PlanOptionsJson, request.threadId, "reply/0", 0))
        api.observe = { _, _ -> throw httpError(403) }
        runStep { model.activate(inline) }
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

    private fun recordTranscript(
        vararg rows: HistoryEvent,
    ): HistoryTranscript {
        val transcript = projectEvents(rows.toList(), threadId = request.threadId)
        history.value = ConversationUiState(testConfirmedChat(request.threadId), transcript)
        return transcript
    }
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
        assertTrue(
            classifyConversationActionUrl("$link&utm_source=chatgpt.com#hash", context)
                is ConversationActionBlock.Options,
        )
        val unavailableCases =
            listOf(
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
