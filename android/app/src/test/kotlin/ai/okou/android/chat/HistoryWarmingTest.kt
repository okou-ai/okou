@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.HistoryCatchUpRequest
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.auth.WorkspaceRealtime
import ai.okou.android.drainScopeJobs
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class HistoryWarmingTest {
    @get:Rule val temporary = TemporaryFolder()

    private val ReadyChatListModel.warmingRev: Long
        get() = model.warming.state.value.revision

    private fun ReadyChatListModel.openLease(workspaceId: String = api.identity.workspaceId) =
        cache.open(api.identity.copy(workspaceId = workspaceId)) { true }

    private fun ReadyChatListModel.reopenLease(): ChatCacheStore.Lease {
        owners.clear()
        return openLease()
    }

    private fun ReadyChatListModel.invalidate(threads: Set<String> = setOf(CHAT_IN_PROJECT)) {
        realtime.invalidate(ChatChanges(messageThreads = threads))
        advance(1_000)
    }

    private suspend fun ReadyChatListModel.warm(
        threads: Set<String> = setOf(CHAT_IN_PROJECT),
        phase: ChatReadPhase = ChatReadPhase.Ready,
    ) {
        val revision = warmingRev
        invalidate(threads)
        awaitWarming(revision, phase)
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

    private fun snapshotResponse(
        api: ChatListApiFixture,
        path: String,
        eventId: String,
        seq: Long,
    ) =
        jsonResponse(
            """{"url":"${api.server.url(path)}","expiresInSeconds":60,"lastEventId":"$eventId","lastSeqId":$seq}""",
        )

    private suspend fun ReadyChatListModel.refreshSelectedHistory() {
        val before = history.uiState.value.confirmation
        history.refresh()
        history.uiState.first { it.phase == HistoryPhase.Ready && it.confirmation != before }
    }

    private fun withModel(
        prepare: (ChatListApiFixture) -> Unit = {},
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
        historyEventWire(seqId(seq), seq, CHAT_IN_PROJECT, payload = """{"content":"$text"}""")

    private fun batch(seq: Long, text: String = "Warmed $seq") =
        jsonResponse(
            """{"events":{"$CHAT_IN_PROJECT":[${event(seq, text)}]},"notFoundThreads":[]}""",
        )

    private fun notFoundBatch(threads: Collection<String> = listOf(CHAT_IN_PROJECT)) =
        jsonResponse(
            """{"events":{},"notFoundThreads":[${threads.joinToString(",") { "\"$it\"" }}]}""",
        )

    private fun emptyRows(id: String, seq: Long) =
        jsonResponse(
            """{"rows":[],"cursor":{"lastEventId":"$id","lastSeqId":$seq},"hasMore":false}""",
        )

    private fun statusResponse(code: Int) = MockResponse().setResponseCode(code).setBody("{}")

    private suspend fun ChatCacheStore.Lease.historySeq(id: String) =
        loadHistory(id)?.checkpoint?.cursor?.seqId

    private val recoveringThreads = listOf(CHAT_IN_PROJECT, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")

    private fun recoveryCohort(api: ChatListApiFixture, threads: List<String> = recoveringThreads) {
        api.historyThreadIds = api.historyThreadIds + threads
        api.indicators = {
            jsonResponse(
                """{"threads":{${threads.joinToString(",") { "\"$it\":\"active\"" }}},"unreadAt":{}}""",
            )
        }
    }

    @Test
    fun snapshotRecoveryQueuesExtraWorkWithoutBlockingTheSelectedConversation() {
        val threads = recoveringThreads + "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val started = Channel<String>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        withModel(
            prepare = { recoveryCohort(it, threads) },
            warmingService = { upstream ->
                object : ChatHistoryWarmingService by upstream {
                    override suspend fun historySnapshot(threadId: String): HistorySnapshot {
                        if (threadId in threads) {
                            started.send(threadId)
                            release.await()
                        }
                        return upstream.historySnapshot(threadId)
                    }
                }
            },
        ) {
            recoverSnapshots(55, threads)
            val revision = warmingRev
            realtime.invalidate(ChatChanges(messageThreads = threads.toSet()))
            scope.advanceTimeBy(1_000)
            val running = setOf(started.receive(), started.receive())
            runCurrent()
            assertTrue(started.tryReceive().isFailure)
            refreshSelectedHistory()
            assertTrue(started.tryReceive().isFailure)
            release.complete(Unit)
            assertEquals(threads.toSet() - running, setOf(started.receive()))
            awaitWarming(revision)
            val lease = reopenLease()
            for (threadId in threads) assertEquals(55L, lease.historySeq(threadId))
        }
    }

    @Test
    fun snapshotRecoveriesStartTogetherAndRetainSuccessfulSiblingsAfterAFailure() =
        withModel(prepare = { recoveryCohort(it) }, expectFailure = true) {
            withGate(recoveringThreads.size) { gate ->
                recoverSnapshots(55) { null.also { gate.hold() } }
                val revision = warmingRev
                invalidate(recoveringThreads.toSet())
                gate.awaitEntered()
                refreshSelectedHistory()
                gate.open()
                awaitWarming(revision)
                recoverSnapshots(66) { id ->
                    if (id == recoveringThreads.first()) MockResponse().setResponseCode(503)
                    else null
                }
                warm(recoveringThreads.toSet(), ChatReadPhase.Failed)
                assertEquals(503, (errors.single() as ApiFailure.Http).status)
                assertEquals(HistoryPhase.Ready, history.uiState.value.phase)
                val lease = reopenLease()
                assertNull(history.uiState.value.transcript)
                assertEquals(55L, lease.historySeq(recoveringThreads[0]))
                assertEquals(66L, lease.historySeq(recoveringThreads[1]))
                assertEquals(0, api.readRequests.get())
            }
        }

    @Test
    fun stopAndAuthorizationRetirementCancelEverySnapshotRecoveryBeforePublication() =
        withModel(prepare = { recoveryCohort(it) }) {
            for (retireAuthorization in listOf(false, true)) {
                withGate(recoveringThreads.size) { gate ->
                    recoverSnapshots(55) { null.also { gate.hold() } }
                    val revision = warmingRev
                    invalidate(recoveringThreads.toSet())
                    gate.awaitEntered()
                    updates.foreground(false)
                    assertEquals(ChatReadPhase.Idle, model.warming.state.value.phase)
                    if (retireAuthorization) {
                        allowed.set(false)
                        owners.clear()
                    } else {
                        api.historyCatchUp = { request ->
                            assertEquals(recoveringThreads.associateWith { 37L }, cursors(request))
                            jsonResponse(
                                """{"events":{${recoveringThreads.joinToString(",") { "\"$it\":[]" }}},"notFoundThreads":[]}""",
                            )
                        }
                        updates.foreground(true)
                        runCurrent()
                    }
                    gate.open()
                    gate.awaitAnswered()
                    if (!retireAuthorization) awaitWarming(revision)
                }
            }
            val lease = openLease()
            for (id in recoveringThreads) assertEquals(37L, lease.historySeq(id))
            val other = openLease("other-workspace")
            for (id in recoveringThreads) assertNull(other.loadHistory(id))
        }

    @Test
    fun batchUsesCachedCursorsAndLargeConfirmedRowsSurviveDiskReopenWithoutMarkingRead() =
        withModel {
            val text = "界".repeat(800_000)
            api.historyCatchUp = { request ->
                assertEquals(mapOf(CHAT_IN_PROJECT to 37L), cursors(request))
                assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
                batch(41, text)
            }
            val selected = history.uiState.value.confirmation
            warm()
            assertEquals(selected, history.uiState.value.confirmation)
            assertEquals(ChatReadPhase.Ready, model.uiState.value.listPhase)
            assertEquals(0, api.readRequests.get())
            val thread = thread(CHAT_IN_PROJECT)
            owners.clear()
            cache.close()
            val dispatcher = StandardTestDispatcher(scope.testScheduler)
            val reopened =
                ChatCacheStore(ApplicationProvider.getApplicationContext(), directory, dispatcher)
            try {
                val freshHistory =
                    ConversationHistoryModel(
                        api.service,
                        reopened.open(api.identity) { true },
                        scope.backgroundScope,
                        { true },
                        {},
                        {},
                        dispatcher,
                    )
                try {
                    api.historyRows = { MockResponse().setResponseCode(503) }
                    freshHistory.open(thread)
                    val shown =
                        freshHistory.uiState.first {
                            it.phase == HistoryPhase.Failed && it.source == ChatListSource.Cache
                        }
                    assertTrue(
                        shown.transcript!!.messages.any { row ->
                            row.blocks.any { it.text == text }
                        },
                    )
                    assertEquals(0, api.readRequests.get())
                } finally {
                    freshHistory.close()
                }
            } finally {
                withContext(NonCancellable) { reopened.close() }
            }
        }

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
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val foreground = CompletableDeferred<Unit>()
        val pushBatchReady = CompletableDeferred<Unit>()
        val pushStarted = CompletableDeferred<Unit>()
        val releasePush = CompletableDeferred<Unit>()
        suspend fun holdPush() {
            pushStarted.complete(Unit)
            releasePush.await()
        }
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
                        if (started.isCompleted && newer == PushResult.EmptyTail) {
                            holdPush()
                            return HistoryBatch(mapOf(CHAT_IN_PROJECT to emptyList()), emptyList())
                        }
                        val batch = upstream.historyCatchUp(cursors)
                        if (
                            newer == PushResult.Rebuild &&
                                CHAT_IN_PROJECT in batch.notFoundThreads &&
                                pushBatchReady.complete(Unit)
                        )
                            started.await()
                        return batch
                    }

                    override suspend fun historySnapshot(threadId: String): HistorySnapshot {
                        if (threadId != CHAT_IN_PROJECT) return upstream.historySnapshot(threadId)
                        if (started.isCompleted && newer == PushResult.Rebuild) {
                            holdPush()
                            return upstream.historySnapshot(threadId)
                        }
                        started.complete(Unit)
                        release.await()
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
                        .async { model.warming.warmThread(CHAT_IN_PROJECT) }
                        .also { pushBatchReady.await() }
                else null
            val revision = warmingRev
            realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
            scope.advanceTimeBy(1_000)
            try {
                started.await()
                val push =
                    if (newer == PushResult.EmptyTail)
                        scope.async { model.warming.warmThread(CHAT_IN_PROJECT) }
                    else rebuilding
                if (push != null) pushStarted.await()
                history.open(thread(CHAT_IN_PROJECT))
                val cached = history.uiState.first { it.transcript != null }
                releasePush.complete(Unit)
                push?.await()
                release.complete(Unit)
                model.warming.state.first { it.revision > revision }
                if (push == null) {
                    assertEquals(HistoryPhase.Missing, history.uiState.value.phase)
                    assertNull(history.uiState.value.transcript)
                } else {
                    assertSame(cached.transcript, history.uiState.value.transcript)
                    assertEquals(37L, reopenLease().historySeq(CHAT_IN_PROJECT))
                }
            } finally {
                releasePush.complete(Unit)
                release.complete(Unit)
                foreground.complete(Unit)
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
            val revision = warmingRev
            invalidate()
            gate.awaitEntered()
            api.historyRows = { request ->
                if (request.requestUrl!!.pathSegments[2] == CHAT_IN_PROJECT) {
                    val fresh = request.requestUrl!!.queryParameter("sinceSeqId")!!.toLong() < 52
                    jsonResponse(
                        """{"rows":[${if (fresh) event(52, "Foreground 52") else ""}],"cursor":{"lastEventId":"${seqId(52)}","lastSeqId":52},"hasMore":false}""",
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
            assertTrue(
                projectHistory(saved.checkpoint).messages.any { row ->
                    row.blocks.any { it.text == "Foreground 52" }
                },
            )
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
        assertTrue(
            workspaceCache.saveReadingAnchor(
                CHAT_IN_PROJECT,
                ConversationAnchor(CHAT_IN_PROJECT, 12f),
            ),
        )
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
            val revision = warmingRev
            model.warming.invalidate()
            try {
                batchReady.await()
                model.warming.warmThread(CHAT_IN_PROJECT)
                assertWarmedAndAnchorSaved()
            } finally {
                release.complete(Unit)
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
            val push = scope.async { model.warming.warmThread(CHAT_IN_PROJECT) }
            try {
                pageReady.await()
                warm()
                assertWarmedAndAnchorSaved()
            } finally {
                release.complete(Unit)
            }
            push.await()
        }
    }

    @Test
    fun missingBatchCursorRebuildsFromSnapshotAndMissingThreadClearsOnlyItsCache() = withModel {
        var expectedCursor = 37L
        api.historyCatchUp = { request ->
            assertEquals(mapOf(CHAT_IN_PROJECT to expectedCursor), cursors(request))
            notFoundBatch()
        }
        api.historySnapshot = { snapshotResponse(api, "/history-archive", seqId(55), 55) }
        api.historyArchive = { MockResponse().setBody(event(55) + "\n") }
        api.historyRows = { emptyRows(seqId(55), 55) }
        warm()
        expectedCursor = 55L
        api.historySnapshot = {
            jsonResponse(
                    """{"error":{"code":"CHAT_THREAD_NOT_FOUND","message":"Missing thread"}}""",
                )
                .setResponseCode(404)
        }
        warm()
        assertEquals(HistoryPhase.Ready, history.uiState.value.phase)
        val lease = reopenLease()
        assertNull(lease.loadHistory(CHAT_IN_PROJECT))
        assertEquals(37L, lease.historySeq(CHAT_PERSONAL))
        assertEquals(0, api.readRequests.get())
    }

    @Test
    fun malformedBatchPartitionFailsWithoutPublishingRowsAndCanRecoverOnLaterDemand() =
        withModel(expectFailure = true) {
            api.historyCatchUp = {
                jsonResponse(
                    """{"events":{"$CHAT_IN_PROJECT":[${event(41)}]},"notFoundThreads":["$CHAT_IN_PROJECT"]}""",
                )
            }
            warm(phase = ChatReadPhase.Failed)
            assertTrue(errors.single() is ApiFailure.IncompatibleResponse)
            assertEquals(HistoryPhase.Ready, history.uiState.value.phase)
            api.historyCatchUp = { request ->
                assertEquals(mapOf(CHAT_IN_PROJECT to 37L), cursors(request))
                batch(43)
            }
            warm()
            assertNull(model.warming.state.value.failure)
        }

    @Test
    fun stopRestartAndAuthorizationRetirementCancelHeldWarmingWithoutPublishing() = withModel {
        withGate { firstGate ->
            withGate { retiredGate ->
                val calls = AtomicInteger()
                api.historyCatchUp = {
                    when (calls.incrementAndGet()) {
                        1 -> {
                            firstGate.hold()
                            batch(41)
                        }
                        2 -> batch(61)
                        else -> {
                            retiredGate.hold()
                            batch(71)
                        }
                    }
                }
                val revision = warmingRev
                invalidate()
                firstGate.awaitEntered()
                history.refresh()
                history.uiState.first { it.phase == HistoryPhase.Ready }
                updates.foreground(false)
                updates.foreground(true)
                runCurrent()
                awaitWarming(revision)
                firstGate.open()
                firstGate.awaitAnswered()
                updates.foreground(false)
                allowed.set(false)
                updates.foreground(true)
                runCurrent()
                assertEquals(2, calls.get())

                updates.foreground(false)
                allowed.set(true)
                updates.foreground(true)
                invalidate()
                retiredGate.awaitEntered()
                allowed.set(false)
                owners.clear()
                runCurrent()
                retiredGate.open()
                retiredGate.awaitAnswered()
                assertEquals(3, calls.get())
                assertTrue(errors.isEmpty())
                assertEquals(61L, openLease().historySeq(CHAT_IN_PROJECT))
                assertNull(openLease("other-workspace").loadHistory(CHAT_IN_PROJECT))
            }
        }
    }

    @Test
    fun warmingCohortMatchesWebButDoesNotLimitReadingAnOlderConversation() {
        val recent = (1L..102L).map(::seqId)
        val hidden = "ffffffff-ffff-4fff-8fff-ffffffffffff"
        var requested: Set<String> = emptySet()
        withModel(
            prepare = { api ->
                val ids = recent + listOf(hidden, CHAT_PERSONAL, CHAT_IN_PROJECT)
                api.historyThreadIds = ids.toSet()
                api.snapshot = {
                    jsonResponse(
                        """{"url":"${api.server.url("/archive")}","expiresInSeconds":60,"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                    )
                }
                api.archive = {
                    jsonResponse(
                        """{"chatThreads":[${ids.joinToString(",") { id -> """{"id":"$id","title":"History","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"hidden":${id == hidden},"renamedAt":null}""" }}]}""",
                    )
                }
                api.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
                api.indicators = {
                    jsonResponse(
                        """{"threads":{"$CHAT_PERSONAL":"active","$CHAT_IN_PROJECT":"active"},"unreadAt":{}}""",
                    )
                }
                val original = api.historyCatchUp
                api.historyCatchUp = { request ->
                    requested = cursors(request).keys
                    original(request)
                }
            },
        ) {
            assertEquals(recent.sortedDescending().take(100).toSet() + CHAT_IN_PROJECT, requested)
            val opened = openAndAwait(recent.first())
            assertEquals(37L, opened.confirmation!!.cursor.seqId)
            assertTrue(opened.transcript!!.messages.isNotEmpty())
        }
    }

    @Test
    fun burstsShareOneDeadlineAndDemandDuringAHeldBatchGetsOneTrailingCatchUp() = withModel {
        val calls = AtomicInteger()
        api.historyCatchUp = {
            calls.incrementAndGet()
            batch(41)
        }
        var revision = warmingRev
        repeat(20) {
            realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
            runCurrent()
        }
        advance(999)
        assertEquals(0, calls.get())
        advance(1)
        awaitWarming(revision)
        assertEquals(1, calls.get())
        revision = warmingRev
        withGate { gate ->
            api.historyCatchUp = { request ->
                if (calls.incrementAndGet() == 2) {
                    gate.hold()
                    batch(52)
                } else {
                    assertEquals(mapOf(CHAT_IN_PROJECT to 52L), cursors(request))
                    batch(63)
                }
            }
            invalidate()
            gate.awaitEntered()
            repeat(50) { realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT))) }
            runCurrent()
            gate.open()
            awaitWarming(revision)
            revision = warmingRev
            assertEquals(2, calls.get())
            advance(999)
            assertEquals(2, calls.get())
            advance(1)
            awaitWarming(revision)
            assertEquals(3, calls.get())
        }
    }

    @Test
    fun rebuiltSnapshotPublicationChecksTheBaselineAndTheCurrentSelection() = withModel {
        val lease = reopenLease()
        val original = lease.loadHistory(CHAT_IN_PROJECT)!!.checkpoint
        fun checkpoint(seq: Long) =
            original.copy(
                rows = original.rows + HistoryEvent.decode(event(seq)),
                cursor = HistoryCursor(seqId(seq), seq),
                replaced = true,
            )
        val stale = lease.warmBaselineFor(CHAT_IN_PROJECT)
        lease.saveHistory(checkpoint(52), 10)
        lease.saveWarmedHistory(checkpoint(41), 20, stale) { null }
        assertEquals(52L, lease.historySeq(CHAT_IN_PROJECT))
        val expected = lease.warmBaselineFor(CHAT_IN_PROJECT)
        lease.saveWarmedHistory(checkpoint(61), 30, expected) { CHAT_IN_PROJECT }
        assertEquals(52L, lease.historySeq(CHAT_IN_PROJECT))
        lease.saveWarmedHistory(checkpoint(61), 40, expected) { null }
        assertEquals(61L, lease.historySeq(CHAT_IN_PROJECT))
    }

    @Test
    fun reopeningAfterAccessReturnsShowsWarmedHistoryEvenIfRefreshFails() = withModel {
        updates.foreground(false)
        runCurrent()
        val project = thread(CHAT_IN_PROJECT)
        val rows = api.historyRows
        workspaceCache.saveReadingAnchor(project.id, ConversationAnchor(CHAT_EVENT, 18f))
        api.historyRows = { statusResponse(403) }
        openAndAwait(project.id, HistoryPhase.Missing)
        api.historyRows = rows
        openAndAwait(CHAT_PERSONAL)
        runCurrent()
        assertNull(workspaceCache.loadHistory(project.id))
        assertNull(workspaceCache.loadReadingAnchor(project.id))
        api.historyCatchUp = { request ->
            assertEquals(mapOf(project.id to 0L), cursors(request))
            batch(55, "Restored reply")
        }
        model.warming.warmThread(project.id)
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

    @Test
    fun warmThreadCatchesUpBackgroundThreadSkipsSelectedAndEvictsMissingSnapshot() = withModel {
        updates.foreground(false)
        runCurrent()
        var catchUpCalls = 0
        api.historyCatchUp = { request ->
            catchUpCalls++
            assertEquals(mapOf(CHAT_IN_PROJECT to 37L), cursors(request))
            batch(48, "Push warmed")
        }
        // Selected thread (CHAT_PERSONAL) must be skipped without hitting historyCatchUp.
        model.warming.warmThread(CHAT_PERSONAL)
        assertEquals(0, catchUpCalls)
        // Non-selected thread catches up into Room cache even while foreground == false.
        model.warming.warmThread(CHAT_IN_PROJECT)
        assertEquals(1, catchUpCalls)
        // Next warmThread reads cursor 48L from Room; if catch-up reports notFoundThreads and
        // snapshot sync returns 404, stale warmed history is cleared cleanly.
        recoverSnapshots(seq = 55, threads = listOf(CHAT_IN_PROJECT)) { statusResponse(404) }
        var secondCursors: Map<String, Long>? = null
        val notFoundCatchUp = api.historyCatchUp
        api.historyCatchUp = { request ->
            secondCursors = cursors(request)
            notFoundCatchUp(request)
        }
        model.warming.warmThread(CHAT_IN_PROJECT)
        runCurrent()
        assertEquals(mapOf(CHAT_IN_PROJECT to 48L), secondCursors)
        assertNull(reopenLease().loadHistory(CHAT_IN_PROJECT))
    }
}

class HistoryCatchUpCodecTest {
    @Test
    fun canonicalTupleCodecRetainsArrayPositionsAndRejectsTruncatedOrExtendedArrays() {
        val wire = """[["$CHAT_IN_PROJECT",37]]"""
        assertEquals(
            wire,
            Json.encodeToString<HistoryCatchUpRequest>(Json.decodeFromString(wire)),
        )
        for (invalid in
            listOf("""[["$CHAT_IN_PROJECT"]]""", """[["$CHAT_IN_PROJECT",37,99]]""")) assertThrows(
            SerializationException::class.java,
        ) {
            val _ = Json.decodeFromString<HistoryCatchUpRequest>(invalid)
        }
    }
}

internal class TestGate(count: Int = 1) {
    private val remaining = AtomicInteger(count)
    private val entered = CountDownLatch(count)
    private val signal = CompletableDeferred<Unit>()
    private val release = CountDownLatch(1)
    private val answered = CountDownLatch(count)

    fun hold(timeoutSeconds: Long = 5) = hold(timeoutSeconds) {}

    fun <T> hold(timeoutSeconds: Long = 5, reply: () -> T): T {
        if (remaining.decrementAndGet() <= 0) signal.complete(Unit)
        entered.countDown()
        check(release.await(timeoutSeconds, TimeUnit.SECONDS))
        answered.countDown()
        return reply()
    }

    suspend fun awaitEntered() = signal.await()

    fun awaitEnteredBlocking(timeoutSeconds: Long = 5) =
        assertTrue(entered.await(timeoutSeconds, TimeUnit.SECONDS))

    fun open() = release.countDown()

    fun awaitAnswered(timeoutSeconds: Long = 5) =
        assertTrue(answered.await(timeoutSeconds, TimeUnit.SECONDS))
}

internal suspend fun withGate(
    count: Int = 1,
    onFinally: () -> Unit = {},
    block: suspend (TestGate) -> Unit,
) {
    val gate = TestGate(count)
    try {
        block(gate)
    } finally {
        try {
            onFinally()
        } finally {
            gate.open()
        }
    }
}

internal class ReadyChatListModel(
    val scope: TestScope,
    val api: ChatListApiFixture,
    val model: ChatListModel,
    val realtime: TestRealtimeService,
    val updates: ChatUpdatesModel,
    val owners: ViewModelStore,
    val cache: ChatCacheStore,
    val workspaceCache: ChatCacheStore.Lease,
    val directory: File,
    val errors: MutableList<Exception>,
    val allowed: AtomicBoolean,
) {
    val history: ConversationHistoryModel
        get() = model.history

    fun runCurrent() = scope.runCurrent()

    fun advance(ms: Long) {
        scope.advanceTimeBy(ms)
        scope.runCurrent()
    }

    fun thread(id: String) = model.uiState.value.threads.single { it.id == id }

    suspend fun openAndAwait(
        id: String,
        phase: HistoryPhase = HistoryPhase.Ready,
    ): ConversationUiState {
        history.open(thread(id))
        return history.uiState.first { it.phase == phase }
    }

    suspend fun awaitWarming(afterRevision: Long, phase: ChatReadPhase = ChatReadPhase.Ready) =
        model.warming.state.first { it.revision > afterRevision && it.phase == phase }
}

internal fun withReadyChatListModel(
    directory: File,
    prepare: (ChatListApiFixture) -> Unit = {},
    warmingService: (ChatHistoryWarmingService) -> ChatHistoryWarmingService = { it },
    historyService: (ConversationHistoryService) -> ConversationHistoryService = { it },
    onError: ((Exception) -> Unit)? = null,
    expectFailure: Boolean = false,
    refreshMetadata: Boolean = false,
    block: suspend ReadyChatListModel.() -> Unit,
) = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    val jobs = mutableListOf<Job>()
    try {
        val cache =
            ChatCacheStore(
                ApplicationProvider.getApplicationContext(),
                directory,
                dispatcher,
            )
        try {
            try {
                ChatListApiFixture().use { api ->
                    prepare(api)
                    val owners = ViewModelStore()
                    try {
                        val errors = mutableListOf<Exception>()
                        val allowed = AtomicBoolean(true)
                        val realtime = TestRealtimeService()
                        val onFailure: (Exception) -> Unit = onError ?: { errors += it }
                        val lease = owners.openChatCache(cache, api.identity, allowed::get)
                        val model =
                            ChatListModel(
                                    api.service,
                                    historyService = historyService(api.service),
                                    warmingService = warmingService(api.service),
                                    cache = lease,
                                    projectCache = lease,
                                    historyCache = lease,
                                    warmingCache = lease,
                                    api.identity,
                                    allowed::get,
                                    onFailure,
                                    dispatcher,
                                    { testScheduler.currentTime },
                                )
                                .also {
                                    owners.put("chats", it)
                                    jobs += it.viewModelScope.coroutineContext.job
                                }
                        val workspace = WorkspaceRealtime()
                        owners.put("realtime", workspace)
                        jobs += workspace.viewModelScope.coroutineContext.job
                        val updates =
                            workspace.attach(
                                realtime,
                                model,
                                allowed::get,
                                onFailure,
                                onDraftChanged = {},
                                onNotificationsMayBeRead = {},
                            )
                        suspend fun awaitListReady(projects: Boolean = false) =
                            model.uiState.first {
                                it.listPhase == ChatReadPhase.Ready &&
                                    it.indicatorsPhase == ChatReadPhase.Ready &&
                                    (!projects || it.projectsPhase == ChatReadPhase.Ready)
                            }
                        suspend fun awaitHistoryReady(detail: Boolean = false) =
                            model.history.uiState.first {
                                it.phase == HistoryPhase.Ready &&
                                    (!detail || it.detailPhase == ChatReadPhase.Ready)
                            }
                        fun openPersonal() =
                            model.history.open(
                                model.uiState.value.threads.single { it.id == CHAT_PERSONAL },
                            )
                        if (refreshMetadata) {
                            updates.foreground(true)
                            runCurrent()
                            awaitListReady()
                            model.refreshMetadata()
                            awaitListReady(projects = true)
                            openPersonal()
                            awaitHistoryReady(detail = true)
                            model.warming.state.first { it.phase == ChatReadPhase.Ready }
                            runCurrent()
                        } else {
                            model.refresh()
                            awaitListReady()
                            openPersonal()
                            awaitHistoryReady()
                            updates.foreground(true)
                            runCurrent()
                            model.warming.state.first { it.phase == ChatReadPhase.Ready }
                            awaitListReady()
                            awaitHistoryReady()
                            runCurrent()
                        }
                        ReadyChatListModel(
                                this,
                                api,
                                model,
                                realtime,
                                updates,
                                owners,
                                cache,
                                lease,
                                directory,
                                errors,
                                allowed,
                            )
                            .block()
                        if (!expectFailure && onError == null) {
                            assertTrue(errors.toString(), errors.isEmpty())
                        }
                    } finally {
                        owners.clear()
                    }
                }
            } finally {
                drainScopeJobs(jobs)
            }
        } finally {
            withContext(NonCancellable) { cache.close() }
        }
    } finally {
        Dispatchers.resetMain()
    }
}
