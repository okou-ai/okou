@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class MailDraftModelTest {
    @Test
    fun storedBatchCardSharesOneSummaryWithoutReadingItsDrafts() = mailTest {
        model.activateBatch(mailBatchId)
        step { model.activateBatch(mailBatchId) }
        assertEquals(listOf(mailBatchId), fixture.batchReads)
        assertTrue(fixture.reads.isEmpty())
        assertEquals(fixture.drafts.keys.toList(), batchDrafts().map { it.mailDraftId })
        fixture[secondMailId] = fixture[secondMailId].copy(status = Status.SENT).bounced()
        idle { fixture.emitRawChange("mailDraftChanged:$secondMailId") }
        assertEquals(listOf(mailBatchId, mailBatchId), fixture.batchReads)
        assertTrue(fixture.reads.isEmpty())
        val second = batchDrafts()[1]
        assertEquals(Status.SENT, second.status)
        assertEquals(true, second.bounced)
    }

    @Test
    fun queuedDraftRefreshesFromBatchOnReviewEntryAndOnRealtimeChange() = mailTest {
        activate(firstMailId)
        val reviewed = fixture[firstMailId]
        fixture[firstMailId] = reviewed.copy(status = Status.QUEUED)
        idle { model.activateBatch(mailBatchId) }
        assertLocked(firstMailId, Status.QUEUED)
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        assertEquals(listOf(mailBatchId), fixture.batchReads)
        fixture[firstMailId] = reviewed.copy(status = Status.SENDING)
        idle { model.refreshOnReviewEntry(firstMailId) }
        assertEquals(Status.SENDING, statusOf(firstMailId))
        fixture[firstMailId] = reviewed.copy(status = Status.SENT)
        idle { fixture.emitDraftChange(firstMailId) }
        assertEquals(Status.SENT, statusOf(firstMailId))
        assertEquals(Status.SENT, batchDrafts().first().status)
        // A canonical QUEUED send response confirms queueing without leaving an unconfirmed
        // write error while still locking further writes.
        activate(secondMailId)
        fixture.onSend = { it.copy(status = Status.QUEUED) }
        sendCurrent(secondMailId)
        assertLocked(secondMailId, Status.QUEUED, noError = true)
        assertEquals(Status.QUEUED, batchDrafts()[1].status)
    }

    @Test
    fun olderBatchReadCannotOverwriteAMemberSendConfirmedDuringTheRead() = mailTest {
        activateWithBatch(firstMailId)
        val release = fixture.holdBatch()
        step { fixture.emitDraftChange(firstMailId) }
        step { model.send(firstMailId, fixture[firstMailId]) }
        assertEquals(Status.SENT, batchDrafts().first().status)
        idle { release.complete(Unit) }
        assertEquals(Status.SENT, batchDrafts().first().status)
        assertEquals(listOf(mailBatchId, mailBatchId, mailBatchId), fixture.batchReads)
    }

    @Test
    fun sameDraftAcrossSurfacesCannotSendAgainAfterAnUnconfirmedWrite() = mailTest {
        model.activate(listOf(firstMailId))
        step { model.activate(listOf(firstMailId)) }
        assertEquals(1, fixture.reads.size)
        fixture.onSend = { throw lostResponse() }
        val reviewed = fixture[firstMailId]
        model.send(firstMailId, reviewed)
        idle { model.send(firstMailId, reviewed) }
        assertEquals(listOf(firstMailId), fixture.sends)
        assertSendLocked(firstMailId)
        deactivate(firstMailId)
        deactivate(firstMailId)
        assertTrue(model.state.value.isEmpty())
        activate(firstMailId)
        step { model.send(firstMailId, reviewed) }
        assertEquals(listOf(firstMailId), fixture.sends)
        assertEquals(MailError.SendUnconfirmed, errorOf(firstMailId))
        assertFalse(entryOf(firstMailId).canDelete)
        fixture[firstMailId] = reviewed.copy(status = Status.SENT)
        idle { fixture.emitDraftChange(firstMailId) }
        assertStatusClean(firstMailId, Status.SENT)
    }

    @Test
    fun aCancelledReadDoesNotBlockQueueReadbackAndReturningToDraftRestoresWrites() = mailTest {
        activate(firstMailId)
        val reviewed = fixture[firstMailId]
        fixture.onSend = {
            fixture[firstMailId] = it.copy(status = Status.QUEUED)
            throw lostResponse()
        }
        model.refresh(firstMailId)
        idle { model.send(firstMailId, reviewed) }
        assertEquals(listOf(firstMailId), fixture.sends)
        assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
        assertLocked(firstMailId, Status.QUEUED, noError = true)
        fixture[firstMailId] = reviewed
        idle { fixture.emitDraftChange(firstMailId) }
        assertEditable(firstMailId, reviewed)
        assertEquals(listOf(firstMailId), fixture.sends)
    }

    @Test
    fun aCancelledInitialReadCanStartAgainOnReopen() = mailTest {
        val ids = listOf(firstMailId)
        model.activate(ids)
        model.deactivate(ids)
        idle { model.activate(ids) }
        assertEquals(ids, fixture.reads)
        assertEquals(fixture[firstMailId], entryOf(firstMailId).draft)
    }

    @Test
    fun overlappingReviewEntriesShareOneRecoveryRead() = mailTest {
        val ids = listOf(firstMailId)
        fixture.readFailure = ApiFailure.IncompatibleResponse()
        step { model.activate(ids) }
        assertEquals(MailError.ReadFailed, errorOf(firstMailId))
        fixture.readFailure = null
        model.activate(ids, reviewing = true)
        idle { model.activate(ids, reviewing = true) }
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        assertEquals(fixture[firstMailId], entryOf(firstMailId).draft)
    }

    @Test
    fun confirmedTemporarySendFailuresLeaveTheDraftReadyWithoutFetchingItAgain() = runTest {
        for ((code, expected) in
            listOf(
                "MAIL_RATE_LIMITED" to MailError.RateLimited,
                "MAIL_SEND_TEMPORARILY_REJECTED" to MailError.SendTemporarilyRejected,
            )) withMailScope {
            activate(firstMailId)
            val reviewed = fixture[firstMailId]
            fixture.onSend = { throw httpError(400, code) }
            idle { model.send(firstMailId, reviewed) }
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            assertEquals(listOf(firstMailId), fixture.sends)
            val result = entryOf(firstMailId)
            assertEquals(expected, result.error)
            assertEquals(reviewed, result.draft)
            assertTrue(result.canSend)
        }
    }

    @Test
    fun aRateLimitedPreflightWaitsForFreshDemandWithoutSubmittingTheWrite() = mailTest {
        activate(firstMailId)
        fixture.readFailure = httpError(409, "MAIL_RATE_LIMITED", retryAfter = 30)
        sendCurrent(firstMailId)
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        assertTrue(fixture.sends.isEmpty())
        assertEquals(MailError.RateLimited, errorOf(firstMailId))
        fixture.readFailure = null
        idle { fixture.emitDraftChange(firstMailId) }
        assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
        assertNull(errorOf(firstMailId))
    }

    @Test
    fun providerEditOrGmailMessageReplacementBetweenReviewAndConfirmationRequiresResend() =
        runTest {
            val cases =
                listOf(
                    mailDraft() to
                        { d: MailDraft ->
                            d.copy(to = listOf("new@example.com"), body = "Changed body")
                        },
                    mailDraft()
                        .copy(
                            gmailMessageId = "original-message",
                            attachments =
                                listOf(MailDraftAttachment("notes.txt", "text/plain", 16, "1")),
                        ) to { d: MailDraft -> d.copy(gmailMessageId = "replacement-message") },
                )
            for ((initial, mutate) in cases) withMailScope {
                fixture[firstMailId] = initial
                activate(firstMailId)
                val reviewed = fixture[firstMailId]
                val changed = mutate(reviewed)
                fixture[firstMailId] = changed
                idle { model.send(firstMailId, reviewed) }
                assertTrue(fixture.sends.isEmpty())
                assertEquals(changed, entryOf(firstMailId).draft)
                assertEquals(MailError.ReviewChanged, errorOf(firstMailId))
                idle { model.send(firstMailId, changed) }
                assertEquals(listOf(firstMailId), fixture.sends)
                assertEquals(Status.SENT, statusOf(firstMailId))
            }
        }

    @Test
    fun realtimeDemandReceivedDuringDeleteRefreshesOnlyTheAffectedDraft() = mailTest {
        activate(firstMailId, secondMailId)
        val release = CompletableDeferred<Unit>()
        fixture.beforeDelete = { release.await() }
        val reviewed = fixture[firstMailId]
        model.delete(firstMailId, reviewed)
        step { model.send(firstMailId, reviewed) }
        assertTrue(fixture.sends.isEmpty())
        assertEquals(listOf(firstMailId), fixture.deletes)
        step { fixture.emitDraftChange(firstMailId) }
        idle { release.complete(Unit) }
        assertEquals(listOf(firstMailId, secondMailId, firstMailId, firstMailId), fixture.reads)
        assertEquals(Status.DELETED, statusOf(firstMailId))
    }

    @Test
    fun outlookDeleteAcknowledgementCanRequireReconnectingTheDraftAccount() = mailTest {
        val reviewed = outlookDraft()
        fixture[firstMailId] = reviewed
        activate(firstMailId)
        fixture.onDelete = { it.asReconnect() }
        idle { model.delete(firstMailId, reviewed) }
        val entry = entryOf(firstMailId)
        assertEquals(Status.DRAFT, entry.draft?.status)
        assertTrue(entry.draft?.needsReconnect == true)
        assertFalse(entry.canDelete)
        assertEquals(listOf(firstMailId), fixture.deletes)
    }

    @Test
    fun outlookDeleteStaysUnconfirmedWhenItsReadbackFails() = mailTest {
        val reviewed = outlookDraft()
        fixture[firstMailId] = reviewed
        activate(firstMailId)
        fixture.beforeDelete = { fixture.readFailure = httpError(403) }
        idle { model.delete(firstMailId, reviewed) }
        assertEquals(MailError.DeleteUnconfirmed, errorOf(firstMailId))
        assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
        fixture.readFailure = null
        refreshIdle(firstMailId)
        assertStatusClean(firstMailId, Status.DELETED)
        assertEquals(listOf(firstMailId), fixture.deletes)
    }

    @Test
    fun aReadStartedDuringAnOutlookDeleteCannotResolveALostResponse() = mailTest {
        val draft = outlookDraft()
        fixture[secondMailId] = draft
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response = SuspendGate()
        completeOnExit(response.release) {
            fixture.beforeDelete = {
                fixture[secondMailId] = draft.copy(status = Status.DELETED, detailAvailable = false)
                response.hold()
                fixture[secondMailId] = draft
                throw lostResponse()
            }
            step { model.discardBatch(mailBatchId, listOf(secondMailId)) }
            response.started.await()
            withHeldRead(start = { model.activate(listOf(secondMailId)) }) {
                step { response.release.complete(Unit) }
            }
        }
        assertLocked(secondMailId, error = MailError.DeleteUnconfirmed)
        idle { model.checkStatus(secondMailId) }
        assertLocked(secondMailId, Status.DRAFT, MailError.DeleteUnconfirmed)
        fixture[secondMailId] = draft.copy(status = Status.DELETED, detailAvailable = false)
        idle { model.checkStatus(secondMailId) }
        assertLocked(secondMailId, Status.DELETED, noError = true)
        assertEquals(listOf(secondMailId), fixture.deletes)
    }

    @Test
    fun anUnconfirmedDeleteBlocksWritesUntilItsStatusIsKnown() = mailTest {
        activate(firstMailId)
        val reviewed = fixture[firstMailId]
        fixture.beforeDelete = {
            fixture.readFailure = ApiFailure.IncompatibleResponse()
            throw lostResponse()
        }
        idle { model.delete(firstMailId, reviewed) }
        assertEquals(MailError.DeleteUnconfirmed, errorOf(firstMailId))
        fixture.readFailure = null
        refreshIdle(firstMailId)
        assertLocked(firstMailId, Status.DRAFT)
        model.send(firstMailId, reviewed)
        idle { model.delete(firstMailId, reviewed) }
        assertTrue(fixture.sends.isEmpty())
        assertEquals(listOf(firstMailId), fixture.deletes)
        deactivate(firstMailId)
        idle { model.activate(listOf(firstMailId)) }
        assertLocked(firstMailId, error = MailError.DeleteUnconfirmed)
        fixture[firstMailId] = reviewed.copy(status = Status.DELETED, detailAvailable = false)
        refreshIdle(firstMailId)
        assertStatusClean(firstMailId, Status.DELETED)
    }

    @Test
    fun batchSendingMemberRestoresDraftStatusAndQueuesRefreshOverInFlightRead() = mailTest {
        val sendingDraft = outlookDraft()
        fixture[firstMailId] = sendingDraft.copy(status = Status.SENDING)
        step { model.activateBatch(mailBatchId) }
        assertEquals(Status.SENDING, batchDrafts().first().status)
        // Outlook rolled back the failed send to draft; opening the draft reconciles the batch.
        fixture[firstMailId] = sendingDraft
        activateReviewing(firstMailId)
        assertEquals(Status.DRAFT, batchDrafts().first().status)
        // A newer terminal batch status arriving during an older in-flight read queues a retry.
        val staleRead = CompletableDeferred<Unit>()
        fixture.beforeRead = { if (fixture.reads.size == 2) staleRead.await() }
        step { model.refresh(firstMailId) }
        fixture[firstMailId] = sendingDraft.copy(status = Status.SENT)
        step { fixture.emitDraftChange(secondMailId) }
        idle { staleRead.complete(Unit) }
        assertEquals(Status.SENT, statusOf(firstMailId))
        assertEquals(3, fixture.reads.count { it == firstMailId })
    }

    @Test
    fun gmailConflictReconnectDoesNotLockOutSendAfterReconnecting() = mailTest {
        activate(firstMailId)
        val reviewed = fixture[firstMailId]
        fixture.onSend = {
            fixture[firstMailId] = it.asReconnect()
            throw httpError(409, message = "Reconnect Gmail before continuing")
        }
        idle { model.send(firstMailId, reviewed) }
        assertReconnect(firstMailId, noError = true)
        fixture[firstMailId] = reviewed
        fixture.onSend = { it.copy(status = Status.SENT) }
        refreshIdle(firstMailId)
        assertEditable(firstMailId)
        idle { model.send(firstMailId, reviewed) }
        assertEquals(Status.SENT, statusOf(firstMailId))
        assertEquals(listOf(firstMailId, firstMailId), fixture.sends)
    }

    @Test
    fun preflightReadFailureReportsUnavailableWithoutDuplicateRead() = mailTest {
        activate(firstMailId)
        fixture.readFailure = httpError(404)
        sendCurrent(firstMailId)
        val entry = entryOf(firstMailId)
        assertTrue(entry.unavailable)
        assertNull(entry.draft)
        assertEquals(MailError.ReadFailed, entry.error)
        assertTrue(fixture.sends.isEmpty())
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
    }

    @Test
    fun sendingDraftRefreshesOnReviewEntryAndWriteErrorClearsWhenDraftChanges() = mailTest {
        val sending = outlookDraft()
        fixture[firstMailId] = sending.copy(status = Status.SENDING)
        activate(firstMailId)
        fixture[firstMailId] = sending.copy(status = Status.SENT)
        activateReviewing(firstMailId)
        assertEquals(Status.SENT, statusOf(firstMailId))
        // A 400 rejection keeps its error while the draft is unchanged, then clears on edit.
        activate(secondMailId)
        val second = fixture[secondMailId]
        fixture.onSend = { throw httpError(400, message = "Invalid recipient") }
        idle { model.send(secondMailId, second) }
        assertEquals(MailError.WriteRejected, errorOf(secondMailId))
        fixture[secondMailId] = second.copy(to = listOf("fixed@example.com"))
        refreshIdle(secondMailId)
        assertNull(errorOf(secondMailId))
    }

    @Test
    fun connectorSignalsRefreshOnlyVisibleDraftsFromTheMatchingProvider() = mailTest {
        fixture[secondMailId] = outlookDraft()
        activate(firstMailId, secondMailId)
        idle { fixture.changes.emit(ChatChanges(mailConnectorSlugs = setOf("outlook-mail"))) }
        assertEquals(listOf(firstMailId, secondMailId, secondMailId), fixture.reads)
    }

    internal class Fixture : MailDraftServiceFixture() {
        val drafts = mutableMapOf(firstMailId to mailDraft(), secondMailId to mailDraft("Second"))
        val deletes: MutableList<String>
            get() = deletedIds

        var onGet: (suspend (String) -> MailDraft)? = null
        var beforeRead: suspend () -> Unit = {}
        var beforeBatch: suspend () -> Unit = {}
        var unavailableBatchMembers: Set<String> = emptySet()

        override fun draftFor(id: String): MailDraft? = drafts[id]

        override fun storeDraft(id: String, draft: MailDraft) {
            drafts[id] = draft
        }

        override fun batchMembers(): Map<String, MailDraft?> = drafts.mapValues { (id, draft) ->
            draft.takeUnless { id in unavailableBatchMembers }
        }

        override suspend fun get(id: String): MailDraft {
            reads += id
            onGet?.let {
                return it(id)
            }
            val snapshot = drafts.getValue(id)
            beforeRead()
            readFailure?.let { throw it }
            return snapshot
        }

        override suspend fun getBatch(id: String): MailDraftBatch {
            batchReads += id
            val snapshot = mailBatch(batchMembers())
            beforeBatch()
            return snapshot
        }
    }
}

