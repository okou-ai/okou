package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.foryou.ForYouAction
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
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouComposerAndChromeRootTest : ForYouRootFixture() {
    @Test
    fun directionCanSendAChatReferenceWithoutOtherText() {
        openDirection()
        input.performTextInput("@pers")
        val choice = str(R.string.composer_mention_chat_item, "Personal chat")
        waitDesc(choice, 8_000)
        desc(choice).performClick()
        input.assertTextContains("@Personal chat ")
        send.assertIsEnabled().performClick()
        awaitText(NEXT_SUGGESTION_TITLE)

        val accepted = feed.composer.inputs.values.single()
        val feedback = accepted.parts().single { it.string("type") == "feedback" }
        val firstNote = feedback.getValue("note").jsonArray.first().jsonObject
        assertEquals("chat_thread", firstNote.string("type"))
        assertEquals(CHAT_PERSONAL, firstNote.string("threadId"))
        assertEquals("[Personal chat](/chats/$CHAT_PERSONAL) ", accepted.string("prompt"))
    }

    @Test
    fun theLastFeedbackReasonCanBeSubmittedAgainWhileTheErrorIsVisible() =
        resubmitLastFeedbackReason(keepCancelFixed = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h340dp")
    fun reasonsAndFailureCanScrollWithCancelPinnedAtLargeTextSize() = withLargeText {
        resubmitLastFeedbackReason(keepCancelFixed = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h210dp")
    fun aVeryShortFeedbackPanelCanScrollToFailureAndCancelAtLargeTextSize() = withLargeText {
        resubmitLastFeedbackReason(keepCancelFixed = false)
    }

    @Test
    fun busyFeedbackSubmissionShowsOverlayProgressWithoutMovingCancel() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        feed.beforeFeedback = {
            started.countDown()
            release.await()
        }
        openFeed()
        text(str(R.string.for_you_feedback)).performScrollTo().performClick()
        val reason = text(str(R.string.for_you_feedback_dismiss))
        val cancel = text(str(UiR.string.settings_cancel))
        val progressDesc = str(R.string.for_you_action_processing)
        val progress = desc(progressDesc)
        reason.performScrollTo().assertIsDisplayed()
        val initialCancel = cancel.assertIsDisplayed().bounds()
        progress.assertDoesNotExist()
        releaseLatches(release) {
            reason.performTouchInput { click() }
            compose.waitUntil(10_000) { started.count == 0L }
            waitDesc(progressDesc)
            progress.assertIsDisplayed()
            assertEquals(initialCancel, cancel.assertIsDisplayed().bounds())
        }
        awaitText(NEXT_SUGGESTION_TITLE)
        progress.assertDoesNotExist()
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
        val entry = tag("for_you_entry")
        entry.performClick()
        val title = str(R.string.for_you_credit_expiry_week)
        await(hasText(title))
        await(inbox and SemanticsMatcher.keyNotDefined(unread))
        assertEquals(listOf(EXPIRING_CREDITS), feed.reads)

        val acknowledge = text(str(R.string.for_you_credit_expiry_acknowledge))
        val bounds = acknowledge.bounds()
        val hit = acknowledge.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(
            with(compose.density) { hit.width.toDp() >= 48.dp && hit.height.toDp() >= 48.dp },
        )
        releaseLatches(releaseDismiss) {
            acknowledge.performClick()
            compose.waitUntil(10_000) { dismissStarted.count == 0L }
            acknowledge.assertIsDisplayed().assertIsNotEnabled()
            assertEquals(bounds, acknowledge.bounds())
            text(title).assertIsDisplayed()
            acknowledge.performTouchInput { click() }
            assertEquals(listOf(EXPIRING_CREDITS), feed.dismissals)
        }

        val snackbar =
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        compose.waitUntil(10_000) {
            compose.onAllNodes(snackbar, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertDisplayed(text(str(R.string.for_you_credit_expiry_acknowledge_failed)), text(title))
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        acknowledge.assertIsDisplayed().assertIsEnabled()
        assertEquals(bounds, acknowledge.bounds())
        entry.assert(SemanticsMatcher.keyNotDefined(unread))

        feed.failDismiss = false
        acknowledge.performTouchInput { click() }
        await(hasText(str(R.string.for_you_empty)))
        acknowledge.assertDoesNotExist()
        assertNoSnackbar()
        entry.assert(SemanticsMatcher.keyNotDefined(unread))
        assertEquals(listOf(EXPIRING_CREDITS, EXPIRING_CREDITS), feed.dismissals)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun conversationTitlesUseCompact18SpExceptionWhileSettingsAndForYouKeepTitleLarge() {
        application.releaseSummary.countDown()
        val personalChat = "chat_$CHAT_PERSONAL"
        waitTag(personalChat)

        tag(personalChat).performClick()
        waitTag("chat_input_card")
        assertConversationTitleStyle(text("Personal chat"))
        back.performClick()

        openProjectChat()
        assertConversationTitleStyle(text("Project chat"))
        assertTextStyle(text("Research"), OkouTypography.labelMedium)
        back.performClick()

        text(str(UiR.string.composer_new)).performClick()
        val newChatTitle = nonClickableText(str(UiR.string.composer_new))
        waitExists(newChatTitle)
        assertConversationTitleStyle(node(newChatTitle))
        back.performClick()

        waitTag("for_you_entry")
        tag("for_you_entry").performClick()
        val forYouTitle = nonClickableText(str(R.string.for_you))
        waitExists(forYouTitle)
        assertTextStyle(node(forYouTitle), OkouTypography.titleLarge)
        back.performClick()

        compose.openChatListSettings(settings = str(R.string.settings))
        val settingsTitle = nonClickableText(str(R.string.settings))
        waitExists(settingsTitle)
        assertTextStyle(node(settingsTitle), OkouTypography.titleLarge)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun wideTwoPaneWelcomeUsesCompactConversationTitleWhileForYouKeepsTitleLarge() {
        application.releaseSummary.countDown()
        waitTag("for_you_entry")

        val welcomeTitle = nonClickableText(str(UiR.string.composer_new))
        waitExists(welcomeTitle)
        assertConversationTitleStyle(node(welcomeTitle))

        tag("for_you_entry").performClick()
        val forYouTitle = nonClickableText(str(R.string.for_you))
        waitExists(forYouTitle)
        assertTextStyle(node(forYouTitle), OkouTypography.titleLarge)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun projectChatTopAppBarExpandsWithoutClippingAtLargeFontScale() = withLargeText {
        application.releaseSummary.countDown()

        openProjectChat()
        val titleNode = text("Project chat")
        val subtitleNode = text("Research")
        assertConversationTitleStyle(titleNode)
        assertTextStyle(subtitleNode, OkouTypography.labelMedium)
        val titleBounds = titleNode.bounds()
        val subtitleBounds = subtitleNode.bounds()
        val composerTop = tag("chat_input_card").bounds().top
        assertTrue(titleBounds.top >= 0.dp)
        assertTrue(subtitleBounds.top >= titleBounds.bottom)
        assertTrue(subtitleBounds.bottom > subtitleBounds.top)
        assertTrue(subtitleBounds.bottom < composerTop)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun directionMatchesChatFramesOnAPhone() {
        assertMatchingFrames()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun directionMatchesCappedChatFramesInTwoPanes() {
        assertMatchingFrames(twoPanes = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h470dp")
    fun directionMatchesChatFramesInACompactWindowWithIme() {
        assertMatchingFrames(imeHeight = 300.dp)
    }

    @Test
    fun acceptedDirectionRecordsItsWorkflowInRecentHistory() {
        val workflows = ComposerWorkflowApiFixture(feed.composer)
        openDirection()
        input.performTextInput("/release-c")
        awaitText("/release-check")
        text("/release-check").performClick()
        input.assertTextContains("/release-check ")
        send.performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals("/release-check ", feed.composer.inputs.values.single().string("prompt"))
        waitUntilMainIdle { workflows.recentWrites.isNotEmpty() }
        assertEquals(listOf(listOf(ComposerWorkflowApiFixture.ReleaseId)), workflows.recentWrites)
    }

    @Test
    fun composerTouchesKeepSuggestionsAndCardTouchesDismissWithoutChangingTheDraft() {
        ComposerWorkflowApiFixture(feed.composer)
        openDirection()
        input.performTextInput("/rel")
        awaitText("/release-check")
        tag("chat_input_card").performTouchInput { click(Offset(centerX, 2f)) }
        tag("composer-workflow-popup").assertIsDisplayed()

        text(FIRST_SUGGESTION_TITLE).performTouchInput { click() }
        tag("composer-workflow-popup").assertDoesNotExist()
        input.assertTextContains("/rel").performTextReplacement("/release-c")
        awaitText("/release-check")
        text("/release-check").performClick()
        input.assertTextContains("/release-check ")
        tag("composer-workflow-popup").assertDoesNotExist()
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
            input.performTextInput("/rel")
            awaitText("/release-check")
            optionsButton.performClick()
            assertDisplayed(tag("chat-options-workflows"), tag("chat-options-files"))
            compose.runOnIdle {
                val model = forYouModel()
                model.act(FIRST_SUGGESTION, ForYouAction.SendDirection(null))
                assertTrue(model.state.value.busy)
            }
            waitUntilMainIdle { submitted.count == 0L }
            assertMissing(tag("chat-options-workflows"), tag("composer-workflow-popup"))
            optionsButton.assertIsDisplayed().assertIsNotEnabled()
            input.assertIsNotEnabled().assertTextContains("/rel")
        }
        awaitText(str(R.string.composer_first_send_rejected))
        input.assertIsEnabled().assertTextContains("/rel")
        optionsButton.assertIsEnabled()
        tag("chat-options-workflows").assertDoesNotExist()
        optionsButton.performClick()
        assertDisplayed(tag("chat-options-files"), tag("chat-options-workflows"))
    }

    @Test
    fun workflowBackReturnsToOptionsInSameSheetAndDismissClosesDirectlyToDirectionEditor() {
        ComposerWorkflowApiFixture(feed.composer)
        openDirection()
        input.performClick().assertIsFocused().performTextInput("Direction draft")
        input.performTextInputSelection(TextRange(9))

        optionsButton.performClick()
        tag("chat-options-voice").assertIsDisplayed().assertIsEnabled()
        tag("chat-options-workflows").assertIsDisplayed()
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        tag("chat-options-workflows").performClick()
        waitTag("composer-workflow-search", 8_000)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // Header Back returns to For You Chat options in the same sheet.
        node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("connector-sheet")))
            .performClick()
        waitTag("chat-options-workflows", 8_000)
        tag("chat-options-files").assertIsDisplayed()
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // Dismissing Workflow closes directly to the direction editor without reopening options.
        tag("chat-options-workflows").performClick()
        waitTag("composer-workflow-search", 8_000)
        node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        waitGone(hasTestTag("connector-sheet"), 8_000)
        assertMissing(tag("composer-workflow-search"), tag("chat-options-workflows"))
        input.assertTextContains("Direction draft").assertIsFocused()
        assertEquals(TextRange(9), input.selectionRange())
    }

    private fun openDirection() {
        openFeed()
        openDirectionEditor()
    }

    private fun nonClickableText(label: String) = hasText(label) and hasClickAction().not()

    private fun resubmitLastFeedbackReason(keepCancelFixed: Boolean) {
        val fixture = feed
        fixture.failFeedback = true
        openFeed()
        text(str(R.string.for_you_feedback)).performScrollTo().performClick()
        val reason = text(str(R.string.for_you_feedback_dismiss))
        val cancel = text(str(UiR.string.settings_cancel))
        reason.performScrollTo().assertIsDisplayed()
        val cancelBounds = if (keepCancelFixed) cancel.assertIsDisplayed().bounds() else null
        reason.performTouchInput { click() }

        val failureLabel = str(R.string.for_you_action_failed)
        waitExists(hasText(failureLabel))
        val failure = text(failureLabel)
        assertEquals(1, fixture.feedback.size)
        if (!failure.isDisplayed()) failure.performScrollTo()
        failure.assertIsDisplayed()
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        if (cancelBounds == null) {
            if (!cancel.isDisplayed()) cancel.performScrollTo()
            cancel.assertIsDisplayed()
        }

        fixture.failFeedback = false
        reason.performScrollTo().assertIsDisplayed()
        if (cancelBounds != null) {
            assertEquals(cancelBounds, cancel.assertIsDisplayed().bounds())
        }
        reason.performTouchInput { click() }
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(2, fixture.feedback.size)
        assertEquals(fixture.feedback[0], fixture.feedback[1])
    }

    private fun await(matcher: SemanticsMatcher) {
        waitExists(matcher)
        node(matcher).assertIsDisplayed()
    }

    private fun openProjectChat() {
        val projectChat = hasTestTag("chat_$CHAT_IN_PROJECT")
        waitExists(hasText("Research"))
        if (!hasAny(projectChat)) {
            text("Research").performClick()
        }
        waitExists(projectChat)
        node(projectChat).performClick()
        waitTag("chat_input_card")
    }

    private fun assertConversationTitleStyle(node: SemanticsNodeInteraction) =
        assertTextStyle(
            node,
            fontSize = 18.sp,
            lineHeight = 24.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        )

    private fun assertTextStyle(node: SemanticsNodeInteraction, style: TextStyle) =
        assertTextStyle(node, style.fontSize, style.lineHeight, style.fontWeight)

    private fun assertTextStyle(
        node: SemanticsNodeInteraction,
        fontSize: TextUnit,
        lineHeight: TextUnit,
        fontWeight: FontWeight?,
        letterSpacing: TextUnit? = null,
    ) {
        val layout = node.assertIsDisplayed().textLayoutResult()
        val style = layout.layoutInput.style
        assertEquals(1, layout.lineCount)
        assertEquals(fontSize, style.fontSize)
        assertEquals(lineHeight, style.lineHeight)
        if (letterSpacing != null) assertEquals(letterSpacing, style.letterSpacing)
        assertEquals(fontWeight, style.fontWeight)
        assertEquals(GeistFontFamily, style.fontFamily)
    }

    private fun assertMatchingFrames(twoPanes: Boolean = false, imeHeight: Dp = 0.dp) {
        application.releaseSummary.countDown()
        val chat = "chat_$CHAT_PERSONAL"
        waitTag(chat)
        val card = tag("chat_input_card")

        fun frame(action: Int): DpRect {
            val bounds = card.assertIsDisplayed().bounds()
            val plusNode = optionsButton.assertIsDisplayed()
            plusNode.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
            val plus = plusNode.bounds()
            val editor = input.assertIsDisplayed().bounds()
            val actionNode = desc(str(action)).assertIsDisplayed()
            actionNode.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
            val button = actionNode.bounds()
            assertEquals(bounds.left + 2.dp, plus.left)
            assertEquals(48.dp, plus.right - plus.left)
            assertEquals(plus.right, editor.left)
            assertEquals(40.dp, button.right - button.left)
            assertEquals(bounds.right - if (twoPanes) 8.dp else 9.dp, button.right)
            assertEquals(button.left - 4.dp, editor.right)
            return bounds
        }

        fun returnToInbox() {
            if (imeHeight > 0.dp) applyIme(0.dp)
            if (!twoPanes) back.performClick()
        }

        tag(chat).performClick()
        waitTag("chat_input_card")
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val existingChat = frame(R.string.voice_record)
        returnToInbox()

        text(str(UiR.string.composer_new)).performClick()
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val newChat = frame(R.string.voice_record)
        val editorBeforeFocus = input.bounds()
        val plusBeforeFocus = optionsButton.bounds()
        input.performClick().assertIsFocused()
        assertEquals(plusBeforeFocus.left, optionsButton.bounds().left)
        assertEquals(editorBeforeFocus.left, input.bounds().left)
        returnToInbox()

        waitTag("for_you_entry")
        tag("for_you_entry").performClick()
        val writeDirection = hasText(str(R.string.for_you_write))
        waitExists(writeDirection)
        node(writeDirection).performScrollTo().performClick()
        waitDesc(
            str(R.string.composer_project_destination, str(R.string.for_you_note), "Personal chat"),
        )
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val forYou = frame(R.string.voice_record)
        desc(str(R.string.voice_record)).assertIsEnabled()
        send.assertDoesNotExist()
        assertEquals(existingChat.left, newChat.left)
        assertEquals(existingChat.right, newChat.right)
        assertEquals(newChat.left, forYou.left)
        assertEquals(newChat.right, forYou.right)

        val chip = tag("composer_destination").assertIsDisplayed().bounds()
        val close = desc(str(R.string.for_you_hide_editor)).assertIsDisplayed().bounds()
        assertEquals(forYou.left, chip.left)
        assertEquals(forYou.right, close.right)
        assertTrue(chip.right <= close.left)
    }

    private fun applyIme(height: Dp) = compose.runOnIdle {
        dispatchImeInsets(
            compose.activity.window.decorView,
            with(compose.density) { height.roundToPx() },
            preserveExisting = true,
        )
    }
}
