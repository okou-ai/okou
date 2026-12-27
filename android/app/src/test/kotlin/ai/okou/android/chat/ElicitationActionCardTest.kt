package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.politeLiveRegion
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

internal class ElicitationActionCardTest : ConversationActionCardTestFixture() {
    @Test
    fun shortRequiredChoiceCanBeRevisedBeforeSubmittingTheOriginalValue() {
        val jsonText =
            """"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","ALLOW_RESOURCE_ALWAYS","DENY_ONCE"],"enumNames":["Allow once","Always allow this file","Don't allow"]}"""
        val form = elicitationFixtureRequest(jsonText, """"approval_choice"""")
        render { ElicitationActionCard(form) }
        await("Decline to answer")
        text("Submit").assertIsNotEnabled()
        text("Always allow this file").performClick()
        text("Don't allow").performClick().assertIsSelected()
        onIdle { assertTrue(api.writes.isEmpty()) }
        text("Submit").clickAndExpect { awaitSubmitted() }
        assertTrue(
            singleWritePrompt()
                .contains(""""action":"accept","content":{"approval_choice":"DENY_ONCE"}"""),
        )
    }

    @Test
    fun cancellingARequestOmitsTheSelectedDefaultAndKeepsTheOriginalEventId() {
        val jsonText =
            """"region":{"type":"string","oneOf":[{"const":"eu","title":"Europe"},{"const":"us","title":"United States"}],"default":"eu"}"""
        val form = elicitationFixtureRequest(jsonText, """"region"""")
        render { ElicitationActionCard(form) }
        await("Cancel request")
        text("Europe").assertIsSelected()
        text("Cancel request").clickAndExpect { awaitSubmitted() }
        onIdle {
            val sent = api.writes.single()
            assertEquals(form.requestId, sent.clientEventId)
            assertTrue(
                sent.prompt
                    .orEmpty()
                    .contains("""{"elicitationId":"${form.requestId}","action":"cancel"}"""),
            )
        }
    }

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
    fun submitFocusesFirstInvalidFieldInSheet() {
        val extraFields = """"confirm":{"type":"boolean","title":"Confirm request"}"""
        val form = nameForm(extraFields = extraFields, extraRequired = """"confirm"""")
        render { ElicitationActionCard(form) }
        openSheet()
        val nameField = node(hasSetTextAction())
        text("Submit").clickAndExpect { await("This field is required.") }
        nameField.assertIsFocused()
    }

    @Test
    fun keyboardSheetFocusesTheFirstInvalidChoiceOverATouchCard() {
        val form =
            nameForm(
                required = false,
                extraFields = """"mode":{"type":"string","title":"Mode","enum":["Fast","Safe"]}""",
                extraRequired = """"mode"""",
            )
        render { ElicitationActionCard(form) }
        await(openableCard)
        withTouchMode(false) {
            openSheet()
            text("Submit").focus().assertIsFocused().press(Key.Enter)
            text("This field is required.").assertIsDisplayed()
            text("Fast").assertIsFocused()
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun validTableLinkStaysNavigableAndStreamingBareLinkWaitsForABoundary() {
        val link = elicitationFixtureLink()
        val otherThread = elicitationFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val final = mutableStateOf(false)
        val opened = mutableListOf<ConversationLink>()
        render {
            ActionCardMarkdown(
                source =
                    "| Request |\n| --- |\n| [Open request]($link) |\n| [Other chat]($otherThread) |\n\n$link",
                messageId = "elicitation-test",
                links = testLinkActions { clicked, _ -> opened += clicked },
                actionContext = ConversationActionContext(CHAT_PERSONAL),
                requireUrlTerminator = !final.value,
            )
        }
        tag("elicitation-action-card").assertDoesNotExist()
        val inertTexts =
            text("Other chat")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
        assertTrue(
            inertTexts.all { value ->
                value.getLinkAnnotations(0, value.length).isEmpty() &&
                    value
                        .getStringAnnotations(ConversationLinkAnnotation, 0, value.length)
                        .isEmpty()
            },
        )
        text("Open request").performFirstLinkClick()
        onIdle {
            assertEquals(1, opened.size)
            final.value = true
        }
        await("Submit")
        tag("elicitation-action-card").assertIsDisplayed()
        text("Decline").clickAndExpect { awaitSubmitted() }
        assertTrue(singleWritePrompt().contains(""""action":"decline"}"""))
    }

    @Test
    fun repeatedFormHasOneEditableSheetAfterBothRowsScrollAway() {
        val form = nameForm(required = false)
        lateinit var list: LazyListState
        render {
            list = rememberLazyListState()
            LazyColumn(state = list) {
                items(2) { ElicitationActionCard(form) }
                items(150) { Text("Message $it") }
            }
        }
        await(openableCard)
        compose.onAllNodes(openableCard).onLast().performClick()
        node(hasSetTextAction()).performTextInput("Ada")
        onIdle { list.requestScrollToItem(100) }
        assertMissingThenDisplayed(tag("elicitation-action-card"), tag("elicitation-action-sheet"))
        text("Submit").clickAndExpect { waitGone(hasTestTag("elicitation-action-sheet"), 5_000) }
        tag("elicitation-action-sheet").assertDoesNotExist()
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
    fun sheetHandlesChoiceMenuCheckboxesAndClearControls() {
        val form =
            elicitationFixtureRequest(
                """
                "region":{"type":"string","title":"Region","enum":["us","eu","ap","sa","af"],"enumNames":["US","EU","APAC","SA","Africa"]},
                "tags":{"type":"array","title":"Tags","items":{"anyOf":[{"const":"work","title":"Work"},{"const":"home","title":"Home"}]}},
                "notify":{"type":"boolean","title":"Notify me"}
                """
                    .trimIndent(),
                """"region","tags"""",
            )
        render { ElicitationActionCard(form) }
        openSheet()
        text("Select an option").scrollAndClick()
        awaitCardText("APAC").performClick()
        listOf("Work", "Home", "Notify me", "Clear").forEach { text(it).scrollAndClick() }
        text("Submit").clickAndExpect { awaitSubmitted() }
        val prompt = singleWritePrompt()
        assertTrue(prompt.contains(""""region":"ap""""))
        assertTrue(prompt.contains(""""tags":["work","home"]"""))
        assertFalse(prompt.contains(""""notify""""))
    }

    @Test
    fun failedSheetWritePreservesDraftAndAllowsDirectRetry() {
        val form = nameForm(notes = 7)
        render { ElicitationActionCard(form) }
        openSheet()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Ada")
        text("Note 6").performScrollTo()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        text("Submit").clickAndExpect { await("Couldn’t submit your response. Try again.") }
        tag("elicitation-action-card")
            .assert(hasText("Couldn’t submit your response. Try again.", substring = true))
        node(hasText("Couldn’t submit your response. Try again.") and inSheet).assertIsDisplayed()
        assertMissing("Check status")
        api.send = {}
        node(hasText("Submit") and inSheet).assertIsEnabled().clickAndExpect { awaitSubmitted() }
        onIdle {
            val expected = listOf(form.requestId, form.requestId)
            assertEquals(expected, api.writes.map { it.clientEventId })
            assertTrue(api.writes.last().prompt.orEmpty().contains(""""name":"Ada""""))
        }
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
    @Config(qualifiers = "en-rUS-w412dp-h480dp")
    fun invalidSubmitRevealsFirstInvalidFieldEvenOnRepeatedAttempts() {
        render { ElicitationActionCard(nameForm(notes = 10)) }
        openSheet()
        // Scroll away from the first required field, then submit invalid -> brings it into view.
        text("Note 9").performScrollTo()
        text("Display name (required)").assertIsNotDisplayed()
        node(hasText("Submit") and inSheet).clickAndExpect { await("This field is required.") }
        assertDisplayed("Display name (required)")
        // Scroll away again and repeat invalid submit -> brings it into view again.
        text("Note 9").performScrollTo()
        text("Display name (required)").assertIsNotDisplayed()
        node(hasText("Submit") and inSheet).clickAndSettle()
        assertDisplayed("Display name (required)")
        assertTrue(api.writes.isEmpty())
    }

    @Test
    fun openingSheetKeepsTheCardInPlaceAndUpdatesNonTextValidationAtZeroMotion() {
        val resolver = compose.activity.contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val savedScale = Settings.Global.getString(resolver, setting)
        try {
            Settings.Global.putFloat(resolver, setting, 0f)
            val form =
                elicitationFixtureRequest(
                    """
                    "mode":{"type":"string","title":"Mode","oneOf":[{"const":"fast","title":"Fast"},{"const":"safe","title":"Safe"}]},
                    "tags":{"type":"array","title":"Tags","items":{"anyOf":[{"const":"work","title":"Work"}]}}
                    """
                        .trimIndent(),
                    """"mode","tags"""",
                )
            render { ElicitationActionCard(form) }
            await(openableCard)
            val card = tag("elicitation-action-card")
            val initialHeight = card.bounds().run { bottom - top }
            openSheet()
            assertEquals(initialHeight, card.bounds().run { bottom - top })
            assertSheetAnswers { assertIsEnabled() }
            text("Submit").clickAndExpect { await("This field is required.") }
            await("Select at least one option.")
            text("This field is required.").assertIsDisplayed().assert(politeLiveRegion)
            text("Select at least one option.").assertIsDisplayed().assert(politeLiveRegion)
            text("Fast").assertIsNotFocused().clickAndExpect {
                assertMissing("This field is required.")
            }
            closeSheet()
        } finally {
            Settings.Global.putString(resolver, setting, savedScale)
        }
    }

    @Test
    fun inlineChoiceKeepsGapBelowMessageAndRendersStatusBelowChoices() {
        val form = approvalChoiceForm()
        render { ElicitationActionCard(form) }
        await("Allow once")
        val messageBounds = text(form.payload.message).bounds()
        val fieldLabelBounds = text("File access (required)").bounds()
        val reason =
            "Expected at least 8.dp gap between message (${messageBounds.bottom}) and inline field (${fieldLabelBounds.top})"
        assertTrue(reason, fieldLabelBounds.top - messageBounds.bottom >= 8.dp)
        val firstChoiceTop = text("Allow once").bounds().top
        val lastChoiceBottom = text("Don't allow").bounds().bottom
        text("Don't allow").performClick()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        text("Submit").performClick()
        val statusBounds = awaitCardText("Couldn’t submit your response. Try again.").bounds()
        val submitBounds = text("Submit").bounds()
        val failureMessage =
            "Expected inline status (${statusBounds.top}) below last choice ($lastChoiceBottom)"
        assertTrue(failureMessage, statusBounds.top >= lastChoiceBottom)
        assertTrue(
            "Expected inline status (${statusBounds.bottom}) above action buttons (${submitBounds.top})",
            statusBounds.bottom <= submitBounds.top,
        )
        assertEquals(firstChoiceTop, text("Allow once").bounds().top)
        assertEquals(lastChoiceBottom, text("Don't allow").bounds().bottom)
    }

    @Test
    @KeyboardInput
    fun inlinePendingActionSwapsOnlyTriggeredButtonAndRetainsSingleFocus() {
        withHeldSend {
            render { ElicitationActionCard(approvalChoiceForm()) }
            awaitCardText("Allow once").performClick()
            node(hasText("Decline to answer") and hasClickAction()).focusAndClick()
            val submittingButton = hasText("Submitting…") and hasClickAction()
            await(submittingButton)
            compose.onAllNodesWithText("Submitting…").assertCountEquals(1)
            node(submittingButton).assertIsNotEnabled().assertIsFocused().assert(politeLiveRegion)
            listOf("Submit", "Cancel request").forEach {
                node(hasText(it) and hasClickAction()).assertIsNotEnabled().assert(isNotFocusable())
            }
        }
    }

    @Test
    fun sheetBackedSubmitShowsItsProgressOnTheCard(): Unit = withHeldSend {
        render {
            ElicitationActionCard(
                elicitationFixtureRequest(""""owner":{"type":"string","title":"Owner"}"""),
            )
        }
        openSheet()
        node(hasSetTextAction()).performTextInput("ops")
        node(hasText("Submit") and hasClickAction() and inSheet).performClick()
        await(
            hasTestTag("elicitation-action-card") and hasText("Submitting…", substring = true),
        )
        assertSheetAnswers { assertIsNotEnabled() }
    }

    @Test
    fun nonMemberCardShowsCheckingSkeletonThenUnavailableOn404() {
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }
        render { ElicitationActionCard(envForm()) }
        awaitTag("elicitation-action-loading")
        assertMissing("Submit")
        gate.completeExceptionally(httpError(404))
        await("Action unavailable")
        assertDisplayed("Action unavailable")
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
        text("prod").performClick()
        text("Submit").assertIsEnabled().clickAndExpect { awaitSubmitted() }
        onIdle { assertEquals(1, api.writes.size) }
    }

    @Test
    fun userMessageBlocksRendersStructuredQuestionAnswersInLightAndDarkAndShare() {
        val block =
            questionAnswerBlock(
                HistoryQuestionAnswerItem("env", "Target environment", listOf("Staging")),
                HistoryQuestionAnswerItem("tags", "Included areas", listOf("API", "Mobile")),
            )
        val message =
            HistoryMessage(
                id = ElicitationTestId,
                runId = "22222222-2222-4222-8222-222222222222",
                role = HistoryRole.User,
                blocks = listOf(block),
                sourceSeqId = 1,
            )
        var renderShare by mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = !renderShare) {
                if (!renderShare) RenderQaBlocks(listOf(block))
                else ConversationShareMessage(message = message)
            }
        }
        assertDisplayed(
            tag("user_question_answer"),
            text("Target environment"),
            text("Staging"),
            text("Included areas"),
            text("API\nMobile"),
        )
        // Share preview renders the same structured block cleanly in light mode.
        compose.runOnUiThread { renderShare = true }
        val answerNode = tag("user_question_answer")
        assertDisplayed(answerNode, text("Target environment"), text("API\nMobile"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun questionAnswerAndReadFailureCardRemainReadableAtCompact320dpAnd200PercentFontScale() {
        api.observe = { _, _ -> throw httpError(503, retryAfter = 0) }
        val item = HistoryQuestionAnswerItem("deploy", "Deployment region", listOf("us-east-1"))
        val block = questionAnswerBlock(item)
        render(fontScale = 2f) {
            Column {
                ElicitationActionCard(envForm())
                RenderQaBlocks(listOf(block))
            }
        }
        await("Couldn’t check this request. You can still submit.")
        assertDisplayed(tag("user_question_answer"), text("Deployment region"), text("us-east-1"))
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

    /** The other answers to a form are in its sheet, with the questions. */
    private fun assertSheetAnswers(check: SemanticsNodeInteraction.() -> Unit) {
        for (label in listOf("Decline to answer", "Cancel request")) {
            node(hasText(label) and hasClickAction() and inSheet).check()
        }
    }

    private fun approvalChoiceForm() =
        elicitationFixtureRequest(
            """"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","DENY_ONCE"],"enumNames":["Allow once","Don't allow"]}""",
            """"approval_choice"""",
        )

    private fun envForm() =
        elicitationFixtureRequest(
            """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}""",
            """"env"""",
        )

    private fun questionAnswerBlock(vararg items: HistoryQuestionAnswerItem): HistoryBlock {
        val qa = HistoryQuestionAnswer(ElicitationTestId, items.toList())
        return HistoryBlock(
            kind = HistoryBlockKind.QuestionAnswer,
            text = formatQuestionAnswerText(qa.items),
            questionAnswer = qa,
        )
    }

    private fun singleWritePrompt(): String = onIdle { api.writes.single().prompt.orEmpty() }
}

internal class ElicitationQuestionTest : ConversationActionCardTestFixture() {
    private val chatForms = FeatureSwitchSnapshot(full = setOf("chatForms"))
    private val singleWriteIn =
        hasSetTextAction() and hasContentDescription("Or type your own answer")

    @Test
    fun inlineWriteInReplacesTheDefaultAndClearingItLeavesNoSelection() {
        switches.value = chatForms
        renderQuestion(regionForm("""["eu","us"]""", """["Europe","USA"]""", default = "eu"))
        await("Europe")
        val input = node(singleWriteIn)
        input.performTextInput("  ")
        text("Europe").assertIsSelected()
        input.replaceTextAndExpect("Japan") { text("Europe").assertIsNotSelected() }
        input.performTextClearance()
        text("Submit").assertIsNotEnabled()
        text("USA").performClick()
        input.performTextInput("  Canada  ")
        text("USA").assertIsNotSelected()
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"Canada"}""")
        assertDisplayed("Canada")
    }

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
        await("Europe")
        node(singleWriteIn).performTextInput("Japan")
        text("Submit").assertIsEnabled()
        val observe = api.observe
        resync(cards) { api.observe = { _, _ -> throw httpError(403) } }
        await("Action unavailable")
        node(singleWriteIn).assertDoesNotExist()
        resync(cards) { api.observe = observe }
        await("Europe")
        assertMissing("Japan")
        text("Submit").assertIsNotEnabled()
        node(singleWriteIn).performTextInput("Canada")
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"Canada"}""")
        assertDisplayed("Canada")
    }

    @Test
    fun choosingADropdownOptionRemovesTheTypedAnswer() {
        switches.value = chatForms
        val jsonText = """["us","eu","ap","sa","af"]"""
        val form = regionForm(jsonText, """["US","EU","APAC","SA","Africa"]""", required = false)
        renderQuestion(form)
        openSheet()
        node(singleWriteIn).performTextInput("Japan")
        text("Select an option").scrollAndClick()
        awaitCardText("APAC").clickAndExpect { assertMissing("Japan") }
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"ap"}""")
        assertDisplayed("APAC")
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
    fun multipleChoiceCountsDistinctResolvedValuesAndPreservesDraftOnRetry() {
        switches.value = chatForms
        val jsonText =
            """"tags":{"type":"array","title":"Tags","minItems":2,"maxItems":2,"items":{"anyOf":[{"const":"work","title":"Work"},{"const":"home","title":"Home"}]}}"""
        renderQuestion(elicitationFixtureRequest(jsonText, """"tags""""))
        openSheet()
        text("Work").performClick()
        val input = node(hasSetTextAction() and hasContentDescription("Add another answer"))
        input.performTextInput("  Work  ")
        text("Submit").clickAndExpect { text("Select at least 2.").assertExists() }
        input.replaceTextAndExpect("work") { text("Select at least 2.").assertExists() }
        text("Home").clickAndExpect { assertMissing("Select at least 2.") }
        input.performTextReplacement("  Studio  ")
        text("Submit").clickAndExpect { text("Select at most 2.").assertExists() }
        onIdle { assertTrue(api.writes.isEmpty()) }
        text("Home").performClick()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        text("Submit").clickAndExpect { await("Couldn’t submit your response. Try again.") }
        input.assert(hasText("  Studio  "))
        api.send = {}
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"tags":["work","Studio"]}""", attempts = 2)
        assertDisplayed("Work\nStudio")
        onIdle {
            assertEquals(api.writes.first().prompt, api.writes.last().prompt)
            assertTrue(api.writes.last().prompt.orEmpty().contains("Work, Studio"))
        }
    }

    @Test
    fun disablingChatFormsPreventsSendingAnAlreadyTypedAnswer() {
        val form = regionForm()
        val cards = renderQuestion(form)
        await("Europe")
        node(singleWriteIn).assertDoesNotExist()
        onIdle { switches.value = chatForms }
        node(singleWriteIn).performTextInput("Japan")
        text("Submit").assertIsEnabled()
        onIdle {
            switches.value = FeatureSwitchSnapshot(full = emptySet())
            checkNotNull(cards.elicitationActions).submit(form)
        }
        node(singleWriteIn).assertDoesNotExist()
        text("Submit").assertIsNotEnabled()
        onIdle { assertTrue(api.writes.isEmpty()) }
        text("USA").performClick()
        onIdle { switches.value = chatForms }
        assertMissing("Japan")
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"USA"}""")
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

    @Test
    fun clearingOptionalRadioPreservesLiveNotes() = clearAudienceAndSubmitNotes(dropdown = false)

    @Test
    fun clearingOptionalDropdownPreservesLiveNotes() = clearAudienceAndSubmitNotes(dropdown = true)

    private fun clearAudienceAndSubmitNotes(dropdown: Boolean) {
        val choices = if (dropdown) """["A","B","C","D","E"]""" else """["A","B"]"""
        val form =
            elicitationFixtureRequest(
                """"audience":{"type":"string","title":"Audience","enum":$choices},
                "notes":{"type":"string","title":"Notes"}""",
            )
        renderQuestion(form)
        openSheet()
        node(hasSetTextAction()).performTextInput("Send tomorrow")
        if (dropdown) {
            text("Select an option").scrollAndClick()
            await("A")
        }
        text("A").performClick()
        compose.onAllNodesWithText("Clear").assertCountEquals(2).onFirst().scrollAndClick()
        text("Send tomorrow").assertExists()
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"notes":"Send tomorrow"}""")
        assertDisplayed("Audience", "Skipped", "Send tomorrow")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun emptyOptionalQuestionsRequireExplicitSkipAndCancelSendsNothing() {
        val form =
            elicitationFixtureRequest(
                """"audience":{"type":"string","title":"Audience","enum":["A","B"]},
                "notes":{"type":"string","title":"Notes","minLength":2}""",
            )
        val cards = renderQuestion(form, fontScale = 2f)
        openSheet()
        assertDisplayed("Skip all")
        closeSheet()
        onIdle { assertTrue(api.writes.isEmpty()) }
        openSheet()
        text("A").scrollAndClick()
        assertDisplayed("Submit")
        text("Clear").scrollAndClick()
        assertDisplayed("Skip all")
        node(hasSetTextAction()).performScrollTo().performTextInput("x")
        text("Submit").performClick()
        onIdle { assertTrue(api.writes.isEmpty()) }
        node(hasSetTextAction()).performTextClearance()
        withHeldSend {
            text("Skip all").assertIsDisplayed().clickAndExpect { awaitIn("Submitting…", inSheet) }
            node(hasText("Submitting…") and inSheet).assertIsNotEnabled()
            node(hasText("Decline to answer") and inSheet).assertIsNotEnabled()
            onIdle { cards.dismissOverlays() }
            tag("elicitation-action-sheet").assertDoesNotExist()
            tag("elicitation-action-card")
                .assert(hasText("Submitting…", substring = true))
                .assertIsDisplayed()
        }
        checkQuestionReceipt("decline", null)
        compose.onAllNodesWithText("Skipped").assertCountEquals(2)
    }

    @Test
    fun deferredReadFailureHoldsNoticeDuringFollowUpAndPreservesChoiceAfterFinalExhaustion() {
        val firstFinalGate = SuspendGate()
        val recoveryFollowUpGate = SuspendGate()
        val secondFinalGate = SuspendGate()
        val failingFollowUpGate = SuspendGate()
        var reads = 0
        api.observe = { thread, event ->
            when (++reads) {
                1,
                2 -> throw httpError(503, retryAfter = 0)
                3 -> {
                    firstFinalGate.hold()
                    throw httpError(503, retryAfter = 0)
                }
                4 -> {
                    recoveryFollowUpGate.hold()
                    InputObservation(thread, event, disposition = null)
                }
                5,
                6 -> throw httpError(503, retryAfter = 0)
                7 -> {
                    secondFinalGate.hold()
                    throw httpError(503, retryAfter = 0)
                }
                8 -> {
                    failingFollowUpGate.hold()
                    throw httpError(503, retryAfter = 0)
                }
                else -> throw httpError(503, retryAfter = 0)
            }
        }
        val notice = "Couldn’t check this request. You can still submit."
        val cards = renderQuestion(regionForm())
        completeOnExit(
            firstFinalGate.release,
            recoveryFollowUpGate.release,
            secondFinalGate.release,
            failingFollowUpGate.release,
        ) {
            compose.waitUntil(5_000) { firstFinalGate.started.isCompleted }
            resync(cards)
            onIdle { firstFinalGate.release.complete(Unit) }
            compose.waitUntil(5_000) { recoveryFollowUpGate.started.isCompleted }
            assertMissing(notice, "Submit")

            onIdle { recoveryFollowUpGate.release.complete(Unit) }
            await("Submit")
            assertMissing(notice)

            text("USA").performClick().assertIsSelected()
            resync(cards)
            compose.waitUntil(5_000) { secondFinalGate.started.isCompleted }
            resync(cards)
            onIdle { secondFinalGate.release.complete(Unit) }
            compose.waitUntil(5_000) { failingFollowUpGate.started.isCompleted }
            assertMissing(notice)

            onIdle { failingFollowUpGate.release.complete(Unit) }
            awaitCardText(notice).assert(politeLiveRegion)
            text("USA").assertIsSelected()
            text("Submit").assertEnabledAndClick()
            checkQuestionReceipt("accept", """{"region":"USA"}""")
        }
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