class MailDraftBounceModelTest {
    @Test
    fun batchCardCatchesBounceNotifiedBeforeItsFirstSummaryArrives() = mailTest {
        val (sent, release) = startHeldSentBatch()
        assertEquals(listOf(mailBatchId), fixture.batchReads)
        fixture[firstMailId] = sent.bounced()
        val change = checkNotNull(chatChanges("mailDraftChanged:$firstMailId"))
        fixture.changes.emit(change)
        step { fixture.changes.emit(change) }
        idle { release.complete(Unit) }
        assertEquals(listOf(true, null), batchBounced())
        assertEquals(listOf(mailBatchId, mailBatchId), fixture.batchReads)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun returningToBatchIgnoresRetiredAndUnrelatedChanges() = mailTest {
        val (sent, release) = startHeldSentBatch()
        fixture[firstMailId] = sent.bounced()
        step { fixture.emitDraftChange(firstMailId) }
        model.deactivateBatch(mailBatchId)
        step { model.activateBatch(mailBatchId) }
        step { fixture.emitDraftChange(unavailableMailId) }
        idle { release.complete(Unit) }
        assertEquals(listOf(true, null), batchBounced())
        assertEquals(listOf(mailBatchId, mailBatchId), fixture.batchReads)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun batchBounceArrivingDuringFirstReadsRefreshesOnlyTheStaleDetail() = mailTest {
        val bounced = fixture.seedSentFirst().bounced()
        val release = fixture.holdRead()
        fixture[secondMailId] = bounced
        activate(firstMailId, secondMailId)
        assertEquals(listOf(firstMailId, secondMailId), fixture.reads)
        // Only the batch has seen the new failure. Both detail responses are still in flight.
        fixture[firstMailId] = bounced
        step { model.activateBatch(mailBatchId) }
        assertEquals(listOf(true, true), batchBounced())
        idle { release.complete(Unit) }
        assertEquals(listOf(mailBounce), bouncesOf(firstMailId))
        assertEquals(listOf(mailBounce), bouncesOf(secondMailId))
        assertEquals(listOf(firstMailId, secondMailId, firstMailId), fixture.reads)
    }

    @Test
    fun summaryBounceRefreshesAnAlreadySentDraft() = mailTest {
        val sent = fixture.seedSentFirst()
        activate(firstMailId)
        assertNull(bouncesOf(firstMailId))
        fixture[firstMailId] = sent.bounced()
        idle { model.activateBatch(mailBatchId) }
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        assertEquals(listOf(mailBounce), bouncesOf(firstMailId))
        assertEquals(Status.SENT, statusOf(firstMailId))
    }

    @Test
    fun draftBounceUpdatesMountedBatchBeforeItsReadCompletes() = mailTest {
        val sent = fixture.seedSentFirst()
        activateWithBatch(firstMailId)
        val stale = fixture.holdBatch()
        step { model.observeBatchResumed(mailBatchId, refresh = true) }
        assertEquals(2, fixture.batchReads.size)
        fixture[firstMailId] = sent.bounced()
        step { fixture.emitRawChange("mailDraftChanged:$firstMailId") }
        val member = batchDrafts().first()
        assertEquals(true, member.bounced)
        assertEquals(Status.SENT, member.status)
        idle { stale.complete(Unit) }
        assertEquals(true, batchDrafts().first().bounced)
    }

    @Test
    fun firstBatchReadPreservesBounceAlreadyConfirmedByDraft() = mailTest {
        val (sent, stale) = startHeldSentBatch()
        assertEquals(listOf(mailBatchId), fixture.batchReads)
        fixture[firstMailId] = sent.bounced()
        activate(firstMailId)
        assertEquals(listOf(mailBounce), bouncesOf(firstMailId))
        idle { stale.complete(Unit) }
        assertEquals(listOf(true, null), batchBounced())
        assertEquals(listOf(firstMailId), fixture.reads)
    }

    @Test
    fun checkStatusTracksActiveAndCoalescedReadsAndClearsOnFailureOrPause() = mailTest {
        fixture[firstMailId] = mailDraft().copy(status = Status.QUEUED)
        activate(firstMailId)
        assertTrue(model.checking.value.isEmpty())
        // Passive background refresh does not mark the manual Check status button as checking.
        val backgroundGate = fixture.holdRead()
        step { model.refresh(firstMailId) }
        assertTrue(model.checking.value.isEmpty())
        // Tapping Check status during a background read marks checking until the coalesced run
        // completes.
        val trailingGate = fixture.holdRead()
        model.checkStatus(firstMailId)
        assertTrue(firstMailId in model.checking.value)
        model.checkStatus(firstMailId)
        step { backgroundGate.complete(Unit) }
        assertTrue(firstMailId in model.checking.value)
        idle { trailingGate.complete(Unit) }
        assertFalse(firstMailId in model.checking.value)
        assertEquals(3, fixture.reads.size)
        // Failure clears checking cleanly.
        fixture.readFailure = httpError(500)
        val failureGate = fixture.holdRead()
        step { model.checkStatus(firstMailId) }
        assertTrue(firstMailId in model.checking.value)
        idle { failureGate.complete(Unit) }
        assertFalse(firstMailId in model.checking.value)
        // Pausing clears checking immediately.
        fixture.readFailure = null
        val pauseGate = fixture.holdRead()
        step { model.checkStatus(firstMailId) }
        assertTrue(firstMailId in model.checking.value)
        model.pauseDrafts(listOf(firstMailId))
        assertFalse(firstMailId in model.checking.value)
        idle { pauseGate.complete(Unit) }
        assertTrue(model.checking.value.isEmpty())
    }
}

class MailDraftApprovalTest {
    @Test
    fun losingAuthorizationOnAQueuedDetailStopsTheBatchButAMissingDraftDoesNot() {
        for (code in listOf(403, 404)) {
            mailTest {
                val ready =
                    mailDraft("A")
                        .copy(gmailMessageId = "first", gmailReview = GmailReviewState.READY)
                fixture[firstMailId] = ready
                fixture[secondMailId] = ready.copy(gmailMessageId = "second")
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture.onReviewed = { id, _, answer ->
                    if (answer == null) gmailPrompt(id)
                    else {
                        fixture[id] = ready.copy(status = Status.SENT)
                        GmailSendResult.Updated(fixture[id])
                    }
                }
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                idle { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId) }
                val prompt = model.gmailReviews.value.getValue(firstMailId)
                fixture.readFailure = httpError(code)
                activateReviewing(secondMailId)
                assertEquals(code == 404, firstMailId in model.gmailReviews.value)
                idle { model.chooseGmail(prompt, prompt.approval.allow) }
                if (code == 403) {
                    assertEquals(listOf(GmailAction.Send), fixture.reviewActions)
                    batchResult().assertFields(sent = 0, notStarted = 2)
                    assertEquals(
                        setOf(firstMailId),
                        model.batchReviews.value.getValue(mailBatchId).selectedIds,
                    )
                } else {
                    assertEquals(listOf(GmailAction.Send, GmailAction.Send), fixture.reviewActions)
                    batchResult().assertFields(sent = 1, skipped = 1)
                }
            }
        }
    }

    @Test
    fun anEditedBodyRetiresAnOpenDiscardEvenIfTheEditIsReverted() = mailTest {
        val original = outlookDraft()
        fixture[firstMailId] = original
        activateReviewing(firstMailId)
        model.openDeleteConfirmation(firstMailId, original)
        val old = checkNotNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)

        fixture[firstMailId] = original.copy(body = "Edited")
        refreshIdle(firstMailId)
        assertNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)
        fixture[firstMailId] = original
        refreshIdle(firstMailId)
        idle { model.answerDeleteConfirmation(firstMailId, old, confirmed = true) }
        assertTrue(fixture.deletes.isEmpty())

        model.openDeleteConfirmation(firstMailId, original)
        val current = checkNotNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)
        refreshIdle(firstMailId)
        assertSame(current, model.draftReviews.value[firstMailId]?.deleteConfirmation)
        idle { model.answerDeleteConfirmation(firstMailId, current, confirmed = true) }
        assertEquals(listOf(firstMailId), fixture.deletes)
    }

    @Test
    fun aRevisedRowRetiresAnOpenDiscardBeforeDetailReloads() = mailTest {
        val original = fixture[firstMailId]
        activateReviewing(firstMailId)
        model.openDeleteConfirmation(firstMailId, original)
        val dialog = checkNotNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)
        fixture[firstMailId] = original.copy(subject = "Revised")
        withHeldRead(start = { model.activateBatch(otherBatch, reviewing = true) }) {
            assertNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)
            step { model.answerDeleteConfirmation(firstMailId, dialog, confirmed = true) }
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        }
        assertEditable(firstMailId, fixture[firstMailId])
        assertTrue(fixture.deletes.isEmpty())
    }

    @Test
    fun deniedBatchPreflightRetiresTheCachedDetailAndSelection() {
        for (action in MailDraftModel.Write.entries) {
            mailTest {
                val older =
                    mailDraft("Old")
                        .copy(gmailMessageId = "rev-1", gmailReview = GmailReviewState.READY)
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture[firstMailId] = older
                activateReviewing(firstMailId)
                model.pauseDrafts(listOf(firstMailId))
                fixture[firstMailId] = older.copy(subject = "New", gmailMessageId = "rev-2")
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                fixture.readFailure = httpError(403)
                idle { selectAndConfirmBatch(action, firstMailId, secondMailId) }

                batchResult().assertFields(failed = 1, notStarted = 1)
                assertTrue(entryOf(firstMailId).unavailable)
                assertNull(entryOf(firstMailId).draft)
                val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                assertTrue(rows.getValue(firstMailId).unavailable)
                assertNull(rows.getValue(firstMailId).summary)
                assertTrue(rows.getValue(secondMailId).canSend)
                assertEquals(
                    setOf(secondMailId),
                    model.batchReviews.value[mailBatchId]?.selectedIds,
                )
                idle { model.send(firstMailId, older) }
                assertTrue(fixture.reviewActions.isEmpty())
                assertEquals(listOf(firstMailId, firstMailId), fixture.reads)

                fixture.readFailure = null
                idle { model.observeDraftsResumed(listOf(firstMailId), refresh = true) }
                assertEditable(firstMailId, fixture[firstMailId])
                assertEquals(
                    setOf(secondMailId),
                    model.batchReviews.value[mailBatchId]?.selectedIds,
                )
            }
        }
    }

    @Test
    fun missingDraftDuringBatchApprovalRetiresThePromptAndOlderDetailRead() {
        for (action in MailDraftModel.Write.entries) {
            mailTest {
                val ready =
                    mailDraft("Ready")
                        .copy(gmailMessageId = "rev", gmailReview = GmailReviewState.READY)
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture[firstMailId] = ready
                fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                idle { selectAndConfirmBatch(action, firstMailId) }
                val prompt = model.gmailReviews.value.getValue(firstMailId)
                withHeldRead(start = { model.activate(listOf(firstMailId)) }) {
                    fixture.onGet = { throw httpError(404) }
                    // The summary stream cannot restore access while the batch is paused.
                    model.pauseBatch(mailBatchId)
                    idle { fixture.emitDraftChange(firstMailId) }
                    assertEquals(true, model.state.value[firstMailId]?.unavailable)
                    idle { model.chooseGmail(prompt, prompt.approval.allow) }
                }
                assertTrue(model.gmailReviews.value.isEmpty())
                assertEquals(1, fixture.reviewActions.size)
                assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
                assertTrue(entryOf(firstMailId).unavailable)
                assertNull(entryOf(firstMailId).draft)
                assertTrue(
                    model.batchMemberReviews.value
                        .getValue(mailBatchId)
                        .getValue(firstMailId)
                        .unavailable,
                )
                assertTrue(model.batchReviews.value.getValue(mailBatchId).selectedIds.isEmpty())
                batchResult().assertFields(failed = 1)
            }
        }
    }

    private suspend fun MailTestScope.withPendingBatchPolicy(
        fail: Boolean = false,
        whilePending: suspend () -> Unit,
    ) {
        fixture[firstMailId] = outlookDraft()
        val policy = SuspendGate()
        fixture.onSwitches = {
            policy.hold()
            if (fail) throw httpError(429)
            emptySet()
        }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        completeOnExit(policy.release) {
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId) }
            policy.started.await()
            whilePending()
            idle { policy.release.complete(Unit) }
        }
    }

    @Test
    fun confirmedBatchReservesDraftsWhileCheckingGmailPolicy() = mailTest {
        withPendingBatchPolicy {
            assertTrue(fixture.reads.isEmpty())
            activateReviewing(firstMailId)
            assertLocked(firstMailId, Status.DRAFT)
            idle { model.delete(firstMailId, fixture[firstMailId]) }
            idle { model.activateBatch(otherBatch, reviewing = true) }
            idle { model.discardBatch(otherBatch, listOf(secondMailId)) }
            assertTrue(fixture.deletes.isEmpty())
            assertTrue(fixture.batchSends.isEmpty())
        }
        assertEquals(listOf(listOf(firstMailId, secondMailId)), fixture.batchSends)
    }

    @Test
    fun recoveringAccessDuringThePolicyCheckDoesNotRestoreConfirmation() = mailTest {
        withPendingBatchPolicy {
            fixture.unavailableBatchMembers = setOf(secondMailId)
            idle { fixture.emitDraftChange(secondMailId) }
            fixture.unavailableBatchMembers = emptySet()
            idle { fixture.emitDraftChange(secondMailId) }
        }
        assertEquals(listOf(listOf(firstMailId)), fixture.batchSends)
        batchResult().assertFields(sent = 1, skipped = 1)
        activateReviewing(secondMailId)
        assertEditable(secondMailId)
    }

    @Test
    fun failingThePolicyCheckReleasesTheDraftsForRetry() = mailTest {
        withPendingBatchPolicy(fail = true) {
            activateReviewing(secondMailId)
            assertLocked(secondMailId)
        }
        assertTrue(fixture.batchSends.isEmpty())
        assertTrue(model.batchReviews.value.getValue(mailBatchId).gmailReviewCheckFailed)
        assertEditable(secondMailId)
    }

    @Test
    fun closingDuringPolicyCheckReleasesTheDraftsImmediately() = mailTest {
        withPendingBatchPolicy {
            activateReviewing(secondMailId)
            assertLocked(secondMailId)
            model.closeBatchReview(mailBatchId)
            assertEditable(secondMailId)
        }
        assertTrue(fixture.batchSends.isEmpty())
    }

    @Test
    fun aChangedRowStopsAnIndividualDiscardWaitingForItsDetail() = mailTest {
        activateWithBatch(secondMailId, reviewingBatch = true)
        val original = fixture[secondMailId]
        model.openDeleteConfirmation(secondMailId, original)
        val dialog = checkNotNull(model.draftReviews.value[secondMailId]?.deleteConfirmation)
        withHeldRead(start = { model.answerDeleteConfirmation(secondMailId, dialog, true) }) {
            fixture[secondMailId] = original.copy(subject = "Revised")
            idle { model.observeBatchResumed(mailBatchId, refresh = true) }
            assertTrue(fixture.deletes.isEmpty())
        }
        assertTrue(fixture.deletes.isEmpty())
        assertEditable(secondMailId, fixture[secondMailId])
    }

    @Test
    fun anOldSendPreflightCannotRestoreAccessToAMissingDraft() = mailTest {
        activateWithBatch(secondMailId, reviewingBatch = true)
        withHeldRead(start = { model.send(secondMailId, fixture[secondMailId]) }) {
            fixture.unavailableBatchMembers = setOf(secondMailId)
            idle { model.observeBatchResumed(mailBatchId, refresh = true) }
            assertTrue(entryOf(secondMailId).unavailable)
        }
        assertTrue(fixture.sends.isEmpty())
        assertTrue(entryOf(secondMailId).unavailable)
        assertNull(entryOf(secondMailId).draft)
        assertFalse(entryOf(secondMailId).busy)
    }

    @Test
    fun aRevisionWhileCheckingGmailPolicyStopsAnIndividualSend() = mailTest {
        val policy = SuspendGate()
        fixture.onSwitches = {
            policy.hold()
            emptySet()
        }
        activateReviewing(secondMailId)
        completeOnExit(policy.release) {
            step { model.send(secondMailId, fixture[secondMailId]) }
            policy.started.await()
            fixture[secondMailId] = fixture[secondMailId].copy(subject = "Revised")
            idle { model.activateBatch(mailBatchId, reviewing = true) }
            idle { policy.release.complete(Unit) }
        }
        assertTrue(fixture.sends.isEmpty())
        assertEditable(secondMailId, fixture[secondMailId])
    }

    @Test
    fun aMissingDraftRetiresTheIndividualGmailPromptAndIgnoresItsAnswer() = mailTest {
        val draft =
            fixture[secondMailId].copy(
                gmailReview = GmailReviewState.READY,
                gmailMessageId = "reviewed",
            )
        fixture[secondMailId] = draft
        fixture.onReviewed = { id, _, answer ->
            if (answer == null) gmailPrompt(id) else GmailSendResult.Declined
        }
        activateWithBatch(secondMailId, reviewingBatch = true)
        step { model.delete(secondMailId, draft) }
        val prompt = model.gmailReviews.value.getValue(secondMailId)
        fixture.reviewStreamHandler = { flow { emit(MailReviewItem(secondMailId, draft = null)) } }
        idle { model.observeBatchResumed(mailBatchId, refresh = true) }
        idle { model.chooseGmail(prompt, prompt.approval.allow) }

        assertEquals(listOf(GmailAction.Trash), fixture.reviewActions)
        assertTrue(model.gmailReviews.value.isEmpty())
        assertTrue(entryOf(secondMailId).unavailable)
        assertFalse(entryOf(secondMailId).busy)
    }

    @Test
    fun aCardReportingAQueuedSendPreventsDiscardWithoutOpeningItsBatch() = mailTest {
        withFirstDeleteHeld {
            fixture[secondMailId] = fixture[secondMailId].copy(status = Status.QUEUED)
            idle { model.activateBatch(otherBatch) }
            assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
        }
        assertEquals(listOf(firstMailId), fixture.deletes)
        batchResult().assertFields(discarded = 1, skipped = 1)
        assertEquals(Status.QUEUED, batchDrafts().last().status)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun aCardConfirmsOnlyResolvedSendsWhenTheResponseIsLost() = mailTest {
        fixture[thirdMailId] = outlookDraft()
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response = SuspendGate()
        completeOnExit(response.release) {
            fixture.onSendBatch = {
                response.hold()
                throw lostResponse()
            }
            step { model.sendBatch(mailBatchId, listOf(firstMailId, secondMailId, thirdMailId)) }
            response.started.await()
            fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENT)
            fixture[secondMailId] = fixture[secondMailId].copy(status = Status.QUEUED)
            fixture[thirdMailId] = fixture[thirdMailId].copy(status = Status.SENDING)
            idle { model.activateBatch(otherBatch) }
            idle { response.release.complete(Unit) }
        }
        batchResult().assertFields(sent = 1, queued = 1, awaitingConfirmation = 1)
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        assertEquals(Status.SENT, rows.getValue(firstMailId).summary?.status)
        assertEquals(Status.QUEUED, rows.getValue(secondMailId).summary?.status)
        assertEquals(MailError.SendUnconfirmed, rows.getValue(thirdMailId).error)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun aSentCardSupersedesAnEarlierQueueReceiptWithoutAReviewStream() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response = holdSendBatch(sendResult(secondMailId, Outcome.QUEUED))
        completeOnExit(response) {
            step { model.sendBatch(mailBatchId, listOf(secondMailId)) }
            fixture[secondMailId] = fixture[secondMailId].copy(status = Status.SENT)
            idle { fixture.emitDraftChange(secondMailId) }
            assertEquals(Status.SENT, batchDrafts().last().status)
            idle { response.complete(Unit) }
        }
        batchResult().assertFields(sent = 1, queued = 0)
        assertEquals(Status.SENT, batchDrafts().last().status)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun aCardConfirmsAGmailDiscardWhenTheResponseIsLost() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response = SuspendGate()
        completeOnExit(response.release) {
            fixture.beforeDelete = { response.hold() }
            fixture.deleteFailure = { lostResponse() }
            step { model.discardBatch(mailBatchId, listOf(secondMailId)) }
            response.started.await()
            fixture[secondMailId] =
                fixture[secondMailId].copy(status = Status.DELETED, detailAvailable = false)
            idle { model.activateBatch(otherBatch) }
            idle { response.release.complete(Unit) }
        }
        batchResult().assertFields(discarded = 1, awaitingConfirmation = 0)
        assertEquals(Status.DELETED, batchDrafts().last().status)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun batchSessionLossRetiresGmailPromptAndQueuedConfirmation() {
        for (immediate in listOf(false, true)) {
            mailTest(immediate = immediate) {
                fixture.onSessionFailure = {}
                val ready =
                    mailDraft("ready")
                        .copy(gmailMessageId = "rev-1", gmailReview = GmailReviewState.READY)
                fixture[firstMailId] = ready
                fixture[secondMailId] = ready.copy(gmailMessageId = "rev-2")
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture.onReviewed = { id, _, answer ->
                    if (answer == null) gmailPrompt(id)
                    else GmailSendResult.Updated(fixture[id].copy(status = Status.SENT))
                }
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                idle {
                    selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId)
                }
                val prompt = model.gmailReviews.value.getValue(firstMailId)
                fixture.beforeBatch = { throw httpError(401) }
                idle { model.observeBatchResumed(mailBatchId, refresh = true) }
                assertTrue(model.gmailReviews.value.isEmpty())
                fixture.beforeBatch = {}
                idle { model.observeBatchResumed(mailBatchId, refresh = true) }
                idle { model.chooseGmail(prompt, prompt.approval.allow) }
                assertEquals(listOf(GmailAction.Send), fixture.reviewActions)
                assertEquals(Status.DRAFT, fixture[firstMailId].status)
                assertEquals(Status.DRAFT, fixture[secondMailId].status)
            }
        }
    }

    @Test
    fun pausedApprovalDetailDoesNotBlockBatchSendOrTrashOnceBatchIsReady() {
        for (write in listOf(MailDraftModel.Write.Send, MailDraftModel.Write.Delete)) {
            mailTest {
                val ready =
                    mailDraft("ready")
                        .copy(gmailMessageId = "rev", gmailReview = GmailReviewState.READY)
                val pending =
                    ready.copy(gmailReview = GmailReviewState.APPROVAL, detailAvailable = false)
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture[firstMailId] = pending
                fixture.onReviewed = { id, _, answer ->
                    if (answer == null) gmailPrompt(id)
                    else {
                        val updated =
                            if (write == MailDraftModel.Write.Send) {
                                ready.copy(status = Status.SENT)
                            } else {
                                ready.copy(
                                    status = Status.DELETED,
                                    gmailReview = GmailReviewState.TRASHED,
                                    detailAvailable = false,
                                )
                            }
                        fixture[id] = updated
                        GmailSendResult.Updated(updated)
                    }
                }
                activateReviewing(firstMailId)
                idle { model.pauseDrafts(listOf(firstMailId)) }
                fixture[firstMailId] = ready
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                idle { selectAndConfirmBatch(write, firstMailId) }
                val prompt = model.gmailReviews.value.getValue(firstMailId)
                idle { model.chooseGmail(prompt, prompt.approval.allow) }
                val expectedStatus =
                    if (write == MailDraftModel.Write.Send) Status.SENT else Status.DELETED
                assertEquals(expectedStatus, fixture[firstMailId].status)
            }
        }
    }

    @Test
    fun pausedOlderReadyDetailCannotRevertNewerBatchSummaryOnSendOrTrash() {
        for (write in listOf(MailDraftModel.Write.Send, MailDraftModel.Write.Delete)) {
            mailTest {
                val older =
                    mailDraft("Old")
                        .copy(gmailMessageId = "rev-1", gmailReview = GmailReviewState.READY)
                val newer =
                    mailDraft("New")
                        .copy(gmailMessageId = "rev-2", gmailReview = GmailReviewState.READY)
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture[firstMailId] = older
                fixture.onReviewed = { id, messageId, answer ->
                    assertEquals("rev-2", messageId)
                    if (answer == null) gmailPrompt(id)
                    else {
                        val trashed =
                            newer.copy(
                                status = Status.DELETED,
                                gmailReview = GmailReviewState.TRASHED,
                                detailAvailable = false,
                            )
                        fixture[id] = trashed
                        GmailSendResult.Updated(trashed)
                    }
                }
                activateReviewing(firstMailId)
                idle { model.pauseDrafts(listOf(firstMailId)) }
                fixture[firstMailId] = newer
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                idle { selectAndConfirmBatch(write, firstMailId) }
                val row = model.batchMemberReviews.value.getValue(mailBatchId).getValue(firstMailId)
                assertEquals("New", row.summary?.subject)
                if (write == MailDraftModel.Write.Delete) {
                    val prompt = model.gmailReviews.value.getValue(firstMailId)
                    idle { model.chooseGmail(prompt, prompt.approval.allow) }
                    assertEquals(Status.DELETED, fixture[firstMailId].status)
                } else {
                    assertEquals(MailError.ReviewChanged, row.error)
                    assertEquals(newer, entryOf(firstMailId).draft)
                    assertTrue(fixture.reviewActions.isEmpty())
                }
            }
        }
    }
}

