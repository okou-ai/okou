package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.*
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class MailReviewStreamingAndTimeoutModelTest {
    @Test
    fun gmailDraftReadTimeoutMapsDedicatedErrorWithoutAutoRetryAndDeduplicatesInFlightRetries() =
        mailTest {
            fixture.readFailure = gmailTimeoutFailure()

            idle { model.activate(listOf(firstMailId)) }
            assertEquals(listOf(firstMailId), fixture.reads)
            assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))
            assertFalse(firstMailId in model.retrying.value)

            // Opening review does not silently auto-retry Gmail read timeouts.
            idle { model.refreshOnReviewEntry(firstMailId) }
            assertEquals(listOf(firstMailId), fixture.reads)

            // Repeated taps while a retry is in flight are deduplicated and share retrying state.
            withHeldRead({ model.retryTimedOutDraft(firstMailId) }) {
                assertTrue(firstMailId in model.retrying.value)
                step { model.retryTimedOutDraft(firstMailId) }
                assertEquals(2, fixture.reads.size)
            }
            // A repeated timeout settles cleanly back to GmailReadTimeout and re-enables retry.
            assertFalse(firstMailId in model.retrying.value)
            assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

            // Next retry returning 200 clears the timeout and populates the draft.
            fixture.readFailure = null
            idle { model.retryTimedOutDraft(firstMailId) }
            assertFalse(firstMailId in model.retrying.value)
            assertNull(errorOf(firstMailId))
            assertEquals("Release review", entryOf(firstMailId).draft?.subject)
            assertEquals(3, fixture.reads.size)
        }

    @Test
    fun nonTimeoutErrorsIgnoreManualRetryAndUnconfirmedWritePrecedesTimeout() = mailTest {
        fixture.readFailure = httpError(409, "OTHER_CONFLICT")

        idle { model.activate(listOf(firstMailId)) }
        assertEquals(MailDraftModel.Error.ReadFailed, errorOf(firstMailId))
        val readsBeforeRetry = fixture.reads.size
        idle { model.retryTimedOutDraft(firstMailId) }
        assertEquals(readsBeforeRetry, fixture.reads.size)
        assertFalse(firstMailId in model.retrying.value)

        // Load a draft, enter SendUnconfirmed, then hit 409 GMAIL_DRAFT_READ_TIMEOUT on
        // Check status -> SendUnconfirmed must take precedence over GmailReadTimeout.
        fixture.readFailure = null
        refreshIdle(firstMailId)
        val loaded = checkNotNull(entryOf(firstMailId).draft)
        fixture.onSend = { throw ApiFailure.Network(IOException("Lost send response")) }
        idle { model.send(firstMailId, loaded) }
        assertEquals(MailDraftModel.Error.SendUnconfirmed, errorOf(firstMailId))

        fixture.readFailure = gmailTimeoutFailure()
        idle { model.checkStatus(firstMailId) }
        assertEquals(MailDraftModel.Error.SendUnconfirmed, errorOf(firstMailId))
        val readsAfterCheck = fixture.reads.size
        idle { model.retryTimedOutDraft(firstMailId) }
        assertEquals(readsAfterCheck, fixture.reads.size)
    }

    @Test
    fun pausingOrDeactivatingDuringTimeoutRetryCancelsRequestAndClearsRetrying() = mailTest {
        fixture.readFailure = gmailTimeoutFailure()
        model.activate(listOf(firstMailId))
        idle { model.observeDraftsResumed(listOf(firstMailId), refresh = false) }

        withHeldRead({ model.retryTimedOutDraft(firstMailId) }, settle = false) {
            assertTrue(firstMailId in model.retrying.value)
            step { model.pauseDrafts(listOf(firstMailId)) }
            assertFalse(firstMailId in model.retrying.value)
        }

        // Resuming with another timeout then deactivating while retrying also clears state.
        idle { model.observeDraftsResumed(listOf(firstMailId), refresh = true) }
        assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

        withHeldRead({ model.retryTimedOutDraft(firstMailId) }, settle = false) {
            assertTrue(firstMailId in model.retrying.value)
            step { deactivate(firstMailId) }
            assertFalse(firstMailId in model.retrying.value)
            assertNull(model.state.value[firstMailId])
        }
    }

    @Test
    fun batchReviewStreamsProgressivelyWithoutEagerReadsAndIsolatesItemFailures() = mailTest {
        fixture[thirdMailId] = mailDraft("Third")
        val releaseSecond = CompletableDeferred<Unit>()
        streamFlow {
            // Case-insensitive match resolves canonical ID, and unknown IDs are ignored.
            emit(reviewItem(firstMailId, firstMailId.uppercase()))
            emit(MailReviewItem(mailDraftId = "unknown-draft-id", draft = null))
            releaseSecond.await()
            emit(MailReviewItem(mailDraftId = secondMailId, draft = null, failed = true))
            emit(MailReviewItem(mailDraftId = thirdMailId, draft = null))
        }
        step { model.activateBatch(mailBatchId, reviewing = true) }

        assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
        assertTrue(fixture.reads.isEmpty())
        assertTrue(mailBatchId in model.batchReviewStreaming.value)
        val firstRow = checkNotNull(model.memberReview(firstMailId))
        assertEquals("Release review", firstRow.summary?.subject)
        assertTrue(firstRow.canSend)
        assertNull(model.memberReview("unknown-draft-id"))

        idle { releaseSecond.complete(Unit) }

        assertFalse(mailBatchId in model.batchReviewStreaming.value)
        assertTrue(fixture.reads.isEmpty())
        val rows = checkNotNull(model.batchMemberReviews.value[mailBatchId])
        assertTrue(rows.getValue(firstMailId).canSend)
        assertTrue(rows.getValue(secondMailId).failed)
        assertFalse(rows.getValue(secondMailId).canSend)
        assertTrue(rows.getValue(thirdMailId).unavailable)
        assertFalse(rows.getValue(thirdMailId).canSend)

        // A truncated refresh stream preserves previously confirmed unavailable rows.
        streamItems(reviewItem(firstMailId))
        idle { fixture.emitDraftChange(firstMailId) }
        val afterTruncatedRefresh = checkNotNull(model.batchMemberReviews.value[mailBatchId])
        assertTrue(afterTruncatedRefresh.getValue(thirdMailId).unavailable)
        assertFalse(afterTruncatedRefresh.getValue(thirdMailId).failed)
    }

    @Test
    fun draftAccessLossIgnoresOnlyThatMemberOfAnOlderReviewStream() = mailTest {
        val release = CompletableDeferred<Unit>()
        val stale = reviewItem(firstMailId, firstMailId.uppercase())
        streamFlow {
            release.await()
            emit(stale)
            emit(reviewItem(secondMailId))
        }
        step { model.activateBatch(mailBatchId, reviewing = true) }
        assertTrue(mailBatchId in model.batchReviewStreaming.value)

        fixture.readFailure = httpError(404)
        activateReviewing(firstMailId)
        assertTrue(entryOf(firstMailId).unavailable)
        deactivate(firstMailId)
        idle { release.complete(Unit) }

        val denied = checkNotNull(model.memberReview(firstMailId))
        assertNull(denied.summary)
        assertTrue(denied.unavailable)
        assertFalse(denied.canSend)
        assertTrue(checkNotNull(model.memberReview(secondMailId)).canSend)

        fixture.readFailure = null
        fixture[firstMailId] = mailDraft("Restored")
        fixture.reviewStreamHandler = null
        idle { fixture.emitDraftChange(firstMailId) }
        assertEquals("Restored", model.memberReview(firstMailId)?.summary?.subject)
    }

    @Test
    fun truncatedAndErroredStreamsFailOnlyUndeliveredRowsAndCancelCleanlyOnPauseOrClose() =
        mailTest {
            // 1. Truncated stream (EOF after delivering firstMailId) fails only secondMailId.
            streamItems(reviewItem(firstMailId))
            model.activateBatch(mailBatchId, reviewing = true)
            idle { model.observeBatchResumed(mailBatchId, refresh = false) }
            val afterTruncated = checkNotNull(model.batchMemberReviews.value[mailBatchId])
            assertTrue(afterTruncated.getValue(firstMailId).canSend)
            assertTrue(afterTruncated.getValue(secondMailId).failed)

            // 2. Mid-stream network error after delivering firstMailId fails only secondMailId.
            streamFlow {
                emit(reviewItem(firstMailId))
                throw ApiFailure.Network(IOException("Stream dropped"))
            }
            idle { fixture.emitDraftChange(firstMailId) }
            val afterError = checkNotNull(model.batchMemberReviews.value[mailBatchId])
            assertTrue(afterError.getValue(firstMailId).canSend)
            assertTrue(afterError.getValue(secondMailId).failed)

            // 3. Pausing mid-stream cancels without marking undelivered rows failed; resuming
            // restarts cleanly.
            model.pauseBatch(mailBatchId)
            model.closeBatchReview(mailBatchId)
            model.deactivateBatch(mailBatchId)
            val pausedStreamBarrier = SuspendGate()
            streamFlow {
                emit(reviewItem(firstMailId))
                pausedStreamBarrier.hold()
                emit(reviewItem(secondMailId))
            }
            model.activateBatch(mailBatchId, reviewing = true)
            step { model.observeBatchResumed(mailBatchId, refresh = false) }
            pausedStreamBarrier.started.await()
            step { model.pauseBatch(mailBatchId) }
            assertFalse(mailBatchId in model.batchReviewStreaming.value)
            assertNull(model.memberReview(secondMailId))
            pausedStreamBarrier.release.complete(Unit)

            fixture.reviewStreamHandler = null
            idle { model.observeBatchResumed(mailBatchId, refresh = true) }
            assertTrue(model.memberReview(secondMailId)?.canSend == true)

            // 4. Closing batch review clears streamed summaries cleanly.
            model.closeBatchReview(mailBatchId)
            assertNull(model.batchMemberReviews.value[mailBatchId])
        }

    @Test
    fun bulkSendAndDiscardOperateFromStreamedSummariesWithoutEagerDetailReads() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        assertTrue(fixture.reads.isEmpty())

        // Stale reviewed snapshot mismatch is caught without calling sendBatch.
        sendReviewedBatch(
            firstMailId,
            fixture[firstMailId].copy(subject = "Stale subject").toReviewDraft(),
        )
        assertTrue(fixture.batchSends.isEmpty())
        assertEquals(MailDraftModel.Error.ReviewChanged, model.memberReview(firstMailId)?.error)

        // Bulk send from streamed summary executes with zero GET /api/mail/drafts calls.
        model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
        model.toggleBatchSelection(mailBatchId, secondMailId, checked = true)
        sendReviewedBatch(firstMailId)
        assertEquals(listOf(listOf(firstMailId)), fixture.batchSends)
        assertEquals(1, batchResult().sent)
        assertEquals(MailDraftStatus.SENT, model.memberReview(firstMailId)?.summary?.status)
        assertEquals(setOf(secondMailId), model.batchReviews.value[mailBatchId]?.selectedIds)
        assertTrue(fixture.reads.isEmpty())

        // Bulk discard of Gmail draft from streamed summary also uses zero GET calls.
        discardReviewedBatch(secondMailId)
        assertEquals(listOf(secondMailId), fixture.deletes)
        assertEquals(1, batchResult().discarded)
        assertEquals(MailDraftStatus.DELETED, model.memberReview(secondMailId)?.summary?.status)
        assertTrue(model.batchReviews.value[mailBatchId]?.selectedIds.orEmpty().isEmpty())
        assertTrue(fixture.reads.isEmpty())
        assertTrue(model.state.value.isEmpty())
    }

    @Test
    fun bulkDiscardOnStreamedOutlookDraftVerifiesPostDeleteWithoutPriorDetailRead() = mailTest {
        fixture.drafts.clear()
        fixture[firstMailId] = outlookDraft("Outlook summary")

        idle { model.activateBatch(mailBatchId, reviewing = true) }
        assertTrue(fixture.reads.isEmpty())

        // First attempt: Outlook acknowledges delete, but readback shows surviving draft.
        fixture.onDelete = { it }
        assertEquals(1, discardBatch(firstMailId).failed)
        assertEquals(listOf(firstMailId), fixture.deletes)
        assertEquals(listOf(firstMailId), fixture.reads)
        assertEquals(MailDraftModel.Error.WriteRejected, model.memberReview(firstMailId)?.error)
        assertTrue(model.state.value.isEmpty())

        // Second attempt: Outlook readback confirms DELETED cleanly.
        fixture.onDelete = {
            it.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
        }
        assertEquals(1, discardBatch(firstMailId).discarded)
        assertEquals(2, fixture.deletes.size)
        assertEquals(2, fixture.reads.size)
        assertEquals(MailDraftStatus.DELETED, model.memberReview(firstMailId)?.summary?.status)
        assertTrue(model.state.value.isEmpty())
    }

    @Test
    fun realtimeChangesAndFailedBulkSendRefreshStreamedRowsWithoutPerDraftGets() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val streamsAfterOpen = fixture.batchReviewStreams.size
        assertEquals(1, streamsAfterOpen)
        assertTrue(fixture.reads.isEmpty())

        // Realtime change refreshes batch and stream to deliver bounced sent status.
        fixture[firstMailId] =
            fixture[firstMailId].copy(status = MailDraftStatus.SENT, bounces = listOf(mailBounce))
        idle { fixture.emitDraftChange(firstMailId) }
        assertTrue(fixture.reads.isEmpty())
        assertEquals(streamsAfterOpen + 1, fixture.batchReviewStreams.size)
        val bouncedSummary = checkNotNull(model.memberReview(firstMailId)?.summary)
        assertEquals(MailDraftStatus.SENT, bouncedSummary.status)
        assertEquals(1, bouncedSummary.bounces?.size)

        // Bulk send returning FAILED + NOT_STARTED refreshes unopened sibling to RECONNECT
        // through a single batch review stream without per-draft GETs.
        fixture[thirdMailId] = mailDraft("Third")
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        val streamsBeforeSend = fixture.batchReviewStreams.size
        fixture.onSendBatch = {
            fixture[secondMailId] = fixture[secondMailId].asReconnect()
            fixture[thirdMailId] = fixture[thirdMailId].asReconnect()
            MailDraftBatchSendResponse(
                listOf(
                    sendResult(secondMailId, MailDraftBatchSendOutcome.FAILED),
                    sendResult(thirdMailId, MailDraftBatchSendOutcome.NOT_STARTED),
                ),
            )
        }
        sendBatch(secondMailId, thirdMailId)
        assertTrue(fixture.reads.isEmpty())
        assertEquals(streamsBeforeSend + 1, fixture.batchReviewStreams.size)
        assertTrue(model.memberReview(secondMailId)?.summary?.needsReconnect == true)
        assertTrue(model.memberReview(thirdMailId)?.summary?.needsReconnect == true)
    }

    @Test
    fun streamRefreshPreservesTerminalRowsCachedSubjectsAndSkipsInFlightSingleWrite() = mailTest {
        fixture[firstMailId] = mailDraft().copy(status = MailDraftStatus.SENT)
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        assertEquals(MailDraftStatus.SENT, model.memberReview(firstMailId)?.summary?.status)
        assertEquals("Second", model.memberReview(secondMailId)?.summary?.subject)

        // Failed refresh items preserve terminal SENT rows and retain cached draft subjects.
        val mailReviewItem = MailReviewItem(firstMailId, draft = null, failed = true)
        streamItems(mailReviewItem, MailReviewItem(secondMailId, draft = null, failed = true))
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        val firstAfterFailed = checkNotNull(model.memberReview(firstMailId))
        assertFalse(firstAfterFailed.failed)
        assertEquals(MailDraftStatus.SENT, firstAfterFailed.summary?.status)
        val secondAfterFailed = checkNotNull(model.memberReview(secondMailId))
        assertTrue(secondAfterFailed.failed)
        assertEquals("Second", secondAfterFailed.summary?.subject)
        assertFalse(secondAfterFailed.canSend)

        // Truncated refresh stream also preserves confirmed terminal SENT rows.
        streamItems()
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertFalse(checkNotNull(model.memberReview(firstMailId)).failed)
        assertEquals(MailDraftStatus.SENT, model.memberReview(firstMailId)?.summary?.status)

        // Concurrent stream item arriving while single-draft send is in flight does not
        // overwrite the writing member or drop its in-flight state.
        fixture.reviewStreamHandler = null
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        activateReviewing(secondMailId)
        val loadedSecond = checkNotNull(entryOf(secondMailId).draft)
        val sendGate = SuspendGate()
        fixture.onSend = { draft ->
            sendGate.hold()
            draft.copy(status = MailDraftStatus.SENT)
        }
        step { model.send(secondMailId, loadedSecond) }
        sendGate.started.await()
        assertEquals(MailDraftModel.Write.Send, model.memberReview(secondMailId)?.writing)

        val firstSummary = fixture[firstMailId].toReviewDraft()
        val concurrentStreamDone = CompletableDeferred<Unit>()
        streamFlow {
            emit(MailReviewItem(firstMailId, firstSummary))
            emit(MailReviewItem(secondMailId, draft = null, failed = true))
            concurrentStreamDone.complete(Unit)
        }
        step { fixture.changes.emit(ChatChanges(resync = true)) }
        assertTrue(concurrentStreamDone.isCompleted)
        assertEquals(MailDraftModel.Write.Send, model.memberReview(secondMailId)?.writing)
        assertFalse(checkNotNull(model.memberReview(secondMailId)).failed)

        idle { sendGate.release.complete(Unit) }
        assertEquals(MailDraftStatus.SENT, model.memberReview(secondMailId)?.summary?.status)
        assertNull(model.memberReview(secondMailId)?.writing)
    }

    @Test
    fun batchReviewStreamHandlesSessionFailureAndUnavailableResponseCleanly() = mailTest {
        fixture[firstMailId] = mailDraft().copy(status = MailDraftStatus.SENT)
        fixture.onSessionFailure = {}
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        assertEquals("Release review", model.memberReview(firstMailId)?.summary?.subject)

        // Session loss also clears a terminal row delivered before the failure and an old member.
        fixture.drafts.remove(secondMailId)
        streamFlow {
            emit(reviewItem(firstMailId))
            throw httpError(401)
        }
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals(1, fixture.sessionFailures.size)
        assertFalse(model.isBatchUnavailable(mailBatchId))
        assertNull(model.batches.value.getValue(mailBatchId).batch)
        assertNull(model.memberReview(firstMailId)?.summary)
        assertTrue(checkNotNull(model.memberReview(firstMailId)).failed)
        assertNull(model.memberReview(secondMailId))

        fixture.reviewStreamHandler = null
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals("Release review", model.memberReview(firstMailId)?.summary?.subject)

        // 404 on stream marks batch unavailable and clears member reviews.
        streamFlow { throw httpError(404) }
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertTrue(model.isBatchUnavailable(mailBatchId))
        assertTrue(model.batches.value[mailBatchId]?.unavailable == true)
        assertNull(model.batchMemberReviews.value[mailBatchId])
    }

    @Test
    fun timedOutQueuedDraftSkipsAutoRetryOnReviewEntryAndDeduplicatesCheckStatusAndRetry() =
        mailTest {
            fixture[firstMailId] = mailDraft().copy(status = MailDraftStatus.QUEUED)
            idle { model.activate(listOf(firstMailId)) }
            assertEquals(MailDraftStatus.QUEUED, statusOf(firstMailId))

            // Refresh hitting 409 GMAIL_DRAFT_READ_TIMEOUT preserves the queued draft.
            fixture.readFailure = gmailTimeoutFailure()
            refreshIdle(firstMailId)
            assertEquals(MailDraftStatus.QUEUED, statusOf(firstMailId))
            assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

            // Opening review on a timed-out QUEUED draft does not silently auto-retry.
            val readsBeforeEntry = fixture.reads.size
            idle { model.refreshOnReviewEntry(firstMailId) }
            assertEquals(readsBeforeEntry, fixture.reads.size)

            // Starting checkStatus blocks retryTimedOutDraft until the check finishes.
            withHeldRead({ model.checkStatus(firstMailId) }) {
                assertTrue(firstMailId in model.checking.value)
                step { model.retryTimedOutDraft(firstMailId) }
                assertFalse(firstMailId in model.retrying.value)
            }
            assertEquals(readsBeforeEntry + 1, fixture.reads.size)

            // Starting retryTimedOutDraft blocks checkStatus until the retry finishes.
            withHeldRead({ model.retryTimedOutDraft(firstMailId) }) {
                assertTrue(firstMailId in model.retrying.value)
                step { model.checkStatus(firstMailId) }
                assertFalse(firstMailId in model.checking.value)
            }
            assertEquals(readsBeforeEntry + 2, fixture.reads.size)
        }

    @Test
    fun cachedDraftGmailReadTimeoutHidesWriteActionsAndBlocksWritesDuringRetry() = mailTest {
        idle { model.activate(listOf(firstMailId)) }
        val loaded = entryOf(firstMailId)
        assertTrue(loaded.showWriteActions)
        assertTrue(loaded.canSend)
        assertTrue(loaded.canDelete)

        // Refresh hitting Gmail read timeout preserves the draft but withholds write actions.
        fixture.readFailure = gmailTimeoutFailure()
        refreshIdle(firstMailId)
        val timedOut = entryOf(firstMailId)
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
        fixture.readFailure = null
        withHeldRead({ model.retryTimedOutDraft(firstMailId) }) {
            assertTrue(firstMailId in model.retrying.value)
            step { model.send(firstMailId, checkNotNull(timedOut.draft)) }
            assertTrue(fixture.sends.isEmpty())
        }
        val recovered = entryOf(firstMailId)
        assertNull(recovered.error)
        assertTrue(recovered.showWriteActions)
        assertTrue(recovered.canSend)
        assertTrue(recovered.canDelete)
    }

    private val attachment = MailDraftAttachment("summary.txt", "text/plain", 128L, "att-1")
    private val draftWithAttachment = mailDraft().copy(attachments = listOf(attachment))

    @Test
    fun pausingDraftsCancelsInFlightReadWithoutEvictingAndHonorsMultiObserverRefCount() = mailTest {
        model.activate(listOf(firstMailId))
        model.observeDraftsResumed(listOf(firstMailId), refresh = false)
        runCurrent()
        assertEquals("Release review", entryOf(firstMailId).draft?.subject)
        val readsAfterInitial = fixture.reads.size

        // A second resumed observer keeps the draft active when the first pauses.
        model.activate(listOf(firstMailId))
        model.observeDraftsResumed(listOf(firstMailId), refresh = false)
        fixture[firstMailId] = mailDraft("Updated subject")
        withHeldRead({ fixture.emitDraftChange(firstMailId) }) {
            assertEquals(readsAfterInitial + 1, fixture.reads.size)
            step { model.pauseDrafts(listOf(firstMailId)) }
        }
        assertEquals("Updated subject", entryOf(firstMailId).draft?.subject)

        // Pausing the last resumed observer cancels an in-flight read without evicting entry.
        fixture[firstMailId] = mailDraft("Should wait until resume")
        withHeldRead({ fixture.emitDraftChange(firstMailId) }, settle = false) {
            step { model.pauseDrafts(listOf(firstMailId)) }
            // Entry remains mounted while paused, and invalidations do not launch new reads.
            assertEquals("Updated subject", entryOf(firstMailId).draft?.subject)
        }
        val readsWhilePaused = fixture.reads.size
        idle { fixture.emitDraftChange(firstMailId) }
        assertEquals(readsWhilePaused, fixture.reads.size)
        assertEquals("Updated subject", entryOf(firstMailId).draft?.subject)

        // Resuming refreshes cleanly.
        idle { model.observeDraftsResumed(listOf(firstMailId), refresh = true) }
        assertEquals(readsWhilePaused + 1, fixture.reads.size)
        assertEquals("Should wait until resume", entryOf(firstMailId).draft?.subject)
    }

    @Test
    fun pausingBatchCancelsInFlightReadWithoutEvictingAndResumesCleanly() = mailTest {
        model.activateBatch(mailBatchId)
        model.observeBatchResumed(mailBatchId, refresh = false)
        runCurrent()
        assertEquals(MailDraftStatus.DRAFT, firstBatchStatus())

        val (readStarted, releaseRead) = fixture.holdBatchGate()
        fixture[firstMailId] = fixture[firstMailId].copy(status = MailDraftStatus.SENT)
        step { fixture.emitDraftChange(firstMailId) }
        readStarted.await()

        step { model.pauseBatch(mailBatchId) }
        assertEquals(MailDraftStatus.DRAFT, firstBatchStatus())
        val readsWhilePaused = fixture.batchReads.size
        fixture.beforeBatch = {}
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals(readsWhilePaused, fixture.batchReads.size)

        idle { model.observeBatchResumed(mailBatchId, refresh = true) }
        assertEquals(readsWhilePaused + 1, fixture.batchReads.size)
        assertEquals(MailDraftStatus.SENT, firstBatchStatus())
        val _ = releaseRead.complete(Unit)
    }

    @Test
    fun draftReviewStateHoistsDeleteConfirmationAndReconcilesAttachmentPreview() = mailTest {
        fixture[firstMailId] = draftWithAttachment
        model.activateBatch(mailBatchId, reviewing = true)
        activateReviewing(firstMailId, secondMailId)

        // Delete confirmation hoists in model and clears on dismiss or delete.
        model.openDeleteConfirmation(firstMailId, draftWithAttachment)
        val dialog = checkNotNull(reviewOf(firstMailId)?.deleteConfirmation)
        assertEquals(draftWithAttachment, dialog.draft)
        model.answerDeleteConfirmation(firstMailId, dialog, confirmed = false)
        assertNull(reviewOf(firstMailId))

        // Attachment preview clears automatically when draft requires reconnect.
        model.openAttachmentPreview(firstMailId, attachment)
        assertEquals(attachment, reviewOf(firstMailId)?.attachmentPreview)
        fixture[firstMailId] = draftWithAttachment.asReconnect()
        refreshIdle(firstMailId)
        assertNull(reviewOf(firstMailId))

        // Attachment preview clears when the attachment is removed on refresh.
        fixture[firstMailId] = draftWithAttachment
        refreshIdle(firstMailId)
        model.openAttachmentPreview(firstMailId, attachment)
        assertEquals(attachment, reviewOf(firstMailId)?.attachmentPreview)
        fixture[firstMailId] = draftWithAttachment.copy(attachments = emptyList())
        refreshIdle(firstMailId)
        assertNull(reviewOf(firstMailId))

        // Switching batch draft or closing draft/batch review clears hoisted review state.
        fixture[firstMailId] = draftWithAttachment
        refreshIdle(firstMailId)
        model.selectBatchDraft(mailBatchId, firstMailId)
        model.openDeleteConfirmation(firstMailId, draftWithAttachment)
        model.openAttachmentPreview(firstMailId, attachment)
        model.selectBatchDraft(mailBatchId, secondMailId)
        assertNull(reviewOf(firstMailId))

        model.openDeleteConfirmation(secondMailId, fixture[secondMailId])
        model.closeBatchReview(mailBatchId)
        assertNull(reviewOf(secondMailId))

        // Deleting clears deleteConfirmation and attachmentPreview synchronously on success.
        model.openDeleteConfirmation(firstMailId, draftWithAttachment)
        model.openAttachmentPreview(firstMailId, attachment)
        idle { model.delete(firstMailId, draftWithAttachment) }
        assertNull(reviewOf(firstMailId))
        assertEquals(MailDraftStatus.DELETED, statusOf(firstMailId))

        // closeAllDraftReviews clears remaining review entries across drafts.
        model.openDeleteConfirmation(secondMailId, fixture[secondMailId])
        model.closeAllDraftReviews()
        assertEquals(emptyMap<String, MailDraftModel.DraftReviewState>(), model.draftReviews.value)
    }

    @Test
    fun attachmentPreviewSurvivesDraftDeactivationDuringBatchRefreshUntilReload() = mailTest {
        fixture[firstMailId] = draftWithAttachment
        model.activateBatch(mailBatchId, reviewing = true)
        activateReviewing(firstMailId)
        model.selectBatchDraft(mailBatchId, firstMailId)
        model.openAttachmentPreview(firstMailId, attachment)
        assertEquals(attachment, reviewOf(firstMailId)?.attachmentPreview)

        // Simulate panel recreation: draft entry is evicted before the batch refreshes.
        deactivate(firstMailId)
        assertNull(model.state.value[firstMailId])
        idle { model.observeBatchResumed(mailBatchId, refresh = true) }
        assertEquals(attachment, reviewOf(firstMailId)?.attachmentPreview)

        // Reloading the draft with the attachment intact preserves the preview.
        activateReviewing(firstMailId)
        assertEquals(attachment, reviewOf(firstMailId)?.attachmentPreview)

        // If the batch reports the member deleted while the draft entry is unloaded,
        // attachmentPreview clears immediately without waiting for a draft reload.
        deactivate(firstMailId)
        assertNull(model.state.value[firstMailId])
        fixture[firstMailId] =
            draftWithAttachment.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
        idle { model.observeBatchResumed(mailBatchId, refresh = true) }
        assertNull(reviewOf(firstMailId))

        // If the draft reloads as HTTP 404 (unavailable), attachmentPreview clears immediately.
        fixture[firstMailId] = draftWithAttachment
        activateReviewing(firstMailId)
        model.openAttachmentPreview(firstMailId, attachment)
        deactivate(firstMailId)
        fixture.readFailure = httpError(404)
        activateReviewing(firstMailId)
        assertNull(reviewOf(firstMailId))
    }

    @Test
    fun batchReviewReplayPreservesOrderTerminalStatusBouncesAndSelectionAcrossMixedEvents() =
        mailTest {
            val pageIds = (1..25).map { i -> "00000000-0000-4000-8000-%012d".format(i) }
            val terminalId = pageIds[0]
            val statusChangedBounceId = pageIds[1]
            val preSelectedKeptId = pageIds[21]
            val preSelectedPrunedId = pageIds[22]
            val failedId = pageIds[23]
            val unavailableId = pageIds[24]

            fixture.drafts.clear()
            for ((index, id) in pageIds.withIndex()) {
                fixture[id] =
                    when (id) {
                        terminalId -> mailDraft("Already sent").copy(status = MailDraftStatus.SENT)
                        else -> mailDraft("Batch draft ${index + 1}")
                    }
            }
            val releaseTail = CompletableDeferred<Unit>()
            streamFlow {
                // Out-of-order + mixed-case delivery: page 2 eligible draft arrives first.
                emit(reviewItem(preSelectedKeptId, preSelectedKeptId.uppercase()))
                // Duplicate identical delivery must keep the same summary cleanly.
                emit(reviewItem(preSelectedKeptId, preSelectedKeptId))
                emit(reviewItem(statusChangedBounceId))
                emit(reviewItem(preSelectedPrunedId))
                // Stale DRAFT summary for a terminal SENT row must preserve SENT.
                emit(
                    MailReviewItem(
                        terminalId.uppercase(),
                        mailDraft("Stale draft copy").toReviewDraft(),
                    ),
                )
                releaseTail.await()
                // Provider-side status transition to SENT with bounce updates batch member status
                // and prunes the now-terminal draft from active selection.
                emit(
                    MailReviewItem(
                        statusChangedBounceId.uppercase(),
                        mailDraft("Bounced after send")
                            .copy(status = MailDraftStatus.SENT, bounces = listOf(mailBounce))
                            .toReviewDraft(),
                    ),
                )
                // Duplicate with updated subject publishes the newer summary.
                emit(
                    MailReviewItem(
                        preSelectedKeptId.uppercase(),
                        mailDraft("Updated page 2 draft").toReviewDraft(),
                    ),
                )
                // Selected draft that turns unavailable is pruned from selection.
                emit(MailReviewItem(preSelectedPrunedId.uppercase(), draft = null))
                emit(MailReviewItem(failedId, draft = null, failed = true))
                emit(MailReviewItem(unavailableId, draft = null))
                emit(MailReviewItem("unknown-id", draft = null))
                // Deliver remaining page 1 & page 2 drafts in reverse order with unchanged DRAFT
                // status.
                for (id in pageIds.reversed()) {
                    if (
                        id !in
                            setOf(
                                terminalId,
                                statusChangedBounceId,
                                preSelectedKeptId,
                                preSelectedPrunedId,
                                failedId,
                                unavailableId,
                            )
                    ) {
                        emit(reviewItem(id, id.uppercase()))
                    }
                }
            }

            step { model.activateBatch(mailBatchId, reviewing = true) }
            assertTrue(mailBatchId in model.batchReviewStreaming.value)
            // Pre-select drafts across pages while the stream is still in flight.
            model.toggleBatchSelection(mailBatchId, statusChangedBounceId, checked = true)
            model.toggleBatchSelection(mailBatchId, preSelectedKeptId, checked = true)
            model.toggleBatchSelection(mailBatchId, preSelectedPrunedId, checked = true)
            assertEquals(
                setOf(statusChangedBounceId, preSelectedKeptId, preSelectedPrunedId),
                model.batchReviews.value[mailBatchId]?.selectedIds,
            )

            idle { releaseTail.complete(Unit) }

            assertFalse(mailBatchId in model.batchReviewStreaming.value)
            assertTrue(fixture.reads.isEmpty())
            assertEquals(pageIds, batchDrafts().map { it.mailDraftId })

            val membersById = batchDrafts().associateBy { it.mailDraftId }
            assertEquals(MailDraftStatus.SENT, membersById.getValue(terminalId).status)
            assertEquals(
                MailDraftStatus.SENT,
                membersById
                    .getValue(terminalId)
                    .effectiveReviewStatus(model.memberReview(terminalId)?.summary),
            )
            assertEquals(MailDraftStatus.SENT, membersById.getValue(statusChangedBounceId).status)
            assertEquals(true, membersById.getValue(statusChangedBounceId).bounced)
            assertEquals(1, model.memberReview(statusChangedBounceId)?.summary?.bounces?.size)

            assertEquals(
                "Updated page 2 draft",
                model.memberReview(preSelectedKeptId)?.summary?.subject,
            )
            assertTrue(model.memberReview(preSelectedKeptId)?.canSend == true)
            assertTrue(model.memberReview(preSelectedPrunedId)?.unavailable == true)
            assertTrue(model.memberReview(failedId)?.failed == true)
            assertTrue(model.memberReview(unavailableId)?.unavailable == true)
            assertNull(model.memberReview("unknown-id"))

            // Cross-page eligible selection survived while terminal and unavailable rows pruned.
            assertEquals(
                setOf(preSelectedKeptId),
                model.batchReviews.value[mailBatchId]?.selectedIds,
            )
        }

    @Test
    fun unchangedSentStreamItemStillRequestsPendingDetailRefreshWhenBatchKnowsBounce() = mailTest {
        val sentWithoutBounce = mailDraft("Already sent").copy(status = MailDraftStatus.SENT)
        val sentWithBounce = sentWithoutBounce.copy(bounces = listOf(mailBounce))
        fixture[firstMailId] = sentWithoutBounce
        streamItems(
            MailReviewItem(firstMailId.uppercase(), sentWithoutBounce.toReviewDraft()),
            reviewItem(secondMailId),
        )

        withHeldRead({ model.activate(listOf(firstMailId)) }) {
            assertEquals(listOf(firstMailId), fixture.reads)
            // The batch knows about the bounce, while the in-flight detail read and streamed
            // summary still carry unchanged SENT without bounces.
            fixture[firstMailId] = sentWithBounce
            step { model.activateBatch(mailBatchId, reviewing = true) }
            assertEquals(true, batchDrafts().first { it.mailDraftId == firstMailId }.bounced)
        }

        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        assertEquals(listOf(mailBounce), bouncesOf(firstMailId))
    }

    @Test
    fun batchReviewCancellationAndReopenReplaysMultiPageBatchWithoutEagerReads() = mailTest {
        val pageIds = (1..24).map { i -> "00000000-0000-4000-8000-%012d".format(i) }
        fixture.drafts.clear()
        for ((index, id) in pageIds.withIndex()) {
            fixture[id] = mailDraft("Draft ${index + 1}")
        }
        val midStreamGate = SuspendGate()
        var streamCalls = 0
        streamFlow {
            streamCalls++
            if (streamCalls == 1) {
                for (id in pageIds.take(5).reversed()) {
                    emit(reviewItem(id, id.uppercase()))
                }
                midStreamGate.hold()
                for (id in pageIds.drop(5)) {
                    emit(reviewItem(id))
                }
            } else {
                for (id in pageIds.reversed()) {
                    emit(reviewItem(id, id.uppercase()))
                }
            }
        }

        step { model.activateBatch(mailBatchId, reviewing = true) }
        midStreamGate.started.await()
        assertEquals(5, model.batchMemberReviews.value[mailBatchId]?.size)
        assertTrue(fixture.reads.isEmpty())

        // Closing mid-stream cancels collection and clears streamed state cleanly.
        step { model.closeBatchReview(mailBatchId) }
        midStreamGate.release.complete(Unit)
        assertFalse(mailBatchId in model.batchReviewStreaming.value)
        assertNull(model.batchMemberReviews.value[mailBatchId])

        // Reopening streams all 24 rows in stored order with full selection eligibility and no GET.
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        assertEquals(2, streamCalls)
        assertEquals(pageIds, batchDrafts().map { it.mailDraftId })
        assertEquals(24, model.batchMemberReviews.value[mailBatchId]?.size)
        assertTrue(pageIds.all { model.memberReview(it)?.canSend == true })
        assertTrue(fixture.reads.isEmpty())
    }

    private fun MailTestScope.reviewItem(id: String, draftId: String = id) =
        MailReviewItem(draftId, fixture[id].toReviewDraft())

    private fun MailTestScope.streamFlow(block: suspend FlowCollector<MailReviewItem>.() -> Unit) {
        fixture.reviewStreamHandler = { flow(block) }
    }

    private fun MailTestScope.streamItems(vararg items: MailReviewItem) = streamFlow {
        for (item in items) emit(item)
    }

    private suspend fun MailTestScope.sendReviewedBatch(
        id: String,
        snapshot: MailReviewDraft = fixture[id].toReviewDraft(),
    ) = idle { model.sendBatch(mailBatchId, listOf(id), mapOf(id to snapshot)) }

    private suspend fun MailTestScope.discardReviewedBatch(id: String) = idle {
        model.discardBatch(mailBatchId, listOf(id), mapOf(id to fixture[id].toReviewDraft()))
    }

    private fun MailTestScope.reviewOf(id: String) = model.draftReviews.value[id]

    private fun MailTestScope.firstBatchStatus() = batchDrafts().first().status

    private fun MailDraftModel.memberReview(id: String) =
        batchMemberReviews.value[mailBatchId]?.get(id)

    private fun gmailTimeoutFailure(): ApiFailure.Http =
        httpError(409, "GMAIL_DRAFT_READ_TIMEOUT", message = "Gmail took too long to respond.")
}
