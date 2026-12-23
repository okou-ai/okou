package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouTheme
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.node
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.withKeyboardInput
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal abstract class ElicitationActionCardFixture : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = ViewModelStore()

    protected val api = RecordingChatComposerService()

    protected val switches = MutableStateFlow(FeatureSwitchSnapshot())

    protected val inSheet = hasAnyAncestor(hasTestTag("elicitation-action-sheet"))

    protected val inCard = hasAnyAncestor(hasTestTag("elicitation-action-card"))

    @After
    fun dispose() {
        compose.runOnUiThread { store.clear() }
    }

    @Composable
    protected fun RenderQaBlocks(blocks: List<HistoryBlock>) {
        UserMessageBlocks(
            blocks = blocks,
            style = MaterialTheme.typography.bodyLarge,
            foreground = MaterialTheme.colorScheme.onSurface,
            mutedForeground = MaterialTheme.colorScheme.onSurfaceVariant,
            quoteBorderColor = MaterialTheme.colorScheme.outlineVariant,
            trigger = null,
        )
    }

    protected val openableCard = hasTestTag("elicitation-action-card") and hasClickAction()

    protected fun openSheet() {
        compose.waitUntilAtLeastOneExists(openableCard, 5_000)
        node(openableCard).performClick()
        tag("elicitation-action-sheet").assertIsDisplayed()
    }

    protected fun render(
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        fontScale: Float = 1f,
        content: @Composable () -> Unit,
    ): ConversationActionCards {
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        api,
                        history,
                        {},
                        { throw it },
                        scope,
                        featureSwitches = switches,
                    ),
            )
        }
        store.put("cards", cards)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale),
                LocalConversationActionCards provides cards,
            ) {
                OkouTheme(dark = false) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
        return cards
    }

    protected fun await(label: String) {
        compose.waitUntilAtLeastOneExists(hasText(label, substring = true), 5_000)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class ElicitationActionCardTest : ElicitationActionCardFixture() {
    private val politeLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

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
    fun sheetValidatesBeforeSubmittingAndClosingItDiscardsTheDraft() {
        val form =
            elicitationFixtureRequest(
                """"name":{"type":"string","title":"Display name"}""",
                """"name"""",
            )
        render { ElicitationActionCard(form) }
        openSheet()
        compose.onNodeWithText("Submit").performClick()
        await("This field is required.")
        compose.onNode(hasSetTextAction()).performTextInput("Discard")
        closeSheet()
        openSheet()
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
    fun submitFocusesFirstInvalidFieldInSheet() = compose.withKeyboardInput {
        val form =
            elicitationFixtureRequest(
                """"name":{"type":"string","title":"Display name"},"confirm":{"type":"boolean","title":"Confirm request"}""",
                """"name","confirm"""",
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
                links =
                    ConversationLinkActions(
                        open = { clicked, _ -> opened += clicked },
                        restoreKey = null,
                        restored = {},
                    ),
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
        val form = elicitationFixtureRequest(""""name":{"type":"string"}""")
        lateinit var list: LazyListState
        render {
            list = rememberLazyListState()
            LazyColumn(state = list) {
                items(2) { ElicitationActionCard(form) }
                items(150) { Text("Message $it") }
            }
        }
        waitNode(openableCard)
        compose.onAllNodes(openableCard).onLast().performClick()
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
    fun closingTheSheetReturnsKeyboardFocusToItsCard() = compose.withKeyboardInput {
        val form = elicitationFixtureRequest(""""name":{"type":"string"}""")
        render { ElicitationActionCard(form) }
        waitNode(openableCard)
        val card = compose.onNode(openableCard)
        card.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        card.performKeyInput { pressKey(Key.Enter) }
        waitNode(hasTestTag("elicitation-action-sheet"))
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
        text("Select an option").performScrollTo().performClick()
        await("APAC")
        text("APAC").performClick()
        text("Work").performScrollTo().performClick()
        text("Home").performScrollTo().performClick()
        text("Notify me").performScrollTo().performClick()
        text("Clear").performScrollTo().performClick()
        text("Submit").performClick()
        await("Response submitted")
        val prompt = singleWritePrompt()
        assertTrue(prompt.contains(""""region":"ap""""))
        assertTrue(prompt.contains(""""tags":["work","home"]"""))
        assertFalse(prompt.contains(""""notify""""))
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
        openSheet()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("Ada")
        compose.onNodeWithText("Note 6").performScrollTo()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        compose.onNodeWithText("Submit").performClick()
        await("Couldn’t submit your response. Try again.")
        compose
            .onNodeWithTag("elicitation-action-card")
            .assert(hasText("Couldn’t submit your response. Try again.", substring = true))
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
        val form =
            elicitationFixtureRequest(
                listOf(""""name":{"type":"string","title":"Display name"}""")
                    .plus(List(10) { """"note$it":{"type":"string","title":"Note $it"}""" })
                    .joinToString(","),
                """"name"""",
            )
        render { ElicitationActionCard(form) }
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
            waitNode(openableCard)
            val card = compose.onNodeWithTag("elicitation-action-card")
            val initialHeight = card.getUnclippedBoundsInRoot().run { bottom - top }

            openSheet()
            assertEquals(initialHeight, card.getUnclippedBoundsInRoot().run { bottom - top })
            compose.onNode(hasText("Decline to answer") and inSheet).assertIsEnabled()
            compose.onNode(hasText("Cancel request") and inSheet).assertIsEnabled()

            compose.onNodeWithText("Submit").performClick()
            await("This field is required.")
            await("Select at least one option.")
            compose
                .onNodeWithText("This field is required.")
                .assertIsDisplayed()
                .assert(politeLiveRegion)
            compose
                .onNodeWithText("Select at least one option.")
                .assertIsDisplayed()
                .assert(politeLiveRegion)
            compose.onNodeWithText("Fast").performClick()
            compose.onNodeWithText("This field is required.").assertDoesNotExist()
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
        val messageBounds = text(form.payload.message).getUnclippedBoundsInRoot()
        val fieldLabelBounds = text("File access (required)").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected at least 8.dp gap between message (${messageBounds.bottom}) and inline field (${fieldLabelBounds.top})",
            fieldLabelBounds.top - messageBounds.bottom >= 8.dp,
        )
        val firstChoiceTop = text("Allow once").getUnclippedBoundsInRoot().top
        val lastChoiceBottom = text("Don't allow").getUnclippedBoundsInRoot().bottom

        text("Don't allow").performClick()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        text("Submit").performClick()
        await("Couldn’t submit your response. Try again.")

        val statusBounds =
            text("Couldn’t submit your response. Try again.").getUnclippedBoundsInRoot()
        val submitBounds = text("Submit").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected inline status (${statusBounds.top}) below last choice ($lastChoiceBottom)",
            statusBounds.top >= lastChoiceBottom,
        )
        assertTrue(
            "Expected inline status (${statusBounds.bottom}) above action buttons (${submitBounds.top})",
            statusBounds.bottom <= submitBounds.top,
        )
        assertEquals(firstChoiceTop, text("Allow once").getUnclippedBoundsInRoot().top)
        assertEquals(lastChoiceBottom, text("Don't allow").getUnclippedBoundsInRoot().bottom)
    }

    @Test
    fun inlinePendingActionSwapsOnlyTriggeredButtonAndRetainsSingleFocus() =
        compose.withKeyboardInput {
            val releaseSend = CompletableDeferred<Unit>()
            try {
                api.send = { releaseSend.await() }
                render { ElicitationActionCard(approvalChoiceForm()) }
                await("Allow once")
                text("Allow once").performClick()

                val decline = hasText("Decline to answer") and hasClickAction()
                node(decline).performSemanticsAction(SemanticsActions.RequestFocus) {
                    assertTrue(it())
                }
                node(decline).assertIsFocused().performClick()

                val submittingButton = hasText("Submitting…") and hasClickAction()
                compose.waitUntilAtLeastOneExists(submittingButton, 5_000)
                compose.onAllNodesWithText("Submitting…").fetchSemanticsNodes().let { nodes ->
                    assertEquals(
                        "Submitting… should appear once on the triggered button",
                        1,
                        nodes.size,
                    )
                }
                node(submittingButton)
                    .assertIsNotEnabled()
                    .assertIsFocused()
                    .assert(politeLiveRegion)
                node(hasText("Submit") and hasClickAction())
                    .assertIsNotEnabled()
                    .assert(isNotFocusable())
                node(hasText("Cancel request") and hasClickAction())
                    .assertIsNotEnabled()
                    .assert(isNotFocusable())
            } finally {
                val _ = releaseSend.complete(Unit)
            }
        }

    @Test
    fun sheetBackedSubmitShowsItsProgressOnTheCard() {
        val releaseSend = CompletableDeferred<Unit>()
        try {
            val form = elicitationFixtureRequest(""""owner":{"type":"string","title":"Owner"}""")
            api.send = { releaseSend.await() }
            render { ElicitationActionCard(form) }
            openSheet()
            compose.onNode(hasSetTextAction()).performTextInput("ops")
            compose.onNode(hasText("Submit") and hasClickAction() and inSheet).performClick()

            waitNode(
                hasTestTag("elicitation-action-card") and hasText("Submitting…", substring = true),
            )
            listOf("Decline to answer", "Cancel request").forEach {
                compose.onNode(hasText(it) and hasClickAction() and inSheet).assertIsNotEnabled()
            }
        } finally {
            val _ = releaseSend.complete(Unit)
        }
    }

    @Test
    fun nonMemberCardShowsCheckingSkeletonThenUnavailableOn404() {
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }
        render { ElicitationActionCard(envForm()) }
        compose.waitUntilAtLeastOneExists(hasTestTag("elicitation-action-loading"), 5_000)
        text("Submit").assertDoesNotExist()

        gate.completeExceptionally(ApiFailure.Http(404, null, null, null))
        await("Action unavailable")
        text("Action unavailable").assertIsDisplayed()
    }

    @Test
    fun accessLossDismissesTheOpenQuestionAndHidesItsActions() {
        val form =
            elicitationFixtureRequest(
                """"name":{"type":"string","title":"Display name"}""",
                """"name"""",
            )
        val cards = render { ElicitationActionCard(form) }
        openSheet()
        node(hasSetTextAction()).performTextInput("Ada")
        compose.runOnIdle {
            api.observe = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
            cards.onChatChanges(ChatChanges(resync = true))
        }
        await("Action unavailable")
        tag("elicitation-action-sheet").assertDoesNotExist()
        tag("elicitation-action-card").assertDoesNotExist()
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
            if (!renderShare) {
                OkouTheme(dark = true) { RenderQaBlocks(listOf(block)) }
            } else {
                OkouTheme(dark = false) { ConversationShareMessage(message = message) }
            }
        }
        tag("user_question_answer").assertIsDisplayed()
        text("Target environment").assertIsDisplayed()
        text("Staging").assertIsDisplayed()
        text("Included areas").assertIsDisplayed()
        text("API\nMobile").assertIsDisplayed()

        // Share preview renders the same structured block cleanly in light mode.
        compose.runOnUiThread { renderShare = true }
        tag("user_question_answer").assertIsDisplayed()
        text("Target environment").assertIsDisplayed()
        text("API\nMobile").assertIsDisplayed()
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
        tag("user_question_answer").assertIsDisplayed()
        text("Deployment region").assertIsDisplayed()
        text("us-east-1").assertIsDisplayed()
    }

    /** Swiping the sheet away or going back leaves the request unanswered. */
    private fun closeSheet() {
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntilDoesNotExist(hasTestTag("elicitation-action-sheet"), 5_000)
        waitNode(openableCard)
    }

    private fun waitNode(matcher: SemanticsMatcher) {
        compose.waitUntilAtLeastOneExists(matcher, 5_000)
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
internal class ElicitationQuestionTest : ElicitationActionCardFixture() {
    private val chatForms = FeatureSwitchSnapshot(full = setOf("chatForms"))

    private val singleWriteIn =
        hasSetTextAction() and hasContentDescription("Or type your own answer")

    @Test
    fun inlineWriteInReplacesTheDefaultAndClearingItLeavesNoSelection() {
        switches.value = chatForms
        val form =
            elicitationFixtureRequest(
                """"region":{"type":"string","title":"Region","enum":["eu","us"],"enumNames":["Europe","USA"],"default":"eu"}""",
                """"region"""",
            )
        renderQuestion(form)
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
        val form =
            elicitationFixtureRequest(
                """"region":{"type":"string","title":"Region","enum":["Europe","USA"],"default":"Europe"}""",
                """"region"""",
            )
        renderQuestion(form)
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
        val form =
            elicitationFixtureRequest(
                """"region":{"type":"string","title":"Region","enum":["Europe","USA"]}""",
                """"region"""",
            )
        val cards = renderQuestion(form)
        await("Europe")
        node(singleWriteIn).performTextInput("Japan")
        text("Submit").assertIsEnabled()
        val observe = api.observe
        compose.runOnIdle {
            api.observe = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
            cards.onChatChanges(ChatChanges(resync = true))
        }
        await("Action unavailable")
        node(singleWriteIn).assertDoesNotExist()

        compose.runOnIdle {
            api.observe = observe
            cards.onChatChanges(ChatChanges(resync = true))
        }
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
            elicitationFixtureRequest(
                """"region":{"type":"string","title":"Region","enum":["us","eu","ap","sa","af"],"enumNames":["US","EU","APAC","SA","Africa"]}""",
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
        val form =
            elicitationFixtureRequest(
                """"region":{"type":"string","title":"Region","enum":["eu","us"],"enumNames":["Europe","USA"]}""",
            )
        renderQuestion(form)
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
        val form =
            elicitationFixtureRequest(
                """"region":{"type":"string","title":"Region","enum":["Europe","USA"]}""",
                """"region"""",
            )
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
        text("Audience").assertIsDisplayed()
        text("Skipped").assertIsDisplayed()
        text("Send tomorrow").assertIsDisplayed()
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
        node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntilAtLeastOneExists(openableCard and isEnabled(), 5_000)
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
        val releaseSend = CompletableDeferred<Unit>()
        api.send = { releaseSend.await() }
        try {
            text("Skip all").assertIsDisplayed().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Submitting…") and inSheet, 5_000)
            node(hasText("Submitting…") and inSheet).assertIsNotEnabled()
            compose.runOnIdle { cards.dismissOverlays() }
            tag("elicitation-action-sheet").assertDoesNotExist()
            tag("elicitation-action-card")
                .assert(hasText("Submitting…", substring = true))
                .assertIsDisplayed()
        } finally {
            releaseSend.complete(Unit)
        }
        checkQuestionReceipt("decline", null)
        compose.onAllNodesWithText("Skipped").assertCountEquals(2)
    }

    private var receipt by mutableStateOf<List<HistoryBlock>?>(null)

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
