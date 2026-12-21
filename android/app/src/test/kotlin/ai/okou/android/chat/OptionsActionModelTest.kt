package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.historyEventWire
import ai.okou.android.testConfirmedChat
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val OptionsTestId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"

internal fun optionsFixturePayload(
    title: String = "Choose outreach angle",
    note: String? = "Variables can be refined after confirming.",
    options: String =
        """
        [
          {"id":"direct","label":"Direct pitch","description":"Short value proposition for busy leads","preview":"Hi {{name}},\n\nWe can cut **onboarding time** by 40%.\n\n`{{kept_in_code}}`"},
          {"id":"warm","label":"Warm intro","description":"Opens with mutual context","preview":"Hi {{first_name}},\n\nSaw your note on {{topic}}."}
        ]
        """
            .trimIndent(),
    actions: String =
        """
        [
          {"type":"prefill","label":"Customize","text":"Tweak {{option}} to sound more casual"},
          {"type":"confirm","label":"Use this draft"}
        ]
        """
            .trimIndent(),
): String {
    val noteEntry = note?.let { ""","note":${JsonPrimitive(it)}""" }.orEmpty()
    return """{"v":1,"title":${JsonPrimitive(title)}$noteEntry,"options":$options,"actions":$actions}"""
}

internal fun optionsFixtureLink(
    payload: String = optionsFixturePayload(),
    requestId: String = OptionsTestId,
    thread: String = CHAT_PERSONAL,
): String =
    "/options/$requestId?payload=${payload.encodeUtf8().base64Url().trimEnd('=')}&threadId=$thread"

