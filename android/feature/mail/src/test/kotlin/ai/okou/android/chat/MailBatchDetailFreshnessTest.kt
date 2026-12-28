package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test

class MailBatchDetailFreshnessTest {
    private enum class SummaryArrival {
        BeforeDetail,
        WhileOpen,
        AfterBack,
    }

    @Test
    fun aNewBatchConfirmationUsesTheRecipientsAndSubjectVerifiedInDetail() {
        val edited = mailDraft("Updated").copy(to = listOf("updated@example.com"))
        for (arrival in SummaryArrival.entries) verifyBatchAfterDetail(arrival, edited)
        verifyOverlappingDetail(edited)
        verifyOverlappingDetail(edited, afterBack = true)
        verifyOverlappingDetail(edited, captured = edited)
        verifyRetryAfterBack(edited)
    }

    @Test
    fun aHealthySummaryCannotMakeAReconnectRequiredDetailSelectable() {
        val disconnected = mailDraft().asReconnect()
        for (arrival in SummaryArrival.entries) verifyBatchAfterDetail(arrival, disconnected)
        verifyOverlappingDetail(disconnected)
        verifyOverlappingDetail(disconnected, afterBack = true)
        verifyRetryAfterBack(disconnected)
    }

    @Test
    fun aMatchingRefreshKeepsTheBatchConfirmationAcrossARetryAfterBack() {
        for (action in MailDraftModel.Write.entries) {
            withRetryAfterBack(action) { retry ->
                val dialog = checkNotNull(review().dialog)
                val sibling = mailDraft("Updated sibling")
                fixture[secondMailId] = sibling
                step { fixture.emitDraftChange(secondMailId) }
                assertEquals(sibling.toReviewDraft(), row(secondMailId).summary)
                assertTrue(firstMailId in model.retrying.value)
                assertSame(dialog, review().dialog)
                assertEquals(setOf(firstMailId), review().selectedIds)

                idle { retry.complete(Unit) }
                assertEquals(fixture[firstMailId], entryOf(firstMailId).draft)
                assertSame(dialog, review().dialog)
                assertEquals(setOf(firstMailId), review().selectedIds)
                assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            }
        }
    }

    private fun verifyRetryAfterBack(latest: MailDraft) {
        verifyRetryAfterBack(latest, null)
        for (action in MailDraftModel.Write.entries) verifyRetryAfterBack(latest, action)
    }

    private fun verifyRetryAfterBack(latest: MailDraft, action: MailDraftModel.Write?) =
        withRetryAfterBack(action) { retry ->
            val previous = review().dialog
            // The new header must supersede the retry whether or not it closes a dialog.
            fixture[firstMailId] = latest
            step { fixture.emitDraftChange(secondMailId) }
            assertNull(review().dialog)
            if (previous != null) step { model.confirmBatch(mailBatchId, previous) }
            assertEquals(latest.toReviewDraft(), row().summary)
            assertTrue(firstMailId in model.retrying.value)

            idle { retry.complete(Unit) }
            assertNextConfirmation(latest, SummaryArrival.AfterBack)
            assertEquals(latest, entryOf(firstMailId).draft)
            assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
        }

    private fun withRetryAfterBack(
        action: MailDraftModel.Write?,
        test: suspend MailTestScope.(CompletableDeferred<Unit>) -> Unit,
    ) = mailTest {
        val original = fixture[firstMailId]
        // The single card keeps the manual retry alive after leaving the batch detail.
        fixture.readFailure = httpError(409, "GMAIL_DRAFT_READ_TIMEOUT")
        activate(firstMailId)
        assertEquals(MailDraftModel.Error.GmailReadTimeout, errorOf(firstMailId))
        fixture.readFailure = null
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        model.selectBatchDraft(mailBatchId, firstMailId)
        activateReviewing(firstMailId)
        val (started, retry) = fixture.holdReadGate()
        completeOnExit(retry) {
            step { model.retryTimedOutDraft(firstMailId) }
            started.await()
            model.selectBatchDraft(mailBatchId, null)
            deactivate(firstMailId)
            model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
            val displayed = batchDrafts().selectedBatchDrafts(review().selectedIds) { row(it) }
            assertEquals(listOf(firstMailId to original.toReviewDraft()), displayed)
            if (action != null) model.openBatchConfirmation(mailBatchId, action, displayed)
            assertEquals(action, review().dialog?.action)
            test(retry)
        }
        assertFalse(firstMailId in model.retrying.value)
        assertTrue(row(secondMailId).canSend)
        assertTrue(fixture.batchSends.isEmpty())
        assertTrue(fixture.deletes.isEmpty())
    }

