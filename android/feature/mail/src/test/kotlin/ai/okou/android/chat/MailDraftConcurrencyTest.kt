package ai.okou.android.chat

import ai.okou.android.api.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test

private fun MailTestScope.beforeEachRead(action: suspend (Int) -> Unit) {
    fixture.beforeRead = { action(fixture.reads.size) }
    fixture.beforeBatch = { action(fixture.batchReads.size) }
}

private suspend fun MailTestScope.resync() = step {
    fixture.changes.emit(ChatChanges(resync = true))
}

class MailRetryPauseTest {
    private fun MailTestScope.resumeReads(refresh: Boolean) {
        model.observeDraftsResumed(listOf(firstMailId), refresh)
        model.observeBatchResumed(mailBatchId, refresh)
    }

    private fun MailTestScope.pauseReads() {
        model.pauseDrafts(listOf(firstMailId))
        model.pauseBatch(mailBatchId)
    }

    private suspend fun MailTestScope.observeReads() {
        activateWithBatch(firstMailId)
        resumeReads(refresh = false)
    }

    @Test
    fun returningBeforeOrAfterEitherDeadlineKeepsTheRemainingAttempts() {
        val onTime = listOf(0L, 9_000L, 18_000L)
        val cases =
            listOf(
                Triple(1_000L, 2_000L, onTime),
                Triple(10_000L, 11_000L, onTime),
                Triple(1_000L, 11_000L, listOf(0L, 11_000L, 20_000L)),
                Triple(10_000L, 20_000L, listOf(0L, 9_000L, 20_000L)),
            )
        for ((pauseAt, resumeAt, expected) in cases) {
            mailTest {
                val draftTimes = mutableListOf<Long>()
                val batchTimes = mutableListOf<Long>()
                fun rateLimit(times: MutableList<Long>): Nothing {
                    times += currentTime
                    throw httpError(429, retryAfter = 9)
                }
                fixture.beforeRead = { rateLimit(draftTimes) }
                fixture.beforeBatch = { rateLimit(batchTimes) }
                observeReads()
                advanceTimeBy(pauseAt)
                pauseReads()
                advanceTimeBy(resumeAt - pauseAt)
                resumeReads(refresh = true)
                advanceUntilIdle()

                val timing = "paused at $pauseAt, resumed at $resumeAt"
                assertEquals("draft $timing", expected, draftTimes)
                assertEquals("batch $timing", expected, batchTimes)
                assertEquals(MailDraftModel.Error.RateLimited, errorOf(firstMailId))
                assertTrue(model.batches.value.getValue(mailBatchId).failed)
            }
        }
    }

    @Test
    fun resyncOnReturnUsesTheLastAttemptAndKeepsKnownMailOnFailure() = mailTest {
        observeReads()
        beforeEachRead { throw httpError(429, retryAfter = 9) }
        resync()
        advanceTimeBy(10_000)
        pauseReads()
        advanceTimeBy(10_000)
        resumeReads(refresh = true)
        model.onChatChanges(ChatChanges(resync = true))
        advanceUntilIdle()

        assertEquals(4 to 4, readCounts())
        assertEquals(MailDraftModel.Error.RateLimited, errorOf(firstMailId))
        assertEquals(fixture[firstMailId], entryOf(firstMailId).draft)
        val batch = model.batches.value.getValue(mailBatchId)
        assertTrue(batch.failed)
        assertEquals(mailBatch(fixture.drafts), batch.batch)
    }

    @Test
    fun aBatchStatusChangeRetiresTheDialogWithoutRestartingTheDetailRetry() = mailTest {
        activateWithBatch(firstMailId, reviewingBatch = true)
        resumeReads(refresh = false)
        model.selectBatchDraft(mailBatchId, firstMailId)
        val draft = fixture[firstMailId]
        model.openDraftConfirmation(firstMailId, draft, MailDraftModel.Write.Delete)
        val dialog = checkNotNull(model.draftReviews.value[firstMailId]?.confirmation)
        val times = mutableListOf<Long>()
        fixture.beforeRead = {
            times += currentTime
            throw httpError(429, retryAfter = 9)
        }
        resync()
        advanceTimeBy(1_000)
        pauseReads()
        fixture[firstMailId] = draft.copy(status = MailDraftStatus.SENT)
        advanceTimeBy(1_000)
        step { resumeReads(refresh = true) }

        assertEquals(MailDraftStatus.SENT, statusOf(firstMailId))
        assertNull(model.draftReviews.value[firstMailId]?.confirmation)
        idle { model.answerDraftConfirmation(firstMailId, dialog, confirmed = true) }
        assertTrue(fixture.deletes.isEmpty())
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
    }

    @Test
    fun anotherResumedObserverCanUseTheScheduledRetry() = mailTest {
        val release = CompletableDeferred<Unit>()
        beforeEachRead {
            if (it == 1) throw httpError(429, retryAfter = 9)
            release.await()
        }
        observeReads()
        observeReads()
        advanceTimeBy(1_000)
        pauseReads()
        advanceTimeBy(8_000)
        assertEquals(1 to 1, readCounts())
        runCurrent()
        assertEquals(2 to 2, readCounts())
        resumeReads(refresh = true)
        idle { release.complete(Unit) }
        assertEquals(2 to 2, readCounts())
        assertEquals(fixture[firstMailId], entryOf(firstMailId).draft)
        assertEquals(mailBatch(fixture.drafts), model.batches.value[mailBatchId]?.batch)
    }

    @Test
    fun overdueFinalAttemptCanSucceedWithoutAnotherRefresh() = mailTest {
        beforeEachRead { if (it < 3) throw httpError(429, retryAfter = 9) }
        observeReads()
        advanceTimeBy(10_000)
        pauseReads()
        resync()
        advanceTimeBy(10_000)
        assertEquals(2 to 2, readCounts())
        idle { resumeReads(refresh = false) }
        assertEquals(3 to 3, readCounts())
        assertEditable(firstMailId, fixture[firstMailId])
        val batch = model.batches.value.getValue(mailBatchId)
        assertFalse(batch.failed)
        assertEquals(mailBatch(fixture.drafts), batch.batch)
    }

