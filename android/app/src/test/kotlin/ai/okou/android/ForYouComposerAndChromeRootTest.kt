package ai.okou.android

import ai.okou.android.chat.OkouComposerSurfaceDefaults
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.foryou.ForYouAction
import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouComposerAndChromeRootTest : ForYouRootFixture() {
    @Test
    fun directionCanSendAChatReferenceWithoutOtherText() {
        openDirection()
        val input = compose.onNodeWithTag("message_input")
        input.performTextInput("@pers")
        val choice =
            hasContentDescription(label(R.string.composer_mention_chat_item, "Personal chat"))
        compose.waitUntilExactlyOneExists(choice, 8_000)
        compose.onNode(choice).performClick()
        input.assertTextContains("@Personal chat ")
        compose
            .onNodeWithContentDescription(label(UiR.string.composer_send))
            .assertIsEnabled()
            .performClick()
        awaitText(NEXT_SUGGESTION_TITLE)

        val accepted = feed.composer.inputs.values.single()
        val parts = accepted.getValue("userMessage").jsonObject.getValue("parts").jsonArray
        val feedback =
            parts
                .map { it.jsonObject }
                .single { it.getValue("type").jsonPrimitive.content == "feedback" }
        val note = feedback.getValue("note").jsonArray
        assertEquals("chat_thread", note.first().jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(
            CHAT_PERSONAL,
            note.first().jsonObject.getValue("threadId").jsonPrimitive.content,
        )
        assertEquals(
            "[Personal chat](/chats/$CHAT_PERSONAL) ",
            accepted.getValue("prompt").jsonPrimitive.content,
        )
    }

    @Test fun aFailedAnswerIsSaidOnThePageAndCanBeGivenAgain() = resubmitLastAnswer()

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h340dp")
    fun everyAnswerCanBeReachedInAShortWindowAtLargeTextSize() = withLargeText {
        resubmitLastAnswer()
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h210dp")
    fun everyAnswerCanBeReachedInAVeryShortWindowAtLargeTextSize() = withLargeText {
        resubmitLastAnswer()
    }

    @Test
    fun choosingAnAnswerClosesTheMenuAndHoldsTheCardUntilItIsSaved() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        feed.beforeFeedback = {
            started.countDown()
            release.await()
        }
        openFeed()
        dockDismiss.performClick()
        val menu = compose.onNodeWithTag("workspace_popup")
        val anchor = dockDismiss.getUnclippedBoundsInRoot()
        // The menu opens at the button instead of covering the page.
        assertTrue(menu.assertIsDisplayed().getUnclippedBoundsInRoot().right <= anchor.right + 4.dp)
        releaseLatches(release) {
            compose
                .onNodeWithText(label(R.string.for_you_feedback_dismiss))
                .performScrollTo()
                .performTouchInput { click() }
            compose.waitUntil(10_000) { started.count == 0L }
            menu.assertDoesNotExist()
            compose.onNodeWithTag("for_you_card_title").assertTextContains(FIRST_SUGGESTION_TITLE)
            dockDismiss.assertIsNotEnabled()
        }
        awaitText(NEXT_SUGGESTION_TITLE)
        dockDismiss.assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun aTapBesideTheCardFoldsAnEmptyDirectionAwayAndKeepsOneWithWords() {
        openDirection()
        val input = compose.onNodeWithTag("message_input")
        val page = compose.onRoot()
        // Between the header and the card, clear of the card's own surface.
        val beside =
            compose.onNodeWithTag("for_you_card_title").fetchSemanticsNode().boundsInRoot.let {
                Offset(it.left, it.top - with(compose.density) { 32.dp.toPx() })
            }
        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).performTouchInput { click() }
        input.assertIsDisplayed()

        input.performTextInput("Direction draft")
        page.performTouchInput { click(beside) }
        input.assertIsDisplayed().assertIsNotFocused().assertTextContains("Direction draft")

        input.performTextReplacement("")
        page.performTouchInput { click(beside) }
        input.assertDoesNotExist()
        dockWrite.assertIsDisplayed().assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun openingAndClosingADirectionMovesTheCardOnOneProgress() {
        openFeed()
        val title = compose.onNodeWithTag("for_you_card_title")
        val option = compose.onNodeWithText("Start a new chat and send")
        val restingTitle = title.getUnclippedBoundsInRoot()
        val restingOption = option.assertIsDisplayed().getUnclippedBoundsInRoot()
        val restingDock = dockWrite.getUnclippedBoundsInRoot()
        val input = compose.onNodeWithTag("message_input")
        compose.runWithManualClock {
            compose.runOnIdle { forYouModel().act(FIRST_SUGGESTION, ForYouAction.OpenDirection) }
            waitUntilMainIdle { forYouModel().state.value.direction != null }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(96)
            // Part way, the directions are still leaving while the input is already growing.
            option.assertExists()
            input.assertExists()
            compose.mainClock.advanceTimeBy(1_000)
            option.assertDoesNotExist()
            dockWrite.assertDoesNotExist()

            compose.runOnIdle { forYouModel().closeDirection(FIRST_SUGGESTION) }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(96)
            // And back the same way: the input is still folding while the directions return.
            option.assertExists()
            compose.mainClock.advanceTimeBy(1_000)
        }
        input.assertDoesNotExist()
        assertEquals(restingTitle, title.getUnclippedBoundsInRoot())
        assertEquals(restingOption, option.getUnclippedBoundsInRoot())
        assertEquals(restingDock, dockWrite.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w920dp-h800dp")
    fun anUnconfirmedWeeklyReminderCanBeAcknowledgedAgainInPlace() {
        val feed = this.feed
        feed.empty = true
        feed.creditReminderDays = 7
        feed.failDismiss = true
        val dismissStarted = CountDownLatch(1)
        val releaseDismiss = CountDownLatch(1)
        feed.beforeDismiss = {
            dismissStarted.countDown()
            releaseDismiss.await()
        }
        application.releaseSummary.countDown()

        val inbox = hasTestTag("for_you_entry")
        val unread = SemanticsProperties.StateDescription
        await(inbox and SemanticsMatcher.expectValue(unread, "1 unread card"))
        val entry = compose.onNodeWithTag("for_you_entry")
        entry.performClick()
        val title = label(R.string.for_you_credit_expiry_week)
        await(hasText(title))
        await(inbox and SemanticsMatcher.keyNotDefined(unread))
        assertEquals(listOf(EXPIRING_CREDITS), feed.reads)

        val acknowledge = compose.onNodeWithText(label(R.string.for_you_credit_expiry_acknowledge))
        val bounds = acknowledge.getUnclippedBoundsInRoot()
        val hit = acknowledge.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(
            with(compose.density) { hit.width.toDp() >= 48.dp && hit.height.toDp() >= 48.dp },
        )
        releaseLatches(releaseDismiss) {
            acknowledge.performClick()
            compose.waitUntil(10_000) { dismissStarted.count == 0L }
            acknowledge.assertIsDisplayed().assertIsNotEnabled()
            assertEquals(bounds, acknowledge.getUnclippedBoundsInRoot())
            compose.onNodeWithText(title).assertIsDisplayed()
            acknowledge.performTouchInput { click() }
            assertEquals(listOf(EXPIRING_CREDITS), feed.dismissals)
        }

        val snackbar =
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        compose.waitUntil(10_000) {
            compose.onAllNodes(snackbar, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose
            .onNodeWithText(label(R.string.for_you_credit_expiry_acknowledge_failed))
            .assertIsDisplayed()
        compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
        compose.onNodeWithText(title).assertIsDisplayed()
        acknowledge.assertIsDisplayed().assertIsEnabled()
        assertEquals(bounds, acknowledge.getUnclippedBoundsInRoot())
        entry.assert(SemanticsMatcher.keyNotDefined(unread))

        feed.failDismiss = false
        acknowledge.performTouchInput { click() }
        await(hasText(label(R.string.for_you_empty)))
        acknowledge.assertDoesNotExist()
        assertNoSnackbar()
        entry.assert(SemanticsMatcher.keyNotDefined(unread))
        assertEquals(listOf(EXPIRING_CREDITS, EXPIRING_CREDITS), feed.dismissals)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun conversationAndSettingsTitlesUseTheHeadlineWhileForYouKeepsTitleLarge() {
        application.releaseSummary.countDown()
        val personalChat = hasTestTag("chat_$CHAT_PERSONAL")
        compose.waitUntilExactlyOneExists(personalChat, 10_000)

        compose.onNode(personalChat).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat_input_card"), 10_000)
        assertConversationTitleStyle(compose.onNodeWithText("Personal chat"))
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()

        openProjectChat()
        assertConversationTitleStyle(compose.onNodeWithText("Project chat"))
        assertSubtitleStyle(compose.onNodeWithText("Research"))
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()

        compose.onNodeWithTag("chat_list_new_chat").performClick()
        val newChatTitle = hasText(label(UiR.string.composer_new)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(newChatTitle, 10_000)
        assertConversationTitleStyle(compose.onNode(newChatTitle))
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()

        compose.waitUntilExactlyOneExists(hasTestTag("for_you_entry"), 10_000)
        compose.onNodeWithTag("for_you_entry").performClick()
        val forYouTitle = hasText(label(R.string.for_you)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(forYouTitle, 10_000)
        assertTitleStyle(compose.onNode(forYouTitle), OkouTypography.titleLarge)
        compose.onNodeWithContentDescription(label(UiR.string.okou_back)).performClick()

        // Settings pages use the iOS inline navigation title: Headline.
        compose.openChatListSettings(settings = label(R.string.settings))
        val settingsTitle = hasText(label(R.string.settings)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(settingsTitle, 10_000)
        assertTitleStyle(compose.onNode(settingsTitle), OkouTypography.titleMedium)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun wideTwoPaneWelcomeUsesCompactConversationTitleWhileForYouKeepsTitleLarge() {
        application.releaseSummary.countDown()
        compose.waitUntilExactlyOneExists(hasTestTag("for_you_entry"), 10_000)

        val welcomeTitle = hasText(label(UiR.string.composer_new)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(welcomeTitle, 10_000)
        assertConversationTitleStyle(compose.onNode(welcomeTitle))

        compose.onNodeWithTag("for_you_entry").performClick()
        val forYouTitle = hasText(label(R.string.for_you)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(forYouTitle, 10_000)
        assertTitleStyle(compose.onNode(forYouTitle), OkouTypography.titleLarge)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun projectChatTopAppBarExpandsWithoutClippingAtLargeFontScale() = withLargeText {
        application.releaseSummary.countDown()

        openProjectChat()
        val titleNode = compose.onNodeWithText("Project chat")
        val subtitleNode = compose.onNodeWithText("Research")
        assertConversationTitleStyle(titleNode)
        assertSubtitleStyle(subtitleNode)
        val titleBounds = titleNode.getUnclippedBoundsInRoot()
        val subtitleBounds = subtitleNode.getUnclippedBoundsInRoot()
        val composerTop = compose.onNodeWithTag("chat_input_card").getUnclippedBoundsInRoot().top
        assertTrue(titleBounds.top >= 0.dp)
        assertTrue(subtitleBounds.top >= titleBounds.bottom)
        assertTrue(subtitleBounds.bottom > subtitleBounds.top)
        assertTrue(subtitleBounds.bottom < composerTop)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun theDirectionInputTakesTheDocksWidthOnAPhone() {
        assertMatchingFrames()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun theDirectionInputKeepsTheCardsReadableWidthInTwoPanes() {
        assertMatchingFrames(twoPanes = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h470dp")
    fun theDirectionInputTakesTheDocksWidthInACompactWindowWithIme() {
        // A short window keeps the one-line capsule while the editor is focused.
        assertMatchingFrames(imeHeight = 300.dp, opensOnFocus = false)
    }

    @Test
    fun acceptedDirectionRecordsItsWorkflowInRecentHistory() {
        val workflows = ComposerWorkflowApiFixture(feed.composer)
        openDirection()
        val input = compose.onNodeWithTag("message_input")
        input.performTextInput("/release-c")
        awaitText("/release-check")
        compose.onNodeWithText("/release-check").performClick()
        input.assertTextContains("/release-check ")
        compose.onNodeWithContentDescription(label(UiR.string.composer_send)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(
            "/release-check ",
            feed.composer.inputs.values.single().getValue("prompt").jsonPrimitive.content,
        )
        waitUntilMainIdle { workflows.recentWrites.isNotEmpty() }
        assertEquals(listOf(listOf(ComposerWorkflowApiFixture.ReleaseId)), workflows.recentWrites)
    }

    @Test
    fun composerTouchesKeepSuggestionsAndCardTouchesDismissWithoutChangingTheDraft() {
        ComposerWorkflowApiFixture(feed.composer)
        openDirection()
        val input = compose.onNodeWithTag("message_input")
        input.performTextInput("/rel")
        awaitText("/release-check")
        compose.onNodeWithTag("chat_input_card").performTouchInput { click(Offset(centerX, 2f)) }
        compose.onNodeWithTag("composer-workflow-popup").assertIsDisplayed()

        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).performTouchInput { click() }
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
        input.assertTextContains("/rel").performTextReplacement("/release-c")
        awaitText("/release-check")
        compose.onNodeWithText("/release-check").performClick()
        input.assertTextContains("/release-check ")
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
        assertTrue(feed.composer.inputs.isEmpty())
    }

    @Test
    fun lockingTheDirectionClosesOptionsAndRejectionRestoresEditingWithoutReopeningThem() {
        ComposerWorkflowApiFixture(feed.composer)
        val submitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        feed.composer.rejectSend = true
        feed.composer.beforeSendReturn = {
            submitted.countDown()
            release.await()
        }
        releaseLatches(release) {
            openDirection()
            compose.onNodeWithTag("message_input").performTextInput("/rel")
            awaitText("/release-check")
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-files").assertIsDisplayed()
            compose.runOnIdle {
                val model = forYouModel()
                model.act(FIRST_SUGGESTION, ForYouAction.SendDirection(null))
                assertTrue(model.state.value.busy)
            }
            waitUntilMainIdle { submitted.count == 0L }
            compose.onNodeWithTag("chat-options-files").assertDoesNotExist()
            compose.onNodeWithTag("chat-options-button").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            compose.onNodeWithTag("message_input").assertIsNotEnabled().assertTextContains("/rel")
        }
        awaitText(label(R.string.composer_first_send_rejected))
        compose.onNodeWithTag("message_input").assertIsEnabled().assertTextContains("/rel")
        compose.onNodeWithTag("chat-options-button").assertIsEnabled()
        compose.onNodeWithTag("chat-options-files").assertDoesNotExist()
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.onNodeWithTag("chat-options-files").assertIsDisplayed()
    }

    @Test
    fun dismissingAddToChatReturnsToTheDirectionEditorAndItsCaret() {
        ComposerWorkflowApiFixture(feed.composer)
        openDirection()
        val input = compose.onNodeWithTag("message_input")
        input.performClick().assertIsFocused().performTextInput("Direction draft")
        input.performTextInputSelection(TextRange(9))

        compose.onNodeWithTag("chat-options-button").performClick()
        compose.onNodeWithTag("chat-options-files").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("chat-options-clear").assertIsDisplayed()
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntil(8_000) {
            compose.onAllNodesWithTag("connector-sheet").fetchSemanticsNodes().isEmpty()
        }
        input.assertTextContains("Direction draft").assertIsFocused()
        assertEquals(
            TextRange(9),
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    private fun openDirection() {
        openFeed()
        dockWrite.performClick()
        awaitDestination("Personal chat")
    }

    private fun resubmitLastAnswer() {
        val fixture = feed
        fixture.failFeedback = true
        openFeed()
        fun answer() {
            dockDismiss.performClick()
            compose
                .onNodeWithText(label(R.string.for_you_feedback_dismiss))
                .performScrollTo()
                .assertIsDisplayed()
                .performTouchInput { click() }
        }
        answer()
        val failure = compose.onNodeWithText(label(R.string.for_you_action_failed))
        compose.waitUntil(10_000) { failure.fetchSemanticsNodeOrNull() != null }
        failure.assertIsDisplayed()
        assertEquals(1, fixture.feedback.size)
        compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()

        fixture.failFeedback = false
        dockDismiss.assertIsEnabled()
        answer()
        awaitCardTitle(NEXT_SUGGESTION_TITLE)
        assertEquals(2, fixture.feedback.size)
        assertEquals(fixture.feedback[0], fixture.feedback[1])
    }

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
        compose.onNode(matcher).assertIsDisplayed()
    }

    private fun openProjectChat() {
        val projectChat = hasTestTag("chat_$CHAT_IN_PROJECT")
        compose.waitUntilExactlyOneExists(hasText("Research"), 10_000)
        if (compose.onAllNodes(projectChat).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithText("Research").performClick()
        }
        compose.waitUntilExactlyOneExists(projectChat, 10_000)
        compose.onNode(projectChat).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat_input_card"), 10_000)
    }

    private fun assertConversationTitleStyle(node: SemanticsNodeInteraction) {
        val layout = node.assertIsDisplayed().textLayoutResult()
        assertEquals(1, layout.lineCount)
        // iOS chat title: Headline, 17 pt semibold on a 22 pt line.
        assertEquals(17.sp, layout.layoutInput.style.fontSize)
        assertEquals(22.sp, layout.layoutInput.style.lineHeight)
        assertEquals(0.sp, layout.layoutInput.style.letterSpacing)
        assertEquals(FontWeight.SemiBold, layout.layoutInput.style.fontWeight)
        assertEquals(GeistFontFamily, layout.layoutInput.style.fontFamily)
    }

    private fun assertSubtitleStyle(node: SemanticsNodeInteraction) {
        val layout = node.assertIsDisplayed().textLayoutResult()
        assertEquals(1, layout.lineCount)
        // iOS chat subtitle: Footnote.
        assertEquals(OkouTypography.bodySmall.fontSize, layout.layoutInput.style.fontSize)
        assertEquals(OkouTypography.bodySmall.lineHeight, layout.layoutInput.style.lineHeight)
        assertEquals(OkouTypography.bodySmall.fontWeight, layout.layoutInput.style.fontWeight)
        assertEquals(GeistFontFamily, layout.layoutInput.style.fontFamily)
    }

    private fun assertTitleStyle(node: SemanticsNodeInteraction, expected: TextStyle) {
        val layout = node.assertIsDisplayed().textLayoutResult()
        assertEquals(1, layout.lineCount)
        assertEquals(expected.fontSize, layout.layoutInput.style.fontSize)
        assertEquals(expected.lineHeight, layout.layoutInput.style.lineHeight)
        assertEquals(expected.fontWeight, layout.layoutInput.style.fontWeight)
        assertEquals(GeistFontFamily, layout.layoutInput.style.fontFamily)
    }

    private fun assertMatchingFrames(
        twoPanes: Boolean = false,
        imeHeight: Dp = 0.dp,
        opensOnFocus: Boolean = true,
    ) {
        application.releaseSummary.countDown()
        val chat = hasTestTag("chat_$CHAT_PERSONAL")
        compose.waitUntilExactlyOneExists(chat, 10_000)
        val card = compose.onNodeWithTag("chat_input_card")
        val back = compose.onNodeWithContentDescription(label(UiR.string.okou_back))

        fun frame(action: Int): DpRect {
            val bounds = card.assertIsDisplayed().getUnclippedBoundsInRoot()
            val plusNode = compose.onNodeWithTag("chat-options-button").assertIsDisplayed()
            plusNode.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
            val plus = plusNode.getUnclippedBoundsInRoot()
            val editor =
                compose
                    .onNodeWithTag("message_input")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            val actionNode = compose.onNodeWithContentDescription(label(action)).assertIsDisplayed()
            actionNode.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
            val button = actionNode.getUnclippedBoundsInRoot()
            val send =
                compose
                    .onNodeWithContentDescription(label(UiR.string.composer_send))
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            // The compact capsule (iOS OkouComposerSurface): `+` flush at its start, the text
            // 8 dp after it, then the microphone and send, whose 48 dp targets end flush.
            assertEquals(bounds.left, plus.left)
            assertEquals(48.dp, plus.right - plus.left)
            assertEquals(plus.right + 8.dp, editor.left)
            assertEquals(48.dp, button.right - button.left)
            // Send's node is its 40 dp circle, centred in that target.
            assertEquals(button.right + 8.dp, send.left)
            assertEquals(bounds.right - 4.dp, send.right)
            assertEquals(button.left - 4.dp, editor.right)
            return bounds
        }

        // iOS ChatComposerView always opens the surface while it writes a For You direction
        // (`expandsInput` includes `writesDirection`): `+` sits on the open toolbar row, 4 dp from
        // the rounded edge, and the text at the open inset.
        fun openFrame(action: Int): DpRect {
            val bounds = card.assertIsDisplayed().getUnclippedBoundsInRoot()
            val plusNode = compose.onNodeWithTag("chat-options-button").assertIsDisplayed()
            plusNode.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
            val plus = plusNode.getUnclippedBoundsInRoot()
            val editor =
                compose
                    .onNodeWithTag("message_input")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            compose
                .onNodeWithContentDescription(label(action))
                .assertIsDisplayed()
                .assertTouchWidthIsEqualTo(48.dp)
                .assertTouchHeightIsEqualTo(48.dp)
            val surface = OkouComposerSurfaceDefaults
            assertEquals(bounds.left + surface.openToolbarInset, plus.left)
            assertEquals(bounds.left + surface.openTextInset, editor.left)
            return bounds
        }

        fun returnToInbox() {
            if (imeHeight > 0.dp) applyIme(0.dp)
            if (!twoPanes) back.performClick()
        }

        compose.onNode(chat).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat_input_card"), 10_000)
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val existingChat = frame(R.string.voice_record)
        returnToInbox()

        compose.onNodeWithTag("chat_list_new_chat").performClick()
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val newChat = frame(R.string.voice_record)
        val editorBeforeFocus = compose.onNodeWithTag("message_input").getUnclippedBoundsInRoot()
        val plusBeforeFocus =
            compose.onNodeWithTag("chat-options-button").getUnclippedBoundsInRoot()
        compose.onNodeWithTag("message_input").performClick().assertIsFocused()
        val openCard = card.getUnclippedBoundsInRoot()
        assertEquals(newChat.left, openCard.left)
        val plusAfterFocus = compose.onNodeWithTag("chat-options-button").getUnclippedBoundsInRoot()
        val editorAfterFocus = compose.onNodeWithTag("message_input").getUnclippedBoundsInRoot()
        if (opensOnFocus) {
            // Focus opens the surface: the text moves to its 18 dp inset and `+` to the toolbar
            // row, 4 dp from the rounded edge, both within the same card.
            val surface = OkouComposerSurfaceDefaults
            assertEquals(openCard.left + surface.openToolbarInset, plusAfterFocus.left)
            assertEquals(openCard.left + surface.openTextInset, editorAfterFocus.left)
        } else {
            assertEquals(plusBeforeFocus.left, plusAfterFocus.left)
            assertEquals(editorBeforeFocus.left, editorAfterFocus.left)
        }
        returnToInbox()

        compose.waitUntilExactlyOneExists(hasTestTag("for_you_entry"), 10_000)
        compose.onNodeWithTag("for_you_entry").performClick()
        val writeDirection = hasTestTag("for_you_direction")
        compose.waitUntilExactlyOneExists(writeDirection, 10_000)
        val dockStart = compose.onNode(writeDirection).getUnclippedBoundsInRoot().left
        val dockEnd = dockDismiss.getUnclippedBoundsInRoot().right
        assertTrue(dockEnd - dockStart <= OkouControl.readableWidth)
        compose.onNode(writeDirection).performClick()
        val directionLabel =
            label(
                R.string.composer_project_destination,
                label(R.string.for_you_note),
                "Personal chat",
            )
        compose.waitUntilExactlyOneExists(hasContentDescription(directionLabel), 10_000)
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val forYou =
            if (opensOnFocus) openFrame(R.string.voice_record) else frame(R.string.voice_record)
        compose.onNodeWithContentDescription(label(R.string.voice_record)).assertIsEnabled()
        compose.onNodeWithContentDescription(label(UiR.string.composer_send)).assertIsNotEnabled()
        assertEquals(existingChat.left, newChat.left)
        assertEquals(existingChat.right, newChat.right)
        // The input stands on the dock's edges, which are the card's, at its readable width.
        assertEquals(dockStart, forYou.left)
        assertEquals(dockEnd, forYou.right)

        val chip =
            compose
                .onNodeWithTag("composer_destination")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(forYou.left, chip.left)
    }

    private fun applyIme(height: Dp) {
        val pixels = with(compose.density) { height.roundToPx() }
        val ime = WindowInsets.Type.ime()
        compose.runOnIdle {
            val decor = compose.activity.window.decorView
            val insets =
                WindowInsets.Builder(decor.rootWindowInsets ?: WindowInsets.CONSUMED)
                    .setInsets(ime, Insets.of(0, 0, 0, pixels))
                    .setVisible(ime, pixels > 0)
                    .build()
            decor.dispatchApplyWindowInsets(insets)
        }
    }
}
