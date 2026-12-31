package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.snapshot
import ai.okou.android.ChatReplayFixture.tail
import ai.okou.android.api.expectFailure
import android.content.Context
import androidx.sqlite.SQLiteStatement
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class ChatCacheLifecycleTest : ChatStorageFixture() {
    @Test
    fun replacementFencesTheOldWriterAndReopenRestoresTheConfirmedCheckpoint() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val renewed = identity.copy(sessionId = "second")
        val previous = snapshot(listOf(testConfirmedChat()), seq = 17)
        val newer = tail(event(23, "created"))

        ChatCacheStore(context).useCache { store ->
            store.withLease { first ->
                assertNotNull(first.saveWithEpoch(previous, 1234))
                store.withLease(renewed) { replacement ->
                    expectFailure<CancellationException> { first.saveWithEpoch(previous, 2000) }
                    assertEquals(
                        CachedChats(previous, 1234, replacement.databaseEpoch),
                        replacement.load(),
                    )
                    assertTrue(replacement.save(newer, 2345))
                    expectFailure<CancellationException> { first.saveWithEpoch(previous, 3456) }
                    assertEquals(newer, replacement.load()?.checkpoint)
                }
            }
        }
        ChatCacheStore(context).useCache { reopened ->
            reopened.withLease(renewed) { lease ->
                assertEquals(CachedChats(newer, 2345, lease.databaseEpoch), lease.load())
            }
        }
    }

    @Test
    fun startupReadIsScopedAndDoesNotReplaceTheActiveLease() = runTest {
        val checkpoint = tail(chatEventWire())
        testChatCacheStore(root).useCache { store ->
            val savedEpoch =
                store
                    .open(identity) { true }
                    .use { lease ->
                        assertNull(store.readStartupChats(identity))
                        checkNotNull(lease.saveWithEpoch(checkpoint, 1234))
                    }
            store.close()
            store.withLease { lease ->
                assertNotEquals(savedEpoch, lease.databaseEpoch)
                val saved = checkNotNull(store.readStartupChats(identity))
                assertEquals(CachedChats(checkpoint, 1234, lease.databaseEpoch), saved)
                listOf(
                        identity.copy(apiOrigin = "https://other.example/"),
                        identity.copy(userId = "other"),
                        identity.copy(workspaceId = "other"),
                        identity.copy(authorizationScope = "changed"),
                    )
                    .forEach { assertNull("$it", store.readStartupChats(it)) }
                assertEquals(saved, lease.load())
            }
        }
    }

    @Test
    fun foregroundReadsSeeTheCommittedSnapshotWhileHistoryWarmingHoldsTheWriter() = runTest {
        withCache { lease ->
            coroutineScope {
                val list = tail(chatEventWire())
                lease.save(list, 1234)
                val first = testHistoryEvent("first", 1)
                val initial = testHistoryCheckpoint(listOf(first))
                lease.saveHistory(initial, 1234)
                val next = testHistoryEvent("next", 2)
                val entered = RequestBarrier()
                val writer = async {
                    lease.saveWarmedHistory(
                        testHistoryCheckpoint(listOf(first, next)),
                        2345,
                        lease.warmBaselineFor(CHAT_PERSONAL),
                    ) {
                        entered.hold()
                        null
                    }
                }
                entered.run {
                    entered.await()
                    assertEquals(initial, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
                    assertEquals(list, lease.load()?.checkpoint)
                }
                writer.await()
                assertEquals(
                    listOf(first, next),
                    lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.rows,
                )
            }
        }
    }

    @Test
    fun retirementDuringAWriteRollsBackWithoutDeletingThePreviousConfirmedCache() = runTest {
        val entered = RequestBarrier()
        val holdInsert = AtomicBoolean(false)
        val driver = interceptingSqliteDriver { connection, sql ->
            val statement = connection.prepare(sql)
            object : SQLiteStatement by statement {
                override fun step(): Boolean {
                    if (
                        sql.contains("INSERT") &&
                            sql.contains("chat_thread_events") &&
                            holdInsert.compareAndSet(true, false)
                    )
                        entered.hold()
                    return statement.step()
                }
            }
        }
        val original = tail(chatEventWire())
        val updated = tail(chatEventWire(), event(23, "renamed"))
        chatCacheStoreWithDriver(root, driver).useCache { store ->
            store.withLease { old ->
                assertTrue(old.save(original, 1234))
                holdInsert.set(true)
                withContext(Dispatchers.IO) {
                    val writer = async { old.save(updated, 2345) }
                    entered.run {
                        entered.await()
                        store.withLease(identity.copy(sessionId = "replacement")) { replacement ->
                            coroutineScope {
                                val reading =
                                    async(start = CoroutineStart.UNDISPATCHED) {
                                        replacement.load()
                                    }
                                assertFalse(reading.isCompleted)
                                entered.release()
                                expectFailure<CancellationException> { writer.await() }
                                assertEquals(original, checkNotNull(reading.await()).checkpoint)
                            }
                        }
                    }
                }
            }
        }
    }
}
