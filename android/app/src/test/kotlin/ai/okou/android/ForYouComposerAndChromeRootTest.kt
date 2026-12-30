package ai.okou.android

import ai.okou.android.chat.OkouComposerSurfaceDefaults
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.foryou.*
import android.view.HapticFeedbackConstants
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.core.view.allViews
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRetainedActionRootTest : ForYouRootFixture() {
    private val pauseEvent = "a5555555-5555-4555-8555-555555555555"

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
        val scheduleRequests = openPausedAutomation()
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
        assertEquals(listOf(pauseEvent), feed.dismissals)
        assertTrue(scheduleRequests.isEmpty())
    }

    @Test
    fun failedEnableKeepsThePauseActionableWithoutDismissingIt() {
        val scheduleRequests = openPausedAutomation(failEnable = true)
        val enable = text(str(ForYouR.string.for_you_enable))
        enable.scrollAndClick()
        awaitText(str(ForYouR.string.for_you_action_failed))
        tag("for_you_card_title").assertTextContains(str(ForYouR.string.for_you_automation_paused))
        assertHaptic(HapticFeedbackConstants.REJECT)
        assertTrue(feed.dismissals.isEmpty())
        enable.assertIsEnabled()
        text(str(ForYouR.string.for_you_dismiss)).assertIsEnabled().scrollAndClick()
        awaitText(str(ForYouR.string.for_you_empty))
        assertEquals(listOf("read", "enable"), scheduleRequests)
        assertEquals(listOf(pauseEvent), feed.dismissals)
    }

    @Test
    fun enableConfirmationSurvivesRemovalBeforeTheNextFrame() {
        val scheduleRequests = openPausedAutomation()
        val request = LatchGate()
        feed.beforeDismiss = { request.hold() }
        feed.failDismiss = true
        val enable = text(str(ForYouR.string.for_you_enable)).performScrollTo().clickAction()
        val model = onIdle { forYouModel() }
        compose.runWithManualClock {
            releaseLatches(request.release) {
                onIdle { assertTrue(enable()) }
                waitUntilMainIdle { request.started.count == 0L }
                // The feed can report removal before the dismissal response reaches the app.
                feed.empty = true
                reloadFeed()
            }
            waitUntilMainIdle { model.state.value.cardIds?.isEmpty() == true }
        }
        awaitText(str(ForYouR.string.for_you_empty))
        awaitText(str(ForYouR.string.for_you_automation_enabled))
        assertHaptic(HapticFeedbackConstants.CONFIRM)
        assertEquals(listOf("read", "enable"), scheduleRequests)
        assertEquals(listOf(pauseEvent), feed.dismissals)
    }

    @Test
    fun confirmedEnableSurvivesRefreshAndOnlyDismissalIsRetried() {
        val scheduleRequests = openPausedAutomation()
        feed.failDismiss = true
        val enable = text(str(ForYouR.string.for_you_enable))
        val dismiss = text(str(ForYouR.string.for_you_dismiss))
        val oldEnable = enable.performScrollTo().clickAction()
        val model = onIdle { forYouModel() }
        compose.runWithManualClock {
            onIdle { assertTrue(oldEnable()) }
            waitUntilMainIdle { feed.dismissals.isNotEmpty() && !model.state.value.busy }
            // Deliver the retained action before the next frame removes Enable.
            onIdle {
                assertTrue(oldEnable())
                assertFalse(model.state.value.busy)
            }
        }
        val confirmation = str(ForYouR.string.for_you_automation_enabled)
        awaitCardTitle(confirmation)
        awaitText(str(ForYouR.string.for_you_automation_dismiss_failed))
        assertHaptic(HapticFeedbackConstants.CONFIRM)
        assertNoSnackbar()
        enable.assertDoesNotExist()
        dismiss.assertIsEnabled()
        assertEquals(listOf("read", "enable"), scheduleRequests)
        assertEquals(listOf(pauseEvent), feed.dismissals)

        // Five higher-priority suggestions can temporarily push the reminder off the page.
        feed.ids = FULL_SUGGESTION_PAGE
        reloadFeed()
        awaitCardTitle(FIRST_SUGGESTION_TITLE)

        // The original reminder returns alongside a new pause of the same schedule.
        feed.ids = listOf(pauseEvent, PAUSED_AUTOMATION)
        reloadFeed()
        awaitCardTitle(confirmation)
        tag("for_you_card_title").assertTextContains(confirmation)
        text("Interview summary").assertIsDisplayed()
        enable.assertDoesNotExist()
        assertNoSnackbar()

        dismiss.assertIsEnabled().scrollAndClick()
        awaitText(str(ForYouR.string.for_you_action_failed))
        assertHaptic(HapticFeedbackConstants.REJECT)
        tag("for_you_card_title").assertTextContains(confirmation)
        enable.assertDoesNotExist()
        feed.failDismiss = false
        dismiss.assertIsEnabled().scrollAndClick()
        awaitCardTitle(str(ForYouR.string.for_you_automation_paused))
        enable.assertIsEnabled()
        assertEquals(listOf("read", "enable"), scheduleRequests)
        assertEquals(List(3) { pauseEvent }, feed.dismissals)
    }

    private fun assertHaptic(expected: Int) = onIdle {
        // Compose sends feedback through the host view selected for this window.
        val outcomes =
            compose.activity.window.decorView.allViews
                .map { shadowOf(it).lastHapticFeedbackPerformed() }
                .filter {
                    it == HapticFeedbackConstants.CONFIRM || it == HapticFeedbackConstants.REJECT
                }
                .toList()
        assertEquals(listOf(expected), outcomes)
    }

    private fun openPausedAutomation(failEnable: Boolean = false): List<String> {
        feed.ids = listOf(pauseEvent)
        val chats = feed.composer.chats
        val workflow = WorkflowApiFixture(chats)
        val requests = CopyOnWriteArrayList<String>()
        val path = "/api/workflow-automations/$PAUSED_AUTOMATION"
        chats.interceptCommandPath(path, "GET") {
            requests += "read"
            workflow.schedule(PAUSED_AUTOMATION).toJsonResponse()
        }
        chats.interceptCommandPath("$path/enable", "POST") {
            requests += "enable"
            if (failEnable) MockResponse().setResponseCode(503)
            else {
                workflow.active.set(true)
                workflow.schedule(PAUSED_AUTOMATION).toJsonResponse()
            }
        }
        openFeed(str(ForYouR.string.for_you_automation_paused))
        return requests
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
    @Config(qualifiers = "en-rUS-w412dp-h800dp", fontScale = 2f)
    fun projectChatTopAppBarExpandsWithoutClippingAtLargeFontScale() {
        assertFontScale(2f)
        application.releaseSummary.countDown()
        openProjectChat()
        val titleNode = text("Project chat")
        val subtitleNode = text("Research")
        for (node in listOf(titleNode, subtitleNode)) {
            val layout = node.assertIsDisplayed().textLayoutResult()
            assertEquals(1, layout.lineCount)
        }
        val titleBounds = titleNode.bounds()
        val subtitleBounds = subtitleNode.bounds()
        val composerTop = tag("chat_input_card").bounds().top
        assertAllTrue(titleBounds.top >= 0.dp, subtitleBounds.top >= titleBounds.bottom)
        assertTrue(subtitleBounds.bottom > subtitleBounds.top)
        assertTrue(subtitleBounds.bottom < composerTop)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun theDirectionInputTakesTheDocksWidthOnAPhone() = checkDirectionWidth()

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun theDirectionInputKeepsTheCardsReadableWidthInTwoPanes() = checkDirectionWidth()

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h470dp")
    fun theDirectionInputTakesTheDocksWidthInACompactWindowWithIme() {
        // A short window keeps the one-line capsule while the editor is focused.
        checkDirectionWidth(imeHeight = 300.dp)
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

    private fun checkDirectionWidth(imeHeight: Dp = 0.dp) {
        openFeed()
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
        val forYou = tag("chat_input_card").displayedBounds()
        val plus = tag("chat-options-button").assertIsDisplayed()
        val editor = tag("message_input").displayedBounds()
        val send = desc(label(UiR.string.composer_send)).assertIsDisplayed().assertIsNotEnabled()
        for (action in listOf(plus, send)) {
            action.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        }
        if (imeHeight > 0.dp) {
            assertEquals(forYou.left, plus.bounds().left)
            assertEquals(plus.bounds().right + 8.dp, editor.left)
            // The filled button is centered in a larger touch target.
            val sendLeft =
                with(compose.density) { send.fetchSemanticsNode().touchBoundsInRoot.left.toDp() }
            assertEquals(sendLeft - 4.dp, editor.right)
        } else {
            val surface = OkouComposerSurfaceDefaults
            assertEquals(forYou.left + surface.openToolbarInset, plus.bounds().left)
            assertEquals(forYou.left + surface.openTextInset, editor.left)
        }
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
}