    @Test
    fun unmountRetiresThePausedWaitBeforeReopeningTheSameMail() = mailTest {
        beforeEachRead { throw httpError(429, retryAfter = 9) }
        observeReads()
        advanceTimeBy(1_000)
        pauseReads()
        advanceTimeBy(10_000)
        deactivate(firstMailId)
        model.deactivateBatch(mailBatchId)
        observeReads()
        assertEquals(2 to 2, readCounts())
        advanceUntilIdle()
        assertEquals(4 to 4, readCounts())
    }

    @Test
    fun workspaceTeardownCancelsTheRetainedWait() = mailTest {
        beforeEachRead { throw httpError(429, retryAfter = 9) }
        observeReads()
        pauseReads()
        advanceTimeBy(10_000)
        fixture.close()
        resumeReads(refresh = true)
        advanceUntilIdle()
        assertEquals(1 to 1, readCounts())
    }

    @Test
    fun deniedRetryAfterResumeClearsPreviouslyVisibleMail() = mailTest {
        observeReads()
        beforeEachRead { attempt ->
            if (attempt == 2) throw httpError(429, retryAfter = 9)
            throw httpError(403)
        }
        resync()
        advanceTimeBy(1_000)
        pauseReads()
        advanceTimeBy(1_000)
        resumeReads(refresh = true)
        resync()
        assertNotNull(entryOf(firstMailId).draft)
        assertNotNull(model.batches.value[mailBatchId]?.batch)
        advanceUntilIdle()
        assertEquals(3 to 3, readCounts())
        assertTrue(entryOf(firstMailId).unavailable)
        assertNull(entryOf(firstMailId).draft)
        assertTrue(model.isBatchUnavailable(mailBatchId))
        assertNull(model.batches.value[mailBatchId]?.batch)
    }
}

class MailRefreshConcurrencyTest {
    @Test
    fun retryAbsorbsResyncAndMemberChangesDuringBackoff() = mailTest {
        beforeEachRead { if (it == 1) throw ApiFailure.Network(IOException()) }
        activateWithBatch(firstMailId)
        advanceTimeBy(1_000)
        resync()
        step { fixture.emitDraftChange(firstMailId) }

        advanceTimeBy(2_000)
        assertEquals(1 to 1, readCounts())
        runCurrent()
        assertEquals(fixture[firstMailId], entryOf(firstMailId).draft)
        assertEquals(mailBatch(fixture.drafts), model.batches.value[mailBatchId]?.batch)
        advanceUntilIdle()
        assertEquals(2 to 2, readCounts())
    }

    @Test
    fun resyncDoesNotRestartAnExhaustedRetryAfterBudget() = mailTest {
        val last = CompletableDeferred<Unit>()
        beforeEachRead { attempt ->
            if (attempt == 3) last.await()
            throw httpError(429, retryAfter = 9)
        }
        activateWithBatch(firstMailId)
        advanceTimeBy(1_000)
        resync()

        advanceTimeBy(8_000)
        assertEquals(1 to 1, readCounts())
        runCurrent()
        assertEquals(2 to 2, readCounts())
        advanceTimeBy(9_000)
        assertEquals(2 to 2, readCounts())
        runCurrent()
        assertEquals(3 to 3, readCounts())
        resync()
        step { last.complete(Unit) }
        assertEquals(MailDraftModel.Error.RateLimited, errorOf(firstMailId))
        assertTrue(model.batches.value.getValue(mailBatchId).failed)
        advanceUntilIdle()
        assertEquals(3 to 3, readCounts())
    }

    @Test
    fun resyncAfterRetryDispatchQueuesOneFollowUpPerRead() = mailTest {
        val release = CompletableDeferred<Unit>()
        beforeEachRead { attempt ->
            when (attempt) {
                1 -> throw ApiFailure.Network(IOException())
                2 -> release.await()
            }
        }
        activateWithBatch(firstMailId)
        advanceTimeBy(3_500)
        assertEquals(2 to 2, readCounts())
        fixture[firstMailId] = mailDraft("After dispatch")
        fixture[secondMailId] = fixture[secondMailId].copy(status = MailDraftStatus.SENT)
        resync()
        resync()
        assertEquals(2 to 2, readCounts())
        step { release.complete(Unit) }
        assertEquals(3 to 3, readCounts())
        assertEquals("After dispatch", entryOf(firstMailId).draft?.subject)
        assertEquals(MailDraftStatus.SENT, batchDrafts()[1].status)
    }

    @Test
    fun accessOrSessionLossClearsCachedReadsAndDropsQueuedResync() {
        for ((failure, session) in
            listOf(
                httpError(403) to false,
                httpError(404) to false,
                httpError(401) to true,
                ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")) to true,
            )) {
            mailTest {
                fixture.onSessionFailure = {}
                activateWithBatch(firstMailId)
                assertNotNull(entryOf(firstMailId).draft)
                assertNotNull(model.batches.value[mailBatchId]?.batch)
                val release = CompletableDeferred<Unit>()
                beforeEachRead {
                    release.await()
                    throw failure
                }
                resync()
                advanceTimeBy(1_000)
                resync()
                idle { release.complete(Unit) }

                assertEquals(failure.message, 2 to 2, readCounts())
                assertNull(entryOf(firstMailId).draft)
                assertEquals(!session, entryOf(firstMailId).unavailable)
                assertNull(model.batches.value.getValue(mailBatchId).batch)
                assertEquals(!session, model.isBatchUnavailable(mailBatchId))
                assertEquals(if (session) 2 else 0, fixture.sessionFailures.size)
            }
        }
    }

