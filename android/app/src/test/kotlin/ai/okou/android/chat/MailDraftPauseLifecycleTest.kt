package ai.okou.android.chat

import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MailDraftPauseLifecycleTest {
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

    private fun MailDraftModelTest.Fixture.holdReadGate():
        Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeRead = {
            started.complete(Unit)
            release.await()
        }
        return started to release
    }

    private fun MailDraftModelTest.Fixture.holdBatchGate():
        Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeBatch = {
            started.complete(Unit)
            release.await()
        }
        return started to release
    }

    private fun MailTestScope.reviewOf(id: String) = model.draftReviews.value[id]

    private fun MailTestScope.firstBatchStatus() = batchDrafts().first().draftStatus
}
