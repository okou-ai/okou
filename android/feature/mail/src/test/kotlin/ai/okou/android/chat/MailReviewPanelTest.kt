package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.MailDraftBounceReason as BounceReason
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.resolvePalette
import android.provider.Settings
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class)
class MailReviewPanelTest : MailReviewPanelFixture() {

    @Test
    fun reviewedDraftDeclineReturnsToEditableDraft() {
        withMailFixture(
            draft = mailDraft().copy(gmailMessageId = "revision"),
            standalone = true,
            configure = { fixture ->
                fixture.reviewedGmail = true
                fixture.onReviewed = { _, _, answer ->
                    if (answer == null) gmailPrompt()
                    else {
                        assertEquals(GmailAnswer("first", "DENY_ONCE"), answer)
                        GmailSendResult.Declined
                    }
                }
            },
        ) { fixture ->
            openDraft()
            text("Send").performClick()
            waitText("Send this email?")
            panelText("Allow once").assertIsEnabled()
            panelText("Deny").performClick()
            waitText("Send")
            text("Send").assertIsEnabled()
            onIdle { assertTrue(fixture.sends.isEmpty()) }
        }
    }

    private fun withAttachment(
        name: String,
        type: String,
        size: Long,
        text: String,
        msgId: String? = null,
        block: (Fixture, MailDraft) -> Unit,
    ) {
        val draft =
            mailDraft()
                .copy(
                    gmailMessageId = msgId,
                    attachments = listOf(MailDraftAttachment(name, type, size, "1")),
                )
        withMailFixture(standalone = true, draft = draft, configure = { it.partText = text }) {
            block(it, draft)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    fun batchCardOffersOneReviewActionUntilSendingStarts() {
        withMailFixture(configure = { it.includeUnavailable = false }) { fixture ->
            waitDisplayed(campaignCard and hasText("Review 2 drafts"))
            node(campaignCard and hasText("0 of 2 sent")).assertDoesNotExist()
            onIdle {
                assertTrue(fixture.batchReviewStreams.isEmpty())
                fixture.setFirstDraft(mailDraft().copy(status = MailDraftStatus.SENT))
                fixture.resync()
            }
            waitDisplayed(campaignCard and hasText("1 of 2 sent"))
            node(campaignCard and hasText("Review 2 drafts")).assertDoesNotExist()
            node(campaignCard).performClick()
            waitText("Quarterly follow-up")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun mailPlacementAndBatchNavigationShareReviewAndKeepInlineLinks() =
        withMailFixture(keyboard = true) { fixture ->
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            waitText("Release campaign")
            onIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReads)
                assertEquals(listOf(firstMailId), fixture.reads)
            }
            text("Release campaign").performClick()
            assertPanelVisible()
            compose.onNodeWithContentDescription("Back").assertIsFocused()
            waitText("Quarterly follow-up")
            batchRowText("Email draft unavailable").assertIsDisplayed().assert(!hasClickAction())
            onIdle {
                assertEquals(listOf(firstMailId), fixture.reads)
                assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
            }
            text("Quarterly follow-up").performClick()
            text(REVIEW_BODY).assertIsDisplayed()
            onIdle { assertEquals(listOf(firstMailId, secondMailId), fixture.reads) }
            clickBack()
            text("Quarterly follow-up").assertIsDisplayed()
            text("Quarterly follow-up").performClick()
            compose.onNodeWithContentDescription("Back").assertIsFocused().performKeyInput {
                pressKey(Key.Escape)
            }
            assertPanelClosed()
            node(mailCard and hasText("Release campaign")).assertIsFocused()
            text("Read the inline draft here.").performFirstLinkClick()
            assertPanelVisible()
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h460dp")
    fun batchBackRestoresKeyboardFocusAndScrollInAShortWindow() {
        val moreDrafts =
            (1..6).associate {
                "00000000-0000-4000-8000-00000000000$it" to mailDraft("Additional email $it")
            }
        withMailFixture(moreDrafts = moreDrafts, keyboard = true) {
            openBatch()
            val row = batchRow and hasText("Additional email 6")
            waitNode(row)
            val selected = node(row)
            selected.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(72.dp)
            selected.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val before = selected.getUnclippedBoundsInRoot().top
            selected.performKeyInput { pressKey(Key.Enter) }
            text("Subject").assertIsDisplayed()
            clickBack()
            selected.assertIsDisplayed().assertIsFocused()
            assertEquals(before, selected.getUnclippedBoundsInRoot().top)
            clickBack()
            assertPanelClosed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h620dp")
    fun returningFromDraftRestoresBatchScrollAndFocusedRowAtBothMotionScales() =
        withTouchModeDisabled {
            val resolver = compose.activity.contentResolver
            val setting = Settings.Global.ANIMATOR_DURATION_SCALE
            val originalScale = Settings.Global.getString(resolver, setting)
            withMailFixture(
                precedingUnavailable = List(16) { "unavailable-$it" },
                mount = false,
                onFinally = { Settings.Global.putString(resolver, setting, originalScale) },
            ) { fixture ->
                Settings.Global.putFloat(resolver, setting, 1f)
                content(fixture)
                val batchCard = mailCard and hasText("Release campaign") and hasClickAction()
                waitNode(batchCard)
                node(batchCard).performClick()
                assertPanelVisible()
                val draftRow = batchRow and hasText("Quarterly follow-up")
                waitNode(draftRow)
                val row = node(draftRow)
                row.performScrollTo().assertIsDisplayed()
                row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                val rowBounds = row.getUnclippedBoundsInRoot()
                val detail = text(REVIEW_BODY)
                val back = compose.onNodeWithContentDescription("Back")
                for (scale in listOf(1f, 0f)) {
                    onIdle { Settings.Global.putFloat(resolver, setting, scale) }
                    compose.waitForIdle()
                    compose.runWithManualClock {
                        row.performClick()
                        compose.mainClock.advanceTimeBy(48)
                        row.assertDoesNotExist()
                        val enteringLeft = detail.getUnclippedBoundsInRoot().left
                        compose.mainClock.advanceTimeBy(300)
                        val settledLeft = detail.getUnclippedBoundsInRoot().left
                        if (scale == 0f) assertEquals(settledLeft, enteringLeft)
                        else assertTrue(enteringLeft > settledLeft)
                        back.performClick()
                        compose.mainClock.advanceTimeBy(48)
                        detail.assertDoesNotExist()
                        val popLeft = row.getUnclippedBoundsInRoot().left
                        if (scale == 0f) assertEquals(rowBounds.left, popLeft)
                        else assertTrue(popLeft < rowBounds.left)
                        compose.mainClock.advanceTimeBy(300)
                        row.assertIsDisplayed().assertIsFocused()
                        assertEquals(rowBounds, row.getUnclippedBoundsInRoot())
                    }
                }
            }
        }

    @Test
    fun unavailableStoredBatchKeepsItsMarkdownLink() =
        withMailFixture(batchFailure = httpError(404)) { fixture ->
            compose.waitUntil(10_000) { fixture.model.isBatchUnavailable(mailBatchId) }
            compose.onAllNodes(mailCard).assertCountEquals(1)
            text("Release campaign").performFirstLinkClick()
            assertPanelClosed()
            onIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReads)
                assertEquals(listOf(firstMailId), fixture.reads)
                fixture.showConversation = false
            }
            compose.waitUntilDoesNotExist(mailCard, 5_000)
            onIdle { fixture.showConversation = true }
            waitText("Release campaign", 5_000)
            pauseAndResume {}
            onIdle { fixture.resync() }
            onIdle { assertEquals(listOf(mailBatchId), fixture.batchReads) }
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
    fun openAttachmentPreviewReloadsAfterGmailReplacesTheMessage() =
        withAttachment("notes.txt", "text/plain", 13L, "Original note", "original-message") {
            fixture,
            original ->
            openDraft()
            scrollDisplayedText("notes.txt")
                .assertHeightIsAtLeast(72.dp)
                .assert(hasClickAction())
                .performClick()
            waitText("Original note")
            onIdle {
                fixture.partText = "Replaced note"
                fixture.replaceFirstDraft(original.copy(gmailMessageId = "replacement-message"))
            }
            waitText("Replaced note")
            assertTextNotShown("Original note")
        }

    @Test
    fun batchMemberTurningUnavailableKeepsLoadedSiblingWithoutRefetching() =
        withMailFixture { fixture ->
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            waitText("Release campaign")
            text("Release campaign").performClick()
            waitText("Quarterly follow-up")
            text("Quarterly follow-up").performClick()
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun draftCardKeepsItsHeightAndLosesItsChevronAndActionWhenDeleted() {
        val draft = mailDraft().copy(to = emptyList(), detailAvailable = false)
        withMailFixture(standalone = true, draft = draft) { fixture ->
            waitText("Draft · not sent")
            val card = compose.onNodeWithTag("mail-review-card")
            // The resource card header's own height belongs to ConversationResourceCard; here it
            // must keep the touch target and stay the same height once the draft is deleted.
            card.assertHeightIsAtLeast(48.dp).assertHasClickAction()
            val cardHeight = card.getUnclippedBoundsInRoot().height
            val chevron =
                compose.onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
            chevron.assertWidthIsEqualTo(16.dp).assertHeightIsEqualTo(16.dp)
            val tint = okouColors(dark = false).trailingValue
            assertTrue(
                "Mail chevron should render in the shared trailing colour",
                tint.toArgb() in chevron.captureToImage().toPixelMap().buffer,
            )
            onIdle { fixture.replaceFirstDraft(draft.copy(status = MailDraftStatus.DELETED)) }
            waitText("Discarded")
            card.assertHeightIsEqualTo(cardHeight).assertHasNoClickAction().assert(isFocusable())
            chevron.assertDoesNotExist()
            assertTextNotShown("No recipients")
        }
    }

    @Test
    fun queuedDraftShowsItsStatusAcrossCardBatchAndDetailAndCanBeChecked() {
        val queued = mailDraft().copy(status = MailDraftStatus.QUEUED)
        withMailFixture(queued) { fixture ->
            waitDisplayed(mailCard and hasText("Queued to send"))
            openBatch()
            batchRowText("Queued to send").assertIsDisplayed().performClick()
            panelText("Queued to send").assertIsDisplayed()
            text(QUEUED_NOTICE).assertIsDisplayed().assert(politeLiveRegion)
            assertTextNotShown("Send", "Discard")
            onIdle { fixture.setFirstDraft(queued.copy(status = MailDraftStatus.SENT)) }
            text("Check status").performClick()
            waitNode(hasText("Sent") and inPanel)
            clickBack()
            batchRowText("Sent").assertIsDisplayed()
            node(mailCard and hasText("Sent")).assertIsDisplayed()
        }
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
            val message =
                "Couldn’t confirm whether this email was sent. Check status before taking further action."
            waitText(message)
            text(message).assertIsDisplayed().assert(politeLiveRegion)
            assertTextNotShown("Send", "Discard")
            onIdle { fixture.setFirstDraft(draft.copy(status = MailDraftStatus.QUEUED)) }
            text("Check status").performClick()
            waitText(QUEUED_NOTICE)
            text(QUEUED_NOTICE).assertIsDisplayed()
            assertTextNotShown(message, "Send")
            onIdle { fixture.replaceFirstDraft(draft) }
            text("Send").assertIsEnabled()
            text("Discard").assertIsEnabled()
            assertTextNotShown("Check status")
            onIdle { assertEquals(listOf(firstMailId), fixture.sends) }
        }
    }

    @Test
    fun checkStatusShowsDisabledCheckingLabelWhileInFlightAndTransitionsToSent() {
        val sending = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
        withMailFixture(
            standalone = true,
            draft = sending.copy(status = MailDraftStatus.SENDING),
        ) { fixture ->
            waitText("Sending…")
            openDraft()
            text("Check status").assertIsEnabled()
            val release = fixture.gate()
            onIdle {
                fixture.firstDraftReadGate = release
                fixture.setFirstDraft(sending.copy(status = MailDraftStatus.QUEUED))
            }
            text("Check status").performClick()
            waitText("Checking…")
            text("Checking…").assertIsDisplayed().assertIsNotEnabled()
            assertTextNotShown("Check status")
            release.complete(Unit)
            waitNode(hasText("Check status") and isEnabled())
            assertTextNotShown("Checking…")
            onIdle {
                fixture.firstDraftReadGate = null
                fixture.setFirstDraft(sending.copy(status = MailDraftStatus.SENT))
            }
            text("Check status").performClick()
            waitNode(hasText("Sent") and inPanel)
            text("Sent email").assertIsDisplayed()
            assertTextNotShown("Check status")
        }
    }

    @Test
    fun attachmentPreviewCleansStaleAndActiveTempFiles() {
        val mailDir = compose.activity.cacheDir.resolve("chat-attachments/mail").apply { mkdirs() }
        val orphaned = File(mailDir, "mail-orphaned.part").apply { writeText("stale") }
        withAttachment("payload.json", "application/json; charset=utf-8", 12L, "{\"ok\":true}") {
            _,
            _ ->
            openDraft()
            scrollDisplayedText("payload.json").performClick()
            waitText("{\"ok\":true}")
            assertTrue(!orphaned.exists())
            compose.onNodeWithTag("mail-attachment-preview-back").performClick()
            compose.waitUntil(10_000) { mailDir.listFiles().orEmpty().isEmpty() }
        }
    }

    @Test
    fun attachmentPreviewStaysClosedAfterReconnectRestoresAccess() =
        withAttachment("notes.txt", "text/plain", 13L, "Attachment body") { fixture, original ->
            openDraft()
            scrollDisplayedText("notes.txt").performClick()
            waitText("Attachment body")
            onIdle {
                fixture.replaceFirstDraft(
                    original.copy(
                        accessStatus = MailDraftAccessStatus.RECONNECT,
                        detailAvailable = false,
                    ),
                )
            }
            waitText("Reconnect required")
            assertTextNotShown("Attachment body")
            onIdle { fixture.replaceFirstDraft(original) }
            waitText(REVIEW_BODY)
            assertTextNotShown("Attachment body")
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class)
class MailReviewBehaviorTest : MailReviewPanelFixture() {
    @Test
    fun anUnavailableInlineBatchOnlyOpensReviewOnTheFirstTap() =
        withMailFixture(
            batchFailure = httpError(404),
            inlineBatch = true,
            configure = { it.batchReadGate = it.gate() },
        ) { fixture ->
            val link = text("Read the inline batch here.")
            link.performFirstLinkClick()
            compose.waitUntilExactlyOneExists(hasTestTag("mail-review-panel"), 10_000)
            onIdle { checkNotNull(fixture.batchReadGate).complete(Unit) }
            compose.waitUntil(10_000) { fixture.model.isBatchUnavailable(mailBatchId) }
            assertPanelClosed()
            onIdle { assertEquals(1, fixture.externalLinks.size) }
            link.performFirstLinkClick()
            assertPanelClosed()
            onIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReads)
                assertEquals(2, fixture.externalLinks.size)
                assertEquals(fixture.externalLinks.first(), fixture.externalLinks.last())
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun mountedMailRefreshesAfterPauseWithoutStop() = withMailFixture { fixture ->
        openBatch()
        text("Quarterly follow-up").performClick()
        waitText(REVIEW_BODY)
        pauseAndResume {
            compose.runOnUiThread {
                fixture.setSecondDraft(
                    mailDraft("Refreshed subject").copy(body = "Refreshed body"),
                )
                assertEquals(REVIEW_BODY, fixture.model.state.value[secondMailId]?.draft?.body)
            }
        }
        waitText("Refreshed body")
        onIdle {
            assertTrue(fixture.batchReads.size > 1)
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
            onIdle { fixture.makeFirstBatchMemberUnavailable() }
            waitText("Email draft unavailable")
            card.assertHasNoClickAction()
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun inlineImageUsesItsAspectRatioReusesTheMessageAndReportsReplacementFailure() {
        val draft =
            mailDraft()
                .copy(
                    gmailMessageId = "original",
                    bodyHtml =
                        """<p>Diagram:</p><img src="cid:diagram"><img src="https://example.com/pixel">""",
                    inlineImages = listOf(MailDraftImage("diagram", "figure", "Mail diagram")),
                )
        lateinit var original: CompletableDeferred<ByteArray>
        withMailFixture(
            standalone = true,
            draft = draft,
            configure = {
                original = it.gate(ByteArray(0))
                it.readPart = { original.await() }
            },
        ) { fixture ->
            waitText("Release review")
            openDraft()
            waitNode(hasContentDescription("Loading image…"))
            assertTextNotShown("Loading image…")
            original.complete(mailDiagramPng())
            val diagram = hasContentDescription("Mail diagram")
            waitNode(diagram)
            val bounds = node(diagram).getUnclippedBoundsInRoot()
            assertEquals(2f, (bounds.right - bounds.left) / (bounds.bottom - bounds.top), 0.1f)
            clickBack()
            openDraft()
            waitDisplayed(diagram)
            onIdle {
                assertEquals(listOf("figure"), fixture.partReads)
                fixture.readPart = { throw httpError(404) }
                fixture.replaceFirstDraft(draft.copy(gmailMessageId = "replacement"))
            }
            waitText("Image unavailable")
            onIdle { assertEquals(listOf("figure", "figure"), fixture.partReads) }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewBounceTest : MailReviewPanelFixture() {
    @Test
    fun mountedSentCardAndDetailShowBounceAndKeepGmailLink() {
        val sent = mailDraft().copy(status = MailDraftStatus.SENT, gmailThreadId = "review-thread")
        withMailFixture(sent, standalone = true) { fixture ->
            val card = mailCard and hasText(sent.subject)
            waitNode(card and hasText("Sent"))
            node(card).performClick()
            panelText("Sent").assertIsDisplayed()
            fixture.stageFirst(sent.copy(bounces = listOf(mailBounce)))
            waitNode(inPanel and hasText("Bounced"))
            scrollDisplayedText(BOUNCE_REASON)
            panelText("Sent").assertDoesNotExist()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            panelText("Bounced").assertIsDisplayed().assertTextColor(colors.error)
            scrollDisplayedText("Open in Gmail")
            assertTextNotShown("Send", "Discard")
            clickBack()
            node(card and hasText("Bounced")).assertIsDisplayed()
            node(card and hasText("Sent")).assertDoesNotExist()
            // The card keeps every detail line in the supporting style, as iOS `ChatCardHeader`.
            compose
                .onNode(hasText("Bounced") and hasAnyAncestor(mailCard), useUnmergedTree = true)
                .assertTextColor(colors.onSurfaceVariant)
        }
    }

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

    @Test
    fun mixedBatchKeepsSentProgressAndShowsBounceBeforeDetailRefreshCompletes() {
        val sent =
            mailDraft(provider = MailDraftProvider.OUTLOOK)
                .copy(
                    status = MailDraftStatus.SENT,
                    cc = listOf("cc@example.com"),
                    bcc = listOf("bcc@example.com"),
                    outlookWebLink = "https://outlook.office.com/mail/deeplink/read/2",
                )
        val sibling = mailDraft("Quarterly follow-up").copy(status = MailDraftStatus.SENT)
        val queued = mailDraft("Reminder").copy(status = MailDraftStatus.QUEUED)
        withMailFixture(
            sent,
            moreDrafts = mapOf("aa9b63e4-1b2c-41c3-8b45-3fc523c23115" to queued),
            configure = { it.setSecondDraft(sibling) },
        ) { fixture ->
            val detailRefresh = fixture.gate()
            val first = batchRow and hasText(sent.subject)
            val second = batchRow and hasText(sibling.subject)
            waitNode(campaignCard and hasText("2 of 4 sent"))
            openBatch()
            waitNode(second and hasText("Sent"))
            node(first and hasText("Sent")).assertIsDisplayed()
            val bounces =
                listOf(
                    bounce("cc@example.com"),
                    bounce("bcc@example.com", BounceReason.DOMAIN_NOT_FOUND),
                )
            fixture.stageFirst(sent.copy(bounces = bounces), detailRefresh)
            waitNode(first and hasText("Bounced"))
            panelText("1 bounced").assertIsDisplayed()
            panelText("1 queued").assertIsDisplayed()
            node(second and hasText("Sent")).assertIsDisplayed()
            node(first and hasText("Bounced")).performClick()
            panelText("Bounced").assertIsDisplayed()
            text("Mailbox full", substring = true).assertDoesNotExist()
            detailRefresh.complete(Unit)
            waitText("cc@example.com · Mailbox full")
            scrollDisplayedText("bcc@example.com · Domain not found")
            scrollDisplayedText("Open in Outlook")
            assertTextNotShown("Send", "Discard")
            clickBack()
            clickBack()
            node(
                    campaignCard and
                        hasText("2 of 4 sent") and
                        hasText("1 queued") and
                        hasText("1 bounced"),
                )
                .assertIsDisplayed()
        }
    }

    @Test
    fun longPartialListExpandsAndCollapsesWithoutClaimingAllRecipientsFailed() {
        val addresses =
            listOf("one@example.com", "two@example.com", "three@example.com", "four@example.com")
        val sent =
            mailDraft()
                .copy(
                    status = MailDraftStatus.SENT,
                    cc = addresses,
                    bounces = addresses.map(::bounce),
                )
        withMailFixture(standalone = true, draft = sent, keyboard = true, dark = true) {
            waitNode(mailCard and hasText("Bounced"))
            openDraft()
            scrollDisplayedText("two@example.com · Mailbox full")
            val more = text("2 more bounced addresses")
            more
                .performScrollTo()
                .assertHeightIsAtLeast(48.dp)
                .performSemanticsAction(SemanticsActions.RequestFocus)
            more.performKeyInput { pressKey(Key.Enter) }
            val last = scrollDisplayedText("four@example.com · Mailbox full")
            text("Show less").performScrollTo().performClick()
            last.assertDoesNotExist()
        }
    }

    @Test
    fun allRecipientsRequiresCompleteHeadersAndOnlySharesAnIdenticalReason() {
        val addresses = listOf("a@example.com", "b@example.com", "c@example.com", "d@example.com")
        val failures = addresses.map(::bounce)
        val missing =
            mailDraft()
                .copy(
                    status = MailDraftStatus.SENT,
                    detailAvailable = false,
                    to = emptyList(),
                    bounces = failures,
                )
        val sent =
            missing.copy(
                detailAvailable = true,
                to = listOf("A@example.com"),
                cc = addresses.subList(1, 3),
                bcc = addresses.takeLast(1),
            )
        withMailFixture(standalone = true, draft = missing) { fixture ->
            waitNode(mailCard and hasText("Bounced"))
            openDraft()
            scrollDisplayedText("2 more bounced addresses")
            scrollDisplayedText("Email details are unavailable.")
            onIdle { fixture.replaceFirstDraft(sent) }
            waitText("All 4 recipients bounced · Mailbox full")
            onIdle {
                fixture.replaceFirstDraft(
                    sent.copy(
                        bounces =
                            failures.dropLast(1) +
                                bounce("d@example.com", BounceReason.ADDRESS_NOT_FOUND),
                    ),
                )
            }
            waitText("All 4 recipients bounced")
            text("Show addresses").performScrollTo().performClick()
            scrollDisplayedText("d@example.com · Address not found")
        }
    }
}

private const val QUEUED_NOTICE = "Queued to send shortly. Status updates automatically once sent."
private const val BOUNCE_REASON = "recipient@example.com · Mailbox full"

private fun bounce(to: String, reason: BounceReason = mailBounce.reason) =
    mailBounce.copy(recipient = to, reason = reason)