    @Test
    fun draftReadLossRetiresOnlyConfirmationsAndSelectionsThatIncludeTheDraft() {
        for (failure in listOf(httpError(403), httpError(401))) {
            mailTest {
                fixture.onSessionFailure = {}
                activateWithBatch(firstMailId, reviewingBatch = true)
                val other = "other-batch"
                idle { model.activateBatch(other, reviewing = true) }
                val first = firstMailId to fixture[firstMailId].toReviewDraft()
                val second = secondMailId to fixture[secondMailId].toReviewDraft()
                val selected = listOf(firstMailId, secondMailId)
                model.toggleBatchSelectAll(mailBatchId, selected, selectAll = true)
                model.openBatchConfirmation(
                    mailBatchId,
                    MailDraftModel.Write.Send,
                    listOf(first, second),
                )
                model.toggleBatchSelection(other, secondMailId, checked = true)
                model.openBatchConfirmation(other, MailDraftModel.Write.Send, listOf(second))

                fixture.readFailure = failure
                refreshIdle(firstMailId)

                val affected = model.batchReviews.value.getValue(mailBatchId)
                assertEquals(setOf(secondMailId), affected.selectedIds)
                assertNull(affected.dialog)
                val unaffected = model.batchReviews.value.getValue(other)
                assertEquals(setOf(secondMailId), unaffected.selectedIds)
                assertEquals(
                    listOf(second),
                    (unaffected.dialog as MailBatchDialog.Confirmation).drafts,
                )

                fixture.readFailure = null
                refreshIdle(firstMailId)
                val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                assertTrue(rows.getValue(firstMailId).canSend)
                val recovered = model.batchReviews.value.getValue(mailBatchId)
                assertEquals(setOf(secondMailId), recovered.selectedIds)
                assertNull(recovered.dialog)
            }
        }
    }

    @Test
    fun draftReadLossClearsReviewSnapshotsWhileTransientFailureKeepsThem() = mailTest {
        val attachment = MailDraftAttachment("notes.txt", "text/plain", 32L, "part")
        val draft = mailDraft().copy(attachments = listOf(attachment))
        fixture[firstMailId] = draft
        activateReviewing(firstMailId)
        model.openDraftConfirmation(firstMailId, draft, MailDraftModel.Write.Delete)
        fixture.readFailure = ApiFailure.Network(IOException())
        refreshIdle(firstMailId)
        assertEquals(draft, model.draftReviews.value[firstMailId]?.confirmation?.draft)

        fixture.readFailure = httpError(404)
        refreshIdle(firstMailId)
        assertNull(model.draftReviews.value[firstMailId])

        fixture.readFailure = null
        refreshIdle(firstMailId)
        model.openAttachmentPreview(firstMailId, attachment)
        fixture.onSessionFailure = {}
        fixture.readFailure = ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
        refreshIdle(firstMailId)
        assertNull(model.draftReviews.value[firstMailId])
    }

    @Test
    fun lateDraftClicksCannotRestoreClearedReviewState() = mailTest {
        val attachment = MailDraftAttachment("notes.txt", "text/plain", 32L, "part")
        val shown = outlookDraft().copy(attachments = listOf(attachment))
        fixture[firstMailId] = shown
        activateReviewing(firstMailId)

        fixture.readFailure = httpError(403)
        refreshIdle(firstMailId)
        assertTrue(entryOf(firstMailId).unavailable)
        model.openDraftConfirmation(firstMailId, shown, MailDraftModel.Write.Delete)
        model.openAttachmentPreview(firstMailId, attachment)
        assertNull(model.draftReviews.value[firstMailId])

        fixture.readFailure = null
        refreshIdle(firstMailId)
        assertNull(model.draftReviews.value[firstMailId])
        model.openAttachmentPreview(firstMailId, attachment)
        assertEquals(attachment, model.draftReviews.value[firstMailId]?.attachmentPreview)
    }

    @Test
    fun revokedDiscardDialogCannotDeleteTheRecoveredDraftOrDismissItsReplacement() = mailTest {
        val shown = outlookDraft()
        fixture[firstMailId] = shown
        activateReviewing(firstMailId)
        fun openDialog(): MailDraftModel.DraftConfirmation {
            model.openDraftConfirmation(firstMailId, shown, MailDraftModel.Write.Delete)
            return checkNotNull(model.draftReviews.value[firstMailId]?.confirmation)
        }

        val old = openDialog()
        fixture.readFailure = httpError(403)
        refreshIdle(firstMailId)
        fixture.readFailure = null
        refreshIdle(firstMailId)
        idle { model.answerDraftConfirmation(firstMailId, old, confirmed = true) }
        assertTrue(fixture.deletes.isEmpty())

        val current = openDialog()
        model.answerDraftConfirmation(firstMailId, old, confirmed = false)
        idle { model.answerDraftConfirmation(firstMailId, old, confirmed = true) }
        assertSame(current, model.draftReviews.value[firstMailId]?.confirmation)
        assertTrue(fixture.deletes.isEmpty())
        idle { model.answerDraftConfirmation(firstMailId, current, confirmed = true) }
        assertEquals(listOf(firstMailId), fixture.deletes)
        assertNull(model.draftReviews.value[firstMailId])
    }

