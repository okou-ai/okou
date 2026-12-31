package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewTimeoutAndStreamingUiTest : MailReviewPanelFixture() {
    @Test
    fun offPageArrivalUpdatesSelectAllAndPreservesSelectionAndPositionAcrossDetail() =
        withKeyboardInput {
            val first = outlookDraft("First")
            val sent = outlookDraft("Already sent").copy(status = MailDraftStatus.SENT)
            val tail =
                (3..22).associate { n ->
                    "00000000-0000-4000-8000-${n.toString().padStart(12, '0')}" to
                        if (n == 21) outlookDraft("Queued").copy(status = MailDraftStatus.QUEUED)
                        else outlookDraft("Draft $n")
                }
            val last = tail.keys.last()
            lateinit var release: CompletableDeferred<Unit>
            withMailFixture(
                draft = first,
                moreDrafts = tail,
                keyboard = true,
                configure = { fixture ->
                    fixture.includeUnavailable = false
                    fixture.setSecondDraft(sent)
                    release = fixture.gate()
                    fixture.reviewStreamHandler = {
                        flow {
                            emit(MailReviewItem(firstMailId, first.toReviewDraft()))
                            emit(MailReviewItem(secondMailId, sent.toReviewDraft()))
                            release.await()
                            emit(MailReviewItem(last, tail.getValue(last).toReviewDraft()))
                        }
                    }
                },
            ) { fixture ->
                openBatch()
                waitNode(batchRow("Already sent"))
                panelText("Page 1 of 2").assertExists()
                val selectAll = hasTestTag("mail-review-select-all")
                node(selectAll).assertIsOff().performClick()
                node(selectAll).assertIsOn()
                panelText("Send 1").assertIsEnabled()

                release.complete(Unit)
                waitNode(
                    selectAll and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.ToggleableState,
                            ToggleableState.Indeterminate,
                        ),
                )
                node(selectAll).performClick()
                panelText("Send 2").assertIsEnabled()
                panelText("Next").performClick()
                compose.onNodeWithTag("mail-review-batch-checkbox-$last").assertIsOn()
                panelText("Sent 1").performClick()
                node(batchRow("Already sent")).assertExists()
                node(selectAll).assertDoesNotExist()
                panelText("Drafts 20").performClick()
                node(selectAll).assertIsOn()
                onIdle { assertFalse(last in fixture.reads) }

                val row = node(batchRow("Draft 22"))
                row.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
                val before = row.assertIsFocused().getUnclippedBoundsInRoot().top
                row.performClick()
                waitText(REVIEW_BODY)
                clickBack()
                waitNode(batchRow("Draft 22") and isFocused())
                assertEquals(before, row.assertIsDisplayed().getUnclippedBoundsInRoot().top)
                panelText("Send 2").assertIsEnabled()
            }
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
}