    private fun verifyOverlappingDetail(
        latest: MailDraft,
        afterBack: Boolean = false,
        captured: MailDraft = mailDraft(),
    ) = mailTest {
        fixture[firstMailId] = captured
        idle { model.activateBatch(mailBatchId, reviewing = true) }
        if (afterBack) {
            activate(firstMailId)
            visitDetail(captured)
        } else model.selectBatchDraft(mailBatchId, firstMailId)
        val old = SuspendGate()
        completeOnExit(old.release) {
            fixture.beforeRead = { old.hold() }
            step {
                if (afterBack) model.refresh(firstMailId)
                else model.activate(listOf(firstMailId), reviewing = true)
            }
            old.started.await()
            // A sibling refresh delivers the new header without requesting this detail.
            fixture[firstMailId] = latest
            step { fixture.emitDraftChange(secondMailId) }
            assertEquals(latest.toReviewDraft(), row().summary)
            val (started, release) = fixture.holdReadGate()
            completeOnExit(release) {
                step { old.release.complete(Unit) }
                assertEquals(latest.toReviewDraft(), row().summary)
                if (captured == latest) {
                    assertEquals(listOf(firstMailId), fixture.reads)
                } else {
                    assertTrue(started.isCompleted)
                    assertFalse(row().canSend)
                    assertTrue(row(secondMailId).canSend)
                }
                if (!afterBack) {
                    model.selectBatchDraft(mailBatchId, null)
                    deactivate(firstMailId)
                }
                idle { release.complete(Unit) }
            }
        }
        assertNextConfirmation(latest, SummaryArrival.AfterBack)
    }

    private fun verifyBatchAfterDetail(arrival: SummaryArrival, detail: MailDraft) =
        withEachNonterminalSummary { release ->
            if (arrival == SummaryArrival.BeforeDetail) idle { release.complete(Unit) }
            visitDetail(detail) {
                if (arrival == SummaryArrival.WhileOpen) idle { release.complete(Unit) }
            }
            if (arrival == SummaryArrival.AfterBack) idle { release.complete(Unit) }

            assertNextConfirmation(detail, arrival)
            assertNull(model.state.value[firstMailId])
        }

    private fun MailTestScope.assertNextConfirmation(detail: MailDraft, arrival: SummaryArrival) {
        assertEquals(arrival.name, detail.toReviewDraft(), row().summary)
        model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
        val selected = review().selectedIds
        val displayed = batchDrafts().selectedBatchDrafts(selected) { row(it) }
        model.openBatchConfirmation(mailBatchId, MailDraftModel.Write.Send, displayed)
        if (detail.needsReconnect) {
            assertFalse(arrival.name, row().canSend)
            assertFalse(row().canDelete)
            assertTrue(selected.isEmpty())
            assertNull(review().dialog)
        } else {
            val preview = (review().dialog as MailBatchDialog.Confirmation).drafts
            assertEquals(arrival.name, listOf(firstMailId to detail.toReviewDraft()), preview)
        }
    }

    @Test
    fun conflictingReadsRequireANewConfirmationForTheLatestEditInEitherOrder() {
        val edited = mailDraft("Edited").copy(to = listOf("edited@example.com"))
        withEachNonterminalSummary { header ->
            visitDetail(edited)
            verifyConflict(header, SummaryArrival.AfterBack)
            assertNull(model.state.value[firstMailId])
        }

        withDelayedSummary { header ->
            // A separate card starts reading the edit before the original header arrives.
            fixture[firstMailId] = edited
            val (started, detail) = fixture.holdReadGate()
            completeOnExit(detail) {
                activate(firstMailId)
                started.await()
                step { header.complete(Unit) }
                verifyConflict(detail, SummaryArrival.BeforeDetail)
            }
        }
    }

