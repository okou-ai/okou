package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewTimeoutAndStreamingUiTest : MailReviewPanelFixture() {
    private val retryTag = hasTestTag("mail-review-timeout-retry")

    @Test
    fun singleDraftTimeoutShowsDedicatedCardAndPanelStateAndSharesInFlightRetry() =
        withMailFixture(readFailure = gmailTimeout(), standalone = true) { fixture ->
            val retryGate = fixture.gate()
            val cardRetry = retryTag and !inPanel
            waitNode(cardRetry)
            node(hasText("Couldn’t load draft") and !inPanel).assertIsDisplayed()
            node(hasText("Gmail took too long to respond.") and !inPanel)
                .assertIsDisplayed()
                .assert(politeLiveRegion)
            node(cardRetry).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            // Retry button is a sibling inside the card, not nested inside the clickable header.
            node(cardRetry and hasAnyAncestor(mailCard)).assertDoesNotExist()
            onIdle { assertEquals(listOf(firstMailId), fixture.reads) }

            // The header meets the retry row squarely. Opening it does not retry the read.
            fun tapLowerCorner() {
                node(mailCard).performTouchInput {
                    val inset = 2.dp.toPx()
                    click(Offset(width - inset, height - inset))
                }
            }
            tapLowerCorner()
            assertPanelVisible()
            panelText("Couldn’t load draft").assertIsDisplayed()
            panelText("Gmail took too long to respond.").assertIsDisplayed()
            val panelRetry = retryTag and inPanel
            node(panelRetry).assertIsDisplayed().assertIsEnabled()
            panelText("Couldn’t load this draft.").assertDoesNotExist()
            panelText("Send").assertDoesNotExist()
            panelText("Check status").assertDoesNotExist()
            onIdle { assertEquals(listOf(firstMailId), fixture.reads) }

            // Tapping Try again disables the button in-place and shares state with the card.
            onIdle { fixture.firstDraftReadGate = retryGate }
            node(panelRetry).performClick()
            waitNode(hasText("Loading email draft…") and inPanel)
            node(panelRetry).assertIsNotEnabled()
            node(panelRetry).performClick()
            onIdle { assertEquals(2, fixture.reads.size) }

            clickBack()
            assertPanelClosed()
            node(hasText("Loading email draft…") and !inPanel).assertIsDisplayed()
            node(cardRetry).assertIsNotEnabled()

            // Repeated timeout settles cleanly back to the enabled timeout state.
            retryGate.complete(Unit)
            waitNode(hasText("Gmail took too long to respond.") and !inPanel)
            node(cardRetry).assertIsEnabled()

            // Next Try again returning 200 recovers the draft cleanly.
            onIdle {
                fixture.firstDraftReadGate = null
                fixture.readFailure = null
            }
            node(cardRetry).performClick()
            waitNode(hasText("Release review") and !inPanel)
            node(cardRetry).assertDoesNotExist()
            // Without a retry row this corner is outside the rounded card again.
            tapLowerCorner()
            assertPanelClosed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", fontScale = 2.0f)
    fun timeoutCardAndPanelWrapCleanlyAtNarrow200Percent() =
        withMailFixture(readFailure = gmailTimeout(), standalone = true) {
            val cardRetry = retryTag and !inPanel
            waitNode(cardRetry)
            node(hasText("Couldn’t load draft") and !inPanel).assertIsDisplayed()
            node(hasText("Gmail took too long to respond.") and !inPanel).assertIsDisplayed()
            node(cardRetry).assertIsDisplayed().assertHeightIsAtLeast(48.dp)

            openDraft()
            val panelRetry = retryTag and inPanel
            waitNode(panelRetry)
            panelText("Couldn’t load draft").assertIsDisplayed()
            panelText("Gmail took too long to respond.").assertIsDisplayed()
            node(panelRetry).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        }

    @Test
    fun batchReviewStreamsRowsProgressivelyAndLoadsFullDetailLazilyOnRowTap() =
        withMailFixture(
            configure = { fixture ->
                val releaseSecond = fixture.gate()
                fixture.reviewStreamHandler = {
                    flow {
                        // Mixed-case and duplicate deliveries resolve the canonical first-page row
                        // immediately while later rows remain pending.
                        emit(MailReviewItem(firstMailId.uppercase(), mailDraft().toReviewDraft()))
                        emit(MailReviewItem(firstMailId, mailDraft().toReviewDraft()))
                        releaseSecond.await()
                        emit(
                            MailReviewItem(
                                secondMailId.uppercase(),
                                mailDraft("Quarterly follow-up").toReviewDraft(),
                            ),
                        )
                        emit(MailReviewItem(unavailableMailId.uppercase(), draft = null))
                    }
                }
            },
        ) { fixture ->
            openBatch()
            waitNode(batchRow("Release review"))
            // Second row is still pending in the stream, displays loading status, and did not
            // trigger GET.
            node(batchRow("Quarterly follow-up")).assertDoesNotExist()
            node(batchRow("Email draft", "Loading email draft…")).assertIsDisplayed()
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").assertIsEnabled()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsNotEnabled()
            onIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
                assertTrue(secondMailId !in fixture.reads)
            }

            fixture.releaseGates()
            waitNode(batchRow("Quarterly follow-up"))
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsEnabled()
            onIdle { assertTrue(secondMailId !in fixture.reads) }

            // Opening the row lazily fetches full draft details once; Back returns without
            // re-streaming the batch.
            node(batchRow("Quarterly follow-up")).performClick()
            waitNode(hasText(REVIEW_BODY) and inPanel)
            onIdle { assertEquals(listOf(firstMailId, secondMailId), fixture.reads) }
            clickBack()
            waitNode(batchRow("Quarterly follow-up"))
            onIdle { assertEquals(listOf(mailBatchId), fixture.batchReviewStreams) }

            // Closing and reopening the panel keeps the same rows and actions available without
            // eager per-draft GETs.
            clickBack()
            assertPanelClosed()
            openBatch()
            waitNode(batchRow("Quarterly follow-up"))
            node(batchRow("Release review")).assertIsDisplayed()
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").assertIsEnabled()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsEnabled()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").performClick()
            panelText("Send 1").assertIsEnabled()
            onIdle {
                assertEquals(listOf(mailBatchId, mailBatchId), fixture.batchReviewStreams)
                assertEquals(listOf(firstMailId, secondMailId), fixture.reads)
            }
        }

    @Test
    fun aLateBatchRowClosesDiscardAndDisablesDetailActionsUntilRechecked() =
        withMailFixture(singleMemberBatch = true) { fixture ->
            val releaseRow = fixture.gate()
            val recheck = fixture.gate()
            onIdle {
                fixture.reviewStreamHandler = {
                    flow {
                        releaseRow.await()
                        emit(MailReviewItem(firstMailId, mailDraft().toReviewDraft()))
                    }
                }
            }
            openBatch()
            awaitNode(batchRow).performClick()
            waitNode(hasText(REVIEW_BODY) and inPanel)
            onIdle { fixture.replaceFirstDraft(mailDraft("Edited subject")) }
            waitNode(hasText("Edited subject") and inPanel)
            panelText("Discard").performClick()
            waitText("Discard this draft?")

            onIdle {
                fixture.firstDraftReadGate = recheck
                releaseRow.complete(Unit)
            }
            waitNode(hasText("Send") and inPanel and isNotEnabled())
            text("Discard this draft?").assertDoesNotExist()
            panelText("Discard").assertIsNotEnabled()
            panelText("Edited subject").assertIsDisplayed()

            recheck.complete(Unit)
            waitNode(hasText("Send") and inPanel and isEnabled())
            panelText("Discard").assertIsEnabled()
            text("Discard this draft?").assertDoesNotExist()
        }

    @Test
    fun batchReviewIsolatesPerItemFailureAndRecoversWhenOpenedForLazyRetry() =
        withMailFixture(
            configure = {
                it.reviewStreamHandler = {
                    flow {
                        emit(MailReviewItem(firstMailId, mailDraft().toReviewDraft()))
                        emit(MailReviewItem(secondMailId, draft = null, failed = true))
                        emit(MailReviewItem(unavailableMailId, draft = null))
                    }
                }
            },
        ) { fixture ->
            openBatch()
            waitNode(batchRow("Release review"))
            waitNode(batchRow("Email draft", "Couldn’t load this draft."))

            // First row stays ready, unavailable row is unclickable without checkbox, failed row
            // keeps disabled checkbox and remains clickable for lazy detail retry.
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").assertIsEnabled()
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$unavailableMailId")
                .assertDoesNotExist()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsNotEnabled()
            val failedRow = batchRow("Email draft", "Couldn’t load this draft.")
            node(failedRow).assertHasClickAction()

            // Open the failed row with a Gmail read timeout, then recover via Try again.
            onIdle { fixture.readFailure = gmailTimeout() }
            node(failedRow).performClick()
            waitNode(retryTag and inPanel)
            panelText("Couldn’t load draft").assertIsDisplayed()
            panelText("Gmail took too long to respond.").assertIsDisplayed()

            onIdle { fixture.readFailure = null }
            node(retryTag and inPanel).performClick()
            waitNode(hasText(REVIEW_BODY) and inPanel)
            clickBack()
            waitNode(batchRow("Quarterly follow-up"))
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsEnabled()
        }

    @Test
    fun unconfirmedBatchRowKeepsOutcomeUnknownAcrossFailedReviewRefresh() =
        withMailFixture(
            configure = {
                it.onSendBatch = {
                    throw ApiFailure.Network(IOException("Lost batch send response"))
                }
            },
        ) { fixture ->
            openBatch()
            waitNode(batchRow("Quarterly follow-up"))

            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").performClick()
            panelText("Send 1").performClick()
            node(hasText("Send 1") and !inPanel).performClick()
            waitNode(batchRow("Quarterly follow-up", "Outcome unknown"))

            // A subsequent stream failure for this row must keep Outcome unknown visible instead
            // of masking it with a generic read failure.
            val refreshDone = fixture.gate()
            onIdle {
                fixture.reviewStreamHandler = {
                    flow {
                        emit(MailReviewItem(firstMailId, mailDraft().toReviewDraft()))
                        emit(MailReviewItem(secondMailId, draft = null, failed = true))
                        emit(MailReviewItem(unavailableMailId, draft = null))
                        refreshDone.complete(Unit)
                    }
                }
                fixture.resync()
            }
            compose.waitUntil(5_000) {
                refreshDone.isCompleted && mailBatchId !in fixture.model.batchReviewStreaming.value
            }
            node(batchRow("Quarterly follow-up", "Outcome unknown")).assertIsDisplayed()
            panelText("Couldn’t load this draft.").assertDoesNotExist()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsNotEnabled()
        }

    @Test
    fun cachedDraftRefreshGmailTimeoutHidesWriteFooterUntilTryAgainRecovers() =
        withMailFixture(standalone = true) { fixture ->
            waitNode(hasText("Release review") and !inPanel)
            openDraft()
            waitNode(hasText(REVIEW_BODY) and inPanel)
            panelText("Send").assertIsDisplayed().assertIsEnabled()
            panelText("Discard").assertIsDisplayed().assertIsEnabled()

            // Refresh hitting Gmail timeout keeps cached body visible, shows Try again, and hides
            // Send/Delete.
            onIdle {
                fixture.readFailure = gmailTimeout()
                fixture.resync()
            }
            val panelRetry = retryTag and inPanel
            waitNode(panelRetry)
            panelText(REVIEW_BODY).assertIsDisplayed()
            panelText("Gmail took too long to respond.").assertIsDisplayed()
            panelText("Send").assertDoesNotExist()
            panelText("Discard").assertDoesNotExist()

            // Retrying with 200 clears Try again and restores the pinned Send/Delete footer.
            onIdle { fixture.readFailure = null }
            node(panelRetry).performClick()
            waitNode(hasText("Send") and inPanel)
            node(panelRetry).assertDoesNotExist()
            panelText("Discard").assertIsDisplayed().assertIsEnabled()
        }

    @Test
    fun openBulkConfirmationsDisableWhenMemberBecomesUnavailableWhileStreamIsHeld() {
        val thirdId = "00000000-0000-4000-8000-000000000041"
        val fourthId = "00000000-0000-4000-8000-000000000042"
        withMailFixture(
            draft = outlookDraft("First outlook"),
            moreDrafts =
                mapOf(
                    thirdId to outlookDraft("Third outlook"),
                    fourthId to outlookDraft("Fourth outlook"),
                ),
            configure = { fixture ->
                fixture.setSecondDraft(outlookDraft("Second outlook"))
                fixture.includeUnavailable = false
            },
        ) { fixture ->
            openBatch()
            waitNode(batchRow("Fourth outlook"))
            onIdle {
                assertTrue(secondMailId !in fixture.reads)
                assertTrue(thirdId !in fixture.reads)
                assertTrue(fourthId !in fixture.reads)
            }

            // Open Send confirmation for secondMailId + fourthId, then mark secondMailId
            // unavailable while holding the replacement summary stream.
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").performClick()
            compose.onNodeWithTag("mail-review-batch-checkbox-$fourthId").performClick()
            panelText("Send 2").performClick()
            text("Send 2 emails?").assertIsDisplayed()
            node(hasText("Send 2") and !inPanel).assertIsEnabled()

            val heldStream = fixture.gate()
            onIdle {
                fixture.reviewStreamHandler = { flow { heldStream.await() } }
                fixture.makeBatchMemberUnavailable(secondMailId)
            }
            compose.waitUntilDoesNotExist(
                hasTestTag("mail-review-batch-checkbox-$secondMailId"),
                5_000,
            )
            node(hasText("Send 2") and !inPanel).assertIsNotEnabled()
            node(hasText("Email draft unavailable") and !inPanel).assertIsDisplayed()
            text("Second outlook", substring = true).assertDoesNotExist()
            node(hasText("Cancel") and !inPanel).performClick()

            // Ready sibling fourthId remains selected and thirdId stays selectable without GETs.
            compose.onNodeWithTag("mail-review-batch-checkbox-$fourthId").assertIsOn()
            compose.onNodeWithTag("mail-review-batch-checkbox-$thirdId").performClick()
            panelText("Discard").performClick()
            text("Discard 2 drafts?").assertIsDisplayed()
            node(hasText("Discard") and !inPanel).assertIsEnabled()

            // Marking thirdId unavailable while the stream is still held disables Discard too.
            onIdle { fixture.makeBatchMemberUnavailable(thirdId) }
            compose.waitUntilDoesNotExist(hasTestTag("mail-review-batch-checkbox-$thirdId"), 5_000)
            node(hasText("Discard") and !inPanel).assertIsNotEnabled()
            node(hasText("Cancel") and !inPanel).performClick()

            // Ready sibling fourthId still sends cleanly without fetching full draft details.
            panelText("Send 1").assertIsEnabled().performClick()
            node(hasText("Send 1") and !inPanel).assertIsEnabled().performClick()
            waitText("1 sent")
            onIdle {
                assertEquals(listOf(listOf(fourthId)), fixture.batchSends)
                assertTrue(fixture.deletedIds.isEmpty())
                assertTrue(secondMailId !in fixture.reads)
                assertTrue(thirdId !in fixture.reads)
                assertTrue(fourthId !in fixture.reads)
            }
        }
    }

    private fun gmailTimeout(): ApiFailure.Http =
        ApiFailure.Http(409, "GMAIL_DRAFT_READ_TIMEOUT", "Gmail took too long to respond.", null)
}