class MailDraftReadbackTest {
    @Test
    fun aDeniedDetailRetiresAnOlderOutlookDeleteVerification() = mailTest {
        val original = outlookDraft()
        fixture[firstMailId] = original
        fixture.onDelete = { it }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val verification = SuspendGate()
        fixture.onGet = {
            if (fixture.reads.size > 1) throw httpError(403)
            verification.hold()
            original
        }
        completeOnExit(verification.release) {
            step { selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId, secondMailId) }
            verification.started.await()
            activateReviewing(firstMailId)
            assertTrue(entryOf(firstMailId).unavailable)
            idle { verification.release.complete(Unit) }
        }

        assertNull(entryOf(firstMailId).draft)
        assertLocked(firstMailId, error = MailError.DeleteUnconfirmed)
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        assertNull(rows.getValue(firstMailId).summary)
        assertTrue(rows.getValue(secondMailId).canDelete)
        assertEquals(listOf(firstMailId), fixture.deletes)
        batchResult().assertFields(awaitingConfirmation = 1, notStarted = 1)
        assertEquals(
            setOf(secondMailId),
            model.batchReviews.value.getValue(mailBatchId).selectedIds,
        )

        fixture.onGet = null
        idle { model.checkStatus(firstMailId) }
        assertEquals(original, entryOf(firstMailId).draft)
        assertEquals(MailError.WriteRejected, errorOf(firstMailId))
        assertTrue(entryOf(firstMailId).canDelete)
        assertEquals(
            setOf(secondMailId),
            model.batchReviews.value.getValue(mailBatchId).selectedIds,
        )
    }

    @Test
    fun aLateSendReceiptCountsWithoutRestoringDeniedContent() = mailTest {
        val draft = outlookDraft()
        fixture[firstMailId] = draft
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val sent = draft.copy(status = Status.SENT)
        val response = holdSendBatch(sendResult(firstMailId, Outcome.SENT, sent))
        completeOnExit(response) {
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId) }
            fixture.readFailure = httpError(403)
            activateReviewing(firstMailId)
            assertTrue(entryOf(firstMailId).unavailable)
            idle { response.complete(Unit) }
        }

        batchResult().assertFields(sent = 1, awaitingConfirmation = 0)
        assertNull(entryOf(firstMailId).draft)
        val row = model.batchMemberReviews.value.getValue(mailBatchId).getValue(firstMailId)
        assertTrue(row.unavailable)
        assertNull(row.summary)
        assertEquals(listOf(firstMailId), fixture.reads)
        fixture[firstMailId] = sent
        fixture.readFailure = null
        refreshIdle(firstMailId)
        assertStatusClean(firstMailId, Status.SENT)
        assertEquals(listOf(listOf(firstMailId)), fixture.batchSends)
    }

    @Test
    fun aLateIndividualGmailReceiptCannotRestoreAMissingDraft() = mailTest {
        val ready =
            mailDraft("Ready")
                .copy(gmailMessageId = "revision", gmailReview = GmailReviewState.READY)
        fixture[firstMailId] = ready
        val response = SuspendGate()
        fixture.onReviewed = { _, _, _ ->
            response.hold()
            GmailSendResult.Updated(ready.copy(status = Status.SENT))
        }
        activateReviewing(firstMailId)
        completeOnExit(response.release) {
            step { model.send(firstMailId, ready) }
            response.started.await()
            fixture.unavailableBatchMembers = setOf(firstMailId)
            idle { model.activateBatch(mailBatchId) }
            assertTrue(entryOf(firstMailId).unavailable)
            idle { response.release.complete(Unit) }
        }
        assertNull(entryOf(firstMailId).draft)
        assertTrue(entryOf(firstMailId).unavailable)
        assertFalse(entryOf(firstMailId).busy)
        assertEquals(listOf(GmailAction.Send), fixture.reviewActions)
    }

    @Test
    fun lateDetailCannotUndoASentDraftWhileTheNextSendIsPending() = mailTest {
        val first = mailDraft("First").copy(gmailMessageId = "rev-a")
        val second = mailDraft("Second").copy(gmailMessageId = "rev-b")
        fixture.setDrafts(firstMailId to first, secondMailId to second)
        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
        val sendFirst = SuspendGate()
        val sendSecond = SuspendGate()
        val detail = SuspendGate()
        completeOnExit(sendFirst.release, sendSecond.release, detail.release) {
            fixture.onReviewed = { id, _, _ ->
                if (id == secondMailId) {
                    sendSecond.hold()
                    throw httpError(429)
                }
                sendFirst.hold()
                val sent = first.copy(status = Status.SENT)
                fixture[id] = sent
                GmailSendResult.Updated(sent)
            }
            idle { model.activateBatch(mailBatchId, reviewing = true) }
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId) }
            sendFirst.started.await()
            fixture.beforeRead = { if (fixture.reads.last() == firstMailId) detail.hold() }
            activate(firstMailId)
            detail.started.await()
            step { sendFirst.release.complete(Unit) }
            sendSecond.started.await()
            assertEquals(Status.SENT, statusOf(firstMailId))
            step { detail.release.complete(Unit) }
            idle { sendSecond.release.complete(Unit) }
            batchResult().assertFields(sent = 1, rateLimited = true, notStarted = 1)
            assertLocked(firstMailId, status = Status.SENT)
        }
    }

    @Test
    fun aLateBatchSummaryCannotReopenAQueuedSendForDiscard() = mailTest {
        val original = fixture[secondMailId]
        val stream = SuspendGate()
        val send =
            holdSendBatch(
                sendResult(firstMailId, Outcome.SENT),
                sendResult(secondMailId, Outcome.QUEUED),
            )
        completeOnExit(send, stream.release) {
            idle { model.activateBatch(mailBatchId, reviewing = true) }
            step { model.sendBatch(mailBatchId, listOf(firstMailId, secondMailId)) }
            model.closeBatchReview(mailBatchId)
            model.deactivateBatch(mailBatchId)
            fixture.reviewStreamHandler = {
                flow {
                    stream.hold()
                    emit(MailReviewItem(secondMailId, original.toReviewDraft()))
                }
            }
            step { model.activateBatch(otherBatch, reviewing = true) }
            stream.started.await()
            fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENT)
            fixture[secondMailId] = original.copy(status = Status.QUEUED)
            idle { send.complete(Unit) }
            idle { stream.release.complete(Unit) }
            idle { model.discardBatch(otherBatch, listOf(secondMailId)) }
            assertTrue(fixture.deletes.isEmpty())
            assertTrue(fixture.reads.isEmpty())
            val row = checkNotNull(model.batchMemberReviews.value[otherBatch]?.get(secondMailId))
            assertEquals(Status.QUEUED, row.summary?.status)
            assertAllFalse(row.canSend, row.canDelete)

            fixture[secondMailId] = original
            fixture.reviewStreamHandler = null
            idle { fixture.changes.emit(ChatChanges(resync = true)) }
            assertTrue(
                model.batchMemberReviews.value[otherBatch]?.get(secondMailId)?.canSend == true,
            )
        }
    }

    @Test
    fun aSingleSendKeepsTheConfirmationFromANewBatch() =
        verifySingleSendConfirmation(batchAlreadyOpen = false)

    @Test
    fun aRefreshedRowConfirmsASendBeforeTheOlderSendingReceipt() =
        verifySingleSendConfirmation(batchAlreadyOpen = true)

    private fun verifySingleSendConfirmation(batchAlreadyOpen: Boolean) = mailTest {
        val draft = outlookDraft()
        fixture[secondMailId] = draft
        if (batchAlreadyOpen) idle { model.activateBatch(mailBatchId, reviewing = true) }
        activateReviewing(secondMailId)
        val response = SuspendGate()
        completeOnExit(response.release) {
            fixture.onSend = {
                response.hold()
                draft.copy(status = Status.SENDING)
            }
            step { model.send(secondMailId, draft) }
            response.started.await()
            val sent = draft.copy(status = Status.SENT).toReviewDraft()
            fixture.reviewStreamHandler = { flow { emit(MailReviewItem(secondMailId, sent)) } }
            idle {
                if (batchAlreadyOpen) model.observeBatchResumed(mailBatchId, refresh = true)
                else model.activateBatch(mailBatchId, reviewing = true)
            }
            assertLocked(secondMailId, Status.SENT, noError = true)
            assertEquals(MailDraftModel.Write.Send, entryOf(secondMailId).writing)
            idle { response.release.complete(Unit) }
        }
        assertLocked(secondMailId, Status.SENT, noError = true)
        assertEquals(Status.SENT, batchDrafts().last().status)
        assertEquals(listOf(secondMailId), fixture.sends)
    }

    @Test
    fun aLaterSentSummarySupersedesAnEarlyQueueConfirmation() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response = holdSendBatch(sendResult(secondMailId, Outcome.QUEUED))
        completeOnExit(response) {
            step { model.sendBatch(mailBatchId, listOf(secondMailId)) }
            fixture[secondMailId] = fixture[secondMailId].copy(status = Status.QUEUED)
            activateReviewing(secondMailId)
            assertLocked(secondMailId, Status.QUEUED, noError = true)
            fixture[secondMailId] = fixture[secondMailId].copy(status = Status.SENT)
            idle { model.activateBatch(otherBatch, reviewing = true) }
            idle { response.complete(Unit) }
        }
        batchResult().assertFields(sent = 1, queued = 0, awaitingConfirmation = 0)
        assertLocked(secondMailId, Status.SENT, noError = true)
        assertEquals(listOf(listOf(secondMailId)), fixture.batchSends)
    }

    @Test
    fun aChangedSummaryInAnotherBatchStopsAQueuedDiscard() = mailTest {
        withFirstDeleteHeld {
            fixture[secondMailId] = fixture[secondMailId].copy(subject = "Revised")
            idle { model.activateBatch(otherBatch, reviewing = true) }
        }
        assertEquals(listOf(firstMailId), fixture.deletes)
        batchResult().assertFields(discarded = 1, skipped = 1)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun restoringAccessToADraftDoesNotRestoreItsDiscardConfirmation() = mailTest {
        withFirstDeleteHeld {
            fixture.unavailableBatchMembers = setOf(secondMailId)
            idle { model.activateBatch(otherBatch, reviewing = true) }
            fixture.unavailableBatchMembers = emptySet()
            activateReviewing(secondMailId)
            assertLocked(secondMailId)
        }
        assertEquals(listOf(firstMailId), fixture.deletes)
        batchResult().assertFields(discarded = 1, skipped = 1)
        assertEditable(secondMailId, fixture[secondMailId])
    }

    @Test
    fun aNewReviewInvalidatesAStaleGmailDiscardPreflight() = mailTest {
        val draft =
            fixture[secondMailId].copy(
                gmailReview = GmailReviewState.READY,
                gmailMessageId = "reviewed",
            )
        fixture[secondMailId] = draft
        fixture.onReviewed = { _, _, _ -> GmailSendResult.Declined }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        withHeldRead(start = { selectAndConfirmBatch(MailDraftModel.Write.Delete, secondMailId) }) {
            fixture[secondMailId] = draft.copy(subject = "Revised", gmailMessageId = "changed")
            idle { model.activateBatch(otherBatch, reviewing = true) }
        }
        assertTrue(fixture.reviewActions.isEmpty())
        batchResult().assertFields(skipped = 1)
    }

    @Test
    fun aLateGmailPromptCannotAuthorizeDiscardAfterAccessLoss() = mailTest {
        fixture[secondMailId] =
            fixture[secondMailId].copy(
                gmailReview = GmailReviewState.READY,
                gmailMessageId = "reviewed",
            )
        val response = SuspendGate()
        fixture.onReviewed = { id, _, _ ->
            response.hold()
            gmailPrompt(id)
        }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        completeOnExit(response.release) {
            step { selectAndConfirmBatch(MailDraftModel.Write.Delete, secondMailId) }
            response.started.await()
            fixture.reviewStreamHandler = {
                flow { emit(MailReviewItem(secondMailId, draft = null)) }
            }
            idle { model.activateBatch(otherBatch, reviewing = true) }
            idle { response.release.complete(Unit) }
        }
        assertTrue(model.gmailReviews.value.isEmpty())
        assertEquals(listOf(GmailAction.Trash), fixture.reviewActions)
        batchResult().assertFields(skipped = 1)
    }

    @Test
    fun aMissingMemberInARefreshedBatchStopsAQueuedDiscard() = mailTest {
        idle { model.activateBatch(otherBatch, reviewing = true) }
        withFirstDeleteHeld {
            fixture.reviewStreamHandler = {
                flow { emit(MailReviewItem(secondMailId, draft = null)) }
            }
            idle { model.observeBatchResumed(otherBatch, refresh = true) }
        }
        assertEquals(listOf(firstMailId), fixture.deletes)
        batchResult().assertFields(discarded = 1, skipped = 1)
        val row = model.batchMemberReviews.value.getValue(otherBatch).getValue(secondMailId)
        assertTrue(row.unavailable)
        assertNull(row.summary)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun aLostBatchResponseKeepsOnlyUnverifiedSendsUnconfirmed() = mailTest {
        fixture[thirdMailId] = outlookDraft()
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response = SuspendGate()
        completeOnExit(response.release) {
            fixture.onSendBatch = {
                response.hold()
                throw lostResponse()
            }
            val ids = listOf(firstMailId, secondMailId, thirdMailId)
            step { model.sendBatch(mailBatchId, ids) }
            response.started.await()
            fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENT)
            fixture[secondMailId] = fixture[secondMailId].copy(status = Status.QUEUED)
            activateReviewing(*ids.toTypedArray())
            idle { response.release.complete(Unit) }
        }
        assertLocked(firstMailId, Status.SENT, noError = true)
        assertLocked(secondMailId, Status.QUEUED, noError = true)
        assertSendLocked(thirdMailId)
        batchResult().assertFields(sent = 1, queued = 1, awaitingConfirmation = 1)
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        assertNull(rows.getValue(firstMailId).error)
        assertNull(rows.getValue(secondMailId).error)
        assertEquals(MailError.SendUnconfirmed, rows.getValue(thirdMailId).error)
    }

    @Test
    fun aLateInFlightReceiptCannotUndoAnAlreadyObservedSend() = mailTest {
        val outlook = outlookDraft()
        fixture[thirdMailId] = outlook
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response =
            holdSendBatch(
                sendResult(firstMailId, Outcome.SENT),
                sendResult(secondMailId, Outcome.QUEUED),
                sendResult(thirdMailId, Outcome.SENDING, outlook.copy(status = Status.SENDING)),
            )
        val ids = listOf(firstMailId, secondMailId, thirdMailId)
        completeOnExit(response) {
            step { model.sendBatch(mailBatchId, ids) }
            for (id in ids) fixture[id] = fixture[id].copy(status = Status.SENT)
            activateReviewing(secondMailId, thirdMailId)
            idle { response.complete(Unit) }
        }
        for (id in listOf(secondMailId, thirdMailId)) {
            assertLocked(id, Status.SENT, noError = true)
            val row = model.batchMemberReviews.value.getValue(mailBatchId).getValue(id)
            assertEquals(Status.SENT, row.summary?.status)
            assertNull(row.error)
        }
        batchResult().assertFields(sent = 3, queued = 0, awaitingConfirmation = 0)
    }

    @Test
    fun aFreshDetailRecoversAFailedSummaryButNotAnUnavailableBatchRow() = mailTest {
        fun row(id: String) = model.batchMemberReviews.value.getValue(mailBatchId).getValue(id)
        fixture.reviewStreamHandler = {
            flow {
                emit(MailReviewItem(firstMailId, fixture[firstMailId].toReviewDraft()))
                emit(MailReviewItem(secondMailId, draft = null))
            }
        }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        assertTrue(row(secondMailId).unavailable)
        fixture.reviewStreamHandler = {
            flow {
                emit(MailReviewItem(firstMailId, draft = null, failed = true))
                emit(MailReviewItem(secondMailId, draft = null, failed = true))
            }
        }
        idle { model.observeBatchResumed(mailBatchId, refresh = true) }
        assertTrue(row(firstMailId).failed)
        assertTrue(row(secondMailId).unavailable)
        activateReviewing(firstMailId, secondMailId)
        deactivate(firstMailId, secondMailId)
        val recovered = row(firstMailId)
        assertEquals(fixture[firstMailId].toReviewDraft(), recovered.summary)
        assertAllTrue(recovered.canSend, recovered.canDelete)
        val unavailable = row(secondMailId)
        assertTrue(unavailable.unavailable)
        assertNull(unavailable.summary)
        assertAllFalse(unavailable.canSend, unavailable.canDelete)
    }

    private suspend fun MailTestScope.sendWithoutReceipt() {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        fixture.onSendBatch = { throw lostResponse() }
        assertEquals(1, sendBatch(secondMailId).awaitingConfirmation)
    }

    @Test
    fun aLateSummaryCannotUndoAQueueConfirmedByCheckStatus() = mailTest {
        val original = fixture[secondMailId]
        sendWithoutReceipt()
        val stream = SuspendGate()
        completeOnExit(stream.release) {
            fixture.reviewStreamHandler = {
                flow {
                    stream.hold()
                    emit(MailReviewItem(secondMailId, original.toReviewDraft()))
                }
            }
            step { model.observeBatchResumed(mailBatchId, refresh = true) }
            stream.started.await()
            activateReviewing(secondMailId)
            assertSendLocked(secondMailId)
            fixture[secondMailId] = original.copy(status = Status.QUEUED)
            idle { model.checkStatus(secondMailId) }
            assertLocked(secondMailId, Status.QUEUED, noError = true)
            deactivate(secondMailId)
            idle { stream.release.complete(Unit) }
        }
        discardBatch(secondMailId)
        assertTrue(fixture.deletes.isEmpty())
        assertEquals(Status.QUEUED, batchDrafts().last().status)
    }

    @Test
    fun aLateDetailCannotUndoAQueueConfirmedByBatchReview() = mailTest {
        sendWithoutReceipt()
        model.closeBatchReview(mailBatchId)
        model.deactivateBatch(mailBatchId)
        withHeldRead(start = { model.activate(listOf(secondMailId)) }) {
            fixture[secondMailId] = fixture[secondMailId].copy(status = Status.QUEUED)
            idle { model.activateBatch(mailBatchId, reviewing = true) }
            assertEquals(Status.QUEUED, batchDrafts().last().status)
        }
        discardBatch(secondMailId)
        assertTrue(fixture.deletes.isEmpty())
        assertLocked(secondMailId, Status.QUEUED, noError = true)
    }

    @Test
    fun aConfirmedBatchStatusRecoversTheDetailAfterAnUnconfirmedReadFailure() = mailTest {
        sendWithoutReceipt()
        fixture.readFailure = httpError(409, "GMAIL_DRAFT_READ_TIMEOUT")
        activateReviewing(secondMailId)
        assertSendLocked(secondMailId)
        fixture.readFailure = null
        fixture[secondMailId] = fixture[secondMailId].copy(status = Status.QUEUED)
        idle { model.observeBatchResumed(mailBatchId, refresh = true) }
        assertLocked(secondMailId, Status.QUEUED, noError = true)
        assertEquals(listOf(secondMailId, secondMailId), fixture.reads)
    }

    @Test
    fun aQueueReceiptWithoutADraftKeepsTheFirstReadTimeoutRetryable() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val send = holdSendBatch(sendResult(secondMailId, Outcome.QUEUED))
        completeOnExit(send) {
            step { model.sendBatch(mailBatchId, listOf(secondMailId)) }
            fixture.readFailure = httpError(409, "GMAIL_DRAFT_READ_TIMEOUT")
            activateReviewing(secondMailId)
            assertLocked(secondMailId, error = MailError.GmailReadTimeout)
            fixture.readFailure = null
            fixture[secondMailId] = fixture[secondMailId].copy(status = Status.QUEUED)
            idle { send.complete(Unit) }
        }
        assertLocked(secondMailId, error = MailError.GmailReadTimeout)
        assertEquals(listOf(secondMailId), fixture.reads)
        idle { model.retryTimedOutDraft(secondMailId) }
        assertLocked(secondMailId, Status.QUEUED, noError = true)
    }
}