    @Test
    fun lateCheckboxClicksCannotSelectAnUnavailableDraftForLaterRecovery() {
        for (selectAll in listOf(false, true)) {
            mailTest {
                activateWithBatch(firstMailId, reviewingBatch = true)
                val shown = listOf(firstMailId, secondMailId)
                model.toggleBatchSelection(mailBatchId, secondMailId, checked = true)
                fixture.readFailure = httpError(403)
                refreshIdle(firstMailId)

                if (selectAll) model.toggleBatchSelectAll(mailBatchId, shown, selectAll = true)
                else model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)

                fixture.readFailure = null
                fixture[firstMailId] = mailDraft().copy(to = listOf("new@example.com"))
                refreshIdle(firstMailId)
                assertRecoveryRequiresReselection()
                model.toggleBatchSelectAll(mailBatchId, shown, selectAll = true)
                assertEquals(shown.toSet(), model.batchReviews.value[mailBatchId]?.selectedIds)
            }
        }
    }

    @Test
    fun missingMemberRetiresAnOlderDetailReadAndItsQueuedChange() {
        for (fromSummary in listOf(true, false)) {
            mailTest {
                val release = CompletableDeferred<Unit>()
                fixture.reviewStreamHandler = {
                    flow {
                        if (fromSummary) release.await()
                        emit(MailReviewItem(firstMailId.uppercase(), draft = null))
                        emit(MailReviewItem(secondMailId, fixture[secondMailId].toReviewDraft()))
                    }
                }
                if (fromSummary) fixture.unavailableBatchMembers = setOf(firstMailId)
                try {
                    withHeldRead({ model.activate(listOf(firstMailId)) }) {
                        step { fixture.emitDraftChange(firstMailId) }
                        step { model.activateBatch(mailBatchId, reviewing = true) }
                        assertTrue(entryOf(firstMailId).unavailable)
                    }
                } finally {
                    release.complete(Unit)
                }
                advanceUntilIdle()
                assertEquals(listOf(firstMailId), fixture.reads)
                assertNull(entryOf(firstMailId).draft)
                val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                assertTrue(rows.getValue(firstMailId).unavailable)
                assertNull(rows.getValue(firstMailId).summary)
                assertTrue(rows.getValue(secondMailId).canSend)

                fixture.unavailableBatchMembers = emptySet()
                fixture.reviewStreamHandler = null
                fixture[firstMailId] = mailDraft("Restored")
                idle { fixture.emitDraftChange(firstMailId) }
                assertEquals("Restored", entryOf(firstMailId).draft?.subject)
                assertEquals(2, fixture.reads.size)
            }
        }
    }

    @Test
    fun failedMemberKeepsDetailButMissingMemberClearsItAcrossBatches() = mailTest {
        activateWithBatch(firstMailId, reviewingBatch = true)
        val original = fixture[firstMailId]
        model.openDraftConfirmation(firstMailId, original, MailDraftModel.Write.Delete)
        fixture.reviewStreamHandler = {
            flow { emit(MailReviewItem(firstMailId, draft = null, failed = true)) }
        }
        idle { model.activateBatch("failed", reviewing = true) }
        assertEquals(original, entryOf(firstMailId).draft)
        assertEquals(original, model.draftReviews.value[firstMailId]?.confirmation?.draft)

        val ids = listOf(firstMailId, secondMailId)
        model.toggleBatchSelectAll(mailBatchId, ids, selectAll = true)
        model.openBatchConfirmation(
            mailBatchId,
            MailDraftModel.Write.Send,
            ids.map { it to fixture[it].toReviewDraft() },
        )
        model.deactivateBatch(mailBatchId)
        fixture.reviewStreamHandler = { flow { emit(MailReviewItem(firstMailId, draft = null)) } }
        idle { model.activateBatch("missing", reviewing = true) }
        assertTrue(entryOf(firstMailId).unavailable)
        assertNull(entryOf(firstMailId).draft)
        assertNull(model.draftReviews.value[firstMailId])
        val retained = model.batchReviews.value.getValue(mailBatchId)
        assertNull(retained.dialog)
        assertEquals(setOf(secondMailId), retained.selectedIds)
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        assertNull(rows.getValue(firstMailId).summary)
        assertTrue(rows.getValue(firstMailId).unavailable)
        assertTrue(rows.getValue(secondMailId).canSend)
        assertEquals(listOf(firstMailId), fixture.reads)
    }

    private fun MailTestScope.confirmationForBothDrafts(action: MailDraftModel.Write) {
        val ids = listOf(firstMailId, secondMailId)
        model.toggleBatchSelectAll(mailBatchId, ids, selectAll = true)
        model.openBatchConfirmation(
            mailBatchId,
            action,
            ids.map { it to fixture[it].toReviewDraft() },
        )
    }

    private fun MailTestScope.assertRecoveryRequiresReselection() {
        val recovered = model.batchReviews.value.getValue(mailBatchId)
        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
        assertTrue(rows.getValue(firstMailId).canSend)
        assertEquals(setOf(secondMailId), recovered.selectedIds)
        assertNull(recovered.dialog)
    }

    @Test
    fun detailRecoveryCannotRestoreAConfirmationAfterTheStreamDropsASelection() {
        for (failedItem in listOf(true, false)) {
            for (action in MailDraftModel.Write.entries) {
                mailTest {
                    activateWithBatch(firstMailId, reviewingBatch = true)
                    confirmationForBothDrafts(action)

                    // A failed item and an early end prune the row through different paths.
                    fixture.reviewStreamHandler = {
                        flow {
                            if (failedItem)
                                emit(MailReviewItem(firstMailId, draft = null, failed = true))
                            emit(
                                MailReviewItem(secondMailId, fixture[secondMailId].toReviewDraft()),
                            )
                        }
                    }
                    withHeldRead({ fixture.emitDraftChange(firstMailId) }) {
                        val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                        assertTrue(rows.getValue(firstMailId).failed)
                        val review = model.batchReviews.value.getValue(mailBatchId)
                        assertEquals(setOf(secondMailId), review.selectedIds)
                        assertNull(review.dialog)
                    }

                    assertRecoveryRequiresReselection()
                }
            }
        }
    }

    @Test
    fun staleFooterClickCannotReopenAConfirmationForADeselectedRow() {
        for (action in MailDraftModel.Write.entries) {
            mailTest {
                fixture[firstMailId] = outlookDraft("First")
                fixture[secondMailId] = outlookDraft("Second")
                activateWithBatch(firstMailId, reviewingBatch = true)
                val ids = listOf(firstMailId, secondMailId)
                model.toggleBatchSelectAll(mailBatchId, ids, selectAll = true)
                val displayed = ids.map { it to fixture[it].toReviewDraft() }
                fixture.reviewStreamHandler = {
                    flow {
                        emit(MailReviewItem(firstMailId, draft = null, failed = true))
                        emit(MailReviewItem(secondMailId, fixture[secondMailId].toReviewDraft()))
                    }
                }
                withHeldRead({ fixture.emitDraftChange(firstMailId) }) {
                    assertEquals(
                        setOf(secondMailId),
                        model.batchReviews.value[mailBatchId]?.selectedIds,
                    )
                    // The footer click was captured before the row failed.
                    model.openBatchConfirmation(mailBatchId, action, displayed)
                    assertNull(model.batchReviews.value[mailBatchId]?.dialog)
                }
                assertRecoveryRequiresReselection()
                model.openBatchConfirmation(mailBatchId, action, displayed)
                assertNull(model.batchReviews.value[mailBatchId]?.dialog)

                model.openBatchConfirmation(mailBatchId, action, displayed.drop(1))
                idle { confirmBatchDialog() }
                val writes =
                    if (action == MailDraftModel.Write.Send) fixture.batchSends.flatten()
                    else fixture.deletes
                assertEquals(listOf(secondMailId), writes)
            }
        }
    }

    @Test
    fun recoveredMemberCannotReviveABulkConfirmationAfterTheStreamWasInterrupted() {
        for (action in MailDraftModel.Write.entries) {
            mailTest {
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                confirmationForBothDrafts(action)

                // The summary deselects the missing row, but its stream never confirms the miss.
                val release = CompletableDeferred<Unit>()
                fixture.reviewStreamHandler = { flow { release.await() } }
                fixture.unavailableBatchMembers = setOf(firstMailId)
                try {
                    step { fixture.emitDraftChange(firstMailId) }
                    val interrupted = model.batchReviews.value.getValue(mailBatchId)
                    assertEquals(setOf(secondMailId), interrupted.selectedIds)
                    assertTrue(interrupted.dialog is MailBatchDialog.Unavailable)
                    step { model.pauseBatch(mailBatchId) }
                } finally {
                    release.complete(Unit)
                }

                fixture.unavailableBatchMembers = emptySet()
                fixture.reviewStreamHandler = null
                idle { model.observeBatchResumed(mailBatchId, refresh = false) }
                assertRecoveryRequiresReselection()
            }
        }
    }

    private suspend fun MailTestScope.holdReadPermits(): CompletableDeferred<Unit> {
        val heldIds = List(4) { "held-$it" }
        val release = CompletableDeferred<Unit>()
        fixture.onGet = { id ->
            if (id in heldIds) release.await()
            mailDraft()
        }
        step { model.activate(heldIds) }
        assertEquals(heldIds, fixture.reads)
        return release
    }

    @Test
    fun resyncWhileWaitingForReadPermitsIsCoveredByTheFirstDispatch() = mailTest {
        val release = holdReadPermits()
        activateWithBatch(firstMailId)
        resync()
        assertEquals(4 to 0, readCounts())

        idle { release.complete(Unit) }
        assertEquals(1, fixture.reads.count { it == firstMailId })
        assertEquals(listOf(mailBatchId), fixture.batchReads)
    }

    private fun MailTestScope.holdFailingReview(failure: ApiFailure): CompletableDeferred<Unit> {
        val release = CompletableDeferred<Unit>()
        fixture.reviewStreamHandler = {
            flow {
                release.await()
                throw failure
            }
        }
        return release
    }

    @Test
    fun reviewAccessLossCancelsTheBatchRefreshWaitingForAPermit() {
        for (failure in listOf(httpError(403), httpError(401))) {
            mailTest {
                fixture.onSessionFailure = {}
                val denied = holdFailingReview(failure)
                step { model.activateBatch(mailBatchId, reviewing = true) }
                val release = holdReadPermits()
                step { fixture.emitDraftChange(firstMailId) }
                assertEquals(4 to 1, readCounts())
                step { denied.complete(Unit) }
                idle { release.complete(Unit) }

                assertEquals(failure.message, listOf(mailBatchId), fixture.batchReads)
                if (failure.status == 403) {
                    assertTrue(model.isBatchUnavailable(mailBatchId))
                    assertNull(model.batches.value.getValue(mailBatchId).batch)
                } else {
                    assertEquals(listOf(failure), fixture.sessionFailures)
                }
            }
        }
    }

    @Test
    fun reviewSessionLossDropsTheStreamRefreshQueuedByACompletedBatchRead() = mailTest {
        fixture.onSessionFailure = {}
        step { model.activateBatch(mailBatchId, reviewing = true) }
        val denied = holdFailingReview(httpError(401))
        resync()
        resync()
        assertEquals(3, fixture.batchReads.size)
        assertEquals(2, fixture.batchReviewStreams.size)

        fixture.reviewStreamHandler = null
        idle { denied.complete(Unit) }
        assertEquals(1, fixture.sessionFailures.size)
        assertEquals(2, fixture.batchReviewStreams.size)
        assertNull(model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)?.summary)

        resync()
        assertNotNull(model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)?.summary)
    }

    @Test
    fun batchAccessLossStopsTheActiveReviewStream() {
        for (failure in
            listOf(httpError(403), ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")))) {
            mailTest {
                fixture.onSessionFailure = {}
                step { model.activateBatch(mailBatchId, reviewing = true) }
                assertNotNull(
                    model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)?.summary,
                )
                val release = holdFailingReview(httpError(401))
                resync()
                assertTrue(mailBatchId in model.batchReviewStreaming.value)

                fixture.beforeBatch = { throw failure }
                resync()
                assertNull(model.batches.value.getValue(mailBatchId).batch)
                assertFalse(mailBatchId in model.batchReviewStreaming.value)
                idle { release.complete(Unit) }
                val expected =
                    if (failure is ApiFailure.UpdateRequired) listOf(failure) else emptyList()
                assertEquals(expected, fixture.sessionFailures)
                assertEquals(2, fixture.batchReviewStreams.size)
                assertNull(model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)?.summary)
            }
        }
    }

    private suspend fun MailTestScope.failOnResume(error: ApiFailure, fromStream: Boolean) {
        model.pauseBatch(mailBatchId)
        if (fromStream) fixture.reviewStreamHandler = { flow { throw error } }
        else fixture.beforeBatch = { throw error }
        idle { model.observeBatchResumed(mailBatchId, refresh = false) }
    }

    @Test
    fun batchDenialFromEitherReadEvictsOnlyThatBatchAndItsSelections() {
        for (fromStream in listOf(false, true)) {
            for (code in listOf(403, 404)) {
                mailTest {
                    val other = "other-batch"
                    for (id in listOf(mailBatchId, other)) {
                        idle { model.activateBatch(id, reviewing = true) }
                        model.toggleBatchSelection(id, firstMailId, checked = true)
                        assertEquals(2, model.batchMemberReviews.value.getValue(id).size)
                    }
                    model.openBatchConfirmation(
                        mailBatchId,
                        MailDraftModel.Write.Send,
                        listOf(firstMailId to fixture[firstMailId].toReviewDraft()),
                    )

                    failOnResume(httpError(code), fromStream)

                    assertTrue(model.isBatchUnavailable(mailBatchId))
                    assertNull(model.batches.value.getValue(mailBatchId).batch)
                    assertNull(model.batchMemberReviews.value[mailBatchId])
                    val review = model.batchReviews.value.getValue(mailBatchId)
                    assertTrue(review.selectedIds.isEmpty())
                    assertNull(review.dialog)
                    assertEquals(2, model.batchMemberReviews.value.getValue(other).size)
                    assertEquals(setOf(firstMailId), model.batchReviews.value[other]?.selectedIds)
                }
            }
        }
    }

    @Test
    fun transientBatchFailureFromEitherReadKeepsKnownContent() {
        for (fromStream in listOf(false, true)) {
            mailTest {
                idle { model.activateBatch(mailBatchId, reviewing = true) }
                failOnResume(ApiFailure.Network(IOException()), fromStream)

                assertEquals(mailBatch(fixture.drafts), model.batches.value[mailBatchId]?.batch)
                val rows = model.batchMemberReviews.value.getValue(mailBatchId)
                assertEquals("Release review", rows[firstMailId]?.summary?.subject)
                assertEquals("Second", rows[secondMailId]?.summary?.subject)
            }
        }
    }
}