internal fun optionsFixtureRequest(
    payload: String = optionsFixturePayload(),
    requestId: String = OptionsTestId,
    thread: String = CHAT_PERSONAL,
): OptionsActionRequest =
    (classifyConversationActionUrl(
            optionsFixtureLink(payload, requestId, thread),
            ConversationActionContext(thread),
        )
            as ConversationActionBlock.Options)
        .request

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
                ConversationActionCardStores(
                    optionsActions = OptionsActionModel(api, history, onAccepted, fail, scope),
                )
            },
            selectModel = { it.optionsActions },
            block = block,
        )

    private suspend fun ActionCardModelEnv<OptionsActionModel>.card(
        r: OptionsActionRequest = request,
    ) = model.observe(r).first()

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
            recordTranscript(
                promptRow(
                    id = HISTORY_RUN,
                    run = HISTORY_RUN,
                    revokesId = request.requestId,
                    parts = part("text", warmPrompt),
                ),
            )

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
        val transcript = recordTranscript(row)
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

    @Test
    fun revokedTranscriptEventClearsSelectionAndShowsRevokedReceipt() = runWithModel {
        val transcript =
            recordTranscript(
                promptRow(parts = "$metadata,$answer"),
                revokeRow(
                    id = "ffffffff-ffff-4fff-8fff-ffffffffffff",
                    seq = 2L,
                    revokesId = request.requestId,
                ),
            )
        assertTrue(transcript.optionsSelections.isEmpty())
        assertTrue(transcript.messages.isEmpty())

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
            recordTranscript(
                promptRow(parts = "$metadata,$answer"),
                promptRow(
                    id = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                    seq = 2L,
                    revokesId = request.requestId,
                    type = "input.rejected",
                    parts = "$metadata,$answer",
                ),
            )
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
    fun sessionFailuresForwardToCallbackWithoutMarkingCardFailed() =
        runWithModel(onSessionFailure = null) {
            api.send = { throw ApiFailure.Unauthenticated() }
            model.activate(request)
            runCurrent()
            model.confirm(request)
            runCurrent()
            assertEquals(1, sessionFailures.size)
            assertEquals(FollowupState.Idle, card().followup)
        }

    @Test
    fun readSessionFailureForwardsToCallbackWithoutUnlockingControls() =
        runWithModel(onSessionFailure = null) {
            api.observe = { _, _ -> throw ApiFailure.Unauthenticated() }
            model.activate(request)
            runCurrent()
            assertEquals(1, sessionFailures.size)
            assertEquals(OptionsReadStatus.Loading, card().readStatus)
            assertTrue(card().controlsDisabled)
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

        recordTranscript(promptRow(parts = "$metadata,$answer"))
        runCurrent()
        val reconciled = card()
        assertEquals("warm", reconciled.selectedOption.id)
        assertEquals("Warm intro", reconciled.confirmedLabel)
    }

    private fun ActionCardModelEnv<OptionsActionModel>.recordTranscript(
        vararg rows: HistoryEvent,
    ): HistoryTranscript {
        val transcript = projectEvents(rows.toList(), threadId = request.threadId)
        history.value =
            ConversationUiState(
                thread = testConfirmedChat(request.threadId),
                transcript = transcript,
            )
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
}

class OptionsActionContractTest {
    private val context = ConversationActionContext(CHAT_PERSONAL)

    @Test
    fun trustedRelativeAndAbsoluteLinksDecodePayloadAndNormalizeIds() {
        val link = optionsFixtureLink(requestId = OptionsTestId.uppercase())
        val relative =
            classifyConversationActionUrl(link, context) as ConversationActionBlock.Options
        val absolute =
            classifyConversationActionUrl("https://app.okou.ai$link", context)
                as ConversationActionBlock.Options
        assertEquals(relative.request, absolute.request)
        assertEquals(OptionsTestId, relative.request.requestId)
        assertEquals(CHAT_PERSONAL.lowercase(), relative.request.threadId)
        assertEquals("Choose outreach angle", relative.request.payload.title)
        assertEquals("Variables can be refined after confirming.", relative.request.payload.note)
        assertEquals(2, relative.request.payload.options.size)
        assertEquals("direct", relative.request.payload.options[0].id)
        assertEquals("Use this draft", relative.request.payload.confirmAction.label)
        assertEquals("Customize", relative.request.payload.prefillAction?.label)
        assertNull(classifyConversationActionUrl("https://app.okou.ai.example.test$link", context))
    }

    @Test
    fun normalizesOptionalBlankNoteAndDescriptionToNullAndPreservesRawPreview() {
        val payload =
            """
            {
              "v": 1,
              "title": "  Review plan  ",
              "note": "   \t  ",
              "options": [
                {
                  "id": " opt-1 ",
                  "label": " Option 1 ",
                  "description": "  ",
                  "preview": "  Keep leading spaces\n\n确认内容 🚀  "
                }
              ],
              "actions": [{"type": "confirm", "label": " Confirm "}]
            }
            """
                .trimIndent()
        val parsed = optionsFixtureRequest(payload)
        assertEquals("Review plan", parsed.payload.title)
        assertNull(parsed.payload.note)
        val option = parsed.payload.options.single()
        assertEquals("opt-1", option.id)
        assertEquals("Option 1", option.label)
        assertNull(option.description)
        assertEquals("  Keep leading spaces\n\n确认内容 🚀  ", option.preview)
        assertEquals("Confirm", parsed.payload.confirmAction.label)
        assertNull(parsed.payload.prefillAction)
        assertEquals("OptionsActionRequest", parsed.toString())
        assertFalse(parsed.toString().contains("Review plan"))
    }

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
        for (value in unavailableCases) {
            assertTrue(
                "Expected Unavailable for $value",
                classifyConversationActionUrl(value, context)
                    is ConversationActionBlock.Unavailable,
            )
        }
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
    fun rejectsInvalidPayloadSchemasStrictKeysAndCollectionConstraints() {
        val sevenOptions =
            (1..7).joinToString(",", "[", "]") {
                """{"id":"o$it","label":"Option $it","preview":"Body $it"}"""
            }
        val invalidPayloads =
            listOf(
                """{"v":2,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":"1","title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":+1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":01,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1.,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1d,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","extra":true,"options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"   ","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"${"x".repeat(129)}","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","note":null,"options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","note":"${"n".repeat(513)}","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":$sevenOptions,"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"dup","label":"A","preview":"P"},{"id":"dup","label":"B","preview":"Q"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","description":null,"preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"   "}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P","extra":1}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"prefill","label":"Edit","text":"Hi"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"},{"type":"confirm","label":"Go2"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"},{"type":"prefill","label":"Edit","text":"  "}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go","extra":"x"}]}""",
                "{\"v\":1,\"title\":\"T\nline\",\"options\":[{\"id\":\"1\",\"label\":\"A\",\"preview\":\"P\"}],\"actions\":[{\"type\":\"confirm\",\"label\":\"Go\"}]}",
                "{\"v\":1,\"title\":\"T\u0007bell\",\"options\":[{\"id\":\"1\",\"label\":\"A\",\"preview\":\"P\"}],\"actions\":[{\"type\":\"confirm\",\"label\":\"Go\"}]}",
                "[".repeat(200) + "]".repeat(200),
                "{not-json",
            )
        for (payload in invalidPayloads) {
            assertTrue(
                "Expected Unavailable for payload: $payload",
                classifyConversationActionUrl(optionsFixtureLink(payload), context)
                    is ConversationActionBlock.Unavailable,
            )
        }
    }

    @Test
    fun formatsAndParsesSelectionMessageMatchingWireContract() {
        val formatted =
            formatChatOptionsSelectionMessage(
                requestId = OptionsTestId,
                title = "Choose   outreach\nangle",
                optionId = "direct",
                optionLabel = "Direct  pitch\tA",
            )
        assertEquals(
            "Selected \"Direct pitch A\" for \"Choose outreach angle\".\n\n```json\n{\"requestId\":\"$OptionsTestId\",\"optionId\":\"direct\",\"optionLabel\":\"Direct  pitch\\tA\"}\n```",
            formatted,
        )
        val parsed = parseChatOptionsSelectionMessage(formatted, OptionsTestId.uppercase())
        assertEquals(
            ChatOptionsSelection(OptionsTestId, "direct", "Direct  pitch\tA"),
            parsed,
        )
        assertNull(
            parseChatOptionsSelectionMessage(
                formatted,
                "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
            ),
        )
        assertNull(
            parseChatOptionsSelectionMessage(
                "```json\n{\"requestId\":\"$OptionsTestId\",\"optionId\":\"direct\",\"optionLabel\":\"A\",\"extra\":1}\n```",
                OptionsTestId,
            ),
        )
        assertNull(
            parseChatOptionsSelectionMessage(
                "```json\n{\"requestId\":\"$OptionsTestId\",\"optionId\":\"direct\",\"optionLabel\":\"A\tB\"}\n```",
                OptionsTestId,
            ),
        )
    }

    @Test
    fun resolvesPrefillPlaceholderForAllOccurrences() {
        assertEquals(
            "Adjust Warm intro — keep Warm intro concise.",
            resolveChatOptionsPrefillText(
                "Adjust {{option}} — keep {{option}} concise.",
                "Warm intro",
            ),
        )
    }
}
