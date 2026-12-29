@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import androidx.lifecycle.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class HistoryWarmingTest : AppFilesFixture() {

    private val ReadyChatListModel.warmingRev: Long
        get() = warming.state.value.revision

    private fun ReadyChatListModel.openLease(workspaceId: String = api.identity.workspaceId) =
        cache.open(api.identity.copy(workspaceId = workspaceId)) { true }

    private fun ReadyChatListModel.reopenLease(): ChatCacheStore.Lease {
        owners.clear()
        return openLease()
    }

    private fun ReadyChatListModel.resumeWarming(): Long {
        val previousRevision = warmingRev
        warming.foreground(false)
        warming.foreground(true)
        runCurrent()
        return previousRevision
    }

    private suspend fun ReadyChatListModel.warm(phase: ChatReadPhase = ChatReadPhase.Ready) {
        awaitWarming(resumeWarming(), phase)
    }

    private fun ReadyChatListModel.recoverSnapshots(
        seq: Long,
        threads: List<String> = recoveringThreads,
        beforeSnapshot: (String) -> MockResponse? = { null },
    ) {
        api.historyCatchUp = { notFoundBatch(threads) }
        val rows = api.historyRows
        api.historyRows = { request ->
            val id = checkNotNull(request.requestUrl).pathSegments[2]
            if (id in threads) emptyRows(id, seq) else rows(request)
        }
        api.commandResponse = { request ->
            val path = checkNotNull(request.requestUrl).encodedPath
            val id = threads.firstOrNull { path.contains(it) }
            when {
                id == null -> null
                path.endsWith("/event-snapshot") ->
                    beforeSnapshot(id) ?: snapshotResponse(api, "/recovery-archive/$id", id, seq)
                path.startsWith("/recovery-archive/") ->
                    MockResponse().setBody(historyEventWire(id, seq, id) + "\n")
                else -> null
            }
        }
    }

    private fun snapshotResponse(api: ChatApi, path: String, eventId: String, seq: Long) =
        """{"url":"${api.server.url(path)}","expiresInSeconds":60,"lastEventId":"$eventId","lastSeqId":$seq}"""
            .toJsonResponse()

    private fun withModel(
        prepare: (ChatApi) -> Unit = {},
        expectFailure: Boolean = false,
        warmingService: (ChatHistoryWarmingService) -> ChatHistoryWarmingService = { it },
        historyService: (ConversationHistoryService) -> ConversationHistoryService = { it },
        block: suspend ReadyChatListModel.() -> Unit,
    ) =
        withReadyChatListModel(
            temporary.newFolder(),
            prepare = prepare,
            warmingService = warmingService,
            historyService = historyService,
            expectFailure = expectFailure,
            block = block,
        )

    private fun cursors(request: RecordedRequest): Map<String, Long> =
        Json.parseToJsonElement(request.body.clone().readUtf8()).jsonArray.associate {
            it.jsonArray[0].jsonPrimitive.content to it.jsonArray[1].jsonPrimitive.long
        }

    private fun seqId(seq: Long) = "aaaaaaaa-aaaa-4aaa-8aaa-${seq.toString().padStart(12, '0')}"

    private fun event(seq: Long, text: String = "Warmed $seq") =
        replyEventWire(seqId(seq), seq, text, thread = CHAT_IN_PROJECT)

    private fun batch(seq: Long, text: String = "Warmed $seq") =
        """{"events":{"$CHAT_IN_PROJECT":[${event(seq, text)}]},"notFoundThreads":[]}"""
            .toJsonResponse()

    private fun notFoundBatch(threads: Collection<String> = listOf(CHAT_IN_PROJECT)) =
        """{"events":{},"notFoundThreads":[${threads.joinToString(",") { "\"$it\"" }}]}"""
            .toJsonResponse()

    private fun emptyRows(id: String, seq: Long) = historyRowsResponse("", id, seq)

    private fun statusResponse(code: Int) = MockResponse().setResponseCode(code).setBody("{}")

    private suspend fun ChatCacheStore.Lease.historySeq(id: String) =
        loadHistory(id)?.checkpoint?.cursor?.seqId

    private val recoveringThreads = listOf(CHAT_IN_PROJECT, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")

    @Test
    fun selectionDuringWarmDenialRespectsNewerPushConfirmation() {
        for (newer in PushResult.entries) checkSelectionDuringDenial(newer)
    }

    private enum class PushResult {
        None,
        EmptyTail,
        Rebuild,
    }

    private fun checkSelectionDuringDenial(newer: PushResult) {
        val requestGate = SuspendGate()
        val foreground = CompletableDeferred<Unit>()
        val pushBatchReady = CompletableDeferred<Unit>()
        val pushGate = SuspendGate()
        suspend fun holdPush(): Unit = pushGate.hold()
        withModel(
            historyService = { upstream ->
                object : ConversationHistoryService by upstream {
                    override suspend fun historyRows(
                        threadId: String,
                        cursor: HistoryCursor,
                    ): HistoryPage {
                        // Keep the selected read pending through both warming responses.
                        if (threadId == CHAT_IN_PROJECT) foreground.await()
                        return upstream.historyRows(threadId, cursor)
                    }
                }
            },
            warmingService = { upstream ->
                object : ChatHistoryWarmingService by upstream {
                    override suspend fun historyCatchUp(
                        cursors: Map<String, HistoryCursor>,
                    ): HistoryBatch {
                        if (requestGate.started.isCompleted && newer == PushResult.EmptyTail) {
                            holdPush()
                            return HistoryBatch(mapOf(CHAT_IN_PROJECT to emptyList()), emptyList())
                        }
                        val batch = upstream.historyCatchUp(cursors)
                        if (
                            newer == PushResult.Rebuild &&
                                CHAT_IN_PROJECT in batch.notFoundThreads &&
                                pushBatchReady.complete(Unit)
                        )
                            requestGate.started.await()
                        return batch
                    }

                    override suspend fun historySnapshot(threadId: String): HistorySnapshot {
                        if (threadId != CHAT_IN_PROJECT) return upstream.historySnapshot(threadId)
                        if (requestGate.started.isCompleted && newer == PushResult.Rebuild) {
                            holdPush()
                            return upstream.historySnapshot(threadId)
                        }
                        requestGate.hold()
                        throw ApiFailure.Http(403, null, null, null)
                    }

                    override suspend fun historyRows(
                        threadId: String,
                        cursor: HistoryCursor,
                    ): HistoryPage {
                        if (threadId == CHAT_IN_PROJECT && cursor == HistoryCursor())
                            return HistoryPage(emptyList(), cursor, false)
                        return upstream.historyRows(threadId, cursor)
                    }
                }
            },
        ) {
            api.historyCatchUp = { notFoundBatch() }
            // The push batch starts first but its snapshot starts after the denied request.
            val rebuilding =
                if (newer == PushResult.Rebuild)
                    scope
                        .async { warming.warmThread(CHAT_IN_PROJECT) }
                        .also { pushBatchReady.await() }
                else null
            val revision = resumeWarming()
            completeOnExit(pushGate.release, requestGate.release, foreground) {
                requestGate.started.await()
                val push =
                    if (newer == PushResult.EmptyTail)
                        scope.async { warming.warmThread(CHAT_IN_PROJECT) }
                    else rebuilding
                if (push != null) pushGate.started.await()
                history.open(thread(CHAT_IN_PROJECT))
                val cached = history.uiState.first { it.transcript != null }
                pushGate.release.complete(Unit)
                push?.await()
                requestGate.release.complete(Unit)
                warming.state.first { it.revision > revision }
                if (push == null) {
                    assertEquals(HistoryPhase.Missing, history.uiState.value.phase)
                    assertNull(history.uiState.value.transcript)
                } else {
                    assertSame(cached.transcript, history.uiState.value.transcript)
                    assertEquals(37L, reopenLease().historySeq(CHAT_IN_PROJECT))
                }
            }
        }
    }

    @Test
    fun staleWarmResponseAndDenialPreserveNewerForegroundHistoryAndPosition() {
        for (denied in listOf(false, true)) checkStaleWarmResponse(denied)
    }

    private fun checkStaleWarmResponse(denied: Boolean) = withModel {
        withGate { gate ->
            fun holdResponse(): MockResponse {
                gate.hold(timeoutSeconds = 5)
                return if (denied) statusResponse(403) else batch(41)
            }
            if (denied) {
                api.historyCatchUp = { notFoundBatch() }
                api.historySnapshot = ::holdResponse
            } else api.historyCatchUp = { holdResponse() }
            val revision = resumeWarming()
            gate.awaitEntered()
            api.historyRows = { request ->
                if (request.requestUrl!!.pathSegments[2] == CHAT_IN_PROJECT) {
                    val fresh = request.requestUrl!!.queryParameter("sinceSeqId")!!.toLong() < 52
                    historyRowsResponse(
                        if (fresh) event(52, "Foreground 52") else "",
                        seqId(52),
                        52,
                    )
                } else emptyRows("88888888-8888-4888-8888-888888888888", 37)
            }
            history.open(thread(CHAT_IN_PROJECT))
            history.uiState.first {
                it.phase == HistoryPhase.Ready && it.confirmation?.cursor?.seqId == 52L
            }
            val anchor = ConversationAnchor(seqId(52), 18f)
            history.rememberReadingAnchor(CHAT_IN_PROJECT, anchor)
            // A different selection removes the selected-thread exclusion: the cursor guard
            // itself must still protect the newer persisted history.
            openAndAwait(CHAT_PERSONAL)
            gate.open()
            awaitWarming(revision)
            assertEquals(anchor, history.restoreReadingAnchor(CHAT_IN_PROJECT))
            val lease = reopenLease()
            assertEquals(anchor, lease.loadReadingAnchor(CHAT_IN_PROJECT))
            val saved = checkNotNull(lease.loadHistory(CHAT_IN_PROJECT))
            assertEquals(52L, saved.checkpoint.cursor.seqId)
            val hasMessage =
                projectHistory(saved.checkpoint).messages.any { row ->
                    row.blocks.any { it.text == "Foreground 52" }
                }
            assertTrue(hasMessage)
        }
    }

    private fun verifyOverlappingDenial(
        intercept:
            (
                ChatHistoryWarmingService,
                CompletableDeferred<Unit>,
                CompletableDeferred<Unit>,
            ) -> ChatHistoryWarmingService,
        runDuringHold:
            suspend ReadyChatListModel.(
                CompletableDeferred<Unit>,
                CompletableDeferred<Unit>,
            ) -> Unit,
    ) {
        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withModel(warmingService = { intercept(it, paused, release) }) {
            runDuringHold(paused, release)
            owners.clear()
            cache.close()
            val reopened = openLease()
            assertNull(reopened.loadHistory(CHAT_IN_PROJECT))
            assertNull(reopened.loadReadingAnchor(CHAT_IN_PROJECT))
        }
    }

    private suspend fun ReadyChatListModel.assertWarmedAndAnchorSaved() {
        assertEquals(55L, workspaceCache.historySeq(CHAT_IN_PROJECT))
        val anchor = ConversationAnchor(CHAT_IN_PROJECT, 12f)
        assertTrue(workspaceCache.saveReadingAnchor(CHAT_IN_PROJECT, anchor))
    }

    @Test
    fun overlappingSnapshotOrTailDenialClearsNewlySavedHistory() {
        verifyOverlappingDenial(
            intercept = { upstream, batchReady, release ->
                object : ChatHistoryWarmingService by upstream {
                    override suspend fun historyCatchUp(cursors: Map<String, HistoryCursor>) =
                        upstream.historyCatchUp(cursors).also { batch ->
                            if (
                                CHAT_IN_PROJECT in batch.notFoundThreads &&
                                    batchReady.complete(Unit)
                            )
                                release.await()
                        }
                }
            },
        ) { batchReady, release ->
            recoverSnapshots(55, listOf(CHAT_IN_PROJECT)) {
                if (release.isCompleted) statusResponse(403) else null
            }
            val revision = resumeWarming()
            completeOnExit(release) {
                batchReady.await()
                warming.warmThread(CHAT_IN_PROJECT)
                assertWarmedAndAnchorSaved()
            }
            awaitWarming(revision)
        }
        verifyOverlappingDenial(
            intercept = { upstream, pageReady, release ->
                object : ChatHistoryWarmingService by upstream {
                    override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                        upstream.historyRows(threadId, cursor).also {
                            if (
                                threadId == CHAT_IN_PROJECT &&
                                    cursor.seqId == 55L &&
                                    pageReady.complete(Unit)
                            )
                                release.await()
                        }
                }
            },
        ) { pageReady, release ->
            recoverSnapshots(55, listOf(CHAT_IN_PROJECT))
            val rows = api.historyRows
            api.historyRows = { request ->
                if (release.isCompleted && request.requestUrl!!.pathSegments[2] == CHAT_IN_PROJECT)
                    statusResponse(404)
                else rows(request)
            }
            val push = scope.async { warming.warmThread(CHAT_IN_PROJECT) }
            completeOnExit(release) {
                pageReady.await()
                warm()
                assertWarmedAndAnchorSaved()
            }
            push.await()
        }
    }

    @Test
    fun malformedBatchPartitionFailsWithoutPublishingRowsAndCanRecoverOnLaterDemand() =
        withModel(expectFailure = true) {
            api.historyCatchUp = {
                """{"events":{"$CHAT_IN_PROJECT":[${event(41)}]},"notFoundThreads":["$CHAT_IN_PROJECT"]}"""
                    .toJsonResponse()
            }
            warm(phase = ChatReadPhase.Failed)
            assertTrue(errors.single() is ApiFailure.IncompatibleResponse)
            assertEquals(HistoryPhase.Ready, history.uiState.value.phase)
            api.historyCatchUp = { request ->
                assertEquals(mapOf(CHAT_IN_PROJECT to 37L), cursors(request))
                batch(43)
            }
            warm()
            assertNull(warming.state.value.failure)
        }

    @Test
    fun reopeningAfterAccessReturnsShowsWarmedHistoryEvenIfRefreshFails() = withModel {
        runStep { updates.foreground(false) }
        val project = thread(CHAT_IN_PROJECT)
        val rows = api.historyRows
        workspaceCache.saveReadingAnchor(project.id, ConversationAnchor(CHAT_EVENT, 18f))
        api.historyRows = { statusResponse(403) }
        openAndAwait(project.id, HistoryPhase.Missing)
        api.historyRows = rows
        runStep { openAndAwait(CHAT_PERSONAL) }
        assertNull(workspaceCache.loadHistory(project.id))
        assertNull(workspaceCache.loadReadingAnchor(project.id))
        api.historyCatchUp = { request ->
            assertEquals(mapOf(project.id to 0L), cursors(request))
            batch(55, "Restored reply")
        }
        warming.warmThread(project.id)
        assertEquals(55L, workspaceCache.historySeq(project.id))
        val requested = CompletableDeferred<Pair<Long, ConversationUiState>>()
        api.historyRows = { request ->
            val since = request.requestUrl!!.queryParameter("sinceSeqId")!!.toLong()
            requested.complete(since to history.uiState.value)
            MockResponse().setResponseCode(503)
        }
        history.open(project)
        val (cursor, cached) = requested.await()
        assertEquals(ChatListSource.Cache, cached.source)
        assertEquals(HistoryPhase.Loading, cached.phase)
        assertEquals(55L, cursor)
        assertEquals("Restored reply", cached.transcript!!.messages.single().blocks.single().text)
        val failed = history.uiState.first { it.phase == HistoryPhase.Failed }
        assertEquals(cached.transcript, failed.transcript)
        assertNull(history.restoreReadingAnchor(project.id))
        assertEquals(0, api.readRequests.get())
    }
}

class HistoryCatchUpCodecTest {
    @Test
    fun canonicalTupleCodecRetainsArrayPositionsAndRejectsTruncatedOrExtendedArrays() {
        val wire = """[["$CHAT_IN_PROJECT",37]]"""
        assertEquals(wire, Json.encodeToString<HistoryCatchUpRequest>(Json.decodeFromString(wire)))
        for (invalid in
            listOf("""[["$CHAT_IN_PROJECT"]]""", """[["$CHAT_IN_PROJECT",37,99]]""")) assertThrows(
            SerializationException::class.java,
        ) {
            val _ = Json.decodeFromString<HistoryCatchUpRequest>(invalid)
        }
    }
}
