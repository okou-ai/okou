package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.designsystem.foundations.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewBatchBulkTest : MailReviewPanelFixture() {
    @Test
    fun draftReadBeforeSendNeverGrantsRecipientAccess() =
        withReviewedDraft(prompt = gmailPrompt().copy(title = "Allow Okou to use get_draft?")) {
            fixture ->
            waitText("Read an email draft")
            panelText("More actions").performClick()
            assertTextNotShown("Always allow for any recipient")
            assertTextNotShown("Always allow Okou to read email drafts")
            text("Always allow").performClick()
            waitNode(hasText("1 skipped"))
            onIdle { assertTrue(fixture.batchSends.isEmpty()) }
        }

    @Test
    fun reviewedBatchShowsRecipientsAndOffersOnlyThisChallengeScope() =
        withReviewedDraft { fixture ->
            waitText("Send this email?")
            text("sender@example.com → recipient@example.com").assertExists()
            node(batchRow("Quarterly follow-up")).performClick()
            waitText(REVIEW_BODY)
            panelText("Send").assertIsEnabled()
            assertTextNotShown("Send this email?", "Allow once", "Deny")
            clickBack()
            waitText("Send this email?")
            panelText("More actions").performClick()
            text("Always allow this tool").performClick()
            waitNode(hasText("1 skipped"))
            onIdle { assertTrue(fixture.batchSends.isEmpty()) }
        }

    @Test
    fun bulkSendConfirmationSurfacesGmailReviewCheckFailureWithoutSending() =
        withBatch(waitFor = hasText("Quarterly follow-up")) { fixture ->
            checkbox(firstMailId).performClick()
            panelText("Send 1").performClick()
            text("Send 1 email?").assertIsDisplayed()
            fixture.switchFailure = ApiFailure.Network(IOException("offline"))
            dialogAction("Send 1").performClick()
            waitText("Couldn’t check whether Gmail review is required. Try again.")
            onIdle { assertTrue(fixture.batchSends.isEmpty()) }
            checkbox(firstMailId).assertIsOn()
            fixture.switchFailure = null
            panelText("Send 1").performClick()
            text("Send 1 email?").assertIsDisplayed()
            dialogAction("Send 1").performClick()
            waitText("1 sent")
            onIdle { assertEquals(listOf(listOf(firstMailId)), fixture.batchSends) }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun batchFooterDiscardIsDestructiveLikeItsConfirmation() =
        withBatch(waitFor = checkboxTag(firstMailId)) {
            checkbox(firstMailId).performClick()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            val footerDiscard = panelText("Discard")
            val footerPixels = footerDiscard.captureToImage().toPixelMap()
            // A destructive verb keeps the outline with a red label, never amber.
            val diagnostic = "Pre-confirmation batch Discard should use the Error color"
            assertTrue(diagnostic, containsColor(footerPixels, colors.error))
            val reason =
                "Pre-confirmation batch Discard should not use the amber primary action color"
            assertFalse(reason, containsColor(footerPixels, okouColors(dark = false).primaryAction))
            footerDiscard.performClick()
            val confirmDiscard = dialogAction("Discard").assertIsDisplayed()
            val actual = containsColor(confirmDiscard.captureToImage().toPixelMap(), colors.error)
            assertTrue("Confirmation dialog Discard should render in Error color", actual)
        }

    private fun withReviewedDraft(
        expectedChoice: String = "ALLOW_TOOL_ALWAYS",
        prompt: GmailSendResult.Approval = gmailPrompt(),
        block: (Fixture) -> Unit,
    ) =
        withBatch(
            draft = mailDraft().copy(gmailMessageId = "revision"),
            waitFor = hasText("Quarterly follow-up"),
            configure = { fixture ->
                fixture.reviewedGmail = true
                fixture.onReviewed = { _, _, answer ->
                    if (answer == null) prompt
                    else {
                        assertEquals(GmailAnswer("first", expectedChoice), answer)
                        GmailSendResult.Declined
                    }
                }
            },
        ) { fixture ->
            checkbox(firstMailId).performClick()
            panelText("Send 1").performClick()
            dialogAction("Send 1").performClick()
            block(fixture)
        }

    private fun withBatch(
        draft: MailDraft = mailDraft(),
        moreDrafts: Map<String, MailDraft> = emptyMap(),
        waitFor: SemanticsMatcher? = null,
        keyboard: Boolean = false,
        configure: (Fixture) -> Unit = {},
        block: (Fixture) -> Unit,
    ) =
        withMailFixture(
            draft = draft,
            moreDrafts = moreDrafts,
            keyboard = keyboard,
            configure = configure,
        ) { fixture ->
            openBatch()
            if (waitFor != null) waitNode(waitFor)
            block(fixture)
        }

    private fun checkboxTag(id: String) = hasTestTag("mail-review-batch-checkbox-$id")

    private fun checkbox(id: String) = compose.onNodeWithTag("mail-review-batch-checkbox-$id")

    private fun dialogAction(text: String) = node(hasText(text) and !inPanel)

    private fun containsColor(pixels: PixelMap, target: Color): Boolean {
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                if (isRgbClose(pixels[x, y], target, 0.05f)) return true
            }
        }
        return false
    }
}
