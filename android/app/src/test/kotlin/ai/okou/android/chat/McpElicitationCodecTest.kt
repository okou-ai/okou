package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ConversationActionContext as ActionContext
import ai.okou.android.parseJsonObject as json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class McpElicitationCodecTest {
    private val context = ActionContext(CHAT_PERSONAL)

    @Test
    fun preservesExplicitFalseAndOmitsUnsetOptionalControls() {
        val schema = elicitationFixtureRequest(ElicitationFixtureFields).payload.schema
        assertEquals(
            JsonObject(emptyMap()),
            validateElicitationDraft(schema, initialElicitationDraft(schema)).content,
        )
        val answered =
            validateElicitationDraft(
                schema,
                json("""{"include":false,"limit":" ","reference":""}"""),
            )
        assertEquals(json("""{"include":false}"""), answered.content)
    }

    @Test
    fun numberSerializationMatchesWebExponentAndIntegerFormatting() {
        val inputs =
            mapOf(
                "-0" to -0.0,
                "0.000001" to 1e-6,
                "1e-7" to 1e-7,
                "1e+23" to 1e23,
                "100000000000000000000" to 1e20,
                "5e-324" to Double.MIN_VALUE,
            )
        for ((expected, value) in inputs) {
            assertEquals(if (expected == "-0") "0" else expected, formatElicitationNumber(value))
        }
    }

    @Test
    fun isChatQuestionMatchesWebEligibilityAcrossWorkspaceAndMemberForms() {
        val jsonText = """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}"""
        assertTrue(elicitationFixtureRequest(jsonText, """"env"""").payload.isChatQuestion)

        assertFalse(elicitationFixtureRequest().payload.isChatQuestion)

        assertNull(
            classifyConversationActionUrl(
                elicitationLink("""{"v":1,"confirmation":"member"}"""),
                context,
            ),
        )

        val body =
            """{"v":1,"source":"gmail","message":"Send email?","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","enum":["ALLOW_ONCE","DENY_ONCE"]}},"required":["approval_choice"]}}"""
        assertFalse(requestFromPayload(body).payload.isChatQuestion)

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
    fun decoderFailsClosedOnMalformedJsonNonUuidEmptyItemsOrMismatchedText() {
        val validJson =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"k","question":"Q","answers":["A"]}],"action":"accept","content":{"k":"a"}}"""
        val validContext = additionalInfo(validJson)
        assertNotNull(readChatQuestionAnswer(validContext, "Q\nA"))
        val invalidCases =
            listOf(
                validContext to "Q\nTampered", // Mismatched adjacent text.
                part("text", "Q\nA") to "Q\nA", // Wrong prefix / wrong part type.
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"not-a-uuid","items":[{"key":"k","question":"Q","answers":["A"]}]}""",
                ) to "Q\nA", // Non-UUID elicitationId.
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[]}""",
                ) to "", // Empty items.
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"k","question":"Q","answers":[123]}]}""",
                ) to "Q\n123", // Non-string answer entry.
                additionalInfo("{broken") to "Q\nA", // Invalid JSON.
            )
        for ((context, adjacentText) in invalidCases) {
            assertNull(readChatQuestionAnswer(context, adjacentText))
        }
    }

    @Test
    fun historyProjectionFindSummaryAndSharePreserveQuestionAnswerBlocks() = runTest {
        val envelope =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"env","question":"Target environment","answers":["Staging"]},{"key":"notify","question":"Send alert","answers":["No"]}],"action":"accept","content":{"env":"staging","notify":false}}"""
        val plain = "Target environment\nStaging\n\nSend alert\nNo"
        val userDoc = questionDoc(envelope, plain)
        val row =
            testHistoryEvent(
                id = ElicitationTestId,
                seq = 1,
                type = "input.prompt",
                payload = """{"userMessage":$userDoc}""",
                run = "22222222-2222-4222-8222-222222222222",
                createdAt = "2026-12-20T04:00:00Z",
            )
        val transcript = projectEvents(row)
        val message = transcript.messages.single()
        val block = message.blocks.single()
        assertEquals(HistoryBlockKind.QuestionAnswer, block.kind)
        assertEquals(plain, block.text)
        assertEquals(ElicitationTestId, block.questionAnswer?.elicitationId)
        assertEquals(2, block.questionAnswer?.items?.size)
        assertEquals(plain, message.blocks.userSummaryText())
        assertTrue(message.eligibleForConversationShare(transcript))

        val search = ConversationFindRows(transcript.messages, listOf(row))
        suspend fun find(keyword: String) = search.results(false, emptyMap(), keyword)

        assertEquals(ElicitationTestId, find("Staging").single().id)

        assertTrue(find("").single().text.contains("Target environment"))
    }

    @Test
    fun mismatchedQuestionAnswerFallsBackToPlainTextBlockInHistoryProjection() {
        val envelope =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"env","question":"Target","answers":["Prod"]}]}"""
        val block =
            projectUserMessageBlocks(questionDoc(envelope, "Unrelated manual text")).single()
        assertEquals(HistoryBlockKind.Text, block.kind)
        assertEquals("Unrelated manual text", block.text)
        assertNull(block.questionAnswer)
    }

    private fun part(type: String, text: String) =
        JsonObject(mapOf("type" to JsonPrimitive(type), "text" to JsonPrimitive(text)))

    private fun additionalInfo(json: String) =
        part("additional_info", QuestionAnswerContextPrefix + json)

    private fun questionDoc(envelope: String, text: String) =
        JsonObject(
            mapOf(
                "version" to JsonPrimitive(1),
                "parts" to JsonArray(listOf(additionalInfo(envelope), part("text", text))),
            ),
        )

    private fun requestFromPayload(payload: String): ElicitationActionRequest {
        val request = elicitationModelRequest(payload)
        if (!request.payload.isChatQuestion) {
            assertNull(classifyConversationActionUrl(elicitationLink(payload), context))
        }
        return request
    }
}