class MailDraftBatchResultTest {
    @Test
    fun lateApprovalReadFailureCannotRejectARemoteTrashInProgress() {
        for (status in listOf(403, 429)) {
            mailTest {
                val ready =
                    mailDraft("First")
                        .copy(gmailReview = GmailReviewState.READY, gmailMessageId = "rev")
                fixture[firstMailId] = ready
                fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
                activateWithBatch(firstMailId, reviewingBatch = true)
                idle {
                    selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId, secondMailId)
                }
                val read = SuspendGate()
                completeOnExit(read.release) {
                    fixture.onGet = {
                        read.hold()
                        throw httpError(status)
                    }
                    step { fixture.emitDraftChange(firstMailId) }
                    read.started.await()
                    fixture[firstMailId] =
                        ready.copy(gmailReview = GmailReviewState.TRASHING, detailAvailable = false)
                    idle { model.activateBatch("other-batch", reviewing = true) }
                    assertTrue(model.gmailReviews.value.isEmpty())
                    fixture.onGet = null
                    idle { read.release.complete(Unit) }
                }
                batchResult()
                    .assertFields(
                        awaitingConfirmation = 1,
                        notStarted = 1,
                        rateLimited = status == 429,
                    )
                assertEquals(listOf(GmailAction.Trash), fixture.reviewActions)
                assertTrue(fixture.deletes.isEmpty())
                if (status == 403) assertNull(entryOf(firstMailId).draft)
                assertLocked(firstMailId, error = MailError.DeleteUnconfirmed)
            }
        }
    }

    private enum class Confirmation {
        BeforeResponseLoss,
        DuringNextWrite,
        Missing,
    }

    private fun MailTestScope.prepareSequentialSend() {
        fixture[firstMailId] = mailDraft("First").copy(gmailMessageId = "rev-a")
        fixture[secondMailId] = mailDraft("Second").copy(gmailMessageId = "rev-b")
        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
    }

    @Test
    fun sequentialSendCountsConfirmationsUntilTheBatchFinishes() = runTest {
        for (confirmation in Confirmation.entries) {
            withMailScope {
                prepareSequentialSend()
                val first = SuspendGate()
                val second = SuspendGate()
                fixture.onReviewed = { id, _, _ ->
                    if (id == firstMailId) {
                        first.hold()
                        throw lostResponse()
                    }
                    second.hold()
                    fixture[id] = fixture[id].copy(status = Status.SENT)
                    GmailSendResult.Updated(fixture[id])
                }
                verifyLostResponse(MailDraftModel.Write.Send, confirmation, first, second)
                assertEquals(listOf(GmailAction.Send, GmailAction.Send), fixture.reviewActions)
            }
        }
    }

    @Test
    fun discardCountsConfirmationsEvenAfterReleasingTheFirstDraft() = runTest {
        for (confirmation in Confirmation.entries) {
            withMailScope {
                val first = SuspendGate()
                val second = SuspendGate()
                fixture.beforeDelete = {
                    if (fixture.deletes.last() == firstMailId) first.hold() else second.hold()
                }
                fixture.deleteFailure = { if (it == firstMailId) lostResponse() else null }
                verifyLostResponse(MailDraftModel.Write.Delete, confirmation, first, second)
                assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
            }
        }
    }

    private suspend fun MailTestScope.verifyLostResponse(
        action: MailDraftModel.Write,
        confirmation: Confirmation,
        first: SuspendGate,
        second: SuspendGate,
    ) {
        val sending = action == MailDraftModel.Write.Send
        val status = if (sending) Status.SENT else Status.DELETED
        suspend fun confirmFirst() {
            fixture[firstMailId] =
                fixture[firstMailId].copy(status = status, detailAvailable = sending)
            idle { model.activateBatch(otherBatch) }
            assertEquals(status, batchDrafts().first().status)
        }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        completeOnExit(first.release, second.release) {
            step { selectAndConfirmBatch(action, firstMailId, secondMailId) }
            first.started.await()
            if (confirmation == Confirmation.BeforeResponseLoss) confirmFirst()
            step { first.release.complete(Unit) }
            second.started.await()
            if (confirmation == Confirmation.DuringNextWrite) confirmFirst()
            idle { second.release.complete(Unit) }
        }
        val unknown = if (confirmation == Confirmation.Missing) 1 else 0
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        assertEquals(status, rows.getValue(secondMailId).summary?.status)
        if (unknown == 0) {
            assertEquals(status, rows.getValue(firstMailId).summary?.status)
            assertNull(rows.getValue(firstMailId).error)
        } else {
            assertEquals(
                if (sending) MailError.SendUnconfirmed else MailError.DeleteUnconfirmed,
                rows.getValue(firstMailId).error,
            )
        }
        batchResult()
            .assertFields(
                sent = if (sending) 2 - unknown else 0,
                discarded = if (sending) 0 else 2 - unknown,
                awaitingConfirmation = unknown,
                clearedIds = setOf(firstMailId, secondMailId),
            )
    }

    @Test
    fun aSentDetailReplacesTheFirstQueueReceiptWhileTheSecondSendIsPending() = mailTest {
        prepareSequentialSend()
        val second = SuspendGate()
        fixture.onReviewed = { id, _, _ ->
            if (id == secondMailId) second.hold()
            val status = if (id == firstMailId) Status.QUEUED else Status.SENT
            fixture[id] = fixture[id].copy(status = status)
            GmailSendResult.Updated(fixture[id])
        }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        completeOnExit(second.release) {
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId) }
            second.started.await()
            assertEquals(Status.QUEUED, batchDrafts().first().status)
            fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENT)
            activateReviewing(firstMailId)
            assertStatusClean(firstMailId, Status.SENT)
            idle { second.release.complete(Unit) }
        }
        batchResult().assertFields(sent = 2, queued = 0, awaitingConfirmation = 0)
    }

    @Test
    fun aSendApprovedElsewhereCanStillBeConfirmedWhileTheNextPromptIsOpen() = mailTest {
        prepareSequentialSend()
        fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId) }
        assertTrue(firstMailId in model.gmailReviews.value)

        fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENDING)
        idle { fixture.emitDraftChange(firstMailId) }
        assertTrue(secondMailId in model.gmailReviews.value)
        fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENT)
        activateReviewing(firstMailId)
        fixture[secondMailId] = fixture[secondMailId].copy(status = Status.SENDING)
        idle { fixture.emitDraftChange(secondMailId) }

        assertEquals(listOf(GmailAction.Send, GmailAction.Send), fixture.reviewActions)
        assertEquals(listOf(Status.SENT, Status.SENDING), batchDrafts().map { it.status })
        batchResult().assertFields(sent = 1, awaitingConfirmation = 1, notStarted = 0)
    }

    @Test
    fun aBatchCardCanFinishGmailApprovalBeforeThePromptReadReturns() = runTest {
        for (status in listOf(Status.SENT, Status.QUEUED, Status.SENDING, Status.DELETED)) {
            withMailScope {
                prepareSequentialSend()
                val discard = status == Status.DELETED
                val action = if (discard) MailDraftModel.Write.Delete else MailDraftModel.Write.Send
                fixture[firstMailId] =
                    fixture[firstMailId].copy(gmailReview = GmailReviewState.READY)
                fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                step { selectAndConfirmBatch(action, firstMailId) }
                val prompt = model.gmailReviews.value.getValue(firstMailId)
                fixture[firstMailId] =
                    fixture[firstMailId].copy(
                        status = status,
                        detailAvailable = !discard,
                        gmailReview = GmailReviewState.TRASHED.takeIf { discard },
                    )
                withHeldRead(start = { fixture.emitDraftChange(firstMailId) }) {
                    assertEquals(status, batchDrafts().first().status)
                    assertTrue(model.gmailReviews.value.isEmpty())
                    model.chooseGmail(prompt, prompt.approval.allow)
                }
                assertEquals(
                    listOf(if (discard) GmailAction.Trash else GmailAction.Send),
                    fixture.reviewActions,
                )
                batchResult()
                    .assertFields(
                        sent = if (status == Status.SENT) 1 else 0,
                        queued = if (status == Status.QUEUED) 1 else 0,
                        awaitingConfirmation = if (status == Status.SENDING) 1 else 0,
                        discarded = if (discard) 1 else 0,
                        skipped = 0,
                    )
            }
        }
    }

    @Test
    fun aLateGmailPromptCannotEraseASendObservedInDetail() = runTest {
        for (status in listOf(Status.QUEUED, Status.SENT)) {
            withMailScope {
                prepareSequentialSend()
                val response = SuspendGate()
                fixture.onReviewed = { id, _, _ ->
                    response.hold()
                    gmailPrompt(id)
                }
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                completeOnExit(response.release) {
                    step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId) }
                    response.started.await()
                    fixture[firstMailId] = fixture[firstMailId].copy(status = status)
                    activateReviewing(firstMailId)
                    idle { response.release.complete(Unit) }
                }
                assertStatusClean(firstMailId, status)
                assertTrue(model.gmailReviews.value.isEmpty())
                batchResult()
                    .assertFields(
                        sent = if (status == Status.SENT) 1 else 0,
                        queued = if (status == Status.QUEUED) 1 else 0,
                        skipped = 0,
                    )
            }
        }
    }

    @Test
    fun aTemporaryGmailSendClaimDoesNotLockTheDraftAfterDeclining() = mailTest {
        prepareSequentialSend()
        val draft = fixture[firstMailId]
        val claim = SuspendGate()
        fixture.onReviewed = { id, _, answer ->
            if (answer == null) gmailPrompt(id)
            else {
                fixture[id] = draft.copy(status = Status.SENDING)
                claim.hold()
                fixture[id] = draft
                GmailSendResult.Declined
            }
        }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        completeOnExit(claim.release) {
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId) }
            val prompt = model.gmailReviews.value.getValue(firstMailId)
            step { model.chooseGmail(prompt, prompt.approval.deny) }
            claim.started.await()
            activateReviewing(firstMailId)
            assertEquals(Status.SENDING, statusOf(firstMailId))
            idle { claim.release.complete(Unit) }
        }
        refreshIdle(firstMailId)
        assertEditable(firstMailId, draft)
        assertTrue(
            model.batchMemberReviews.value.getValue(mailBatchId).getValue(firstMailId).canSend,
        )
        batchResult().assertFields(skipped = 1, awaitingConfirmation = 0)
    }

    @Test
    fun aRateLimitedApprovalReadStopsOnlyTheRemainingSends() = mailTest {
        prepareSequentialSend()
        fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId) }
        assertTrue(firstMailId in model.gmailReviews.value)
        val read = SuspendGate()
        completeOnExit(read.release) {
            fixture.beforeRead = {
                read.hold()
                throw httpError(429)
            }
            fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENT)
            step { fixture.emitDraftChange(firstMailId) }
            read.started.await()
            assertEquals(Status.SENT, batchDrafts().first().status)
            idle { read.release.complete(Unit) }
        }
        assertEquals(listOf(GmailAction.Send), fixture.reviewActions)
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        assertNull(rows.getValue(firstMailId).error)
        assertTrue(rows.getValue(secondMailId).canSend)
        batchResult().assertFields(sent = 1, rateLimited = true, notStarted = 1)
    }

    @Test
    fun anIndividualRetryCannotChangeTheEarlierDiscardResult() = mailTest {
        fixture[firstMailId] = outlookDraft()
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val second = SuspendGate()
        fixture.onDelete = { it }
        fixture.beforeRead = { throw lostResponse() }
        fixture.beforeDelete = { if (fixture.deletes.last() == secondMailId) second.hold() }
        completeOnExit(second.release) {
            step { selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId, secondMailId) }
            second.started.await()
            fixture.beforeRead = {}
            activateReviewing(firstMailId)
            assertEquals(MailError.WriteRejected, errorOf(firstMailId))
            assertTrue(entryOf(firstMailId).canDelete)
            fixture.onDelete = { it.copy(status = Status.DELETED, detailAvailable = false) }
            idle { model.delete(firstMailId, fixture[firstMailId]) }
            assertStatusClean(firstMailId, Status.DELETED)
            idle { second.release.complete(Unit) }
        }
        assertEquals(listOf(firstMailId, secondMailId, firstMailId), fixture.deletes)
        batchResult().assertFields(discarded = 1, failed = 1, awaitingConfirmation = 0)
    }

    @Test
    fun anInterruptedDiscardDistinguishesTheSubmittedDraftFromTheUnstartedOne() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        fixture.beforeDelete = { throw CancellationException("Interrupted after dispatch") }
        idle { selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId, secondMailId) }
        assertEquals(listOf(firstMailId), fixture.deletes)
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        assertEquals(MailError.DeleteUnconfirmed, rows.getValue(firstMailId).error)
        assertTrue(rows.getValue(secondMailId).canDelete)
        batchResult()
            .assertFields(
                awaitingConfirmation = 1,
                notStarted = 1,
                clearedIds = setOf(firstMailId),
            )
    }

    @Test
    fun batchGmailTrashApprovedElsewhereTracksTrashingAndCountsDiscarded() {
        for (finishBeforeBatchEnds in listOf(false, true)) {
            mailTest {
                val readyA =
                    mailDraft("First")
                        .copy(gmailMessageId = "rev-1", gmailReview = GmailReviewState.READY)
                val readyB =
                    mailDraft("Second")
                        .copy(gmailMessageId = "rev-2", gmailReview = GmailReviewState.READY)
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture[firstMailId] = readyA
                fixture[secondMailId] = readyB
                fixture.onReviewed = { id, _, answer ->
                    if (answer == null) gmailPrompt(id)
                    else {
                        val moved =
                            fixture[id].copy(
                                status = Status.DELETED,
                                gmailReview = GmailReviewState.TRASHED,
                                detailAvailable = false,
                            )
                        fixture[id] = moved
                        GmailSendResult.Updated(moved)
                    }
                }
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                val targets =
                    if (finishBeforeBatchEnds) arrayOf(firstMailId, secondMailId)
                    else arrayOf(firstMailId)
                idle { selectAndConfirmBatch(MailDraftModel.Write.Delete, *targets) }
                assertTrue(firstMailId in model.gmailReviews.value)
                fixture[firstMailId] =
                    readyA.copy(gmailReview = GmailReviewState.TRASHING, detailAvailable = false)
                idle { fixture.emitDraftChange(firstMailId) }
                if (finishBeforeBatchEnds) {
                    val promptB = model.gmailReviews.value.getValue(secondMailId)
                    fixture[firstMailId] =
                        readyA.copy(
                            status = Status.DELETED,
                            gmailReview = GmailReviewState.TRASHED,
                            detailAvailable = false,
                        )
                    idle { fixture.emitDraftChange(firstMailId) }
                    idle { model.chooseGmail(promptB, promptB.approval.allow) }
                    batchResult().assertFields(discarded = 2, skipped = 0, awaitingConfirmation = 0)
                } else {
                    val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                    assertEquals(MailError.DeleteUnconfirmed, rows.getValue(firstMailId).error)
                    batchResult().assertFields(discarded = 0, skipped = 0, awaitingConfirmation = 1)
                }
            }
        }
    }

    @Test
    fun nonSequentialBatchSendPreservesConfirmedDraftOnLateRateLimitOrConflict() {
        for (failure in listOf(httpError(429), httpError(409))) {
            mailTest {
                fixture[firstMailId] = outlookDraft()
                fixture[secondMailId] = outlookDraft("Second")
                val gate = SuspendGate()
                fixture.onSendBatch = {
                    gate.hold()
                    throw failure
                }
                activateWithBatch(firstMailId, secondMailId, reviewingBatch = true)
                completeOnExit(gate.release) {
                    step {
                        selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId)
                    }
                    gate.started.await()
                    fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENT)
                    idle { fixture.emitDraftChange(firstMailId) }
                    assertEquals(Status.SENT, statusOf(firstMailId))
                    idle { gate.release.complete(Unit) }
                }
                val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                assertNull(errorOf(firstMailId))
                assertNull(rows.getValue(firstMailId).error)
                if (failure.status == 429) {
                    assertEquals(MailError.RateLimited, rows.getValue(secondMailId).error)
                    batchResult().assertFields(sent = 1, notStarted = 1, rateLimited = true)
                } else {
                    assertEquals(MailError.WriteRejected, rows.getValue(secondMailId).error)
                    batchResult().assertFields(sent = 1, failed = 1)
                }
            }
        }
    }

    @Test
    fun singleSendConfirmedBeforeLateRateLimitOrConflictStaysClean() {
        for (failure in listOf(httpError(429), httpError(409), httpError(400))) {
            mailTest {
                val ready =
                    mailDraft("ready")
                        .copy(gmailMessageId = "rev", gmailReview = GmailReviewState.READY)
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture[firstMailId] = ready
                val postGate = SuspendGate()
                fixture.onReviewed = { id, _, answer ->
                    if (answer == null) gmailPrompt(id)
                    else {
                        postGate.hold()
                        throw failure
                    }
                }
                activateWithBatch(firstMailId, reviewingBatch = true)
                idle { model.send(firstMailId, ready) }
                val prompt = model.gmailReviews.value.getValue(firstMailId)
                completeOnExit(postGate.release) {
                    step { model.chooseGmail(prompt, prompt.approval.allow) }
                    postGate.started.await()
                    idle { model.pauseDrafts(listOf(firstMailId)) }
                    fixture[firstMailId] = ready.copy(status = Status.SENT)
                    idle { model.observeBatchResumed(mailBatchId, refresh = true) }
                    assertEquals(Status.SENT, statusOf(firstMailId))
                    idle { postGate.release.complete(Unit) }
                }
                assertStatusClean(firstMailId, Status.SENT)
                assertNull(
                    model.batchMemberReviews.value
                        .getValue(mailBatchId)
                        .getValue(firstMailId)
                        .error,
                )
            }
        }
    }

    @Test
    fun batchSendItemErrorsDoNotStampAlreadySentDraft() {
        val cases =
            listOf(
                MailDraftBatchSendOutcome.RATE_LIMITED to MailDraftBatchSendOutcome.NOT_STARTED,
                MailDraftBatchSendOutcome.FAILED to MailDraftBatchSendOutcome.RATE_LIMITED,
            )
        for ((firstOutcome, secondOutcome) in cases) {
            mailTest {
                fixture[firstMailId] = outlookDraft("First")
                fixture[secondMailId] = outlookDraft("Second")
                val gate = SuspendGate()
                fixture.onSendBatch = {
                    gate.hold()
                    MailDraftBatchSendResponse(
                        listOf(
                            MailDraftBatchSendResult(firstMailId, firstOutcome),
                            MailDraftBatchSendResult(secondMailId, secondOutcome),
                        ),
                    )
                }
                activateWithBatch(firstMailId, secondMailId, reviewingBatch = true)
                completeOnExit(gate.release) {
                    step {
                        selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId)
                    }
                    gate.started.await()
                    fixture[firstMailId] = fixture[firstMailId].copy(status = Status.SENT)
                    idle { fixture.emitDraftChange(firstMailId) }
                    assertEquals(Status.SENT, statusOf(firstMailId))
                    idle { gate.release.complete(Unit) }
                }
                val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                assertStatusClean(firstMailId, Status.SENT)
                assertNull(rows.getValue(firstMailId).error)
                if (secondOutcome == MailDraftBatchSendOutcome.RATE_LIMITED) {
                    assertEquals(MailError.RateLimited, rows.getValue(secondMailId).error)
                    batchResult().assertFields(failed = 1, notStarted = 1, rateLimited = true)
                } else {
                    batchResult().assertFields(notStarted = 2, rateLimited = true)
                }
            }
        }
    }

    @Test
    fun nonReviewableDraftTransitionsDoNotStampReviewChanged() {
        mailTest {
            val ready =
                mailDraft("First")
                    .copy(gmailMessageId = "rev-1", gmailReview = GmailReviewState.READY)
            val trashing =
                ready.copy(gmailReview = GmailReviewState.TRASHING, detailAvailable = false)
            fixture.onSwitches = { setOf("_googleOAuthRemediation") }
            fixture[firstMailId] = ready
            fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
            activateReviewing(firstMailId)
            idle { model.delete(firstMailId, ready) }
            fixture[firstMailId] = trashing
            idle { fixture.emitDraftChange(firstMailId) }
            assertEquals(GmailReviewState.TRASHING, entryOf(firstMailId).draft?.gmailReview)
            assertNull(errorOf(firstMailId))
        }

        // Queued batch send/discard preflight seeing needsReconnect or TRASHING skips cleanly.
        for (write in listOf(MailDraftModel.Write.Send, MailDraftModel.Write.Delete)) {
            mailTest {
                val draftA =
                    mailDraft("A")
                        .copy(gmailMessageId = "rev-a", gmailReview = GmailReviewState.READY)
                val draftB =
                    mailDraft("B")
                        .copy(
                            gmailMessageId = "rev-b",
                            gmailReview =
                                if (write == MailDraftModel.Write.Delete) GmailReviewState.READY
                                else null,
                        )
                fixture.onSwitches = { setOf("_googleOAuthRemediation") }
                fixture[firstMailId] = draftA
                fixture[secondMailId] = draftB
                val firstGate = SuspendGate()
                fixture.onReviewed = { id, _, answer ->
                    if (id == firstMailId && answer != null) {
                        firstGate.hold()
                        val done =
                            if (write == MailDraftModel.Write.Send) {
                                draftA.copy(status = Status.SENT)
                            } else {
                                draftA.copy(
                                    status = Status.DELETED,
                                    gmailReview = GmailReviewState.TRASHED,
                                    detailAvailable = false,
                                )
                            }
                        fixture[id] = done
                        GmailSendResult.Updated(done)
                    } else {
                        gmailPrompt(id)
                    }
                }
                if (write == MailDraftModel.Write.Send) {
                    activateWithBatch(firstMailId, secondMailId, reviewingBatch = true)
                    idle { model.pauseDrafts(listOf(secondMailId)) }
                } else {
                    idle { model.activateBatch(mailBatchId, reviewing = true) }
                }
                completeOnExit(firstGate.release) {
                    idle { selectAndConfirmBatch(write, firstMailId, secondMailId) }
                    val promptA = model.gmailReviews.value.getValue(firstMailId)
                    step { model.chooseGmail(promptA, promptA.approval.allow) }
                    firstGate.started.await()
                    fixture[secondMailId] =
                        if (write == MailDraftModel.Write.Send) draftB.asReconnect()
                        else
                            draftB.copy(
                                gmailReview = GmailReviewState.TRASHING,
                                detailAvailable = false,
                            )
                    idle { firstGate.release.complete(Unit) }
                }
                val row =
                    model.batchMemberReviews.value.getValue(mailBatchId).getValue(secondMailId)
                assertNull(row.error)
                if (write == MailDraftModel.Write.Send) {
                    assertTrue(entryOf(secondMailId).draft?.needsReconnect == true)
                    assertNull(errorOf(secondMailId))
                    batchResult().assertFields(sent = 1, skipped = 1)
                } else {
                    assertEquals(GmailReviewState.TRASHING, row.summary?.gmailReview)
                    batchResult().assertFields(discarded = 1, skipped = 1)
                }
            }
        }
    }

    @Test
    fun reconciledTerminalStatusClearsStaleGmailReviewAndPreservesTrashed() {
        // 1. Batch card confirming DELETED clears stale TRASHING on both row and paused detail.
        mailTest {
            val readyA =
                mailDraft("A").copy(gmailMessageId = "rev-a", gmailReview = GmailReviewState.READY)
            val readyB =
                mailDraft("B").copy(gmailMessageId = "rev-b", gmailReview = GmailReviewState.READY)
            val trashingA =
                readyA.copy(gmailReview = GmailReviewState.TRASHING, detailAvailable = false)
            val trashedA =
                readyA.copy(
                    status = Status.DELETED,
                    gmailReview = GmailReviewState.TRASHED,
                    detailAvailable = false,
                )
            fixture.onSwitches = { setOf("_googleOAuthRemediation") }
            fixture.setDrafts(firstMailId to readyA, secondMailId to readyB)
            fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
            activateWithBatch(firstMailId, reviewingBatch = true)
            idle { selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId, secondMailId) }
            fixture[firstMailId] = trashingA
            idle { fixture.emitDraftChange(firstMailId) }
            idle { model.pauseDrafts(listOf(firstMailId)) }
            fixture[firstMailId] = trashedA
            idle { model.observeBatchResumed(mailBatchId, refresh = true) }
            val row = model.batchMemberReviews.value.getValue(mailBatchId).getValue(firstMailId)
            assertEquals(Status.DELETED, row.summary?.status)
            assertNull(row.summary?.gmailReview)
            assertEquals(Status.DELETED, entryOf(firstMailId).draft?.status)
            assertNull(entryOf(firstMailId).draft?.gmailReview)
        }

        // 2. Review stream delivering TRASHED updates paused detail from TRASHING to TRASHED.
        mailTest {
            val readyA =
                mailDraft("A").copy(gmailMessageId = "rev-a", gmailReview = GmailReviewState.READY)
            val trashingA =
                readyA.copy(gmailReview = GmailReviewState.TRASHING, detailAvailable = false)
            val trashedA =
                readyA.copy(
                    status = Status.DELETED,
                    gmailReview = GmailReviewState.TRASHED,
                    detailAvailable = false,
                )
            fixture.onSwitches = { setOf("_googleOAuthRemediation") }
            fixture[firstMailId] = readyA
            fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
            activateWithBatch(firstMailId, reviewingBatch = true)
            idle { selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId) }
            fixture[firstMailId] = trashingA
            idle { fixture.emitDraftChange(firstMailId) }
            idle { model.pauseDrafts(listOf(firstMailId)) }
            val streamGate = SuspendGate()
            fixture.reviewStreamHandler = {
                flow {
                    streamGate.hold()
                    emit(MailReviewItem(firstMailId, trashedA.toReviewDraft()))
                }
            }
            completeOnExit(streamGate.release) {
                step { model.activateBatch("other-batch", reviewing = true) }
                streamGate.started.await()
                fixture[firstMailId] = trashedA
                idle { streamGate.release.complete(Unit) }
            }
            assertEquals(Status.DELETED, entryOf(firstMailId).draft?.status)
            assertEquals(GmailReviewState.TRASHED, entryOf(firstMailId).draft?.gmailReview)
        }

        // 3. Stale APPROVAL stream item after terminal batch card DELETED stays deleted cleanly.
        mailTest {
            val approvalA =
                mailDraft("A")
                    .copy(
                        gmailMessageId = "rev-a",
                        gmailReview = GmailReviewState.APPROVAL,
                        detailAvailable = false,
                    )
            val trashedA =
                approvalA.copy(status = Status.DELETED, gmailReview = GmailReviewState.TRASHED)
            fixture.onSwitches = { setOf("_googleOAuthRemediation") }
            fixture[firstMailId] = approvalA
            idle { model.activateBatch(mailBatchId, reviewing = true) }
            fixture[firstMailId] = trashedA
            fixture.reviewStreamHandler = {
                flow { emit(MailReviewItem(firstMailId, approvalA.toReviewDraft())) }
            }
            idle { model.observeBatchResumed(mailBatchId, refresh = true) }
            val row = model.batchMemberReviews.value.getValue(mailBatchId).getValue(firstMailId)
            assertEquals(Status.DELETED, row.summary?.status)
            assertNull(row.summary?.gmailReview)
        }
    }

    @Test
    fun batchCardConfirmingDeletedDuringDiscardPromptRefreshesVisibleDetail() = mailTest {
        val readyA =
            mailDraft("A").copy(gmailMessageId = "rev-a", gmailReview = GmailReviewState.READY)
        val trashedA =
            readyA.copy(
                status = Status.DELETED,
                gmailReview = GmailReviewState.TRASHED,
                detailAvailable = false,
            )
        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
        fixture[firstMailId] = readyA
        fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
        activateWithBatch(firstMailId, reviewingBatch = true)
        idle { selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId) }
        assertTrue(firstMailId in model.gmailReviews.value)
        fixture[firstMailId] = trashedA
        // Card-only refresh on a second batch confirms DELETED without starting a review stream.
        idle { model.activateBatch("other-batch", reviewing = false) }
        assertEquals(Status.DELETED, entryOf(firstMailId).draft?.status)
        assertEquals(GmailReviewState.TRASHED, entryOf(firstMailId).draft?.gmailReview)
        batchResult().assertFields(discarded = 1, skipped = 0, awaitingConfirmation = 0)
    }
}

