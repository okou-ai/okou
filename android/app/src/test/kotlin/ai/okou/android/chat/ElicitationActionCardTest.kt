package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.resolvePalette
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class ElicitationActionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = ViewModelStore()
    private val api = ElicitationTestComposer()

    @After
    fun dispose() {
        compose.runOnIdle { store.clear() }
    }

    @Test
    fun shortRequiredChoiceCanBeRevisedBeforeSubmittingTheOriginalValue() {
        val form =
            elicitationFixtureRequest(
                """"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","ALLOW_RESOURCE_ALWAYS","DENY_ONCE"],"enumNames":["Allow once","Always allow this file","Don't allow"]}""",
                """"approval_choice"""",
            )
        render { ElicitationActionCard(form) }
        await("Decline to answer")
        compose.onNodeWithText("Submit").assertIsNotEnabled()
        compose.onNodeWithText("Always allow this file").performClick()
        compose.onNodeWithText("Don't allow").performClick().assertIsSelected()
        compose.runOnIdle { assertTrue(api.writes.isEmpty()) }
        compose.onNodeWithText("Submit").performClick()
        await("Response submitted")
        compose.runOnIdle {
            val prompt = api.writes.single().prompt.orEmpty()
            assertTrue(
                prompt.contains(""""action":"accept","content":{"approval_choice":"DENY_ONCE"}"""),
            )
        }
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
        compose.onNodeWithText("Europe").assertIsSelected()
        compose.onNodeWithText("Cancel request").performClick()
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
        val form =
            elicitationFixtureRequest(
                """"name":{"type":"string","title":"Display name"}""",
                """"name"""",
            )
        render { ElicitationActionCard(form) }
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
        compose.onNodeWithText("Submit").performClick()
        await("This field is required.")
        compose.onNode(hasSetTextAction()).performTextInput("Discard")
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Answer") and isEnabled(), 5_000)
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithText("Submit").performClick()
        await("This field is required.")
        compose.onNode(hasSetTextAction()).performTextInput("Ada")
        compose.onNodeWithText("Submit").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(api.writes.single().prompt.orEmpty().contains(""""name":"Ada""""))
        }
    }

    @Test
    fun submitFocusesFirstInvalidFieldInSheet() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val form =
                elicitationFixtureRequest(
                    """"name":{"type":"string","title":"Display name"},"confirm":{"type":"boolean","title":"Confirm request"}""",
                    """"name","confirm"""",
                )
            render { ElicitationActionCard(form) }
            await("Answer")
            compose.onNodeWithText("Answer").performClick()
            compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()

            val nameField = compose.onNode(hasSetTextAction())
            compose.onNodeWithText("Submit").performClick()
            await("This field is required.")
            nameField.assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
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
                links =
                    ConversationLinkActions(
                        open = { link, _ -> opened += link },
                        restoreKey = null,
                        restored = {},
                    ),
                actionContext = ConversationActionContext(CHAT_PERSONAL),
                requireUrlTerminator = !final.value,
            )
        }
        compose.onNodeWithTag("elicitation-action-card").assertDoesNotExist()
        val inertTexts =
            compose
                .onNodeWithText("Other chat")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
        assertTrue(
            inertTexts.all { text ->
                text.getLinkAnnotations(0, text.length).isEmpty() &&
                    text.getStringAnnotations(ConversationLinkAnnotation, 0, text.length).isEmpty()
            },
        )
        compose.onNodeWithText("Open request").performFirstLinkClick()
        compose.runOnIdle {
            assertEquals(1, opened.size)
            final.value = true
        }
        await("Submit")
        compose.onNodeWithTag("elicitation-action-card").assertIsDisplayed()
        compose.onNodeWithText("Decline").performClick()
        await("Response submitted")
        compose.runOnIdle {
            assertTrue(api.writes.single().prompt.orEmpty().contains(""""action":"decline"}"""))
        }
    }

    @Test
    fun repeatedFormHasOneEditableSheetAfterBothRowsScrollAway() {
        val form = elicitationFixtureRequest(""""name":{"type":"string"}""")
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
        compose.onNode(hasSetTextAction()).performTextInput("Ada")
        compose.runOnIdle { list.requestScrollToItem(100) }
        compose.onNodeWithTag("elicitation-action-card").assertDoesNotExist()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
        compose.onNodeWithText("Submit").performClick()
        compose.waitUntil(5_000) {
            compose
                .onAllNodes(hasTestTag("elicitation-action-sheet"))
                .fetchSemanticsNodes()
                .isEmpty()
        }
        compose.onNodeWithTag("elicitation-action-sheet").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(api.writes.single().prompt.orEmpty().contains(""""name":"Ada""""))
        }
    }

    @Test
    fun cancelReturnsKeyboardFocusToTheAnswerButton() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val form = elicitationFixtureRequest(""""name":{"type":"string"}""")
            render { ElicitationActionCard(form) }
            await("Answer")
            val answer = compose.onNodeWithText("Answer")
            answer.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            answer.performKeyInput { pressKey(Key.Enter) }
            await("Cancel")
            compose.onNodeWithText("Cancel").performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntilAtLeastOneExists(hasText("Answer") and isEnabled(), 5_000)
            answer.assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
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
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
        compose.onNodeWithText("Select an option").performScrollTo().performClick()
        await("APAC")
        compose.onNodeWithText("APAC").performClick()
        compose.onNodeWithText("Work").performScrollTo().performClick()
        compose.onNodeWithText("Home").performScrollTo().performClick()
        compose.onNodeWithText("Notify me").performScrollTo().performClick()
        compose.onNodeWithText("Clear").performScrollTo().performClick()
        compose.onNodeWithText("Submit").performClick()
        await("Response submitted")
        compose.runOnIdle {
            val prompt = api.writes.single().prompt.orEmpty()
            assertTrue(prompt.contains(""""region":"ap""""))
            assertTrue(prompt.contains(""""tags":["work","home"]"""))
            assertFalse(prompt.contains(""""notify""""))
        }
    }

    @Test
    fun failedSheetWritePreservesDraftAndAllowsDirectRetry() {
        val form =
            elicitationFixtureRequest(
                listOf(""""name":{"type":"string","title":"Display name"}""")
                    .plus(List(7) { """"note$it":{"type":"string","title":"Note $it"}""" })
                    .joinToString(","),
                """"name"""",
            )
        render { ElicitationActionCard(form) }
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Ada")
        compose.onNodeWithText("Note 6").performScrollTo()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        compose.onNodeWithText("Submit").performClick()
        await("Couldn’t submit your response. Try again.")
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose
            .onNode(
                hasText("Couldn’t submit your response. Try again.") and
                    hasAnyAncestor(hasTestTag("elicitation-action-card")),
                useUnmergedTree = true,
            )
            .assertTextColor(colors.error)
        val inSheet = hasAnyAncestor(hasTestTag("elicitation-action-sheet"))
        compose
            .onNode(hasText("Couldn’t submit your response. Try again.") and inSheet)
            .assertIsDisplayed()
        compose.onNodeWithText("Check status").assertDoesNotExist()
        api.send = {}
        compose.onNode(hasText("Submit") and inSheet).assertIsEnabled().performClick()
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
        val formA =
            elicitationFixtureRequest(
                """"name":{"type":"string","title":"Display name"}""",
                """"name"""",
            )
        val formB =
            formA.copy(
                requestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                threadId = "11111111-1111-4111-8111-111111111111",
            )
        val history = MutableStateFlow(ConversationUiState())
        val activeForm = mutableStateOf(formA)
        render(history = history) { ElicitationActionCard(activeForm.value) }
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()

        history.value = historyWithInput(formA.threadId, formA.requestId, FollowupDelivery.Sent)
        await("Response submitted")
        compose.onNodeWithTag("elicitation-action-sheet").assertDoesNotExist()

        history.value = ConversationUiState()
        activeForm.value = formB
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h480dp")
    fun invalidSubmitRevealsFirstInvalidFieldEvenOnRepeatedAttempts() {
        val form =
            elicitationFixtureRequest(
                listOf(""""name":{"type":"string","title":"Display name"}""")
                    .plus(List(10) { """"note$it":{"type":"string","title":"Note $it"}""" })
                    .joinToString(","),
                """"name"""",
            )
        render { ElicitationActionCard(form) }
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()

        // Scroll away from the first required field, then submit invalid -> brings it into view.
        compose.onNodeWithText("Note 9").performScrollTo()
        compose.onNodeWithText("Display name (required)").assertIsNotDisplayed()
        val inSheet = hasAnyAncestor(hasTestTag("elicitation-action-sheet"))
        compose.onNode(hasText("Submit") and inSheet).performClick()
        await("This field is required.")
        compose.onNodeWithText("Display name (required)").assertIsDisplayed()

        // Scroll away again and repeat invalid submit -> brings it into view again.
        compose.onNodeWithText("Note 9").performScrollTo()
        compose.onNodeWithText("Display name (required)").assertIsNotDisplayed()
        compose.onNode(hasText("Submit") and inSheet).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Display name (required)").assertIsDisplayed()
        assertTrue(api.writes.isEmpty())
    }

    @Test
    fun nonTextValidationErrorUsesPoliteLiveRegionSupport() {
        val form =
            elicitationFixtureRequest(
                """
                "mode":{"type":"string","title":"Mode","oneOf":[{"const":"fast","title":"Fast"},{"const":"safe","title":"Safe"}]},
                "tags":{"type":"array","title":"Tags","items":{"anyOf":[{"const":"work","title":"Work"},{"const":"home","title":"Home"}]}}
                """
                    .trimIndent(),
                """"mode","tags"""",
            )
        render { ElicitationActionCard(form) }
        await("Answer")
        compose.onNodeWithText("Answer").performClick()
        compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
        compose.onNodeWithText("Submit").performClick()
        await("This field is required.")
        await("Select at least one option.")
        val polite =
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        compose.onNodeWithText("This field is required.").assert(polite)
        compose.onNodeWithText("Select at least one option.").assert(polite)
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
            val card = compose.onNodeWithTag("elicitation-action-card")
            val initialHeight = card.getUnclippedBoundsInRoot().run { bottom - top }

            compose.onNodeWithText("Answer").performClick()
            compose.onNodeWithTag("elicitation-action-sheet").assertIsDisplayed()
            assertEquals(initialHeight, card.getUnclippedBoundsInRoot().run { bottom - top })
            compose.onNodeWithText("Answer").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("Decline to answer").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("Cancel request").assertIsDisplayed().assertIsNotEnabled()

            compose.onNodeWithText("Submit").performClick()
            compose.onNodeWithText("This field is required.").assertIsDisplayed()
            compose.onNodeWithText("Fast").performClick()
            compose.onNodeWithText("This field is required.").assertDoesNotExist()
            compose.onNodeWithText("Cancel").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Answer") and isEnabled(), 5_000)
            compose.onNodeWithText("Decline to answer").assertIsEnabled()
            compose.onNodeWithText("Cancel request").assertIsEnabled()
        } finally {
            Settings.Global.putString(resolver, setting, savedScale)
        }
    }

    @Test
    fun inlineChoiceKeepsGapBelowMessageAndRendersStatusBelowChoices() {
        val form =
            elicitationFixtureRequest(
                """"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","DENY_ONCE"],"enumNames":["Allow once","Don't allow"]}""",
                """"approval_choice"""",
            )
        render { ElicitationActionCard(form) }
        await("Allow once")
        val messageBounds = compose.onNodeWithText(form.payload.message).getUnclippedBoundsInRoot()
        val fieldLabelBounds =
            compose.onNodeWithText("File access (required)").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected at least 8.dp gap between message (${messageBounds.bottom}) and inline field (${fieldLabelBounds.top})",
            fieldLabelBounds.top - messageBounds.bottom >= 8.dp,
        )
        val firstChoiceTop = compose.onNodeWithText("Allow once").getUnclippedBoundsInRoot().top
        val lastChoiceBottom =
            compose.onNodeWithText("Don't allow").getUnclippedBoundsInRoot().bottom

        compose.onNodeWithText("Don't allow").performClick()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        compose.onNodeWithText("Submit").performClick()
        await("Couldn’t submit your response. Try again.")

        val statusBounds =
            compose
                .onNodeWithText("Couldn’t submit your response. Try again.")
                .getUnclippedBoundsInRoot()
        val submitBounds = compose.onNodeWithText("Submit").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected inline status (${statusBounds.top}) below last choice ($lastChoiceBottom)",
            statusBounds.top >= lastChoiceBottom,
        )
        assertTrue(
            "Expected inline status (${statusBounds.bottom}) above action buttons (${submitBounds.top})",
            statusBounds.bottom <= submitBounds.top,
        )
        assertEquals(
            firstChoiceTop,
            compose.onNodeWithText("Allow once").getUnclippedBoundsInRoot().top,
        )
        assertEquals(
            lastChoiceBottom,
            compose.onNodeWithText("Don't allow").getUnclippedBoundsInRoot().bottom,
        )
    }

    @Test
    fun inlinePendingActionSwapsOnlyTriggeredButtonAndRetainsSingleFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val releaseSend = CompletableDeferred<Unit>()
        try {
            compose.activityRule.scenario.recreate()
            val form =
                elicitationFixtureRequest(
                    """"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","DENY_ONCE"],"enumNames":["Allow once","Don't allow"]}""",
                    """"approval_choice"""",
                )
            api.send = { releaseSend.await() }
            render { ElicitationActionCard(form) }
            await("Allow once")
            compose.onNodeWithText("Allow once").performClick()

            val decline = hasText("Decline to answer") and hasClickAction()
            compose.onNode(decline).performSemanticsAction(SemanticsActions.RequestFocus) {
                assertTrue(it())
            }
            compose.onNode(decline).assertIsFocused().performClick()

            val submittingButton = hasText("Submitting…") and hasClickAction()
            compose.waitUntilAtLeastOneExists(submittingButton, 5_000)
            compose.onAllNodesWithText("Submitting…").fetchSemanticsNodes().let { nodes ->
                assertEquals(
                    "Submitting… should appear once on the triggered button",
                    1,
                    nodes.size,
                )
            }
            compose
                .onNode(submittingButton)
                .assertIsNotEnabled()
                .assertIsFocused()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose
                .onNode(hasText("Submit") and hasClickAction())
                .assertIsNotEnabled()
                .assert(isNotFocusable())
            compose
                .onNode(hasText("Cancel request") and hasClickAction())
                .assertIsNotEnabled()
                .assert(isNotFocusable())
        } finally {
            releaseSend.complete(Unit)
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun sheetBackedSubmitRetainsCardStatusNoteWhenNoInlineButtonSwaps() {
        val releaseSend = CompletableDeferred<Unit>()
        try {
            val form = elicitationFixtureRequest(""""owner":{"type":"string","title":"Owner"}""")
            api.send = { releaseSend.await() }
            render { ElicitationActionCard(form) }
            await("Answer")
            compose.onNodeWithText("Answer").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("ops")
            val inSheet = hasAnyAncestor(hasTestTag("elicitation-action-sheet"))
            val inCard = hasAnyAncestor(hasTestTag("elicitation-action-card"))
            compose.onNode(hasText("Submit") and hasClickAction() and inSheet).performClick()

            compose.waitUntilAtLeastOneExists(hasText("Submitting…") and inCard, 5_000)
            compose
                .onNode(hasText("Submitting…") and hasClickAction() and inCard)
                .assertDoesNotExist()
            compose.onNode(hasText("Answer") and hasClickAction() and inCard).assertIsNotEnabled()
            compose
                .onNode(hasText("Decline to answer") and hasClickAction() and inCard)
                .assertIsNotEnabled()
            compose
                .onNode(hasText("Cancel request") and hasClickAction() and inCard)
                .assertIsNotEnabled()
        } finally {
            releaseSend.complete(Unit)
        }
    }

    private fun render(
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        content: @Composable () -> Unit,
    ) {
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        api,
                        history,
                        {},
                        { throw it },
                        scope,
                    ),
            )
        }
        store.put("cards", cards)
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }

    private fun await(label: String) {
        compose.waitUntilAtLeastOneExists(hasText(label), 5_000)
    }
}
