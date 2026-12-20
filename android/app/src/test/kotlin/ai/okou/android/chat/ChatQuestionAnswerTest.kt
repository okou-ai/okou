package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test

class ChatQuestionAnswerTest {
    private val requestId = ElicitationTestId

    @Test
    fun isChatQuestionMatchesWebEligibilityAcrossWorkspaceAndMemberForms() {
        val ordinary =
            elicitationFixtureRequest(
                """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}""",
                """"env"""",
            )
        assertTrue(ordinary.payload.isChatQuestion)

        val fieldless = elicitationFixtureRequest()
        assertFalse(fieldless.payload.isChatQuestion)

        val member = memberConfirmationFixtureRequest()
        assertFalse(member.payload.isChatQuestion)

        val gmailApproval =
            requestFromPayload(
                """{"v":1,"source":"gmail","message":"Send email?","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","enum":["ALLOW_ONCE","DENY_ONCE"]}},"required":["approval_choice"]}}""",
            )
        assertFalse(gmailApproval.payload.isChatQuestion)

        val driveDecision =
            requestFromPayload(
                """{"v":1,"source":"google-drive","message":"Share file?","requestedSchema":{"type":"object","properties":{"decision":{"type":"string","enum":["allow","deny"]}},"required":["decision"]}}""",
            )
        assertFalse(driveDecision.payload.isChatQuestion)

        val driveQuestion =
            requestFromPayload(
                """{"v":1,"source":"google-drive","message":"Pick folder","requestedSchema":{"type":"object","properties":{"folder":{"type":"string","title":"Folder"}},"required":["folder"]}}""",
            )
        assertTrue(driveQuestion.payload.isChatQuestion)
    }