class MailDraftBulkModelTest {
    @Test
    fun bulkSendHandlesSentQueuedSendingDeletedAndSkippedWithoutGetStorm() = mailTest {
        val sentDraft = mailDraft("First")
        val outlook = outlookDraft("Third")
        val deletedDraft = mailDraft("Fourth")
        val allIds = arrayOf(firstMailId, secondMailId, thirdMailId, fourthMailId, fifthMailId)
        fixture.setDrafts(
            firstMailId to sentDraft,
            secondMailId to mailDraft("Second"),
            thirdMailId to outlook,
            fourthMailId to deletedDraft,
            fifthMailId to mailDraft("Fifth"),
        )
        activateWithBatch(*allIds)
        val readsBefore = fixture.reads.size
        val batchReadsBefore = fixture.batchReads.size
        respondBatch(
            sendResult(firstMailId.uppercase(), Outcome.SENT, sentDraft.copy(status = Status.SENT)),
            sendResult(secondMailId, Outcome.QUEUED),
            sendResult(thirdMailId, Outcome.SENDING, outlook.copy(status = Status.SENDING)),
            sendResult(
                fourthMailId,
                Outcome.DELETED,
                deletedDraft.copy(status = Status.DELETED, detailAvailable = false),
            ),
            sendResult(fifthMailId, Outcome.SKIPPED),
        )
        sendBatch(*allIds)
            .assertFields(
                sent = 1,
                queued = 1,
                awaitingConfirmation = 1,
                deleted = 1,
                skipped = 1,
                failed = 0,
                clearedIds = allIds.toSet(),
            )
        assertEquals(Status.SENT, statusOf(firstMailId))
        assertStatusClean(secondMailId, Status.QUEUED)
        assertSendLocked(thirdMailId, Status.SENDING)
        assertEquals(Status.DELETED, statusOf(fourthMailId))
        val batchStatuses = batchDrafts().associate { it.mailDraftId to it.status }
        assertEquals(
            listOf(Status.SENT, Status.QUEUED, Status.SENDING, Status.DELETED),
            listOf(firstMailId, secondMailId, thirdMailId, fourthMailId).map(batchStatuses::get),
        )
        // Only the SKIPPED draft refreshes; QUEUED, SENDING, SENT, DELETED and batch do not
        // trigger GET storms.
        assertEquals(listOf(fifthMailId), fixture.reads.drop(readsBefore))
        assertEquals(batchReadsBefore, fixture.batchReads.size)
    }

    @Test
    fun bulkSendRefreshesFailedDraftForReconnectAndSkipsReloadsWhenRateLimited() = mailTest {
        fixture[thirdMailId] = mailDraft("Third")
        activateWithBatch(firstMailId, secondMailId, thirdMailId)
        // First: FAILED without rate limit refreshes detail to reveal reconnect requirement.
        fixture[firstMailId] = fixture[firstMailId].asReconnect(detailAvailable = true)
        respondBatch(sendResult(firstMailId, Outcome.FAILED))
        sendBatch(firstMailId).assertFields(failed = 1, clearedIds = emptySet())
        assertReconnect(firstMailId)
        // Second: RATE_LIMITED + NOT_STARTED keep items selected and trigger zero reloads.
        assertNoReads {
            respondBatch(
                sendResult(secondMailId, Outcome.RATE_LIMITED),
                sendResult(thirdMailId, Outcome.NOT_STARTED),
            )
            sendBatch(secondMailId, thirdMailId)
                .assertFields(notStarted = 2, rateLimited = true, clearedIds = emptySet())
            assertEquals(MailError.RateLimited, errorOf(secondMailId))
            assertNull(errorOf(thirdMailId))
        }
    }

    @Test
    fun bulkSendHandlesRejectedRateLimitedAndAmbiguousHttpFailures() = mailTest {
        activateWithBatch(firstMailId, secondMailId)
        // HTTP 429 MAIL_RATE_LIMITED keeps draft selected with no reload storm.
        assertNoReads {
            fixture.onSendBatch = { throw httpError(429, "MAIL_RATE_LIMITED", retryAfter = 30) }
            sendBatch(firstMailId)
                .assertFields(notStarted = 1, rateLimited = true, clearedIds = emptySet())
        }
        // HTTP 400 definitively rejected clears unconfirmed write and reports failed.
        fixture.onSendBatch = { throw httpError(400) }
        sendBatch(firstMailId).assertFields(failed = 1)
        assertEquals(MailError.WriteRejected, errorOf(firstMailId))
        assertTrue(entryOf(firstMailId).canSend)
        // A 502 leaves the send unconfirmed and clears the selection.
        fixture.onSendBatch = { throw httpError(502) }
        sendBatch(secondMailId)
            .assertFields(awaitingConfirmation = 1, clearedIds = setOf(secondMailId))
        assertSendLocked(secondMailId)
    }

    @Test
    fun anOutlookDeleteIsProvisionalUntilAcknowledgedAndVerified() = mailTest {
        val draft = outlookDraft()
        fixture[secondMailId] = draft
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response = SuspendGate()
        completeOnExit(response.release) {
            fixture.beforeDelete = {
                // The server reserves the row before Outlook can require reconnection.
                fixture[secondMailId] = draft.copy(status = Status.DELETED, detailAvailable = false)
                response.hold()
            }
            fixture.onDelete = { draft.asReconnect() }
            step { model.discardBatch(mailBatchId, listOf(secondMailId)) }
            response.started.await()
            activateReviewing(secondMailId)
            idle { model.activateBatch(otherBatch, reviewing = true) }
            idle { response.release.complete(Unit) }
        }
        batchResult().assertFields(failed = 1, discarded = 0, awaitingConfirmation = 0)
        assertReconnect(secondMailId, noError = true)
        for (batch in listOf(mailBatchId, otherBatch)) {
            val row = model.batchMemberReviews.value.getValue(batch).getValue(secondMailId)
            assertTrue(row.summary?.needsReconnect == true)
            assertAllFalse(row.canSend, row.canDelete)
            assertEquals(
                Status.DRAFT,
                model.batches.value.getValue(batch).batch?.drafts?.last()?.status,
            )
        }
        assertEquals(listOf(secondMailId), fixture.deletes)
    }

    @Test
    fun aLateBatchReadCannotRestoreARolledBackOutlookDeletion() = runTest {
        for (holdSummary in listOf(false, true)) {
            withMailScope {
                val draft = outlookDraft()
                val provisional = draft.copy(status = Status.DELETED, detailAvailable = false)
                fixture[secondMailId] = draft
                activateReviewing(secondMailId)
                val response = SuspendGate()
                val read = SuspendGate()
                completeOnExit(response.release, read.release) {
                    fixture.beforeDelete = {
                        fixture[secondMailId] = provisional
                        response.hold()
                    }
                    fixture.onDelete = { draft.asReconnect() }
                    step { model.delete(secondMailId, draft) }
                    response.started.await()
                    if (holdSummary) {
                        fixture.reviewStreamHandler = {
                            flow {
                                read.hold()
                                emit(MailReviewItem(secondMailId, provisional.toReviewDraft()))
                            }
                        }
                    } else {
                        fixture.beforeBatch = { read.hold() }
                    }
                    step { model.activateBatch(otherBatch, reviewing = true) }
                    read.started.await()
                    fixture.beforeBatch = {}
                    fixture.reviewStreamHandler = null
                    step { response.release.complete(Unit) }
                    assertReconnect(secondMailId, noError = true)
                    idle { read.release.complete(Unit) }
                }
                val row = model.batchMemberReviews.value.getValue(otherBatch).getValue(secondMailId)
                assertEquals(Status.DRAFT, row.summary?.status)
                assertTrue(row.summary?.needsReconnect == true)
                assertEquals(
                    Status.DRAFT,
                    model.batches.value.getValue(otherBatch).batch?.drafts?.last()?.status,
                )
                assertEquals(listOf(secondMailId), fixture.deletes)
            }
        }
    }

