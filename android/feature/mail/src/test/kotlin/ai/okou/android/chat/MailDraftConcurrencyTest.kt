package ai.okou.android.chat

import ai.okou.android.api.*
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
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
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            assertReconnect(firstMailId, noError = true)
            assertFalse(entryOf(firstMailId).canSend)
            assertFalse(entryOf(firstMailId).canDelete)

            // Opening review on the already visible draft observes the reconnect state directly.
            activateReviewing(firstMailId)
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            assertReconnect(firstMailId, noError = true)
            assertFalse(entryOf(firstMailId).canSend)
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
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        assertReconnect(firstMailId, noError = true)
        assertFalse(entryOf(firstMailId).canSend)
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
        assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        assertReconnect(firstMailId, noError = true)
        assertFalse(entryOf(firstMailId).canSend)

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
        assertFalse(entryOf(secondMailId).canSend)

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
        assertFalse(entryOf(thirdMailId).canSend)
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

    private suspend fun MailTestScope.withHeldRead(
        start: suspend () -> Unit,
        whileHeld: suspend () -> Unit,
    ) {
        val (started, release) = fixture.holdReadGate()
        try {
            step(start)
            started.await()
            whileHeld()
            fixture.beforeRead = {}
            idle { release.complete(Unit) }
        } finally {
            fixture.beforeRead = {}
            release.complete(Unit)
        }
    }

    private suspend fun MailTestScope.emitConnectorChange(slug: String) =
        fixture.changes.emit(ChatChanges(mailConnectorSlugs = setOf(slug)))
}
