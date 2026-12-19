package ai.okou.android.chat

import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.OkouColorPalette
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.resolvePalette
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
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
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewOverlayStateTest : MailReviewPanelFixture() {
    @Test
    fun pausingMailReviewCancelsInFlightReadWithoutEvictingMountedContent() {
        val fixture = Fixture(batchEnabled = false)
        val refreshGate = CompletableDeferred<Unit>()
        try {
            content(fixture, standalone = true)
            compose.waitUntilAtLeastOneExists(hasText("Release review"), 10_000)
            compose.runOnIdle {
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
            compose.waitUntilAtLeastOneExists(hasText("Updated after resume"), 10_000)
            compose.runOnIdle { assertEquals(3, fixture.reads.size) }
        } finally {
            refreshGate.complete(Unit)
            compose.runOnIdle { fixture.close() }
        }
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
        val draft = mailDraft().copy(attachments = listOf(attachment))
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.partText = "Quarterly summary contents"
        try {
            content(fixture, standalone = true)
            compose.waitUntilAtLeastOneExists(hasText("Release review"), 10_000)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()

            // Delete confirmation survives recreating MailReviewPanel against the same model.
            compose.onNodeWithText("Delete").performClick()
            compose.onNodeWithText("Delete email draft?").assertIsDisplayed()
            compose.runOnIdle { fixture.showReview = false }
            compose.waitForIdle()
            compose.onNodeWithText("Delete email draft?").assertDoesNotExist()
            compose.runOnIdle { fixture.showReview = true }
            compose.waitForIdle()
            compose.onNodeWithText("Delete email draft?").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Delete email draft?").assertDoesNotExist()
            assertNull(fixture.model.draftReviews.value[firstMailId])

            // Attachment preview survives panel recreation and clears on Close.
            compose.onNodeWithText("report.txt").performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Quarterly summary contents"), 10_000)
            compose.runOnIdle { fixture.showReview = false }
            compose.waitForIdle()
            compose.onNodeWithText("Quarterly summary contents").assertDoesNotExist()
            compose.runOnIdle { fixture.showReview = true }
            compose.waitUntilAtLeastOneExists(hasText("Quarterly summary contents"), 10_000)
            val viewerToolbarBack =
                hasContentDescription("Back") and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntil(5_000) { fixture.model.draftReviews.value[firstMailId] == null }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun mailReviewSkeletonsExposeLoadingEmailDraftDescription() {
        val draftGate = CompletableDeferred<Unit>()
        val batchGate = CompletableDeferred<Unit>()
        val fixture = Fixture(batchEnabled = true)
        fixture.firstDraftReadGate = draftGate
        fixture.batchReadGate = batchGate
        try {
            content(fixture)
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
            compose.onAllNodes(hasTestTag("mail-review-card"))[1].performClick()
            compose.waitUntil(5_000) {
                compose
                    .onAllNodesWithTag("mail-review-batch-skeleton", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose
                .onNodeWithTag("mail-review-batch-skeleton", useUnmergedTree = true)
                .assert(expectedLoading)

            // Release batch while holding first draft read -> streaming delivers the row summary,
            // and opening the row exposes the lazy detail skeleton label.
            batchGate.complete(Unit)
            val pendingFirstDraftRow =
                hasTestTag("mail-review-batch-row") and
                    hasText("Release review") and
                    hasText("Draft")
            compose.waitUntilAtLeastOneExists(pendingFirstDraftRow, 10_000)
            compose.onNode(pendingFirstDraftRow).performClick()
            compose.waitUntil(5_000) {
                compose
                    .onAllNodesWithTag("mail-review-detail-skeleton", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose
                .onNodeWithTag("mail-review-detail-skeleton", useUnmergedTree = true)
                .assert(expectedLoading)
        } finally {
            batchGate.complete(Unit)
            draftGate.complete(Unit)
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun closingReconnectSheetRestoresKeyboardFocusToReconnectButton() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            withConnectorAuthorization({
                it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
            }) { _, authorization ->
                withMailFixture(false, reconnectDraft(), authorization, keyboard = true) {
                    compose.onNodeWithTag("mail-review-card").performClick()
                    val reconnectButton =
                        compose.onNode(hasText("Reconnect") and hasClickAction() and inPanel)
                    reconnectButton.assertIsDisplayed().performClick()
                    compose.waitUntilAtLeastOneExists(hasText("Draft mailbox") and inSheet, 10_000)
                    compose.onNode(hasText("Cancel") and inSheet).performClick()
                    compose.waitUntil(5_000) {
                        compose.onAllNodes(inSheet).fetchSemanticsNodes().isEmpty()
                    }
                    reconnectButton.assertIsFocused()
                }
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun closingReconnectSheetAfterDraftDeletedSkipsUnattachedFocusRestore() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            withConnectorAuthorization({
                it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
            }) { _, authorization ->
                withMailFixture(false, reconnectDraft(), authorization, keyboard = true) { fixture
                    ->
                    compose.onNodeWithTag("mail-review-card").performClick()
                    val reconnectButton =
                        compose.onNode(hasText("Reconnect") and hasClickAction() and inPanel)
                    reconnectButton.assertIsDisplayed().performClick()
                    compose.waitUntilAtLeastOneExists(hasText("Draft mailbox") and inSheet, 10_000)

                    compose.runOnIdle {
                        fixture.setFirstDraft(reconnectDraft(status = MailDraftStatus.DELETED))
                        fixture.invalidateFirstDraft()
                    }
                    compose.onNode(hasText("Cancel") and inSheet).performClick()
                    compose.waitUntil(5_000) {
                        compose.onAllNodes(inSheet).fetchSemanticsNodes().isEmpty()
                    }
                    compose.waitUntilAtLeastOneExists(hasText("Deleted") and inPanel, 10_000)
                    compose
                        .onNode(hasText("Reconnect") and hasClickAction() and inPanel)
                        .assertDoesNotExist()
                }
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun inlineBatchLinkKeepsSameDialogWindowAcrossCapabilityResolution() {
        val release = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = true,
            inlineBatch = true,
            configure = { it.switchGate = release },
            onFinally = { release.complete(Unit) },
        ) {
            compose.onNodeWithText("inline batch", substring = true).performFirstLinkClick()
            compose.waitUntil(5_000) {
                compose
                    .onAllNodesWithTag("mail-review-batch-skeleton", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            val initialDialog = compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()) }

            compose.runOnIdle { release.complete(Unit) }
            compose.waitUntilAtLeastOneExists(hasText("Quarterly follow-up") and inPanel, 10_000)
            val resolvedDialog = compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()) }
            assertSame(initialDialog, resolvedDialog)
        }
    }

    @Test
    fun singleDraftWriteFailureRendersDirectlyAbovePinnedSendButton() {
        val longBody = List(40) { "Paragraph $it of the draft email body." }.joinToString("\n\n")
        withMailFixture(
            batchEnabled = false,
            draft = mailDraft().copy(body = longBody),
            sendFailure = ApiFailure.Http(400, null, null, null),
        ) {
            compose.onNodeWithTag("mail-review-card").performClick()
            val sendButton = compose.onNode(hasText("Send") and hasClickAction() and inPanel)
            sendButton.assertIsDisplayed().performClick()
            val errorMatcher =
                hasText("Couldn’t complete the action. Check the draft and try again.") and inPanel
            compose.waitUntilAtLeastOneExists(errorMatcher, 10_000)
            compose.onAllNodes(errorMatcher).assertCountEquals(1)
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.onNode(errorMatcher).assertIsDisplayed().assertTextColor(colors.error)
            val errorBounds = compose.onNode(errorMatcher).getUnclippedBoundsInRoot()
            val sendBounds = sendButton.getUnclippedBoundsInRoot()
            assertTrue(errorBounds.bottom <= sendBounds.top)
        }
    }
}
