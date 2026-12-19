package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.historyEventWire
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal suspend fun ChatCacheStore.Lease.warmBaselineFor(threadId: String) =
    historyBaselines(listOf(threadId)).getValue(threadId)

internal suspend fun ConversationHistoryModel.denyWarmRead(baseline: HistoryWarmBaseline) =
    forgetWarmedHistory(baseline, ApiFailure.Http(403, null, null, null))

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal abstract class ConversationHistoryTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val stores = mutableListOf<ChatCacheStore>()
    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user", "session", "workspace", "member")

    protected fun cache(root: File = temporary.newFolder()) =
        ChatCacheStore(ApplicationProvider.getApplicationContext(), root).also { stores += it }

    @After fun close() = runBlocking { stores.forEach { it.close() } }

    protected fun row(
        id: String = HISTORY_LAST_EVENT,
        seq: Long = 37,
        thread: String = CHAT_PERSONAL,
        type: String = "output.message",
        payload: String = "{\"content\":\"reply\"}",
        revoke: String? = null,
    ) = historyRow(id, seq, thread, type, payload, revoke)

    protected fun checkpoint(thread: String = CHAT_PERSONAL) =
        HistoryCheckpoint(
            thread,
            listOf(row(thread = thread)),
            HistoryCursor(HISTORY_LAST_EVENT, 37),
        )

    protected fun thread(id: String = CHAT_PERSONAL): ConfirmedChat =
        Json.decodeFromString<ChatArchive>(
                """{"chatThreads":[{"id":"$id","projectId":"project-original","title":"History thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
            )
            .chatThreads
            .single()

    protected open class Service(
        var onThreadDetail: (suspend (String) -> ThreadDetail)? = null,
        var onMarkRead: (suspend Service.(String, String?) -> ReadState)? = null,
        var onSuggestFollowup: (suspend (String, String) -> ConversationFollowup?)? = null,
    ) : TestChatService() {
        val requested = mutableListOf<HistoryCursor>()
        val marked = CompletableDeferred<Unit>()
        var markCount = 0
        var threadStatus: Int? = null
        var rowsRead: suspend (String, HistoryCursor) -> HistoryPage = { id, cursor ->
            if (cursor.seqId == 0L)
                HistoryPage(
                    listOf(HistoryEvent.decode(historyEventWire(thread = id))),
                    HistoryCursor(HISTORY_LAST_EVENT, 37),
                    false,
                )
            else emptyPage(cursor)
        }

        override suspend fun threadDetail(threadId: String): ThreadDetail {
            onThreadDetail?.let {
                return it(threadId)
            }
            threadStatus?.let { throw httpError(it) }
            return ThreadDetail(null)
        }

        override suspend fun historySnapshot(threadId: String): HistorySnapshot {
            threadStatus?.let { throw httpError(it, "CHAT_THREAD_NOT_FOUND") }
            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")
        }

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            threadStatus?.let { throw httpError(it, "CHAT_THREAD_NOT_FOUND") }
            requested += cursor
            return rowsRead(threadId, cursor)
        }

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
            onMarkRead?.invoke(this, threadId, throughEventId) ?: defaultMarkRead()

        fun defaultMarkRead(): ReadState {
            markCount++
            val _ = marked.complete(Unit)
            return ReadState(CHAT_DATE)
        }

        override suspend fun suggestFollowup(
            threadId: String,
            userEventId: String,
        ): ConversationFollowup? {
            onSuggestFollowup?.let {
                return it(threadId, userEventId)
            }
            return super.suggestFollowup(threadId, userEventId)
        }
    }

    protected suspend fun TestScope.withHistoryModel(
        service: ConversationHistoryService = Service(),
        lease: ChatCacheStore.Lease = cache().open(identity) { true },
        onFailure: (Exception) -> Unit = {},
        onRead: () -> Unit = {},
        precedingReadWrite: (String) -> Job? = { null },
        wallMillis: () -> Long = System::currentTimeMillis,
        recentTimelineBudget: Long? = null,
        runUsageService: ConversationRunUsageService? = null,
        gates: List<CompletableDeferred<Unit>> = emptyList(),
        block: suspend (ConversationHistoryModel, ChatCacheStore.Lease) -> Unit,
    ): ConversationHistoryModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var model: ConversationHistoryModel? = null
        try {
            val activeModel =
                if (recentTimelineBudget != null) {
                    ConversationHistoryModel(
                        service,
                        lease,
                        backgroundScope,
                        { true },
                        onFailure,
                        onRead,
                        dispatcher,
                        precedingReadWrite = precedingReadWrite,
                        wallMillis = wallMillis,
                        recentTimelineBudget = recentTimelineBudget,
                        runUsageService = runUsageService,
                    )
                } else {
                    ConversationHistoryModel(
                        service,
                        lease,
                        backgroundScope,
                        { true },
                        onFailure,
                        onRead,
                        dispatcher,
                        precedingReadWrite = precedingReadWrite,
                        wallMillis = wallMillis,
                        runUsageService = runUsageService,
                    )
                }
            model = activeModel
            block(activeModel, lease)
        } finally {
            for (gate in gates) {
                val _ = gate.complete(Unit)
            }
            model?.close()
            lease.close()
        }
        return checkNotNull(model)
    }

    protected fun openLease(
        store: ChatCacheStore = cache(),
        scope: WorkspaceIdentity = identity,
    ): ChatCacheStore.Lease = store.open(scope) { true }

    protected fun ConversationHistoryModel.openVisit(
        threadId: String = CHAT_PERSONAL,
    ): ConversationReadSession {
        open(thread(threadId))
        return beginCurrentVisit(threadId)
    }

    protected suspend fun ConversationHistoryModel.openReadyVisit(
        threadId: String = CHAT_PERSONAL,
    ): ConversationReadSession = openVisit(threadId).also { awaitPhase(HistoryPhase.Ready) }

    protected suspend fun ConversationHistoryModel.openReady(
        threadId: String = CHAT_PERSONAL,
    ): ConversationUiState {
        open(thread(threadId))
        return uiState.first { it.thread?.id == threadId && it.phase == HistoryPhase.Ready }
    }

    protected fun ConversationHistoryModel.beginCurrentVisit(
        threadId: String = CHAT_PERSONAL,
    ): ConversationReadSession = checkNotNull(beginVisit(threadId, state.generation))
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ConversationFollowupCacheTest : ConversationHistoryTestFixture() {
    @Test
    fun followupCacheEvictsTheLeastRecentlyUsedThread() = runTest {
        val requests = mutableListOf<String>()
        val service =
            Service(
                onSuggestFollowup = { threadId, _ ->
                    requests += threadId
                    ConversationFollowup("Review next steps", ConversationFollowupKind.Talk)
                },
            )
        withHistoryModel(service) { model, _ ->
            suspend fun show(index: Int) {
                val id = UUID(0, index.toLong()).toString()
                model.openReady(id)
                val visit = model.beginCurrentVisit(id)
                visit.showFollowup("event")
                visit.followup.first { it?.followup != null }
                model.endVisit(visit)
            }
            for (index in 1..16) show(index)
            val first = requests.first()
            val second = requests[1]
            show(1)
            show(17)
            show(1)
            show(2)
            assertEquals(18, requests.size)
            assertEquals(1, requests.count { it == first })
            assertEquals(2, requests.count { it == second })
        }
    }

    @Test
    fun cachesOnlyWithinTheAuthorizedWorkspaceChatAndEventAndEvictsOnDenial() = runTest {
        val requests = mutableListOf<Pair<String, String>>()
        val service =
            Service(
                onSuggestFollowup = { threadId, userEventId ->
                    requests += threadId to userEventId
                    ConversationFollowup(
                        "Follow up in $threadId on $userEventId",
                        ConversationFollowupKind.Talk,
                    )
                },
            )
        val store = cache()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val leases = mutableListOf<ChatCacheStore.Lease>()
        val models = mutableListOf<ConversationHistoryModel>()
        fun history(scope: WorkspaceIdentity): ConversationHistoryModel {
            val lease = store.open(scope) { true }.also(leases::add)
            return ConversationHistoryModel(
                    service,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    dispatcher,
                )
                .also(models::add)
        }
        suspend fun ConversationHistoryModel.show(threadId: String, event: String) {
            openReady(threadId)
            val visit = beginCurrentVisit(threadId)
            visit.showFollowup(event)
            val result = visit.followup.first { it != null }
            assertEquals("Follow up in $threadId on $event", result?.followup?.prompt)
            endVisit(visit)
        }
        try {
            val model = history(identity)
            model.show(CHAT_PERSONAL, "event-1")
            model.show(CHAT_IN_PROJECT, "event-1")
            advanceTimeBy(660_000)
            model.show(CHAT_PERSONAL, "event-1")
            assertEquals(listOf(CHAT_PERSONAL to "event-1", CHAT_IN_PROJECT to "event-1"), requests)

            model.show(CHAT_PERSONAL, "event-2")
            val visit = model.beginCurrentVisit()
            visit.showFollowup("event-2")
            assertNotNull(visit.followup.value?.followup)
            service.threadStatus = 403
            model.refresh()
            model.awaitPhase(HistoryPhase.Missing)
            assertNull(visit.followup.value)
            model.endVisit(visit)

            service.threadStatus = null
            model.refresh()
            model.show(CHAT_PERSONAL, "event-2")
            model.show(CHAT_IN_PROJECT, "event-1")
            assertEquals(
                listOf(CHAT_PERSONAL to "event-2", CHAT_PERSONAL to "event-2"),
                requests.drop(2),
            )

            model.close()
            history(identity).show(CHAT_PERSONAL, "event-2")
            history(identity.copy(workspaceId = "different-workspace"))
                .show(CHAT_PERSONAL, "event-2")
            history(identity.copy(userId = "different-user")).show(CHAT_PERSONAL, "event-2")
            assertEquals(7, requests.size)
        } finally {
            models.forEach { it.close() }
            leases.forEach { it.close() }
        }
    }

    @Test
    fun reentryRetriesEmptyAndFailedSuggestionsUntilOneIsAvailable() = runTest {
        val event = "event-1"
        val suggestion = ConversationFollowup("Draft a checklist", ConversationFollowupKind.Talk)
        var requests = 0
        val service =
            Service(
                onSuggestFollowup = { _, _ ->
                    when (++requests) {
                        1 -> null
                        2 -> throw IOException("Follow-up request failed")
                        else -> suggestion
                    }
                },
            )
        withHistoryModel(service) { model, _ ->
            model.openReady()
            for (expected in listOf(null, null, suggestion, suggestion)) {
                val visit = model.beginCurrentVisit()
                visit.showFollowup(event)
                assertEquals(
                    ConversationFollowupResult(event, expected),
                    visit.followup.first { it != null },
                )
                model.endVisit(visit)
            }
            assertEquals(3, requests)
        }
    }

    private fun replyService(
        readThreads: MutableList<String>? = null,
        failThreadId: String? = null,
    ) =
        Service().apply {
            rowsRead = { threadId, cursor ->
                readThreads?.add(threadId)
                if (threadId == failThreadId) {
                    throw ApiFailure.Http(400, null, "bad request", null)
                } else if (cursor.seqId == 0L) {
                    HistoryPage(
                        listOf(
                            row(
                                id = HISTORY_LAST_EVENT,
                                seq = 37,
                                thread = threadId,
                                payload = """{"content":"reply-$threadId"}""",
                            ),
                        ),
                        HistoryCursor(HISTORY_LAST_EVENT, 37),
                        false,
                    )
                } else {
                    emptyPage(cursor)
                }
            }
        }

    private inner class KeyedHistory(
        val scope: TestScope,
        val model: ConversationHistoryModel,
        val lease: ChatCacheStore.Lease,
    ) {
        private val collectors = mutableListOf<Job>()

        fun observeStates(threadId: String): Pair<MutableList<ConversationUiState>, Job> {
            val states = mutableListOf<ConversationUiState>()
            val job =
                scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                    model.observe(threadId).collect { states += it }
                }
            collectors += job
            return states to job
        }

        fun observe(threadId: String): MutableList<ConversationUiState> =
            observeStates(threadId).first

        suspend fun openReady(threadId: String) {
            model.open(thread(threadId))
            model.observe(threadId).first { it.phase == HistoryPhase.Ready }
        }

        fun runCurrent() = scope.runCurrent()

        fun cancelAll() = collectors.forEach(Job::cancel)
    }

    private fun withKeyedHistory(
        service: Service = Service(),
        block: suspend KeyedHistory.() -> Unit,
    ) =
        runTest(timeout = 15.seconds) {
            withHistoryModel(service) { model, lease ->
                val env = KeyedHistory(this, model, lease)
                try {
                    env.block()
                } finally {
                    env.cancelAll()
                }
            }
        }

    @Test
    fun concurrentObserversRetainInactiveTimelineWithoutExtraReads() {
        val readThreads = mutableListOf<String>()
        withKeyedHistory(replyService(readThreads = readThreads)) {
            val firstStates = observe(CHAT_PERSONAL)
            val secondStates = observe(CHAT_IN_PROJECT)
            // Passive observation never triggers fetches.
            runCurrent()
            assertTrue(readThreads.isEmpty())
            assertEquals(HistoryPhase.Loading, secondStates.last().phase)

            openReady(CHAT_PERSONAL)
            assertEquals(setOf(CHAT_PERSONAL), readThreads.toSet())
            val readsAfterFirst = readThreads.size
            assertEquals(HistoryPhase.Loading, secondStates.last().phase)

            openReady(CHAT_IN_PROJECT)
            runCurrent()

            val inactiveFirst = firstStates.last()
            assertEquals(CHAT_PERSONAL, inactiveFirst.thread?.id)
            assertEquals(HistoryPhase.Ready, inactiveFirst.phase)
            assertEquals(ChatListSource.Cache, inactiveFirst.source)
            assertNull(inactiveFirst.confirmation)
            assertEquals(
                "reply-$CHAT_PERSONAL",
                inactiveFirst.transcript?.messages?.single()?.blocks?.single()?.text,
            )
            assertEquals(
                "reply-$CHAT_IN_PROJECT",
                secondStates.last().transcript?.messages?.single()?.blocks?.single()?.text,
            )
            assertEquals(setOf(CHAT_IN_PROJECT), readThreads.drop(readsAfterFirst).toSet())
        }
    }

    @Test
    fun inactiveThreadAccessLossAndDeletionNotifyMountedObserversWithoutDisturbingActiveThread() {
        val readThreads = mutableListOf<String>()
        val thirdId = UUID(0, 3).toString()
        withKeyedHistory(replyService(readThreads = readThreads)) {
            openReady(CHAT_PERSONAL)
            openReady(CHAT_IN_PROJECT)
            openReady(thirdId)
            val readsBeforeEviction = readThreads.size

            val firstStates = observe(CHAT_PERSONAL)
            val secondStates = observe(CHAT_IN_PROJECT)
            val thirdStates = observe(thirdId)

            model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
            runCurrent()

            assertEquals(HistoryPhase.Missing, firstStates.last().phase)
            assertNull(firstStates.last().transcript)
            assertTrue(CHAT_PERSONAL in model.unavailableThreads.value)
            assertEquals(HistoryPhase.Ready, secondStates.last().phase)
            assertEquals(HistoryPhase.Ready, thirdStates.last().phase)
            assertEquals(thirdId, model.uiState.value.thread?.id)
            assertNotNull(model.uiState.value.transcript)
            assertEquals(readsBeforeEviction, readThreads.size)

            model.forgetDeletedHistory(CHAT_IN_PROJECT)
            runCurrent()

            assertEquals(HistoryPhase.Missing, secondStates.last().phase)
            assertNull(secondStates.last().transcript)
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), model.unavailableThreads.value)
            assertEquals(HistoryPhase.Ready, thirdStates.last().phase)
            assertEquals(thirdId, model.uiState.value.thread?.id)
            assertEquals(readsBeforeEviction, readThreads.size)

            // Reopening a recovered thread restores it and clears only that thread from
            // unavailableThreads.
            openReady(CHAT_PERSONAL)
            assertFalse(CHAT_PERSONAL in model.unavailableThreads.value)
            assertTrue(CHAT_IN_PROJECT in model.unavailableThreads.value)
        }
    }

    @Test
    fun resubscribingAfterStopReflectsEvictionWhileUnsubscribed() = withKeyedHistory {
        val (firstCollect, job) = observeStates(CHAT_PERSONAL)
        openReady(CHAT_PERSONAL)
        assertEquals(HistoryPhase.Ready, firstCollect.last().phase)
        job.cancel()

        // Switch active chat and evict CHAT_PERSONAL while unsubscribed.
        openReady(CHAT_IN_PROJECT)
        model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
        runCurrent()

        // Re-subscribing after ON_STOP -> ON_START must immediately reflect Missing.
        assertEquals(HistoryPhase.Missing, model.observe(CHAT_PERSONAL).value.phase)
        val secondCollect = observe(CHAT_PERSONAL)
        assertEquals(HistoryPhase.Missing, secondCollect.last().phase)
        assertNull(secondCollect.last().transcript)
    }

    @Test
    fun passiveObservationRespectsRecentBudgetAndCloseClearsMountedObservers() {
        val service = Service()
        withKeyedHistory(service) {
            val ids = (1..5).map { UUID(0, it.toLong()).toString() }
            for (id in ids) openReady(id)
            val readsAfterOpen = service.requested.size

            // Thread 1 was evicted past the 3-entry recent cache budget.
            val evictedSnapshot = model.observe(ids.first()).value
            assertEquals(HistoryPhase.Loading, evictedSnapshot.phase)
            assertNull(evictedSnapshot.transcript)
            // Thread 4 is still within the 3-entry recent cache budget.
            val recentSnapshot = model.observe(ids[3]).value
            assertEquals(HistoryPhase.Ready, recentSnapshot.phase)
            assertNotNull(recentSnapshot.transcript)
            assertEquals(readsAfterOpen, service.requested.size)

            val activeStates = observe(ids.last())
            val beforeCloseGeneration = activeStates.last().generation
            model.close()
            runCurrent()

            assertNull(activeStates.last().thread)
            assertNull(activeStates.last().transcript)
            assertTrue(activeStates.last().generation > beforeCloseGeneration)
            assertTrue(model.unavailableThreads.value.isEmpty())
        }
    }

    @Test
    fun switchingAwayFromInitialReadFailurePreservesInitialReadFailedForInactiveObserver() =
        withKeyedHistory(replyService(failThreadId = CHAT_PERSONAL)) {
            val firstStates = observe(CHAT_PERSONAL)
            model.open(thread(CHAT_PERSONAL))
            model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Failed }
            assertTrue(firstStates.last().initialReadFailed)

            openReady(CHAT_IN_PROJECT)
            runCurrent()

            assertEquals(HistoryPhase.Failed, firstStates.last().phase)
            assertTrue(firstStates.last().initialReadFailed)
        }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ConversationHistoryTest : ConversationHistoryTestFixture() {
    @Test
    fun readingPositionsEvictLeastRecentlyUsedThreadsAndPruneOnlyLegacyFiles() = runTest {
        val directory = temporary.newFolder()
        val store = cache(directory)
        val lease = openLease(store)
        val key = identity.workspaceStorageKey()
        val file = directory.resolve("reading-$key.json")
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        val initial = (1..200).associate { "thread-$it" to anchor }
        file.writeText(Json.encodeToString(initial))
        val legacy = directory.resolve("${scopeHash(listOf(key, CHAT_PERSONAL))}-reading.json")
        legacy.writeText(Json.encodeToString(anchor))
        val unrelated = directory.resolve("another-reading.json").apply { writeText("keep") }
        assertEquals(anchor, lease.loadReadingAnchor("thread-1"))
        lease.saveReadingAnchor(CHAT_PERSONAL, anchor)
        store.removeLegacyReadingAnchors()
        assertFalse(legacy.exists())
        assertTrue(unrelated.exists())
        assertEquals(
            200,
            Json.decodeFromString<Map<String, ConversationAnchor>>(file.readText()).size,
        )
        store.close()
        val current = openLease(store)
        assertEquals(anchor, current.loadReadingAnchor("thread-1"))
        assertNull(current.loadReadingAnchor("thread-2"))
        assertEquals(anchor, current.loadReadingAnchor(CHAT_PERSONAL))
        current.deleteHistory(CHAT_PERSONAL)
        val reopened = openLease(store)
        assertNull(reopened.loadReadingAnchor(CHAT_PERSONAL))
        assertEquals(anchor, reopened.loadReadingAnchor("thread-1"))
    }

    @Test
    fun readingAnchorSurvivesReopenAndStaysScopedToAccountWorkspaceAndThread() = runTest {
        val directory = temporary.newFolder()
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        val original = cache(directory)
        openLease(original).saveReadingAnchor(CHAT_PERSONAL, anchor)
        original.close()

        val reopened = cache(directory)
        assertNull(
            openLease(reopened, identity.copy(userId = "other-user"))
                .loadReadingAnchor(CHAT_PERSONAL),
        )
        assertNull(
            openLease(reopened, identity.copy(workspaceId = "other-workspace"))
                .loadReadingAnchor(CHAT_PERSONAL),
        )
        val lease = openLease(reopened, identity.copy(sessionId = "renewed"))
        assertNull(lease.loadReadingAnchor(CHAT_IN_PROJECT))
        assertEquals(anchor, lease.loadReadingAnchor(CHAT_PERSONAL))
        lease.saveReadingAnchor(CHAT_PERSONAL, null)
        assertNull(lease.loadReadingAnchor(CHAT_PERSONAL))
    }

    @Test
    fun visibleHistoryRetriesWithCappedBackoffAndStopsWhenTheVisitEnds() = runTest {
        val attempts = mutableListOf<Long>()
        val service =
            Service().apply {
                rowsRead = { _, _ ->
                    attempts += testScheduler.currentTime
                    throw httpError(503, retryAfter = 1L.takeIf { attempts.size == 1 })
                }
            }
        withHistoryModel(service) { model, _ ->
            model.open(thread())
            val visit = model.beginCurrentVisit()
            model.uiState.first { it.consecutiveReadFailures == 1 }
            val round = checkNotNull(model.state.readRound)
            val start = attempts.single()
            val retryWaits =
                listOf(1_000L, 3_000L, 3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 48_000L)
            for (interval in retryWaits) {
                advance(interval)
                assertTrue(round === model.state.readRound)
            }
            assertEquals(
                listOf(0L, 1_000L, 4_000L, 7_000L, 13_000L, 25_000L, 49_000L, 97_000L, 145_000L),
                attempts.map { it - start },
            )
            assertEquals(HistoryPhase.Loading, model.state.phase)
            model.endVisit(visit)
            advance(96_000)
            assertEquals(9, attempts.size)
            assertNull(model.state.readRound)
        }
    }

    @Test
    fun interruptedSignedHistoryArchiveRecoversAndHonorsRetryAfter() = runTest {
        ChatListApiFixture().use { fixture ->
            val archiveBody = "${historyEventWire()}\n"
            fixture.stubSnapshot()
            fixture.historyArchive = {
                MockResponse()
                    .setBody(archiveBody)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            }
            val snapshotStarts = mutableListOf<Long>()
            val service =
                object : ConversationHistoryService by fixture.service {
                    override suspend fun historySnapshot(threadId: String): HistorySnapshot {
                        snapshotStarts += testScheduler.currentTime
                        return fixture.service.historySnapshot(threadId)
                    }
                }
            withHistoryModel(service, lease = openLease(scope = fixture.identity)) { model, lease ->
                suspend fun awaitFailure(expected: Int) =
                    model.uiState
                        .first {
                            it.phase != HistoryPhase.Loading ||
                                it.consecutiveReadFailures >= expected
                        }
                        .also {
                            assertEquals(HistoryPhase.Loading, it.phase)
                            assertEquals(expected, it.consecutiveReadFailures)
                        }

                model.openVisit()
                assertNull(awaitFailure(1).transcript)

                fixture.historyArchive = { httpStatusResponse(429, "12") }
                advance(3_000)
                awaitFailure(2)

                fixture.historyArchive = { httpStatusResponse(503, "-1") }
                advanceTimeBy(11_999)
                assertEquals(listOf(0L, 3_000L), snapshotStarts)
                advance(1)
                awaitFailure(3)

                fixture.historyArchive = { MockResponse().setBody(archiveBody) }
                advanceTimeBy(2_999)
                assertEquals(listOf(0L, 3_000L, 15_000L), snapshotStarts)
                advance(1)
                val loaded = model.uiState.first { it.phase != HistoryPhase.Loading }
                assertEquals(HistoryPhase.Ready, loaded.phase)
                assertEquals(0, loaded.consecutiveReadFailures)
                assertEquals(HISTORY_LAST_EVENT, loaded.transcript?.messages?.single()?.id)
                assertEquals(listOf(0L, 3_000L, 15_000L, 18_000L), snapshotStarts)
                assertEquals(
                    HistoryCursor(HISTORY_LAST_EVENT, 37),
                    lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor,
                )
            }
        }
    }

    @Test
    fun actualGzipNdjsonTransportAndCanonicalPairedTailDoNotLeakApiCredentials() = runTest {
        ChatListApiFixture().use { fixture ->
            val wire = historyEventWire()
            fixture.stubSnapshot()
            fixture.historyArchive = {
                val compressed = Buffer()
                GzipSink(compressed).buffer().use { it.writeUtf8("$wire\n") }
                MockResponse().setHeader("Content-Encoding", "gzip").setBody(compressed)
            }
            val result = ConversationHistorySync(fixture.service).synchronize(CHAT_PERSONAL, null)
            assertEquals(listOf(HISTORY_LAST_EVENT), result.rows.map { it.id })
            assertEquals(HistoryCursor(HISTORY_LAST_EVENT, 37), result.cursor)
            val requests = List(4) { fixture.server.requireRequest() }
            val signed = requests.single { it.path == "/history-archive" }
            assertNull(signed.getHeader("Authorization"))
            assertNull(signed.getHeader("X-Client-Type"))
            val tails = requests.filter {
                it.requestUrl?.encodedPath?.endsWith("/event-rows") == true
            }
            assertEquals(2, tails.size)
            assertTrue(
                tails.all {
                    it.requestUrl!!.queryParameter("sinceEventId") == HISTORY_LAST_EVENT &&
                        it.requestUrl!!.queryParameter("sinceSeqId") == "37"
                },
            )
            assertEquals(0, fixture.readRequests.get())
            fixture.historyArchive = { MockResponse().setBody(wire) }
            assertThrows(ApiFailure.IncompatibleResponse::class.java) {
                runBlocking {
                    ConversationHistorySync(fixture.service).synchronize(CHAT_PERSONAL, null)
                }
            }
        }
    }

    @Test
    fun largeUnicodeHistoryRowStreamsAndReopensWithoutCursorWindowLimits() = runTest {
        ChatListApiFixture().use { fixture ->
            val content = "界".repeat(800_000)
            val wire = historyEventWire(payload = """{"content":"$content"}""")
            fixture.stubSnapshot()
            fixture.historyArchive = { MockResponse().setBody("$wire\n") }
            val checkpoint =
                ConversationHistorySync(fixture.service).synchronize(CHAT_PERSONAL, null)
            val root = temporary.newFolder()
            val first = cache(root)
            openLease(first, fixture.identity).saveHistory(checkpoint, 100)
            first.close()
            val restored =
                checkNotNull(openLease(cache(root), fixture.identity).loadHistory(CHAT_PERSONAL))
            assertEquals(
                content,
                projectHistory(restored.checkpoint).messages.single().blocks.single().text,
            )
        }
    }

    @Test
    fun missingSnapshotStartsAtZeroButMissingConversationNeverDoes() = runTest {
        val service = Service()
        val result = ConversationHistorySync(service).synchronize(CHAT_PERSONAL, null)
        assertEquals(
            listOf(HistoryCursor(), HistoryCursor(HISTORY_LAST_EVENT, 37)),
            service.requested,
        )
        assertEquals(37L, result.cursor.seqId)
        assertEquals(0, service.markCount)
        service.threadStatus = 404
        val before = service.requested.size
        try {
            ConversationHistorySync(service).synchronize(CHAT_PERSONAL, null)
            fail("Missing conversation must fail")
        } catch (error: ApiFailure.Http) {
            assertEquals(404, error.status)
        }
        assertEquals(before, service.requested.size)
    }

    @Test
    fun expiredCachedCursorRebuildsOnceAndMalformedProgressDoesNotPublishPartialHistory() =
        runTest {
            val service = Service()
            var expired = true
            val readSingle = singlePageRowsRead { row(thread = it) }
            service.rowsRead = { id, cursor ->
                if (expired) {
                    expired = false
                    throw httpError(410)
                }
                readSingle(id, cursor)
            }
            val sync = ConversationHistorySync(service)
            assertTrue(sync.synchronize(CHAT_PERSONAL, checkpoint()).replaced)
            service.rowsRead = { _, _ -> throw httpError(410) }
            assertIncompatible("An immediately expired snapshot is invalid") {
                sync.synchronize(CHAT_PERSONAL, null)
            }
            service.rowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, true) }
            assertIncompatible("No-progress page must fail") {
                sync.synchronize(CHAT_PERSONAL, checkpoint())
            }
            service.rowsRead = { _, _ -> page(row(thread = CHAT_IN_PROJECT)) }
            assertIncompatible("Wrong-thread data must fail") {
                sync.synchronize(CHAT_PERSONAL, null)
            }
        }

    @Test
    fun historyUsesRealDiskReopenAndRetiredWorkspaceCannotReadIt() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val lease = openLease(store)
        val value =
            HistoryCheckpoint(
                CHAT_PERSONAL,
                listOf(row(type = "run.failed", payload = """{"error":"private diagnostic"}""")),
                HistoryCursor(HISTORY_LAST_EVENT, 37),
            )
        lease.saveHistory(value, 100)
        assertEquals(value.rows, lease.loadHistory(CHAT_PERSONAL)!!.checkpoint.rows)
        store.close()
        val reopened = cache(root)
        val current = openLease(reopened, identity.copy(sessionId = "renewed"))
        assertEquals(value, current.loadHistory(CHAT_PERSONAL)!!.checkpoint)
        assertNull(
            openLease(reopened, identity.copy(userId = "another")).loadHistory(CHAT_PERSONAL),
        )
        try {
            current.saveHistory(value, 200)
            fail("Retired lease cannot write")
        } catch (_: kotlinx.coroutines.CancellationException) {}
        assertNull(
            openLease(reopened, identity.copy(authorizationScope = "changed"))
                .loadHistory(CHAT_PERSONAL),
        )
    }

    @Test
    fun exactReceiptsReuseCommittedRowsAndRequireReloadAfterARebuiltPrefix() = runTest {
        val lease = openLease()
        val incoming = checkpoint().copy(replaced = true)
        val matching = checkNotNull(lease.saveHistory(incoming, 100))
        assertSame(incoming.rows, matching.checkpoint.rows)
        assertFalse(matching.checkpoint.replaced)
        assertEquals(100L, matching.confirmedAt)

        val addition = row(id = "another-event", seq = 38)
        val newer =
            matching.checkpoint.copy(
                rows = incoming.rows + addition,
                cursor = HistoryCursor(addition.id, addition.seqId),
            )
        val append = checkNotNull(lease.saveHistory(newer, 200, matching))
        assertSame(newer.rows, append.checkpoint.rows)

        val archived = row(id = "archived-event", seq = 36)
        val rebuilt = newer.copy(rows = listOf(archived) + newer.rows, replaced = true)
        lease.saveWarmedHistory(rebuilt, 200, lease.warmBaselineFor(CHAT_PERSONAL)) { null }
        val adopted = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(rebuilt.copy(replaced = false), adopted.checkpoint)
        assertEquals(200L, adopted.confirmedAt)

        val tail = row(id = "tail-event", seq = 39)
        val staleAppend =
            newer.copy(rows = newer.rows + tail, cursor = HistoryCursor(tail.id, tail.seqId))
        val staleWrite = lease.saveHistory(staleAppend, 300, append)
        assertNull(staleWrite)
        val persisted = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(rebuilt.rows + tail, persisted.checkpoint.rows)
    }

    @Test
    fun roomHistoryPreservesOrderedRowsAcrossBatches() = runTest {
        val lease = openLease()
        fun rows(range: IntRange) = range.map { row(id = "event-$it", seq = 2L * it) }
        fun checkpoint(rows: List<HistoryEvent>, replaced: Boolean = false) =
            HistoryCheckpoint(
                CHAT_PERSONAL,
                rows,
                HistoryCursor(rows.last().id, rows.last().seqId),
                replaced,
            )

        val initial = checkpoint(rows(1..256), replaced = true)
        lease.saveHistory(initial, 100)
        val loaded = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(initial.copy(replaced = false), loaded.checkpoint)

        val appended = checkpoint(initial.rows + rows(257..385))
        lease.saveHistory(appended, 200, loaded)
        assertEquals(appended, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)

        val replacement = checkpoint(rows(300..555), replaced = true)
        lease.saveWarmedHistory(replacement, 300, lease.warmBaselineFor(CHAT_PERSONAL)) { null }
        assertEquals(
            replacement.copy(replaced = false),
            lease.loadHistory(CHAT_PERSONAL)?.checkpoint,
        )
    }

    @Test
    fun laterRoomWriteBatchFailureRollsBackRowsAndCursor() = runTest {
        val lease = openLease()
        val original = checkpoint()
        lease.saveHistory(original, 100)
        val rows =
            (38L..165L).map { row(id = "event-$it", seq = it) } +
                row(id = HISTORY_LAST_EVENT, seq = 166)
        val incoming = HistoryCheckpoint(CHAT_PERSONAL, rows, HistoryCursor(rows.last().id, 166))

        val failure = runCatching { lease.saveHistory(incoming, 200) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("UNIQUE constraint failed"))
        val saved = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(original, saved.checkpoint)
        assertEquals(100L, saved.confirmedAt)
    }

    @Test
    fun unchangedCatchUpReusesTheCachedTranscriptAndProjectsNewEvents() = runTest {
        val baseline = checkpoint()
        val started = CompletableDeferred<HistoryCursor>()
        val response = CompletableDeferred<HistoryPage>()
        val service =
            Service().apply {
                rowsRead = { _, cursor ->
                    started.complete(cursor)
                    response.await()
                }
            }
        val lease = openLease().apply { saveHistory(baseline, 100) }
        withHistoryModel(service, lease = lease) { model, _ ->
            model.open(thread())
            assertEquals(baseline.cursor, started.await())
            val cached = model.state
            val transcript = checkNotNull(cached.transcript)
            assertEquals(ChatListSource.Cache, cached.source)
            assertNull(cached.confirmation)

            response.complete(emptyPage(baseline.cursor))
            val unchanged = model.awaitPhase(HistoryPhase.Ready)
            assertSame(transcript, unchanged.transcript)
            assertEquals(ChatListSource.Network, unchanged.source)
            assertEquals(baseline.cursor, unchanged.confirmation?.cursor)

            val added = row(id = "tail-event", seq = 38)
            val cursor = HistoryCursor(added.id, added.seqId)
            service.rowsRead = { _, _ -> page(added) }
            val changed = model.refreshReady()
            assertNotSame(transcript, changed.transcript)
            assertEquals(
                listOf(HISTORY_LAST_EVENT, added.id),
                changed.transcript?.messages?.map { it.id },
            )
            assertEquals(cursor, changed.confirmation?.cursor)
        }
    }

    @Test
    fun reopeningAdoptsThePrefixRebuiltByWarmingAtTheSameCursor() = runTest {
        val baseline = checkpoint()
        val archived = row(id = "archived-event", seq = 36)
        val warmed = baseline.copy(rows = listOf(archived) + baseline.rows, replaced = true)
        val service = Service()
        val lease = openLease().apply { saveHistory(baseline, 100) }
        withHistoryModel(service, lease = lease) { model, _ ->
            val initial = model.openReady()
            model.openReady(CHAT_IN_PROJECT)
            lease.saveWarmedHistory(warmed, 200, lease.warmBaselineFor(CHAT_PERSONAL)) {
                model.state.thread?.id
            }

            model.open(thread())
            assertSame(initial.transcript, model.state.transcript)
            val published = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(baseline.cursor, service.requested.last())
            assertNotSame(initial.transcript, published.transcript)
            assertEquals(warmed.rows.map { it.id }, published.transcript?.messages?.map { it.id })
            assertEquals(baseline.cursor, published.confirmation?.cursor)
        }
    }

    @Test
    fun anInFlightCatchUpPublishesTheNewerStoredCursor() = runTest {
        val received = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val baseline = checkpoint()
        val older = row(id = "older-event", seq = 38)
        val newer = row(id = "newer-event", seq = 39)
        val service =
            Service().apply {
                rowsRead = { _, _ ->
                    received.complete(Unit)
                    release.await()
                    page(older)
                }
            }
        val lease = openLease().apply { saveHistory(baseline, 100) }
        withHistoryModel(service, lease = lease) { model, _ ->
            model.open(thread())
            received.await()
            val stored =
                baseline.copy(
                    rows = baseline.rows + listOf(older, newer),
                    cursor = HistoryCursor(newer.id, newer.seqId),
                )
            lease.saveHistory(stored, 200)
            release.complete(Unit)
            val published = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(stored.cursor, published.confirmation?.cursor)
            assertEquals(stored, model.checkpoint(CHAT_PERSONAL))
            assertEquals(stored, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun revisitingImmediatelyShowsTheConfirmedTimelineWhileCatchUpIsHeld() = runTest {
        val service = Service()
        val started = CompletableDeferred<HistoryCursor>()
        val response = CompletableDeferred<HistoryPage>()
        withHistoryModel(service) { model, _ ->
            val original = model.openReady()
            model.openReady(CHAT_IN_PROJECT)
            val read = service.rowsRead
            service.rowsRead = { id, cursor ->
                if (id == CHAT_PERSONAL) {
                    started.complete(cursor)
                    response.await()
                } else read(id, cursor)
            }

            model.open(thread())
            val revisited = model.state
            assertSame(original.transcript, revisited.transcript)
            assertEquals(ChatListSource.Cache, revisited.source)
            assertNull(revisited.confirmation)
            val visit = checkNotNull(model.beginVisit(CHAT_PERSONAL, revisited.generation))
            visit.confirmDisplayed(checkNotNull(original.confirmation))
            assertEquals(original.confirmation.cursor, started.await())
            assertEquals(0, service.markCount)

            response.completeExceptionally(IOException("history unavailable"))
            val failed = model.awaitPhase(HistoryPhase.Failed)
            assertSame(original.transcript, failed.transcript)
            assertNull(failed.confirmation)
            service.rowsRead = read
            val refreshed = model.refreshReady()
            assertEquals(revisited.generation, checkNotNull(refreshed.confirmation).generation)
            assertEquals(0, service.markCount)
        }
    }

    @Test
    fun onlyRecentAccessibleTimelinesAreRestoredImmediately() = runTest {
        val service = Service()
        val model =
            withHistoryModel(service) { model, lease ->
                for (id in listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, "third", "fourth", "fifth")) {
                    model.openReady(id)
                }
                model.open(thread())
                assertNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)
                val anchor = ConversationAnchor(HISTORY_LAST_EVENT, 28f)
                model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
                model.open(thread("fifth"))
                assertNotNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)
                model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
                assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
                model.open(thread())
                assertNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)

                model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
                assertEquals(anchor, model.restoreReadingAnchor(CHAT_PERSONAL))
                service.threadStatus = 403
                model.refresh()
                assertNull(model.awaitPhase(HistoryPhase.Missing).transcript)
                assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
                model.open(thread("fifth"))
                model.open(thread())
                assertEquals(HistoryPhase.Missing, model.state.phase)
                assertNull(model.state.transcript)
            }
        assertNull(model.state.transcript)
    }

    @Test
    fun heavyInactiveTimelinesAreEvictedAndReopenFromDisk() = runTest {
        val service =
            Service().apply {
                rowsRead = singlePageRowsRead { id ->
                    val size = if (id == "oversized") 12_000 else 3_000
                    HistoryEvent.decode(
                        historyEventWire(
                            thread = id,
                            payload = """{"content":"${"x".repeat(size)}"}""",
                        ),
                    )
                }
            }
        withHistoryModel(service, recentTimelineBudget = 24 * 1024L) { model, _ ->
            for (id in listOf("first", "second", "oversized")) model.openReady(id)
            model.open(thread("second"))
            assertNotNull(model.state.transcript)
            model.awaitPhase(HistoryPhase.Ready)

            model.open(thread("first"))
            assertNull(model.state.transcript)
            assertNotNull(model.uiState.first { it.transcript != null }.transcript)
            model.awaitPhase(HistoryPhase.Ready)

            model.open(thread("oversized"))
            assertNull(model.state.transcript)
            assertNotNull(model.uiState.first { it.transcript != null }.transcript)
        }
    }

    @Test
    fun failedDiskWriteKeepsConfirmedMessagesAndRetriesWithoutADataLossFallback() = runTest {
        val root = temporary.newFile()
        withHistoryModel(lease = openLease(cache(root))) { model, lease ->
            val unsaved = model.openReady()
            assertNull(lease.loadHistory(CHAT_PERSONAL))
            assertEquals(
                "**Native history** reply",
                unsaved.transcript!!.messages.single().blocks.single().text,
            )
            assertTrue(root.delete())
            assertTrue(root.mkdir())
            val repaired = model.refreshReady()
            assertEquals(unsaved.transcript, repaired.transcript)
            assertEquals(checkpoint().cursor, repaired.confirmation?.cursor)
            assertEquals(
                repaired.confirmation?.cursor,
                lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor,
            )
        }
    }

    @Test
    fun replacedConversationIgnoresLateUncancellableResults() = runTest {
        val held = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val service = Service()
        val readSingle = singlePageRowsRead { row(thread = it) }
        service.rowsRead = { id, cursor ->
            if (id == CHAT_PERSONAL)
                withContext(NonCancellable) {
                    started.complete(Unit)
                    held.await()
                }
            readSingle(id, cursor)
        }
        withHistoryModel(service) { model, _ ->
            model.open(thread())
            started.await()
            model.openReady(CHAT_IN_PROJECT)
            held.complete(Unit)
            runCurrent()
            assertEquals(CHAT_IN_PROJECT, model.state.thread!!.id)
            assertEquals(0, service.markCount)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ConversationHistoryReadStateTest : ConversationHistoryTestFixture() {
    private class Service(
        onThreadDetail: (suspend (String) -> ThreadDetail)? = null,
        onMarkRead:
            (suspend ConversationHistoryTestFixture.Service.(String, String?) -> ReadState)? =
            null,
    ) : ConversationHistoryTestFixture.Service(onThreadDetail, onMarkRead) {
        init {
            rowsRead = singlePageRowsRead {
                HistoryEvent.decode(historyEventWire(thread = it, type = "run.completed"))
            }
        }
    }

    private val completedRunRow
        get() = row(id = "completed-event", seq = 38, type = "run.completed", payload = "null")

    private fun newReplyRow(threadId: String) =
        row(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            53,
            threadId,
            type = "run.completed",
            payload = """{"content":"New reply"}""",
        )

    private suspend fun TestScope.withReadSession(
        service: ConversationHistoryService,
        preceding: () -> Job?,
        vararg gates: CompletableDeferred<Unit>,
        block: suspend (ConversationReadSession, HistoryConfirmation) -> Unit,
    ) {
        val expected =
            HistoryConfirmation(
                1,
                1,
                HistoryCursor(HISTORY_LAST_EVENT, 37),
                HistoryReadBoundary(HISTORY_LAST_EVENT, 37, CHAT_DATE),
            )
        val visit =
            ConversationReadSession(
                CHAT_PERSONAL,
                service,
                backgroundScope,
                { true },
                { expected },
                {},
                {},
                preceding,
                markRead = { id, confirmation ->
                    service.markRead(id, checkNotNull(confirmation.readBoundary).eventId)
                    true
                },
            )
        try {
            block(visit, expected)
        } finally {
            gates.forEach {
                val _ = it.complete(Unit)
            }
            visit.close()
        }
    }

    @Test
    fun delayedCacheAdoptionKeepsTheAgeAtTheStartOfTheHistoryRead() = runTest {
        val confirmedAt = 1_000_000L
        val lease = openLease().apply { saveHistory(checkpoint(), confirmedAt) }
        var now = confirmedAt + 600_000L
        val requested = CompletableDeferred<HistoryCursor>()
        val release = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                rowsRead = { _, cursor ->
                    requested.complete(cursor)
                    release.await()
                    emptyPage(cursor)
                }
            }
        withHistoryModel(
            service,
            lease = lease,
            wallMillis = { now },
            gates = listOf(release),
        ) { model, _ ->
            model.open(thread())
            // The clock crosses the boundary before the queued read can restore its cache.
            now += 1_000
            assertEquals(checkpoint().cursor, requested.await())
            val reading = model.state
            assertEquals(HistoryPhase.Loading, reading.phase)
            assertEquals(ChatListSource.Cache, reading.source)
            assertEquals("reply", reading.transcript?.messages?.single()?.blocks?.single()?.text)
            assertFalse(reading.refreshStartedStale)
            release.complete(Unit)
            assertFalse(model.awaitPhase(HistoryPhase.Ready).refreshStartedStale)
        }
    }

    @Test
    fun visibleReadEffectsAreSeparateFromLoadingAndThreadFailuresStayLocal() = runTest {
        val service = Service()
        val failures = mutableListOf<Exception>()
        var indicators = 0
        withHistoryModel(
            service,
            onFailure = { failures += it },
            onRead = { indicators++ },
        ) { model, _ ->
            model.openReady()
            assertEquals(0, service.markCount)
            assertEquals(CHAT_PERSONAL, model.state.thread!!.id)
            val visit = model.beginCurrentVisit()
            model.awaitPhase(HistoryPhase.Ready)
            runCurrent()
            assertEquals(0, service.markCount)
            visit.confirmCurrent(model)
            service.marked.await()
            runCurrent()
            assertEquals(1, service.markCount)
            assertEquals(1, indicators)
            visit.close()
            service.threadStatus = 404
            model.refresh()
            model.awaitPhase(HistoryPhase.Missing)
            assertNull(model.state.transcript)
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun deniedUsageKeepsLateThreadDetailsOutOfTheConversation() = runTest {
        val detailStarted = CompletableDeferred<Unit>()
        val releaseDetail = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                onThreadDetail = {
                    detailStarted.complete(Unit)
                    withContext(NonCancellable) { releaseDetail.await() }
                    ThreadDetail(CHAT_DATE)
                }
                rowsRead = { _, cursor ->
                    if (cursor.seqId == 0L) page(row(), completedRunRow) else emptyPage(cursor)
                }
            }
        withHistoryModel(
            service,
            runUsageService = { _, _ -> throw httpError(404) },
            gates = listOf(releaseDetail),
        ) { model, _ ->
            model.openReady()
            detailStarted.await()
            checkNotNull(model.runUsage).show(CHAT_PERSONAL, Any(), listOf(HISTORY_RUN))
            assertNull(model.awaitPhase(HistoryPhase.Missing).transcript)

            releaseDetail.complete(Unit)
            runCurrent()
            assertNull(model.state.detail)
            assertEquals(ChatReadPhase.Failed, model.state.detailPhase)
        }
    }

    @Test
    fun deniedUsageDropsQueuedHistoryAndDetailInvalidations() = runTest {
        val firstDetailStarted = CompletableDeferred<Unit>()
        val releaseDetail = CompletableDeferred<Unit>()
        val secondHistoryStarted = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        var detailCalls = 0
        var historyCalls = 0
        var blockHistoryRefresh = false
        val service =
            Service().apply {
                onThreadDetail = {
                    detailCalls++
                    if (detailCalls == 1) {
                        firstDetailStarted.complete(Unit)
                        releaseDetail.await()
                    }
                    ThreadDetail(CHAT_DATE)
                }
                rowsRead = { _, cursor ->
                    historyCalls++
                    if (blockHistoryRefresh) {
                        secondHistoryStarted.complete(Unit)
                        releaseHistory.await()
                        emptyPage(cursor)
                    } else if (cursor.seqId == 0L) {
                        page(row(), completedRunRow)
                    } else {
                        emptyPage(cursor)
                    }
                }
            }
        withHistoryModel(
            service,
            runUsageService = { _, _ -> throw httpError(404) },
            gates = listOf(releaseDetail, releaseHistory),
        ) { model, _ ->
            model.openReady()
            firstDetailStarted.await()
            val historyCallsBeforeRefresh = historyCalls
            blockHistoryRefresh = true
            model.refresh()
            secondHistoryStarted.await()
            // Queue both invalidations while reads are in flight, before usage confirms 404.
            model.invalidate(CHAT_PERSONAL)
            model.invalidateDetail(CHAT_PERSONAL)
            runCurrent()
            model.invalidate(CHAT_PERSONAL)
            runCurrent()

            checkNotNull(model.runUsage).show(CHAT_PERSONAL, Any(), listOf(HISTORY_RUN))
            model.awaitPhase(HistoryPhase.Missing)
            runCurrent()

            assertEquals(HistoryPhase.Missing, model.state.phase)
            assertEquals(ChatReadPhase.Failed, model.state.detailPhase)
            assertEquals(historyCallsBeforeRefresh + 1, historyCalls)
            assertEquals(1, detailCalls)
        }
    }

    @Test
    fun cachedRunSubscribesBeforeNetworkAndOldVisitCleanupCannotRetireItsReplacement() = runTest {
        val held = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                rowsRead = { _, cursor ->
                    held.await()
                    emptyPage(cursor)
                }
            }
        val lease = openLease().apply { saveHistory(checkpoint(), 100) }
        withHistoryModel(service, lease = lease, gates = listOf(held)) { model, _ ->
            val first = model.openVisit()
            model.uiState.first { it.source == ChatListSource.Cache }
            assertEquals(HISTORY_RUN, model.output.target.value?.runId)
            held.complete(Unit)
            model.awaitPhase(HistoryPhase.Ready)
            assertEquals(HISTORY_RUN, model.output.target.value?.runId)
            val second = model.beginCurrentVisit()
            val target = model.output.target.value
            assertEquals(ChatListSource.Network, model.state.source)
            model.endVisit(first)
            assertEquals(target, model.output.target.value)
            model.awaitPhase(HistoryPhase.Ready)
            assertEquals(target, model.output.target.value)
            service.rowsRead = singlePageRowsRead { row(thread = it) }
            model.openReady(CHAT_IN_PROJECT)
            assertNull(model.output.target.value)
            model.endVisit(second)
            assertNull(model.output.target.value)
            val third = model.beginCurrentVisit(CHAT_IN_PROJECT)
            assertEquals(CHAT_IN_PROJECT, model.output.target.value?.threadId)
            model.endVisit(third)
            assertNull(model.output.target.value)
        }
    }

    @Test
    fun reopeningUnchangedHistoryConfirmsReadStateClearedElsewhere() = runTest {
        var serverReadAt: String? = null
        val service =
            Service().apply {
                onThreadDetail = { ThreadDetail(serverReadAt) }
                onMarkRead = { _, _ ->
                    serverReadAt = CHAT_DATE
                    defaultMarkRead()
                }
            }
        withHistoryModel(service) { model, _ ->
            var visit = model.openReadyVisit()
            visit.confirmCurrent(model)
            service.marked.await()
            runCurrent()
            assertEquals(CHAT_DATE, serverReadAt)
            val previous = model.state

            visit.close()
            // The canonical mark-unread endpoint clears this without changing history rows.
            serverReadAt = null
            visit = model.beginCurrentVisit()
            val refreshed = model.awaitPhase(HistoryPhase.Ready)
            val previousConfirmation = checkNotNull(previous.confirmation)
            val newConfirmation = checkNotNull(refreshed.confirmation)
            assertSame(previous.transcript, refreshed.transcript)
            assertEquals(previousConfirmation.cursor, newConfirmation.cursor)
            assertTrue(newConfirmation.revision > previousConfirmation.revision)
            assertNull(serverReadAt)
            visit.confirmDisplayed(newConfirmation)
            runCurrent()
            assertEquals(CHAT_DATE, serverReadAt)
            assertEquals(2, service.markCount)
            visit.confirmCurrent(model)
            runCurrent()
            assertEquals(2, service.markCount)
        }
    }

    @Test
    fun aNewlyDisplayedCheckpointIsMarkedAfterAnOlderReadRequestCompletes() = runTest {
        val firstRead = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        val firstConfirmed = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                onMarkRead = { _, _ ->
                    markCount++
                    if (markCount == 1) {
                        firstRead.complete(Unit)
                        releaseRead.await()
                    }
                    ReadState(CHAT_DATE)
                }
            }
        withHistoryModel(
            service,
            onRead = { firstConfirmed.complete(Unit) },
            gates = listOf(releaseRead),
        ) { model, _ ->
            val visit = model.openReadyVisit()
            visit.confirmCurrent(model)
            firstRead.await()
            service.rowsRead = { id, _ -> page(newReplyRow(id)) }
            model.refreshReady()
            assertEquals(
                "New reply",
                model.state.transcript!!.messages.last().blocks.single().text,
            )
            visit.confirmCurrent(model)
            assertEquals(1, service.markCount)
            releaseRead.complete(Unit)
            firstConfirmed.await()
            runCurrent()
            assertEquals(2, service.markCount)
        }
    }

    @Test
    fun explicitUnreadWaitsForAcknowledgementAndStopsTheVisibleVisitOnly() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val explicitWrite = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                onMarkRead = { _, _ ->
                    started.complete(Unit)
                    release.await()
                    defaultMarkRead()
                }
            }
        withHistoryModel(
            service,
            precedingReadWrite = { if (started.isCompleted) explicitWrite else null },
            gates = listOf(release, explicitWrite),
        ) { model, _ ->
            val visit = model.openReadyVisit()
            visit.confirmCurrent(model)
            started.await()
            val stopped = checkNotNull(visit.pendingAutomaticRead)
            visit.stopAutomaticRead()
            assertFalse(stopped.isCompleted)

            val nextId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            service.rowsRead = { id, cursor ->
                if (cursor.seqId >= 53) emptyPage(cursor) else page(row(nextId, 53, id))
            }
            model.refreshReady()
            visit.confirmCurrent(model)
            release.complete(Unit)
            stopped.join()
            runCurrent()
            assertEquals(1, service.markCount)

            model.endVisit(visit)
            val next = model.beginCurrentVisit()
            model.awaitPhase(HistoryPhase.Ready)
            next.confirmCurrent(model)
            runCurrent()
            assertEquals(1, service.markCount)
            explicitWrite.complete(Unit)
            runCurrent()
            assertEquals(2, service.markCount)
        }
    }

    @Test
    fun staleReceiptsAndUncertainWritesWaitForNewConfirmation() = runTest {
        var failRead = true
        val service =
            Service().apply {
                onMarkRead = { _, _ ->
                    markCount++
                    if (failRead) throw httpError(503)
                    marked.complete(Unit)
                    ReadState(CHAT_DATE)
                }
            }
        val failures = mutableListOf<Exception>()
        withHistoryModel(service, onFailure = { failures += it }) { model, _ ->
            val visit = model.openReadyVisit()
            val previous = checkNotNull(model.state.confirmation)
            service.rowsRead = { id, cursor ->
                if (cursor.seqId < 53) page(newReplyRow(id)) else emptyPage(cursor)
            }
            model.refreshReady()
            visit.confirmDisplayed(previous)
            runCurrent()
            assertEquals(0, service.markCount)
            visit.confirmCurrent(model)
            visit.readState.first { it == HistoryReadState.Failed }
            runCurrent()
            assertEquals(1, service.markCount)
            visit.confirmCurrent(model)
            runCurrent()
            assertEquals(1, service.markCount)
            assertTrue(failures.isEmpty())
            failRead = false
            model.refreshReady()
            visit.confirmCurrent(model)
            service.marked.await()
            runCurrent()
            assertEquals(2, service.markCount)
            assertEquals(HistoryReadState.Confirmed, visit.readState.value)
        }
    }

    @Test
    fun automaticReadRetriesSafeConnectionFailuresButYieldsToANewerExplicitWrite() = runTest {
        val explicit = CompletableDeferred<Unit>()
        var preceding: Job? = null
        val service =
            Service().apply {
                onMarkRead = { _, _ ->
                    markCount++
                    throw ApiFailure.Network(
                        ConnectException("Read acknowledgement did not connect"),
                    )
                }
            }
        withReadSession(service, { preceding }, explicit) { visit, expected ->
            visit.confirmDisplayed(expected)
            runCurrent()
            assertEquals(1, service.markCount)
            assertNull(visit.pendingAutomaticRead)
            advance(2_999)
            assertEquals(1, service.markCount)
            advance(1)
            assertEquals(2, service.markCount)
            preceding = explicit
            advance(3_000)
            assertEquals(2, service.markCount)
            assertNull(visit.pendingAutomaticRead)
            assertEquals(HistoryReadState.Idle, visit.readState.value)
        }
    }

    @Test
    fun automaticReadYieldsToAnExplicitWriteRegisteredBeforeItsFirstSubmission() = runTest {
        val service = Service()
        val explicit = CompletableDeferred<Unit>()
        var preceding: Job? = null
        withReadSession(service, { preceding }, explicit) { visit, expected ->
            visit.confirmDisplayed(expected)
            preceding = explicit
            runCurrent()
            assertEquals(0, service.markCount)
            assertEquals(HistoryReadState.Idle, visit.readState.value)
        }
    }

    @Test
    fun aDisplayReceiptFromAnEarlierSelectionCannotConfirmTheReopenedThread() = runTest {
        val service = Service()
        withHistoryModel(service) { model, _ ->
            var visit = model.openReadyVisit()
            val previous = checkNotNull(model.state.confirmation)
            val earlierVisit = visit
            model.open(thread(CHAT_IN_PROJECT))
            visit = model.openReadyVisit()
            earlierVisit.confirmCurrent(model)
            visit.confirmDisplayed(previous)
            runCurrent()
            assertEquals(0, service.markCount)
            visit.confirmCurrent(model)
            service.marked.await()
            runCurrent()
            assertEquals(1, service.markCount)
        }
    }

    @Test
    fun aClosedVisitSettlesItsSubmissionBeforeTheReopenedVisitAcknowledges() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val firstReceipt = CompletableDeferred<Unit>()
        val nextStarted = CompletableDeferred<Unit>()
        val nextReceipt = CompletableDeferred<Unit>()
        var publications = 0
        val service =
            Service().apply {
                onMarkRead = { _, _ ->
                    markCount++
                    if (markCount == 1) {
                        firstStarted.complete(Unit)
                        firstReceipt.await()
                    } else {
                        nextStarted.complete(Unit)
                        nextReceipt.await()
                    }
                    ReadState(CHAT_DATE)
                }
            }
        withHistoryModel(
            service,
            onRead = { publications++ },
            gates = listOf(firstReceipt, nextReceipt),
        ) { model, _ ->
            val old = model.openReadyVisit()
            val transcript = model.state.transcript
            old.confirmCurrent(model)
            firstStarted.await()
            model.endVisit(old)
            val next = model.beginCurrentVisit()
            model.awaitPhase(HistoryPhase.Ready)
            assertEquals(transcript, model.state.transcript)
            val displayed = checkNotNull(model.state.confirmation)
            old.confirmDisplayed(displayed)
            next.confirmDisplayed(displayed)
            runCurrent()
            assertEquals(1, service.markCount)
            assertEquals(0, publications)
            assertEquals(HistoryReadState.Idle, next.readState.value)

            firstReceipt.complete(Unit)
            nextStarted.await()
            assertEquals(1, publications)
            assertEquals(2, service.markCount)
            assertEquals(HistoryReadState.Pending, next.readState.value)

            nextReceipt.complete(Unit)
            next.readState.first { it == HistoryReadState.Confirmed }
            runCurrent()
            assertEquals(2, publications)
        }
    }

    @Test
    fun conversationHistoryRefreshDetailRetriesTransientAndStopsOn403() = runTest {
        var detailAttempts = 0
        var denyDetail = false
        val service =
            Service(
                onThreadDetail = {
                    detailAttempts++
                    if (denyDetail) throw httpError(403)
                    when (detailAttempts) {
                        1 -> throw httpError(429, retryAfter = 2)
                        2 -> throw httpError(503)
                        else -> ThreadDetail(CHAT_DATE)
                    }
                },
            )
        withHistoryModel(service) { model, _ ->
            model.open(thread())
            runCurrent()
            assertEquals(1, detailAttempts)
            assertEquals(ChatReadPhase.Loading, model.state.detailPhase)

            advance(1_999)
            assertEquals(1, detailAttempts)
            advance(1)
            assertEquals(2, detailAttempts)

            advance(2_999)
            assertEquals(2, detailAttempts)
            advance(1)
            assertEquals(3, detailAttempts)
            assertEquals(ChatReadPhase.Ready, model.state.detailPhase)
            assertEquals(CHAT_DATE, model.state.detail?.lastReadAt)

            denyDetail = true
            model.refresh()
            model.awaitPhase(HistoryPhase.Missing)
            advance(5_000)
            assertEquals(4, detailAttempts)
            assertEquals(HistoryPhase.Missing, model.state.phase)
        }
    }
}

internal class ConversationHistoryProjectionTest {
    private fun row(
        id: String = HISTORY_LAST_EVENT,
        seq: Long = 37,
        thread: String = CHAT_PERSONAL,
        type: String = "output.message",
        payload: String = "{\"content\":\"reply\"}",
        revoke: String? = null,
    ) = historyRow(id, seq, thread, type, payload, revoke)

    private fun project(vararg events: HistoryEvent) =
        projectHistory(
            HistoryCheckpoint(
                CHAT_PERSONAL,
                events.toList(),
                HistoryCursor(events.last().id, events.last().seqId),
            ),
        )

    @Test
    fun projectionPreservesStructuredUnknownsRejectionsAndRevocation() {
        val input =
            row(
                "input",
                2,
                type = "input.prompt",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"hello"},{"type":"future","data":[null,7]}]}}""",
            )
        val rejected =
            row(
                "rejected",
                7,
                type = "input.rejected",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"rejected content"}]},"error":"Not admitted"}""",
                revoke = "input",
            )
        val stopped =
            row(seq = 17, type = "run.cancelled", payload = """{"error":"Stopped by user"}""")
        val result = project(input, rejected, stopped)
        assertEquals(listOf("rejected", HISTORY_LAST_EVENT), result.messages.map { it.id })
        assertTrue(result.messages.first().rejected)
        assertEquals(
            listOf(HistoryBlock(HistoryBlockKind.Text, "rejected content")),
            result.messages.first().blocks,
        )
        assertEquals(HistoryExecution.Cancelled, result.execution)
        assertEquals("run.cancelled", result.messages.last().status)
        val raw = project(input)
        assertEquals(HistoryBlockKind.Unsupported, raw.messages.single().blocks.last().kind)
        assertTrue(raw.messages.single().blocks.last().text.contains("future"))
        val terminal =
            row(seq = 17, type = "run.completed", payload = """{"content":"Final answer"}""")
        val budget =
            row(
                "budget",
                7,
                type = "input.budget",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"More budget"}]}}""",
            )
        val content = project(budget, terminal)
        assertEquals(listOf("Final answer"), content.messages.flatMap { it.blocks }.map { it.text })
        val usage = row(type = "usage.recorded", payload = """{"usage":{"futureMetric":5}}""")
        val usageOnly = project(usage)
        assertTrue(usageOnly.messages.isEmpty())
        assertEquals(setOf(usage.id), usageOnly.persistedIds)
        assertTrue(usage.archiveJson().contains("\"futureMetric\":5"))
    }

    @Test
    fun replyCopyPreservesTableCellAndRowBoundaries() {
        val table =
            "Outside\ttable\n\n| Evidence | Status |\n| --- | --- |\n" +
                "| `First\tsecond` | Checked |\n| Here&#13;&#10;there | |"
        assertEquals(
            "Outside\ttable\n\nEvidence\tStatus\nFirst second\tChecked\nHere there\t",
            conversationMarkdownForCopy(table, "Image"),
        )
        assertEquals(
            "Status\n\n",
            conversationMarkdownForCopy("| Status |\n| --- |\n| |\n| |", "Image"),
        )
    }

    @Test
    fun replyCopyUsesKnownStableTargetsAndLocalizedImageDescriptions() {
        val external = "https://example.com/evidence.png"
        val temporary = "$external?signature=temporary"
        val protected = "/artifacts/evidence01.png"
        val granted =
            listOf(external, temporary).associate {
                checkNotNull(inlineImageSource(it)) to "evidence.png"
            }
        val label = "图片"
        val source =
            "![]($external)\n\n![]($temporary)\n\n" +
                "[![Protected target]($external)]($protected)\n\n" +
                "[![Temporary target]($external)]($temporary)\n\n" +
                "[![]($protected)](https://example.com/notes)"
        assertEquals(
            "evidence.png [$external]\n\nevidence.png\n\nProtected target\n\nTemporary target\n\n$label",
            conversationMarkdownForCopy(source, label, granted),
        )
        assertEquals(
            "Protected target [${BuildConfig.WEB_ORIGIN.trimEnd('/')}$protected]",
            conversationMarkdownForCopy(
                "[![Protected target]($external)]($protected)",
                label,
                granted + (protected to "protected.png"),
            ),
        )
    }

    @Test
    fun artifactMarkdownIndexesNestedCodeAndGalleryTargetsInDocumentOrder() {
        val doc =
            ArtifactMarkdownDocument(
                "> ~~~kotlin\n> val number = 1\n> ~~~\n\n" +
                    "1. ![First](/artifacts/thumbnail1.png)\n" +
                    "2. [![Linked](/artifacts/thumbnail1.png)](https://example.org)\n\n" +
                    "| Chart |\n| --- |\n| ![Last](/artifacts/thumbnail1.png) |\n\n" +
                    "    indented block\n",
            )
        assertEquals(
            ConversationCodeSource("kotlin", "val number = 1\n", closed = true),
            doc.codeAt(ConversationCodeTarget("document", 0, "0/0")),
        )
        assertEquals(
            "indented block\n",
            doc.codeAt(ConversationCodeTarget("document", 0, "3"))?.text,
        )
        assertEquals(listOf("First", "Last"), doc.images.map { it.second.description })
        assertNotEquals(doc.images.first().first, doc.images.last().first)
    }
}

