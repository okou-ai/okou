package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.auth.WorkspaceFeatureSwitches
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MailDraftConcurrencyTest {
    @Test
    fun retryBackoffReleasesReadPermitsSoOtherDraftsProceedImmediately() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val failingIds =
                listOf(
                    "aa9b63e4-1b2c-41c3-8b45-3fc523c23101",
                    "aa9b63e4-1b2c-41c3-8b45-3fc523c23102",
                    "aa9b63e4-1b2c-41c3-8b45-3fc523c23103",
                    "aa9b63e4-1b2c-41c3-8b45-3fc523c23104",
                )
            val healthyId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23105"
            val healthyDraft = mailDraft("Healthy draft")
            val service =
                object : MailDraftService {
                    override suspend fun get(id: String): MailDraft {
                        if (id == healthyId) return healthyDraft
                        throw ApiFailure.Http(503, null, null, 30)
                    }

                    override suspend fun getBatch(id: String): MailDraftBatch =
                        error("Unexpected batch read")

                    override suspend fun send(id: String): MailDraft = error("Unexpected send")

                    override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse =
                        error("Unexpected batch send")

                    override suspend fun delete(id: String) = error("Unexpected delete")

                    override suspend fun part(id: String, partId: String, maxBytes: Long) =
                        error("Unexpected part")

                    override suspend fun downloadPart(
                        id: String,
                        partId: String,
                        file: File,
                        maxBytes: Long,
                    ) = error("Unexpected download")
                }
            val switches =
                WorkspaceFeatureSwitches({ setOf("mailBatchSend") }).also {
                    store.put("switches", it)
                }
            val model = createModel(store, service, switches, { throw AssertionError(it) })

            model.activate(failingIds)
            runCurrent()
            // All four failing drafts are now waiting on their 30s Retry-After backoff.
            model.activate(listOf(healthyId))
            runCurrent()

            assertEquals(healthyDraft, model.state.value[healthyId]?.draft)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun batchSwitchRetriesTransientFailureAndCoalescesResyncDuringRead() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val changes = MutableSharedFlow<ChatChanges>()
            val holdSecondRead = CompletableDeferred<Unit>()
            var switchReads = 0
            val service =
                object : MailDraftService {
                    override suspend fun get(id: String): MailDraft = error("Unexpected get")

                    override suspend fun getBatch(id: String): MailDraftBatch =
                        error("Unexpected batch")

                    override suspend fun send(id: String): MailDraft = error("Unexpected send")

                    override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse =
                        error("Unexpected batch send")

                    override suspend fun delete(id: String) = error("Unexpected delete")

                    override suspend fun part(id: String, partId: String, maxBytes: Long) =
                        error("Unexpected part")

                    override suspend fun downloadPart(
                        id: String,
                        partId: String,
                        file: File,
                        maxBytes: Long,
                    ) = error("Unexpected download")
                }
            val switches =
                WorkspaceFeatureSwitches({
                        switchReads++
                        when (switchReads) {
                            1 -> throw ApiFailure.Network(IOException("Transient offline"))
                            2 -> {
                                holdSecondRead.await()
                                emptySet()
                            }
                            else -> setOf("mailBatchSend", "mailBounceStatus")
                        }
                    })
                    .also { store.put("switches", it) }
            val model =
                createModel(
                    store,
                    service,
                    switches,
                    onSessionFailure = { throw AssertionError(it) },
                    changes = changes,
                )

            model.observeSwitches()
            // First attempt fails transiently; virtual time advances to the bounded retry, which
            // suspends on holdSecondRead.
            runCurrent()
            assertEquals(1, switchReads)
            assertNull(model.switches.value.batchEnabled)

            // Resync arrives while the retry is in flight after advancing into attempt 2.
            testScheduler.advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, switchReads)
            changes.emit(ChatChanges(resync = true))
            runCurrent()
            holdSecondRead.complete(Unit)
            advanceUntilIdle()

            assertEquals(3, switchReads)
            assertEquals(true, model.switches.value.batchEnabled)
            assertTrue(model.switches.value.bounceEnabled)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun sendingOutcomeAndWriteSessionFailureDoNotTriggerImmediateReadback() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val reads = mutableListOf<String>()
            val sessionFailures = mutableListOf<ApiFailure>()
            val outlookDraft = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
            val gmailDraft = mailDraft("Gmail", MailDraftProvider.GMAIL)
            val drafts = mutableMapOf(firstMailId to outlookDraft, secondMailId to gmailDraft)
            val service =
                object : MailDraftService {
                    override suspend fun get(id: String): MailDraft {
                        reads += id
                        return drafts.getValue(id)
                    }

                    override suspend fun getBatch(id: String): MailDraftBatch =
                        error("Unexpected batch")

                    override suspend fun send(id: String): MailDraft =
                        if (id == firstMailId) {
                            outlookDraft.copy(status = MailDraftStatus.SENDING).also {
                                drafts[id] = it
                            }
                        } else {
                            throw ApiFailure.Unauthenticated()
                        }

                    override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse =
                        error("Unexpected batch send")

                    override suspend fun delete(id: String) = error("Unexpected delete")

                    override suspend fun part(id: String, partId: String, maxBytes: Long) =
                        error("Unexpected part")

                    override suspend fun downloadPart(
                        id: String,
                        partId: String,
                        file: File,
                        maxBytes: Long,
                    ) = error("Unexpected download")
                }
            val switches =
                WorkspaceFeatureSwitches({ setOf("mailBatchSend") }).also {
                    store.put("switches", it)
                }
            val model = createModel(store, service, switches, { sessionFailures += it })

            model.activate(listOf(firstMailId, secondMailId))
            runCurrent()
            model.send(firstMailId, outlookDraft)
            model.send(secondMailId, gmailDraft)
            advanceUntilIdle()

            // Initial read + preflight read only; neither canonical SENDING nor a workspace
            // session failure fires an unsolicited readback.
            assertEquals(2, reads.count { it == firstMailId })
            assertEquals(MailDraftStatus.SENDING, model.state.value[firstMailId]?.draft?.status)
            assertEquals(
                MailDraftModel.Error.SendUnconfirmed,
                model.state.value[firstMailId]?.error,
            )
            assertEquals(2, reads.count { it == secondMailId })
            assertEquals(1, sessionFailures.size)
            assertTrue(sessionFailures.single() is ApiFailure.Unauthenticated)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun partAndDownloadPartReportWorkspaceSessionFailures() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val temp = File.createTempFile("mail-part-session", ".part")
        try {
            val sessionFailures = mutableListOf<ApiFailure>()
            val service =
                object : MailDraftService {
                    override suspend fun get(id: String): MailDraft = error("Unexpected get")

                    override suspend fun getBatch(id: String): MailDraftBatch =
                        error("Unexpected batch")

                    override suspend fun send(id: String): MailDraft = error("Unexpected send")

                    override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse =
                        error("Unexpected batch send")

                    override suspend fun delete(id: String) = error("Unexpected delete")

                    override suspend fun part(
                        id: String,
                        partId: String,
                        maxBytes: Long,
                    ): ByteArray = throw ApiFailure.Unauthenticated()

                    override suspend fun downloadPart(
                        id: String,
                        partId: String,
                        file: File,
                        maxBytes: Long,
                    ) {
                        throw ApiFailure.Http(401, null, null, null)
                    }
                }
            val switches =
                WorkspaceFeatureSwitches({ setOf("mailBatchSend") }).also {
                    store.put("switches", it)
                }
            val model = createModel(store, service, switches, { sessionFailures += it })

            assertTrue(
                runCatching { model.part(firstMailId, "1", 1024) }.exceptionOrNull()
                    is ApiFailure.Unauthenticated,
            )
            assertTrue(
                runCatching { model.downloadPart(firstMailId, "1", temp, 1024) }.exceptionOrNull()
                    is ApiFailure.Http,
            )
            assertEquals(2, sessionFailures.size)
            assertTrue(sessionFailures[0] is ApiFailure.Unauthenticated)
            assertTrue(sessionFailures[1] is ApiFailure.Http)
        } finally {
            temp.delete()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun singleDraftWriteIsBlockedWhileBulkSendIsActiveAndDeactivationPreservesQueuedDiscards() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = ViewModelStore()
            try {
                val first = mailDraft("First")
                val second = mailDraft("Second")
                val drafts = mutableMapOf(firstMailId to first, secondMailId to second)
                val singleSends = mutableListOf<String>()
                val deletes = mutableListOf<String>()
                val releaseSend = CompletableDeferred<Unit>()
                val releaseFirstDelete = CompletableDeferred<Unit>()
                val service =
                    object : MailDraftService {
                        override suspend fun get(id: String): MailDraft = drafts.getValue(id)

                        override suspend fun getBatch(id: String): MailDraftBatch =
                            mailBatch(drafts)

                        override suspend fun send(id: String): MailDraft {
                            singleSends += id
                            return drafts.getValue(id).copy(status = MailDraftStatus.SENT)
                        }

                        override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse {
                            releaseSend.await()
                            return SendMailDraftsResponse(
                                ids.map { id ->
                                    MailDraftBatchSendResult(
                                        mailDraftId = id,
                                        outcome = MailDraftBatchSendOutcome.NOT_STARTED,
                                    )
                                },
                            )
                        }

                        override suspend fun delete(id: String) {
                            deletes += id
                            if (id == firstMailId) releaseFirstDelete.await()
                            drafts[id] =
                                drafts
                                    .getValue(id)
                                    .copy(status = MailDraftStatus.DELETED, detailAvailable = false)
                        }

                        override suspend fun part(id: String, partId: String, maxBytes: Long) =
                            error("Unexpected part")

                        override suspend fun downloadPart(
                            id: String,
                            partId: String,
                            file: File,
                            maxBytes: Long,
                        ) = error("Unexpected download")
                    }
                val switches =
                    WorkspaceFeatureSwitches({ setOf("mailBatchSend") }).also {
                        store.put("switches", it)
                    }
                val model = createModel(store, service, switches, { throw AssertionError(it) })

                model.activateBatch(mailBatchId)
                model.activate(listOf(firstMailId, secondMailId))
                runCurrent()

                model.sendBatch(mailBatchId, listOf(firstMailId))
                runCurrent()
                assertTrue(model.batchActions.value[mailBatchId]?.busy == true)
                // Single-draft send on an item locked by an active bulk send must be ignored.
                model.send(firstMailId, first)
                runCurrent()
                assertTrue(singleSends.isEmpty())

                releaseSend.complete(Unit)
                advanceUntilIdle()
                assertTrue(model.batchActions.value[mailBatchId]?.busy != true)

                // Deactivating panel observers mid-bulk discard must not evict remaining queued
                // items before their sequential delete executes.
                model.discardBatch(mailBatchId, listOf(firstMailId, secondMailId))
                runCurrent()
                assertEquals(listOf(firstMailId), deletes)
                model.deactivate(listOf(firstMailId, secondMailId))
                model.deactivateBatch(mailBatchId)
                releaseFirstDelete.complete(Unit)
                advanceUntilIdle()

                assertEquals(listOf(firstMailId, secondMailId), deletes)
            } finally {
                store.clear()
                Dispatchers.resetMain()
            }
        }

    private fun createModel(
        store: ViewModelStore,
        service: MailDraftService,
        switches: WorkspaceFeatureSwitches,
        onSessionFailure: (ApiFailure) -> Unit,
        changes: Flow<ChatChanges> = emptyFlow(),
    ): MailDraftModel {
        val cards =
            ConversationActionCards.forTesting(changes) { scope ->
                ConversationActionCardStores(
                    mailDrafts =
                        MailDraftModel(
                            service,
                            featureSwitches = switches,
                            onSessionFailure = onSessionFailure,
                            scope = scope,
                        ),
                )
            }
        store.put("mail", cards)
        return checkNotNull(cards.mailDrafts)
    }
}
