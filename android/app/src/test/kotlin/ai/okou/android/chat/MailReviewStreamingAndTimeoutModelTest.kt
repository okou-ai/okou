@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalTrue
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import ai.okou.android.api.generated.MailReviewItem
import ai.okou.android.api.generated.SendMailDraftsResponse
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MailReviewStreamingAndTimeoutModelTest {
    private val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23115"

    @Test
    fun gmailDraftReadTimeoutMapsDedicatedErrorWithoutAutoRetryAndDeduplicatesInFlightRetries() =
        withFixture { fixture ->
            val model = fixture.model
            fixture.readFailure = gmailTimeoutFailure()

            model.activate(listOf(firstMailId))
            advanceUntilIdle()
            assertEquals(listOf(firstMailId), fixture.reads)
            assertEquals(
                MailDraftModel.Error.GmailReadTimeout,
                model.state.value[firstMailId]?.error,
            )
            assertFalse(firstMailId in model.retrying.value)

            // Opening review does not silently auto-retry Gmail read timeouts.
            model.refreshOnReviewEntry(firstMailId)
            advanceUntilIdle()
            assertEquals(listOf(firstMailId), fixture.reads)

            // Repeated taps while a retry is in flight are deduplicated and share retrying state.
            val retryStarted = CompletableDeferred<Unit>()
            val releaseRetry = CompletableDeferred<Unit>()
            fixture.beforeRead = {
                retryStarted.complete(Unit)
                releaseRetry.await()
            }
            model.retryTimedOutDraft(firstMailId)
            runCurrent()
            retryStarted.await()
            assertTrue(firstMailId in model.retrying.value)
            model.retryTimedOutDraft(firstMailId)
            runCurrent()
            assertEquals(2, fixture.reads.size)

            // A repeated timeout settles cleanly back to GmailReadTimeout and re-enables retry.
            releaseRetry.complete(Unit)
            advanceUntilIdle()
            assertFalse(firstMailId in model.retrying.value)
            assertEquals(
                MailDraftModel.Error.GmailReadTimeout,
                model.state.value[firstMailId]?.error,
            )

            // Next retry returning 200 clears the timeout and populates the draft.
            fixture.beforeRead = {}
            fixture.readFailure = null
            model.retryTimedOutDraft(firstMailId)
            advanceUntilIdle()
            assertFalse(firstMailId in model.retrying.value)
            assertNull(model.state.value[firstMailId]?.error)
            assertEquals("Release review", model.state.value[firstMailId]?.draft?.subject)
            assertEquals(3, fixture.reads.size)
        }

    @Test
    fun nonTimeoutErrorsIgnoreManualRetryAndUnconfirmedWritePrecedesTimeout() =
        withFixture { fixture ->
            val model = fixture.model
            fixture.readFailure = ApiFailure.Http(409, "OTHER_CONFLICT", null, null)

            model.activate(listOf(firstMailId))
            advanceUntilIdle()
            assertEquals(MailDraftModel.Error.ReadFailed, model.state.value[firstMailId]?.error)
            val readsBeforeRetry = fixture.reads.size
            model.retryTimedOutDraft(firstMailId)
            advanceUntilIdle()
            assertEquals(readsBeforeRetry, fixture.reads.size)
            assertFalse(firstMailId in model.retrying.value)

            // Load a draft, enter SendUnconfirmed, then hit 409 GMAIL_DRAFT_READ_TIMEOUT on
            // Check status -> SendUnconfirmed must take precedence over GmailReadTimeout.
            fixture.readFailure = null
            model.refresh(firstMailId)
            advanceUntilIdle()
            val loaded = checkNotNull(model.state.value[firstMailId]?.draft)
            fixture.onSend = { throw ApiFailure.Network(IOException("Lost send response")) }
            model.send(firstMailId, loaded)
            advanceUntilIdle()
            assertEquals(
                MailDraftModel.Error.SendUnconfirmed,
                model.state.value[firstMailId]?.error,
            )

            fixture.readFailure = gmailTimeoutFailure()
            model.checkStatus(firstMailId)
            advanceUntilIdle()
            assertEquals(
                MailDraftModel.Error.SendUnconfirmed,
                model.state.value[firstMailId]?.error,
            )
            val readsAfterCheck = fixture.reads.size
            model.retryTimedOutDraft(firstMailId)
            advanceUntilIdle()
            assertEquals(readsAfterCheck, fixture.reads.size)
        }

    @Test
    fun pausingOrDeactivatingDuringTimeoutRetryCancelsRequestAndClearsRetrying() =
        withFixture { fixture ->
            val model = fixture.model
            fixture.readFailure = gmailTimeoutFailure()
            model.activate(listOf(firstMailId))
            model.observeDraftsResumed(listOf(firstMailId), refresh = false)
            advanceUntilIdle()

            val pauseRetryStarted = CompletableDeferred<Unit>()
            val pauseRetryGate = CompletableDeferred<Unit>()
            fixture.beforeRead = {
                pauseRetryStarted.complete(Unit)
                pauseRetryGate.await()
            }
            model.retryTimedOutDraft(firstMailId)
            runCurrent()
            pauseRetryStarted.await()
            assertTrue(firstMailId in model.retrying.value)

            model.pauseDrafts(listOf(firstMailId))
            runCurrent()
            assertFalse(firstMailId in model.retrying.value)
            pauseRetryGate.complete(Unit)

            // Resuming with another timeout then deactivating while retrying also clears state.
            fixture.beforeRead = {}
            model.observeDraftsResumed(listOf(firstMailId), refresh = true)
            advanceUntilIdle()
            assertEquals(
                MailDraftModel.Error.GmailReadTimeout,
                model.state.value[firstMailId]?.error,
            )

            val deactivateStarted = CompletableDeferred<Unit>()
            val deactivateGate = CompletableDeferred<Unit>()
            fixture.beforeRead = {
                deactivateStarted.complete(Unit)
                deactivateGate.await()
            }
            model.retryTimedOutDraft(firstMailId)
            runCurrent()
            deactivateStarted.await()
            assertTrue(firstMailId in model.retrying.value)

            model.deactivate(listOf(firstMailId))
            runCurrent()
            assertFalse(firstMailId in model.retrying.value)
            assertNull(model.state.value[firstMailId])
            deactivateGate.complete(Unit)
        }

    @Test
    fun batchReviewStreamsProgressivelyWithoutEagerReadsAndIsolatesItemFailures() =
        withFixture { fixture ->
            fixture.drafts[thirdId] = mailDraft("Third")
            val releaseSecond = CompletableDeferred<Unit>()
            fixture.reviewStreamHandler = {
                flow {
                    // Case-insensitive match resolves canonical ID, and unknown IDs are ignored.
                    emit(
                        MailReviewItem(
                            mailDraftId = firstMailId.uppercase(),
                            draft = fixture.drafts.getValue(firstMailId).toReviewDraft(),
                        ),
                    )
                    emit(MailReviewItem(mailDraftId = "unknown-draft-id", draft = null))
                    releaseSecond.await()
                    emit(
                        MailReviewItem(
                            mailDraftId = secondMailId,
                            draft = null,
                            failed = CanonicalTrue,
                        ),
                    )
                    emit(MailReviewItem(mailDraftId = thirdId, draft = null))
                }
            }
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            runCurrent()

            assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
            assertTrue(fixture.reads.isEmpty())
            assertTrue(mailBatchId in model.batchReviewStreaming.value)
            val firstRow = checkNotNull(model.memberReview(firstMailId))
            assertEquals("Release review", firstRow.summary?.subject)
            assertTrue(firstRow.canSend)
            assertNull(model.memberReview("unknown-draft-id"))

            releaseSecond.complete(Unit)
            advanceUntilIdle()

            assertFalse(mailBatchId in model.batchReviewStreaming.value)
            assertTrue(fixture.reads.isEmpty())
            val rows = checkNotNull(model.batchMemberReviews.value[mailBatchId])
            assertTrue(rows.getValue(firstMailId).canSend)
            assertTrue(rows.getValue(secondMailId).failed)
            assertFalse(rows.getValue(secondMailId).canSend)
            assertTrue(rows.getValue(thirdId).unavailable)
            assertFalse(rows.getValue(thirdId).canSend)

            // A truncated refresh stream preserves previously confirmed unavailable rows.
            fixture.reviewStreamHandler = {
                flow {
                    emit(
                        MailReviewItem(
                            mailDraftId = firstMailId,
                            draft = fixture.drafts.getValue(firstMailId).toReviewDraft(),
                        ),
                    )
                }
            }
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            advanceUntilIdle()
            val afterTruncatedRefresh = checkNotNull(model.batchMemberReviews.value[mailBatchId])
            assertTrue(afterTruncatedRefresh.getValue(thirdId).unavailable)
            assertFalse(afterTruncatedRefresh.getValue(thirdId).failed)
        }

    @Test
    fun truncatedAndErroredStreamsFailOnlyUndeliveredRowsAndCancelCleanlyOnPauseOrClose() =
        withFixture { fixture ->
            val model = fixture.model
            // 1. Truncated stream (EOF after delivering firstMailId) fails only secondMailId.
            fixture.reviewStreamHandler = {
                flow {
                    emit(
                        MailReviewItem(
                            mailDraftId = firstMailId,
                            draft = fixture.drafts.getValue(firstMailId).toReviewDraft(),
                        ),
                    )
                }
            }
            model.activateBatch(mailBatchId, reviewing = true)
            model.observeBatchResumed(mailBatchId, refresh = false)
            advanceUntilIdle()
            val afterTruncated = checkNotNull(model.batchMemberReviews.value[mailBatchId])
            assertTrue(afterTruncated.getValue(firstMailId).canSend)
            assertTrue(afterTruncated.getValue(secondMailId).failed)

            // 2. Mid-stream network error after delivering firstMailId fails only secondMailId.
            fixture.reviewStreamHandler = {
                flow {
                    emit(
                        MailReviewItem(
                            mailDraftId = firstMailId,
                            draft = fixture.drafts.getValue(firstMailId).toReviewDraft(),
                        ),
                    )
                    throw ApiFailure.Network(IOException("Stream dropped"))
                }
            }
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            advanceUntilIdle()
            val afterError = checkNotNull(model.batchMemberReviews.value[mailBatchId])
            assertTrue(afterError.getValue(firstMailId).canSend)
            assertTrue(afterError.getValue(secondMailId).failed)

            // 3. Pausing mid-stream cancels without marking undelivered rows failed; resuming
            // restarts cleanly.
            model.pauseBatch(mailBatchId)
            model.closeBatchReview(mailBatchId)
            model.deactivateBatch(mailBatchId)
            val pausedStreamStarted = CompletableDeferred<Unit>()
            val pausedStreamGate = CompletableDeferred<Unit>()
            fixture.reviewStreamHandler = {
                flow {
                    emit(
                        MailReviewItem(
                            mailDraftId = firstMailId,
                            draft = fixture.drafts.getValue(firstMailId).toReviewDraft(),
                        ),
                    )
                    pausedStreamStarted.complete(Unit)
                    pausedStreamGate.await()
                    emit(
                        MailReviewItem(
                            mailDraftId = secondMailId,
                            draft = fixture.drafts.getValue(secondMailId).toReviewDraft(),
                        ),
                    )
                }
            }
            model.activateBatch(mailBatchId, reviewing = true)
            model.observeBatchResumed(mailBatchId, refresh = false)
            runCurrent()
            pausedStreamStarted.await()
            model.pauseBatch(mailBatchId)
            runCurrent()
            assertFalse(mailBatchId in model.batchReviewStreaming.value)
            assertNull(model.memberReview(secondMailId))
            pausedStreamGate.complete(Unit)

            fixture.reviewStreamHandler = null
            model.observeBatchResumed(mailBatchId, refresh = true)
            advanceUntilIdle()
            assertTrue(model.memberReview(secondMailId)?.canSend == true)

            // 4. Closing batch review clears streamed summaries cleanly.
            model.closeBatchReview(mailBatchId)
            assertNull(model.batchMemberReviews.value[mailBatchId])
        }

    @Test
    fun bulkSendAndDiscardOperateFromStreamedSummariesWithoutEagerDetailReads() =
        withFixture { fixture ->
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            advanceUntilIdle()
            assertTrue(fixture.reads.isEmpty())

            // Stale reviewed snapshot mismatch is caught without calling sendBatch.
            val staleSnapshot =
                fixture.drafts.getValue(firstMailId).copy(subject = "Stale subject").toReviewDraft()
            model.sendBatch(mailBatchId, listOf(firstMailId), mapOf(firstMailId to staleSnapshot))
            advanceUntilIdle()
            assertTrue(fixture.batchSends.isEmpty())
            assertEquals(MailDraftModel.Error.ReviewChanged, model.memberReview(firstMailId)?.error)

            // Bulk send from streamed summary executes with zero GET /api/mail/drafts calls.
            model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
            model.toggleBatchSelection(mailBatchId, secondMailId, checked = true)
            model.sendBatch(
                mailBatchId,
                listOf(firstMailId),
                mapOf(firstMailId to fixture.drafts.getValue(firstMailId).toReviewDraft()),
            )
            advanceUntilIdle()
            assertEquals(listOf(listOf(firstMailId)), fixture.batchSends)
            assertEquals(1, model.batchActions.value[mailBatchId]?.result?.sent)
            assertEquals(
                MailDraftStatus.SENT,
                model.memberReview(firstMailId)?.summary?.draftStatus,
            )
            assertEquals(setOf(secondMailId), model.batchReviews.value[mailBatchId]?.selectedIds)
            assertTrue(fixture.reads.isEmpty())

            // Bulk discard of Gmail draft from streamed summary also uses zero GET calls.
            model.discardBatch(
                mailBatchId,
                listOf(secondMailId),
                mapOf(secondMailId to fixture.drafts.getValue(secondMailId).toReviewDraft()),
            )
            advanceUntilIdle()
            assertEquals(listOf(secondMailId), fixture.deletes)
            assertEquals(1, model.batchActions.value[mailBatchId]?.result?.discarded)
            assertEquals(
                MailDraftStatus.DELETED,
                model.memberReview(secondMailId)?.summary?.draftStatus,
            )
            assertTrue(model.batchReviews.value[mailBatchId]?.selectedIds.orEmpty().isEmpty())
            assertTrue(fixture.reads.isEmpty())
            assertTrue(model.state.value.isEmpty())
        }

    @Test
    fun bulkDiscardOnStreamedOutlookDraftVerifiesPostDeleteWithoutPriorDetailRead() =
        withFixture { fixture ->
            val outlook = mailDraft("Outlook summary", MailDraftProvider.OUTLOOK)
            fixture.drafts.clear()
            fixture.drafts[firstMailId] = outlook
            val model = fixture.model

            model.activateBatch(mailBatchId, reviewing = true)
            advanceUntilIdle()
            assertTrue(fixture.reads.isEmpty())

            // First attempt: Outlook acknowledges delete, but readback shows surviving draft.
            fixture.onDelete = { it }
            model.discardBatch(mailBatchId, listOf(firstMailId))
            advanceUntilIdle()
            assertEquals(listOf(firstMailId), fixture.deletes)
            assertEquals(listOf(firstMailId), fixture.reads)
            assertEquals(1, model.batchActions.value[mailBatchId]?.result?.failed)
            assertEquals(MailDraftModel.Error.WriteRejected, model.memberReview(firstMailId)?.error)
            assertTrue(model.state.value.isEmpty())

            // Second attempt: Outlook readback confirms DELETED cleanly.
            fixture.onDelete = {
                it.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
            }
            model.discardBatch(mailBatchId, listOf(firstMailId))
            advanceUntilIdle()
            assertEquals(2, fixture.deletes.size)
            assertEquals(2, fixture.reads.size)
            assertEquals(1, model.batchActions.value[mailBatchId]?.result?.discarded)
            assertEquals(
                MailDraftStatus.DELETED,
                model.memberReview(firstMailId)?.summary?.draftStatus,
            )
            assertTrue(model.state.value.isEmpty())
        }

    @Test
    fun realtimeChangesAndFailedBulkSendRefreshStreamedRowsWithoutPerDraftGets() =
        withFixture { fixture ->
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            advanceUntilIdle()
            val streamsAfterOpen = fixture.batchReviewStreams.size
            assertEquals(1, streamsAfterOpen)
            assertTrue(fixture.reads.isEmpty())

            // Realtime change refreshes batch and stream to deliver bounced sent status.
            val firstDraft = fixture.drafts.getValue(firstMailId)
            fixture.drafts[firstMailId] =
                firstDraft.copy(status = MailDraftStatus.SENT, bounces = listOf(mailBounce))
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            advanceUntilIdle()
            assertTrue(fixture.reads.isEmpty())
            assertEquals(streamsAfterOpen + 1, fixture.batchReviewStreams.size)
            val bouncedSummary = checkNotNull(model.memberReview(firstMailId)?.summary)
            assertEquals(MailDraftStatus.SENT, bouncedSummary.draftStatus)
            assertEquals(1, bouncedSummary.bounces?.size)

            // Bulk send returning FAILED + NOT_STARTED refreshes unopened sibling to RECONNECT
            // through a single batch review stream without per-draft GETs.
            fixture.drafts[thirdId] = mailDraft("Third")
            fixture.changes.emit(ChatChanges(resync = true))
            advanceUntilIdle()
            val streamsBeforeSend = fixture.batchReviewStreams.size
            fixture.onSendBatch = {
                val secondDraft = fixture.drafts.getValue(secondMailId)
                val thirdDraft = fixture.drafts.getValue(thirdId)
                fixture.drafts[secondMailId] =
                    secondDraft.copy(
                        accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                        detailAvailable = false,
                    )
                fixture.drafts[thirdId] =
                    thirdDraft.copy(
                        accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                        detailAvailable = false,
                    )
                SendMailDraftsResponse(
                    listOf(
                        MailDraftBatchSendResult(secondMailId, MailDraftBatchSendOutcome.FAILED),
                        MailDraftBatchSendResult(thirdId, MailDraftBatchSendOutcome.NOT_STARTED),
                    ),
                )
            }
            model.sendBatch(mailBatchId, listOf(secondMailId, thirdId))
            advanceUntilIdle()
            assertTrue(fixture.reads.isEmpty())
            assertEquals(streamsBeforeSend + 1, fixture.batchReviewStreams.size)
            assertTrue(model.memberReview(secondMailId)?.summary?.needsReconnect == true)
            assertTrue(model.memberReview(thirdId)?.summary?.needsReconnect == true)
        }

    @Test
    fun streamRefreshPreservesTerminalRowsCachedSubjectsAndSkipsInFlightSingleWrite() =
        withFixture { fixture ->
            fixture.drafts[firstMailId] = mailDraft().copy(status = MailDraftStatus.SENT)
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            advanceUntilIdle()
            assertEquals(
                MailDraftStatus.SENT,
                model.memberReview(firstMailId)?.summary?.draftStatus,
            )
            assertEquals("Second", model.memberReview(secondMailId)?.summary?.subject)

            // Failed refresh items preserve terminal SENT rows and retain cached draft subjects.
            fixture.reviewStreamHandler = {
                flow {
                    emit(MailReviewItem(firstMailId, draft = null, failed = CanonicalTrue))
                    emit(MailReviewItem(secondMailId, draft = null, failed = CanonicalTrue))
                }
            }
            fixture.changes.emit(ChatChanges(resync = true))
            advanceUntilIdle()
            val firstAfterFailed = checkNotNull(model.memberReview(firstMailId))
            assertFalse(firstAfterFailed.failed)
            assertEquals(MailDraftStatus.SENT, firstAfterFailed.summary?.draftStatus)
            val secondAfterFailed = checkNotNull(model.memberReview(secondMailId))
            assertTrue(secondAfterFailed.failed)
            assertEquals("Second", secondAfterFailed.summary?.subject)
            assertFalse(secondAfterFailed.canSend)

            // Truncated refresh stream also preserves confirmed terminal SENT rows.
            fixture.reviewStreamHandler = { flow {} }
            fixture.changes.emit(ChatChanges(resync = true))
            advanceUntilIdle()
            assertFalse(checkNotNull(model.memberReview(firstMailId)).failed)
            assertEquals(
                MailDraftStatus.SENT,
                model.memberReview(firstMailId)?.summary?.draftStatus,
            )

            // Concurrent stream item arriving while single-draft send is in flight does not
            // overwrite the writing member or drop its in-flight state.
            fixture.reviewStreamHandler = null
            fixture.changes.emit(ChatChanges(resync = true))
            advanceUntilIdle()
            model.activate(listOf(secondMailId), reviewing = true)
            advanceUntilIdle()
            val loadedSecond = checkNotNull(model.state.value[secondMailId]?.draft)
            val sendStarted = CompletableDeferred<Unit>()
            val releaseSend = CompletableDeferred<Unit>()
            fixture.onSend = { draft ->
                sendStarted.complete(Unit)
                releaseSend.await()
                draft.copy(status = MailDraftStatus.SENT)
            }
            model.send(secondMailId, loadedSecond)
            runCurrent()
            sendStarted.await()
            assertEquals(MailDraftModel.Write.Send, model.memberReview(secondMailId)?.writing)

            val firstSummary = fixture.drafts.getValue(firstMailId).toReviewDraft()
            val concurrentStreamDone = CompletableDeferred<Unit>()
            fixture.reviewStreamHandler = {
                flow {
                    emit(MailReviewItem(firstMailId, firstSummary))
                    emit(MailReviewItem(secondMailId, draft = null, failed = CanonicalTrue))
                    concurrentStreamDone.complete(Unit)
                }
            }
            fixture.changes.emit(ChatChanges(resync = true))
            runCurrent()
            assertTrue(concurrentStreamDone.isCompleted)
            assertEquals(MailDraftModel.Write.Send, model.memberReview(secondMailId)?.writing)
            assertFalse(checkNotNull(model.memberReview(secondMailId)).failed)

            releaseSend.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                MailDraftStatus.SENT,
                model.memberReview(secondMailId)?.summary?.draftStatus,
            )
            assertNull(model.memberReview(secondMailId)?.writing)
        }

    @Test
    fun batchReviewStreamHandlesSessionFailureAndUnavailableResponseCleanly() =
        withFixture { fixture ->
            fixture.drafts[firstMailId] = mailDraft().copy(status = MailDraftStatus.SENT)
            fixture.onSessionFailure = {}
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            advanceUntilIdle()
            assertEquals("Release review", model.memberReview(firstMailId)?.summary?.subject)

            // 401 session failure clears cached summaries (including terminal rows) and reports.
            fixture.reviewStreamHandler = { flow { throw ApiFailure.Http(401, null, null, null) } }
            fixture.changes.emit(ChatChanges(resync = true))
            advanceUntilIdle()
            assertEquals(1, fixture.sessionFailures.size)
            assertNull(model.memberReview(firstMailId)?.summary)
            assertTrue(checkNotNull(model.memberReview(firstMailId)).failed)
            assertNull(model.memberReview(secondMailId)?.summary)

            // 404 on stream marks batch unavailable and clears member reviews.
            fixture.reviewStreamHandler = { flow { throw ApiFailure.Http(404, null, null, null) } }
            fixture.changes.emit(ChatChanges(resync = true))
            advanceUntilIdle()
            assertTrue(model.isBatchUnavailable(mailBatchId))
            assertTrue(model.batches.value[mailBatchId]?.unavailable == true)
            assertNull(model.batchMemberReviews.value[mailBatchId])
        }

    @Test
    fun timedOutQueuedDraftSkipsAutoRetryOnReviewEntryAndDeduplicatesCheckStatusAndRetry() =
        withFixture { fixture ->
            fixture.drafts[firstMailId] = mailDraft().copy(status = MailDraftStatus.QUEUED)
            val model = fixture.model
            model.activate(listOf(firstMailId))
            advanceUntilIdle()
            assertEquals(MailDraftStatus.QUEUED, model.state.value[firstMailId]?.draft?.status)

            // Refresh hitting 409 GMAIL_DRAFT_READ_TIMEOUT preserves the queued draft.
            fixture.readFailure = gmailTimeoutFailure()
            model.refresh(firstMailId)
            advanceUntilIdle()
            assertEquals(MailDraftStatus.QUEUED, model.state.value[firstMailId]?.draft?.status)
            assertEquals(
                MailDraftModel.Error.GmailReadTimeout,
                model.state.value[firstMailId]?.error,
            )

            // Opening review on a timed-out QUEUED draft does not silently auto-retry.
            val readsBeforeEntry = fixture.reads.size
            model.refreshOnReviewEntry(firstMailId)
            advanceUntilIdle()
            assertEquals(readsBeforeEntry, fixture.reads.size)

            // Starting checkStatus blocks retryTimedOutDraft until the check finishes.
            val checkStarted = CompletableDeferred<Unit>()
            val releaseCheck = CompletableDeferred<Unit>()
            fixture.beforeRead = {
                checkStarted.complete(Unit)
                releaseCheck.await()
            }
            model.checkStatus(firstMailId)
            runCurrent()
            checkStarted.await()
            assertTrue(firstMailId in model.checking.value)
            model.retryTimedOutDraft(firstMailId)
            runCurrent()
            assertFalse(firstMailId in model.retrying.value)
            releaseCheck.complete(Unit)
            advanceUntilIdle()
            assertEquals(readsBeforeEntry + 1, fixture.reads.size)

            // Starting retryTimedOutDraft blocks checkStatus until the retry finishes.
            val retryStarted = CompletableDeferred<Unit>()
            val releaseRetry = CompletableDeferred<Unit>()
            fixture.beforeRead = {
                retryStarted.complete(Unit)
                releaseRetry.await()
            }
            model.retryTimedOutDraft(firstMailId)
            runCurrent()
            retryStarted.await()
            assertTrue(firstMailId in model.retrying.value)
            model.checkStatus(firstMailId)
            runCurrent()
            assertFalse(firstMailId in model.checking.value)
            releaseRetry.complete(Unit)
            advanceUntilIdle()
            assertEquals(readsBeforeEntry + 2, fixture.reads.size)
        }

    @Test
    fun cachedDraftGmailReadTimeoutHidesWriteActionsAndBlocksWritesDuringRetry() =
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            advanceUntilIdle()
            val loaded = checkNotNull(model.state.value[firstMailId])
            assertTrue(loaded.showWriteActions)
            assertTrue(loaded.canSend)
            assertTrue(loaded.canDelete)

            // Refresh hitting Gmail read timeout preserves the draft but withholds write actions.
            fixture.readFailure = gmailTimeoutFailure()
            model.refresh(firstMailId)
            advanceUntilIdle()
            val timedOut = checkNotNull(model.state.value[firstMailId])
            assertEquals(loaded.draft, timedOut.draft)
            assertEquals(MailDraftModel.Error.GmailReadTimeout, timedOut.error)
            assertFalse(timedOut.showWriteActions)
            assertFalse(timedOut.canSend)
            assertFalse(timedOut.canDelete)

            model.send(firstMailId, checkNotNull(timedOut.draft))
            model.delete(firstMailId, checkNotNull(timedOut.draft))
            advanceUntilIdle()
            assertTrue(fixture.sends.isEmpty())
            assertTrue(fixture.deletes.isEmpty())

            // Writes remain blocked while manual retry is in flight, then recover on 200.
            val retryStarted = CompletableDeferred<Unit>()
            val releaseRetry = CompletableDeferred<Unit>()
            fixture.readFailure = null
            fixture.beforeRead = {
                retryStarted.complete(Unit)
                releaseRetry.await()
            }
            model.retryTimedOutDraft(firstMailId)
            runCurrent()
            retryStarted.await()
            assertTrue(firstMailId in model.retrying.value)
            model.send(firstMailId, checkNotNull(timedOut.draft))
            runCurrent()
            assertTrue(fixture.sends.isEmpty())

            releaseRetry.complete(Unit)
            advanceUntilIdle()
            val recovered = checkNotNull(model.state.value[firstMailId])
            assertNull(recovered.error)
            assertTrue(recovered.showWriteActions)
            assertTrue(recovered.canSend)
            assertTrue(recovered.canDelete)
        }

    private fun MailDraftModel.memberReview(id: String) =
        batchMemberReviews.value[mailBatchId]?.get(id)

    private fun gmailTimeoutFailure(): ApiFailure.Http =
        ApiFailure.Http(409, "GMAIL_DRAFT_READ_TIMEOUT", "Gmail took too long to respond.", null)

    private fun withFixture(block: suspend TestScope.(MailDraftModelTest.Fixture) -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                MailDraftModelTest.Fixture().use { block(it) }
            } finally {
                Dispatchers.resetMain()
            }
        }
}
