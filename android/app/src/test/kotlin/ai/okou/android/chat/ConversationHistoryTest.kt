package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import ai.okou.android.chat.HistoryCursor as Cursor
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.*
import org.junit.Assert.*

internal class ConversationHistoryTest : ConversationHistoryTestFixture() {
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
    fun failedDiskWriteKeepsConfirmedMessagesAndRetriesWithoutADataLossFallback() = runTest {
        val root = temporary.newFile()
        withHistoryModel(store = testChatCacheStore(root)) { model, lease ->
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
