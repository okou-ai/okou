package ai.okou.android

import ai.okou.android.chat.OkouComposerSurfaceDefaults
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.foryou.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRetainedActionRootTest : ForYouRootFixture() {
    @Test
    fun aSecondPresetTapCannotMoveProgressFromSendToDraft() {
        val request = LatchGate()
        feed.composer.beforeSendReturn = { request.hold() }
        openFeed()
        val start = text("Start a new chat and send")
        val draft = text("Continue in the original chat")
        val progress = unmergedTag("for_you_option_progress")
        releaseLatches(request.release) {
            clickBeforeNextFrame(start.performScrollTo(), draft)
            waitUntilMainIdle { request.started.count == 0L }
            start.assertIsNotEnabled()
            draft.assertIsNotEnabled()
            val line = progress.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(start.fetchSemanticsNode().boundsInRoot.contains(line.center))
        }
        awaitText(NEXT_SUGGESTION_TITLE)
        progress.assertDoesNotExist()
        assertEquals(1, feed.consumes.size)
        val accepted = feed.composer.inputs.values.single()
        assertEquals(feed.composer.created.single()["clientThreadId"], accepted["threadId"])
        assertEquals("Organize the interview notes.", accepted.str("prompt"))
    }

    @Test
    fun aLateEnableTapCannotTakeOverDismissProgressOrItsFailure() {
        openFeed()
        handleLater()
        awaitText(NEXT_SUGGESTION_TITLE)
        handleLater()
        awaitText(str(ForYouR.string.for_you_automation_paused))
        val request = LatchGate()
        feed.failDismiss = true
        feed.beforeDismiss = { request.hold() }
        val dismiss = text(str(ForYouR.string.for_you_dismiss))
        val enable = text(str(ForYouR.string.for_you_enable))
        releaseLatches(request.release) {
            clickBeforeNextFrame(dismiss.performScrollTo(), enable)
            waitUntilMainIdle { request.started.count == 0L }
            dismiss.assertIsNotEnabled().assert(politeLiveRegion)
            enable.assertIsNotEnabled().assert(politeLiveRegion.not())
        }
        awaitText(str(ForYouR.string.for_you_action_failed))
        dismiss.assertIsEnabled().assert(politeLiveRegion.not())
        enable.assertIsEnabled()
        assertEquals(listOf(PAUSED_AUTOMATION), feed.dismissals)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun leavingForYouIgnoresTheOldPresetButAllowsANewTapOnReturn() {
        openFeed()
        val chat = awaitTagNode("chat_$CHAT_PERSONAL")
        val preset = text("Start a new chat and send")
        val oldSend = preset.performScrollTo().clickAction()
        val openChat = chat.clickAction()
        compose.runOnIdle {
            assertTrue(openChat())
            assertTrue(oldSend())
        }
        waitDesc(str(ComposerR.string.composer_message))
        assertAllTrue(feed.composer.inputs.isEmpty(), feed.consumes.isEmpty())

        tag("for_you_entry").clickAndExpect { awaitText(FIRST_SUGGESTION_TITLE) }
        preset.scrollAndClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEachCount(1, feed.consumes.size, feed.composer.created.size)
        val actual = feed.composer.inputs.values.single().str("prompt")
        assertEquals("Organize the interview notes.", actual)
    }

    @Test
    fun hiddenCardActionsCannotReplaceOrDiscardTheDirectionDraft() {
        openFeed()
        val card = compose.runOnIdle { forYouModel().state.value }
        val preset = card.presetAction(CHAT_PERSONAL)
        val later = card.laterAction()
        openDirectionEditor()
        input.performTextInput("Write a different note")
        // Deliver the actions after the editor has removed the original buttons.
        compose.runOnIdle {
            val model = forYouModel()
            model.preset()
            model.later()
        }
        send.assertIsEnabled().clickAndExpect { awaitText(NEXT_SUGGESTION_TITLE) }
        assertAllTrue(feed.consumes.isEmpty(), feed.feedback.isEmpty())
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals("Write a different note", accepted.str("prompt"))
    }

    @Test
    fun cancellingFeedbackKeepsTheDraftWhenAReasonArrivesLate() {
        openFeed()
        openDirectionEditor()
        input.performTextInput("Keep my note")
        closeDirection()
        dockDismiss.performClick()
        val done = text(str(ForYouR.string.for_you_feedback_done)).performScrollTo().clickAction()
        compose.runOnIdle {
            forYouModel().cancelFeedback(FIRST_SUGGESTION)
            assertTrue(done())
        }
        openDirectionEditor()
        input.assertTextContains("Keep my note")
        assertTrue(feed.feedback.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun switchingBetweenChatAndItsDirectionKeepsBothDraftsAndIgnoresTheDepartingSend() {
        openFeed()
        openDirectionEditor()
        input.performTextInput("Card note")
        val chat = awaitTagNode("chat_$CHAT_PERSONAL")
        chat.clickAndExpect { waitDesc(str(ComposerR.string.composer_message)) }
        input.performTextInput("Chat draft")

        val openCard = tag("for_you_entry").clickAction()
        val oldSend = send.clickAction()
        // The list can switch the target before the old editor has recomposed.
        compose.runOnIdle {
            assertTrue(openCard())
            assertTrue(oldSend())
        }
        awaitDestination("Personal chat")
        input.assertTextContains("Card note")
        send.assertIsEnabled().clickAndExpect { awaitText(NEXT_SUGGESTION_TITLE) }

        chat.clickAndExpect { waitDesc(str(ComposerR.string.composer_message)) }
        input.assertTextContains("Chat draft")
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals("Card note", accepted.str("prompt"))
    }
}

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouComposerAndChromeRootTest : ForYouRootFixture() {
    @Test
    fun directionCanSendAChatReferenceWithoutOtherText() {
        openDirection()
        input.performTextInput("@pers")
        val choice = str(ComposerR.string.composer_mention_chat_item, "Personal chat")
        awaitDescription(choice, 8_000).clickAndExpect { input.assertRawDraft("@Personal chat ") }
        input.assertTextContains("Chat", substring = true)
        send.assertIsEnabled().clickAndExpect { awaitText(NEXT_SUGGESTION_TITLE) }
        val accepted = feed.composer.inputs.values.single()
        val feedback = accepted.parts().single { it.str("type") == "feedback" }
        val firstNote = feedback.getValue("note").jsonArray.first().jsonObject
        assertEquals("chat_thread", firstNote.str("type"))
        assertEquals(CHAT_PERSONAL, firstNote.str("threadId"))
        assertEquals("[Personal chat](/chats/$CHAT_PERSONAL) ", accepted.str("prompt"))
    }

    @Test
    fun aFailedAnswerIsSaidOnThePageAndCanBeGivenAgain() {
        val fixture = feed
        fixture.failFeedback = true
        openFeed()
        fun answer() {
            dockDismiss.performClick()
            text(label(ForYouR.string.for_you_feedback_dismiss))
                .scrollAndAssertDisplayed()
                .performTouchInput { click() }
        }
        answer()
        val failure = text(label(ForYouR.string.for_you_action_failed))
        compose.waitUntil(10_000) { failure.fetchSemanticsNodeOrNull() != null }
        failure.assertIsDisplayed()
        assertEquals(1, fixture.feedback.size)
        text(label(UiR.string.okou_retry)).assertDoesNotExist()
        fixture.failFeedback = false
        dockDismiss.assertIsEnabled()
        answer()
        awaitCardTitle(NEXT_SUGGESTION_TITLE)
        assertEquals(2, fixture.feedback.size)
        assertEquals(fixture.feedback[0], fixture.feedback[1])
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h340dp", fontScale = 2f)
    fun everyAnswerCanBeReachedInAShortWindowAtLargeTextSize() = checkLargeTextAnswers()

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h210dp", fontScale = 2f)
    fun everyAnswerCanBeReachedInAVeryShortWindowAtLargeTextSize() = checkLargeTextAnswers()

    @Test
    fun choosingAnAnswerClosesTheMenuAndHoldsTheCardUntilItIsSaved() {
        val requestGate = LatchGate()
        feed.beforeFeedback = { requestGate.hold() }
        openFeed()
        dockDismiss.performClick()
        val menu = tag("workspace_popup")
        val anchor = dockDismiss.bounds()
        // The menu opens at the button instead of covering the page.
        assertTrue(menu.displayedBounds().right <= anchor.right + 4.dp)
        releaseLatches(requestGate.release) {
            text(label(ForYouR.string.for_you_feedback_dismiss))
                .performScrollTo()
                .performTouchInput {
                    click()
                }
            compose.waitUntil(10_000) { requestGate.started.count == 0L }
            menu.assertDoesNotExist()
            tag("for_you_card_title").assertTextContains(FIRST_SUGGESTION_TITLE)
            dockDismiss.assertIsNotEnabled()
        }
        awaitText(NEXT_SUGGESTION_TITLE)
        dockDismiss.assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun aTapBesideTheCardFoldsAnEmptyDirectionAwayAndKeepsOneWithWords() {
        openDirection()
        val input = tag("message_input")
        val page = compose.onRoot()
        // Between the header and the card, clear of the card's own surface.
        val beside =
            tag("for_you_card_title").fetchSemanticsNode().boundsInRoot.let {
                Offset(it.left, it.top - with(compose.density) { 32.dp.toPx() })
            }
        text(FIRST_SUGGESTION_TITLE).performTouchInput { click() }
        input.assertIsDisplayed()
        input.performTextInput("Direction draft")
        page.performTouchInput { click(beside) }
        input.assertIsDisplayed().assertIsNotFocused().assertTextContains("Direction draft")
        input.performTextReplacement("")
        page.performTouchInput { click(beside) }
        input.assertDoesNotExist()
        dockWrite.assertDisplayedAndEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun openingAndClosingADirectionMovesTheCardOnOneProgress() {
        openFeed()
        val title = tag("for_you_card_title")
        val option = text("Start a new chat and send")
        val restingTitle = title.bounds()
        val restingOption = option.displayedBounds()
        val restingDock = dockWrite.bounds()
        val input = tag("message_input")
        compose.runWithManualClock {
            compose.runOnIdle { forYouModel().openDirection(FIRST_SUGGESTION) }
            waitUntilMainIdle { forYouModel().state.value.direction != null }
            advanceFrame()
            advance(96)
            // Part way, the directions are still leaving while the input is already growing.
            assertExists(option, input)
            advanceAndExpect(1_000) { assertMissing(option, dockWrite) }
            compose.runOnIdle { forYouModel().cancelDirection(FIRST_SUGGESTION) }
            advanceFrame()
            advance(96)
            // And back the same way: the input is still folding while the directions return.
            option.assertExists()
            advance(1_000)
        }
        input.assertDoesNotExist()
        assertEquals(restingTitle, title.bounds())
        assertEquals(restingOption, option.bounds())
        assertEquals(restingDock, dockWrite.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w920dp-h800dp")
    fun anUnconfirmedWeeklyReminderCanBeAcknowledgedAgainInPlace() {
        val feed = this.feed
        feed.empty = true
        feed.creditReminderDays = 7
        feed.failDismiss = true
        val dismissGate = LatchGate()
        feed.beforeDismiss = { dismissGate.hold() }
        application.releaseSummary.countDown()
        val inbox = hasTestTag("for_you_entry")
        val unread = SemanticsProperties.StateDescription
        await(inbox and SemanticsMatcher.expectValue(unread, "1 unread card"))
        val entry = tag("for_you_entry")
        entry.performClick()
        val title = str(ForYouR.string.for_you_credit_expiry_week)
        await(hasText(title))
        await(inbox and SemanticsMatcher.keyNotDefined(unread))
        assertEquals(listOf(EXPIRING_CREDITS), feed.reads)
        val acknowledge = text(str(ForYouR.string.for_you_credit_expiry_acknowledge))
        val bounds = acknowledge.bounds()
        val hit = acknowledge.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(
            with(compose.density) { hit.width.toDp() >= 48.dp && hit.height.toDp() >= 48.dp },
        )
        releaseLatches(dismissGate.release) {
            acknowledge.performClick()
            compose.waitUntil(10_000) { dismissGate.started.count == 0L }
            acknowledge.assertIsDisplayed().assertIsNotEnabled()
            assertEquals(bounds, acknowledge.bounds())
            text(title).assertIsDisplayed()
            acknowledge.performTouchInput { click() }
            assertEquals(listOf(EXPIRING_CREDITS), feed.dismissals)
        }
        val snackbar =
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        compose.waitUntil(10_000) { hasAny(snackbar, useUnmergedTree = true) }
        assertDisplayed(str(ForYouR.string.for_you_credit_expiry_acknowledge_failed), title)
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        acknowledge.assertDisplayedAndEnabled()
        assertEquals(bounds, acknowledge.bounds())
        entry.assert(SemanticsMatcher.keyNotDefined(unread))
        feed.failDismiss = false
        acknowledge.performTouchInput { click() }
        await(hasText(str(ForYouR.string.for_you_empty)))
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
        node(personalChat).clickAndExpect { waitExists(hasTestTag("chat_input_card")) }
        assertConversationTitleStyle(text("Personal chat"))
        desc(label(UiR.string.okou_back)).performClick()
        openProjectChat()
        assertConversationTitleStyle(text("Project chat"))
        assertSubtitleStyle(text("Research"))
        clickThrough(desc(label(UiR.string.okou_back)), tag("chat_list_new_chat"))
        val newChatTitle = hasText(label(UiR.string.composer_new)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(newChatTitle, 10_000)
        assertConversationTitleStyle(node(newChatTitle))
        desc(label(UiR.string.okou_back)).performClick()
        awaitTagNode("for_you_entry").performClick()
        val forYouTitle = hasText(label(UiR.string.for_you)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(forYouTitle, 10_000)
        assertTitleStyle(node(forYouTitle), OkouTypography.titleLarge)
        desc(label(UiR.string.okou_back)).performClick()
        // Settings pages use the iOS inline navigation title: Headline.
        compose.openChatListSettings(settings = label(R.string.settings))
        val settingsTitle = hasText(label(R.string.settings)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(settingsTitle, 10_000)
        assertTitleStyle(node(settingsTitle), OkouTypography.titleMedium)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun wideTwoPaneWelcomeUsesCompactConversationTitleWhileForYouKeepsTitleLarge() {
        application.releaseSummary.signalAndAwait { waitExists(hasTestTag("for_you_entry")) }
        val welcomeTitle = hasText(label(UiR.string.composer_new)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(welcomeTitle, 10_000)
        assertConversationTitleStyle(node(welcomeTitle))
        tag("for_you_entry").performClick()
        val forYouTitle = hasText(label(UiR.string.for_you)).and(hasClickAction().not())
        compose.waitUntilExactlyOneExists(forYouTitle, 10_000)
        assertTitleStyle(node(forYouTitle), OkouTypography.titleLarge)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp", fontScale = 2f)
    fun projectChatTopAppBarExpandsWithoutClippingAtLargeFontScale() {
        assertFontScale(2f)
        application.releaseSummary.countDown()
        openProjectChat()
        val titleNode = text("Project chat")
        val subtitleNode = text("Research")
        assertConversationTitleStyle(titleNode)
        assertSubtitleStyle(subtitleNode)
        val titleBounds = titleNode.bounds()
        val subtitleBounds = subtitleNode.bounds()
        val composerTop = tag("chat_input_card").bounds().top
        assertAllTrue(titleBounds.top >= 0.dp, subtitleBounds.top >= titleBounds.bottom)
        assertTrue(subtitleBounds.bottom > subtitleBounds.top)
        assertTrue(subtitleBounds.bottom < composerTop)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun theDirectionInputTakesTheDocksWidthOnAPhone() = assertMatchingFrames()

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun theDirectionInputKeepsTheCardsReadableWidthInTwoPanes() =
        assertMatchingFrames(twoPanes = true)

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
        input.performTextInput("/release-c")
        awaitText("/release-check")
        text("/release-check").clickAndExpect { input.assertTextContains("/release-check ") }
        send.clickAndExpect { awaitText(NEXT_SUGGESTION_TITLE) }
        assertEquals("/release-check ", feed.composer.inputs.values.single().str("prompt"))
        waitUntilMainIdle { workflows.recentWrites.isNotEmpty() }
        assertEquals(listOf(listOf(ComposerWorkflowApiFixture.ReleaseId)), workflows.recentWrites)
    }

    @Test
    fun lockingTheDirectionClosesOptionsAndRejectionRestoresEditingWithoutReopeningThem() {
        ComposerWorkflowApiFixture(feed.composer)
        val submissionGate = LatchGate()
        feed.composer.rejectSend = true
        feed.composer.beforeSendReturn = { submissionGate.hold() }
        releaseLatches(submissionGate.release) {
            openDirection()
            tag("message_input").performTextInput("/rel")
            awaitText("/release-check")
            tag("chat-options-button").performClick()
            tag("chat-options-files").assertIsDisplayed()
            compose.runOnIdle {
                val model = forYouModel()
                val session = compose.activity.sessionModel()
                val composer = checkNotNull(session.uiState.value.ready).composer
                val direction = checkNotNull(model.state.value.direction)
                assertEquals(FIRST_SUGGESTION, direction.cardId)
                model.submitDirection(direction, composer.directionSubmission(null))
                assertTrue(model.state.value.busy)
            }
            waitUntilMainIdle { submissionGate.started.count == 0L }
            tag("chat-options-files").assertDoesNotExist()
            tag("chat-options-button").assertIsDisplayed().assertIsNotEnabled()
            tag("composer-workflow-popup").assertDoesNotExist()
            tag("message_input").assertIsNotEnabled().assertTextContains("/rel")
        }
        awaitText(label(UiR.string.composer_first_send_rejected))
        tag("message_input").assertIsEnabled().assertTextContains("/rel")
        tag("chat-options-button").assertIsEnabled()
        tag("chat-options-files").assertDoesNotExist()
        tag("chat-options-button").clickAndExpect { tag("chat-options-files").assertIsDisplayed() }
    }

    @Test
    fun dismissingAddToChatReturnsToTheDirectionEditorAndItsCaret() {
        ComposerWorkflowApiFixture(feed.composer)
        openDirection()
        val input = tag("message_input")
        input.performClick().assertIsFocused().performTextInput("Direction draft")
        input.performTextInputSelection(TextRange(9))
        clickBeforeNextFrame(tag("chat-options-button"), send)
        tag("chat-options-files").assertDisplayedAndEnabled()
        tag("chat-options-clear").assertIsDisplayed()
        node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntil(8_000) {
            compose.onAllNodesWithTag("connector-sheet").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(feed.composer.inputs.isEmpty())
        input.assertTextContains("Direction draft").assertIsFocused()
        assertEquals(TextRange(9), input.selectionRange())
    }

    private fun openDirection() {
        openFeed()
        dockWrite.clickAndExpect { awaitDestination("Personal chat") }
    }

    private fun checkLargeTextAnswers() {
        assertFontScale(2f)
        openFeed()
        dockDismiss.performClick()
        fun answer(id: Int) =
            text(label(id)).scrollAndAssertDisplayed().assertIsEnabled().assertHasClickAction()

        answer(ForYouR.string.for_you_feedback_done)
        answer(ForYouR.string.for_you_feedback_not_planned)
        answer(ForYouR.string.for_you_later)
        answer(ForYouR.string.for_you_feedback_less)
        answer(ForYouR.string.for_you_feedback_dismiss).performTouchInput { click() }
        awaitCardTitle(NEXT_SUGGESTION_TITLE)
    }

    private fun await(matcher: SemanticsMatcher) {
        awaitMatch(matcher).assertIsDisplayed()
    }

    private fun openProjectChat() {
        val projectChat = hasTestTag("chat_$CHAT_IN_PROJECT")
        waitExists(hasText("Research"))
        if (!hasAny(projectChat)) text("Research").performClick()
        awaitMatch(projectChat).clickAndExpect { waitTag("chat_input_card") }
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
        val card = tag("chat_input_card")
        val back = desc(label(UiR.string.okou_back))
        fun frame(action: Int): DpRect {
            val bounds = card.displayedBounds()
            val plusNode = tag("chat-options-button").assertIsDisplayed()
            plusNode.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
            val plus = plusNode.bounds()
            val editor = tag("message_input").displayedBounds()
            val actionNode = desc(label(action)).assertIsDisplayed()
            actionNode.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
            val button = actionNode.bounds()
            val send = desc(label(UiR.string.composer_send)).displayedBounds()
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
            val bounds = card.displayedBounds()
            val plusNode = tag("chat-options-button").assertIsDisplayed()
            plusNode.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
            val plus = plusNode.bounds()
            val editor = tag("message_input").displayedBounds()
            desc(label(action))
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
        node(chat).clickAndExpect { waitExists(hasTestTag("chat_input_card")) }
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val existingChat = frame(ComposerR.string.voice_record)
        returnToInbox()
        tag("chat_list_new_chat").performClick()
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val newChat = frame(ComposerR.string.voice_record)
        val editorBeforeFocus = tag("message_input").bounds()
        val plusBeforeFocus = tag("chat-options-button").bounds()
        tag("message_input").performClick().assertIsFocused()
        val openCard = card.bounds()
        assertEquals(newChat.left, openCard.left)
        val plusAfterFocus = tag("chat-options-button").bounds()
        val editorAfterFocus = tag("message_input").bounds()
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
        awaitTagNode("for_you_entry").performClick()
        val writeDirection = hasTestTag("for_you_direction")
        compose.waitUntilExactlyOneExists(writeDirection, 10_000)
        val dockStart = node(writeDirection).bounds().left
        val dockEnd = dockDismiss.bounds().right
        assertTrue(dockEnd - dockStart <= OkouControl.readableWidth)
        node(writeDirection).performClick()
        val directionLabel =
            label(
                ComposerR.string.composer_project_destination,
                label(ForYouR.string.for_you_note),
                "Personal chat",
            )
        waitExists(hasContentDescription(directionLabel))
        if (imeHeight > 0.dp) applyIme(imeHeight)
        val forYou =
            if (opensOnFocus) openFrame(ComposerR.string.voice_record)
            else frame(ComposerR.string.voice_record)
        desc(label(ComposerR.string.voice_record)).assertIsEnabled()
        desc(label(UiR.string.composer_send)).assertIsNotEnabled()
        assertEquals(existingChat.left, newChat.left)
        assertEquals(existingChat.right, newChat.right)
        // The input stands on the dock's edges, which are the card's, at its readable width.
        assertEquals(dockStart, forYou.left)
        assertEquals(dockEnd, forYou.right)
        val chip = tag("composer_destination").displayedBounds()
        assertEquals(forYou.left, chip.left)
    }

    private fun applyIme(height: Dp) = compose.runOnIdle {
        dispatchImeInsets(
            compose.activity.window.decorView,
            with(compose.density) { height.roundToPx() },
            preserveExisting = true,
        )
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
}