class MailDraftConcurrencyTest {
    @Test
    fun writeTakingOverAnActiveReadPreservesAnAlreadyQueuedChange() = mailTest {
        activate(firstMailId)
        withHeldRead({ model.onDraftChanged(firstMailId) }) {
            step { fixture.emitDraftChange(firstMailId) }
            step { model.delete(firstMailId, fixture[firstMailId]) }
        }
        // Initial load, interrupted refresh, delete preflight and the queued refresh.
        assertEquals(4, fixture.reads.size)
        assertEquals(listOf(firstMailId), fixture.deletes)
        assertEquals(MailDraftStatus.DELETED, statusOf(firstMailId))
    }

    @Test
    fun deniedPreflightDropsTheChangeTransferredFromAnInterruptedRead() = mailTest {
        activate(firstMailId)
        withHeldRead({ model.onDraftChanged(firstMailId) }) {
            step { fixture.emitDraftChange(firstMailId) }
            fixture.readFailure = httpError(404)
            step { model.delete(firstMailId, fixture[firstMailId]) }
        }
        assertEquals(3, fixture.reads.size)
        assertTrue(fixture.deletes.isEmpty())
        assertTrue(entryOf(firstMailId).unavailable)
        assertNull(entryOf(firstMailId).draft)
    }

    @Test
    fun retryBackoffReleasesReadPermitsSoOtherDraftsProceedImmediately() = mailTest {
        val failingIds =
            listOf(
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23101",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23102",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23103",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23104",
            )
        val healthyId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23105"
        val healthyDraft = mailDraft("Healthy draft")
        fixture.onGet = { id ->
            if (id == healthyId) healthyDraft else throw httpError(503, retryAfter = 30)
        }

        step { model.activate(failingIds) }
        // All four failing drafts are now waiting on their 30s Retry-After backoff.
        activate(healthyId)

        assertEquals(healthyDraft, entryOf(healthyId).draft)
    }