    @Test
    fun aLateBatchCardKeepsAVerifiedOutlookDeletionWithoutOpeningTheDraft() = mailTest {
        val draft = outlookDraft()
        fixture[secondMailId] = draft
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val response = SuspendGate()
        val card = SuspendGate()
        completeOnExit(response.release, card.release) {
            fixture.beforeDelete = {
                fixture[secondMailId] = draft.copy(status = Status.DELETED, detailAvailable = false)
                response.hold()
            }
            step { model.discardBatch(mailBatchId, listOf(secondMailId)) }
            response.started.await()
            fixture.beforeBatch = { card.hold() }
            step { model.activateBatch(otherBatch) }
            card.started.await()
            fixture.beforeBatch = {}
            step { response.release.complete(Unit) }
            idle { card.release.complete(Unit) }
        }
        assertEquals(
            Status.DELETED,
            model.batches.value.getValue(otherBatch).batch?.drafts?.last()?.status,
        )
        assertEquals(1, fixture.batchReads.count { it == otherBatch })
        assertEquals(listOf(secondMailId), fixture.reads)
        assertEquals(listOf(secondMailId), fixture.deletes)
    }

    @Test
    fun aLaterOutlookReadConfirmsDeletionEvenWhenVerificationIsRateLimited() = mailTest {
        fixture[firstMailId] = outlookDraft()
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val verification = SuspendGate()
        completeOnExit(verification.release) {
            fixture.onGet = { id ->
                if (fixture.reads.size == 1) {
                    verification.hold()
                    throw httpError(429)
                }
                fixture[id]
            }
            step { model.discardBatch(mailBatchId, listOf(firstMailId, secondMailId)) }
            verification.started.await()
            activateReviewing(firstMailId)
            assertLocked(firstMailId, Status.DELETED)
            idle { verification.release.complete(Unit) }
        }
        batchResult()
            .assertFields(
                discarded = 1,
                awaitingConfirmation = 0,
                rateLimited = true,
                notStarted = 1,
            )
        assertLocked(firstMailId, Status.DELETED)
        assertTrue(
            model.batchMemberReviews.value.getValue(mailBatchId).getValue(secondMailId).canDelete,
        )
        assertEquals(listOf(firstMailId), fixture.deletes)
    }

    @Test
    fun bulkDiscardPreservesOutlookReadbackAndStopsEarlyOnRateLimitOrAuthFailure() = mailTest {
        val allIds = arrayOf(firstMailId, secondMailId, thirdMailId, fourthMailId)
        fixture.setDrafts(
            firstMailId to mailDraft("Gmail"),
            secondMailId to outlookDraft("Outlook ok"),
            thirdMailId to outlookDraft("Outlook reconnect"),
            fourthMailId to outlookDraft("Outlook ambiguous"),
        )
        activateWithBatch(*allIds)
        fixture.onDelete = { draft ->
            when (draft.subject) {
                "Outlook reconnect" -> draft.asReconnect(detailAvailable = true)
                "Outlook ambiguous" -> draft
                else -> draft.copy(status = Status.DELETED, detailAvailable = false)
            }
        }
        fixture.failReadbackAfterDelete(fourthMailId, httpError(502))
        discardBatch(*allIds)
            .assertFields(
                discarded = 2,
                failed = 1,
                awaitingConfirmation = 1,
                clearedIds = allIds.toSet(),
            )
        assertEquals(Status.DELETED, statusOf(firstMailId))
        assertEquals(Status.DELETED, statusOf(secondMailId))
        assertReconnect(thirdMailId)
        assertEquals(MailError.DeleteUnconfirmed, errorOf(fourthMailId))
        assertFalse(entryOf(fourthMailId).canDelete)
    }

    @Test
    fun bulkDiscardStopsOnRateLimitLeavingRemainingNotStarted() = mailTest {
        activateWithBatch(firstMailId, secondMailId)
        // Rate limit on draft 1 stops before draft 2 without GET/batch reload storm.
        assertNoReads {
            fixture.deleteFailure = { httpError(409, "MAIL_RATE_LIMITED", retryAfter = 30) }
            discardBatch(firstMailId, secondMailId)
                .assertFields(notStarted = 2, rateLimited = true, clearedIds = emptySet())
            assertEquals(listOf(firstMailId), fixture.deletes)
            assertEquals(MailError.RateLimited, errorOf(firstMailId))
            assertNull(errorOf(secondMailId))
        }
    }

    @Test
    fun bulkSendLocksMissingResponseItemsSuppressesEnqueueGetStormsAndGuardsReviewedDrafts() =
        mailTest {
            fixture.onSessionFailure = {}
            val reviewedThird = mailDraft("Before edit")
            fixture[firstMailId] = mailDraft("Original")
            fixture[secondMailId] = mailDraft("Queued")
            fixture[thirdMailId] = reviewedThird.copy(subject = "Edited remotely")
            activateWithBatch(firstMailId, secondMailId, thirdMailId)
            // 1. A missing item stays unconfirmed. A change during queueing needs no detail GET.
            val readsBeforeMissing = fixture.reads.size
            val release = holdSendBatch(sendResult(secondMailId, Outcome.QUEUED))
            step { model.sendBatch(mailBatchId, listOf(firstMailId, secondMailId)) }
            step { fixture.emitRawChange("mailDraftChanged:$secondMailId") }
            idle { release.complete(Unit) }
            batchResult()
                .assertFields(
                    awaitingConfirmation = 1,
                    queued = 1,
                    clearedIds = setOf(firstMailId, secondMailId),
                )
            assertSendLocked(firstMailId)
            assertEquals(readsBeforeMissing, fixture.reads.size)
            // 2. Reviewed snapshot mismatch skips sending and marks Error.ReviewChanged.
            fixture.batchSends.clear()
            idle {
                model.sendBatch(
                    mailBatchId,
                    listOf(thirdMailId),
                    mapOf(thirdMailId to reviewedThird.toReviewDraft()),
                )
            }
            assertTrue(fixture.batchSends.isEmpty())
            batchResult().assertFields(skipped = 1, clearedIds = setOf(thirdMailId))
            assertEquals(MailError.ReviewChanged, errorOf(thirdMailId))
            // 3. Workspace session failure (401) does not trigger doomed batch/draft reloads.
            assertNoReads {
                fixture.onSendBatch = { throw ApiFailure.Unauthenticated() }
                idle { model.sendBatch(mailBatchId, listOf(thirdMailId)) }
                assertEquals(1, fixture.sessionFailures.size)
            }
        }

    @Test
    fun bulkDiscardOutlookReadbackSkipsSentAndStopsEarlyOnRateLimitOrSessionFailure() = mailTest {
        fixture.onSessionFailure = {}
        val allIds = arrayOf(firstMailId, secondMailId, thirdMailId)
        fixture.setDrafts(
            firstMailId to outlookDraft("Already sent"),
            secondMailId to outlookDraft("Rate limited"),
            thirdMailId to outlookDraft("Remaining"),
        )
        activateWithBatch(*allIds)
        fixture.onDelete = { draft ->
            if (draft.subject == "Already sent") draft.copy(status = Status.SENT) else draft
        }
        val failure = httpError(429, "MAIL_RATE_LIMITED", retryAfter = 30)
        fixture.failReadbackAfterDelete(secondMailId, failure)
        val batchBefore = fixture.batchReads.size
        discardBatch(*allIds)
            .assertFields(
                skipped = 1,
                awaitingConfirmation = 1,
                notStarted = 1,
                rateLimited = true,
                clearedIds = setOf(firstMailId, secondMailId),
            )
        assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
        assertEquals(batchBefore, fixture.batchReads.size)
    }

    @Test
    fun bulkSendHandlesOutlookReconnectDraftPreservesNotStartedInvalidationsAndSkips403Reloads() =
        mailTest {
            fixture.onSessionFailure = {}
            val outlook = outlookDraft("Outlook draft")
            val gmailFirst = mailDraft("Gmail first")
            val gmailSecond = mailDraft("Gmail second")
            fixture.setDrafts(
                firstMailId to outlook,
                secondMailId to gmailFirst,
                thirdMailId to gmailSecond,
            )
            activateWithBatch(firstMailId, secondMailId, thirdMailId)
            // 1. Outlook rolled back a send on auth failure. Report the failure and allow
            // another send after the user reconnects.
            respondBatch(sendResult(firstMailId, Outcome.SENDING, outlook.asReconnect()))
            sendBatch(firstMailId)
                .assertFields(failed = 1, awaitingConfirmation = 0, clearedIds = setOf(firstMailId))
            assertReconnect(firstMailId, noError = true)
            // After Outlook reconnects, refreshing restores write actions cleanly.
            fixture[firstMailId] = outlook
            refreshIdle(firstMailId)
            assertTrue(entryOf(firstMailId).canSend)
            assertNull(errorOf(firstMailId))
            // 2. Non-rate-limited FAILED + NOT_STARTED refreshes sibling drafts to Reconnect
            // required even when the server emits no connector:changed event.
            fixture.onSendBatch = {
                fixture[secondMailId] = gmailFirst.asReconnect()
                fixture[thirdMailId] = gmailSecond.asReconnect()
                val results =
                    listOf(
                        sendResult(secondMailId, Outcome.FAILED),
                        sendResult(thirdMailId, Outcome.NOT_STARTED),
                    )
                MailDraftBatchSendResponse(results)
            }
            val readsBeforeBlocked = fixture.reads.size
            idle { model.sendBatch(mailBatchId, listOf(secondMailId, thirdMailId)) }
            assertReconnect(secondMailId)
            assertReconnect(thirdMailId)
            assertEquals(listOf(secondMailId, thirdMailId), fixture.reads.drop(readsBeforeBlocked))
            // 3. HTTP 403 on bulk send avoids per-draft and batch 403 reload storms without
            // reporting a workspace session sign-out.
            assertNoReads {
                fixture.onSendBatch = { throw httpError(403) }
                sendBatch(firstMailId).assertFields(failed = 1)
                assertEquals(MailError.WriteRejected, errorOf(firstMailId))
                assertTrue(fixture.sessionFailures.isEmpty())
            }
            // 4. Generic HTTP 429 (without MAIL_RATE_LIMITED code) avoids reload storms on
            // bulk send.
            fixture[secondMailId] = gmailFirst
            fixture[thirdMailId] = gmailSecond
            model.refresh(secondMailId)
            idle { model.refresh(thirdMailId) }
            assertNoReads {
                fixture.onSendBatch = { throw httpError(429, retryAfter = 15) }
                sendBatch(secondMailId, thirdMailId)
                    .assertFields(notStarted = 2, rateLimited = true, clearedIds = emptySet())
                assertEquals(MailError.RateLimited, errorOf(secondMailId))
            }
            // 5. Outlook unconfirmed SENDING with returned mailDraft suppresses redundant
            // readback from the server's own in-flight mailDraftChanged event.
            val readsBeforeSending = fixture.reads.size
            val releaseSending =
                holdSendBatch(
                    sendResult(firstMailId, Outcome.SENDING, outlook.copy(status = Status.SENDING)),
                )
            step { model.sendBatch(mailBatchId, listOf(firstMailId)) }
            step { fixture.emitDraftChange(firstMailId) }
            idle { releaseSending.complete(Unit) }
            batchResult().assertFields(awaitingConfirmation = 1)
            assertSendLocked(firstMailId)
            assertEquals(readsBeforeSending, fixture.reads.size)
        }

    @Test
    fun batchReviewStatePersistsAcrossDeactivateAndPrunesSelectionsSynchronously() = mailTest {
        activateWithBatch(firstMailId, secondMailId, reviewingBatch = true)
        model.setBatchFilter(mailBatchId, MailBatchFilter.Drafts)
        model.setBatchPage(mailBatchId, 1)
        model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
        model.toggleBatchSelection(mailBatchId, secondMailId, checked = true)
        // Deactivating the batch (e.g. rotation / pause) keeps model-owned review state.
        model.deactivateBatch(mailBatchId)
        val retained = checkNotNull(model.batchReviews.value[mailBatchId])
        assertEquals(MailBatchFilter.Drafts, retained.filter)
        assertEquals(1, retained.requestedPage)
        assertEquals(setOf(firstMailId, secondMailId), retained.selectedIds)
        // Sending firstMailId synchronously prunes it from selectedIds while retaining second.
        step { model.activateBatch(mailBatchId, reviewing = true) }
        sendCurrent(firstMailId)
        assertEquals(setOf(secondMailId), model.batchReviews.value[mailBatchId]?.selectedIds)
        model.closeBatchReview(mailBatchId)
        assertNull(model.batchReviews.value[mailBatchId])
    }

