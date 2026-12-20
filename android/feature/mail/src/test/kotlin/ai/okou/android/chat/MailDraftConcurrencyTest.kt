package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
    fun retryBackoffReleasesReadPermitsSoOtherDraftsProceedImmediately() =
        runMailDraftTest { store ->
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
                mailDraftService(
                    get = { id ->
                        if (id == healthyId) {
                            healthyDraft
                        } else {
                            throw ApiFailure.Http(503, null, null, 30)
                        }
                    },
                )
            val model = createModel(store, service)

            model.activate(failingIds)
            runCurrent()
            // All four failing drafts are now waiting on their 30s Retry-After backoff.
            model.activate(listOf(healthyId))
            runCurrent()

            assertEquals(healthyDraft, model.state.value[healthyId]?.draft)
        }

    @Test
    fun batchSwitchRetriesTransientFailureAndCoalescesResyncDuringRead() =
        runMailDraftTest { store ->
            val changes = MutableSharedFlow<ChatChanges>()
            val holdSecondRead = CompletableDeferred<Unit>()
            var switchReads = 0
            val model =
                createModel(
                    store,
                    mailDraftService(),
                    switches = {
                        switchReads++
                        when (switchReads) {
                            1 -> throw ApiFailure.Network(IOException("Transient offline"))
                            2 -> {
                                holdSecondRead.await()
                                emptySet()
                            }
                            else -> setOf("mailBatchSend", "mailBounceStatus")
                        }
                    },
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
        }

    @Test
    fun sendingOutcomeAndWriteSessionFailureDoNotTriggerImmediateReadback() =
        runMailDraftTest { store ->
            val reads = mutableListOf<String>()
            val sessionFailures = mutableListOf<ApiFailure>()
            val outlookDraft = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
            val gmailDraft = mailDraft("Gmail", MailDraftProvider.GMAIL)
            val drafts = mutableMapOf(firstMailId to outlookDraft, secondMailId to gmailDraft)
            val service =
                mailDraftService(
                    get = { id ->
                        reads += id
                        drafts.getValue(id)
                    },
                    send = { id ->
                        if (id == firstMailId) {
                            outlookDraft.copy(status = MailDraftStatus.SENDING).also {
                                drafts[id] = it
                            }
                        } else {
                            throw ApiFailure.Unauthenticated()
                        }
                    },
                )
            val model = createModel(store, service, onSessionFailure = { sessionFailures += it })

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
        }

    @Test
    fun partAndDownloadPartReportWorkspaceSessionFailures() = runMailDraftTest { store ->
        val temp = File.createTempFile("mail-part-session", ".part")
        try {
            val sessionFailures = mutableListOf<ApiFailure>()
            val service =
                mailDraftService(
                    part = { _, _, _ -> throw ApiFailure.Unauthenticated() },
                    downloadPart = { _, _, _, _ -> throw ApiFailure.Http(401, null, null, null) },
                )
            val model = createModel(store, service, onSessionFailure = { sessionFailures += it })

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
        }
    }

    @Test
    fun singleDraftWriteIsBlockedWhileBulkSendIsActiveAndDeactivationPreservesQueuedDiscards() =
        runMailDraftTest { store ->
            val first = mailDraft("First")
            val second = mailDraft("Second")
            val drafts = mutableMapOf(firstMailId to first, secondMailId to second)
            val singleSends = mutableListOf<String>()
            val deletes = mutableListOf<String>()
            val releaseSend = CompletableDeferred<Unit>()
            val releaseFirstDelete = CompletableDeferred<Unit>()
            val service =
                mailDraftService(
                    get = drafts::getValue,
                    getBatch = { mailBatch(drafts) },
                    send = { id ->
                        singleSends += id
                        drafts.getValue(id).copy(status = MailDraftStatus.SENT)
                    },
                    sendBatch = { ids ->
                        releaseSend.await()
                        MailDraftBatchSendResponse(
                            ids.map { id ->
                                MailDraftBatchSendResult(
                                    mailDraftId = id,
                                    outcome = MailDraftBatchSendOutcome.NOT_STARTED,
                                )
                            },
                        )
                    },
                    delete = { id ->
                        deletes += id
                        if (id == firstMailId) releaseFirstDelete.await()
                        drafts[id] =
                            drafts
                                .getValue(id)
                                .copy(status = MailDraftStatus.DELETED, detailAvailable = false)
                    },
                )
            val model = createModel(store, service)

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
        }

    @Test
    fun forbidden403EvictsSwitchesAndDraftCacheWithoutRequestingReadback() =
        runMailDraftTest { store ->
            var switchStatus403 = false
            val reads = mutableListOf<String>()
            val draft = mailDraft("Protected draft")
            val service =
                mailDraftService(
                    get = { id ->
                        reads += id
                        draft
                    },
                    send = { throw ApiFailure.Http(403, null, null, null) },
                )
            val model =
                createModel(
                    store,
                    service,
                    switches = {
                        if (switchStatus403) throw ApiFailure.Http(403, null, null, null)
                        setOf("mailBatchSend", "mailBounceStatus")
                    },
                )

            model.observeSwitches()
            model.activate(listOf(firstMailId))
            advanceUntilIdle()
            assertEquals(true, model.switches.value.batchEnabled)
            assertTrue(model.switches.value.bounceEnabled)
            assertEquals(draft, model.state.value[firstMailId]?.draft)

            switchStatus403 = true
            model.onChatChanges(ChatChanges(resync = true))
            advanceUntilIdle()
            assertNull(model.switches.value.batchEnabled)
            assertTrue(model.switches.value.failed)

            val check = model.confirmBatchSendEnabled()
            assertEquals(MailDraftModel.BatchSendSwitchCheck.Failed, check)
            assertNull(model.switches.value.batchEnabled)

            val readsBeforeSend = reads.size
            model.send(firstMailId, draft)
            advanceUntilIdle()
            // Preflight get + send 403: no follow-up readback, draft evicted, unavailable set.
            assertEquals(readsBeforeSend + 1, reads.size)
            assertNull(model.state.value[firstMailId]?.draft)
            assertTrue(model.state.value[firstMailId]?.unavailable == true)
        }

    private fun runMailDraftTest(block: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            block(store)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private fun mailDraftService(
        get: suspend (String) -> MailDraft = { error("Unexpected get") },
        getBatch: suspend (String) -> MailDraftBatch = { error("Unexpected batch") },
        send: suspend (String) -> MailDraft = { error("Unexpected send") },
        sendBatch: suspend (List<String>) -> MailDraftBatchSendResponse = {
            error("Unexpected batch send")
        },
        delete: suspend (String) -> Unit = { error("Unexpected delete") },
        part: suspend (String, String, Long) -> ByteArray = { _, _, _ -> error("Unexpected part") },
        downloadPart: suspend (String, String, File, Long) -> Unit = { _, _, _, _ ->
            error("Unexpected download")
        },
    ): MailDraftService =
        object : MailDraftService {
            override suspend fun get(id: String) = get(id)

            override suspend fun getBatch(id: String) = getBatch(id)

            override fun reviewBatch(id: String) = error("Unexpected batch review")

            override suspend fun send(id: String) = send(id)

            override suspend fun sendBatch(ids: List<String>) = sendBatch(ids)

            override suspend fun delete(id: String) = delete(id)

            override suspend fun part(id: String, partId: String, maxBytes: Long) =
                part(id, partId, maxBytes)

            override suspend fun downloadPart(
                id: String,
                partId: String,
                file: File,
                maxBytes: Long,
            ) = downloadPart(id, partId, file, maxBytes)
        }

    private fun createModel(
        store: ViewModelStore,
        service: MailDraftService,
        switches: suspend () -> Set<String> = { setOf("mailBatchSend") },
        onSessionFailure: (ApiFailure) -> Unit = { throw AssertionError(it) },
        changes: Flow<ChatChanges> = emptyFlow(),
    ): MailDraftModel {
        val featureSwitches = WorkspaceFeatureSwitches(switches).also { store.put("switches", it) }
        val owner =
            object : ViewModel() {
                val mailDrafts =
                    MailDraftModel(
                        service,
                        featureSwitches = featureSwitches,
                        onSessionFailure = onSessionFailure,
                        scope = viewModelScope,
                    )

                init {
                    viewModelScope.launch { changes.collect(mailDrafts::onChatChanges) }
                }
            }
        store.put("mail", owner)
        return owner.mailDrafts
    }
}