    @Test
    fun sendingOutcomeAndWriteSessionFailureDoNotTriggerImmediateReadback() = mailTest {
        fixture.onSessionFailure = {}
        val outlook = outlookDraft("Outlook")
        val gmail = mailDraft("Gmail", MailDraftProvider.GMAIL)
        fixture[firstMailId] = outlook
        fixture[secondMailId] = gmail
        fixture.onSend = {
            if (it.provider == MailDraftProvider.OUTLOOK) it.copy(status = MailDraftStatus.SENDING)
            else throw ApiFailure.Unauthenticated()
        }

        activate(firstMailId, secondMailId)
        model.send(firstMailId, outlook)
        model.send(secondMailId, gmail)
        advanceUntilIdle()

        // Initial read + preflight read only; neither canonical SENDING nor a workspace
        // session failure fires an unsolicited readback.
        assertEquals(2, fixture.reads.count { it == firstMailId })
        assertEquals(MailDraftStatus.SENDING, statusOf(firstMailId))
        assertEquals(MailDraftModel.Error.SendUnconfirmed, errorOf(firstMailId))
        assertEquals(2, fixture.reads.count { it == secondMailId })
        assertTrue(fixture.sessionFailures.single() is ApiFailure.Unauthenticated)
    }

    @Test
    fun partAndDownloadPartReportWorkspaceSessionFailures() = mailTest {
        val temp = File.createTempFile("mail-part-session", ".part")
        try {
            fixture.onSessionFailure = {}
            fixture.onPart = { _, _, _ -> throw ApiFailure.Unauthenticated() }
            fixture.onDownloadPart = { _, _, _, _ -> throw httpError(401) }

            expectFailure<ApiFailure.Unauthenticated> { model.part(firstMailId, "1", 1024) }
            expectFailure<ApiFailure.Http> { model.downloadPart(firstMailId, "1", temp, 1024) }
            assertEquals(2, fixture.sessionFailures.size)
            assertTrue(fixture.sessionFailures[0] is ApiFailure.Unauthenticated)
            assertTrue(fixture.sessionFailures[1] is ApiFailure.Http)
        } finally {
            temp.delete()
        }
    }

    @Test
    fun singleDraftWriteIsBlockedWhileBulkSendIsActiveAndDeactivationPreservesQueuedDiscards() =
        mailTest {
            val first = mailDraft("First")
            fixture[firstMailId] = first
            fixture[secondMailId] = mailDraft("Second")
            val releaseSend = CompletableDeferred<Unit>()
            val releaseFirstDelete = CompletableDeferred<Unit>()
            fixture.onSendBatch = { ids ->
                releaseSend.await()
                MailDraftBatchSendResponse(
                    ids.map { id -> sendResult(id, MailDraftBatchSendOutcome.NOT_STARTED) },
                )
            }
            fixture.beforeDelete = {
                if (fixture.deletes.lastOrNull() == firstMailId) releaseFirstDelete.await()
            }

            activateWithBatch(firstMailId, secondMailId)
            step { model.sendBatch(mailBatchId, listOf(firstMailId)) }
            assertTrue(model.batchActions.value[mailBatchId]?.busy == true)
            // Single-draft send on an item locked by an active bulk send must be ignored.
            step { model.send(firstMailId, first) }
            assertTrue(fixture.sends.isEmpty())

            idle { releaseSend.complete(Unit) }
            assertTrue(model.batchActions.value[mailBatchId]?.busy != true)

            // Deactivating panel observers mid-bulk discard must not evict remaining queued
            // items before their sequential delete executes.
            step { model.discardBatch(mailBatchId, listOf(firstMailId, secondMailId)) }
            assertEquals(listOf(firstMailId), fixture.deletes)
            deactivate(firstMailId, secondMailId)
            model.deactivateBatch(mailBatchId)
            idle { releaseFirstDelete.complete(Unit) }

            assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
        }

