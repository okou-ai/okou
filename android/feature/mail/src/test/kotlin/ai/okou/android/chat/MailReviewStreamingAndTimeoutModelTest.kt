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

            val ids = listOf(firstMailId)
            withHeldRead({
                model.activate(ids)
                model.observeDraftsResumed(ids, refresh = false)
            }) {
                step { fixture.changes.emit(ChatChanges(resync = true)) }
            }
            assertEquals(listOf(firstMailId), fixture.reads)
            assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))
            assertFalse(firstMailId in model.retrying.value)

            // A timeout waits for the user's retry across review entry and foreground resync.
            idle { model.refreshOnReviewEntry(firstMailId) }
            model.pauseDrafts(ids)
            idle { model.observeDraftsResumed(ids, refresh = true) }
            idle { fixture.changes.emit(ChatChanges(resync = true)) }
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
    fun aPausedTimeoutIgnoresUnrelatedChangesAndClearsDeniedContent() = mailTest {
        val ids = listOf(firstMailId)
        activate(firstMailId)
        model.observeDraftsResumed(ids, refresh = false)
        fixture.readFailure = gmailTimeoutFailure()
        refreshIdle(firstMailId)
        assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

        model.pauseDrafts(ids)
        step { fixture.emitDraftChange(secondMailId) }
        step { fixture.changes.emit(ChatChanges(resync = true)) }
        idle { model.observeDraftsResumed(ids, refresh = true) }
        assertEquals(2, fixture.reads.size)

        model.pauseDrafts(ids)
        fixture.readFailure = httpError(404)
        step { fixture.changes.emit(ChatChanges(mailConnectorSlugs = setOf("gmail"))) }
        assertNotNull(entryOf(firstMailId).draft)
        idle { model.observeDraftsResumed(ids, refresh = true) }
        assertEquals(3, fixture.reads.size)
        assertTrue(entryOf(firstMailId).unavailable)
        assertNull(entryOf(firstMailId).draft)
    }

    @Test
    fun aPausedChangeIsConsumedOnceEvenIfTheNextReadTimesOut() {
        val sibling = ChatChanges(mailDraftIds = setOf(secondMailId))
        val changes =
            listOf(
                ChatChanges(mailDraftIds = setOf(firstMailId)),
                ChatChanges(mailConnectorSlugs = setOf("gmail")),
                sibling,
            )
        for (change in changes) {
            mailTest {
                val ids = listOf(firstMailId)
                if (change == sibling) activateWithBatch(firstMailId, reviewingBatch = true)
                else activate(firstMailId)
                model.observeDraftsResumed(ids, refresh = false)
                fixture.readFailure = gmailTimeoutFailure()
                refreshIdle(firstMailId)
                model.pauseDrafts(ids)

                // Only the batch header names the changed draft for a sibling notification.
                fixture[firstMailId] = mailDraft("First change")
                repeat(2) { step { fixture.changes.emit(change) } }
                assertEquals(2, fixture.reads.size)
                idle { model.observeDraftsResumed(ids, refresh = false) }
                assertEquals(3, fixture.reads.size)
                assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

                model.pauseDrafts(ids)
                idle { model.observeDraftsResumed(ids, refresh = true) }
                idle { fixture.changes.emit(ChatChanges(resync = true)) }
                assertEquals(3, fixture.reads.size)

                fixture.readFailure = null
                fixture[firstMailId] = mailDraft("Next change")
                idle { fixture.changes.emit(change) }
                assertEquals(4, fixture.reads.size)
                assertEditable(firstMailId, fixture[firstMailId])
            }
        }
    }

    @Test
    fun reconnectRefreshSurvivesAPauseAfterAGmailTimeout() {
        for (alreadyPaused in listOf(false, true)) {
            mailTest {
                val ids = listOf(firstMailId)
                fixture[firstMailId] = mailDraft().asReconnect()
                activate(firstMailId)
                model.observeDraftsResumed(ids, refresh = false)
                fixture.readFailure = gmailTimeoutFailure()
                idle { fixture.changes.emit(ChatChanges(mailConnectorSlugs = setOf("gmail"))) }
                assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))
                idle { model.dismissReconnectSheet(firstMailId) }
                assertEquals(2, fixture.reads.size)

                // The reconnect host refreshes this draft once it verifies the account.
                val ready = mailDraft("Reconnected")
                fixture[firstMailId] = ready
                fixture.readFailure = null
                if (alreadyPaused) {
                    model.pauseDrafts(ids)
                    step { model.onDraftChanged(firstMailId) }
                } else {
                    withHeldRead({ model.onDraftChanged(firstMailId) }) { model.pauseDrafts(ids) }
                }
                val beforeResume = if (alreadyPaused) 2 else 3
                assertEquals(beforeResume, fixture.reads.size)
                idle { model.observeDraftsResumed(ids, refresh = true) }
                assertEquals(beforeResume + 1, fixture.reads.size)
                assertEditable(firstMailId, ready)
            }
        }
    }

    @Test
    fun aBatchChangeWhilePausedRefreshesTheTimedOutDetailOnceOnReturn() {
        for (reviewing in listOf(false, true)) {
            mailTest {
                val ids = listOf(firstMailId)
                activateWithBatch(firstMailId, reviewingBatch = reviewing)
                model.observeDraftsResumed(ids, refresh = false)
                fixture.readFailure = gmailTimeoutFailure()
                refreshIdle(firstMailId)
                model.pauseDrafts(ids)

                // A sibling notification refreshes the batch, without naming the paused draft.
                val latest =
                    if (reviewing) mailDraft("Updated subject")
                    else fixture[firstMailId].copy(status = MailDraftStatus.SENT)
                fixture[firstMailId] = latest
                fixture.readFailure = null
                idle { fixture.emitDraftChange(secondMailId) }
                assertEquals(2, fixture.reads.size)
                assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

                idle { model.observeDraftsResumed(ids, refresh = true) }
                assertEquals(3, fixture.reads.size)
                assertEquals(latest, entryOf(firstMailId).draft)
                assertNull(errorOf(firstMailId))
            }
        }
    }

    @Test
    fun changedRecipientsThatDismissBatchConfirmationRefreshThePausedDetail() = mailTest {
        val ids = listOf(firstMailId)
        activateWithBatch(firstMailId, reviewingBatch = true)
        model.observeDraftsResumed(ids, refresh = false)
        fixture.readFailure = gmailTimeoutFailure()
        refreshIdle(firstMailId)
        model.pauseDrafts(ids)

        val original = fixture[firstMailId]
        model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
        model.openBatchConfirmation(
            mailBatchId,
            MailDraftModel.Write.Send,
            listOf(firstMailId to original.toReviewDraft()),
        )
        val dialog = checkNotNull(model.batchReviews.value.getValue(mailBatchId).dialog)
        val revised = original.copy(to = listOf("updated@example.com"))
        fixture[firstMailId] = revised
        fixture.readFailure = null
        idle { fixture.emitDraftChange(secondMailId) }
        assertNull(model.batchReviews.value.getValue(mailBatchId).dialog)
        assertEquals(revised.toReviewDraft(), model.memberReview(firstMailId)?.summary)
        idle { model.confirmBatch(mailBatchId, dialog) }
        assertTrue(fixture.batchSends.isEmpty())
        assertTrue(fixture.sends.isEmpty())
        assertEquals(2, fixture.reads.size)
        assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

        idle { model.observeDraftsResumed(ids, refresh = true) }
        assertEquals(3, fixture.reads.size)
        assertEditable(firstMailId, revised)
    }

    @Test
    fun repeatingTheSameBatchChangeCannotRetryANewGmailTimeout() = mailTest {
        activateWithBatch(firstMailId, reviewingBatch = true)
        fixture.readFailure = gmailTimeoutFailure()
        refreshIdle(firstMailId)

        fixture[firstMailId] = fixture[firstMailId].copy(status = MailDraftStatus.SENT)
        idle { fixture.emitDraftChange(secondMailId) }
        assertEquals(MailDraftStatus.SENT, model.memberReview(firstMailId)?.summary?.status)
        assertEquals(3, fixture.reads.size)
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals(3, fixture.reads.size)
        assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

        fixture.readFailure = null
        idle { model.retryTimedOutDraft(firstMailId) }
        assertEquals(4, fixture.reads.size)
        assertStatusClean(firstMailId, MailDraftStatus.SENT)
    }

    @Test
    fun interruptedManualReadsNeedAnotherTapUnlessMailChanged() {
        for (checkStatus in listOf(false, true)) {
            mailTest {
                val ids = listOf(firstMailId)
                val request = if (checkStatus) model::checkStatus else model::retryTimedOutDraft
                fixture.readFailure = gmailTimeoutFailure()
                activate(firstMailId)
                model.observeDraftsResumed(ids, refresh = false)
                fixture.readFailure = null
                withHeldRead({ request(firstMailId) }) { model.pauseDrafts(ids) }
                idle { model.observeDraftsResumed(ids, refresh = true) }
                assertEquals(2, fixture.reads.size)
                assertFalse(firstMailId in model.retrying.value)
                assertFalse(firstMailId in model.checking.value)
                assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))

                withHeldRead({ request(firstMailId) }) {
                    step { fixture.emitDraftChange(firstMailId) }
                    model.pauseDrafts(ids)
                }
                idle { model.observeDraftsResumed(ids, refresh = true) }
                assertEquals(4, fixture.reads.size)
                assertNull(errorOf(firstMailId))
            }
        }
    }

    @Test
    fun aChangeOutlivesAPausedRetryUntilADetailReadSettles() = mailTest {
        val ids = listOf(firstMailId)
        fixture.readFailure = gmailTimeoutFailure()
        activate(firstMailId)
        model.observeDraftsResumed(ids, refresh = false)
        fixture.readFailure = httpError(429, retryAfter = 9)
        step { model.retryTimedOutDraft(firstMailId) }
        model.pauseDrafts(ids)
        step { fixture.emitDraftChange(firstMailId) }
        step { model.observeDraftsResumed(ids, refresh = true) }
        assertEquals(2, fixture.reads.size)

        // Returning before the deadline kept the wait, then the wait expired offscreen.
        model.pauseDrafts(ids)
        advanceUntilIdle()
        assertEquals(2, fixture.reads.size)
        fixture.readFailure = null
        idle { model.observeDraftsResumed(ids, refresh = true) }
        assertEquals(3, fixture.reads.size)
        assertNull(errorOf(firstMailId))
    }

    @Test
    fun pausingAnInFlightChangeAfterATimeoutStillRecoversTheSentDraft() = mailTest {
        val ids = listOf(firstMailId)
        fixture.readFailure = gmailTimeoutFailure()
        activate(firstMailId)
        model.observeDraftsResumed(ids, refresh = false)
        fixture.readFailure = null
        withHeldRead({ fixture.emitDraftChange(firstMailId) }) {
            model.pauseDrafts(ids)
            fixture[firstMailId] = fixture[firstMailId].copy(status = MailDraftStatus.SENT)
        }
        assertEquals(2, fixture.reads.size)
        assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))
        idle { model.observeDraftsResumed(ids, refresh = true) }
        assertEquals(3, fixture.reads.size)
        assertEquals(MailDraftStatus.SENT, statusOf(firstMailId))
        assertNull(errorOf(firstMailId))
    }

    @Test
    fun aDraftChangeQueuedWithResyncStillRefreshesAfterAGmailTimeout() = mailTest {
        val sent = fixture[firstMailId].copy(status = MailDraftStatus.SENT)
        val release = CompletableDeferred<Unit>()
        fixture.onGet = {
            if (fixture.reads.size == 1) {
                release.await()
                throw gmailTimeoutFailure()
            }
            sent
        }
        activate(firstMailId)
        step { fixture.emitDraftChange(firstMailId) }
        step { fixture.changes.emit(ChatChanges(resync = true)) }
        idle { release.complete(Unit) }

        assertEquals(2, fixture.reads.size)
        assertEquals(sent, entryOf(firstMailId).draft)
        assertNull(errorOf(firstMailId))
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
        val readsBeforeCheck = fixture.reads.size
        withHeldRead({ model.checkStatus(firstMailId) }) {
            step { fixture.changes.emit(ChatChanges(resync = true)) }
        }
        // Status reconciliation keeps its queued read without repeating the send.
        assertEquals(readsBeforeCheck + 2, fixture.reads.size)
        assertEquals(listOf(firstMailId), fixture.sends)
        assertEquals(MailDraftModel.Error.SendUnconfirmed, errorOf(firstMailId))
        val readsAfterCheck = fixture.reads.size
        idle { model.retryTimedOutDraft(firstMailId) }
        assertEquals(readsAfterCheck, fixture.reads.size)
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

    private val attachment = MailDraftAttachment("summary.txt", "text/plain", 128L, "att-1")
    private val draftWithAttachment = mailDraft().copy(attachments = listOf(attachment))

    @Test
    fun draftReviewStateHoistsDraftConfirmationAndReconcilesAttachmentPreview() = mailTest {
        fixture[firstMailId] = draftWithAttachment
        model.activateBatch(mailBatchId, reviewing = true)
        activateReviewing(firstMailId, secondMailId)

        // Delete confirmation hoists in model and clears on dismiss or delete.
        model.openDraftConfirmation(firstMailId, draftWithAttachment, MailDraftModel.Write.Delete)
        val dialog = checkNotNull(reviewOf(firstMailId)?.confirmation)
        assertEquals(draftWithAttachment, dialog.draft)
        model.answerDraftConfirmation(firstMailId, dialog, confirmed = false)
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
        model.openDraftConfirmation(firstMailId, draftWithAttachment, MailDraftModel.Write.Delete)
        model.openAttachmentPreview(firstMailId, attachment)
        model.selectBatchDraft(mailBatchId, secondMailId)
        assertNull(reviewOf(firstMailId))

        model.openDraftConfirmation(
            secondMailId,
            fixture[secondMailId],
            MailDraftModel.Write.Delete,
        )
        model.closeBatchReview(mailBatchId)
        assertNull(reviewOf(secondMailId))

        // Deleting clears confirmation and attachmentPreview synchronously on success.
        model.openDraftConfirmation(firstMailId, draftWithAttachment, MailDraftModel.Write.Delete)
        model.openAttachmentPreview(firstMailId, attachment)
        idle { model.delete(firstMailId, draftWithAttachment) }
        assertNull(reviewOf(firstMailId))
        assertEquals(MailDraftStatus.DELETED, statusOf(firstMailId))

        // closeAllDraftReviews clears remaining review entries across drafts.
        model.openDraftConfirmation(
            secondMailId,
            fixture[secondMailId],
            MailDraftModel.Write.Delete,
        )
        model.closeAllDraftReviews()
        assertEquals(emptyMap<String, MailDraftModel.DraftReviewState>(), model.draftReviews.value)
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

    private fun MailTestScope.reviewOf(id: String) = model.draftReviews.value[id]

    private fun MailDraftModel.memberReview(id: String) =
        batchMemberReviews.value[mailBatchId]?.get(id)

    private fun gmailTimeoutFailure(): ApiFailure.Http =
        httpError(409, "GMAIL_DRAFT_READ_TIMEOUT", message = "Gmail took too long to respond.")
}
