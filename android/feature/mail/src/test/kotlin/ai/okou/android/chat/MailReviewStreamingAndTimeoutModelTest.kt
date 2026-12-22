package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            val (retryStarted, releaseRetry) = fixture.holdReadGate()
            step { model.retryTimedOutDraft(firstMailId) }
            retryStarted.await()
            assertTrue(firstMailId in model.retrying.value)
            step { model.retryTimedOutDraft(firstMailId) }
            assertEquals(2, fixture.reads.size)

            // A repeated timeout settles cleanly back to GmailReadTimeout and re-enables retry.
            idle { releaseRetry.complete(Unit) }
            assertFalse(firstMailId in model.retrying.value)
            assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

            // Next retry returning 200 clears the timeout and populates the draft.
            fixture.beforeRead = {}
            fixture.readFailure = null
            idle { model.retryTimedOutDraft(firstMailId) }
            assertFalse(firstMailId in model.retrying.value)
            assertNull(errorOf(firstMailId))
            assertEquals("Release review", entryOf(firstMailId).draft?.subject)
            assertEquals(3, fixture.reads.size)
        }

    @Test
    fun nonTimeoutErrorsIgnoreManualRetryAndUnconfirmedWritePrecedesTimeout() = mailTest {
        fixture.readFailure = httpFailure(409, "OTHER_CONFLICT")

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

        val (pauseRetryStarted, pauseRetryGate) = fixture.holdReadGate()
        step { model.retryTimedOutDraft(firstMailId) }
        pauseRetryStarted.await()
        assertTrue(firstMailId in model.retrying.value)

        step { model.pauseDrafts(listOf(firstMailId)) }
        assertFalse(firstMailId in model.retrying.value)
        pauseRetryGate.complete(Unit)

        // Resuming with another timeout then deactivating while retrying also clears state.
        fixture.beforeRead = {}
        idle { model.observeDraftsResumed(listOf(firstMailId), refresh = true) }
        assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

        val (deactivateStarted, deactivateGate) = fixture.holdReadGate()
        step { model.retryTimedOutDraft(firstMailId) }
        deactivateStarted.await()
        assertTrue(firstMailId in model.retrying.value)

        step { deactivate(firstMailId) }
        assertFalse(firstMailId in model.retrying.value)
        assertNull(model.state.value[firstMailId])
        deactivateGate.complete(Unit)
    }

    @Test
    fun batchReviewStreamsProgressivelyWithoutEagerReadsAndIsolatesItemFailures() = mailTest {
        fixture[thirdMailId] = mailDraft("Third")
        val releaseSecond = CompletableDeferred<Unit>()
        fixture.reviewStreamHandler = {
            flow {
                // Case-insensitive match resolves canonical ID, and unknown IDs are ignored.
                emit(
                    MailReviewItem(
                        mailDraftId = firstMailId.uppercase(),
                        draft = fixture[firstMailId].toReviewDraft(),
                    ),
                )
                emit(MailReviewItem(mailDraftId = "unknown-draft-id", draft = null))
                releaseSecond.await()
                emit(MailReviewItem(mailDraftId = secondMailId, draft = null, failed = true))
                emit(MailReviewItem(mailDraftId = thirdMailId, draft = null))
            }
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
        fixture.reviewStreamHandler = {
            flow { emit(MailReviewItem(firstMailId, fixture[firstMailId].toReviewDraft())) }
        }
        idle { fixture.emitDraftChange(firstMailId) }
        val afterTruncatedRefresh = checkNotNull(model.batchMemberReviews.value[mailBatchId])
        assertTrue(afterTruncatedRefresh.getValue(thirdMailId).unavailable)
        assertFalse(afterTruncatedRefresh.getValue(thirdMailId).failed)
    }

    @Test
    fun truncatedAndErroredStreamsFailOnlyUndeliveredRowsAndCancelCleanlyOnPauseOrClose() =
        mailTest {
            // 1. Truncated stream (EOF after delivering firstMailId) fails only secondMailId.
            fixture.reviewStreamHandler = {
                flow { emit(MailReviewItem(firstMailId, fixture[firstMailId].toReviewDraft())) }
            }
            model.activateBatch(mailBatchId, reviewing = true)
            idle { model.observeBatchResumed(mailBatchId, refresh = false) }
            val afterTruncated = checkNotNull(model.batchMemberReviews.value[mailBatchId])
            assertTrue(afterTruncated.getValue(firstMailId).canSend)
            assertTrue(afterTruncated.getValue(secondMailId).failed)

            // 2. Mid-stream network error after delivering firstMailId fails only secondMailId.
            fixture.reviewStreamHandler = {
                flow {
                    emit(MailReviewItem(firstMailId, fixture[firstMailId].toReviewDraft()))
                    throw ApiFailure.Network(IOException("Stream dropped"))
                }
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
            val pausedStreamStarted = CompletableDeferred<Unit>()
            val pausedStreamGate = CompletableDeferred<Unit>()
            fixture.reviewStreamHandler = {
                flow {
                    emit(MailReviewItem(firstMailId, fixture[firstMailId].toReviewDraft()))
                    pausedStreamStarted.complete(Unit)
                    pausedStreamGate.await()
                    emit(MailReviewItem(secondMailId, fixture[secondMailId].toReviewDraft()))
                }
            }
            model.activateBatch(mailBatchId, reviewing = true)
            step { model.observeBatchResumed(mailBatchId, refresh = false) }
            pausedStreamStarted.await()
            step { model.pauseBatch(mailBatchId) }
            assertFalse(mailBatchId in model.batchReviewStreaming.value)
            assertNull(model.memberReview(secondMailId))
            pausedStreamGate.complete(Unit)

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
        val staleSnapshot = fixture[firstMailId].copy(subject = "Stale subject").toReviewDraft()
        idle {
            model.sendBatch(mailBatchId, listOf(firstMailId), mapOf(firstMailId to staleSnapshot))
        }
        assertTrue(fixture.batchSends.isEmpty())
        assertEquals(MailDraftModel.Error.ReviewChanged, model.memberReview(firstMailId)?.error)

        // Bulk send from streamed summary executes with zero GET /api/mail/drafts calls.
        model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
        model.toggleBatchSelection(mailBatchId, secondMailId, checked = true)
        idle {
            model.sendBatch(
                mailBatchId,
                listOf(firstMailId),
                mapOf(firstMailId to fixture[firstMailId].toReviewDraft()),
            )
        }
        assertEquals(listOf(listOf(firstMailId)), fixture.batchSends)
        assertEquals(1, batchResult().sent)
        assertEquals(MailDraftStatus.SENT, model.memberReview(firstMailId)?.summary?.status)
        assertEquals(setOf(secondMailId), model.batchReviews.value[mailBatchId]?.selectedIds)
        assertTrue(fixture.reads.isEmpty())

        // Bulk discard of Gmail draft from streamed summary also uses zero GET calls.
        idle {
            model.discardBatch(
                mailBatchId,
                listOf(secondMailId),
                mapOf(secondMailId to fixture[secondMailId].toReviewDraft()),
            )
        }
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
        fixture.reviewStreamHandler = {
            flow {
                emit(MailReviewItem(firstMailId, draft = null, failed = true))
                emit(MailReviewItem(secondMailId, draft = null, failed = true))
            }
        }
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        val firstAfterFailed = checkNotNull(model.memberReview(firstMailId))
        assertFalse(firstAfterFailed.failed)
        assertEquals(MailDraftStatus.SENT, firstAfterFailed.summary?.status)
        val secondAfterFailed = checkNotNull(model.memberReview(secondMailId))
        assertTrue(secondAfterFailed.failed)
        assertEquals("Second", secondAfterFailed.summary?.subject)
        assertFalse(secondAfterFailed.canSend)

        // Truncated refresh stream also preserves confirmed terminal SENT rows.
        fixture.reviewStreamHandler = { flow {} }
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertFalse(checkNotNull(model.memberReview(firstMailId)).failed)
        assertEquals(MailDraftStatus.SENT, model.memberReview(firstMailId)?.summary?.status)

        // Concurrent stream item arriving while single-draft send is in flight does not
        // overwrite the writing member or drop its in-flight state.
        fixture.reviewStreamHandler = null
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        activateReviewing(secondMailId)
        val loadedSecond = checkNotNull(entryOf(secondMailId).draft)
        val sendStarted = CompletableDeferred<Unit>()
        val releaseSend = CompletableDeferred<Unit>()
        fixture.onSend = { draft ->
            sendStarted.complete(Unit)
            releaseSend.await()
            draft.copy(status = MailDraftStatus.SENT)
        }
        step { model.send(secondMailId, loadedSecond) }
        sendStarted.await()
        assertEquals(MailDraftModel.Write.Send, model.memberReview(secondMailId)?.writing)

        val firstSummary = fixture[firstMailId].toReviewDraft()
        val concurrentStreamDone = CompletableDeferred<Unit>()
        fixture.reviewStreamHandler = {
            flow {
                emit(MailReviewItem(firstMailId, firstSummary))
                emit(MailReviewItem(secondMailId, draft = null, failed = true))
                concurrentStreamDone.complete(Unit)
            }
        }
        step { fixture.changes.emit(ChatChanges(resync = true)) }
        assertTrue(concurrentStreamDone.isCompleted)
        assertEquals(MailDraftModel.Write.Send, model.memberReview(secondMailId)?.writing)
        assertFalse(checkNotNull(model.memberReview(secondMailId)).failed)

        idle { releaseSend.complete(Unit) }
        assertEquals(MailDraftStatus.SENT, model.memberReview(secondMailId)?.summary?.status)
        assertNull(model.memberReview(secondMailId)?.writing)
    }

    @Test
    fun batchReviewStreamHandlesSessionFailureAndUnavailableResponseCleanly() = mailTest {
        fixture[firstMailId] = mailDraft().copy(status = MailDraftStatus.SENT)
        fixture.onSessionFailure = {}
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        assertEquals("Release review", model.memberReview(firstMailId)?.summary?.subject)

        // 401 session failure clears cached summaries (including terminal rows) and reports.
        fixture.reviewStreamHandler = { flow { throw httpFailure(401) } }
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals(1, fixture.sessionFailures.size)
        assertNull(model.memberReview(firstMailId)?.summary)
        assertTrue(checkNotNull(model.memberReview(firstMailId)).failed)
        assertNull(model.memberReview(secondMailId)?.summary)

        // 404 on stream marks batch unavailable and clears member reviews.
        fixture.reviewStreamHandler = { flow { throw httpFailure(404) } }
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
            val (checkStarted, releaseCheck) = fixture.holdReadGate()
            step { model.checkStatus(firstMailId) }
            checkStarted.await()
            assertTrue(firstMailId in model.checking.value)
            step { model.retryTimedOutDraft(firstMailId) }
            assertFalse(firstMailId in model.retrying.value)
            idle { releaseCheck.complete(Unit) }
            assertEquals(readsBeforeEntry + 1, fixture.reads.size)

            // Starting retryTimedOutDraft blocks checkStatus until the retry finishes.
            val (retryStarted, releaseRetry) = fixture.holdReadGate()
            step { model.retryTimedOutDraft(firstMailId) }
            retryStarted.await()
            assertTrue(firstMailId in model.retrying.value)
            step { model.checkStatus(firstMailId) }
            assertFalse(firstMailId in model.checking.value)
            idle { releaseRetry.complete(Unit) }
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
        val (retryStarted, releaseRetry) = fixture.holdReadGate()
        fixture.readFailure = null
        step { model.retryTimedOutDraft(firstMailId) }
        retryStarted.await()
        assertTrue(firstMailId in model.retrying.value)
        step { model.send(firstMailId, checkNotNull(timedOut.draft)) }
        assertTrue(fixture.sends.isEmpty())

        idle { releaseRetry.complete(Unit) }
        val recovered = entryOf(firstMailId)
        assertNull(recovered.error)
        assertTrue(recovered.showWriteActions)
        assertTrue(recovered.canSend)
        assertTrue(recovered.canDelete)
    }

    private val attachment =
        MailDraftAttachment(
            filename = "summary.txt",
            contentType = "text/plain",
            size = 128L,
            partId = "att-1",
        )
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
        val (readStarted, releaseRead) = fixture.holdReadGate()
        fixture[firstMailId] = mailDraft("Updated subject")
        step { fixture.emitDraftChange(firstMailId) }
        readStarted.await()
        assertEquals(readsAfterInitial + 1, fixture.reads.size)

        step { model.pauseDrafts(listOf(firstMailId)) }
        idle { releaseRead.complete(Unit) }
        assertEquals("Updated subject", entryOf(firstMailId).draft?.subject)

        // Pausing the last resumed observer cancels an in-flight read without evicting entry.
        val (pausedReadStarted, releasePausedRead) = fixture.holdReadGate()
        fixture[firstMailId] = mailDraft("Should wait until resume")
        step { fixture.emitDraftChange(firstMailId) }
        pausedReadStarted.await()

        step { model.pauseDrafts(listOf(firstMailId)) }
        // Entry remains mounted while paused, and invalidations do not launch new reads.
        assertEquals("Updated subject", entryOf(firstMailId).draft?.subject)
        val readsWhilePaused = fixture.reads.size
        fixture.beforeRead = {}
        idle { fixture.emitDraftChange(firstMailId) }
        assertEquals(readsWhilePaused, fixture.reads.size)
        assertEquals("Updated subject", entryOf(firstMailId).draft?.subject)

        // Resuming refreshes cleanly.
        idle { model.observeDraftsResumed(listOf(firstMailId), refresh = true) }
        assertEquals(readsWhilePaused + 1, fixture.reads.size)
        assertEquals("Should wait until resume", entryOf(firstMailId).draft?.subject)
        val _ = releasePausedRead.complete(Unit)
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
        assertEquals(draftWithAttachment, reviewOf(firstMailId)?.deleteConfirmation)
        model.dismissDeleteConfirmation(firstMailId)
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
        fixture.readFailure = httpFailure(404)
        activateReviewing(firstMailId)
        assertNull(reviewOf(firstMailId))
    }

    private fun MailTestScope.reviewOf(id: String) = model.draftReviews.value[id]

    private fun MailTestScope.firstBatchStatus() = batchDrafts().first().status

    private fun MailDraftModel.memberReview(id: String) =
        batchMemberReviews.value[mailBatchId]?.get(id)

    private fun gmailTimeoutFailure(): ApiFailure.Http =
        httpFailure(409, "GMAIL_DRAFT_READ_TIMEOUT", "Gmail took too long to respond.")
}