    @Test
    fun buildDocumentEncodesAcceptWithLocalizedLabelsChoicesNumbersAndSkippedOptional() {
        val request =
            elicitationFixtureRequest(
                """"choice":{"type":"string","title":"Priority","oneOf":[{"const":"high","title":"High priority"},{"const":"low","title":"Low priority"}]},""" +
                    """"tags":{"type":"array","title":"Tags","items":{"type":"string","anyOf":[{"const":"ops","title":"Operations"},{"const":"dev","title":"Engineering"}]}},""" +
                    """"confirm":{"type":"boolean","title":"Notify team"},""" +
                    """"count":{"type":"integer","title":"Copies"},""" +
                    """"notes":{"type":"string","title":"Notes"}""",
                """"choice","confirm"""",
            )
        val content =
            JsonObject(
                mapOf(
                    "choice" to JsonPrimitive("high"),
                    "tags" to JsonArray(listOf(JsonPrimitive("ops"), JsonPrimitive("dev"))),
                    "confirm" to JsonPrimitive(true),
                    "count" to Json.parseToJsonElement("3"),
                ),
            )
        val labels = ChatQuestionAnswerLabels(yes = "是", no = "否", skipped = "已跳过")
        val document =
            checkNotNull(
                buildChatQuestionAnswerDocument(
                    request,
                    ElicitationResponse.Accept(content),
                    labels,
                ),
            )
        assertEquals(2, document.parts.size)
        val additional = document.parts[0] as SendRequestVariant1UserMessagePartsItemVariant7
        val text = document.parts[1] as SendRequestVariant1UserMessagePartsItemVariant1
        assertTrue(additional.text.startsWith(QuestionAnswerContextPrefix))
        val envelope =
            Json.parseToJsonElement(additional.text.removePrefix(QuestionAnswerContextPrefix))
                .jsonObject
        assertEquals("ai_question_answer", envelope["type"]?.jsonPrimitive?.content)
        assertEquals(requestId, envelope["elicitationId"]?.jsonPrimitive?.content)
        assertEquals("accept", envelope["action"]?.jsonPrimitive?.content)
        assertEquals(content, envelope["content"])
        assertEquals(5, envelope["items"]?.jsonArray?.size)

        val expectedText =
            listOf(
                    "Priority\nHigh priority",
                    "Tags\nOperations\nEngineering",
                    "Notify team\n是",
                    "Copies\n3",
                    "Notes\n已跳过",
                )
                .joinToString("\n\n")
        assertEquals(expectedText, text.text)

        // Round-trip through decoder matches Web readQuestionAnswer exactly.
        val decoded =
            checkNotNull(
                readChatQuestionAnswer(
                    JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("additional_info"),
                            "text" to JsonPrimitive(additional.text),
                        ),
                    ),
                    text.text,
                ),
            )
        assertEquals(requestId, decoded.elicitationId)
        assertEquals(
            listOf(
                HistoryQuestionAnswerItem("choice", "Priority", listOf("High priority")),
                HistoryQuestionAnswerItem("tags", "Tags", listOf("Operations", "Engineering")),
                HistoryQuestionAnswerItem("confirm", "Notify team", listOf("是")),
                HistoryQuestionAnswerItem("count", "Copies", listOf("3")),
                HistoryQuestionAnswerItem("notes", "Notes", listOf("已跳过")),
            ),
            decoded.items,
        )
    }

    @Test
    fun buildDocumentHandlesDeclineAndOmitsCancelOrNonQuestionForms() {
        val request =
            elicitationFixtureRequest(
                """"confirm":{"type":"boolean","title":"Proceed"},""" +
                    """"region":{"type":"string","enum":["us","eu"]}""",
                """"confirm"""",
            )
        val declined =
            checkNotNull(
                buildChatQuestionAnswerDocument(
                    request,
                    ElicitationResponse.Decline,
                    ChatQuestionAnswerLabels(skipped = "Skipped"),
                ),
            )
        val additional = declined.parts[0] as SendRequestVariant1UserMessagePartsItemVariant7
        val text = declined.parts[1] as SendRequestVariant1UserMessagePartsItemVariant1
        val envelope =
            Json.parseToJsonElement(additional.text.removePrefix(QuestionAnswerContextPrefix))
                .jsonObject
        assertEquals("decline", envelope["action"]?.jsonPrimitive?.content)
        assertNull(envelope["content"])
        assertEquals("Proceed\nSkipped\n\nregion\nSkipped", text.text)

        assertNull(buildChatQuestionAnswerDocument(request, ElicitationResponse.Cancel))
        assertNull(
            buildChatQuestionAnswerDocument(
                elicitationFixtureRequest(),
                ElicitationResponse.Accept(JsonObject(emptyMap())),
            ),
        )
    }

    @Test
    fun decoderFailsClosedOnMalformedJsonNonUuidEmptyItemsOrMismatchedText() {
        val validJson =
            """{"type":"ai_question_answer","elicitationId":"$requestId","items":[{"key":"k","question":"Q","answers":["A"]}],"action":"accept","content":{"k":"a"}}"""
        val validContext =
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("additional_info"),
                    "text" to JsonPrimitive(QuestionAnswerContextPrefix + validJson),
                ),
            )
        assertNotNull(readChatQuestionAnswer(validContext, "Q\nA"))
        // Mismatched adjacent text fails closed.
        assertNull(readChatQuestionAnswer(validContext, "Q\nTampered"))
        // Wrong prefix / wrong part type fails closed.
        assertNull(
            readChatQuestionAnswer(
                JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("Q\nA"))),
                "Q\nA",
            ),
        )
        // Non-UUID elicitationId fails closed.
        assertNull(
            readChatQuestionAnswer(
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"not-a-uuid","items":[{"key":"k","question":"Q","answers":["A"]}]}""",
                ),
                "Q\nA",
            ),
        )
        // Empty items fails closed.
        assertNull(
            readChatQuestionAnswer(
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"$requestId","items":[]}""",
                ),
                "",
            ),
        )
        // Non-string answer entry fails closed.
        assertNull(
            readChatQuestionAnswer(
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"$requestId","items":[{"key":"k","question":"Q","answers":[123]}]}""",
                ),
                "Q\n123",
            ),
        )
        // Invalid JSON fails closed.
        assertNull(readChatQuestionAnswer(additionalInfo("{broken"), "Q\nA"))
    }

    @Test
    fun historyProjectionFindSummaryAndSharePreserveQuestionAnswerBlocks() = runTest {
        val envelope =
            """{"type":"ai_question_answer","elicitationId":"$requestId","items":[{"key":"env","question":"Target environment","answers":["Staging"]},{"key":"notify","question":"Send alert","answers":["No"]}],"action":"accept","content":{"env":"staging","notify":false}}"""
        val plain = "Target environment\nStaging\n\nSend alert\nNo"
        val userDoc =
            JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1),
                    "parts" to
                        JsonArray(
                            listOf(
                                additionalInfo(envelope),
                                JsonObject(
                                    mapOf(
                                        "type" to JsonPrimitive("text"),
                                        "text" to JsonPrimitive(plain),
                                    ),
                                ),
                            ),
                        ),
                ),
            )
        val row =
            HistoryEvent.decode(
                JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(requestId),
                            "chatThreadId" to JsonPrimitive(CHAT_PERSONAL),
                            "seqId" to JsonPrimitive(1),
                            "eventType" to JsonPrimitive("input.prompt"),
                            "runId" to JsonPrimitive("22222222-2222-4222-8222-222222222222"),
                            "revokesEventId" to JsonPrimitive(null as String?),
                            "createdAt" to JsonPrimitive("2026-12-20T04:00:00Z"),
                            "payload" to JsonObject(mapOf("userMessage" to userDoc)),
                        ),
                    )
                    .toString(),
            )
        val transcript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(row),
                    HistoryCursor(requestId, 1),
                ),
            )
        val message = transcript.messages.single()
        val block = message.blocks.single()
        assertEquals(HistoryBlockKind.QuestionAnswer, block.kind)
        assertEquals(plain, block.text)
        assertEquals(requestId, block.questionAnswer?.elicitationId)
        assertEquals(2, block.questionAnswer?.items?.size)
        assertEquals(plain, message.blocks.userSummaryText())
        assertTrue(message.eligibleForConversationShare(transcript))
        assertFalse(message.hasIncompleteSharePreview())

        val keywordHits =
            conversationFindResults(
                messages = transcript.messages,
                rows = listOf(row),
                artifactCards = false,
                imageNames = emptyMap(),
                keyword = "Staging",
            )
        assertEquals(1, keywordHits.size)
        assertEquals(requestId, keywordHits.single().id)

        val promptPreview =
            conversationFindResults(
                messages = transcript.messages,
                rows = listOf(row),
                artifactCards = false,
                imageNames = emptyMap(),
                keyword = "",
            )
        assertEquals(1, promptPreview.size)
        assertTrue(promptPreview.single().text.contains("Target environment"))
    }

    @Test
    fun mismatchedQuestionAnswerFallsBackToPlainTextBlockInHistoryProjection() {
        val envelope =
            """{"type":"ai_question_answer","elicitationId":"$requestId","items":[{"key":"env","question":"Target","answers":["Prod"]}]}"""
        val userDoc =
            JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1),
                    "parts" to
                        JsonArray(
                            listOf(
                                additionalInfo(envelope),
                                JsonObject(
                                    mapOf(
                                        "type" to JsonPrimitive("text"),
                                        "text" to JsonPrimitive("Unrelated manual text"),
                                    ),
                                ),
                            ),
                        ),
                ),
            )
        val blocks = projectUserMessageBlocks(userDoc)
        val block = blocks.single()
        assertEquals(HistoryBlockKind.Text, block.kind)
        assertEquals("Unrelated manual text", block.text)
        assertNull(block.questionAnswer)
    }

    private fun additionalInfo(json: String) =
        JsonObject(
            mapOf(
                "type" to JsonPrimitive("additional_info"),
                "text" to JsonPrimitive(QuestionAnswerContextPrefix + json),
            ),
        )

    private fun requestFromPayload(payload: String): ElicitationActionRequest {
        val encoded = payload.encodeUtf8().base64Url().trimEnd('=')
        val url = "/elicitation/$requestId?payload=$encoded&threadId=$CHAT_PERSONAL"
        return (classifyConversationActionUrl(url, ConversationActionContext(CHAT_PERSONAL))
                as ConversationActionBlock.Elicitation)
            .request
    }
}
