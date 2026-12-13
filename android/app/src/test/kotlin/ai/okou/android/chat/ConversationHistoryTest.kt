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
import ai.okou.android.jsonResponse
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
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
    ) = HistoryEvent.decode(historyEventWire(id, seq, thread, type, payload, revoke = revoke))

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

    protected open class Service : TestChatService() {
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
            else HistoryPage(emptyList(), cursor, false)
        }

        override suspend fun threadDetail(threadId: String): ThreadDetail {
            threadStatus?.let { throw ApiFailure.Http(it, null, null, null) }
            return ThreadDetail(null)
        }

        override suspend fun historySnapshot(threadId: String): HistorySnapshot {
            threadStatus?.let { throw ApiFailure.Http(it, "CHAT_THREAD_NOT_FOUND", null, null) }
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)
        }

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            threadStatus?.let { throw ApiFailure.Http(it, "CHAT_THREAD_NOT_FOUND", null, null) }
            requested += cursor
            return rowsRead(threadId, cursor)
        }

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            markCount++
            marked.complete(Unit)
            return ReadState(CHAT_DATE)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ConversationFollowupCacheTest : ConversationHistoryTestFixture() {
    @Test
    fun followupCacheEvictsTheLeastRecentlyUsedThread() = runTest {
        val requests = mutableListOf<String>()
        val service =
            object : Service() {
                override suspend fun suggestFollowup(
                    threadId: String,
                    userEventId: String,
                ): ConversationFollowup {
                    requests += threadId
                    return ConversationFollowup("Review next steps", ConversationFollowupKind.Talk)
                }
            }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        suspend fun show(index: Int) {
            val id = java.util.UUID(0, index.toLong()).toString()
            model.open(thread(id))
            model.uiState.first { it.thread?.id == id && it.phase == HistoryPhase.Ready }
            val visit = checkNotNull(model.beginVisit(id, model.uiState.value.generation))
            visit.showFollowup("event")
            visit.followup.first { it?.followup != null }
            model.endVisit(visit)
        }
        try {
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
        } finally {
            model.close()
            lease.close()
        }
    }

    @Test
    fun cachesOnlyWithinTheAuthorizedWorkspaceChatAndEventAndEvictsOnDenial() = runTest {
        val requests = mutableListOf<Pair<String, String>>()
        val service =
            object : Service() {
                override suspend fun suggestFollowup(
                    threadId: String,
                    userEventId: String,
                ): ConversationFollowup {
                    requests += threadId to userEventId
                    return ConversationFollowup(
                        "Follow up in $threadId on $userEventId",
                        ConversationFollowupKind.Talk,
                    )
                }
            }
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
            open(thread(threadId))
            uiState.first { it.thread?.id == threadId && it.phase == HistoryPhase.Ready }
            val visit = checkNotNull(beginVisit(threadId, uiState.value.generation))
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
            val visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            visit.showFollowup("event-2")
            assertNotNull(visit.followup.value?.followup)
            service.threadStatus = 403
            model.refresh()
            model.uiState.first { it.phase == HistoryPhase.Missing }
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
            object : Service() {
                override suspend fun suggestFollowup(
                    threadId: String,
                    userEventId: String,
                ): ConversationFollowup? =
                    when (++requests) {
                        1 -> null
                        2 -> throw IOException("Follow-up request failed")
                        else -> suggestion
                    }
            }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            model.uiState.first { it.phase == HistoryPhase.Ready }
            for (expected in listOf(null, null, suggestion, suggestion)) {
                val visit =
                    checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
                visit.showFollowup(event)
                assertEquals(
                    ConversationFollowupResult(event, expected),
                    visit.followup.first { it != null },
                )
                model.endVisit(visit)
            }
            assertEquals(3, requests)
        } finally {
            model.close()
            lease.close()
        }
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
        val lease = store.open(identity) { true }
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
        val current = store.open(identity) { true }
        assertEquals(anchor, current.loadReadingAnchor("thread-1"))
        assertNull(current.loadReadingAnchor("thread-2"))
        assertEquals(anchor, current.loadReadingAnchor(CHAT_PERSONAL))
        current.deleteHistory(CHAT_PERSONAL)
        val reopened = store.open(identity) { true }
        assertNull(reopened.loadReadingAnchor(CHAT_PERSONAL))
        assertEquals(anchor, reopened.loadReadingAnchor("thread-1"))
    }

    @Test
    fun readingAnchorSurvivesReopenAndStaysScopedToAccountWorkspaceAndThread() = runTest {
        val directory = temporary.newFolder()
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        val original = cache(directory)
        original.open(identity) { true }.saveReadingAnchor(CHAT_PERSONAL, anchor)
        original.close()

        val reopened = cache(directory)
        assertNull(
            reopened
                .open(identity.copy(userId = "other-user")) { true }
                .loadReadingAnchor(CHAT_PERSONAL),
        )
        assertNull(
            reopened
                .open(identity.copy(workspaceId = "other-workspace")) { true }
                .loadReadingAnchor(CHAT_PERSONAL),
        )
        val lease = reopened.open(identity.copy(sessionId = "renewed")) { true }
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
                    throw ApiFailure.Http(503, null, null, 1L.takeIf { attempts.size == 1 })
                }
            }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            val visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.consecutiveReadFailures == 1 }
            val round = checkNotNull(model.uiState.value.readRound)
            val start = attempts.single()
            val retryWaits =
                listOf(1_000L, 3_000L, 3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 48_000L)
            for (interval in retryWaits) {
                advanceTimeBy(interval)
                runCurrent()
                assertTrue(round === model.uiState.value.readRound)
            }
            assertEquals(
                listOf(0L, 1_000L, 4_000L, 7_000L, 13_000L, 25_000L, 49_000L, 97_000L, 145_000L),
                attempts.map { it - start },
            )
            assertEquals(HistoryPhase.Loading, model.uiState.value.phase)
            model.endVisit(visit)
            advanceTimeBy(96_000)
            runCurrent()
            assertEquals(9, attempts.size)
            assertNull(model.uiState.value.readRound)
        } finally {
            model.close()
            lease.close()
        }
    }

    @Test
    fun interruptedSignedHistoryArchiveRecoversAndHonorsRetryAfter() = runTest {
        ChatListApiFixture().use { fixture ->
            val archiveBody = "${historyEventWire()}\n"
            fixture.historySnapshot = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/history-archive")}","expiresInSeconds":60,"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37}""",
                )
            }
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
            val lease = cache().open(fixture.identity) { true }
            val model =
                ConversationHistoryModel(
                    service,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            try {
                model.open(thread())
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
                val interrupted =
                    model.uiState.first {
                        it.phase != HistoryPhase.Loading || it.consecutiveReadFailures > 0
                    }
                assertEquals(HistoryPhase.Loading, interrupted.phase)
                assertEquals(1, interrupted.consecutiveReadFailures)
                assertNull(interrupted.transcript)

                fixture.historyArchive = {
                    MockResponse().setResponseCode(429).addHeader("Retry-After", "12")
                }
                advanceTimeBy(3_000)
                runCurrent()
                val throttled =
                    model.uiState.first {
                        it.phase != HistoryPhase.Loading || it.consecutiveReadFailures == 2
                    }
                assertEquals(HistoryPhase.Loading, throttled.phase)
                assertEquals(2, throttled.consecutiveReadFailures)

                fixture.historyArchive = {
                    MockResponse().setResponseCode(503).addHeader("Retry-After", "-1")
                }
                advanceTimeBy(11_999)
                assertEquals(listOf(0L, 3_000L), snapshotStarts)
                advanceTimeBy(1)
                runCurrent()
                val invalidDelay =
                    model.uiState.first {
                        it.phase != HistoryPhase.Loading || it.consecutiveReadFailures == 3
                    }
                assertEquals(HistoryPhase.Loading, invalidDelay.phase)
                assertEquals(3, invalidDelay.consecutiveReadFailures)

                fixture.historyArchive = { MockResponse().setBody(archiveBody) }
                advanceTimeBy(2_999)
                assertEquals(listOf(0L, 3_000L, 15_000L), snapshotStarts)
                advanceTimeBy(1)
                runCurrent()
                val loaded = model.uiState.first { it.phase != HistoryPhase.Loading }
                assertEquals(HistoryPhase.Ready, loaded.phase)
                assertEquals(0, loaded.consecutiveReadFailures)
                assertEquals(HISTORY_LAST_EVENT, loaded.transcript?.messages?.single()?.id)
                assertEquals(listOf(0L, 3_000L, 15_000L, 18_000L), snapshotStarts)
                assertEquals(
                    HistoryCursor(HISTORY_LAST_EVENT, 37),
                    lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor,
                )
            } finally {
                model.close()
                lease.close()
            }
        }
    }

    @Test
    fun actualGzipNdjsonTransportAndCanonicalPairedTailDoNotLeakApiCredentials() = runTest {
        ChatListApiFixture().use { fixture ->
            val wire = historyEventWire()
            fixture.historySnapshot = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/history-archive")}","expiresInSeconds":60,"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37}""",
                )
            }
            fixture.historyArchive = {
                val compressed = Buffer()
                GzipSink(compressed).buffer().use { it.writeUtf8("$wire\n") }
                MockResponse().setHeader("Content-Encoding", "gzip").setBody(compressed)
            }
            val result = ConversationHistorySync(fixture.service).synchronize(CHAT_PERSONAL, null)
            assertEquals(listOf(HISTORY_LAST_EVENT), result.rows.map { it.id })
            assertEquals(HistoryCursor(HISTORY_LAST_EVENT, 37), result.cursor)
            val requests = List(4) { fixture.server.takeRequest() }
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
            fixture.historySnapshot = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/history-archive")}","expiresInSeconds":60,"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37}""",
                )
            }
            fixture.historyArchive = { MockResponse().setBody("$wire\n") }
            val checkpoint =
                ConversationHistorySync(fixture.service).synchronize(CHAT_PERSONAL, null)
            val root = temporary.newFolder()
            val first = cache(root)
            first.open(fixture.identity) { true }.saveHistory(checkpoint, 100)
            first.close()
            val restored =
                checkNotNull(cache(root).open(fixture.identity) { true }.loadHistory(CHAT_PERSONAL))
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
            service.rowsRead = { id, cursor ->
                if (expired) {
                    expired = false
                    throw ApiFailure.Http(410, null, null, null)
                }
                if (cursor.seqId == 0L)
                    HistoryPage(
                        listOf(row(thread = id)),
                        HistoryCursor(HISTORY_LAST_EVENT, 37),
                        false,
                    )
                else HistoryPage(emptyList(), cursor, false)
            }
            assertTrue(
                ConversationHistorySync(service).synchronize(CHAT_PERSONAL, checkpoint()).replaced,
            )
            service.rowsRead = { _, _ -> throw ApiFailure.Http(410, null, null, null) }
            try {
                ConversationHistorySync(service).synchronize(CHAT_PERSONAL, null)
                fail("An immediately expired snapshot is invalid")
            } catch (_: ApiFailure.IncompatibleResponse) {}
            service.rowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, true) }
            try {
                ConversationHistorySync(service).synchronize(CHAT_PERSONAL, checkpoint())
                fail("No-progress page must fail")
            } catch (_: ApiFailure.IncompatibleResponse) {}
            service.rowsRead = { _, _ ->
                HistoryPage(
                    listOf(row(thread = CHAT_IN_PROJECT)),
                    HistoryCursor(HISTORY_LAST_EVENT, 37),
                    false,
                )
            }
            try {
                ConversationHistorySync(service).synchronize(CHAT_PERSONAL, null)
                fail("Wrong-thread data must fail")
            } catch (_: ApiFailure.IncompatibleResponse) {}
        }

    @Test
    fun historyUsesRealDiskReopenAndRetiredWorkspaceCannotReadIt() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val lease = store.open(identity) { true }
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
        val current = reopened.open(identity.copy(sessionId = "renewed")) { true }
        assertEquals(value, current.loadHistory(CHAT_PERSONAL)!!.checkpoint)
        val other = reopened.open(identity.copy(userId = "another")) { true }
        assertNull(other.loadHistory(CHAT_PERSONAL))
        try {
            current.saveHistory(value, 200)
            fail("Retired lease cannot write")
        } catch (_: kotlinx.coroutines.CancellationException) {}
        val revoked = reopened.open(identity.copy(authorizationScope = "changed")) { true }
        assertNull(revoked.loadHistory(CHAT_PERSONAL))
    }

    @Test
    fun exactReceiptsReuseCommittedRowsAndRequireReloadAfterARebuiltPrefix() = runTest {
        val lease = cache().open(identity) { true }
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
        val lease = cache().open(identity) { true }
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
        val lease = cache().open(identity) { true }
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
        val lease = cache().open(identity) { true }
        lease.saveHistory(baseline, 100)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            assertEquals(baseline.cursor, started.await())
            val cached = model.uiState.value
            val transcript = checkNotNull(cached.transcript)
            assertEquals(ChatListSource.Cache, cached.source)
            assertNull(cached.confirmation)

            response.complete(HistoryPage(emptyList(), baseline.cursor, false))
            val unchanged = model.uiState.first { it.phase == HistoryPhase.Ready }
            assertSame(transcript, unchanged.transcript)
            assertEquals(ChatListSource.Network, unchanged.source)
            assertEquals(baseline.cursor, unchanged.confirmation?.cursor)

            val added = row(id = "tail-event", seq = 38)
            val cursor = HistoryCursor(added.id, added.seqId)
            service.rowsRead = { _, _ -> HistoryPage(listOf(added), cursor, false) }
            model.refresh()
            val changed = model.uiState.first { it.phase == HistoryPhase.Ready }
            assertNotSame(transcript, changed.transcript)
            assertEquals(
                listOf(HISTORY_LAST_EVENT, added.id),
                changed.transcript?.messages?.map { it.id },
            )
            assertEquals(cursor, changed.confirmation?.cursor)
        } finally {
            model.close()
            lease.close()
        }
    }

    @Test
    fun reopeningAdoptsThePrefixRebuiltByWarmingAtTheSameCursor() = runTest {
        val baseline = checkpoint()
        val archived = row(id = "archived-event", seq = 36)
        val warmed = baseline.copy(rows = listOf(archived) + baseline.rows, replaced = true)
        val service = Service()
        val lease = cache().open(identity) { true }
        lease.saveHistory(baseline, 100)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            val initial = model.uiState.first { it.phase == HistoryPhase.Ready }
            model.open(thread(CHAT_IN_PROJECT))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            lease.saveWarmedHistory(warmed, 200, lease.warmBaselineFor(CHAT_PERSONAL)) {
                model.uiState.value.thread?.id
            }

            model.open(thread())
            assertSame(initial.transcript, model.uiState.value.transcript)
            val published = model.uiState.first { it.phase == HistoryPhase.Ready }
            assertEquals(baseline.cursor, service.requested.last())
            assertNotSame(initial.transcript, published.transcript)
            assertEquals(warmed.rows.map { it.id }, published.transcript?.messages?.map { it.id })
            assertEquals(baseline.cursor, published.confirmation?.cursor)
        } finally {
            model.close()
            lease.close()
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
                    HistoryPage(listOf(older), HistoryCursor(older.id, older.seqId), false)
                }
            }
        val lease = cache().open(identity) { true }
        lease.saveHistory(baseline, 100)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            received.await()
            val stored =
                baseline.copy(
                    rows = baseline.rows + listOf(older, newer),
                    cursor = HistoryCursor(newer.id, newer.seqId),
                )
            lease.saveHistory(stored, 200)
            release.complete(Unit)
            val published = model.uiState.first { it.phase == HistoryPhase.Ready }
            assertEquals(stored.cursor, published.confirmation?.cursor)
            assertEquals(stored, model.checkpoint(CHAT_PERSONAL))
            assertEquals(stored, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        } finally {
            model.close()
            lease.close()
        }
    }

    @Test
    fun revisitingImmediatelyShowsTheConfirmedTimelineWhileCatchUpIsHeld() = runTest {
        val lease = cache().open(identity) { true }
        val service = Service()
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        val started = CompletableDeferred<HistoryCursor>()
        val response = CompletableDeferred<HistoryPage>()
        try {
            model.open(thread())
            val original = model.uiState.first { it.phase == HistoryPhase.Ready }
            model.open(thread(CHAT_IN_PROJECT))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            val read = service.rowsRead
            service.rowsRead = { id, cursor ->
                if (id == CHAT_PERSONAL) {
                    started.complete(cursor)
                    response.await()
                } else read(id, cursor)
            }

            model.open(thread())
            val revisited = model.uiState.value
            assertSame(original.transcript, revisited.transcript)
            assertEquals(ChatListSource.Cache, revisited.source)
            assertNull(revisited.confirmation)
            val visit = checkNotNull(model.beginVisit(CHAT_PERSONAL, revisited.generation))
            visit.confirmDisplayed(checkNotNull(original.confirmation))
            assertEquals(original.confirmation.cursor, started.await())
            assertEquals(0, service.markCount)

            response.completeExceptionally(IOException("history unavailable"))
            val failed = model.uiState.first { it.phase == HistoryPhase.Failed }
            assertSame(original.transcript, failed.transcript)
            assertNull(failed.confirmation)
            service.rowsRead = read
            model.refresh()
            val refreshed = model.uiState.first { it.phase == HistoryPhase.Ready }
            assertEquals(revisited.generation, checkNotNull(refreshed.confirmation).generation)
            assertEquals(0, service.markCount)
        } finally {
            model.close()
            lease.close()
        }
    }

    @Test
    fun onlyRecentAccessibleTimelinesAreRestoredImmediately() = runTest {
        val lease = cache().open(identity) { true }
        val service = Service()
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            for (id in listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, "third", "fourth", "fifth")) {
                model.open(thread(id))
                model.uiState.first { it.phase == HistoryPhase.Ready }
                if (id == "fourth") {
                    val preview = checkNotNull(model.peekCachedConversation(CHAT_PERSONAL))
                    assertEquals(CHAT_PERSONAL, preview.thread?.id)
                    assertNotNull(preview.transcript)
                    assertNull(preview.confirmation)
                    assertNull(preview.cachedConfirmation)
                    assertEquals("fourth", model.uiState.value.thread?.id)
                }
            }
            assertNull(model.peekCachedConversation(CHAT_PERSONAL))
            model.open(thread())
            assertNull(model.uiState.value.transcript)
            model.uiState.first { it.phase == HistoryPhase.Ready }
            val anchor = ConversationAnchor(HISTORY_LAST_EVENT, 28f)
            model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
            model.open(thread("fifth"))
            assertNotNull(model.uiState.value.transcript)
            model.uiState.first { it.phase == HistoryPhase.Ready }
            model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
            assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
            assertNull(model.peekCachedConversation(CHAT_PERSONAL))
            model.open(thread())
            assertNull(model.uiState.value.transcript)
            model.uiState.first { it.phase == HistoryPhase.Ready }

            model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
            assertEquals(anchor, model.restoreReadingAnchor(CHAT_PERSONAL))
            service.threadStatus = 403
            model.refresh()
            assertNull(model.uiState.first { it.phase == HistoryPhase.Missing }.transcript)
            assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
            model.open(thread("fifth"))
            model.open(thread())
            assertEquals(HistoryPhase.Missing, model.uiState.value.phase)
            assertNull(model.uiState.value.transcript)
        } finally {
            model.close()
            lease.close()
        }
        assertNull(model.uiState.value.transcript)
    }

    @Test
    fun heavyInactiveTimelinesAreEvictedAndReopenFromDisk() = runTest {
        val lease = cache().open(identity) { true }
        val service =
            Service().apply {
                rowsRead = { id, cursor ->
                    if (cursor.seqId != 0L) HistoryPage(emptyList(), cursor, false)
                    else {
                        val size = if (id == "oversized") 12_000 else 3_000
                        val row =
                            HistoryEvent.decode(
                                historyEventWire(
                                    thread = id,
                                    payload = """{"content":"${"x".repeat(size)}"}""",
                                ),
                            )
                        HistoryPage(listOf(row), HistoryCursor(row.id, row.seqId), false)
                    }
                }
            }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
                recentTimelineBudget = 24 * 1024L,
            )
        try {
            for (id in listOf("first", "second", "oversized")) {
                model.open(thread(id))
                model.uiState.first { it.phase == HistoryPhase.Ready }
            }
            model.open(thread("second"))
            assertNotNull(model.uiState.value.transcript)
            model.uiState.first { it.phase == HistoryPhase.Ready }

            model.open(thread("first"))
            assertNull(model.uiState.value.transcript)
            assertNotNull(model.uiState.first { it.transcript != null }.transcript)
            model.uiState.first { it.phase == HistoryPhase.Ready }

            model.open(thread("oversized"))
            assertNull(model.uiState.value.transcript)
            assertNotNull(model.uiState.first { it.transcript != null }.transcript)
        } finally {
            model.close()
            lease.close()
        }
    }

    @Test
    fun failedDiskWriteKeepsConfirmedMessagesAndRetriesWithoutADataLossFallback() = runTest {
        val root = temporary.newFile()
        val lease = cache(root).open(identity) { true }
        val service = Service()
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        model.open(thread())
        val unsaved = model.uiState.first { it.phase == HistoryPhase.Ready }
        assertNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(
            "**Native history** reply",
            unsaved.transcript!!.messages.single().blocks.single().text,
        )
        assertTrue(root.delete())
        assertTrue(root.mkdir())
        model.refresh()
        val repaired = model.uiState.first { it.phase == HistoryPhase.Ready }
        assertEquals(unsaved.transcript, repaired.transcript)
        assertEquals(checkpoint().cursor, repaired.confirmation?.cursor)
        assertEquals(
            repaired.confirmation?.cursor,
            lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor,
        )
        model.close()
        lease.close()
    }

    @Test
    fun replacedConversationIgnoresLateUncancellableResults() = runTest {
        val held = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val service = Service()
        service.rowsRead = { id, cursor ->
            if (id == CHAT_PERSONAL)
                withContext(NonCancellable) {
                    started.complete(Unit)
                    held.await()
                }
            if (cursor.seqId == 0L)
                HistoryPage(listOf(row(thread = id)), HistoryCursor(HISTORY_LAST_EVENT, 37), false)
            else HistoryPage(emptyList(), cursor, false)
        }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        model.open(thread())
        started.await()
        model.open(thread(CHAT_IN_PROJECT))
        model.uiState.first { it.phase == HistoryPhase.Ready }
        held.complete(Unit)
        runCurrent()
        assertEquals(CHAT_IN_PROJECT, model.uiState.value.thread!!.id)
        assertEquals(0, service.markCount)
        model.close()
        lease.close()
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ConversationHistoryReadStateTest : ConversationHistoryTestFixture() {
    private open class Service : ConversationHistoryTestFixture.Service() {
        init {
            rowsRead = { id, cursor ->
                if (cursor.seqId == 0L)
                    HistoryPage(
                        listOf(
                            HistoryEvent.decode(
                                historyEventWire(thread = id, type = "run.completed"),
                            ),
                        ),
                        HistoryCursor(HISTORY_LAST_EVENT, 37),
                        false,
                    )
                else HistoryPage(emptyList(), cursor, false)
            }
        }
    }

    @Test
    fun delayedCacheAdoptionKeepsTheAgeAtTheStartOfTheHistoryRead() = runTest {
        val lease = cache().open(identity) { true }
        val confirmedAt = 1_000_000L
        lease.saveHistory(checkpoint(), confirmedAt)
        var now = confirmedAt + 600_000L
        val requested = CompletableDeferred<HistoryCursor>()
        val release = CompletableDeferred<Unit>()
        val service = Service()
        service.rowsRead = { _, cursor ->
            requested.complete(cursor)
            release.await()
            HistoryPage(emptyList(), cursor, false)
        }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
                wallMillis = { now },
            )
        try {
            model.open(thread())
            // The clock crosses the boundary before the queued read can restore its cache.
            now += 1_000
            assertEquals(checkpoint().cursor, requested.await())
            val reading = model.uiState.value
            assertEquals(HistoryPhase.Loading, reading.phase)
            assertEquals(ChatListSource.Cache, reading.source)
            assertEquals("reply", reading.transcript?.messages?.single()?.blocks?.single()?.text)
            assertFalse(reading.refreshStartedStale)
            release.complete(Unit)
            assertFalse(model.uiState.first { it.phase == HistoryPhase.Ready }.refreshStartedStale)
        } finally {
            release.complete(Unit)
            model.close()
            lease.close()
        }
    }

    @Test
    fun visibleReadEffectsAreSeparateFromLoadingAndThreadFailuresStayLocal() = runTest {
        val service = Service()
        val lease = cache().open(identity) { true }
        val failures = mutableListOf<Exception>()
        var indicators = 0
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                { failures += it },
                { indicators++ },
                StandardTestDispatcher(testScheduler),
            )
        model.open(thread())
        model.uiState.first { it.phase == HistoryPhase.Ready }
        assertEquals(0, service.markCount)
        assertEquals(CHAT_PERSONAL, model.uiState.value.thread!!.id)
        val visit = checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
        model.uiState.first { it.phase == HistoryPhase.Ready }
        runCurrent()
        assertEquals(0, service.markCount)
        visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
        service.marked.await()
        runCurrent()
        assertEquals(1, service.markCount)
        assertEquals(1, indicators)
        visit.close()
        service.threadStatus = 404
        model.refresh()
        model.uiState.first { it.phase == HistoryPhase.Missing }
        assertNull(model.uiState.value.transcript)
        assertTrue(failures.isEmpty())
        model.close()
        lease.close()
    }

    @Test
    fun deniedUsageKeepsLateThreadDetailsOutOfTheConversation() = runTest {
        val detailStarted = CompletableDeferred<Unit>()
        val releaseDetail = CompletableDeferred<Unit>()
        val completed =
            row(id = "completed-event", seq = 38, type = "run.completed", payload = "null")
        val service =
            object : Service() {
                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    detailStarted.complete(Unit)
                    withContext(NonCancellable) { releaseDetail.await() }
                    return ThreadDetail(CHAT_DATE)
                }
            }
        service.rowsRead = { _, cursor ->
            if (cursor.seqId == 0L)
                HistoryPage(listOf(row(), completed), HistoryCursor(completed.id, 38), false)
            else HistoryPage(emptyList(), cursor, false)
        }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
                runUsageService = { _, _ -> throw ApiFailure.Http(404, null, null, null) },
            )
        try {
            model.open(thread())
            model.uiState.first { it.phase == HistoryPhase.Ready }
            detailStarted.await()
            checkNotNull(model.runUsage).show(CHAT_PERSONAL, Any(), listOf(HISTORY_RUN))
            val denied = model.uiState.first { it.phase == HistoryPhase.Missing }
            assertNull(denied.transcript)

            releaseDetail.complete(Unit)
            runCurrent()
            assertNull(model.uiState.value.detail)
            assertEquals(ChatReadPhase.Failed, model.uiState.value.detailPhase)
        } finally {
            releaseDetail.complete(Unit)
            model.close()
            lease.close()
        }
    }

    @Test
    fun deniedUsageDropsQueuedHistoryAndDetailInvalidations() = runTest {
        val firstDetailStarted = CompletableDeferred<Unit>()
        val releaseDetail = CompletableDeferred<Unit>()
        val secondHistoryStarted = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        val completed =
            row(id = "completed-event", seq = 38, type = "run.completed", payload = "null")
        var detailCalls = 0
        var historyCalls = 0
        var blockHistoryRefresh = false
        val service =
            object : Service() {
                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    detailCalls++
                    if (detailCalls == 1) {
                        firstDetailStarted.complete(Unit)
                        releaseDetail.await()
                    }
                    return ThreadDetail(CHAT_DATE)
                }
            }
        service.rowsRead = { _, cursor ->
            historyCalls++
            if (blockHistoryRefresh) {
                secondHistoryStarted.complete(Unit)
                releaseHistory.await()
                HistoryPage(emptyList(), cursor, false)
            } else if (cursor.seqId == 0L) {
                HistoryPage(listOf(row(), completed), HistoryCursor(completed.id, 38), false)
            } else {
                HistoryPage(emptyList(), cursor, false)
            }
        }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
                runUsageService = { _, _ -> throw ApiFailure.Http(404, null, null, null) },
            )
        try {
            model.open(thread())
            model.uiState.first { it.phase == HistoryPhase.Ready }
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
            model.uiState.first { it.phase == HistoryPhase.Missing }
            runCurrent()

            assertEquals(HistoryPhase.Missing, model.uiState.value.phase)
            assertEquals(ChatReadPhase.Failed, model.uiState.value.detailPhase)
            assertEquals(historyCallsBeforeRefresh + 1, historyCalls)
            assertEquals(1, detailCalls)
        } finally {
            releaseDetail.complete(Unit)
            releaseHistory.complete(Unit)
            model.close()
            lease.close()
        }
    }

    @Test
    fun cachedRunSubscribesBeforeNetworkAndOldVisitCleanupCannotRetireItsReplacement() = runTest {
        val held = CompletableDeferred<Unit>()
        val service = Service()
        service.rowsRead = { _, cursor ->
            held.await()
            HistoryPage(emptyList(), cursor, false)
        }
        val lease = cache().open(identity) { true }
        lease.saveHistory(checkpoint(), 100)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            val first =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.source == ChatListSource.Cache }
            assertEquals(HISTORY_RUN, model.output.target.value?.runId)
            held.complete(Unit)
            model.uiState.first { it.phase == HistoryPhase.Ready }
            assertEquals(HISTORY_RUN, model.output.target.value?.runId)
            val second =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            val target = model.output.target.value
            assertEquals(ChatListSource.Network, model.uiState.value.source)
            model.endVisit(first)
            assertEquals(target, model.output.target.value)
            model.uiState.first { it.phase == HistoryPhase.Ready }
            assertEquals(target, model.output.target.value)
            service.rowsRead = { id, cursor ->
                if (cursor.seqId == 0L)
                    HistoryPage(
                        listOf(row(thread = id)),
                        HistoryCursor(HISTORY_LAST_EVENT, 37),
                        false,
                    )
                else HistoryPage(emptyList(), cursor, false)
            }
            model.open(thread(CHAT_IN_PROJECT))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            assertNull(model.output.target.value)
            model.endVisit(second)
            assertNull(model.output.target.value)
            val third =
                checkNotNull(model.beginVisit(CHAT_IN_PROJECT, model.uiState.value.generation))
            assertEquals(CHAT_IN_PROJECT, model.output.target.value?.threadId)
            model.endVisit(third)
            assertNull(model.output.target.value)
        } finally {
            held.complete(Unit)
            model.close()
            lease.close()
        }
    }

    @Test
    fun reopeningUnchangedHistoryConfirmsReadStateClearedElsewhere() = runTest {
        var serverReadAt: String? = null
        val service =
            object : Service() {
                override suspend fun threadDetail(threadId: String) = ThreadDetail(serverReadAt)

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    serverReadAt = CHAT_DATE
                    return super.markRead(threadId, throughEventId)
                }
            }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            var visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            service.marked.await()
            runCurrent()
            assertEquals(CHAT_DATE, serverReadAt)
            val previous = model.uiState.value

            visit.close()
            // The canonical mark-unread endpoint clears this without changing history rows.
            serverReadAt = null
            visit = checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            val refreshed = model.uiState.first { it.phase == HistoryPhase.Ready }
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
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            runCurrent()
            assertEquals(2, service.markCount)
        } finally {
            model.close()
            lease.close()
        }
    }

    @Test
    fun aNewlyDisplayedCheckpointIsMarkedAfterAnOlderReadRequestCompletes() = runTest {
        val firstRead = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        val firstConfirmed = CompletableDeferred<Unit>()
        val service =
            object : Service() {
                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    markCount++
                    if (markCount == 1) {
                        firstRead.complete(Unit)
                        releaseRead.await()
                    }
                    return ReadState(CHAT_DATE)
                }
            }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                { firstConfirmed.complete(Unit) },
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            val visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            firstRead.await()
            val nextId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            service.rowsRead = { id, _ ->
                HistoryPage(
                    listOf(
                        row(
                            nextId,
                            53,
                            id,
                            type = "run.completed",
                            payload = """{"content":"New reply"}""",
                        ),
                    ),
                    HistoryCursor(nextId, 53),
                    false,
                )
            }
            model.refresh()
            model.uiState.first { it.phase == HistoryPhase.Ready }
            assertEquals(
                "New reply",
                model.uiState.value.transcript!!.messages.last().blocks.single().text,
            )
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            assertEquals(1, service.markCount)
            releaseRead.complete(Unit)
            firstConfirmed.await()
            runCurrent()
            assertEquals(2, service.markCount)
        } finally {
            releaseRead.complete(Unit)
            model.close()
            lease.close()
        }
    }

    @Test
    fun explicitUnreadWaitsForAcknowledgementAndStopsTheVisibleVisitOnly() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val explicitWrite = CompletableDeferred<Unit>()
        val service =
            object : Service() {
                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    started.complete(Unit)
                    release.await()
                    return super.markRead(threadId, throughEventId)
                }
            }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
                precedingReadWrite = { if (started.isCompleted) explicitWrite else null },
            )
        try {
            model.open(thread())
            val visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            started.await()
            val stopped = checkNotNull(visit.pendingAutomaticRead)
            visit.stopAutomaticRead()
            assertFalse(stopped.isCompleted)

            val nextId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            service.rowsRead = { id, cursor ->
                if (cursor.seqId >= 53) HistoryPage(emptyList(), cursor, false)
                else HistoryPage(listOf(row(nextId, 53, id)), HistoryCursor(nextId, 53), false)
            }
            model.refresh()
            model.uiState.first { it.phase == HistoryPhase.Ready }
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            release.complete(Unit)
            stopped.join()
            runCurrent()
            assertEquals(1, service.markCount)

            model.endVisit(visit)
            val next = checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            next.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            runCurrent()
            assertEquals(1, service.markCount)
            explicitWrite.complete(Unit)
            runCurrent()
            assertEquals(2, service.markCount)
        } finally {
            release.complete(Unit)
            explicitWrite.complete(Unit)
            model.close()
            lease.close()
        }
    }

    @Test
    fun staleReceiptsAndUncertainWritesWaitForNewConfirmation() = runTest {
        var failRead = true
        val service =
            object : Service() {
                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    markCount++
                    if (failRead) throw ApiFailure.Http(503, null, null, null)
                    marked.complete(Unit)
                    return ReadState(CHAT_DATE)
                }
            }
        val lease = cache().open(identity) { true }
        val failures = mutableListOf<Exception>()
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                { failures += it },
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            val visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            val previous = checkNotNull(model.uiState.value.confirmation)
            val nextId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            service.rowsRead = { id, cursor ->
                if (cursor.seqId < 53)
                    HistoryPage(
                        listOf(
                            row(
                                nextId,
                                53,
                                id,
                                type = "run.completed",
                                payload = """{"content":"New reply"}""",
                            ),
                        ),
                        HistoryCursor(nextId, 53),
                        false,
                    )
                else HistoryPage(emptyList(), cursor, false)
            }
            model.refresh()
            model.uiState.first { it.phase == HistoryPhase.Ready }
            visit.confirmDisplayed(previous)
            runCurrent()
            assertEquals(0, service.markCount)
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            visit.readState.first { it == HistoryReadState.Failed }
            runCurrent()
            assertEquals(1, service.markCount)
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            runCurrent()
            assertEquals(1, service.markCount)
            assertTrue(failures.isEmpty())
            failRead = false
            model.refresh()
            model.uiState.first { it.phase == HistoryPhase.Ready }
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            service.marked.await()
            runCurrent()
            assertEquals(2, service.markCount)
            assertEquals(HistoryReadState.Confirmed, visit.readState.value)
        } finally {
            model.close()
            lease.close()
        }
    }

    @Test
    fun automaticReadRetriesSafeConnectionFailuresButYieldsToANewerExplicitWrite() = runTest {
        val explicit = CompletableDeferred<Unit>()
        val expected =
            HistoryConfirmation(
                1,
                1,
                HistoryCursor(HISTORY_LAST_EVENT, 37),
                HistoryReadBoundary(HISTORY_LAST_EVENT, 37, CHAT_DATE),
            )
        var preceding: Job? = null
        val service =
            object : Service() {
                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    markCount++
                    throw ApiFailure.Network(
                        ConnectException("Read acknowledgement did not connect"),
                    )
                }
            }
        val visit =
            ConversationReadSession(
                CHAT_PERSONAL,
                service,
                backgroundScope,
                { true },
                { expected },
                {},
                {},
                { preceding },
                markRead = { id, confirmation ->
                    service.markRead(id, checkNotNull(confirmation.readBoundary).eventId)
                    true
                },
            )
        try {
            visit.confirmDisplayed(expected)
            runCurrent()
            assertEquals(1, service.markCount)
            assertNull(visit.pendingAutomaticRead)
            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(1, service.markCount)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, service.markCount)
            preceding = explicit
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(2, service.markCount)
            assertNull(visit.pendingAutomaticRead)
            assertEquals(HistoryReadState.Idle, visit.readState.value)
        } finally {
            explicit.complete(Unit)
            visit.close()
        }
    }

    @Test
    fun automaticReadYieldsToAnExplicitWriteRegisteredBeforeItsFirstSubmission() = runTest {
        val expected =
            HistoryConfirmation(
                1,
                1,
                HistoryCursor(HISTORY_LAST_EVENT, 37),
                HistoryReadBoundary(HISTORY_LAST_EVENT, 37, CHAT_DATE),
            )
        val service = Service()
        val explicit = CompletableDeferred<Unit>()
        var preceding: Job? = null
        val visit =
            ConversationReadSession(
                CHAT_PERSONAL,
                service,
                backgroundScope,
                { true },
                { expected },
                {},
                {},
                { preceding },
                markRead = { id, confirmation ->
                    service.markRead(id, checkNotNull(confirmation.readBoundary).eventId)
                    true
                },
            )
        try {
            visit.confirmDisplayed(expected)
            preceding = explicit
            runCurrent()
            assertEquals(0, service.markCount)
            assertEquals(HistoryReadState.Idle, visit.readState.value)
        } finally {
            explicit.complete(Unit)
            visit.close()
        }
    }

    @Test
    fun aDisplayReceiptFromAnEarlierSelectionCannotConfirmTheReopenedThread() = runTest {
        val service = Service()
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            var visit =
                checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            val previous = checkNotNull(model.uiState.value.confirmation)
            val earlierVisit = visit
            model.open(thread(CHAT_IN_PROJECT))
            model.open(thread())
            visit = checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            earlierVisit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            visit.confirmDisplayed(previous)
            runCurrent()
            assertEquals(0, service.markCount)
            visit.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            service.marked.await()
            runCurrent()
            assertEquals(1, service.markCount)
        } finally {
            model.close()
            lease.close()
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
            object : Service() {
                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    markCount++
                    if (markCount == 1) {
                        firstStarted.complete(Unit)
                        firstReceipt.await()
                    } else {
                        nextStarted.complete(Unit)
                        nextReceipt.await()
                    }
                    return ReadState(CHAT_DATE)
                }
            }
        val lease = cache().open(identity) { true }
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                { publications++ },
                StandardTestDispatcher(testScheduler),
            )
        try {
            model.open(thread())
            val old = checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            val transcript = model.uiState.value.transcript
            old.confirmDisplayed(checkNotNull(model.uiState.value.confirmation))
            firstStarted.await()
            model.endVisit(old)
            val next = checkNotNull(model.beginVisit(CHAT_PERSONAL, model.uiState.value.generation))
            model.uiState.first { it.phase == HistoryPhase.Ready }
            assertEquals(transcript, model.uiState.value.transcript)
            val displayed = checkNotNull(model.uiState.value.confirmation)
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
        } finally {
            firstReceipt.complete(Unit)
            nextReceipt.complete(Unit)
            model.close()
            lease.close()
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ConversationHistoryProjectionTest : ConversationHistoryTestFixture() {
    @Test
    fun projectionPreservesStructuredUnknownsRejectionsAndRevocationAndMarkdownCode() {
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
        val result =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(input, rejected, stopped),
                    HistoryCursor(HISTORY_LAST_EVENT, 17),
                ),
            )
        assertEquals(listOf("rejected", HISTORY_LAST_EVENT), result.messages.map { it.id })
        assertTrue(result.messages.first().rejected)
        assertEquals(HistoryExecution.Cancelled, result.execution)
        assertEquals("run.cancelled", result.messages.last().status)
        val raw =
            projectHistory(
                HistoryCheckpoint(CHAT_PERSONAL, listOf(input), HistoryCursor("input", 2)),
            )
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
        val content =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(budget, terminal),
                    HistoryCursor(HISTORY_LAST_EVENT, 17),
                ),
            )
        assertEquals(listOf("Final answer"), content.messages.flatMap { it.blocks }.map { it.text })
        val usage = row(type = "usage.recorded", payload = """{"usage":{"futureMetric":5}}""")
        val usageOnly =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(usage),
                    HistoryCursor(HISTORY_LAST_EVENT, 37),
                ),
            )
        assertTrue(usageOnly.messages.isEmpty())
        assertEquals(setOf(usage.id), usageOnly.persistedIds)
        assertTrue(usage.archiveJson().contains("\"futureMetric\":5"))
        val rendered =
            renderHistoryMarkdown(
                "# Heading\n\n**bold** and `code`\n\n```kotlin\nval x = 1\n```\n<script>literal</script>",
            )
        assertTrue(rendered.text.contains("Heading"))
        assertTrue(rendered.text.contains("val x = 1"))
        assertTrue(rendered.text.contains("<script>literal</script>"))
        assertTrue(rendered.spanStyles.isNotEmpty())
        val numbered = renderHistoryMarkdown("3. first\n    7. nested\n4. second\n")
        assertTrue(numbered.text.contains("3. first"))
        assertTrue(numbered.text.contains("7. nested"))
        assertTrue(numbered.text.contains("4. second"))
        val table =
            conversationMarkdownForCopy("| Check | Status |\n| --- | --- |\n| Links | |", "Image")
        assertEquals("Check\tStatus\nLinks\t", table)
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
    fun artifactMarkdownKeepsTightListsAndParagraphBreaks() {
        val source = "1. First\n2. Second\n\nA paragraph.\n\nAnother paragraph."
        assertEquals(
            "1. First\n2. Second\n\nA paragraph.\n\nAnother paragraph.",
            renderHistoryMarkdown(source, compactLists = true).text,
        )
        assertTrue(renderHistoryMarkdown(source).text.contains("First\n\n2. Second"))
        assertTrue(
            renderHistoryMarkdown("# Checklist", compactLists = true).spanStyles.isNotEmpty(),
        )
    }
}
