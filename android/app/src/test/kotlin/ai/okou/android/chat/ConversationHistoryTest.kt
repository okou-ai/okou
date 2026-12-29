package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import ai.okou.android.chat.HistoryCheckpoint as Checkpoint
import ai.okou.android.chat.HistoryCursor as Cursor
import java.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.*
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.*
import org.junit.Assert.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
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
        val actual = Json.decodeFromString<Map<String, ConversationAnchor>>(file.readText()).size
        assertEquals(200, actual)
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
    fun corruptReadingPositionsCanBeReplacedAndReopened() = runTest {
        val directory = temporary.newFolder()
        directory.resolve("reading-${identity.workspaceStorageKey()}.json").writeText("{")
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        val store = cache(directory)
        val lease = openLease(store)
        assertNull(lease.loadReadingAnchor(CHAT_PERSONAL))
        assertTrue(lease.saveReadingAnchor(CHAT_PERSONAL, anchor))
        store.close()
        assertEquals(anchor, openLease(store).loadReadingAnchor(CHAT_PERSONAL))
    }

    @Test
    fun actualGzipNdjsonTransportAndCanonicalPairedTailDoNotLeakApiCredentials() =
        runChatApiTest { fixture ->
            val wire = historyEventWire()
            fixture.stubSnapshot()
            fixture.historyArchive = {
                val compressed = Buffer()
                GzipSink(compressed).buffer().use { it.writeUtf8("$wire\n") }
                MockResponse().setHeader("Content-Encoding", "gzip").setBody(compressed)
            }
            val result =
                ConversationHistorySync(fixture.service.conversation)
                    .synchronize(CHAT_PERSONAL, null)
            assertEquals(listOf(HISTORY_LAST_EVENT), result.rows.map { it.id })
            assertEquals(Cursor(HISTORY_LAST_EVENT, 37), result.cursor)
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
                    ConversationHistorySync(fixture.service.conversation)
                        .synchronize(CHAT_PERSONAL, null)
                }
            }
        }

    @Test
    fun expiredCachedCursorRebuildsOnceAndMalformedProgressDoesNotPublishPartialHistory() =
        runTest {
            val service = TestHistoryService()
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
            service.rowsRead = { _, _ -> historyPage(row(thread = CHAT_IN_PROJECT)) }
            assertIncompatible("Wrong-thread data must fail") {
                sync.synchronize(CHAT_PERSONAL, null)
            }
        }

    @Test
    fun historyUsesRealDiskReopenAndRetiredWorkspaceCannotReadIt() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val lease = openLease(store)
        val events =
            listOf(row(type = "run.failed", payload = """{"error":"private diagnostic"}"""))
        val value = Checkpoint(CHAT_PERSONAL, events, Cursor(HISTORY_LAST_EVENT, 37))
        lease.saveHistory(value, 100)
        assertEquals(value.rows, lease.loadHistory(CHAT_PERSONAL)!!.checkpoint.rows)
        store.close()
        val reopened = cache(root)
        val current = openLease(reopened, identity.copy(sessionId = "renewed"))
        assertEquals(value, current.loadHistory(CHAT_PERSONAL)!!.checkpoint)
        assertNull(
            openLease(reopened, identity.copy(userId = "another")).loadHistory(CHAT_PERSONAL),
        )
        expectFailure<kotlinx.coroutines.CancellationException>("Retired lease cannot write") {
            current.saveHistory(value, 200)
        }
        val actual =
            openLease(reopened, identity.copy(authorizationScope = "changed"))
                .loadHistory(CHAT_PERSONAL)
        assertNull(actual)
    }

    @Test
    fun laterRoomWriteBatchFailureRollsBackRowsAndCursor() = runTest {
        val lease = openLease()
        val original = checkpoint()
        lease.saveHistory(original, 100)
        val rows = (38L..165L).map { row(id = "event-$it", seq = it) } + row(seq = 166)
        val incoming = Checkpoint(CHAT_PERSONAL, rows, Cursor(rows.last().id, 166))

        val failure = runCatching { lease.saveHistory(incoming, 200) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("UNIQUE constraint failed"))
        val saved = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(original, saved.checkpoint)
        assertEquals(100L, saved.confirmedAt)
    }

    @Test
    fun failedDiskWriteKeepsConfirmedMessagesAndRetriesWithoutADataLossFallback() = runTest {
        val root = temporary.newFile()
        withHistoryModel(lease = openLease(cache(root))) { model, lease ->
            val unsaved = model.openReady()
            assertNull(lease.loadHistory(CHAT_PERSONAL))
            val actual = unsaved.transcript!!.messages.single().blocks.single().text
            assertEquals("**Native history** reply", actual)
            assertTrue(root.delete())
            assertTrue(root.mkdir())
            val repaired = model.refreshReady()
            assertEquals(unsaved.transcript, repaired.transcript)
            assertEquals(checkpoint().cursor, repaired.confirmation?.cursor)
            val expectedCursor = repaired.confirmation?.cursor
            assertEquals(expectedCursor, lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor)
        }
    }
}

private fun ChatListApiFixture.stubSnapshot() {
    historySnapshot = {
        """{"url":"${server.url("/history-archive")}","expiresInSeconds":60,"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37}"""
            .toJsonResponse()
    }
}

private suspend fun assertIncompatible(message: String, block: suspend () -> Unit) {
    expectFailure<ApiFailure.IncompatibleResponse>(message) { block() }
}

private suspend fun HistoryModel.refreshReady(): ConversationUiState {
    refresh()
    return awaitPhase(HistoryPhase.Ready)
}
