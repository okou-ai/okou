package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MailDraftConcurrencyTest {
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
        assertEquals(1, fixture.sessionFailures.size)
        assertTrue(fixture.sessionFailures.single() is ApiFailure.Unauthenticated)
    }

    @Test
    fun partAndDownloadPartReportWorkspaceSessionFailures() = mailTest {
        val temp = File.createTempFile("mail-part-session", ".part")
        try {
            fixture.onSessionFailure = {}
            fixture.onPart = { _, _, _ -> throw ApiFailure.Unauthenticated() }
            fixture.onDownloadPart = { _, _, _, _ -> throw httpError(401) }

            assertTrue(
                runCatching { model.part(firstMailId, "1", 1024) }.exceptionOrNull()
                    is ApiFailure.Unauthenticated,
            )
            assertTrue(
                runCatching { model.downloadPart(firstMailId, "1", temp, 1024) }.exceptionOrNull()
                    is ApiFailure.Http,
            )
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
}