    private fun verifyConfirmedBatchSurvivesDeactivation(
        expectChecking: Boolean = false,
        setup: MailTestScope.(suspend () -> Unit) -> Unit,
    ) = mailTest {
        val requestGate = SuspendGate()
        completeOnExit(requestGate.release) {
            setup { requestGate.hold() }
            activateWithBatch(firstMailId, secondMailId, reviewingBatch = true)
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId) }
            requestGate.started.await()
            if (expectChecking)
                assertTrue(model.batchReviews.value[mailBatchId]?.checkingGmailReview == true)
            model.deactivateBatch(mailBatchId)
            step { deactivate(firstMailId, secondMailId) }
            assertAllTrue(mailBatchId in model.batches.value, firstMailId in model.state.value)
            idle { requestGate.release.complete(Unit) }
            assertEquals(listOf(listOf(firstMailId)), fixture.batchSends)
            assertEquals(1, batchResult().sent)
            if (expectChecking)
                assertEquals(false, model.batchReviews.value[mailBatchId]?.checkingGmailReview)
            assertNull(model.batchReviews.value[mailBatchId]?.dialog)
        }
    }

    @Test
    fun confirmedOutlookBatchSurvivesDeactivationDuringWrite() =
        verifyConfirmedBatchSurvivesDeactivation { gate ->
            fixture[firstMailId] = outlookDraft()
            fixture.onSwitches = { error("Outlook confirmation must not depend on Gmail review") }
            val send = fixture.onSendBatch
            fixture.onSendBatch = { ids ->
                gate()
                send(ids)
            }
        }

    @Test
    fun confirmAndSendBatchSurvivesDeactivationDuringGmailReviewCheck() =
        verifyConfirmedBatchSurvivesDeactivation(expectChecking = true) { gate ->
            fixture.onSwitches = {
                gate()
                emptySet()
            }
        }

    @Test
    fun bulkWritesStopEarlyOnUpdateRequiredAndAccessFailuresWithoutReloadStorms() = mailTest {
        fixture.onSessionFailure = {}
        activateWithBatch(firstMailId, secondMailId)

        assertNoReads {
            fixture.onSendBatch = { throw ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")) }
            sendBatch(firstMailId, secondMailId).assertFields(failed = 2, rateLimited = false)
            assertEquals(MailError.WriteRejected, errorOf(firstMailId))
            assertTrue(fixture.sessionFailures.single() is ApiFailure.UpdateRequired)
        }

        for (failure in
            listOf(
                ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")),
                httpError(401),
                httpError(403),
            )) {
            val deletesBefore = fixture.deletes.size
            val sessionsBefore = fixture.sessionFailures.size
            assertNoReads {
                fixture.deleteFailure = { failure }
                discardBatch(firstMailId, secondMailId).assertFields(failed = 1, notStarted = 1)
                assertEquals(listOf(firstMailId), fixture.deletes.drop(deletesBefore))
                assertEquals(MailError.WriteRejected, errorOf(firstMailId))
                assertNull(errorOf(secondMailId))
            }
            val expectedSessionDelta =
                if (failure is ApiFailure.Http && failure.status == 403) 0 else 1
            assertEquals(sessionsBefore + expectedSessionDelta, fixture.sessionFailures.size)
        }

        // Outlook post-delete readback stops the batch early on UpdateRequired.
        fixture[firstMailId] = outlookDraft()
        refreshIdle(firstMailId)
        val deletesBeforeReadback = fixture.deletes.size
        val batchReadsBeforeReadback = fixture.batchReads.size
        val sessionsBeforeReadback = fixture.sessionFailures.size
        fixture.deleteFailure = { null }
        fixture.readFailure = ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
        discardBatch(firstMailId, secondMailId)
            .assertFields(awaitingConfirmation = 1, notStarted = 1)
        assertEquals(listOf(firstMailId), fixture.deletes.drop(deletesBeforeReadback))
        assertEquals(batchReadsBeforeReadback, fixture.batchReads.size)
        assertEquals(sessionsBeforeReadback + 1, fixture.sessionFailures.size)
        assertTrue(fixture.sessionFailures.last() is ApiFailure.UpdateRequired)
    }

    @Test
    fun footerAndDialogMustMatchTheCurrentSelectionAndReviewedContent() {
        for (action in MailDraftModel.Write.entries) {
            mailTest {
                val first = outlookDraft("First")
                fixture[firstMailId] = first
                fixture[secondMailId] = outlookDraft("Second")
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                fun dialog() = model.batchReviews.value.getValue(mailBatchId).dialog
                fun displayed() = fixture.drafts.map { it.key to it.value.toReviewDraft() }
                val original = displayed()
                model.toggleBatchSelectAll(mailBatchId, fixture.drafts.keys, selectAll = true)

                // A late click from a smaller selection must not silently change the scope.
                model.openBatchConfirmation(mailBatchId, action, original.take(1))
                assertNull(dialog())
                model.openBatchConfirmation(mailBatchId, action, original)
                val firstDialog = checkNotNull(dialog())

                val revised = first.copy(to = listOf("changed@example.com"))
                fixture[firstMailId] = revised
                idle { fixture.emitDraftChange(firstMailId) }
                assertNull(dialog())
                assertEquals(
                    fixture.drafts.keys,
                    model.batchReviews.value[mailBatchId]?.selectedIds,
                )
                model.openBatchConfirmation(mailBatchId, action, original)
                assertNull(dialog())

                // Returning to the same recipients cannot revive an old confirmation.
                fixture[firstMailId] = first
                idle { fixture.emitDraftChange(firstMailId) }
                idle { model.confirmBatch(mailBatchId, firstDialog) }
                assertTrue(fixture.batchSends.isEmpty())
                assertTrue(fixture.deletes.isEmpty())

                fixture[firstMailId] = revised
                idle { fixture.emitDraftChange(firstMailId) }
                model.openBatchConfirmation(mailBatchId, action, displayed())
                val replacement = checkNotNull(dialog())
                idle { model.confirmBatch(mailBatchId, firstDialog) }
                model.dismissBatchConfirmation(mailBatchId, firstDialog)
                assertSame(replacement, dialog())
                assertTrue(fixture.batchSends.isEmpty())
                assertTrue(fixture.deletes.isEmpty())
                idle { model.confirmBatch(mailBatchId, replacement) }
                val writes =
                    if (action == MailDraftModel.Write.Send) fixture.batchSends.flatten()
                    else fixture.deletes
                assertEquals(listOf(firstMailId, secondMailId), writes)
            }
        }
    }

    @Test
    fun unavailableBatchMemberBlocksSendAndDiscardWhileStreamIsHeldAndKeepsSiblingReady() {
        for (action in MailDraftModel.Write.entries) {
            mailTest {
                val first = outlookDraft("First outlook")
                val second = outlookDraft("Second outlook")
                fixture.setDrafts(firstMailId to first, secondMailId to second)
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                assertTrue(fixture.reads.isEmpty())

                val firstSummary = first.toReviewDraft()
                val secondSummary = second.toReviewDraft()
                model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
                model.toggleBatchSelection(mailBatchId, secondMailId, checked = true)
                val displayed = listOf(firstMailId to firstSummary, secondMailId to secondSummary)
                model.openBatchConfirmation(mailBatchId, action, displayed)
                val original = checkNotNull(model.batchReviews.value[mailBatchId]?.dialog)

                val streamGate = CompletableDeferred<Unit>()
                completeOnExit(streamGate) {
                    fixture.reviewStreamHandler = { flow { streamGate.await() } }
                    fixture.unavailableBatchMembers = setOf(firstMailId)
                    step { fixture.changes.emit(ChatChanges(resync = true)) }

                    val membersById = batchDrafts().associateBy { it.mailDraftId }
                    assertFalse(membersById.getValue(firstMailId).isAvailable)
                    assertTrue(membersById.getValue(secondMailId).isAvailable)
                    val review = model.batchReviews.value.getValue(mailBatchId)
                    assertEquals(setOf(secondMailId), review.selectedIds)
                    val notice = checkNotNull(review.dialog)
                    assertTrue(notice is MailBatchDialog.Unavailable)
                    assertEquals(listOf(firstMailId, secondMailId), notice.ids)
                    assertEquals(action, notice.action)

                    // Neither the old click nor the disabled notice can act on the sibling.
                    step { model.confirmBatch(mailBatchId, original) }
                    step { model.confirmBatch(mailBatchId, notice) }
                    assertTrue(fixture.batchSends.isEmpty())
                    assertTrue(fixture.deletes.isEmpty())
                    assertSame(notice, model.batchReviews.value[mailBatchId]?.dialog)
                    model.dismissBatchConfirmation(mailBatchId, notice)

                    // The write path also skips a missing draft after confirmation.
                    val result =
                        when (action) {
                            MailDraftModel.Write.Send -> sendBatch(firstMailId)
                            MailDraftModel.Write.Delete -> discardBatch(firstMailId)
                        }
                    result.assertFields(skipped = 1, clearedIds = setOf(firstMailId))
                    assertTrue(fixture.batchSends.isEmpty())
                    assertTrue(fixture.deletes.isEmpty())

                    model.openBatchConfirmation(
                        mailBatchId,
                        MailDraftModel.Write.Send,
                        listOf(secondMailId to secondSummary),
                    )
                    step { confirmBatchDialog() }
                    assertEquals(listOf(listOf(secondMailId)), fixture.batchSends)
                    batchResult().assertFields(sent = 1, clearedIds = setOf(secondMailId))
                    assertTrue(fixture.reads.isEmpty())
                }
            }
        }
    }

    @Test
    fun gmailReviewCheckAndSequentialSendRecheckMemberAvailabilityBeforeWriting() = mailTest {
        val first = mailDraft("First gmail").copy(gmailMessageId = "rev-1")
        val second = outlookDraft("Second outlook")
        fixture.setDrafts(firstMailId to first, secondMailId to second)
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        assertTrue(fixture.reads.isEmpty())

        val switchGate = SuspendGate()
        val streamGate = CompletableDeferred<Unit>()
        completeOnExit(switchGate.release, streamGate) {
            fixture.onSwitches = {
                switchGate.hold()
                setOf("_googleOAuthRemediation")
            }
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId) }
            switchGate.started.await()
            assertTrue(model.batchReviews.value[mailBatchId]?.checkingGmailReview == true)

            // Resync marks Gmail member A unavailable while featureSwitches.read() is in flight
            // and holds the replacement summary stream.
            fixture.reviewStreamHandler = { flow { streamGate.await() } }
            fixture.unavailableBatchMembers = setOf(firstMailId)
            step { fixture.changes.emit(ChatChanges(resync = true)) }

            step { switchGate.release.complete(Unit) }
            // Gmail member A is skipped without review/write; Outlook sibling B sends directly
            // without fetching full details.
            assertAllTrue(fixture.reviewActions.isEmpty(), fixture.sends.isEmpty())
            assertTrue(fixture.reads.isEmpty())
            assertEquals(listOf(listOf(secondMailId)), fixture.batchSends)
            batchResult()
                .assertFields(sent = 1, skipped = 1, clearedIds = setOf(firstMailId, secondMailId))
        }

        // Sequential reviewed Gmail send rechecks queued sibling availability after an approval
        // decision and retires an active prompt if its own batch member becomes unavailable.
        val gmailOne = mailDraft("Gmail one").copy(gmailMessageId = "rev-a")
        val gmailTwo = mailDraft("Gmail two").copy(gmailMessageId = "rev-b")
        val gmailThree = mailDraft("Gmail three").copy(gmailMessageId = "rev-c")
        fixture.reviewStreamHandler = null
        fixture.unavailableBatchMembers = emptySet()
        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
        fixture.setDrafts(
            firstMailId to gmailOne,
            secondMailId to gmailTwo,
            thirdMailId to gmailThree,
        )
        val reviewedIds = mutableListOf<String>()
        fixture.onReviewed = { id, _, answer ->
            reviewedIds += id
            if (answer == null) {
                gmailPrompt(id)
            } else {
                val sent = fixture[id].copy(status = Status.SENT)
                fixture[id] = sent
                GmailSendResult.Updated(sent)
            }
        }
        model.closeBatchReview(mailBatchId)
        model.deactivateBatch(mailBatchId)
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        idle { model.observeBatchResumed(mailBatchId, refresh = false) }
        fixture.reads.clear()
        fixture.sends.clear()
        fixture.batchSends.clear()

        step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId, secondMailId) }
        val firstPrompt = model.gmailReviews.value.getValue(firstMailId)

        // While waiting on Gmail approval for firstMailId, resync marks secondMailId unavailable.
        fixture.unavailableBatchMembers = setOf(secondMailId)
        step { fixture.changes.emit(ChatChanges(resync = true)) }
        idle { model.chooseGmail(firstPrompt, firstPrompt.approval.allow) }

        assertEquals(listOf(firstMailId, firstMailId), reviewedIds)
        assertTrue(secondMailId !in fixture.reads)
        assertTrue(fixture.reads.all { it == firstMailId })
        assertAllTrue(fixture.sends.isEmpty(), fixture.batchSends.isEmpty())
        batchResult()
            .assertFields(sent = 1, skipped = 1, clearedIds = setOf(firstMailId, secondMailId))

        // Retiring an active prompt when its own batch member becomes unavailable on refresh.
        reviewedIds.clear()
        fixture.reads.clear()
        step { selectAndConfirmBatch(MailDraftModel.Write.Send, thirdMailId) }
        assertTrue(thirdMailId in model.gmailReviews.value)

        fixture.unavailableBatchMembers = setOf(secondMailId, thirdMailId)
        idle { model.observeBatchResumed(mailBatchId, refresh = true) }
        assertTrue(model.gmailReviews.value.isEmpty())
        assertEquals(listOf(thirdMailId), reviewedIds)
        batchResult().assertFields(skipped = 1, clearedIds = setOf(thirdMailId))
    }

    @Test
    fun closedGmailPromptAndStaleReadbackDoNotMarkReviewChanged() = mailTest {
        val ready = GmailReviewState.READY
        val first = mailDraft("First gmail").copy(gmailMessageId = "rev-1")
        val second = mailDraft("Second").copy(gmailMessageId = "rev-2", gmailReview = ready)
        fixture.setDrafts(firstMailId to first, secondMailId to second)
        fixture.onSwitches = { setOf("_googleOAuthRemediation") }
        fixture.onReviewed = { id, _, _ -> gmailPrompt(id) }
        idle { model.activateBatch(mailBatchId, reviewing = true) }

        // 1. If closeBatchExcept closes a Gmail prompt while a resync read is in flight,
        // returning an edited draft from that read must not stamp Error.ReviewChanged.
        val promptReadGate = SuspendGate()
        val firstStreamGate = CompletableDeferred<Unit>()
        completeOnExit(promptReadGate.release, firstStreamGate) {
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId) }
            assertTrue(firstMailId in model.gmailReviews.value)

            fixture.reviewStreamHandler = { flow { firstStreamGate.await() } }
            fixture.onGet = { id ->
                if (id == firstMailId) {
                    promptReadGate.hold()
                    first.copy(subject = "Edited before close")
                } else {
                    fixture[id]
                }
            }
            fixture.unavailableBatchMembers = setOf(firstMailId)
            step { fixture.changes.emit(ChatChanges(resync = true)) }
            promptReadGate.started.await()
            assertTrue(model.gmailReviews.value.isEmpty())

            step { promptReadGate.release.complete(Unit) }
            batchResult().assertFields(skipped = 1, clearedIds = setOf(firstMailId))
            assertNull(model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)?.error)
        }

        // 2. Stale DRAFT readback after batch already learned SENT skips without ReviewChanged
        // for both sequential reviewed Gmail send and reviewed Gmail trash.
        fixture.onGet = null
        fixture.reviewStreamHandler = null
        fixture.unavailableBatchMembers = emptySet()
        fixture.reviewActions.clear()
        val freshFirst = mailDraft("Fresh send").copy(gmailMessageId = "rev-3")
        val freshSecond = mailDraft("Trash").copy(gmailMessageId = "rev-4", gmailReview = ready)
        fixture.setDrafts(firstMailId to freshFirst, secondMailId to freshSecond)
        model.closeBatchReview(mailBatchId)
        model.deactivateBatch(mailBatchId)
        idle { model.activateBatch(mailBatchId, reviewing = true) }

        val sendGetGate = SuspendGate()
        val sendStreamGate = CompletableDeferred<Unit>()
        completeOnExit(sendGetGate.release, sendStreamGate) {
            fixture.onGet = { id ->
                if (id == firstMailId) {
                    sendGetGate.hold()
                    freshFirst
                } else {
                    fixture[id]
                }
            }
            step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId) }
            sendGetGate.started.await()

            fixture.reviewStreamHandler = { flow { sendStreamGate.await() } }
            fixture[firstMailId] = freshFirst.copy(status = Status.SENT)
            step { fixture.changes.emit(ChatChanges(resync = true)) }

            step { sendGetGate.release.complete(Unit) }
            assertAllTrue(fixture.reviewActions.isEmpty(), fixture.sends.isEmpty())
            batchResult().assertFields(skipped = 1, clearedIds = setOf(firstMailId))
            assertNull(model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)?.error)
        }

        fixture.onGet = null
        fixture.reviewStreamHandler = null
        model.closeBatchReview(mailBatchId)
        model.deactivateBatch(mailBatchId)
        idle { model.activateBatch(mailBatchId, reviewing = true) }

        val trashGetGate = SuspendGate()
        val trashStreamGate = CompletableDeferred<Unit>()
        completeOnExit(trashGetGate.release, trashStreamGate) {
            fixture.onGet = { id ->
                if (id == secondMailId) {
                    trashGetGate.hold()
                    freshSecond
                } else {
                    fixture[id]
                }
            }
            step { selectAndConfirmBatch(MailDraftModel.Write.Delete, secondMailId) }
            trashGetGate.started.await()

            fixture.reviewStreamHandler = { flow { trashStreamGate.await() } }
            fixture[secondMailId] = freshSecond.copy(status = Status.SENT)
            step { fixture.changes.emit(ChatChanges(resync = true)) }

            step { trashGetGate.release.complete(Unit) }
            assertAllTrue(fixture.reviewActions.isEmpty(), fixture.deletes.isEmpty())
            batchResult().assertFields(skipped = 1, clearedIds = setOf(secondMailId))
            assertNull(model.batchMemberReviews.value[mailBatchId]?.get(secondMailId)?.error)
        }
    }
}

class MailDraftQueuedDiscardTest {
    @Test
    fun aLateOrLostGmailDeleteResponseKeepsAnAlreadyObservedDeletion() = runTest {
        for (acknowledged in listOf(false, true)) {
            withMailScope {
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                val response = SuspendGate()
                completeOnExit(response.release) {
                    fixture.beforeDelete = { response.hold() }
                    if (!acknowledged) fixture.deleteFailure = { lostResponse() }
                    step { model.discardBatch(mailBatchId, listOf(secondMailId)) }
                    response.started.await()
                    fixture[secondMailId] =
                        fixture[secondMailId].copy(status = Status.DELETED, detailAvailable = false)
                    activateReviewing(secondMailId)
                    idle { response.release.complete(Unit) }
                }
                assertLocked(secondMailId, Status.DELETED, noError = true)
                batchResult().assertFields(discarded = 1, awaitingConfirmation = 0)
                assertEquals(listOf(secondMailId), fixture.deletes)
                assertEquals(listOf(secondMailId), fixture.reads)
            }
        }
    }

    @Test
    fun openingAQueuedDiscardKeepsBothIndividualWritesBlocked() = mailTest {
        fixture[secondMailId] = outlookDraft()
        withFirstDeleteHeld {
            assertTrue(fixture.reads.isEmpty())
            activateReviewing(secondMailId)
            val second = fixture[secondMailId]
            assertEquals(second, entryOf(secondMailId).draft)
            assertLocked(secondMailId, noError = true)

            step { model.send(secondMailId, second) }
            step { model.delete(secondMailId, second) }
            assertEquals(listOf(secondMailId), fixture.reads)
            assertTrue(fixture.sends.isEmpty())
            assertEquals(listOf(firstMailId), fixture.deletes)
        }
        assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
        assertEquals(Status.DELETED, statusOf(secondMailId))
        assertEquals(2, batchResult().discarded)
    }

    @Test
    fun stoppingBeforeAQueuedDiscardReleasesTheOpenedDraftForRetry() = mailTest {
        fixture.deleteFailure = { if (it == firstMailId) httpError(429) else null }
        withFirstDeleteHeld {
            idle { model.activateBatch(otherBatch, reviewing = true) }
            assertNull(model.batchMemberReviews.value[otherBatch]?.get(firstMailId)?.error)
            activateReviewing(firstMailId, secondMailId)
            assertLocked(firstMailId, noError = true)
            assertLocked(secondMailId, noError = true)
        }
        assertEquals(listOf(firstMailId), fixture.deletes)
        batchResult().assertFields(rateLimited = true, notStarted = 2)
        assertEquals(MailError.RateLimited, errorOf(firstMailId))
        assertTrue(model.batchMemberReviews.value[otherBatch]?.get(firstMailId)?.canDelete == true)
        assertEditable(secondMailId)
        sendCurrent(secondMailId)
        assertEquals(listOf(secondMailId), fixture.sends)
        assertEquals(Status.SENT, statusOf(secondMailId))
    }

