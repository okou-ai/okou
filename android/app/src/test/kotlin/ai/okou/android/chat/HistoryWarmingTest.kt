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
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class HistoryWarmingTest {
    @get:Rule val temporary = TemporaryFolder()

    private data class Ready(
        val api: ChatListApiFixture,
        val model: ChatListModel,
        val realtime: TestRealtimeService,
        val store: ViewModelStore,
        val cache: ChatCacheStore,
        val directory: File,
        val errors: MutableList<Exception>,
        val allowed: AtomicBoolean,
    )

    private suspend fun TestScope.withModel(
        prepare: (ChatListApiFixture) -> Unit = {},
        expectFailure: Boolean = false,
        service: (ChatListApiFixture) -> ChatListService = { it.service },
        block: suspend TestScope.(Ready) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val directory = temporary.newFolder()
        val cache =
            ChatCacheStore(ApplicationProvider.getApplicationContext(), directory, dispatcher)
        val errors = mutableListOf<Exception>()
        val allowed = AtomicBoolean(true)
        try {
            ChatListApiFixture().use { api ->
                prepare(api)
                val realtime = TestRealtimeService()
                val model =
                    ViewModelProvider(
                        store,
                        viewModelFactory {
                            initializer {
                                ChatListModel(
                                    service(api),
                                    cache,
                                    api.identity,
                                    allowed::get,
                                    errors::add,
                                    dispatcher,
                                    realtime,
                                    { testScheduler.currentTime },
                                )
                            }
                        },
                    )[ChatListModel::class.java]
                model.refresh()
                model.uiState.first {
                    it.listPhase == ChatReadPhase.Ready && it.indicatorsPhase == ChatReadPhase.Ready
                }
                model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
                model.history.uiState.first { it.phase == HistoryPhase.Ready }
                model.updates.foreground(true)
                runCurrent()
                model.warming.state.first { it.phase == ChatReadPhase.Ready }
                model.uiState.first {
                    it.listPhase == ChatReadPhase.Ready && it.indicatorsPhase == ChatReadPhase.Ready
                }
                model.history.uiState.first { it.phase == HistoryPhase.Ready }
                runCurrent()
                block(Ready(api, model, realtime, store, cache, directory, errors, allowed))
                if (!expectFailure) assertTrue(errors.toString(), errors.isEmpty())
            }
        } finally {
            store.clear()
            cache.close()
            Dispatchers.resetMain()
        }
    }

    private fun cursors(request: RecordedRequest): Map<String, Long> =
        Json.parseToJsonElement(request.body.clone().readUtf8()).jsonArray.associate {
            it.jsonArray[0].jsonPrimitive.content to it.jsonArray[1].jsonPrimitive.long
        }

    private fun event(seq: Long, text: String = "Warmed $seq") =
        historyEventWire(
            "aaaaaaaa-aaaa-4aaa-8aaa-${seq.toString().padStart(12, '0')}",
            seq,
            CHAT_IN_PROJECT,
            payload = """{"content":"$text"}""",
        )

    private fun batch(seq: Long, text: String = "Warmed $seq") =
        jsonResponse(
            """{"events":{"$CHAT_IN_PROJECT":[${event(seq, text)}]},"notFoundThreads":[]}""",
        )

    private suspend fun TestScope.warm(ready: Ready) {
        val revision = ready.model.warming.state.value.revision
        ready.realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
        advanceTimeBy(1_000)
        runCurrent()
        ready.model.warming.state.first {
            it.revision > revision && it.phase == ChatReadPhase.Ready
        }
    }

    private val recoveringThreads = listOf(CHAT_IN_PROJECT, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")

    private fun recoveryCohort(api: ChatListApiFixture) = recoveryCohort(api, recoveringThreads)

    private fun recoveryCohort(api: ChatListApiFixture, threads: List<String>) {
        api.historyThreadIds = api.historyThreadIds + threads
        api.indicators = {
            jsonResponse(
                """{"threads":{${threads.joinToString(",") { "\"$it\":\"active\"" }}},"unreadAt":{}}""",
            )
        }
    }

    private fun recoverSnapshots(
        api: ChatListApiFixture,
        seq: Long,
        threads: List<String> = recoveringThreads,
        beforeSnapshot: (String) -> MockResponse? = { null },
    ) {
        api.historyCatchUp = {
            jsonResponse(
                """{"events":{},"notFoundThreads":[${threads.joinToString(",") { "\"$it\"" }}]}""",
            )
        }
        val rows = api.historyRows
        api.historyRows = { request ->
            val id = checkNotNull(request.requestUrl).pathSegments[2]
            if (id in threads)
                jsonResponse(
                    """{"rows":[],"cursor":{"lastEventId":"$id","lastSeqId":$seq},"hasMore":false}""",
                )
            else rows(request)
        }
        api.commandResponse = { request ->
            val path = checkNotNull(request.requestUrl).encodedPath
            val id = threads.firstOrNull { path.contains(it) }
            when {
                id == null -> null
                path.endsWith("/event-snapshot") ->
                    beforeSnapshot(id)
                        ?: jsonResponse(
                            """{"url":"${api.server.url("/recovery-archive/$id")}","expiresInSeconds":60,"lastEventId":"$id","lastSeqId":$seq}""",
                        )
                path.startsWith("/recovery-archive/") ->
                    MockResponse().setBody(historyEventWire(id, seq, id) + "\n")
                else -> null
            }
        }
    }

    @Test
    fun snapshotRecoveryQueuesExtraWorkWithoutBlockingTheSelectedConversation() = runTest {
        val threads = recoveringThreads + "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val started = Channel<String>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        withModel(
            prepare = { recoveryCohort(it, threads) },
            service = { api ->
                val upstream = api.service
                object : ChatListService by upstream {
                    override suspend fun historySnapshot(threadId: String): HistorySnapshot {
                        if (threadId in threads) {
                            started.send(threadId)
                            release.await()
                        }
                        return upstream.historySnapshot(threadId)
                    }
                }
            },
        ) { ready ->
            val (api, model, realtime) = ready
            recoverSnapshots(api, 55, threads)
            val revision = model.warming.state.value.revision
            val confirmation = model.history.uiState.value.confirmation
            realtime.invalidate(ChatChanges(messageThreads = threads.toSet()))
            advanceTimeBy(1_000)
            val running = setOf(started.receive(), started.receive())
            runCurrent()
            assertTrue(started.tryReceive().isFailure)

            model.history.refresh()
            model.history.uiState.first {
                it.phase == HistoryPhase.Ready && it.confirmation != confirmation
            }
            assertTrue(started.tryReceive().isFailure)
            release.complete(Unit)
            assertEquals(threads.toSet() - running, setOf(started.receive()))
            model.warming.state.first { it.phase == ChatReadPhase.Ready && it.revision > revision }
            ready.store.clear()
            val lease = ready.cache.open(api.identity) { true }
            for (threadId in threads) {
                assertEquals(55L, lease.loadHistory(threadId)!!.checkpoint.cursor.seqId)
            }
        }
    }

    @Test
    fun snapshotRecoveriesStartTogetherAndRetainSuccessfulSiblingsAfterAFailure() = runTest {
        withModel(prepare = ::recoveryCohort, expectFailure = true) { ready ->
            val (api, model, realtime) = ready
            val entered = CountDownLatch(recoveringThreads.size)
            val release = CountDownLatch(1)
            recoverSnapshots(api, 55) {
                entered.countDown()
                release.await()
                null
            }
            val revision = model.warming.state.value.revision
            val selected = model.history.uiState.value.confirmation
            realtime.invalidate(ChatChanges(messageThreads = recoveringThreads.toSet()))
            advanceTimeBy(1_000)
            runCurrent()
            try {
                withContext(Dispatchers.IO) { assertTrue(entered.await(10, TimeUnit.SECONDS)) }
                model.history.refresh()
                model.history.uiState.first {
                    it.phase == HistoryPhase.Ready && it.confirmation != selected
                }
                release.countDown()
                model.warming.state.first {
                    it.phase == ChatReadPhase.Ready && it.revision > revision
                }
                recoverSnapshots(api, 66) { id ->
                    if (id == recoveringThreads.first()) MockResponse().setResponseCode(503)
                    else null
                }
                val next = model.warming.state.value.revision
                realtime.invalidate(ChatChanges(messageThreads = recoveringThreads.toSet()))
                advanceTimeBy(1_000)
                runCurrent()
                model.warming.state.first { it.phase == ChatReadPhase.Failed && it.revision > next }
                assertEquals(503, (ready.errors.single() as ApiFailure.Http).status)
                assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
                ready.store.clear()
                assertNull(model.history.uiState.value.transcript)
                val lease = ready.cache.open(api.identity) { true }
                assertEquals(55L, lease.loadHistory(recoveringThreads[0])!!.checkpoint.cursor.seqId)
                assertEquals(66L, lease.loadHistory(recoveringThreads[1])!!.checkpoint.cursor.seqId)
                assertEquals(0, api.readRequests.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun stopAndAuthorizationRetirementCancelEverySnapshotRecoveryBeforePublication() = runTest {
        withModel(prepare = ::recoveryCohort) { ready ->
            val (api, model, realtime) = ready
            for (retireAuthorization in listOf(false, true)) {
                val entered = CountDownLatch(recoveringThreads.size)
                val release = CountDownLatch(1)
                val answered = CountDownLatch(recoveringThreads.size)
                recoverSnapshots(api, 55) {
                    entered.countDown()
                    release.await()
                    answered.countDown()
                    null
                }
                val revision = model.warming.state.value.revision
                realtime.invalidate(ChatChanges(messageThreads = recoveringThreads.toSet()))
                advanceTimeBy(1_000)
                runCurrent()
                try {
                    withContext(Dispatchers.IO) { assertTrue(entered.await(10, TimeUnit.SECONDS)) }
                    model.updates.foreground(false)
                    assertEquals(ChatReadPhase.Idle, model.warming.state.value.phase)
                    if (retireAuthorization) {
                        ready.allowed.set(false)
                        ready.store.clear()
                    } else {
                        api.historyCatchUp = { request ->
                            assertEquals(recoveringThreads.associateWith { 37L }, cursors(request))
                            jsonResponse(
                                """{"events":{${recoveringThreads.joinToString(",") { "\"$it\":[]" }}},"notFoundThreads":[]}""",
                            )
                        }
                        model.updates.foreground(true)
                        runCurrent()
                    }
                    release.countDown()
                    assertTrue(answered.await(10, TimeUnit.SECONDS))
                    if (!retireAuthorization)
                        model.warming.state.first {
                            it.phase == ChatReadPhase.Ready && it.revision > revision
                        }
                } finally {
                    release.countDown()
                }
            }
            val lease = ready.cache.open(api.identity) { true }
            for (id in recoveringThreads) assertEquals(
                37L,
                lease.loadHistory(id)!!.checkpoint.cursor.seqId,
            )
            val other =
                ready.cache.open(api.identity.copy(workspaceId = "other-workspace")) { true }
            for (id in recoveringThreads) assertNull(other.loadHistory(id))
        }
    }

    @Test
    fun batchUsesCachedCursorsAndLargeConfirmedRowsSurviveDiskReopenWithoutMarkingRead() = runTest {
        withModel { ready ->
            val (api, model) = ready
            val text = "界".repeat(800_000)
            api.historyCatchUp = { request ->
                assertEquals(mapOf(CHAT_IN_PROJECT to 37L), cursors(request))
                assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
                batch(41, text)
            }
            val selected = model.history.uiState.value.confirmation
            warm(ready)
            assertEquals(selected, model.history.uiState.value.confirmation)
            assertEquals(ChatReadPhase.Ready, model.uiState.value.listPhase)
            assertEquals(0, api.readRequests.get())
            val thread = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            ready.store.clear()
            ready.cache.close()
            val reopened =
                ChatCacheStore(
                    ApplicationProvider.getApplicationContext(),
                    ready.directory,
                    StandardTestDispatcher(testScheduler),
                )
            val history =
                ConversationHistoryModel(
                    api.service,
                    reopened.open(api.identity) { true },
                    backgroundScope,
                    { true },
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            try {
                api.historyRows = { MockResponse().setResponseCode(503) }
                history.open(thread)
                val shown =
                    history.uiState.first {
                        it.phase == HistoryPhase.Failed && it.source == ChatListSource.Cache
                    }
                assertTrue(
                    shown.transcript!!.messages.any { row -> row.blocks.any { it.text == text } },
                )
                assertEquals(0, api.readRequests.get())
            } finally {
                history.close()
                reopened.close()
            }
        }
    }

    @Test
    fun selectingACachedChatDoesNotOverrideADenialWhileTheForegroundReadIsPending() = runTest {
        checkSelectionDuringDenial(PushResult.None)
    }

    @Test
    fun anEmptyPushTailConfirmedDuringSelectionSupersedesAnOlderDenial() = runTest {
        checkSelectionDuringDenial(PushResult.EmptyTail)
    }

    @Test
    fun aPushRebuildConfirmedDuringSelectionSupersedesAnOlderDenial() = runTest {
        checkSelectionDuringDenial(PushResult.Rebuild)
    }

    private enum class PushResult {
        None,
        EmptyTail,
        Rebuild,
    }

    private suspend fun TestScope.checkSelectionDuringDenial(newer: PushResult) {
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
            service = { api ->
                val upstream = api.service
                object : ChatListService by upstream {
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
                        if (threadId == CHAT_IN_PROJECT) {
                            // Only the push recovery starts at zero. Keep the foreground
                            // request at the cached cursor pending through both responses.
                            if (cursor == HistoryCursor())
                                return HistoryPage(emptyList(), cursor, false)
                            foreground.await()
                        }
                        return upstream.historyRows(threadId, cursor)
                    }
                }
            },
        ) { ready ->
            val (api, model, realtime) = ready
            api.historyCatchUp = {
                jsonResponse("""{"events":{},"notFoundThreads":["$CHAT_IN_PROJECT"]}""")
            }
            // The push batch starts first but its snapshot starts after the denied request.
            val rebuilding =
                if (newer == PushResult.Rebuild) {
                    async { model.warming.warmThread(CHAT_IN_PROJECT) }
                        .also { pushBatchReady.await() }
                } else null
            val revision = model.warming.state.value.revision
            realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
            advanceTimeBy(1_000)
            try {
                started.await()
                val push =
                    if (newer == PushResult.EmptyTail)
                        async { model.warming.warmThread(CHAT_IN_PROJECT) }
                    else rebuilding
                if (push != null) pushStarted.await()
                model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
                val cached = model.history.uiState.first { it.transcript != null }
                releasePush.complete(Unit)
                push?.await()
                release.complete(Unit)
                model.warming.state.first { it.revision > revision }
                if (push == null) {
                    assertEquals(HistoryPhase.Missing, model.history.uiState.value.phase)
                    assertNull(model.history.uiState.value.transcript)
                } else {
                    assertSame(cached.transcript, model.history.uiState.value.transcript)
                    ready.store.clear()
                    val lease = ready.cache.open(api.identity) { true }
                    assertEquals(37L, lease.loadHistory(CHAT_IN_PROJECT)?.checkpoint?.cursor?.seqId)
                }
            } finally {
                releasePush.complete(Unit)
                release.complete(Unit)
                foreground.complete(Unit)
            }
        }
    }

    @Test
    fun staleWarmResponseCannotReplaceAConversationReadInTheForeground() = runTest {
        checkStaleWarmResponse(denied = false)
    }

    @Test
    fun staleWarmDenialCannotForgetANewerForegroundReadingPosition() = runTest {
        checkStaleWarmResponse(denied = true)
    }

    private suspend fun TestScope.checkStaleWarmResponse(denied: Boolean) {
        withModel { ready ->
            val (api, model, realtime) = ready
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            fun holdResponse(): MockResponse {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                return if (denied) MockResponse().setResponseCode(403).setBody("{}") else batch(41)
            }
            if (denied) {
                api.historyCatchUp = {
                    jsonResponse("""{"events":{},"notFoundThreads":["$CHAT_IN_PROJECT"]}""")
                }
                api.historySnapshot = ::holdResponse
            } else api.historyCatchUp = { holdResponse() }
            val revision = model.warming.state.value.revision
            realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
            advanceTimeBy(1_000)
            runCurrent()
            try {
                entered.await()
                api.historyRows = { request ->
                    if (request.requestUrl!!.pathSegments[2] == CHAT_IN_PROJECT) {
                        val fresh =
                            request.requestUrl!!.queryParameter("sinceSeqId")!!.toLong() < 52
                        jsonResponse(
                            """{"rows":[${if (fresh) event(52, "Foreground 52") else ""}],"cursor":{"lastEventId":"aaaaaaaa-aaaa-4aaa-8aaa-000000000052","lastSeqId":52},"hasMore":false}""",
                        )
                    } else
                        jsonResponse(
                            """{"rows":[],"cursor":{"lastEventId":"88888888-8888-4888-8888-888888888888","lastSeqId":37},"hasMore":false}""",
                        )
                }
                model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
                model.history.uiState.first {
                    it.phase == HistoryPhase.Ready && it.confirmation?.cursor?.seqId == 52L
                }
                val anchor = ConversationAnchor("aaaaaaaa-aaaa-4aaa-8aaa-000000000052", 18f)
                model.history.rememberReadingAnchor(CHAT_IN_PROJECT, anchor)
                // A different selection removes the selected-thread exclusion: the cursor guard
                // itself must still protect the newer persisted history.
                model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
                model.history.uiState.first { it.phase == HistoryPhase.Ready }
                release.countDown()
                model.warming.state.first {
                    it.revision > revision && it.phase == ChatReadPhase.Ready
                }
                assertEquals(anchor, model.history.restoreReadingAnchor(CHAT_IN_PROJECT))
                ready.store.clear()
                val lease = ready.cache.open(api.identity) { true }
                assertEquals(anchor, lease.loadReadingAnchor(CHAT_IN_PROJECT))
                val saved = checkNotNull(lease.loadHistory(CHAT_IN_PROJECT))
                assertEquals(52L, saved.checkpoint.cursor.seqId)
                assertTrue(
                    projectHistory(saved.checkpoint).messages.any { row ->
                        row.blocks.any { it.text == "Foreground 52" }
                    },
                )
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun aSnapshotDenialAfterAnOverlappingRecoveryClearsTheNewlySavedHistory() = runTest {
        val batchReady = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withModel(
            service = { api ->
                val upstream = api.service
                object : ChatListService by upstream {
                    override suspend fun historyCatchUp(
                        cursors: Map<String, HistoryCursor>,
                    ): HistoryBatch {
                        val batch = upstream.historyCatchUp(cursors)
                        if (CHAT_IN_PROJECT in batch.notFoundThreads && batchReady.complete(Unit))
                            release.await()
                        return batch
                    }
                }
            },
        ) { ready ->
            val (api, model) = ready
            val id = CHAT_IN_PROJECT
            recoverSnapshots(api, 55, listOf(id)) {
                if (release.isCompleted) MockResponse().setResponseCode(403).setBody("{}") else null
            }
            val revision = model.warming.state.value.revision
            model.warming.invalidate()
            try {
                batchReady.await()
                model.warming.warmThread(id)
                assertEquals(55L, model.cache.loadHistory(id)?.checkpoint?.cursor?.seqId)
                assertTrue(model.cache.saveReadingAnchor(id, ConversationAnchor(id, 12f)))
            } finally {
                release.complete(Unit)
            }
            model.warming.state.first { it.revision > revision && it.phase == ChatReadPhase.Ready }
            ready.store.clear()
            ready.cache.close()
            val reopened = ready.cache.open(api.identity) { true }
            assertNull(reopened.loadHistory(id))
            assertNull(reopened.loadReadingAnchor(id))
        }
    }

    @Test
    fun aLaterTailDenialClearsHistoryConfirmedBetweenSnapshotPages() = runTest {
        val pageReady = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val id = CHAT_IN_PROJECT
        withModel(
            service = { api ->
                val upstream = api.service
                object : ChatListService by upstream {
                    override suspend fun historyRows(
                        threadId: String,
                        cursor: HistoryCursor,
                    ): HistoryPage {
                        val page = upstream.historyRows(threadId, cursor)
                        if (threadId == id && cursor.seqId == 55L && pageReady.complete(Unit))
                            release.await()
                        return page
                    }
                }
            },
        ) { ready ->
            val (api, model) = ready
            recoverSnapshots(api, 55, listOf(id))
            val rows = api.historyRows
            api.historyRows = { request ->
                if (release.isCompleted && request.requestUrl!!.pathSegments[2] == id)
                    MockResponse().setResponseCode(404).setBody("{}")
                else rows(request)
            }
            val push = async { model.warming.warmThread(id) }
            try {
                pageReady.await()
                warm(ready)
                assertEquals(55L, model.cache.loadHistory(id)?.checkpoint?.cursor?.seqId)
                assertTrue(model.cache.saveReadingAnchor(id, ConversationAnchor(id, 12f)))
            } finally {
                release.complete(Unit)
            }
            push.await()
            ready.store.clear()
            ready.cache.close()
            val reopened = ready.cache.open(api.identity) { true }
            assertNull(reopened.loadHistory(id))
            assertNull(reopened.loadReadingAnchor(id))
        }
    }

    @Test
    fun missingBatchCursorRebuildsFromSnapshotAndMissingThreadClearsOnlyItsCache() = runTest {
        withModel { ready ->
            val (api, model) = ready
            var expectedCursor = 37L
            api.historyCatchUp = { request ->
                assertEquals(mapOf(CHAT_IN_PROJECT to expectedCursor), cursors(request))
                jsonResponse("""{"events":{},"notFoundThreads":["$CHAT_IN_PROJECT"]}""")
            }
            api.historySnapshot = {
                jsonResponse(
                    """{"url":"${api.server.url("/history-archive")}","expiresInSeconds":60,"lastEventId":"aaaaaaaa-aaaa-4aaa-8aaa-000000000055","lastSeqId":55}""",
                )
            }
            api.historyArchive = { MockResponse().setBody(event(55) + "\n") }
            api.historyRows = {
                jsonResponse(
                    """{"rows":[],"cursor":{"lastEventId":"aaaaaaaa-aaaa-4aaa-8aaa-000000000055","lastSeqId":55},"hasMore":false}""",
                )
            }
            warm(ready)
            expectedCursor = 55L
            api.historySnapshot = {
                jsonResponse(
                        """{"error":{"code":"CHAT_THREAD_NOT_FOUND","message":"Missing thread"}}""",
                    )
                    .setResponseCode(404)
            }
            warm(ready)
            assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
            ready.store.clear()
            val lease = ready.cache.open(api.identity) { true }
            assertNull(lease.loadHistory(CHAT_IN_PROJECT))
            assertEquals(37L, lease.loadHistory(CHAT_PERSONAL)!!.checkpoint.cursor.seqId)
            assertEquals(0, api.readRequests.get())
        }
    }

    @Test
    fun malformedBatchPartitionFailsWithoutPublishingRowsAndCanRecoverOnLaterDemand() = runTest {
        withModel(expectFailure = true) { ready ->
            val (api, model, realtime) = ready
            api.historyCatchUp = {
                jsonResponse(
                    """{"events":{"$CHAT_IN_PROJECT":[${event(41)}]},"notFoundThreads":["$CHAT_IN_PROJECT"]}""",
                )
            }
            val revision = model.warming.state.value.revision
            realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
            advanceTimeBy(1_000)
            runCurrent()
            model.warming.state.first { it.revision > revision && it.phase == ChatReadPhase.Failed }
            assertTrue(ready.errors.single() is ApiFailure.IncompatibleResponse)
            assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
            api.historyCatchUp = { request ->
                assertEquals(mapOf(CHAT_IN_PROJECT to 37L), cursors(request))
                batch(43)
            }
            warm(ready)
            assertNull(model.warming.state.value.failure)
        }
    }

    @Test
    fun stopRestartAndAuthorizationRetirementCancelHeldWarmingWithoutBlockingVisibleReads() =
        runTest {
            withModel { ready ->
                val (api, model, realtime) = ready
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val calls = AtomicInteger()
                api.historyCatchUp = {
                    if (calls.incrementAndGet() == 1) {
                        entered.countDown()
                        release.await()
                        batch(41)
                    } else batch(61)
                }
                val revision = model.warming.state.value.revision
                realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
                advanceTimeBy(1_000)
                runCurrent()
                try {
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    model.history.refresh()
                    model.history.uiState.first { it.phase == HistoryPhase.Ready }
                    model.updates.foreground(false)
                    model.updates.foreground(true)
                    runCurrent()
                    model.warming.state.first {
                        it.phase == ChatReadPhase.Ready && it.revision > revision
                    }
                    release.countDown()
                    model.updates.foreground(false)
                    ready.allowed.set(false)
                    model.updates.foreground(true)
                    runCurrent()
                    assertEquals(2, calls.get())
                    assertTrue(ready.errors.isEmpty())
                } finally {
                    release.countDown()
                }
            }
        }

    @Test
    fun warmingCohortMatchesWebButDoesNotLimitReadingAnOlderConversation() = runTest {
        val recent = (1..102).map { "aaaaaaaa-aaaa-4aaa-8aaa-${it.toString().padStart(12, '0')}" }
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
        ) { ready ->
            assertEquals(recent.sortedDescending().take(100).toSet() + CHAT_IN_PROJECT, requested)
            val model = ready.model
            model.history.open(model.uiState.value.threads.single { it.id == recent.first() })
            val history = model.history.uiState.first { it.phase == HistoryPhase.Ready }
            assertEquals(37L, history.confirmation!!.cursor.seqId)
            assertTrue(history.transcript!!.messages.isNotEmpty())
        }
    }

    @Test
    fun burstsShareOneDeadlineAndDemandDuringAHeldBatchGetsOneTrailingCatchUp() = runTest {
        withModel { ready ->
            val (api, model, realtime) = ready
            val calls = AtomicInteger()
            api.historyCatchUp = {
                calls.incrementAndGet()
                batch(41)
            }
            var revision = model.warming.state.value.revision
            repeat(20) {
                realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
                runCurrent()
            }
            advanceTimeBy(999)
            runCurrent()
            assertEquals(0, calls.get())
            advanceTimeBy(1)
            runCurrent()
            model.warming.state.first { it.revision > revision && it.phase == ChatReadPhase.Ready }
            assertEquals(1, calls.get())
            revision = model.warming.state.value.revision
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            api.historyCatchUp = { request ->
                if (calls.incrementAndGet() == 2) {
                    entered.countDown()
                    release.await()
                    batch(52)
                } else {
                    assertEquals(mapOf(CHAT_IN_PROJECT to 52L), cursors(request))
                    batch(63)
                }
            }
            realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
            advanceTimeBy(1_000)
            runCurrent()
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                repeat(50) {
                    realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
                }
                runCurrent()
                release.countDown()
                model.warming.state.first {
                    it.revision > revision && it.phase == ChatReadPhase.Ready
                }
                revision = model.warming.state.value.revision
                assertEquals(2, calls.get())
                advanceTimeBy(999)
                runCurrent()
                assertEquals(2, calls.get())
                advanceTimeBy(1)
                runCurrent()
                model.warming.state.first {
                    it.revision > revision && it.phase == ChatReadPhase.Ready
                }
                assertEquals(3, calls.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun retiredAuthorizationCannotPublishAHeldBatchIntoTheNextLease() = runTest {
        withModel { ready ->
            val (api, model, realtime) = ready
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val answered = CountDownLatch(1)
            api.historyCatchUp = {
                entered.countDown()
                release.await()
                answered.countDown()
                batch(71)
            }
            realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_IN_PROJECT)))
            advanceTimeBy(1_000)
            runCurrent()
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                ready.allowed.set(false)
                ready.store.clear()
                runCurrent()
                release.countDown()
                assertTrue(answered.await(10, TimeUnit.SECONDS))
                val same = ready.cache.open(api.identity) { true }.loadHistory(CHAT_IN_PROJECT)!!
                assertEquals(37L, same.checkpoint.cursor.seqId)
                val other =
                    ready.cache.open(api.identity.copy(workspaceId = "other-workspace")) { true }
                assertNull(other.loadHistory(CHAT_IN_PROJECT))
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun rebuiltSnapshotPublicationChecksTheBaselineAndTheCurrentSelection() = runTest {
        withModel { ready ->
            ready.store.clear()
            val lease = ready.cache.open(ready.api.identity) { true }
            val original = lease.loadHistory(CHAT_IN_PROJECT)!!.checkpoint
            fun checkpoint(seq: Long) =
                original.copy(
                    rows = original.rows + HistoryEvent.decode(event(seq)),
                    cursor =
                        HistoryCursor(
                            "aaaaaaaa-aaaa-4aaa-8aaa-${seq.toString().padStart(12, '0')}",
                            seq,
                        ),
                    replaced = true,
                )
            val stale = lease.warmBaselineFor(CHAT_IN_PROJECT)
            lease.saveHistory(checkpoint(52), 10)
            lease.saveWarmedHistory(checkpoint(41), 20, stale) { null }
            assertEquals(52L, lease.loadHistory(CHAT_IN_PROJECT)!!.checkpoint.cursor.seqId)
            val expected = lease.warmBaselineFor(CHAT_IN_PROJECT)
            lease.saveWarmedHistory(checkpoint(61), 30, expected) { CHAT_IN_PROJECT }
            assertEquals(52L, lease.loadHistory(CHAT_IN_PROJECT)!!.checkpoint.cursor.seqId)
            lease.saveWarmedHistory(checkpoint(61), 40, expected) { null }
            assertEquals(61L, lease.loadHistory(CHAT_IN_PROJECT)!!.checkpoint.cursor.seqId)
        }
    }

    @Test
    fun reopeningAfterAccessReturnsShowsWarmedHistoryEvenIfRefreshFails() = runTest {
        withModel { ready ->
            val (api, model) = ready
            model.updates.foreground(false)
            runCurrent()
            val history = model.history
            val project = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            val personal = model.uiState.value.threads.single { it.id == CHAT_PERSONAL }
            val rows = api.historyRows
            model.cache.saveReadingAnchor(project.id, ConversationAnchor(CHAT_EVENT, 18f))
            api.historyRows = { MockResponse().setResponseCode(403).setBody("{}") }
            history.open(project)
            history.uiState.first { it.phase == HistoryPhase.Missing }
            api.historyRows = rows
            history.open(personal)
            history.uiState.first { it.phase == HistoryPhase.Ready }
            runCurrent()
            assertNull(model.cache.loadHistory(project.id))
            assertNull(model.cache.loadReadingAnchor(project.id))

            api.historyCatchUp = { request ->
                assertEquals(mapOf(project.id to 0L), cursors(request))
                batch(55, "Restored reply")
            }
            model.warming.warmThread(project.id)
            assertEquals(55L, model.cache.loadHistory(project.id)!!.checkpoint.cursor.seqId)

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
            assertEquals(
                "Restored reply",
                cached.transcript!!.messages.single().blocks.single().text,
            )
            val failed = history.uiState.first { it.phase == HistoryPhase.Failed }
            assertEquals(cached.transcript, failed.transcript)
            assertNull(history.restoreReadingAnchor(project.id))
            assertEquals(0, api.readRequests.get())
        }
    }

    @Test
    fun warmThreadCatchesUpBackgroundThreadSkipsSelectedAndEvictsMissingSnapshot() = runTest {
        withModel { ready ->
            val (api, model) = ready
            model.updates.foreground(false)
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
            recoverSnapshots(
                api,
                seq = 55,
                threads = listOf(CHAT_IN_PROJECT),
                beforeSnapshot = { MockResponse().setResponseCode(404).setBody("{}") },
            )
            var secondCursors: Map<String, Long>? = null
            val notFoundCatchUp = api.historyCatchUp
            api.historyCatchUp = { request ->
                secondCursors = cursors(request)
                notFoundCatchUp(request)
            }
            model.warming.warmThread(CHAT_IN_PROJECT)
            runCurrent()
            assertEquals(mapOf(CHAT_IN_PROJECT to 48L), secondCursors)

            ready.store.clear()
            val lease = ready.cache.open(api.identity) { true }
            assertNull(lease.loadHistory(CHAT_IN_PROJECT))
        }
    }
}

class HistoryCatchUpCodecTest {
    @Test
    fun canonicalTupleCodecRetainsArrayPositionsAndRejectsTruncatedOrExtendedArrays() {
        val wire = """[["$CHAT_IN_PROJECT",37]]"""
        assertEquals(
            wire,
            historyJson.encodeToString<HistoryCatchUpRequest>(historyJson.decodeFromString(wire)),
        )
        for (invalid in
            listOf("""[["$CHAT_IN_PROJECT"]]""", """[["$CHAT_IN_PROJECT",37,99]]""")) assertThrows(
            SerializationException::class.java,
        ) {
            val _ = historyJson.decodeFromString<HistoryCatchUpRequest>(invalid)
        }
    }
}
