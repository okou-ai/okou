package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalTrue
import ai.okou.android.api.generated.MailReviewItem
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewTimeoutAndStreamingUiTest : MailReviewPanelFixture() {
    private val inPanel = hasAnyAncestor(hasTestTag("mail-review-panel"))
    private val retryTag = hasTestTag("mail-review-timeout-retry")
    private val draftBody = "Review this email before sending."

    @Test
    fun singleDraftTimeoutShowsDedicatedCardAndPanelStateAndSharesInFlightRetry() {
        val retryGate = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = false,
            readFailure = gmailTimeout(),
            standalone = true,
            onFinally = { retryGate.complete(Unit) },
        ) { fixture ->
            val cardRetry = retryTag and !inPanel
            waitMatcher(cardRetry)
            compose.onNode(hasText("Couldn’t load draft") and !inPanel).assertIsDisplayed()
            compose
                .onNode(hasText("Gmail took too long to respond.") and !inPanel)
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNode(cardRetry).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            // Retry button is a sibling inside the card, not nested inside the clickable header.
            compose
                .onNode(cardRetry and hasAnyAncestor(hasTestTag("mail-review-card")))
                .assertDoesNotExist()
            compose.runOnIdle { assertEquals(listOf(firstMailId), fixture.reads) }

            // Opening the review panel does not silently auto-retry the Gmail timeout.
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            compose.onNode(hasText("Couldn’t load draft") and inPanel).assertIsDisplayed()
            compose
                .onNode(hasText("Gmail took too long to respond.") and inPanel)
                .assertIsDisplayed()
            val panelRetry = retryTag and inPanel
            compose.onNode(panelRetry).assertIsDisplayed().assertIsEnabled()
            compose.onNode(hasText("Couldn’t load this draft.") and inPanel).assertDoesNotExist()
            compose.onNode(hasText("Send") and inPanel).assertDoesNotExist()
            compose.onNode(hasText("Check status") and inPanel).assertDoesNotExist()
            compose.runOnIdle { assertEquals(listOf(firstMailId), fixture.reads) }

            // Tapping Try again disables the button in-place and shares state with the card.
            compose.runOnIdle { fixture.firstDraftReadGate = retryGate }
            compose.onNode(panelRetry).performClick()
            waitMatcher(hasText("Loading email draft…") and inPanel)
            compose.onNode(panelRetry).assertIsNotEnabled()
            compose.onNode(panelRetry).performClick()
            compose.runOnIdle { assertEquals(2, fixture.reads.size) }

            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.onNode(hasText("Loading email draft…") and !inPanel).assertIsDisplayed()
            compose.onNode(cardRetry).assertIsNotEnabled()

            // Repeated timeout settles cleanly back to the enabled timeout state.
            retryGate.complete(Unit)
            waitMatcher(hasText("Gmail took too long to respond.") and !inPanel)
            compose.onNode(cardRetry).assertIsEnabled()

            // Next Try again returning 200 recovers the draft cleanly.
            compose.runOnIdle {
                fixture.firstDraftReadGate = null
                fixture.readFailure = null
            }
            compose.onNode(cardRetry).performClick()
            waitMatcher(hasText("Release review") and !inPanel)
            compose.onNode(cardRetry).assertDoesNotExist()
        }
    }

    @Test
    fun nonTimeoutReadFailureDoesNotShowTryAgainOnCardOrPanel() {
        withMailFixture(
            batchEnabled = false,
            readFailure = ApiFailure.Http(500, null, null, null),
            standalone = true,
        ) {
            waitMatcher(hasText("Couldn’t load this draft.") and !inPanel)
            compose.onNode(retryTag).assertDoesNotExist()
            compose.onNodeWithText("Try again").assertDoesNotExist()
            compose.onNodeWithTag("mail-review-card").performClick()
            waitMatcher(hasText("Couldn’t load this draft.") and inPanel)
            compose.onNode(retryTag).assertDoesNotExist()
            compose.onNodeWithText("Try again").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", fontScale = 2.0f)
    fun timeoutCardAndPanelWrapCleanlyAtNarrow200PercentLight() {
        assertTimeoutLayoutAtNarrowScale(dark = false)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", fontScale = 2.0f)
    fun timeoutCardAndPanelWrapCleanlyAtNarrow200PercentDark() {
        assertTimeoutLayoutAtNarrowScale(dark = true)
    }

    @Test
    fun batchReviewStreamsRowsProgressivelyAndLoadsFullDetailLazilyOnRowTap() {
        val releaseSecond = CompletableDeferred<Unit>()
        val fixture =
            Fixture(batchEnabled = true).apply {
                reviewStreamHandler = {
                    flow {
                        emit(MailReviewItem(firstMailId, mailDraft().toReviewDraft()))
                        releaseSecond.await()
                        emit(
                            MailReviewItem(
                                secondMailId,
                                mailDraft("Quarterly follow-up").toReviewDraft(),
                            ),
                        )
                        emit(MailReviewItem(unavailableMailId, draft = null))
                    }
                }
            }
        try {
            content(fixture)
            openBatch()
            waitMatcher(batchRow("Release review"))
            // Second row is still pending in the stream, displays loading status, and did not
            // trigger GET.
            compose.onNode(batchRow("Quarterly follow-up")).assertDoesNotExist()
            compose.onNode(batchRow("Email draft", "Loading email draft…")).assertIsDisplayed()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
                assertTrue(secondMailId !in fixture.reads)
            }

            releaseSecond.complete(Unit)
            waitMatcher(batchRow("Quarterly follow-up"))
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsEnabled()
            compose.runOnIdle { assertTrue(secondMailId !in fixture.reads) }

            // Opening the row lazily fetches full draft details once; Back returns without
            // re-streaming the batch.
            compose.onNode(batchRow("Quarterly follow-up")).performClick()
            waitMatcher(hasText(draftBody) and inPanel)
            compose.runOnIdle { assertEquals(listOf(firstMailId, secondMailId), fixture.reads) }
            compose.onNodeWithContentDescription("Back").performClick()
            waitMatcher(batchRow("Quarterly follow-up"))
            compose.runOnIdle { assertEquals(listOf(mailBatchId), fixture.batchReviewStreams) }
        } finally {
            releaseSecond.complete(Unit)
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun batchReviewIsolatesPerItemFailureAndRecoversWhenOpenedForLazyRetry() {
        val fixture =
            Fixture(batchEnabled = true).apply {
                reviewStreamHandler = {
                    flow {
                        emit(MailReviewItem(firstMailId, mailDraft().toReviewDraft()))
                        emit(MailReviewItem(secondMailId, draft = null, failed = CanonicalTrue))
                        emit(MailReviewItem(unavailableMailId, draft = null))
                    }
                }
            }
        try {
            content(fixture)
            openBatch()
            waitMatcher(batchRow("Release review"))
            waitMatcher(batchRow("Email draft", "Couldn’t load this draft."))

            // First row stays ready, unavailable row is unclickable without checkbox, failed row
            // keeps disabled checkbox and remains clickable for lazy detail retry.
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").assertIsEnabled()
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$unavailableMailId")
                .assertDoesNotExist()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsNotEnabled()
            val failedRow = batchRow("Email draft", "Couldn’t load this draft.")
            compose.onNode(failedRow).assertHasClickAction()

            // Open the failed row with a Gmail read timeout, then recover via Try again.
            compose.runOnIdle { fixture.readFailure = gmailTimeout() }
            compose.onNode(failedRow).performClick()
            waitMatcher(retryTag and inPanel)
            compose.onNode(hasText("Couldn’t load draft") and inPanel).assertIsDisplayed()
            compose
                .onNode(hasText("Gmail took too long to respond.") and inPanel)
                .assertIsDisplayed()

            compose.runOnIdle { fixture.readFailure = null }
            compose.onNode(retryTag and inPanel).performClick()
            waitMatcher(hasText(draftBody) and inPanel)
            compose.onNodeWithContentDescription("Back").performClick()
            waitMatcher(batchRow("Quarterly follow-up"))
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsEnabled()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun bulkSendFromStreamedBatchExecutesWithoutEagerDraftReads() {
        val thirdId = "00000000-0000-4000-8000-000000000041"
        val fixture =
            Fixture(
                batchEnabled = true,
                moreDrafts = mapOf(thirdId to mailDraft("Third streamed draft")),
            )
        try {
            content(fixture)
            openBatch()
            waitMatcher(batchRow("Third streamed draft"))
            compose.runOnIdle {
                assertTrue(secondMailId !in fixture.reads)
                assertTrue(thirdId !in fixture.reads)
            }

            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").performClick()
            compose.onNodeWithTag("mail-review-batch-checkbox-$thirdId").performClick()
            compose.onNode(hasText("Send 2") and inPanel).performClick()

            compose.onNodeWithText("Send 2 emails?").assertIsDisplayed()
            compose
                .onNodeWithText("To recipient@example.com · Quarterly follow-up")
                .assertIsDisplayed()
            compose
                .onNodeWithText("To recipient@example.com · Third streamed draft")
                .assertIsDisplayed()
            compose.onNode(hasText("Send 2") and !inPanel).performClick()

            waitMatcher(hasText("2 sent") and inPanel)
            compose.runOnIdle {
                assertEquals(listOf(listOf(secondMailId, thirdId)), fixture.batchSends)
                assertTrue(secondMailId !in fixture.reads)
                assertTrue(thirdId !in fixture.reads)
            }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun unconfirmedBatchRowKeepsOutcomeUnknownAcrossFailedReviewRefresh() {
        val fixture =
            Fixture(batchEnabled = true).apply {
                onSendBatch = { throw ApiFailure.Network(IOException("Lost batch send response")) }
            }
        try {
            content(fixture)
            openBatch()
            waitMatcher(batchRow("Quarterly follow-up"))

            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").performClick()
            compose.onNode(hasText("Send 1") and inPanel).performClick()
            compose.onNode(hasText("Send 1") and !inPanel).performClick()
            waitMatcher(batchRow("Quarterly follow-up", "Outcome unknown"))

            // A subsequent stream failure for this row must keep Outcome unknown visible instead
            // of masking it with a generic read failure.
            val refreshDone = CompletableDeferred<Unit>()
            compose.runOnIdle {
                fixture.reviewStreamHandler = {
                    flow {
                        emit(MailReviewItem(firstMailId, mailDraft().toReviewDraft()))
                        emit(MailReviewItem(secondMailId, draft = null, failed = CanonicalTrue))
                        emit(MailReviewItem(unavailableMailId, draft = null))
                        refreshDone.complete(Unit)
                    }
                }
                fixture.resync()
            }
            compose.waitUntil(5_000) {
                refreshDone.isCompleted && mailBatchId !in fixture.model.batchReviewStreaming.value
            }
            compose.onNode(batchRow("Quarterly follow-up", "Outcome unknown")).assertIsDisplayed()
            compose.onNode(hasText("Couldn’t load this draft.") and inPanel).assertDoesNotExist()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsNotEnabled()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun cachedDraftRefreshGmailTimeoutHidesWriteFooterUntilTryAgainRecovers() {
        val fixture = Fixture(batchEnabled = false)
        try {
            content(fixture, standalone = true)
            waitMatcher(hasText("Release review") and !inPanel)
            compose.onNodeWithTag("mail-review-card").performClick()
            waitMatcher(hasText(draftBody) and inPanel)
            compose.onNode(hasText("Send") and inPanel).assertIsDisplayed().assertIsEnabled()
            compose.onNode(hasText("Delete") and inPanel).assertIsDisplayed().assertIsEnabled()

            // Refresh hitting Gmail timeout keeps cached body visible, shows Try again, and hides
            // Send/Delete.
            compose.runOnIdle {
                fixture.readFailure = gmailTimeout()
                fixture.resync()
            }
            val panelRetry = retryTag and inPanel
            waitMatcher(panelRetry)
            compose.onNode(hasText(draftBody) and inPanel).assertIsDisplayed()
            compose
                .onNode(hasText("Gmail took too long to respond.") and inPanel)
                .assertIsDisplayed()
            compose.onNode(hasText("Send") and inPanel).assertDoesNotExist()
            compose.onNode(hasText("Delete") and inPanel).assertDoesNotExist()

            // Retrying with 200 clears Try again and restores the pinned Send/Delete footer.
            compose.runOnIdle { fixture.readFailure = null }
            compose.onNode(panelRetry).performClick()
            waitMatcher(hasText("Send") and inPanel)
            compose.onNode(panelRetry).assertDoesNotExist()
            compose.onNode(hasText("Delete") and inPanel).assertIsDisplayed().assertIsEnabled()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    private fun assertTimeoutLayoutAtNarrowScale(dark: Boolean) {
        withMailFixture(
            batchEnabled = false,
            readFailure = gmailTimeout(),
            dark = dark,
            standalone = true,
        ) {
            val cardRetry = retryTag and !inPanel
            waitMatcher(cardRetry)
            compose.onNode(hasText("Couldn’t load draft") and !inPanel).assertIsDisplayed()
            compose
                .onNode(hasText("Gmail took too long to respond.") and !inPanel)
                .assertIsDisplayed()
            compose.onNode(cardRetry).assertIsDisplayed().assertHeightIsAtLeast(48.dp)

            compose.onNodeWithTag("mail-review-card").performClick()
            val panelRetry = retryTag and inPanel
            waitMatcher(panelRetry)
            compose.onNode(hasText("Couldn’t load draft") and inPanel).assertIsDisplayed()
            compose
                .onNode(hasText("Gmail took too long to respond.") and inPanel)
                .assertIsDisplayed()
            compose
                .onNode(panelRetry)
                .performScrollTo()
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
        }
    }

    private fun gmailTimeout(): ApiFailure.Http =
        ApiFailure.Http(409, "GMAIL_DRAFT_READ_TIMEOUT", "Gmail took too long to respond.", null)

    private fun batchRow(vararg texts: String): SemanticsMatcher =
        texts.fold(hasTestTag("mail-review-batch-row")) { acc, text -> acc and hasText(text) }

    private fun waitMatcher(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 10_000)
}
