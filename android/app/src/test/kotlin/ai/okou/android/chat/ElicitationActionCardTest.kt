package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.bounds
import ai.okou.android.focus
import ai.okou.android.node
import ai.okou.android.press
import ai.okou.android.resolvePalette
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitGone
import ai.okou.android.withKeyboardInput
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class ElicitationActionCardTest : ConversationActionCardTestFixture() {
    @Test
    fun shortRequiredChoiceCanBeRevisedBeforeSubmittingTheOriginalValue() {
        val form =
            elicitationFixtureRequest(
                """"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","ALLOW_RESOURCE_ALWAYS","DENY_ONCE"],"enumNames":["Allow once","Always allow this file","Don't allow"]}""",
                """"approval_choice"""",
            )
        render { ElicitationActionCard(form) }
        await("Decline to answer")
        text("Submit").assertIsNotEnabled()
        text("Always allow this file").performClick()
        text("Don't allow").performClick().assertIsSelected()
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
        text("Submit").performClick()
        await("Response submitted")
        assertTrue(
            singleWritePrompt()
                .contains(""""action":"accept","content":{"approval_choice":"DENY_ONCE"}"""),
        )
    }

    @Test
    fun cancellingARequestOmitsTheSelectedDefaultAndKeepsTheOriginalEventId() {
        val form =
            elicitationFixtureRequest(
                """"region":{"type":"string","oneOf":[{"const":"eu","title":"Europe"},{"const":"us","title":"United States"}],"default":"eu"}""",
                """"region"""",
            )
        render { ElicitationActionCard(form) }
        await("Cancel request")
        text("Europe").assertIsSelected()
        text("Cancel request").performClick()
        await("Response submitted")
        compose.runOnIdle {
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
    fun sheetValidatesBeforeSubmittingAndCancelDiscardsTheDraft() {
        render { ElicitationActionCard(nameForm()) }
        openSheet()
        text("Submit").performClick()
        await("This field is required.")
        node(hasSetTextAction()).performTextInput("Discard")
        text("Cancel").performClick()
        awaitEnabled("Answer")
        text("Answer").performClick()
        text("Submit").performClick()
        await("This field is required.")
        node(hasSetTextAction()).performTextInput("Ada")
        text("Submit").performClick()
        await("Response submitted")
        assertTrue(singleWritePrompt().contains(""""name":"Ada""""))
    }

    @Test
    fun submitFocusesFirstInvalidFieldInSheet() = compose.withKeyboardInput {
        val form =
            nameForm(
                extraFields = """"confirm":{"type":"boolean","title":"Confirm request"}""",
                extraRequired = """"confirm"""",
            )
        render { ElicitationActionCard(form) }
        openSheet()

        val nameField = node(hasSetTextAction())
        text("Submit").performClick()
        await("This field is required.")
        nameField.assertIsFocused()
    }

    @Test
    fun validTableLinkStaysNavigableAndStreamingBareLinkWaitsForABoundary() {
        val link = elicitationFixtureLink()
        val otherThread = elicitationFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val final = mutableStateOf(false)
        val opened = mutableListOf<ConversationLink>()
        render {
            HistoryMarkdown(
                source =
                    "| Request |\n| --- |\n| [Open request]($link) |\n| [Other chat]($otherThread) |\n\n$link",
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "elicitation-test",
                artifactTurnKey = "elicitation-test",
                links = ConversationLinkActions({ clicked, _ -> opened += clicked }, null, {}),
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
        compose.runOnIdle {
            assertEquals(1, opened.size)
            final.value = true
        }
        await("Submit")
        tag("elicitation-action-card").assertIsDisplayed()
        text("Decline").performClick()
        await("Response submitted")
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
        await("Answer")
        compose.onAllNodesWithText("Answer").onLast().performClick()
        node(hasSetTextAction()).performTextInput("Ada")
        compose.runOnIdle { list.requestScrollToItem(100) }
        tag("elicitation-action-card").assertDoesNotExist()
        tag("elicitation-action-sheet").assertIsDisplayed()
        text("Submit").performClick()
        waitGone(hasTestTag("elicitation-action-sheet"), 5_000)
        tag("elicitation-action-sheet").assertDoesNotExist()
        assertTrue(singleWritePrompt().contains(""""name":"Ada""""))
    }

    @Test
    fun cancelReturnsKeyboardFocusToTheAnswerButton() = compose.withKeyboardInput {
        render { ElicitationActionCard(nameForm(required = false)) }
        await("Answer")
        val answer = text("Answer")
        answer.focus().assertIsFocused().press(Key.Enter)
        await("Cancel")
        text("Cancel").performSemanticsAction(SemanticsActions.OnClick)
        awaitEnabled("Answer")
        answer.assertIsFocused()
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
        text("Select an option").performScrollTo().performClick()
        await("APAC")
        text("APAC").performClick()
        listOf("Work", "Home", "Notify me", "Clear").forEach {
            text(it).performScrollTo().performClick()
        }
        text("Submit").performClick()
        await("Response submitted")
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
        text("Submit").performClick()
        await("Couldn’t submit your response. Try again.")
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        node(
                hasText("Couldn’t submit your response. Try again.") and inCard,
                useUnmergedTree = true,
            )
            .assertTextColor(colors.error)
        node(hasText("Couldn’t submit your response. Try again.") and inSheet).assertIsDisplayed()
        text("Check status").assertDoesNotExist()
        api.send = {}
        node(hasText("Submit") and inSheet).assertIsEnabled().performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertEquals(2, api.writes.size)
            assertEquals(
                listOf(form.requestId, form.requestId),
                api.writes.map { it.clientEventId },
            )
            assertTrue(api.writes.last().prompt.orEmpty().contains(""""name":"Ada""""))
        }
    }

    @Test
    fun passiveReceiptClosingSheetUnblocksOpeningAnotherFormAfterChatSwitch() {
        val formA = nameForm()
        val formB =
            formA.copy(
                requestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                threadId = "11111111-1111-4111-8111-111111111111",
            )
        val history = MutableStateFlow(ConversationUiState())
        val activeForm = mutableStateOf(formA)
        render(history = history) { ElicitationActionCard(activeForm.value) }
        openSheet()

        history.value = historyWithInput(formA.threadId, formA.requestId, FollowupDelivery.Sent)
        await("Response submitted")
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
        node(hasText("Submit") and inSheet).performClick()
        await("This field is required.")
        text("Display name (required)").assertIsDisplayed()

        // Scroll away again and repeat invalid submit -> brings it into view again.
        text("Note 9").performScrollTo()
        text("Display name (required)").assertIsNotDisplayed()
        node(hasText("Submit") and inSheet).performClick()
        compose.waitForIdle()
        text("Display name (required)").assertIsDisplayed()
        assertTrue(api.writes.isEmpty())
    }

    @Test
    fun openingSheetKeepsCardButtonsDisabledAndUpdatesNonTextValidationAtZeroMotion() {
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
            await("Answer")
            val card = tag("elicitation-action-card")
            val initialHeight = card.bounds().run { bottom - top }

            text("Answer").performClick()
            tag("elicitation-action-sheet").assertIsDisplayed()
            assertEquals(initialHeight, card.bounds().run { bottom - top })
            assertCardDisabled()

            text("Submit").performClick()
            await("This field is required.")
            await("Select at least one option.")
            text("This field is required.").assertIsDisplayed().assert(politeLiveRegion)
            text("Select at least one option.").assertIsDisplayed().assert(politeLiveRegion)
            text("Fast").performClick()
            text("This field is required.").assertDoesNotExist()
            text("Cancel").performClick()
            awaitEnabled("Answer")
            text("Decline to answer").assertIsEnabled()
            text("Cancel request").assertIsEnabled()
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
        assertTrue(
            "Expected at least 8.dp gap between message (${messageBounds.bottom}) and inline field (${fieldLabelBounds.top})",
            fieldLabelBounds.top - messageBounds.bottom >= 8.dp,
        )
        val firstChoiceTop = text("Allow once").bounds().top
        val lastChoiceBottom = text("Don't allow").bounds().bottom

        text("Don't allow").performClick()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        text("Submit").performClick()
        await("Couldn’t submit your response. Try again.")

        val statusBounds = text("Couldn’t submit your response. Try again.").bounds()
        val submitBounds = text("Submit").bounds()
        assertTrue(
            "Expected inline status (${statusBounds.top}) below last choice ($lastChoiceBottom)",
            statusBounds.top >= lastChoiceBottom,
        )
        assertTrue(
            "Expected inline status (${statusBounds.bottom}) above action buttons (${submitBounds.top})",
            statusBounds.bottom <= submitBounds.top,
        )
        assertEquals(firstChoiceTop, text("Allow once").bounds().top)
        assertEquals(lastChoiceBottom, text("Don't allow").bounds().bottom)
    }

    @Test
    fun inlinePendingActionSwapsOnlyTriggeredButtonAndRetainsSingleFocus() =
        compose.withKeyboardInput {
            withHeldSend {
                render { ElicitationActionCard(approvalChoiceForm()) }
                await("Allow once")
                text("Allow once").performClick()

                node(hasText("Decline to answer") and hasClickAction()).focusAndClick()

                val submittingButton = hasText("Submitting…") and hasClickAction()
                await(submittingButton)
                compose.onAllNodesWithText("Submitting…").assertCountEquals(1)
                node(submittingButton)
                    .assertIsNotEnabled()
                    .assertIsFocused()
                    .assert(politeLiveRegion)
                listOf("Submit", "Cancel request").forEach {
                    node(hasText(it) and hasClickAction())
                        .assertIsNotEnabled()
                        .assert(isNotFocusable())
                }
            }
        }

    @Test
    fun sheetBackedSubmitRetainsCardStatusNoteWhenNoInlineButtonSwaps() = withHeldSend {
        val form = elicitationFixtureRequest(""""owner":{"type":"string","title":"Owner"}""")
        render { ElicitationActionCard(form) }
        openSheet()
        node(hasSetTextAction()).performTextInput("ops")
        node(hasText("Submit") and hasClickAction() and inSheet).performClick()

        awaitIn("Submitting…", inCard)
        node(hasText("Submitting…") and hasClickAction() and inCard).assertDoesNotExist()
        assertCardDisabled()
    }

    @Test
    fun nonMemberCardShowsCheckingSkeletonThenUnavailableOn404() {
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }
        render { ElicitationActionCard(envForm()) }
        awaitTag("elicitation-action-loading")
        text("Submit").assertDoesNotExist()

        gate.completeExceptionally(ApiFailure.Http(404, null, null, null))
        await("Action unavailable")
        text("Action unavailable").assertIsDisplayed()
    }

    @Test
    fun accessLossDismissesTheOpenQuestionAndHidesItsActions() {
        val cards = render { ElicitationActionCard(nameForm()) }
        openSheet()
        node(hasSetTextAction()).performTextInput("Ada")
        resync(cards) { api.observe = { _, _ -> throw ApiFailure.Http(403, null, null, null) } }
        await("Action unavailable")
        assertMissing(tag("elicitation-action-sheet"), tag("elicitation-action-card"))
        compose.runOnIdle {
            assertNull(cards.activeOverlay)
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun nonMemberCardShowsNonErrorReadFailureNoteWhileKeepingSubmitInteractive() {
        api.observe = { _, _ -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0) }
        render { ElicitationActionCard(envForm()) }
        await("Couldn’t check this request. You can still submit.")
        text("Couldn’t check this request. You can still submit.").assert(politeLiveRegion)
        text("prod").performClick()
        text("Submit").assertIsEnabled().performClick()
        await("Response submitted")
        compose.runOnIdle { assertEquals(1, api.writes.size) }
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
        assertDisplayed(
            tag("user_question_answer"),
            text("Target environment"),
            text("API\nMobile"),
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun questionAnswerAndReadFailureCardRemainReadableAtCompact320dpAnd200PercentFontScale() {
        api.observe = { _, _ -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0) }
        val block =
            questionAnswerBlock(
                HistoryQuestionAnswerItem("deploy", "Deployment region", listOf("us-east-1")),
            )
        render(fontScale = 2f) {
            Column {
                ElicitationActionCard(envForm())
                RenderQaBlocks(listOf(block))
            }
        }
        await("Couldn’t check this request. You can still submit.")
        assertDisplayed(
            tag("user_question_answer"),
            text("Deployment region"),
            text("us-east-1"),
        )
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
        val req =
            listOfNotNull(
                    """"name"""".takeIf { required },
                    extraRequired.takeIf { it.isNotEmpty() },
                )
                .joinToString(",")
        return elicitationFixtureRequest(fields, req)
    }

    private fun assertCardDisabled() {
        for (label in listOf("Answer", "Decline to answer", "Cancel request")) {
            node(hasText(label) and hasClickAction() and inCard)
                .assertIsDisplayed()
                .assertIsNotEnabled()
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

    private fun singleWritePrompt(): String = compose.runOnIdle {
        api.writes.single().prompt.orEmpty()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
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
        input.performTextReplacement("Japan")
        text("Europe").assertIsNotSelected()
        input.performTextClearance()
        text("Submit").assertIsNotEnabled()
        text("USA").performClick()
        input.performTextInput("  Canada  ")
        text("USA").assertIsNotSelected()
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"Canada"}""")
        text("Canada").assertIsDisplayed()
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
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
    }

    @Test
    fun inlineWriteInReturnsEmptyWhenResyncRestoresAccessWithoutRemounting() {
        switches.value = chatForms
        val cards = renderQuestion(regionForm())
        await("Europe")
        node(singleWriteIn).performTextInput("Japan")
        text("Submit").assertIsEnabled()
        val observe = api.observe
        resync(cards) { api.observe = { _, _ -> throw ApiFailure.Http(403, null, null, null) } }
        await("Action unavailable")
        node(singleWriteIn).assertDoesNotExist()

        resync(cards) { api.observe = observe }
        await("Europe")
        text("Japan").assertDoesNotExist()
        text("Submit").assertIsNotEnabled()
        node(singleWriteIn).performTextInput("Canada")
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"Canada"}""")
        text("Canada").assertIsDisplayed()
    }

    @Test
    fun choosingADropdownOptionRemovesTheTypedAnswer() {
        switches.value = chatForms
        val form =
            regionForm(
                """["us","eu","ap","sa","af"]""",
                """["US","EU","APAC","SA","Africa"]""",
                required = false,
            )
        renderQuestion(form)
        openSheet()
        node(singleWriteIn).performTextInput("Japan")
        text("Select an option").performScrollTo().performClick()
        await("APAC")
        text("APAC").performClick()
        text("Japan").assertDoesNotExist()
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"ap"}""")
        text("APAC").assertIsDisplayed()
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
        text("Skip all").assertIsDisplayed()
        input.performTextReplacement("  USA  ")
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"us"}""")
        text("USA").assertIsDisplayed()
    }

    @Test
    fun multipleChoiceCountsDistinctResolvedValuesAndPreservesDraftOnRetry() {
        switches.value = chatForms
        val form =
            elicitationFixtureRequest(
                """"tags":{"type":"array","title":"Tags","minItems":2,"maxItems":2,"items":{"anyOf":[{"const":"work","title":"Work"},{"const":"home","title":"Home"}]}}""",
                """"tags"""",
            )
        renderQuestion(form)
        openSheet()
        text("Work").performClick()
        val input = node(hasSetTextAction() and hasContentDescription("Add another answer"))
        input.performTextInput("  Work  ")
        text("Submit").performClick()
        text("Select at least 2.").assertExists()
        input.performTextReplacement("work")
        text("Select at least 2.").assertExists()
        text("Home").performClick()
        text("Select at least 2.").assertDoesNotExist()
        input.performTextReplacement("  Studio  ")
        text("Submit").performClick()
        text("Select at most 2.").assertExists()
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
        text("Home").performClick()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        text("Submit").performClick()
        await("Couldn’t submit your response. Try again.")
        input.assert(hasText("  Studio  "))
        api.send = {}
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"tags":["work","Studio"]}""", attempts = 2)
        text("Work\nStudio").assertIsDisplayed()
        compose.runOnIdle {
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
        compose.runOnIdle { switches.value = chatForms }
        node(singleWriteIn).performTextInput("Japan")
        text("Submit").assertIsEnabled()
        compose.runOnIdle {
            switches.value = FeatureSwitchSnapshot(full = emptySet())
            checkNotNull(cards.elicitationActions).submit(form)
        }
        node(singleWriteIn).assertDoesNotExist()
        text("Submit").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
        text("USA").performClick()
        compose.runOnIdle { switches.value = chatForms }
        text("Japan").assertDoesNotExist()
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"region":"USA"}""")
    }

    @Test
    fun workspaceDecisionSheetRejectsAnUnlistedValueEvenWithChatForms() {
        switches.value = chatForms
        val question =
            elicitationFixtureRequest(
                """"decision":{"type":"string","title":"Access","enum":["Allow","Deny"]}""",
            )
        val approval = question.copy(payload = question.payload.copy(source = "google-drive"))
        val cards = renderQuestion(approval)
        openSheet()
        node(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle {
            checkNotNull(cards.elicitationActions)
                .submit(approval, mapOf("decision" to JsonPrimitive("custom")))
        }
        text("Enter a valid value.").assertExists()
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
    }

    @Test
    fun clearingOptionalRadioPreservesLiveNotes() {
        clearAudienceAndSubmitNotes(dropdown = false)
    }

    @Test
    fun clearingOptionalDropdownPreservesLiveNotes() {
        clearAudienceAndSubmitNotes(dropdown = true)
    }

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
            text("Select an option").performScrollTo().performClick()
            await("A")
        }
        text("A").performClick()
        compose
            .onAllNodesWithText("Clear")
            .assertCountEquals(2)
            .onFirst()
            .performScrollTo()
            .performClick()
        text("Send tomorrow").assertExists()
        text("Submit").performClick()
        checkQuestionReceipt("accept", """{"notes":"Send tomorrow"}""")
        assertDisplayed(text("Audience"), text("Skipped"), text("Send tomorrow"))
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
        text("Skip all").assertIsDisplayed()
        text("Cancel").performClick()
        awaitEnabled("Answer")
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
        openSheet()
        text("A").performScrollTo().performClick()
        text("Submit").assertIsDisplayed()
        text("Clear").performScrollTo().performClick()
        text("Skip all").assertIsDisplayed()
        node(hasSetTextAction()).performScrollTo().performTextInput("x")
        text("Submit").performClick()
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
        node(hasSetTextAction()).performTextClearance()
        withHeldSend {
            text("Skip all").assertIsDisplayed().performClick()
            awaitIn("Submitting…", inSheet)
            node(hasText("Submitting…") and inSheet).assertIsNotEnabled()
            node(hasText("Decline to answer") and inCard).assertIsNotEnabled()
            compose.runOnIdle { cards.dismissOverlays() }
            tag("elicitation-action-sheet").assertDoesNotExist()
            node(hasText("Submitting…") and inCard).assertIsDisplayed()
            node(hasText("Decline to answer") and inCard).assertIsNotEnabled()
        }
        checkQuestionReceipt("decline", null)
        compose.onAllNodesWithText("Skipped").assertCountEquals(2)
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
        return elicitationFixtureRequest(
            """"region":{"type":"string","title":"Region","enum":$values$extra}""",
            if (required) """"region"""" else "",
        )
    }

    private fun renderQuestion(form: ElicitationActionRequest, fontScale: Float = 1f) =
        render(fontScale = fontScale) {
            val blocks = receipt
            if (blocks == null) ElicitationActionCard(form) else RenderQaBlocks(blocks)
        }

    private fun checkQuestionReceipt(action: String, content: String?, attempts: Int = 1) {
        await("Response submitted")
        compose.runOnIdle {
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
            val context = parts.first().jsonObject.getValue("text").jsonPrimitive.content
            for (json in listOf(wire, context.removePrefix(QuestionAnswerContextPrefix))) {
                val decision = Json.parseToJsonElement(json).jsonObject
                assertEquals(JsonPrimitive(action), decision["action"])
                assertEquals(content?.let { Json.parseToJsonElement(it) }, decision["content"])
            }
            receipt = projectUserMessageBlocks(document)
        }
        tag("user_question_answer").assertIsDisplayed()
    }
}
