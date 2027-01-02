package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.politeLiveRegion
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.height
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ElicitationActionCardTest : ConversationActionCardTestFixture() {
    @Test
    fun sheetValidatesBeforeSubmittingAndClosingItDiscardsTheDraft() {
        render { ElicitationActionCard(nameForm()) }
        openSheet()
        text("Submit").clickAndExpect { await("This field is required.") }
        node(hasSetTextAction()).assertIsFocused().performTextInput("Discard")
        closeSheet()
        openSheet()
        text("Submit").clickAndExpect { await("This field is required.") }
        node(hasSetTextAction()).performTextInput("Ada")
        text("Submit").clickAndExpect { awaitSubmitted() }
        assertTrue(singleWritePrompt().contains(""""name":"Ada""""))
    }

    @Test
    @KeyboardInput
    fun closingTheSheetReturnsKeyboardFocusToItsCard() {
        render { ElicitationActionCard(nameForm(required = false)) }
        await(openableCard)
        val card = node(openableCard)
        card.focus().assertIsFocused().press(Key.Enter)
        awaitTag("elicitation-action-sheet")
        closeSheet()
        card.assertIsFocused()
    }

    @Test
    fun passiveReceiptClosingSheetUnblocksOpeningAnotherFormAfterChatSwitch() {
        val formA = nameForm()
        val newThreadId = "11111111-1111-4111-8111-111111111111"
        val formB =
            formA.copy(requestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", threadId = newThreadId)
        val history = MutableStateFlow(ConversationUiState())
        val activeForm = mutableStateOf(formA)
        render(history = history) { ElicitationActionCard(activeForm.value) }
        openSheet()
        history.value = historyWithInput(formA.threadId, formA.requestId)
        awaitSubmitted()
        tag("elicitation-action-sheet").assertDoesNotExist()
        history.value = ConversationUiState()
        activeForm.value = formB
        openSheet()
    }

    @Test
    fun nonMemberCardShowsCheckingSkeletonThenUnavailableOn404() {
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }
        render { ElicitationActionCard(envForm()) }
        awaitTag("elicitation-action-loading")
        val height = tag("elicitation-action-card").getUnclippedBoundsInRoot().height
        assertMissing("dev", "prod", "Submit")
        gate.completeExceptionally(httpError(404))
        await("Action unavailable")
        assertDisplayed("Action unavailable")
        assertEquals(
            height,
            tag("conversation_unavailable_action_card").getUnclippedBoundsInRoot().height,
        )
        assertMissing("prod", "Submit")
    }

    @Test
    fun accessLossDismissesTheOpenQuestionAndHidesItsActions() {
        val cards = render { ElicitationActionCard(nameForm()) }
        openSheet()
        node(hasSetTextAction()).performTextInput("Ada")
        resync(cards) { api.observe = { _, _ -> throw httpError(403) } }
        await("Action unavailable")
        assertMissing(tag("elicitation-action-sheet"), tag("elicitation-action-card"))
        onIdle {
            assertNull(cards.activeOverlay)
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun nonMemberCardShowsNonErrorReadFailureNoteWhileKeepingSubmitInteractive() {
        api.observe = { _, _ -> throw httpError(503, retryAfter = 0) }
        render { ElicitationActionCard(envForm()) }
        awaitCardText("Couldn’t check this request. You can still submit.").assert(politeLiveRegion)
        val card = tag("elicitation-action-card")
        val height = card.getUnclippedBoundsInRoot().height
        text("prod").performClick()
        text("Submit").assertIsEnabled().clickAndExpect { awaitSubmitted() }
        assertEquals(height, card.getUnclippedBoundsInRoot().height)
        assertMissing("dev", "prod", "Submit")
        onIdle { assertEquals(1, api.writes.size) }
    }

    private fun nameForm(
        required: Boolean = true,
        notes: Int = 0,
        extraFields: String = "",
        extraRequired: String = "",
    ): ElicitationActionRequest {
        val fields = buildList {
            add(""""name":{"type":"string","title":"Display name"}""")
            repeat(notes) { add(""""note$it":{"type":"string","title":"Note $it"}""") }
            if (extraFields.isNotEmpty()) add(extraFields)
        }
            .joinToString(",")
        val jsonText = """"name"""".takeIf { required }
        val req =
            listOfNotNull(jsonText, extraRequired.takeIf { it.isNotEmpty() }).joinToString(",")
        return elicitationFixtureRequest(fields, req)
    }

    private fun envForm() =
        elicitationFixtureRequest(
            """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}""",
            """"env"""",
        )

    private fun singleWritePrompt(): String = onIdle { api.writes.single().prompt.orEmpty() }
}

internal class ElicitationQuestionTest : ConversationActionCardTestFixture() {
    private val chatForms = FeatureSwitchSnapshot(full = setOf("chatForms"))
    private val singleWriteIn =
        hasSetTextAction() and hasContentDescription("Or type your own answer")

    @Test
    fun clearingAWriteInBeforeTheNextFrameCannotSubmitThePreviousChoice() {
        switches.value = chatForms
        renderQuestion(regionForm(default = "Europe"))
        await("Europe")
        val input = node(singleWriteIn)
        input.performTextReplacement("x".repeat(ElicitationMaxTextLength + 1))
        text("Europe").assertIsSelected()
        val submit =
            checkNotNull(
                text("Submit").fetchSemanticsNode().config[SemanticsActions.OnClick].action,
            )
        input.performSemanticsAction(SemanticsActions.SetText) { setText ->
            assertTrue(setText(AnnotatedString("Japan")))
            assertTrue(setText(AnnotatedString("")))
            assertTrue(submit())
        }
        text("Europe").assertIsNotSelected()
        text("Submit").assertIsNotEnabled()
        onIdle { assertTrue(api.writes.isEmpty()) }
    }

    @Test
    fun inlineWriteInReturnsEmptyWhenResyncRestoresAccessWithoutRemounting() {
        switches.value = chatForms
        val cards = renderQuestion(regionForm())
        await(singleWriteIn)
        val height = tag("elicitation-action-card").getUnclippedBoundsInRoot().height
        node(singleWriteIn).performTextInput("Japan")
        text("Submit").assertIsEnabled()
        val observe = api.observe
        resync(cards) { api.observe = { _, _ -> throw httpError(403) } }
        await("Action unavailable")
        node(singleWriteIn).assertDoesNotExist()
        assertEquals(
            height,
            tag("conversation_unavailable_action_card").getUnclippedBoundsInRoot().height,
        )
        resync(cards) { api.observe = observe }
        await("Europe")
        assertEquals(height, tag("elicitation-action-card").getUnclippedBoundsInRoot().height)
        assertMissing("Japan")
        text("Submit").assertIsNotEnabled()
        node(singleWriteIn).performTextInput("Canada")
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"Canada"}""")
        assertDisplayed("Canada")
    }

    @Test
    fun optionalWriteInUsesTheLabelValueAndAnEmptyAnswerCanBeSkipped() {
        switches.value = chatForms
        renderQuestion(regionForm("""["eu","us"]""", """["Europe","USA"]""", required = false))
        openSheet()
        text("Europe").performClick()
        val input = node(singleWriteIn)
        input.performTextInput("Canada")
        text("Europe").assertIsNotSelected()
        text("Clear").performClick()
        input.performTextInput("  ")
        assertDisplayed("Skip all")
        input.performTextReplacement("  USA  ")
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"us"}""")
        assertDisplayed("USA")
    }

    @Test
    fun workspaceDecisionSheetRejectsAnUnlistedValueEvenWithChatForms() {
        switches.value = chatForms
        val jsonText = """"decision":{"type":"string","title":"Access","enum":["Allow","Deny"]}"""
        val question = elicitationFixtureRequest(jsonText)
        val approval = question.copy(payload = question.payload.copy(source = "google-drive"))
        val cards = renderQuestion(approval)
        openSheet()
        node(hasSetTextAction()).assertDoesNotExist()
        onIdle {
            checkNotNull(cards.elicitationActions)
                .submit(approval, mapOf("decision" to JsonPrimitive("custom")))
        }
        text("Enter a valid value.").assertExists()
        onIdle { assertTrue(api.writes.isEmpty()) }
    }

    private var receipt by mutableStateOf<List<HistoryBlock>?>(null)

    private fun regionForm(
        values: String = """["Europe","USA"]""",
        names: String? = null,
        default: String? = null,
        required: Boolean = true,
    ): ElicitationActionRequest {
        val extra = buildString {
            if (names != null) append(""","enumNames":$names""")
            if (default != null) append(""","default":"$default"""")
        }
        val jsonText = """"region":{"type":"string","title":"Region","enum":$values$extra}"""
        return elicitationFixtureRequest(jsonText, if (required) """"region"""" else "")
    }

    private fun renderQuestion(form: ElicitationActionRequest, fontScale: Float = 1f) =
        render(fontScale = fontScale) {
            val blocks = receipt
            if (blocks == null) ElicitationActionCard(form) else RenderQaBlocks(blocks)
        }

    private fun checkQuestionReceipt(action: String, content: String?, attempts: Int = 1) {
        awaitSubmitted()
        onIdle {
            assertEquals(attempts, api.writes.size)
            val sent = api.writes.last()
            val wire =
                checkNotNull(sent.prompt).substringAfter("```json\n").substringBefore("\n```")
            val document =
                Json.encodeToJsonElement(
                    SendRequestVariant1UserMessage.serializer(),
                    sent.userMessage,
                )
            val parts = document.jsonObject.getValue("parts").jsonArray
            val context = parts.first().jsonObject.str("text")
            for (json in listOf(wire, context.removePrefix(QuestionAnswerContextPrefix))) {
                val decision = parseJsonObject(json)
                assertEquals(JsonPrimitive(action), decision["action"])
                assertEquals(content?.let { Json.parseToJsonElement(it) }, decision["content"])
            }
            receipt = projectUserMessageBlocks(document)
        }
        tag("user_question_answer").assertIsDisplayed()
    }
}
