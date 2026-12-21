package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.api.ApiFailure
import ai.okou.android.resolvePalette
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewOverlayStateTest : MailReviewPanelFixture() {
    @Test
    fun pausingMailReviewCancelsInFlightReadWithoutEvictingMountedContent() =
        withMailFixture(batchEnabled = false, standalone = true) { fixture ->
            val refreshGate = fixture.gate()
            waitText("Release review")
            onIdle {
                assertEquals(1, fixture.reads.size)
                fixture.firstDraftReadGate = refreshGate
                fixture.setFirstDraft(mailDraft("Updated after resume"))
                fixture.invalidateFirstDraft()
            }
            compose.waitUntil(5_000) { fixture.reads.size == 2 }

            // Moving to STARTED pauses reads, cancels the in-flight refresh, and retains mounted
            // draft content.
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            refreshGate.complete(Unit)
            fixture.firstDraftReadGate = null
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Release review", fixture.model.state.value[firstMailId]?.draft?.subject)

            // Realtime invalidations while paused do not fire new reads.
            fixture.invalidateFirstDraft()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, fixture.reads.size)
            assertEquals("Release review", fixture.model.state.value[firstMailId]?.draft?.subject)

            // Resuming refreshes cleanly.
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            waitText("Updated after resume")
            onIdle { assertEquals(3, fixture.reads.size) }
        }

    @Test
    fun singleDraftDeleteConfirmationAndAttachmentPreviewSurvivePanelRecreation() {
        val attachment =
            MailDraftAttachment(
                filename = "report.txt",
                contentType = "text/plain",
                size = 64L,
                partId = "att-1",
            )
        withMailFixture(
            batchEnabled = false,
            draft = mailDraft().copy(attachments = listOf(attachment)),
            standalone = true,
            configure = { it.partText = "Quarterly summary contents" },
        ) { fixture ->
            waitText("Release review")
            openDraft()
            assertPanelVisible()

            // Delete confirmation survives recreating MailReviewPanel against the same model.
            text("Delete").performClick()
            text("Delete email draft?").assertIsDisplayed()
            onIdle { fixture.showReview = false }
            compose.waitForIdle()
            assertTextNotShown("Delete email draft?")
            onIdle { fixture.showReview = true }
            compose.waitForIdle()
            text("Delete email draft?").assertIsDisplayed()
            text("Cancel").performClick()
            assertTextNotShown("Delete email draft?")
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
    fun mailReviewSkeletonsExposeLoadingEmailDraftDescription() =
        withMailFixture(
            batchEnabled = true,
            configure = {
                it.firstDraftReadGate = it.gate()
                it.batchReadGate = it.gate()
            },
        ) { fixture ->
            compose.waitUntil(5_000) {
                compose
                    .onAllNodesWithTag("mail-review-skeleton", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .size >= 2
            }
            val expectedLoading =
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ContentDescription,
                    listOf("Loading email draft…"),
                )
            compose
                .onAllNodesWithTag("mail-review-skeleton", useUnmergedTree = true)[0]
                .assert(expectedLoading)

            // Open batch review while batch read is held -> batch skeleton also exposes label.
            compose.onAllNodes(mailCard)[1].performClick()
            waitUnmergedTag("mail-review-batch-skeleton")
            compose
                .onNodeWithTag("mail-review-batch-skeleton", useUnmergedTree = true)
                .assert(expectedLoading)

            // Release batch while holding first draft read -> streaming delivers the row summary,
            // and opening the row exposes the lazy detail skeleton label.
            checkNotNull(fixture.batchReadGate).complete(Unit)
            val pendingFirstDraftRow = batchRow("Release review", "Draft")
            waitNode(pendingFirstDraftRow)
            node(pendingFirstDraftRow).performClick()
            waitUnmergedTag("mail-review-detail-skeleton")
            compose
                .onNodeWithTag("mail-review-detail-skeleton", useUnmergedTree = true)
                .assert(expectedLoading)
        }

    @Test
    fun inlineBatchLinkKeepsSameDialogWindowAcrossCapabilityResolution() =
        withMailFixture(
            batchEnabled = true,
            inlineBatch = true,
            configure = { it.switchGate = it.gate() },
        ) { fixture ->
            text("inline batch", substring = true).performFirstLinkClick()
            waitUnmergedTag("mail-review-batch-skeleton")
            assertPanelVisible()
            val initialDialog = onIdle { checkNotNull(ShadowDialog.getLatestDialog()) }

            onIdle { checkNotNull(fixture.switchGate).complete(Unit) }
            waitNode(hasText("Quarterly follow-up") and inPanel)
            val resolvedDialog = onIdle { checkNotNull(ShadowDialog.getLatestDialog()) }
            assertSame(initialDialog, resolvedDialog)
        }

    @Test
    fun singleDraftWriteFailureRendersDirectlyAbovePinnedSendButton() {
        val longBody = List(40) { "Paragraph $it of the draft email body." }.joinToString("\n\n")
        withMailFixture(
            batchEnabled = false,
            draft = mailDraft().copy(body = longBody),
            sendFailure = httpError(400),
        ) {
            openDraft()
            val sendButton = node(hasText("Send") and hasClickAction() and inPanel)
            sendButton.assertIsDisplayed().performClick()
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
    fun mixedBatchShowsQueuedAndSentProgressAndDropsTheCountOnceSending() {
        val queued = mailDraft().copy(status = MailDraftStatus.QUEUED)
        val inCard = hasAnyAncestor(mailCard)
        val queuedProgress = hasText("1 queued")
        val sentProgress = hasText("1 of 3 sent")
        withMailFixture(
            batchEnabled = true,
            draft = queued,
            configure = {
                it.setSecondDraft(
                    mailDraft("Quarterly follow-up").copy(status = MailDraftStatus.SENT),
                )
            },
        ) { fixture ->
            waitNode(campaignCard and queuedProgress)
            node(campaignCard and sentProgress).assertIsDisplayed().assert(politeLiveRegion)
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNode(inCard and queuedProgress, useUnmergedTree = true)
                .assertTextColor(colors.onSurfaceVariant)

            openBatch()
            node(inPanel and sentProgress).assertIsDisplayed().assert(politeLiveRegion)
            node(inPanel and queuedProgress).assertIsDisplayed().assert(politeLiveRegion)
            onIdle { fixture.replaceFirstDraft(queued.copy(status = MailDraftStatus.SENDING)) }
            node(inPanel and queuedProgress).assertDoesNotExist()
            node(inPanel and sentProgress).assertIsDisplayed()
            node(campaignCard and queuedProgress).assertDoesNotExist()
        }
    }

    @Test
    fun allQueuedBatchHasQueuedStatusInBothSummaries() =
        withMailFixture(
            batchEnabled = true,
            draft = mailDraft().copy(status = MailDraftStatus.QUEUED),
            singleMemberBatch = true,
        ) {
            waitNode(campaignCard and hasText("Queued"))
            node(campaignCard and hasText("1 queued")).assertDoesNotExist()
            openBatch()
            compose
                .onNode(
                    inPanel and hasText("Queued") and !hasAnyAncestor(batchRow),
                    useUnmergedTree = true,
                )
                .assertIsDisplayed()
        }

    @Test
    fun batchCapabilityFailureUsesSupportingColor() =
        withMailFixture(
            batchEnabled = true,
            mount = false,
            configure = { it.switchFailure = ApiFailure.IncompatibleResponse() },
        ) { fixture ->
            compose.setContent {
                OkouTheme(dark = true) {
                    MailReviewPanel(
                        fixture.model,
                        MailReviewLink.Batch(mailBatchId),
                        TestMailAttachmentHost,
                    ) {}
                }
            }
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            waitText("Couldn’t load this mail batch.")
            text("Couldn’t load this mail batch.").assertTextColor(colors.onSurfaceVariant)
        }

    @Test
    fun batchDetailsReadFailureUsesSupportingColor() =
        withMailFixture(
            batchEnabled = true,
            batchFailure = ApiFailure.IncompatibleResponse(),
        ) {
            val card = mailCard and hasText("Couldn’t load this mail batch.")
            waitNode(card)
            node(card).assert(politeLiveRegion).performClick()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            panelText("Couldn’t load this mail batch.")
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
        }

    @Test
    fun draftReadFailureAndThrottlingUseSupportingColorWhileKeepingDetails() {
        val draft = mailDraft()
        withMailFixture(batchEnabled = false, draft = draft) { fixture ->
            waitText(draft.subject)
            node(mailCard).assert(politeLiveRegion)
            openDraft()
            onIdle {
                fixture.readFailure = ApiFailure.IncompatibleResponse()
                fixture.replaceFirstDraft(draft)
            }
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            text("Couldn’t load this draft.").assertTextColor(colors.onSurfaceVariant)
            onIdle {
                fixture.readFailure = ApiFailure.Http(400, "MAIL_RATE_LIMITED", null, 30)
                fixture.replaceFirstDraft(draft)
            }
            text("Your email provider is limiting requests. Try again later.")
                .assertTextColor(colors.onSurfaceVariant)
            panelText(draft.body).assertExists()
        }
    }

    @Test
    fun temporarySendRejectionKeepsTheDraftReadyAndUsesSupportingColor() {
        val draft = mailDraft()
        withMailFixture(
            batchEnabled = false,
            draft = draft,
            sendFailure = ApiFailure.Http(400, "MAIL_SEND_TEMPORARILY_REJECTED", null, null),
            dark = true,
        ) { fixture ->
            waitText(draft.subject)
            node(mailCard).assert(politeLiveRegion)
            openDraft()
            val beforeSend = onIdle { fixture.reads.size }
            text("Send").performClick()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            text("Your email provider couldn’t send this email right now. Try again later.")
                .assertTextColor(colors.onSurfaceVariant)
            text("Send").assertIsEnabled()
            text("Delete").assertIsEnabled()
            onIdle {
                assertEquals(beforeSend + 1, fixture.reads.size)
                assertEquals(listOf(firstMailId), fixture.sends)
                fixture.sendFailure = httpError(400)
            }

            text("Send").performClick()
            text("Couldn’t complete the action. Check the draft and try again.")
                .assertTextColor(colors.error)
        }
    }

    private fun waitUnmergedTag(tag: String) {
        compose.waitUntil(5_000) {
            compose
                .onAllNodesWithTag(tag, useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }
}
