package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.ApiHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import org.junit.Assert.*
import org.junit.Test

internal class HistoryEventPageTest : ChatStorageFixture() {
    @Test
    fun reopenedHistoryPreservesSequenceGapsAndIsolatesWorkspacesAndThreads() = runTest {
        val other = identity.copy(workspaceId = "org-b")
        val page = (1L..128L).map { testHistoryEvent("event-$it", it * 10) }
        val history = testHistoryCheckpoint(page + testHistoryEvent("next", page.last().seqId + 1))
        val fullPage =
            testHistoryCheckpoint(page.dropLast(1) + testHistoryEvent("end", Long.MAX_VALUE))
        val project =
            testHistoryCheckpoint(listOf(testHistoryEvent("project", 10, CHAT_IN_PROJECT)))

        withCache {
            it.saveHistory(history, 1_000)
            it.saveHistory(project, 1_000)
        }
        withCache(other) { it.saveHistory(fullPage, 1_000) }

        withCache {
            assertEquals(history, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
            assertEquals(project, it.loadHistory(CHAT_IN_PROJECT)?.checkpoint)
        }
        withCache(other) {
            assertEquals(fullPage, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun damagedHistoryRowsAreRejectedAndRebuiltAtTheSameCursor() = runTest {
        assertRejectedRow<ApiFailure.IncompatibleResponse>("id = 'wrong'")
        assertRejectedRow<ApiFailure.IncompatibleResponse>("seqId = 11")
        assertRejectedRow<SerializationException>("payload = '{'")
    }

    private suspend inline fun <reified T : Throwable> assertRejectedRow(change: String) {
        val directory = temporary.newFolder()
        val original =
            testHistoryCheckpoint(
                listOf(testHistoryEvent("first", 10), testHistoryEvent("last", 20)),
            )
        withCache(directory = directory) { it.saveHistory(original, 1_000) }
        execSql(directory, "UPDATE history_events SET $change WHERE id = 'first'")

        withCache(directory = directory) { lease ->
            expectFailure<T>(change) { lease.loadHistory(CHAT_PERSONAL) }
            lease.saveHistory(original, 2_000)
            assertEquals(original, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun historyUsesRealDiskReopenAndRetiredWorkspaceCannotReadIt() = runTest {
        val events =
            listOf(
                testHistoryEvent(
                    type = "run.failed",
                    payload = """{"error":"private diagnostic"}""",
                ),
            )
        val value = testHistoryCheckpoint(events)
        withCache { lease ->
            lease.saveHistory(value, 100)
            assertEquals(value.rows, lease.loadHistory(CHAT_PERSONAL)!!.checkpoint.rows)
        }
        testChatCacheStore(root).useCache { reopened ->
            reopened.withLease(identity.copy(sessionId = "renewed")) { current ->
                assertEquals(value, current.loadHistory(CHAT_PERSONAL)!!.checkpoint)
                reopened.withLease(identity.copy(userId = "another")) {
                    assertNull(it.loadHistory(CHAT_PERSONAL))
                }
                expectFailure<CancellationException>("Retired lease cannot write") {
                    current.saveHistory(value, 200)
                }
            }
            reopened.withLease(identity.copy(authorizationScope = "changed")) {
                assertNull(it.loadHistory(CHAT_PERSONAL))
            }
        }
    }

    @Test
    fun historyAuthorizationAndEventVersionMismatchesRequireAFullReplacement() = runTest {
        val restricted = identity.copy(authorizationScope = "restricted")
        val rows = listOf(testHistoryEvent("first", 1), testHistoryEvent("last", 2))
        val full = testHistoryCheckpoint(rows)
        val visible = full.copy(rows = rows.takeLast(1))
        withCache { it.saveHistory(full, 1234) }
        withCache(restricted) {
            assertNull(it.loadHistory(CHAT_PERSONAL))
            it.saveHistory(visible, 2345)
            assertEquals(visible, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
        val sql =
            "UPDATE history_scopes SET eventVersion = ${ApiHeaders.CHAT_EVENT_SCHEMA_VERSION - 1}"
        execSql(root, sql)
        withCache(restricted) {
            assertNull(it.loadHistory(CHAT_PERSONAL))
            it.saveHistory(full, 3456)
            assertEquals(full, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun laterRoomWriteBatchFailureRollsBackRowsAndCursor() = runTest {
        withCache { lease ->
            val original = testHistoryCheckpoint()
            lease.saveHistory(original, 100)
            val rows =
                (38L..165L).map { testHistoryEvent(id = "event-$it", seq = it) } +
                    testHistoryEvent(seq = 166)
            val incoming = testHistoryCheckpoint(rows)

            val failure = runCatching { lease.saveHistory(incoming, 200) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("UNIQUE constraint failed"))
            val saved = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
            assertEquals(original, saved.checkpoint)
            assertEquals(100L, saved.confirmedAt)
        }
    }

    @Test
    fun historyAppendSlicesStrictlyNewerRows() = runTest {
        val historyRows = (1..10).map { testHistoryEvent(ChatReplayFixture.uuid(it), it * 10L) }
        withCache { lease ->
            val initial = testHistoryCheckpoint(historyRows.take(5), replaced = true)
            val firstSaved = checkNotNull(lease.saveHistory(initial, 1_000))
            assertFalse(firstSaved.checkpoint.replaced)
            // Re-saving at the same cursor writes zero rows cleanly.
            val sameSaved =
                checkNotNull(lease.saveHistory(firstSaved.checkpoint, 1_500, firstSaved))
            assertEquals(5, sameSaved.checkpoint.rows.size)

            // Appending strictly newer rows writes only the tail suffix.
            val secondSaved =
                checkNotNull(
                    lease.saveHistory(testHistoryCheckpoint(historyRows), 2_000, sameSaved),
                )
            assertEquals(historyRows, secondSaved.checkpoint.rows)
            val actual = checkNotNull(lease.loadHistory(CHAT_PERSONAL)).checkpoint.rows
            assertEquals(historyRows, actual)
        }
    }
}
