package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

class MailReviewPanelTest : MailReviewPanelFixture() {

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    fun batchCardOffersOneReviewActionUntilSendingStarts() =
        withMailFixture(configure = { it.includeUnavailable = false }) { fixture ->
            waitDisplayed(campaignCard and hasText("Review 2 drafts"))
            val size = node(campaignCard).getUnclippedBoundsInRoot()
            node(campaignCard and hasText("0 of 2 sent")).assertDoesNotExist()
            onIdle {
                assertTrue(fixture.batchReviewStreams.isEmpty())
                fixture.setFirstDraft(mailDraft().copy(status = MailDraftStatus.SENT))
                fixture.resync()
            }
            waitDisplayed(campaignCard and hasText("1 of 2 sent"))
            assertEquals(size, node(campaignCard).getUnclippedBoundsInRoot())
            node(campaignCard and hasText("Review 2 drafts")).assertDoesNotExist()
            node(campaignCard).performClick()
            waitText("Quarterly follow-up")
        }

    @Test
    fun deletingADraftRequiresConfirmation() =
        withMailFixture(standalone = true) { fixture ->
            openDraft()
            text("Send").assertIsDisplayed().assertIsEnabled()
            text("Discard").performClick()
            text("Discard this draft?").assertIsDisplayed()
            onIdle { assertEquals(0, fixture.deletes) }
            text("Cancel").performClick()
            text("Discard").performClick()
            confirmDeleteDraft()
            panelText("Discarded").assertIsDisplayed()
            onIdle { assertEquals(1, fixture.deletes) }
        }

    @Test
    fun initialReadFailureShowsOneMessageAndRecoversOnReopening() =
        withMailFixture(standalone = true, readFailure = ApiFailure.IncompatibleResponse()) {
            fixture ->
            waitNode(hasText("Couldn’t load this draft.") and !inPanel)
            node(hasTestTag("mail-review-timeout-retry")).assertDoesNotExist()
            assertTextNotShown("Try again")
            openDraft()
            val failure = hasText("Couldn’t load this draft.") and inPanel
            waitNode(failure)
            compose.onAllNodes(failure).assertCountEquals(1)
            node(hasTestTag("mail-review-timeout-retry")).assertDoesNotExist()
            assertTextNotShown("Check status", "Send", "Try again")
            clickBack()
            onIdle { fixture.readFailure = null }
            openDraft()
            waitText(REVIEW_BODY)
            text("Send").assertIsDisplayed()
        }

    @Test
    fun batchMemberTurningUnavailableKeepsLoadedSiblingWithoutRefetching() =
        withMailFixture { fixture ->
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            awaitNode(hasText("Release campaign")).performClick()
            awaitNode(hasText("Quarterly follow-up")).performClick()
            scrollDisplayedText(REVIEW_BODY)
            onIdle {
                assertEquals(listOf(firstMailId, secondMailId), fixture.reads)
                fixture.makeFirstBatchMemberUnavailable()
            }
            compose.waitUntil(10_000) {
                fixture.model.batches.value[mailBatchId]?.batch?.drafts?.first()?.status == null
            }
            scrollDisplayedText(REVIEW_BODY)
            onIdle { assertEquals(1, fixture.reads.count { it == secondMailId }) }
        }

    @Test
    fun batchQueuedStatusLocksWritesWhileOlderDraftDetailsAreVisible() {
        val draft = mailDraft()
        withMailFixture(draft) { fixture ->
            openBatch()
            batchRowText(draft.subject).performClick()
            text("Send").assertIsEnabled()
            fixture.stageFirst(draft.copy(status = MailDraftStatus.QUEUED), fixture.gate())
            waitNode(hasText("Queued to send") and inPanel)
            text("Check status").assertIsDisplayed()
            assertTextNotShown("Send", "Discard")
            scrollDisplayedText(REVIEW_BODY)
        }
    }

    @Test
    fun unconfirmedSendAnnouncesTheStatusThenShowsQueuedAndRestoresWritesAfterRevert() {
        val draft = mailDraft()
        withMailFixture(standalone = true, draft = draft, sendFailure = httpError(502)) { fixture ->
            openDraft()
            text("Send").performClick()
            text("Send 1").performClick()
            val message =
                "Couldn’t confirm whether this email was sent. Check status before taking further action."
            awaitNode(hasText(message)).assertIsDisplayed().assert(politeLiveRegion)
            assertTextNotShown("Send", "Discard")
            onIdle { fixture.setFirstDraft(draft.copy(status = MailDraftStatus.QUEUED)) }
            text("Check status").performClick()
            awaitNode(hasText(QUEUED_NOTICE)).assertIsDisplayed()
            assertTextNotShown(message, "Send")
            onIdle { fixture.replaceFirstDraft(draft) }
            text("Send").assertIsEnabled()
            text("Discard").assertIsEnabled()
            assertTextNotShown("Check status")
            onIdle { assertEquals(listOf(firstMailId), fixture.sends) }
        }
    }
}

