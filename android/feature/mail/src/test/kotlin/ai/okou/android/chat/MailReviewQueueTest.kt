package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.api.ApiFailure
import ai.okou.android.resolvePalette
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewQueueTest : MailReviewPanelFixture() {
    private val batchCard = hasTestTag("mail-review-card") and hasText("Release campaign")
    private val inPanel = hasAnyAncestor(hasTestTag("mail-review-panel"))

    @Test
    fun mixedBatchShowsQueuedAndSentProgressAndDropsTheCountOnceSending() {
        val queued = mailDraft().copy(status = MailDraftStatus.QUEUED)
        val fixture = Fixture(batchEnabled = true, draft = queued)
        val inCard = hasAnyAncestor(hasTestTag("mail-review-card"))
        val queuedProgress = hasText("1 queued")
        val sentProgress = hasText("1 of 3 sent")
        try {
            fixture.setSecondDraft(
                mailDraft("Quarterly follow-up").copy(status = MailDraftStatus.SENT),
            )
            content(fixture)
            compose.waitUntilAtLeastOneExists(batchCard and queuedProgress, 10_000)
            val polite =
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            compose.onNode(batchCard and sentProgress).assertIsDisplayed().assert(polite)
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNode(inCard and queuedProgress, useUnmergedTree = true)
                .assertTextColor(colors.onSurfaceVariant)

            openBatch()
            compose.onNode(inPanel and sentProgress).assertIsDisplayed().assert(polite)
            compose.onNode(inPanel and queuedProgress).assertIsDisplayed().assert(polite)
            compose.runOnIdle {
                fixture.replaceFirstDraft(queued.copy(status = MailDraftStatus.SENDING))
            }
            compose.onNode(inPanel and queuedProgress).assertDoesNotExist()
            compose.onNode(inPanel and sentProgress).assertIsDisplayed()
            compose.onNode(batchCard and queuedProgress).assertDoesNotExist()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun allQueuedBatchHasQueuedStatusInBothSummaries() {
        val fixture =
            Fixture(
                batchEnabled = true,
                draft = mailDraft().copy(status = MailDraftStatus.QUEUED),
                singleMemberBatch = true,
            )
        try {
            content(fixture)
            compose.waitUntilAtLeastOneExists(batchCard and hasText("Queued"), 10_000)
            compose.onNode(batchCard and hasText("1 queued")).assertDoesNotExist()
            openBatch()
            compose
                .onNode(
                    inPanel and
                        hasText("Queued") and
                        !hasAnyAncestor(hasTestTag("mail-review-batch-row")),
                    useUnmergedTree = true,
                )
                .assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun batchCapabilityFailureUsesSupportingColor() {
        val fixture = Fixture(batchEnabled = true)
        fixture.switchFailure = ApiFailure.IncompatibleResponse()
        try {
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
            compose.waitUntilAtLeastOneExists(hasText("Couldn’t load this mail batch."), 10_000)
            compose
                .onNodeWithText("Couldn’t load this mail batch.")
                .assertTextColor(colors.onSurfaceVariant)
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun batchDetailsReadFailureUsesSupportingColor() {
        val fixture = Fixture(batchEnabled = true, batchFailure = ApiFailure.IncompatibleResponse())
        try {
            content(fixture)
            val card = hasTestTag("mail-review-card") and hasText("Couldn’t load this mail batch.")
            compose.waitUntilAtLeastOneExists(card, 10_000)
            compose
                .onNode(card)
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNode(card).performClick()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNode(inPanel and hasText("Couldn’t load this mail batch."))
                .assertIsDisplayed()
                .assertTextColor(colors.onSurfaceVariant)
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun draftReadFailureAndThrottlingUseSupportingColorWhileKeepingDetails() {
        val draft = mailDraft()
        val fixture = Fixture(batchEnabled = false, draft = draft)
        try {
            content(fixture)
            compose.waitUntilAtLeastOneExists(hasText(draft.subject), 10_000)
            compose
                .onNodeWithTag("mail-review-card")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.runOnIdle {
                fixture.readFailure = ApiFailure.IncompatibleResponse()
                fixture.replaceFirstDraft(draft)
            }
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Couldn’t load this draft.")
                .assertTextColor(colors.onSurfaceVariant)
            compose.runOnIdle {
                fixture.readFailure = ApiFailure.Http(400, "MAIL_RATE_LIMITED", null, 30)
                fixture.replaceFirstDraft(draft)
            }
            compose
                .onNodeWithText("Your email provider is limiting requests. Try again later.")
                .assertTextColor(colors.onSurfaceVariant)
            compose.onNode(inPanel and hasText(draft.body)).assertExists()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun temporarySendRejectionKeepsTheDraftReadyAndUsesSupportingColor() {
        val draft = mailDraft()
        val fixture =
            Fixture(
                batchEnabled = false,
                draft = draft,
                sendFailure = ApiFailure.Http(400, "MAIL_SEND_TEMPORARILY_REJECTED", null, null),
            )
        try {
            content(fixture, dark = true)
            compose.waitUntilAtLeastOneExists(hasText(draft.subject), 10_000)
            compose
                .onNodeWithTag("mail-review-card")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNodeWithTag("mail-review-card").performClick()
            val beforeSend = compose.runOnIdle { fixture.reads.size }
            compose.onNodeWithText("Send").performClick()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            compose
                .onNodeWithText(
                    "Your email provider couldn’t send this email right now. Try again later.",
                )
                .assertTextColor(colors.onSurfaceVariant)
            compose.onNodeWithText("Send").assertIsEnabled()
            compose.onNodeWithText("Delete").assertIsEnabled()
            compose.runOnIdle {
                assertEquals(beforeSend + 1, fixture.reads.size)
                assertEquals(listOf(firstMailId), fixture.sends)
                fixture.sendFailure = ApiFailure.Http(400, null, null, null)
            }

            compose.onNodeWithText("Send").performClick()
            compose
                .onNodeWithText("Couldn’t complete the action. Check the draft and try again.")
                .assertTextColor(colors.error)
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }
}