    @Test
    fun forbidden403EvictsDraftCacheWithoutRequestingReadback() = mailTest {
        val draft = mailDraft("Protected draft")
        fixture[firstMailId] = draft
        fixture.onSend = { throw httpError(403) }

        activate(firstMailId)
        assertEquals(draft, entryOf(firstMailId).draft)

        val readsBeforeSend = fixture.reads.size
        model.send(firstMailId, draft)
        advanceUntilIdle()
        // Preflight get + send 403: no follow-up readback, draft evicted, unavailable set.
        assertEquals(readsBeforeSend + 1, fixture.reads.size)
        assertNull(entryOf(firstMailId).draft)
        assertTrue(entryOf(firstMailId).unavailable)
    }

    @Test
    fun connectorChangeDuringFirstReadCoalescesMatchingAndRepeatedSignalsIntoOneTrailingRefresh() =
        mailTest {
            val outlook = outlookDraft()
            fixture[firstMailId] = outlook
            withHeldRead({ model.activate(listOf(firstMailId)) }) {
                assertNull(model.state.value[firstMailId])
                fixture[firstMailId] = outlook.asReconnect()
                step { emitConnectorChange("outlook-mail") }
                step { emitConnectorChange("gmail") }
                step { emitConnectorChange("outlook-mail") }
            }
            assertOutlookRefreshed()
            assertFalse(entryOf(firstMailId).canDelete)

            // Opening review on the already visible draft observes the reconnect state directly.
            activateReviewing(firstMailId)
            assertOutlookRefreshed()
        }

    @Test
    fun unrelatedConnectorChangeDuringFirstReadDoesNotTriggerTrailingRefresh() = mailTest {
        val outlook = outlookDraft()
        fixture[firstMailId] = outlook
        withHeldRead({ model.activate(listOf(firstMailId)) }) {
            fixture[firstMailId] = outlook.asReconnect()
            step { emitConnectorChange("gmail") }
        }
        assertEquals(listOf(firstMailId), fixture.reads)
        assertEditable(firstMailId, outlook)

        // Delivering the matching provider after publication still triggers a refresh.
        idle { emitConnectorChange("outlook-mail") }
        assertOutlookRefreshed()
    }

    @Test
    fun deactivatingOrPausingFirstReadDiscardsPendingConnectorChanges() = mailTest {
        val firstOutlook = outlookDraft("First outlook")
        fixture[firstMailId] = firstOutlook
        withHeldRead({ model.activate(listOf(firstMailId)) }) {
            fixture[firstMailId] = firstOutlook.asReconnect()
            step { emitConnectorChange("outlook-mail") }
            step { deactivate(firstMailId) }
        }
        assertNull(model.state.value[firstMailId])
        assertEquals(listOf(firstMailId), fixture.reads)

        // Re-entering fetches fresh state once without leaking the abandoned signal.
        idle { model.activate(listOf(firstMailId)) }
        assertOutlookRefreshed()

        // Pausing the last resumed observer discards pending connector changes until resume.
        val secondOutlook = outlookDraft("Second outlook")
        fixture[secondMailId] = secondOutlook
        withHeldRead({
            model.activate(listOf(secondMailId))
            model.observeDraftsResumed(listOf(secondMailId), refresh = false)
        }) {
            fixture[secondMailId] = secondOutlook.asReconnect()
            step { emitConnectorChange("outlook-mail") }
            step { model.pauseDrafts(listOf(secondMailId)) }
        }
        assertNull(model.state.value[secondMailId])
        assertEquals(1, fixture.reads.count { it == secondMailId })
        idle { emitConnectorChange("outlook-mail") }
        assertEquals(1, fixture.reads.count { it == secondMailId })
        idle { model.observeDraftsResumed(listOf(secondMailId), refresh = false) }
        assertEquals(2, fixture.reads.count { it == secondMailId })
        assertReconnect(secondMailId, noError = true)

        // Leaving one of two mounted observers keeps the in-flight read and its matching signal.
        val sharedOutlook = outlookDraft("Shared outlook")
        fixture[thirdMailId] = sharedOutlook
        withHeldRead({
            model.activate(listOf(thirdMailId))
            model.activate(listOf(thirdMailId))
        }) {
            fixture[thirdMailId] = sharedOutlook.asReconnect()
            step { emitConnectorChange("outlook-mail") }
            step { deactivate(thirdMailId) }
        }
        assertEquals(2, fixture.reads.count { it == thirdMailId })
        assertReconnect(thirdMailId, noError = true)
    }

    @Test
    fun connectorChangeDuringFailedFirstReadRespectsAccessLossAndManualGmailTimeout() = mailTest {
        // 403 access loss discards pending connector changes and ignores later ones.
        fixture.readFailure = httpError(403)
        withHeldRead({ model.activate(listOf(firstMailId)) }) {
            step { emitConnectorChange("gmail") }
            step { emitConnectorChange("outlook-mail") }
        }
        assertEquals(listOf(firstMailId), fixture.reads)
        assertTrue(entryOf(firstMailId).unavailable)
        assertNull(entryOf(firstMailId).draft)
        idle { emitConnectorChange("gmail") }
        assertEquals(listOf(firstMailId), fixture.reads)

        // 409 GMAIL_DRAFT_READ_TIMEOUT discards pending connector changes and waits for manual
        // retry.
        fixture.readFailure = httpError(409, "GMAIL_DRAFT_READ_TIMEOUT")
        withHeldRead({ model.activate(listOf(secondMailId)) }) {
            step { emitConnectorChange("gmail") }
        }
        assertEquals(1, fixture.reads.count { it == secondMailId })
        assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(secondMailId))
        assertFalse(secondMailId in model.retrying.value)
        idle { emitConnectorChange("gmail") }
        assertEquals(1, fixture.reads.count { it == secondMailId })