    @Test
    fun aDetailReadStartedBeforeConfirmationSurvivesAnEarlyStop() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        fixture.deleteFailure = { httpError(429) }
        withHeldRead(start = { model.activate(listOf(secondMailId)) }) {
            discardBatch(firstMailId, secondMailId).assertFields(rateLimited = true, notStarted = 2)
        }
        assertEquals(listOf(secondMailId), fixture.reads)
        assertEditable(secondMailId, fixture[secondMailId])
    }

    @Test
    fun anUnstartedDiscardDoesNotCancelRecoveryFromAFailedFirstRead() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        fixture.readFailure = httpError(429)
        activateReviewing(secondMailId)
        assertEquals(MailError.RateLimited, errorOf(secondMailId))
        val readsBeforeRecovery = fixture.reads.size
        fixture.readFailure = null
        fixture.deleteFailure = { httpError(429) }
        withHeldRead(start = { fixture.emitDraftChange(secondMailId) }) {
            discardBatch(firstMailId, secondMailId).assertFields(rateLimited = true, notStarted = 2)
        }
        assertEditable(secondMailId, fixture[secondMailId])
        assertEquals(listOf(secondMailId), fixture.reads.drop(readsBeforeRecovery))
    }

    @Test
    fun retryingAFailedFirstReadCannotUndoAConfirmedDiscard() = mailTest {
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        fixture.readFailure = httpError(409, "GMAIL_DRAFT_READ_TIMEOUT")
        activateReviewing(secondMailId)
        assertLocked(secondMailId, error = MailError.GmailReadTimeout)
        fixture.readFailure = null
        withHeldRead(start = { model.retryTimedOutDraft(secondMailId) }) {
            discardBatch(firstMailId, secondMailId).assertFields(discarded = 2)
        }
        assertLocked(secondMailId, status = Status.DELETED, noError = true)
        assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
    }

    @Test
    fun aRateLimitedDiscardDoesNotUnlockATimedOutDetail() = mailTest {
        activateWithBatch(firstMailId, reviewingBatch = true)
        fixture.readFailure = httpError(409, "GMAIL_DRAFT_READ_TIMEOUT")
        refreshIdle(firstMailId)
        fixture.readFailure = null
        fixture.deleteFailure = { httpError(429) }
        discardBatch(firstMailId).assertFields(rateLimited = true, notStarted = 1)
        assertEquals(listOf(firstMailId), fixture.deletes)
        val row = model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)
        assertEquals(MailError.RateLimited, row?.error)
        assertLocked(firstMailId, error = MailError.GmailReadTimeout)
        idle { model.retryTimedOutDraft(firstMailId) }
        assertEditable(firstMailId, fixture[firstMailId])
    }

    @Test
    fun anUnstartedDiscardDoesNotUnlockATimedOutDetail() = mailTest {
        activateReviewing(secondMailId)
        fixture.readFailure = httpError(409, "GMAIL_DRAFT_READ_TIMEOUT")
        refreshIdle(secondMailId)
        assertLocked(secondMailId, error = MailError.GmailReadTimeout)
        fixture.readFailure = null
        fixture.deleteFailure = { httpError(429) }
        val reads = fixture.reads.size
        withFirstDeleteHeld {
            fixture[secondMailId] = fixture[secondMailId].copy(subject = "Revised")
            idle { model.activateBatch(otherBatch, reviewing = true) }
        }
        batchResult().assertFields(rateLimited = true, notStarted = 2)
        assertEquals(reads, fixture.reads.size)
        assertLocked(secondMailId, error = MailError.GmailReadTimeout)
        idle { model.retryTimedOutDraft(secondMailId) }
        assertEditable(secondMailId, fixture[secondMailId])
    }

    @Test
    fun switchingBatchesAfterClosingTheQueuedDetailKeepsTheDraftRetryable() = mailTest {
        fixture.deleteFailure = { if (it == firstMailId) httpError(429) else null }
        withFirstDeleteHeld {
            activateReviewing(secondMailId)
            assertLocked(secondMailId, noError = true)
            deactivate(secondMailId)
            model.closeBatchReview(mailBatchId)
            model.deactivateBatch(mailBatchId)
            idle { model.activateBatch(otherBatch, reviewing = true) }
        }
        assertNull(model.state.value[secondMailId])
        val row = checkNotNull(model.batchMemberReviews.value[otherBatch]?.get(secondMailId))
        assertTrue(row.canDelete)
        idle { model.discardBatch(otherBatch, listOf(secondMailId)) }
        assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
        assertEquals(listOf(secondMailId), fixture.reads)
    }

    @Test
    fun aSecondBatchCannotWriteAnUnopenedDraftQueuedForDiscard() = mailTest {
        withFirstDeleteHeld {
            idle { model.activateBatch(otherBatch, reviewing = true) }
            val row = checkNotNull(model.batchMemberReviews.value[otherBatch]?.get(secondMailId))
            assertAllFalse(row.canSend, row.canDelete)
            idle { model.sendBatch(otherBatch, listOf(secondMailId)) }
            idle { model.discardBatch(otherBatch, listOf(secondMailId)) }
            assertTrue(fixture.batchSends.isEmpty())
            assertEquals(listOf(firstMailId), fixture.deletes)
        }
        assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
        assertTrue(fixture.reads.isEmpty())
    }

    @Test
    fun aLateFirstDetailReadCannotRestoreADiscardedDraft() = mailTest {
        val read = SuspendGate()
        completeOnExit(read.release) {
            fixture.beforeRead = { read.hold() }
            withFirstDeleteHeld {
                activate(secondMailId)
                read.started.await()
            }
            assertEquals(2, batchResult().discarded)
            idle { read.release.complete(Unit) }
            assertLocked(secondMailId, status = Status.DELETED)
        }
    }

    @Test
    fun aReadStartedBeforeOutlookDeleteCannotConfirmItsOutcome() = mailTest {
        val second = outlookDraft()
        fixture[secondMailId] = second
        val detail = SuspendGate()
        val verification = SuspendGate()
        completeOnExit(detail.release, verification.release) {
            fixture.onGet = {
                if (secondMailId in fixture.deletes) {
                    verification.hold()
                    throw httpError(429)
                }
                detail.hold()
                second
            }
            withFirstDeleteHeld {
                activate(secondMailId)
                detail.started.await()
            }
            verification.started.await()
            step { detail.release.complete(Unit) }
            idle { verification.release.complete(Unit) }
            batchResult().assertFields(discarded = 1, awaitingConfirmation = 1)
            assertLocked(secondMailId, error = MailError.DeleteUnconfirmed)
        }
    }

    @Test
    fun onlyAFreshBatchReviewCanResolveAnUnconfirmedOutlookDelete() = mailTest {
        val second = outlookDraft()
        fixture[secondMailId] = second
        fixture.onGet = { throw httpError(429) }
        val stream = SuspendGate()
        completeOnExit(stream.release) {
            withFirstDeleteHeld {
                fixture.reviewStreamHandler = {
                    flow {
                        stream.hold()
                        emit(MailReviewItem(secondMailId, second.toReviewDraft()))
                    }
                }
                step { model.activateBatch(otherBatch, reviewing = true) }
                stream.started.await()
            }
            assertEquals(1, batchResult().awaitingConfirmation)
            idle { stream.release.complete(Unit) }
            val row = checkNotNull(model.batchMemberReviews.value[otherBatch]?.get(secondMailId))
            assertEquals(MailError.DeleteUnconfirmed, row.error)
            assertAllFalse(row.canSend, row.canDelete)

            fixture.reviewStreamHandler = null
            idle { fixture.changes.emit(ChatChanges(resync = true)) }
            val refreshed = model.batchMemberReviews.value[otherBatch]?.get(secondMailId)
            assertEquals(Status.DELETED, refreshed?.summary?.status)
            assertNull(refreshed?.error)
        }
    }

    @Test
    fun aSurvivingOutlookDraftRecoversEverywhereFromAFreshBatchReview() = mailTest {
        failOutlookDeleteVerification()
        idle { model.observeBatchResumed(otherBatch, refresh = true) }
        assertOutlookDeleteRejected()
        assertEquals(listOf(secondMailId, secondMailId), fixture.reads)
        idle { model.checkStatus(secondMailId) }
        assertOutlookDeleteRejected()
    }

    @Test
    fun aSurvivingOutlookDraftRecoversEverywhereFromCheckStatus() = mailTest {
        failOutlookDeleteVerification()
        idle { model.checkStatus(secondMailId) }
        assertOutlookDeleteRejected()
        idle { model.observeBatchResumed(otherBatch, refresh = true) }
        assertOutlookDeleteRejected()
    }

    @Test
    fun outlookReconnectAfterDeleteKeepsTheOldDetailLockedUntilReloaded() = mailTest {
        failOutlookDeleteVerification()
        val previous = fixture[secondMailId]
        fixture[secondMailId] = previous.asReconnect()
        withHeldRead(start = { model.observeBatchResumed(otherBatch, refresh = true) }) {
            assertLocked(secondMailId)
            for (batchId in listOf(mailBatchId, otherBatch)) {
                val row = outlookRow(batchId)
                assertTrue(row.summary?.needsReconnect == true)
                assertAllFalse(row.canSend, row.canDelete)
            }
            step { model.send(secondMailId, previous) }
            step { model.delete(secondMailId, previous) }
        }
        assertReconnect(secondMailId, noError = true)
        assertTrue(fixture.sends.isEmpty())
        assertEquals(listOf(secondMailId), fixture.deletes)
    }

    @Test
    fun aLateSummaryCannotClearTheReconnectRequirementFromDeleteVerification() = mailTest {
        verifyDeleteWithLateSummary { model.activateBatch(otherBatch, reviewing = true) }
        val row = outlookRow(otherBatch)
        assertTrue(row.summary?.needsReconnect == true)
        assertAllFalse(row.canSend, row.canDelete)
        idle { model.discardBatch(otherBatch, listOf(secondMailId)) }
        assertEquals(listOf(secondMailId), fixture.deletes)
    }

    @Test
    fun aLateSummaryCannotReviveAnUnavailableRowAfterDeleteVerification() = mailTest {
        fixture.reviewStreamHandler = { flow { emit(MailReviewItem(secondMailId, null)) } }
        idle { model.activateBatch(otherBatch, reviewing = true) }
        fixture.reviewStreamHandler = null
        verifyDeleteWithLateSummary { model.observeBatchResumed(otherBatch, refresh = true) }
        val row = outlookRow(otherBatch)
        assertTrue(row.unavailable)
        assertAllFalse(row.canSend, row.canDelete)
        idle { model.observeBatchResumed(otherBatch, refresh = true) }
        val restored = outlookRow(otherBatch)
        assertTrue(restored.summary?.needsReconnect == true)
        assertAllFalse(restored.canSend, restored.canDelete)
    }

    private suspend fun MailTestScope.verifyDeleteWithLateSummary(start: suspend () -> Unit) {
        val original = outlookDraft()
        fixture[secondMailId] = original
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        val stream = SuspendGate()
        completeOnExit(stream.release) {
            fixture.reviewStreamHandler = {
                flow {
                    stream.hold()
                    emit(MailReviewItem(secondMailId, original.toReviewDraft()))
                }
            }
            step(start)
            stream.started.await()
            fixture.reviewStreamHandler = null
            fixture.onDelete = { it.asReconnect() }
            assertEquals(1, discardBatch(secondMailId).failed)
            idle { stream.release.complete(Unit) }
        }
    }

    @Test
    fun resolvingAnOutlookDeletePreservesUnavailableRowsInOtherBatches() = runTest {
        for (fromBatch in listOf(true, false)) withMailScope {
            failOutlookDeleteVerification()
            fixture.reviewStreamHandler = { flow { emit(MailReviewItem(secondMailId, null)) } }
            idle { model.observeBatchResumed(otherBatch, refresh = true) }
            fixture.reviewStreamHandler = null
            idle {
                if (fromBatch) model.observeBatchResumed(mailBatchId, refresh = true)
                else model.checkStatus(secondMailId)
            }
            assertTrue(entryOf(secondMailId).canDelete)
            val row = outlookRow(otherBatch)
            assertTrue(row.unavailable)
            assertNull(row.summary)
            assertAllFalse(row.canSend, row.canDelete)
            idle { model.discardBatch(otherBatch, listOf(secondMailId)) }
            assertEquals(listOf(secondMailId), fixture.deletes)
            idle { model.observeBatchResumed(otherBatch, refresh = true) }
            assertTrue(outlookRow(otherBatch).canDelete)
        }
    }

    private fun MailTestScope.outlookRow(batchId: String) =
        model.batchMemberReviews.value.getValue(batchId).getValue(secondMailId)

    private suspend fun MailTestScope.failOutlookDeleteVerification() {
        fixture[secondMailId] = outlookDraft()
        activateWithBatch(secondMailId, reviewingBatch = true)
        idle { model.activateBatch(otherBatch, reviewing = true) }
        fixture.onDelete = { it }
        fixture.failReadbackAfterDelete(secondMailId, httpError(429))
        discardBatch(secondMailId).assertFields(awaitingConfirmation = 1, rateLimited = true)
        assertLocked(secondMailId, Status.DRAFT, MailError.DeleteUnconfirmed)
    }

    private fun MailTestScope.assertOutlookDeleteRejected() {
        val detail = entryOf(secondMailId)
        assertEquals(MailError.WriteRejected, detail.error)
        assertAllTrue(detail.canSend, detail.canDelete)
        for (batchId in listOf(mailBatchId, otherBatch)) {
            val row = outlookRow(batchId)
            assertEquals(MailError.WriteRejected, row.error)
            assertAllTrue(row.canSend, row.canDelete)
        }
        assertEquals(listOf(secondMailId), fixture.deletes)
    }

    @Test
    fun sequentialBulkDiscardRechecksMemberAvailabilityBeforeEachDelete() = mailTest {
        withFirstDeleteHeld {
            assertTrue(fixture.reads.isEmpty())
            fixture.unavailableBatchMembers = setOf(secondMailId)
            step { fixture.changes.emit(ChatChanges(resync = true)) }
        }
        assertEquals(listOf(firstMailId), fixture.deletes)
        batchResult()
            .assertFields(
                discarded = 1,
                skipped = 1,
                clearedIds = setOf(firstMailId, secondMailId),
            )
        assertTrue(fixture.reads.isEmpty())
        fixture.unavailableBatchMembers = emptySet()
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals(1, discardBatch(secondMailId).discarded)
        assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
    }
}

private suspend fun MailTestScope.withFirstDeleteHeld(whileHeld: suspend () -> Unit) {
    idle { model.activateBatch(mailBatchId, reviewing = true) }
    val firstDelete = SuspendGate()
    completeOnExit(firstDelete.release) {
        fixture.beforeDelete = { if (fixture.deletes.last() == firstMailId) firstDelete.hold() }
        step { selectAndConfirmBatch(MailDraftModel.Write.Delete, firstMailId, secondMailId) }
        firstDelete.started.await()
        assertEquals(listOf(firstMailId), fixture.deletes)
        whileHeld()
        idle { firstDelete.release.complete(Unit) }
    }
}

private typealias Status = MailDraftStatus

private typealias MailError = MailDraftModel.Error

private typealias Outcome = MailDraftBatchSendOutcome

private typealias BatchResult = MailDraftModel.BatchActionResult

internal class MailTestScope(
    private val scope: TestScope,
    val fixture: MailDraftModelTest.Fixture,
) {
    val model: MailDraftModel
        get() = fixture.model

    fun runCurrent() = scope.runCurrent()

    fun advanceUntilIdle() = scope.advanceUntilIdle()

    fun advanceTimeBy(delayTimeMillis: Long) = scope.testScheduler.advanceTimeBy(delayTimeMillis)

    suspend fun step(action: suspend () -> Unit) {
        action()
        scope.runCurrent()
    }

    suspend fun idle(action: suspend () -> Unit) {
        action()
        scope.advanceUntilIdle()
    }

    suspend fun withHeldRead(
        start: suspend () -> Unit,
        settle: Boolean = true,
        whileHeld: suspend () -> Unit,
    ) {
        val (started, release) = fixture.holdReadGate()
        try {
            step(start)
            started.await()
            whileHeld()
            fixture.beforeRead = {}
            if (settle) idle { release.complete(Unit) }
        } finally {
            fixture.beforeRead = {}
            release.complete(Unit)
        }
    }

    suspend fun activate(vararg ids: String) = step { model.activate(ids.toList()) }

    suspend fun activateReviewing(vararg ids: String) = idle {
        model.activate(ids.toList(), reviewing = true)
    }

    fun deactivate(vararg ids: String) {
        model.deactivate(ids.toList())
    }

    suspend fun refreshIdle(id: String) = idle { model.refresh(id) }

    suspend fun sendCurrent(id: String) = idle { model.send(id, fixture[id]) }

    suspend fun activateWithBatch(vararg ids: String, reviewingBatch: Boolean = false) = step {
        model.activateBatch(mailBatchId, reviewing = reviewingBatch)
        model.activate(ids.toList())
    }

    suspend fun startHeldSentBatch(): Pair<MailDraft, CompletableDeferred<Unit>> {
        val sent = fixture.seedSentFirst()
        val release = fixture.holdBatch()
        step { model.activateBatch(mailBatchId) }
        return sent to release
    }

    fun respondBatch(vararg results: MailDraftBatchSendResult) {
        fixture.onSendBatch = { MailDraftBatchSendResponse(results.toList()) }
    }

    fun holdSendBatch(vararg results: MailDraftBatchSendResult): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { release ->
            fixture.onSendBatch = {
                release.await()
                MailDraftBatchSendResponse(results.toList())
            }
        }

    fun selectAndConfirmBatch(action: MailDraftModel.Write, vararg ids: String) {
        model.toggleBatchSelectAll(mailBatchId, ids.toList(), selectAll = true)
        model.openBatchConfirmation(
            mailBatchId,
            action,
            ids.map { it to fixture[it].toReviewDraft() },
        )
        confirmBatchDialog()
    }

    fun confirmBatchDialog() {
        model.confirmBatch(mailBatchId, checkNotNull(model.batchReviews.value[mailBatchId]?.dialog))
    }

    fun sendBatch(vararg ids: String): MailDraftModel.BatchActionResult =
        model.sendBatch(mailBatchId, ids.toList()).let {
            scope.advanceUntilIdle()
            batchResult()
        }

    fun discardBatch(vararg ids: String): MailDraftModel.BatchActionResult =
        model.discardBatch(mailBatchId, ids.toList()).let {
            scope.advanceUntilIdle()
            batchResult()
        }

    fun readCounts() = fixture.reads.size to fixture.batchReads.size

    suspend fun assertNoReads(block: suspend () -> Unit) {
        val before = readCounts()
        block()
        assertEquals(before, readCounts())
    }

    fun entryOf(id: String) = checkNotNull(model.state.value[id])

    fun statusOf(id: String) = model.state.value[id]?.draft?.status

    fun errorOf(id: String) = model.state.value[id]?.error

    fun bouncesOf(id: String) = model.state.value[id]?.draft?.bounces

    fun batchDrafts() = checkNotNull(model.batches.value[mailBatchId]?.batch?.drafts)

    fun batchBounced() = batchDrafts().map { it.bounced }

    fun batchResult() = checkNotNull(model.batchActions.value[mailBatchId]?.result)

    fun assertStatusClean(id: String, status: MailDraftStatus) {
        assertEquals(status, statusOf(id))
        assertNull(errorOf(id))
    }

    fun assertLocked(
        id: String,
        status: MailDraftStatus? = null,
        error: MailDraftModel.Error? = null,
        noError: Boolean = false,
    ) {
        val entry = entryOf(id)
        if (status != null) assertEquals(status, entry.draft?.status)
        if (error != null) assertEquals(error, entry.error)
        if (noError) assertNull(entry.error)
        assertAllFalse(entry.canSend, entry.canDelete)
    }

    fun assertSendLocked(id: String, status: MailDraftStatus? = null) {
        val entry = entryOf(id)
        if (status != null) assertEquals(status, entry.draft?.status)
        assertEquals(MailDraftModel.Error.SendUnconfirmed, entry.error)
        assertFalse(entry.canSend)
    }

    fun assertEditable(id: String, draft: MailDraft? = null) {
        val entry = entryOf(id)
        if (draft != null) assertEquals(draft, entry.draft)
        assertNull(entry.error)
        assertAllTrue(entry.canSend, entry.canDelete)
    }

    fun assertReconnect(id: String, noError: Boolean = false) {
        val entry = entryOf(id)
        assertTrue(entry.draft?.needsReconnect == true)
        if (noError) assertNull(entry.error)
        assertFalse(entry.canSend)
    }
}

internal fun mailTest(immediate: Boolean = false, block: suspend MailTestScope.() -> Unit) =
    runTest {
        withMailScope(immediate, block)
    }

private suspend fun TestScope.withMailScope(
    immediate: Boolean = false,
    block: suspend MailTestScope.() -> Unit,
) {
    Dispatchers.setMain(
        if (immediate) UnconfinedTestDispatcher(testScheduler)
        else StandardTestDispatcher(testScheduler),
    )
    try {
        MailDraftModelTest.Fixture().use { MailTestScope(this, it).block() }
    } finally {
        Dispatchers.resetMain()
    }
}

private fun BatchResult.assertFields(
    sent: Int? = null,
    queued: Int? = null,
    discarded: Int? = null,
    deleted: Int? = null,
    failed: Int? = null,
    awaitingConfirmation: Int? = null,
    notStarted: Int? = null,
    skipped: Int? = null,
    rateLimited: Boolean? = null,
    clearedIds: Set<String>? = null,
) {
    if (sent != null) assertEquals("sent", sent, this.sent)
    if (queued != null) assertEquals("queued", queued, this.queued)
    if (discarded != null) assertEquals("discarded", discarded, this.discarded)
    if (deleted != null) assertEquals("deleted", deleted, this.deleted)
    if (failed != null) assertEquals("failed", failed, this.failed)
    if (awaitingConfirmation != null)
        assertEquals("awaitingConfirmation", awaitingConfirmation, this.awaitingConfirmation)
    if (notStarted != null) assertEquals("notStarted", notStarted, this.notStarted)
    if (skipped != null) assertEquals("skipped", skipped, this.skipped)
    if (rateLimited != null) assertEquals("rateLimited", rateLimited, this.rateLimited)
    if (clearedIds != null) assertEquals("clearedIds", clearedIds, this.clearedIds)
}

private fun lostResponse() = ApiFailure.Network(IOException("Lost response"))

internal fun outlookDraft(subject: String = "Outlook") =
    mailDraft(subject, MailDraftProvider.OUTLOOK)

private fun MailDraft.bounced() = copy(bounces = listOf(mailBounce))

internal fun MailDraft.asReconnect(detailAvailable: Boolean = false) =
    copy(accessStatus = MailDraftAccessStatus.RECONNECT, detailAvailable = detailAvailable)

internal operator fun MailDraftModelTest.Fixture.get(id: String) = drafts.getValue(id)

internal operator fun MailDraftModelTest.Fixture.set(id: String, draft: MailDraft) {
    drafts[id] = draft
}

private fun MailDraftModelTest.Fixture.seedSentFirst(): MailDraft =
    mailDraft().copy(status = Status.SENT).also { drafts[firstMailId] = it }

private fun MailDraftModelTest.Fixture.holdBatch(): CompletableDeferred<Unit> =
    CompletableDeferred<Unit>().also { gate -> beforeBatch = { gate.await() } }

private fun MailDraftModelTest.Fixture.holdRead(): CompletableDeferred<Unit> =
    CompletableDeferred<Unit>().also { gate -> beforeRead = { gate.await() } }

private fun gatePair(
    assign: (suspend () -> Unit) -> Unit,
): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
    val requestGate = SuspendGate()
    assign { requestGate.hold() }
    return requestGate.started to requestGate.release
}

internal fun MailDraftModelTest.Fixture.holdReadGate() = gatePair { beforeRead = it }

internal fun MailDraftModelTest.Fixture.holdBatchGate() = gatePair { beforeBatch = it }

private fun MailDraftModelTest.Fixture.failReadbackAfterDelete(id: String, failure: ApiFailure) {
    var shouldFail = false
    beforeDelete = { if (deletes.lastOrNull() == id) shouldFail = true }
    beforeRead = {
        if (shouldFail) {
            shouldFail = false
            throw failure
        }
    }
}

private fun MailDraftModelTest.Fixture.setDrafts(vararg entries: Pair<String, MailDraft>) {
    drafts.clear()
    drafts.putAll(entries)
}

internal suspend fun MailDraftModelTest.Fixture.emitDraftChange(id: String) =
    changes.emit(ChatChanges(mailDraftIds = setOf(id)))

private suspend fun MailDraftModelTest.Fixture.emitRawChange(event: String) =
    changes.emit(checkNotNull(chatChanges(event)))

internal fun sendResult(
    id: String,
    outcome: MailDraftBatchSendOutcome,
    draft: MailDraft? = null,
) = MailDraftBatchSendResult(mailDraftId = id, outcome = outcome, mailDraft = draft)

internal const val thirdMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23115"
private const val fourthMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23116"
private const val fifthMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23117"

internal const val firstMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
internal const val secondMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23112"
internal const val mailBatchId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23113"
private const val otherBatch = "aa9b63e4-1b2c-41c3-8b45-3fc523c23119"
internal const val unavailableMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23114"

internal val mailBounce =
    MailDraftBounce(
        recipient = "recipient@example.com",
        reason = MailDraftBounceReason.MAILBOX_FULL,
        bouncedAt = "2026-12-10T12:00:00.000Z",
    )

internal fun mailBatch(drafts: Map<String, MailDraft?>) =
    MailDraftBatch(
        "Release campaign",
        drafts.map { (id, draft) ->
            MailDraftBatchMember(
                id,
                draft?.provider,
                draft?.status,
                bounced = true.takeIf { !draft?.bounces.isNullOrEmpty() },
            )
        },
    )

internal fun mailDraft(
    subject: String = "Release review",
    provider: MailDraftProvider = MailDraftProvider.GMAIL,
) =
    MailDraft(
        from = "sender@example.com",
        to = listOf("recipient@example.com"),
        cc = emptyList(),
        bcc = emptyList(),
        subject = subject,
        body = "Review this email before sending.",
        status = MailDraftStatus.DRAFT,
        detailAvailable = true,
        attachments = emptyList(),
        provider = provider,
    )