    private suspend fun MailTestScope.verifyConflict(
        delayed: CompletableDeferred<Unit>,
        arrival: SummaryArrival,
    ) {
        val seen = checkNotNull(row().summary)
        model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
        model.openBatchConfirmation(
            mailBatchId,
            MailDraftModel.Write.Send,
            listOf(firstMailId to seen),
        )
        val dialog = checkNotNull(review().dialog)

        val later = mailDraft("Edited again").copy(to = listOf("later@example.com"))
        fixture[firstMailId] = later
        withHeldRead({ delayed.complete(Unit) }) {
            assertEquals(seen, row().summary)
            assertFalse(row().canSend)
            assertFalse(row().canDelete)
            assertTrue(row(secondMailId).canSend)
            model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
            assertTrue(review().selectedIds.isEmpty())
            assertNull(review().dialog)
        }

        assertEquals(later.toReviewDraft(), row().summary)
        assertTrue(row().canSend)
        assertTrue(review().selectedIds.isEmpty())
        assertNextConfirmation(later, arrival)
        val fresh = checkNotNull(review().dialog)
        idle { model.confirmBatch(mailBatchId, dialog) }
        assertSame(fresh, review().dialog)
        assertTrue(fixture.batchSends.isEmpty())
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
    }

    @Test
    fun aConflictDuringTheGmailPolicyCheckRequiresANewReviewOfTheVerifiedRecipients() {
        val updated = mailDraft("Updated").copy(to = listOf("updated@example.com"))
        for (latest in listOf(updated, updated.asReconnect())) {
            withDelayedSummary { release ->
                visitDetail(updated)
                val policy = SuspendGate()
                fixture.onSwitches = {
                    policy.hold()
                    emptySet()
                }
                completeOnExit(policy.release) {
                    step { selectAndConfirmBatch(MailDraftModel.Write.Send, firstMailId) }
                    policy.started.await()
                    fixture[firstMailId] = latest
                    step { release.complete(Unit) }
                    idle { policy.release.complete(Unit) }
                }

                assertTrue(fixture.batchSends.isEmpty())
                assertEquals(1, batchResult().skipped)
                assertTrue(review().selectedIds.isEmpty())
                assertNextConfirmation(latest, SummaryArrival.AfterBack)
            }
        }
    }

    @Test
    fun changesDuringARecheckAfterBackInvalidateItsResultEvenIfTheBatchRefreshFails() {
        val change = ChatChanges(mailDraftIds = setOf(firstMailId))
        verifyChangeDuringRecheck(change)
        verifyChangeDuringRecheck(ChatChanges(mailConnectorSlugs = setOf("gmail")))
        verifyChangeDuringRecheck(ChatChanges(resync = true))
        // Progress captured by the GET can also be stale after a send rolls back.
        verifyChangeDuringRecheck(change, MailDraftStatus.SENDING)
        verifyChangeDuringRecheck(change, MailDraftStatus.QUEUED)
    }

    private fun verifyChangeDuringRecheck(
        change: ChatChanges,
        status: MailDraftStatus = MailDraftStatus.DRAFT,
    ) = withDelayedSummary { release ->
        visitDetail()
        fixture[firstMailId] = fixture[firstMailId].copy(status = status)
        fixture.beforeBatch = { throw httpError(503) }
        val disconnected = mailDraft().asReconnect()
        withHeldRead({ release.complete(Unit) }) {
            fixture[firstMailId] = disconnected
            repeat(2) { step { fixture.changes.emit(change) } }
        }
        assertEquals(disconnected.toReviewDraft(), row().summary)
        assertFalse(row().canSend)
        assertFalse(row().canDelete)
        assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
        assertNull(model.state.value[firstMailId])
    }

    @Test
    fun aLaterHeaderCannotSettleAPendingDetailCheck() {
        val edited = mailDraft("Edited again")
        val delayed = MailReviewItem(firstMailId, edited.toReviewDraft())
        val next = SuspendGate()
        withDelayedSummary(
            initialStatus = MailDraftStatus.SENDING,
            tail = {
                next.hold()
                emit(delayed)
            },
        ) { release ->
            val seen = visitDetail()
            fixture[firstMailId] = edited.asReconnect()
            val (_, finishRead) = fixture.holdReadGate()
            completeOnExit(next.release, finishRead) {
                step { release.complete(Unit) }
                assertEquals(MailDraftStatus.SENDING, batchDrafts().first().status)
                step { next.release.complete(Unit) }
                model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
                assertTrue(review().selectedIds.isEmpty())
                assertEquals(seen, row().summary)
                idle { finishRead.complete(Unit) }
            }
            assertNextConfirmation(edited.asReconnect(), SummaryArrival.AfterBack)
        }

        val failed = MailReviewItem(firstMailId, draft = null, failed = true)
        for (item in listOf(delayed, failed, null)) {
            withDelayedSummary { release ->
                val seen = visitDetail()
                val sibling = MailReviewItem(secondMailId, fixture[secondMailId].toReviewDraft())
                val replacement = SuspendGate()
                completeOnExit(replacement.release) {
                    withHeldRead({ release.complete(Unit) }) {
                        fixture[firstMailId] = edited
                        fixture.reviewStreamHandler = {
                            flow {
                                replacement.hold()
                                if (item != null) emit(item)
                                emit(sibling)
                            }
                        }
                        step { fixture.emitDraftChange(firstMailId) }
                        replacement.started.await()
                        fixture.beforeBatch = { throw httpError(503) }
                        fixture[firstMailId] = edited.asReconnect()
                        step { fixture.emitDraftChange(firstMailId) }
                        step { replacement.release.complete(Unit) }
                        model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
                        assertTrue(review().selectedIds.isEmpty())
                        assertEquals(seen, row().summary)
                        assertTrue(row(secondMailId).canSend)
                    }
                }
                assertEquals(edited.asReconnect().toReviewDraft(), row().summary)
                assertFalse(row().canSend)
                assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
            }
        }
    }

