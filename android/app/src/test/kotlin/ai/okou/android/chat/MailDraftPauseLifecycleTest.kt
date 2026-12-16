package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MailDraftPauseLifecycleTest {
    @Test
    fun pausingDraftsCancelsInFlightReadWithoutEvictingAndHonorsMultiObserverRefCount() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            model.observeDraftsResumed(listOf(firstMailId), refresh = false)
            runCurrent()
            assertEquals("Release review", model.state.value[firstMailId]?.draft?.subject)
            val readsAfterInitial = fixture.reads.size

            // A second resumed observer keeps the draft active when the first pauses.
            model.activate(listOf(firstMailId))
            model.observeDraftsResumed(listOf(firstMailId), refresh = false)
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            fixture.beforeRead = {
                readStarted.complete(Unit)
                releaseRead.await()
            }
            fixture.drafts[firstMailId] = mailDraft("Updated subject")
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            runCurrent()
            readStarted.await()
            assertEquals(readsAfterInitial + 1, fixture.reads.size)

            model.pauseDrafts(listOf(firstMailId))
            runCurrent()
            releaseRead.complete(Unit)
            advanceUntilIdle()
            assertEquals("Updated subject", model.state.value[firstMailId]?.draft?.subject)

            // Pausing the last resumed observer cancels an in-flight read without evicting entry.
            val pausedReadStarted = CompletableDeferred<Unit>()
            val releasePausedRead = CompletableDeferred<Unit>()
            fixture.beforeRead = {
                pausedReadStarted.complete(Unit)
                releasePausedRead.await()
            }
            fixture.drafts[firstMailId] = mailDraft("Should wait until resume")
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            runCurrent()
            pausedReadStarted.await()

            model.pauseDrafts(listOf(firstMailId))
            runCurrent()
            // Entry remains mounted while paused, and invalidations do not launch new reads.
            assertEquals("Updated subject", model.state.value[firstMailId]?.draft?.subject)
            val readsWhilePaused = fixture.reads.size
            fixture.beforeRead = {}
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            advanceUntilIdle()
            assertEquals(readsWhilePaused, fixture.reads.size)
            assertEquals("Updated subject", model.state.value[firstMailId]?.draft?.subject)

            // Resuming refreshes cleanly.
            model.observeDraftsResumed(listOf(firstMailId), refresh = true)
            advanceUntilIdle()
            assertEquals(readsWhilePaused + 1, fixture.reads.size)
            assertEquals(
                "Should wait until resume",
                model.state.value[firstMailId]?.draft?.subject,
            )
            releasePausedRead.complete(Unit)
        }
    }

    @Test
    fun pausingBatchCancelsInFlightReadWithoutEvictingAndResumesCleanly() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activateBatch(mailBatchId)
            model.observeBatchResumed(mailBatchId, refresh = false)
            runCurrent()
            assertEquals(
                MailDraftStatus.DRAFT,
                model.batches.value[mailBatchId]?.batch?.drafts?.first()?.draftStatus,
            )

            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            fixture.beforeBatch = {
                readStarted.complete(Unit)
                releaseRead.await()
            }
            fixture.drafts[firstMailId] =
                fixture.drafts.getValue(firstMailId).copy(status = MailDraftStatus.SENT)
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            runCurrent()
            readStarted.await()

            model.pauseBatch(mailBatchId)
            runCurrent()
            assertEquals(
                MailDraftStatus.DRAFT,
                model.batches.value[mailBatchId]?.batch?.drafts?.first()?.draftStatus,
            )
            val readsWhilePaused = fixture.batchReads.size
            fixture.beforeBatch = {}
            fixture.changes.emit(ChatChanges(resync = true))
            advanceUntilIdle()
            assertEquals(readsWhilePaused, fixture.batchReads.size)

            model.observeBatchResumed(mailBatchId, refresh = true)
            advanceUntilIdle()
            assertEquals(readsWhilePaused + 1, fixture.batchReads.size)
            assertEquals(
                MailDraftStatus.SENT,
                model.batches.value[mailBatchId]?.batch?.drafts?.first()?.draftStatus,
            )
            releaseRead.complete(Unit)
        }
    }

    @Test
    fun draftReviewStateHoistsDeleteConfirmationAndReconcilesAttachmentPreview() = runTest {
        withFixture { fixture ->
            val attachment =
                MailDraftAttachment(
                    filename = "summary.txt",
                    contentType = "text/plain",
                    size = 128L,
                    partId = "att-1",
                )
            val draftWithAttachment = mailDraft().copy(attachments = listOf(attachment))
            fixture.drafts[firstMailId] = draftWithAttachment
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            model.activate(listOf(firstMailId, secondMailId), reviewing = true)
            runCurrent()

            // Delete confirmation hoists in model and clears on dismiss or delete.
            model.openDeleteConfirmation(firstMailId, draftWithAttachment)
            assertEquals(
                draftWithAttachment,
                model.draftReviews.value[firstMailId]?.deleteConfirmation,
            )
            model.dismissDeleteConfirmation(firstMailId)
            assertNull(model.draftReviews.value[firstMailId])

            // Attachment preview clears automatically when draft requires reconnect.
            model.openAttachmentPreview(firstMailId, attachment)
            assertEquals(attachment, model.draftReviews.value[firstMailId]?.attachmentPreview)
            fixture.drafts[firstMailId] =
                draftWithAttachment.copy(
                    accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                    detailAvailable = false,
                )
            model.refresh(firstMailId)
            advanceUntilIdle()
            assertNull(model.draftReviews.value[firstMailId])

            // Attachment preview clears when the attachment is removed on refresh.
            fixture.drafts[firstMailId] = draftWithAttachment
            model.refresh(firstMailId)
            advanceUntilIdle()
            model.openAttachmentPreview(firstMailId, attachment)
            assertEquals(attachment, model.draftReviews.value[firstMailId]?.attachmentPreview)
            fixture.drafts[firstMailId] = draftWithAttachment.copy(attachments = emptyList())
            model.refresh(firstMailId)
            advanceUntilIdle()
            assertNull(model.draftReviews.value[firstMailId])

            // Switching batch draft or closing draft/batch review clears hoisted review state.
            fixture.drafts[firstMailId] = draftWithAttachment
            model.refresh(firstMailId)
            advanceUntilIdle()
            model.selectBatchDraft(mailBatchId, firstMailId)
            model.openDeleteConfirmation(firstMailId, draftWithAttachment)
            model.openAttachmentPreview(firstMailId, attachment)
            model.selectBatchDraft(mailBatchId, secondMailId)
            assertNull(model.draftReviews.value[firstMailId])

            model.openDeleteConfirmation(secondMailId, fixture.drafts.getValue(secondMailId))
            model.closeBatchReview(mailBatchId)
            assertNull(model.draftReviews.value[secondMailId])

            // Deleting clears deleteConfirmation and attachmentPreview synchronously on success.
            model.openDeleteConfirmation(firstMailId, draftWithAttachment)
            model.openAttachmentPreview(firstMailId, attachment)
            model.delete(firstMailId, draftWithAttachment)
            advanceUntilIdle()
            assertNull(model.draftReviews.value[firstMailId])
            assertEquals(MailDraftStatus.DELETED, model.state.value[firstMailId]?.draft?.status)

            // closeAllDraftReviews clears remaining review entries across drafts.
            val second = fixture.drafts.getValue(secondMailId)
            model.openDeleteConfirmation(secondMailId, second)
            model.closeAllDraftReviews()
            assertEquals(
                emptyMap<String, MailDraftModel.DraftReviewState>(),
                model.draftReviews.value,
            )
        }
    }

    @Test
    fun attachmentPreviewSurvivesDraftDeactivationDuringBatchRefreshUntilReload() = runTest {
        withFixture { fixture ->
            val attachment =
                MailDraftAttachment(
                    filename = "summary.txt",
                    contentType = "text/plain",
                    size = 128L,
                    partId = "att-1",
                )
            val draftWithAttachment = mailDraft().copy(attachments = listOf(attachment))
            fixture.drafts[firstMailId] = draftWithAttachment
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            model.activate(listOf(firstMailId), reviewing = true)
            runCurrent()
            model.selectBatchDraft(mailBatchId, firstMailId)
            model.openAttachmentPreview(firstMailId, attachment)
            assertEquals(attachment, model.draftReviews.value[firstMailId]?.attachmentPreview)

            // Simulate panel recreation: draft entry is evicted before the batch refreshes.
            model.deactivate(listOf(firstMailId))
            assertNull(model.state.value[firstMailId])
            model.observeBatchResumed(mailBatchId, refresh = true)
            advanceUntilIdle()
            assertEquals(attachment, model.draftReviews.value[firstMailId]?.attachmentPreview)

            // Reloading the draft with the attachment intact preserves the preview.
            model.activate(listOf(firstMailId), reviewing = true)
            advanceUntilIdle()
            assertEquals(attachment, model.draftReviews.value[firstMailId]?.attachmentPreview)

            // If the batch reports the member deleted while the draft entry is unloaded,
            // attachmentPreview clears immediately without waiting for a draft reload.
            model.deactivate(listOf(firstMailId))
            assertNull(model.state.value[firstMailId])
            fixture.drafts[firstMailId] =
                draftWithAttachment.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
            model.observeBatchResumed(mailBatchId, refresh = true)
            advanceUntilIdle()
            assertNull(model.draftReviews.value[firstMailId])

            // If the draft reloads as HTTP 404 (unavailable), attachmentPreview clears immediately.
            fixture.drafts[firstMailId] = draftWithAttachment
            model.activate(listOf(firstMailId), reviewing = true)
            advanceUntilIdle()
            model.openAttachmentPreview(firstMailId, attachment)
            model.deactivate(listOf(firstMailId))
            fixture.readFailure = ApiFailure.Http(404, null, null, null)
            model.activate(listOf(firstMailId), reviewing = true)
            advanceUntilIdle()
            assertNull(model.draftReviews.value[firstMailId])
        }
    }

    private suspend fun TestScope.withFixture(block: suspend (MailDraftModelTest.Fixture) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            MailDraftModelTest.Fixture().use { block(it) }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
