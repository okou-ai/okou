package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.MailDraftStatus as Status
import androidx.compose.ui.test.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewOverlayStateTest : MailReviewPanelFixture() {
    @Test
    fun singleDraftDraftConfirmationAndAttachmentPreviewSurvivePanelRecreation() {
        val attachment = MailDraftAttachment("report.txt", "text/plain", 64L, "att-1")
        withMailFixture(
            draft = mailDraft().copy(attachments = listOf(attachment)),
            standalone = true,
            configure = { it.partText = "Quarterly summary contents" },
        ) { fixture ->
            waitText("Release review")
            openDraft()
            assertPanelVisible()

            // Delete confirmation survives recreating MailReviewPanel against the same model.
            text("Discard").performClick()
            text("Discard this draft?").assertIsDisplayed()
            onIdle { fixture.showReview = false }
            compose.waitForIdle()
            assertTextNotShown("Discard this draft?")
            onIdle { fixture.showReview = true }
            compose.waitForIdle()
            text("Discard this draft?").assertIsDisplayed()
            text("Cancel").performClick()
            assertTextNotShown("Discard this draft?")
            assertNull(fixture.model.draftReviews.value[firstMailId])

            // Attachment preview survives panel recreation and clears on Close.
            text("report.txt").performScrollTo().performClick()
            waitText("Quarterly summary contents")
            onIdle { fixture.showReview = false }
            compose.waitForIdle()
            assertTextNotShown("Quarterly summary contents")
            onIdle { fixture.showReview = true }
            waitText("Quarterly summary contents")
            compose.onNodeWithTag("mail-attachment-preview-back").performClick()
            compose.waitUntil(5_000) { fixture.model.draftReviews.value[firstMailId] == null }
        }
    }

    @Test
    fun singleDraftWriteFailureRendersDirectlyAbovePinnedSendButton() {
        val longBody = List(40) { "Paragraph $it of the draft email body." }.joinToString("\n\n")
        withMailFixture(
            standalone = true,
            draft = mailDraft().copy(body = longBody),
            sendFailure = httpError(400),
        ) {
            openDraft()
            val sendButton = node(hasText("Send") and hasClickAction() and inPanel)
            sendButton.assertIsDisplayed().performClick()
            text("Send 1").performClick()
            val errorMatcher =
                hasText("Couldn’t complete the action. Check the draft and try again.") and inPanel
            waitNode(errorMatcher)
            compose.onAllNodes(errorMatcher).assertCountEquals(1)
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            node(errorMatcher).assertIsDisplayed().assertTextColor(colors.error)
            val errorBounds = node(errorMatcher).getUnclippedBoundsInRoot()
            val sendBounds = sendButton.getUnclippedBoundsInRoot()
            assertTrue(errorBounds.bottom <= sendBounds.top)
        }
    }

    @Test
    fun allQueuedBatchHasQueuedStatusInBothSummaries() =
        withMailFixture(mailDraft().copy(status = Status.QUEUED), singleMemberBatch = true) {
            waitNode(campaignCard and hasText("Queued to send"))
            node(campaignCard and hasText("1 queued")).assertDoesNotExist()
            openBatch()
            compose
                .onNode(
                    inPanel and hasText("Queued to send") and !hasAnyAncestor(batchRow),
                    useUnmergedTree = true,
                )
                .assertIsDisplayed()
        }

    @Test
    fun batchDetailsReadFailureUsesSupportingColor() =
        withMailFixture(batchFailure = ApiFailure.IncompatibleResponse()) {
            val card = mailCard and hasText("Couldn’t load this mail batch.")
            awaitNode(card).assert(politeLiveRegion).performClick()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            panelText("Couldn’t load this mail batch.")
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
        }

    @Test
    fun temporarySendRejectionKeepsTheDraftReadyAndUsesSupportingColor() {
        val draft = mailDraft()
        withMailFixture(
            standalone = true,
            draft = draft,
            sendFailure = httpError(400, "MAIL_SEND_TEMPORARILY_REJECTED"),
            dark = true,
        ) { fixture ->
            waitText(draft.subject)
            node(mailCard).assert(politeLiveRegion)
            openDraft()
            val beforeSend = onIdle { fixture.reads.size }
            text("Send").performClick()
            text("Send 1").performClick()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            text("Your email provider couldn’t send this email right now. Try again later.")
                .assertTextColor(colors.onSurfaceVariant)
            text("Send").assertIsEnabled()
            text("Discard").assertIsEnabled()
            onIdle {
                assertEquals(beforeSend + 1, fixture.reads.size)
                assertEquals(listOf(firstMailId), fixture.sends)
                fixture.sendFailure = httpError(400)
            }

            text("Send").performClick()
            text("Send 1").performClick()
            text("Couldn’t complete the action. Check the draft and try again.")
                .assertTextColor(colors.error)
        }
    }
}