    @Test
    fun refreshStartedBeforeTheConflictCannotReplaceItsVerifiedResult() =
        withDelayedSummary { release ->
            fixture[firstMailId] = mailDraft("Opened")
            activateReviewing(firstMailId)
            withHeldRead({ model.refresh(firstMailId) }) {
                fixture.beforeRead = {}
                fixture[firstMailId] = mailDraft("Latest")
                step { release.complete(Unit) }
            }
            assertEquals("Latest", entryOf(firstMailId).draft?.subject)
            assertEquals("Latest", row().summary?.subject)
        }

    @Test
    fun aConflictRetiresTheDetailDiscardEvenIfTheRecheckMatches() = withDelayedSummary { release ->
        val shown = mailDraft("Changed")
        fixture[firstMailId] = shown
        model.selectBatchDraft(mailBatchId, firstMailId)
        activateReviewing(firstMailId)
        model.openDeleteConfirmation(firstMailId, shown)
        val dialog = checkNotNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)

        withHeldRead({ release.complete(Unit) }) {
            assertNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)
            model.openDeleteConfirmation(firstMailId, shown)
            assertNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)
        }

        idle { model.answerDeleteConfirmation(firstMailId, dialog, confirmed = true) }
        assertTrue(fixture.deletes.isEmpty())
        model.openDeleteConfirmation(firstMailId, shown)
        assertNotNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)
    }

    @Test
    fun delayedDetailActionsCannotInterruptTheBatchRecheck() {
        val approval =
            mailDraft("Approval")
                .copy(
                    gmailMessageId = "rev-a",
                    gmailReview = GmailReviewState.APPROVAL,
                    detailAvailable = false,
                )
        for (shown in listOf(mailDraft("Changed"), approval)) {
            withDelayedSummary { release ->
                fixture[firstMailId] = shown
                model.selectBatchDraft(mailBatchId, firstMailId)
                activateReviewing(firstMailId)
                val latest = mailDraft("Latest")
                fixture[firstMailId] = latest
                withHeldRead({ release.complete(Unit) }) {
                    step {
                        if (shown == approval) model.requestRead(firstMailId, shown)
                        else model.send(firstMailId, shown)
                    }
                    assertFalse(entryOf(firstMailId).busy)
                    assertTrue(fixture.reviewActions.isEmpty())
                }
                assertEquals(latest, entryOf(firstMailId).draft)
                assertEquals(latest.toReviewDraft(), row().summary)
                assertTrue(row().canSend)
                assertTrue(fixture.sends.isEmpty())
            }
        }
    }

    @Test
    fun returningWhileTheCheckIsRunningKeepsOnlyTheBatchObserver() = withDelayedSummary { release ->
        model.selectBatchDraft(mailBatchId, firstMailId)
        fixture[firstMailId] = mailDraft("Changed")
        activateReviewing(firstMailId)
        fixture[firstMailId] = mailDraft("Latest")
        withHeldRead({ release.complete(Unit) }) {
            model.selectBatchDraft(mailBatchId, null)
            deactivate(firstMailId)
            assertFalse(row().canSend)
        }
        assertEquals("Latest", row().summary?.subject)
        assertTrue(row().canSend)
        assertNull(model.state.value[firstMailId])
    }

    @Test
    fun aLateHeaderCannotReplaceTheSubjectAfterDetailConfirmsProgress() {
        for (status in MailDraftStatus.entries.filterNot { it == MailDraftStatus.DRAFT }) {
            for (initial in MailDraftStatus.entries) {
                if (initial.isTerminal && initial != status) continue
                withDelayedSummary(initial) { release ->
                    val seen = visitDetail(mailDraft("Verified subject").copy(status = status))
                    idle { release.complete(Unit) }
                    assertEquals(status, batchDrafts().first().status)
                    assertEquals(seen, row().summary)
                    assertFalse(row().canSend)
                    assertEquals(listOf(firstMailId), fixture.reads)
                }
            }
        }
        withDelayedSummary(MailDraftStatus.SENT) { release ->
            val sent = fixture[firstMailId]
            val seen = visitDetail(sent.asReconnect())
            idle { release.complete(Unit) }
            assertEquals(seen, row().summary)

            fixture.reviewStreamHandler = null
            fixture[firstMailId] = sent.copy(bounces = listOf(mailBounce))
            idle { fixture.emitDraftChange(firstMailId) }
            assertEquals(fixture[firstMailId].toReviewDraft(), row().summary)
            assertTrue(batchDrafts().first().bounced == true)
            assertEquals(listOf(firstMailId), fixture.reads)
        }
    }

    @Test
    fun olderReadsCannotReopenASendAfterTheBatchReportsProgress() {
        // The first detail can also be the first indication of a send. A draft header
        // delivered while opening it cannot keep the row selectable after Back.
        withDelayedSummary { release ->
            fixture[firstMailId] = fixture[firstMailId].copy(status = MailDraftStatus.SENDING)
            withHeldRead({ model.activate(listOf(firstMailId), reviewing = true) }) {
                step { release.complete(Unit) }
            }
            deactivate(firstMailId)
            model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
            assertTrue(review().selectedIds.isEmpty())
            assertEquals(MailDraftStatus.SENDING, batchDrafts().first().status)
            assertEquals(listOf(firstMailId), fixture.reads)
        }
        for (status in
            listOf(MailDraftStatus.QUEUED, MailDraftStatus.SENDING, MailDraftStatus.SENT)) {
            val tail = SuspendGate()
            withDelayedSummary(tail = { tail.hold() }) { release ->
                val edited = mailDraft("Verified").copy(to = listOf("updated@example.com"))
                visitDetail(edited)
                fixture.reviewStreamHandler = null
                fixture[firstMailId] = edited.copy(status = status)
                completeOnExit(tail.release) {
                    step { fixture.emitDraftChange(firstMailId) }
                    assertEquals(status, batchDrafts().first().status)
                    step { release.complete(Unit) }
                    tail.started.await()

                    model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
                    assertTrue(status.name, review().selectedIds.isEmpty())
                    assertEquals(status, batchDrafts().first().status)
                    assertEquals(edited.subject, row().summary?.subject)
                    assertEquals(listOf(firstMailId), fixture.reads)
                    idle { tail.release.complete(Unit) }
                }
                if (status.isInFlight) {
                    // The provider can roll a failed send back to an editable draft.
                    val restored = mailDraft("Restored")
                    fixture[firstMailId] = restored
                    idle { fixture.emitDraftChange(firstMailId) }
                    assertNextConfirmation(restored, SummaryArrival.AfterBack)
                }
            }
        }
        withDelayedSummary { release ->
            val sending = fixture[firstMailId].copy(status = MailDraftStatus.SENDING)
            fixture.reviewStreamHandler = null
            model.selectBatchDraft(mailBatchId, firstMailId)
            withHeldRead({ model.activate(listOf(firstMailId), reviewing = true) }) {
                // A sibling triggers the batch refresh but does not request another detail GET.
                fixture[firstMailId] = sending
                step { fixture.emitDraftChange(secondMailId) }
                assertEquals(MailDraftStatus.SENDING, batchDrafts().first().status)
            }
            assertEquals(sending, entryOf(firstMailId).draft)
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            model.selectBatchDraft(mailBatchId, null)
            deactivate(firstMailId)
            idle { release.complete(Unit) }
            model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
            assertTrue(review().selectedIds.isEmpty())
        }
    }

    private enum class RollbackStart {
        BeforeHeader,
        AfterHeader,
        AfterBack,
    }

    @Test
    fun aSendRollbackNeedsFreshRecipientsBeforeTheRowCanBeSelectedAgain() {
        val restored = mailDraft("Restored").copy(to = listOf("current@example.com"))
        for (latest in listOf(restored, restored.asReconnect())) {
            for (start in RollbackStart.entries) verifyRollback(latest, start)
            verifyRollbackWithSharedRead(latest)
        }
        verifyRollback(restored, RollbackStart.AfterHeader, pause = true)
        verifyOpeningDuringSend(restored)
        verifyOpeningDuringSend(restored.copy(status = MailDraftStatus.SENT))
    }

    private fun verifyOpeningDuringSend(latest: MailDraft) =
        withDelayedSummary(MailDraftStatus.SENDING) { release ->
            fixture.reviewStreamHandler = null
            withHeldRead({ model.activate(listOf(firstMailId)) }) {
                // Only the batch learns that the send has finished or rolled back.
                fixture[firstMailId] = latest
                step { fixture.emitDraftChange(secondMailId) }
                step { release.complete(Unit) }
                assertEquals(latest.toReviewDraft(), row().summary)
            }
            assertEquals(latest.toReviewDraft(), row().summary)
            assertEquals(latest, entryOf(firstMailId).draft)
            assertEquals(latest.status == MailDraftStatus.DRAFT, row().canSend)
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        }

    private fun verifyRollback(latest: MailDraft, start: RollbackStart, pause: Boolean = false) {
        val tail = SuspendGate()
        withDelayedSummary(tail = { tail.hold() }) { release ->
            if (start == RollbackStart.AfterBack) visitDetail()
            suspend fun deliverFirstHeader() {
                step { release.complete(Unit) }
                tail.started.await()
            }
            completeOnExit(tail.release) {
                if (start != RollbackStart.BeforeHeader) deliverFirstHeader()
                val seen = model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)?.summary
                val reads = fixture.reads.toList()
                fixture.reviewStreamHandler = null
                fixture[firstMailId] = fixture[firstMailId].copy(status = MailDraftStatus.SENDING)
                step { fixture.emitDraftChange(firstMailId) }
                assertEquals(MailDraftStatus.SENDING, batchDrafts().first().status)

                // The batch can report the rollback before its new headers arrive.
                fixture[firstMailId] = latest
                step { fixture.emitDraftChange(firstMailId) }
                assertEquals(MailDraftStatus.DRAFT, batchDrafts().first().status)
                if (start == RollbackStart.BeforeHeader) deliverFirstHeader()
                model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
                assertTrue(review().selectedIds.isEmpty())
                assertEquals(
                    seen,
                    model.batchMemberReviews.value[mailBatchId]?.get(firstMailId)?.summary,
                )
                assertTrue(row(secondMailId).canSend)
                if (pause) {
                    step { model.pauseBatch(mailBatchId) }
                    fixture.beforeBatch = { throw httpError(503) }
                    idle { model.observeBatchResumed(mailBatchId, refresh = true) }
                    assertTrue(row().failed)
                    assertFalse(row().canSend)
                    fixture.beforeBatch = {}
                    step { fixture.emitDraftChange(firstMailId) }
                }
                idle { tail.release.complete(Unit) }

                assertEquals(reads, fixture.reads)
                assertNextConfirmation(latest, SummaryArrival.AfterBack)
            }
        }
    }

    private fun verifyRollbackWithSharedRead(latest: MailDraft) = withDelayedSummary { release ->
        activate(firstMailId)
        visitDetail(fixture[firstMailId])
        val old = SuspendGate()
        completeOnExit(old.release) {
            fixture.beforeRead = { old.hold() }
            step { model.refresh(firstMailId) }
            old.started.await()
            fixture[firstMailId] = fixture[firstMailId].copy(status = MailDraftStatus.SENDING)
            step { fixture.emitDraftChange(firstMailId) }
            assertEquals(MailDraftStatus.SENDING, batchDrafts().first().status)

            // A fresh header can confirm the rollback before the single card's old GET ends.
            fixture.reviewStreamHandler = null
            fixture[firstMailId] = latest
            step { release.complete(Unit) }
            assertEquals(latest.toReviewDraft(), row().summary)
            withHeldRead({ old.release.complete(Unit) }) {
                assertNextConfirmation(latest, SummaryArrival.AfterBack)
            }
            assertEquals(latest, entryOf(firstMailId).draft)
        }
    }

    @Test
    fun aRecheckSharedWithASingleCardCannotReopenAQueuedSend() {
        val verified = mailDraft("Verified")
        for (edited in listOf(verified, verified.asReconnect())) {
            verifySharedRecheck(edited, fromStream = false)
            verifySharedRecheck(edited, fromStream = true)
        }
    }

    private fun verifySharedRecheck(edited: MailDraft, fromStream: Boolean) {
        val queued = mailDraft("Queued elsewhere").copy(status = MailDraftStatus.QUEUED)
        val tail = SuspendGate()
        withDelayedSummary(
            tail = {
                tail.hold()
                if (fromStream) emit(MailReviewItem(firstMailId, queued.toReviewDraft()))
            },
        ) { release ->
            fixture[firstMailId] = edited
            activate(firstMailId)
            visitDetail(edited)
            fixture.reviewStreamHandler = null
            val old = SuspendGate()
            val fresh = SuspendGate()
            completeOnExit(tail.release, old.release, fresh.release) {
                fixture.beforeRead = { old.hold() }
                step { release.complete(Unit) }
                old.started.await()
                fixture.beforeRead = { fresh.hold() }
                fixture[firstMailId] = queued
                step {
                    if (fromStream) tail.release.complete(Unit)
                    else fixture.emitDraftChange(firstMailId)
                }
                assertEquals(MailDraftStatus.QUEUED, batchDrafts().first().status)
                step { old.release.complete(Unit) }
                fresh.started.await()

                val member = batchDrafts().first()
                assertFalse(member.needsReconnect(entryOf(firstMailId).draft))
                assertFalse(member.reviewNeedsReconnect(row().summary))
                model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
                assertTrue(review().selectedIds.isEmpty())
                assertEquals(MailDraftStatus.QUEUED, member.status)
                step { fresh.release.complete(Unit) }
                idle { tail.release.complete(Unit) }
                assertEquals(queued, entryOf(firstMailId).draft)
                assertFalse(row().canSend)
            }
        }
    }

    @Test
    fun missingOrSentRowSupersedesAnOutstandingBatchRecheck() {
        for (replacement in listOf(null, mailDraft().copy(status = MailDraftStatus.SENT))) {
            val changed = CompletableDeferred<Unit>()
            withDelayedSummary(
                tail = {
                    changed.await()
                    emit(MailReviewItem(firstMailId, replacement?.toReviewDraft()))
                },
            ) { release ->
                visitDetail()
                withHeldRead({ release.complete(Unit) }) { step { changed.complete(Unit) } }
                assertEquals(replacement?.toReviewDraft(), row().summary)
                assertEquals(replacement == null, row().unavailable)
                assertFalse(row().canSend)
            }
        }
    }

    @Test
    fun failedRecheckKeepsTheDraftDisabledUntilAFreshRead() = withDelayedSummary { release ->
        val seen = visitDetail()
        fixture.readFailure = httpError(503)
        idle { release.complete(Unit) }
        assertTrue(row().failed)
        assertFalse(row().canSend)
        assertEquals(seen, row().summary)
        fixture.readFailure = null
        activateReviewing(firstMailId)
        assertTrue(row().canSend)
    }

    @Test
    fun accessLossDuringRecheckClearsTheVerifiedContent() = withDelayedSummary { release ->
        visitDetail()
        fixture.readFailure = httpError(403)
        idle { release.complete(Unit) }
        assertTrue(row().unavailable)
        assertNull(row().summary)
        assertFalse(row().canSend)
    }

    @Test
    fun pausingWhileARecheckWaitsForDiscardPreflightLeavesTheRowRetryable() =
        withDelayedSummary { release ->
            val seen = pauseDuringDiscard(release)
            fixture.beforeBatch = { throw httpError(503) }
            idle { model.observeBatchResumed(mailBatchId, refresh = true) }
            assertTrue(row().failed)
            assertFalse(row().canDelete)
            assertEquals(seen, row().summary)

            fixture[firstMailId] = mailDraft("Refreshed")
            model.selectBatchDraft(mailBatchId, firstMailId)
            activateReviewing(firstMailId)
            assertEquals("Refreshed", row().summary?.subject)
            assertTrue(row().canDelete)
        }

    @Test
    fun resumingBeforeDiscardPreflightEndsKeepsTheUpdatedRowButWaitsToEnableIt() =
        withDelayedSummary { release ->
            val updated = mailDraft("Updated")
            pauseDuringDiscard(release) {
                fixture.reviewStreamHandler = null
                fixture[firstMailId] = updated
                step { model.observeBatchResumed(mailBatchId, refresh = true) }
                assertFalse(row().canDelete)
            }
            assertEquals(updated.toReviewDraft(), row().summary)
            assertTrue(row().canDelete)
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        }

    private suspend fun MailTestScope.pauseDuringDiscard(
        release: CompletableDeferred<Unit>,
        whilePaused: suspend () -> Unit = {},
    ): MailReviewDraft {
        val seen = mailDraft("Changed")
        fixture[firstMailId] = seen
        model.selectBatchDraft(mailBatchId, firstMailId)
        activateReviewing(firstMailId)
        model.openDeleteConfirmation(firstMailId, seen)
        val dialog = checkNotNull(model.draftReviews.value[firstMailId]?.deleteConfirmation)
        withHeldRead({ model.answerDeleteConfirmation(firstMailId, dialog, confirmed = true) }) {
            step { release.complete(Unit) }
            model.selectBatchDraft(mailBatchId, null)
            deactivate(firstMailId)
            step { model.pauseBatch(mailBatchId) }
            whilePaused()
        }
        assertTrue(fixture.deletes.isEmpty())
        return seen.toReviewDraft()
    }

    @Test
    fun pauseRetiresRecheckAndResumeAcceptsFreshSummariesWithoutDetailReads() {
        withDelayedSummary { release ->
            val seen = visitDetail()
            fixture[firstMailId] = mailDraft("During recheck")
            withHeldRead({ release.complete(Unit) }) { step { model.pauseBatch(mailBatchId) } }
            assertEquals(seen, row().summary)

            fixture.reviewStreamHandler = null
            fixture[firstMailId] = mailDraft("Fresh")
            idle { model.observeBatchResumed(mailBatchId, refresh = false) }
            assertEquals("Fresh", row().summary?.subject)
            assertTrue(row().canSend)
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        }

        // A card can outlive the batch and discover the conflict only after the pause.
        mailTest {
            withHeldRead({ model.activate(listOf(firstMailId)) }) {
                fixture[firstMailId] = mailDraft("Changed")
                step { model.activateBatch(mailBatchId, reviewing = true) }
                model.pauseBatch(mailBatchId)
                fixture.onGet = { throw httpError(503) }
            }
            fixture.beforeBatch = { throw httpError(503) }
            idle { model.observeBatchResumed(mailBatchId, refresh = true) }
            assertFalse(row().rechecking)
            assertTrue(row().failed)
            assertFalse(row().canSend)
        }
    }

    private fun MailTestScope.review() = model.batchReviews.value.getValue(mailBatchId)

    private fun MailTestScope.row(id: String = firstMailId) =
        model.batchMemberReviews.value.getValue(mailBatchId).getValue(id)

    private suspend fun MailTestScope.visitDetail(
        detail: MailDraft = mailDraft("Changed"),
        whileOpen: suspend () -> Unit = {},
    ): MailReviewDraft {
        fixture[firstMailId] = detail
        model.selectBatchDraft(mailBatchId, firstMailId)
        activateReviewing(firstMailId)
        assertEquals(detail.toReviewDraft(), row().summary)
        whileOpen()
        model.selectBatchDraft(mailBatchId, null)
        deactivate(firstMailId)
        return detail.toReviewDraft()
    }

    // A send can roll back after the batch captured its status but before the detail GET.
    private fun withEachNonterminalSummary(
        test: suspend MailTestScope.(CompletableDeferred<Unit>) -> Unit,
    ) {
        for (status in
            listOf(MailDraftStatus.DRAFT, MailDraftStatus.QUEUED, MailDraftStatus.SENDING)) {
            withDelayedSummary(status, test = test)
        }
    }

    private fun withDelayedSummary(
        initialStatus: MailDraftStatus = MailDraftStatus.DRAFT,
        tail: suspend FlowCollector<MailReviewItem>.() -> Unit = {},
        test: suspend MailTestScope.(CompletableDeferred<Unit>) -> Unit,
    ) = mailTest {
        fixture[firstMailId] = fixture[firstMailId].copy(status = initialStatus)
        val original = MailReviewItem(firstMailId.uppercase(), fixture[firstMailId].toReviewDraft())
        val gate = SuspendGate()
        fixture.reviewStreamHandler = {
            flow {
                gate.hold()
                emit(original)
                emit(MailReviewItem(secondMailId, fixture[secondMailId].toReviewDraft()))
                tail()
            }
        }
        completeOnExit(gate.release) {
            step { model.activateBatch(mailBatchId, reviewing = true) }
            gate.started.await()
            test(gate.release)
        }
    }
}