private fun historyRow(
    id: String = HISTORY_LAST_EVENT,
    seq: Long = 37,
    thread: String = CHAT_PERSONAL,
    type: String = "output.message",
    payload: String = "{\"content\":\"reply\"}",
    revoke: String? = null,
) = HistoryEvent.decode(historyEventWire(id, seq, thread, type, payload, revoke = revoke))

private fun emptyPage(cursor: HistoryCursor): HistoryPage = HistoryPage(emptyList(), cursor, false)

private fun httpError(status: Int, code: String? = null, retryAfter: Long? = null) =
    ApiFailure.Http(status, code, null, retryAfter)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun TestScope.advance(millis: Long) {
    advanceTimeBy(millis)
    runCurrent()
}

private val ConversationHistoryModel.state: ConversationUiState
    get() = uiState.value

private fun page(vararg events: HistoryEvent): HistoryPage =
    HistoryPage(
        events.toList(),
        HistoryCursor(events.last().id, events.last().seqId),
        false,
    )

private fun singlePageRowsRead(
    eventFor: (String) -> HistoryEvent,
): suspend (String, HistoryCursor) -> HistoryPage = { id, cursor ->
    if (cursor.seqId == 0L) page(eventFor(id)) else emptyPage(cursor)
}

private fun ChatListApiFixture.stubSnapshot() {
    historySnapshot = {
        jsonResponse(
            """{"url":"${server.url("/history-archive")}","expiresInSeconds":60,"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37}""",
        )
    }
}

private suspend fun assertIncompatible(message: String, block: suspend () -> Unit) {
    try {
        block()
        fail(message)
    } catch (_: ApiFailure.IncompatibleResponse) {}
}

private suspend fun ConversationHistoryModel.awaitPhase(
    phase: HistoryPhase,
): ConversationUiState = uiState.first { it.phase == phase }

private suspend fun ConversationHistoryModel.refreshReady(): ConversationUiState {
    refresh()
    return awaitPhase(HistoryPhase.Ready)
}

private fun ConversationReadSession.confirmCurrent(model: ConversationHistoryModel) =
    confirmDisplayed(checkNotNull(model.state.confirmation))