class MailReviewBehaviorTest : MailReviewPanelFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun mountedMailRefreshesAfterPauseWithoutStop() = withMailFixture { fixture ->
        openBatch()
        text("Quarterly follow-up").performClick()
        waitText(REVIEW_BODY)
        pauseAndResume {
            compose.runOnUiThread {
                fixture.setSecondDraft(mailDraft("Refreshed subject").copy(body = "Refreshed body"))
                assertEquals(REVIEW_BODY, fixture.model.state.value[secondMailId]?.draft?.body)
            }
        }
        waitText("Refreshed body")
        onIdle { assertTrue(fixture.batchReads.size > 1) }
    }

    @Test
    // A 320 dp chat leaves 280 dp for the card after its two page insets.
    @Config(qualifiers = "pt-rBR-w280dp-h700dp-xhdpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wrappedGmailReadRetryKeepsItsFrameAndDoesNotSend() {
        withMailFixture(
            standalone = true,
            readFailure =
                httpError(
                    409,
                    "GMAIL_DRAFT_READ_TIMEOUT",
                    message = "Gmail took too long to respond.",
                ),
        ) { fixture ->
            val retry = hasTestTag("mail-review-timeout-retry")
            waitDisplayed(retry)
            val label =
                compose
                    .onNodeWithText("Tentar novamente", useUnmergedTree = true)
                    .textLayoutResult()
            assertTrue(label.lineCount > 1)
            assertFalse(label.hasVisualOverflow)
            val frame = compose.onNodeWithTag("single-review-frame")
            val size = frame.getUnclippedBoundsInRoot()
            onIdle { fixture.readFailure = null }
            node(retry).performClick()
            waitDisplayed(mailCard and hasText(mailDraft().subject))
            node(retry).assertDoesNotExist()
            assertEquals(size, frame.getUnclippedBoundsInRoot())
            assertPanelClosed()
            onIdle {
                assertTrue(fixture.sends.isEmpty())
                assertEquals(0, fixture.deletes)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theEntireGmailTrashWarningIsReachableWithoutOpeningReview() {
        val draft =
            mailDraft().copy(gmailReview = GmailReviewState.TRASHING, detailAvailable = false)
        withMailFixture(standalone = true, draft = draft) { fixture ->
            val warning = "Check Gmail to see whether this draft moved to Trash. Do not retry."
            waitText(warning)
            val frame = compose.onNodeWithTag("single-review-frame")
            val size = frame.getUnclippedBoundsInRoot()
            val scroller = compose.onNode(hasScrollAction(), useUnmergedTree = true)
            val range =
                scroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue(range.maxValue() > 0f)
            scroller.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(0f, range.maxValue()))
            }
            onIdle {
                assertEquals(range.maxValue(), range.value(), 1f)
                assertEquals(0, fixture.deletes)
                assertTrue(fixture.sends.isEmpty())
            }
            assertPanelClosed()
            assertEquals(size, frame.getUnclippedBoundsInRoot())
        }
    }

    @Test
    fun unavailableSingleDraftCardHasNoActionAndCcBccDraftShowsBothRecipients() {
        val draft =
            mailDraft()
                .copy(
                    to = emptyList(),
                    cc = listOf("cc@example.com"),
                    bcc = listOf("bcc@example.com", "another@example.com"),
                )
        withMailFixture(standalone = true, draft = draft) { fixture ->
            waitText("Cc cc@example.com · Bcc bcc@example.com +1")
            val card = compose.onNodeWithTag("mail-review-card")
            card.assertHasClickAction()
            val size = card.getUnclippedBoundsInRoot()
            onIdle { fixture.makeFirstBatchMemberUnavailable() }
            waitText("Email draft unavailable")
            card.assertHasNoClickAction()
            assertEquals(size, card.getUnclippedBoundsInRoot())
            assertTextNotShown("Cc cc@example.com · Bcc bcc@example.com +1")
            assertPanelClosed()
        }
    }

    @Test
    fun sendAndDeleteShowTheirPendingLabelDuringPreflight() = withKeyboardInput {
        withMailFixture(standalone = true, sendFailure = httpError(400)) { fixture ->
            fun assertPendingAction(label: String, otherButton: String, focused: Boolean) {
                node(hasText(label) and inPanel and !hasClickAction()).assertIsDisplayed()
                val button =
                    node(hasText(label) and inPanel and hasClickAction())
                        .assertIsDisplayed()
                        .assertIsNotEnabled()
                if (focused) button.assertIsFocused()
                text(otherButton).assertIsNotEnabled()
            }
            val sendRead = fixture.gate()
            val deleteRead = fixture.gate()
            waitText("Release review")
            openDraft()
            onIdle { fixture.firstDraftReadGate = sendRead }
            val sendButton = node(hasText("Send") and inPanel and hasClickAction())
            sendButton.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            sendButton.assertIsFocused().performClick()
            text("Send 1").performClick()
            assertPendingAction("Sending…", "Discard", focused = true)
            sendRead.complete(Unit)
            waitText("Couldn’t complete the action. Check the draft and try again.")
            onIdle { fixture.firstDraftReadGate = deleteRead }
            text("Discard").performClick()
            confirmDeleteDraft()
            assertPendingAction("Discarding…", "Send", focused = false)
            deleteRead.complete(Unit)
            waitNode(hasText("Discarded") and inPanel)
        }
    }
}

@Config(qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewBounceTest : MailReviewPanelFixture() {
    @Test
    fun oneEmailBatchReplacesSentProgressWithBounce() {
        val sent = mailDraft().copy(status = MailDraftStatus.SENT)
        withMailFixture(sent, singleMemberBatch = true) { fixture ->
            waitNode(campaignCard and hasText("1 of 1 sent"))
            fixture.stageFirst(sent.copy(bounces = listOf(mailBounce)))
            waitNode(campaignCard and hasText("Bounced"))
            node(campaignCard and hasText("1 email") and hasText("Bounced")).assertIsDisplayed()
            node(campaignCard and hasText("1 of 1 sent")).assertDoesNotExist()
            openBatch()
            compose
                .onAllNodes(inPanel and hasText("Bounced") and hasText("Status").not())
                .assertCountEquals(1)
            panelText("1 of 1 sent").assertDoesNotExist()
        }
    }
}

private const val QUEUED_NOTICE = "Queued to send shortly. Status updates automatically once sent."