        fixture.readFailure = null
        idle { model.retryTimedOutDraft(secondMailId) }
        assertEquals(2, fixture.reads.count { it == secondMailId })
        assertEditable(secondMailId)
    }

    @Test
    fun multiCardResyncPauseResumeRetryAndDisposalPreserveVisibilityContracts() = mailTest {
        val secondBatchId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23114"
        fixture[firstMailId] = mailDraft("First v1")
        fixture[secondMailId] = mailDraft("Second v1")
        fixture[thirdMailId] = mailDraft("Third v1")

        var failedFirstDraft = false
        var failedFirstBatch = false
        var holdDraftGate: CompletableDeferred<Unit>? = null
        var holdBatchGate: CompletableDeferred<Unit>? = null
        fixture.onGet = { id ->
            if (id == firstMailId && !failedFirstDraft) {
                failedFirstDraft = true
                throw httpError(503, retryAfter = 0)
            }
            if (id == firstMailId) holdDraftGate?.await()
            fixture[id]
        }
        fixture.beforeBatch = {
            if (fixture.batchReads.lastOrNull() == mailBatchId && !failedFirstBatch) {
                failedFirstBatch = true
                throw httpError(503, retryAfter = 0)
            }
            if (fixture.batchReads.lastOrNull() == mailBatchId) holdBatchGate?.await()
        }

        // Mount multiple distinct cards and duplicate copies of firstMailId and mailBatchId.
        idle {
            model.activate(listOf(firstMailId, secondMailId, thirdMailId))
            model.activate(listOf(firstMailId))
            model.activateBatch(mailBatchId)
            model.activateBatch(mailBatchId)
            model.activateBatch(secondBatchId)
        }
        assertEquals(2, fixture.reads.count { it == firstMailId })
        assertEquals(1, fixture.reads.count { it == secondMailId })
        assertEquals(1, fixture.reads.count { it == thirdMailId })
        assertEquals(2, fixture.batchReads.count { it == mailBatchId })
        assertEquals(1, fixture.batchReads.count { it == secondBatchId })
        assertEquals("First v1", entryOf(firstMailId).draft?.subject)
        assertEquals("Second v1", entryOf(secondMailId).draft?.subject)
        assertEquals("Third v1", entryOf(thirdMailId).draft?.subject)
        assertNotNull(model.batches.value[mailBatchId]?.batch)
        assertNotNull(model.batches.value[secondBatchId]?.batch)

        // Realtime resync refreshes every mounted draft and batch.
        fixture[firstMailId] = mailDraft("First v2")
        fixture[secondMailId] = mailDraft("Second v2")
        fixture[thirdMailId] = mailDraft("Third v2")
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals("First v2", entryOf(firstMailId).draft?.subject)
        assertEquals("Second v2", entryOf(secondMailId).draft?.subject)
        assertEquals("Third v2", entryOf(thirdMailId).draft?.subject)
        assertEquals(3, fixture.batchReads.count { it == mailBatchId })
        assertEquals(2, fixture.batchReads.count { it == secondBatchId })

        // Duplicate resumed observers stay active after one pause; pausing the last cancels reads.
        idle {
            model.observeDraftsResumed(listOf(firstMailId), refresh = false)
            model.observeDraftsResumed(listOf(firstMailId), refresh = false)
            model.observeBatchResumed(mailBatchId, refresh = false)
            model.observeBatchResumed(mailBatchId, refresh = false)
        }
        model.pauseDrafts(listOf(firstMailId))
        model.pauseBatch(mailBatchId)
        fixture[firstMailId] = mailDraft("First v3")
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals("First v3", entryOf(firstMailId).draft?.subject)
        assertEquals(4, fixture.batchReads.count { it == mailBatchId })

        val draftGate = CompletableDeferred<Unit>()
        val batchGate = CompletableDeferred<Unit>()
        holdDraftGate = draftGate
        holdBatchGate = batchGate
        fixture[firstMailId] = mailDraft("First v4")
        step { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals(5, fixture.reads.count { it == firstMailId })
        assertEquals(5, fixture.batchReads.count { it == mailBatchId })
        step {
            model.pauseDrafts(listOf(firstMailId))
            model.pauseBatch(mailBatchId)
        }
        holdDraftGate = null
        holdBatchGate = null
        draftGate.complete(Unit)
        batchGate.complete(Unit)
        advanceUntilIdle()
        // Cancelled reads never published v4; paused targets skip resync while others refresh.
        assertEquals("First v3", entryOf(firstMailId).draft?.subject)
        val secondReadsBeforePausedResync = fixture.reads.count { it == secondMailId }
        val secondBatchReadsBeforePausedResync = fixture.batchReads.count { it == secondBatchId }
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals(5, fixture.reads.count { it == firstMailId })
        assertEquals(5, fixture.batchReads.count { it == mailBatchId })
        assertEquals(secondReadsBeforePausedResync + 1, fixture.reads.count { it == secondMailId })
        assertEquals(
            secondBatchReadsBeforePausedResync + 1,
            fixture.batchReads.count { it == secondBatchId },
        )

        // Resuming refreshes paused draft and batch with latest server state.
        idle {
            model.observeDraftsResumed(listOf(firstMailId), refresh = false)
            model.observeBatchResumed(mailBatchId, refresh = false)
        }
        assertEquals("First v4", entryOf(firstMailId).draft?.subject)
        assertEquals(6, fixture.batchReads.count { it == mailBatchId })

        // Leaving one mounted copy keeps visibility; final disposal evicts and stops reads.
        deactivate(firstMailId)
        model.deactivateBatch(mailBatchId)
        fixture[firstMailId] = mailDraft("First v5")
        idle { fixture.changes.emit(ChatChanges(resync = true)) }
        assertEquals("First v5", entryOf(firstMailId).draft?.subject)
        assertEquals(7, fixture.batchReads.count { it == mailBatchId })

        deactivate(firstMailId, secondMailId, thirdMailId)
        model.deactivateBatch(mailBatchId)
        model.deactivateBatch(secondBatchId)
        assertTrue(model.state.value.isEmpty())
        assertTrue(model.batches.value.isEmpty())
        assertNoReads { idle { fixture.changes.emit(ChatChanges(resync = true)) } }
    }

    private fun MailTestScope.assertOutlookRefreshed() {
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        assertReconnect(firstMailId, noError = true)
    }

    private suspend fun MailTestScope.emitConnectorChange(slug: String) =
        fixture.changes.emit(ChatChanges(mailConnectorSlugs = setOf(slug)))
}
