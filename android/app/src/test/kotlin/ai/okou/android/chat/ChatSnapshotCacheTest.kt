package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.decodeEvents
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

private const val SNAPSHOT_SECOND_EVENT = "77777777-7777-4777-8777-777777777777"

class ChatSnapshotCacheTest : AppFilesFixture() {
    private val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    private val otherWorkspace = identity.copy(workspaceId = "org-b")
    private val caches = mutableListOf<ChatCacheStore>()

    private fun cache(root: File = temporary.newFolder()) =
        ChatCacheStore(ApplicationProvider.getApplicationContext(), root).also { caches += it }

    @After fun closeCaches() = runBlocking { caches.forEach { it.close() } }

    private suspend fun <T> ChatCacheStore.withLease(
        owner: WorkspaceIdentity = identity,
        block: suspend (ChatCacheStore.Lease) -> T,
    ): T = open(owner) { true }.use { block(it) }

    private suspend fun ChatCacheStore.withLeaseAndCloseStore(
        owner: WorkspaceIdentity = identity,
        block: suspend (ChatCacheStore.Lease) -> Unit,
    ) {
        try {
            withLease(owner, block)
        } finally {
            close()
        }
    }

    private fun execSql(root: File, vararg statements: String): Unit =
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use { db ->
            statements.forEach { db.execSQL(it) }
        }

    private fun queryPlan(root: File, sql: String, scope: String): List<String> =
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use { db ->
            db.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
                stmt.bindText(1, scope)
                buildList {
                    while (stmt.step()) add(stmt.getText(3))
                }
            }
        }

    private fun foreignKeyViolationCount(root: File): Int =
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            db.prepare("PRAGMA foreign_key_check").use { stmt ->
                var count = 0
                while (stmt.step()) count++
                count
            }
        }

    private fun snapshotRowCount(root: File, scope: String): Long =
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use { db ->
            db.prepare("SELECT COUNT(*) FROM chat_thread_snapshot WHERE scope = ?").use { stmt ->
                stmt.bindText(1, scope)
                assertTrue(stmt.step())
                stmt.getLong(0)
            }
        }

    private fun reverseScopeInsertionOrder(root: File, scope: String) {
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use { db ->
            val rows =
                db.prepare(
                        "SELECT id, position, payload FROM chat_thread_snapshot WHERE scope = ? ORDER BY position DESC",
                    )
                    .use { stmt ->
                        stmt.bindText(1, scope)
                        buildList {
                            while (stmt.step()) {
                                add(Triple(stmt.getText(0), stmt.getInt(1), stmt.getText(2)))
                            }
                        }
                    }
            db.prepare("DELETE FROM chat_thread_snapshot WHERE scope = ?").use { stmt ->
                stmt.bindText(1, scope)
                stmt.step()
            }
            db.prepare(
                    "INSERT INTO chat_thread_snapshot (scope, id, position, payload) VALUES (?, ?, ?, ?)",
                )
                .use { stmt ->
                    for ((id, position, payload) in rows) {
                        stmt.reset()
                        stmt.clearBindings()
                        stmt.bindText(1, scope)
                        stmt.bindText(2, id)
                        stmt.bindInt(3, position)
                        stmt.bindText(4, payload)
                        stmt.step()
                    }
                }
        }
    }

    private fun deleteScopeCascade(root: File, scope: String) {
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            db.prepare("DELETE FROM chat_scopes WHERE scope = ?").use { stmt ->
                stmt.bindText(1, scope)
                stmt.step()
            }
        }
    }

    private fun shuffledRows(ids: List<Int>, prefix: String = "Thread"): List<ConfirmedChat> =
        ids.mapIndexed { index, idNumber ->
            chatRow(uuid(idNumber), "$prefix $index")
        }

    @Test
    fun snapshotQueryUsesPrimaryKeyOrderWithoutTemporarySort() = runTest {
        val root = temporary.newFolder()
        val rows = shuffledRows(listOf(900, 10, 450, 2, 700, 33))
        val checkpoint =
            ChatCheckpoint(
                ChatArchive(rows),
                ChatCursor(CHAT_EVENT, 17),
                emptyList(),
                ChatCursor(CHAT_EVENT, 17),
            )
        cache(root).withLeaseAndCloseStore { assertTrue(it.save(checkpoint, 1234)) }

        val plan =
            queryPlan(
                root,
                "SELECT payload FROM chat_thread_snapshot WHERE scope = ? ORDER BY position",
                identity.workspaceStorageKey(),
            )
        assertTrue("Expected non-empty plan: $plan", plan.isNotEmpty())
        assertTrue(
            "Expected snapshot read to use primary-key index: $plan",
            plan.any { it.contains("chat_thread_snapshot") && it.contains("USING INDEX") },
        )
        assertFalse(
            "Expected no temporary B-tree sort: $plan",
            plan.any { it.contains("TEMP B-TREE", ignoreCase = true) },
        )
    }

    @Test
    fun snapshotPositionOrderIsIndependentOfIdAndInsertionOrderAcrossScopes() = runTest {
        val root = temporary.newFolder()
        val rowsA = shuffledRows(listOf(900, 10, 450, 2, 700, 33), prefix = "ScopeA")
        val rowsB = shuffledRows(listOf(800, 5, 300), prefix = "ScopeB")
        assertNotEquals(rowsA.map { it.id }.sorted(), rowsA.map { it.id })
        val cursorA = ChatCursor(CHAT_EVENT, 17)
        val cursorB = ChatCursor(SNAPSHOT_SECOND_EVENT, 23)
        val checkpointA = ChatCheckpoint(ChatArchive(rowsA), cursorA, emptyList(), cursorA)
        val checkpointB = ChatCheckpoint(ChatArchive(rowsB), cursorB, emptyList(), cursorB)

        cache(root).withLeaseAndCloseStore { storeLease ->
            assertTrue(storeLease.save(checkpointA, 1234))
        }
        cache(root).withLeaseAndCloseStore(otherWorkspace) { storeLease ->
            assertTrue(storeLease.save(checkpointB, 2345))
        }

        // Re-insert scope A rows in reversed position order to prove reads do not depend on rowid.
        reverseScopeInsertionOrder(root, identity.workspaceStorageKey())

        val reopened = cache(root)
        reopened.withLease { lease ->
            val restored = checkNotNull(lease.load()).checkpoint
            assertEquals(checkpointA, restored)
            assertEquals(rowsA.map { it.id }, restored.archive.chatThreads.map { it.id })
            val prepared = checkNotNull(reopened.prepareChatList(identity, Dispatchers.Default))
            assertEquals(checkpointA, prepared.saved.checkpoint)
            assertEquals(replayChatList(checkpointA), prepared.rows)
        }
        reopened.withLease(otherWorkspace) { lease ->
            val restored = checkNotNull(lease.load()).checkpoint
            assertEquals(checkpointB, restored)
            assertEquals(rowsB.map { it.id }, restored.archive.chatThreads.map { it.id })
        }
        reopened.withLease(identity.copy(authorizationScope = "restricted")) { lease ->
            assertNull(lease.load())
        }
    }

    @Test
    fun incrementalTailAppendKeepsSnapshotRowsUntouchedUntilRebase() = runTest {
        val root = temporary.newFolder()
        val initialRows = shuffledRows(listOf(500, 12, 300, 1), prefix = "Initial")
        val snapshotCursor = ChatCursor(CHAT_EVENT, 17)
        val initial =
            ChatCheckpoint(ChatArchive(initialRows), snapshotCursor, emptyList(), snapshotCursor)
        cache(root).withLeaseAndCloseStore { assertTrue(it.save(initial, 1234)) }

        execSql(
            root,
            "CREATE TRIGGER forbid_snapshot_delete BEFORE DELETE ON chat_thread_snapshot BEGIN SELECT RAISE(ABORT, 'unexpected snapshot delete'); END",
            "CREATE TRIGGER forbid_snapshot_insert BEFORE INSERT ON chat_thread_snapshot BEGIN SELECT RAISE(ABORT, 'unexpected snapshot insert'); END",
        )

        val appendedEvents =
            decodeEvents(
                chatEventWire(
                    id = SNAPSHOT_SECOND_EVENT,
                    seq = 23,
                    thread = initialRows[1].id,
                    kind = "renamed",
                    title = "Renamed via tail",
                ),
            )
        val appended =
            ChatCheckpoint(
                initial.archive,
                snapshotCursor,
                appendedEvents,
                appendedEvents.last().cursor(),
            )
        cache(root).withLeaseAndCloseStore { lease ->
            assertTrue(lease.save(appended, 2345))
            val loaded = checkNotNull(lease.load())
            assertEquals(appended, loaded.checkpoint)
            assertEquals(
                initialRows.map { it.id },
                loaded.checkpoint.archive.chatThreads.map { it.id },
            )
            assertEquals(
                "Renamed via tail",
                replayChats(loaded.checkpoint).first { it.id == initialRows[1].id }.title,
            )
        }

        execSql(
            root,
            "DROP TRIGGER forbid_snapshot_delete",
            "DROP TRIGGER forbid_snapshot_insert",
        )
        val rebasedRows = shuffledRows(listOf(300, 999, 12, 500), prefix = "Rebased")
        val rebasedCursor = appended.cursor
        val rebased =
            ChatCheckpoint(ChatArchive(rebasedRows), rebasedCursor, emptyList(), rebasedCursor)
        cache(root).withLeaseAndCloseStore { lease ->
            assertTrue(lease.save(rebased, 3456))
            val loaded = checkNotNull(lease.load())
            assertEquals(rebased, loaded.checkpoint)
            assertEquals(
                rebasedRows.map { it.id },
                loaded.checkpoint.archive.chatThreads.map { it.id },
            )
        }
    }

    @Test
    fun upgradingVersionSevenPreservesMultiScopeShuffledSnapshotsAndForeignKeyCascade() = runTest {
        val root = temporary.newFolder()
        val rowsA = shuffledRows(listOf(950, 7, 420, 13, 600), prefix = "ScopeA")
        val rowsB = shuffledRows(listOf(777, 22, 111), prefix = "ScopeB")
        val tailA =
            decodeEvents(
                chatEventWire(
                    id = SNAPSHOT_SECOND_EVENT,
                    seq = 23,
                    thread = rowsA[1].id,
                    kind = "renamed",
                    title = "ScopeA renamed",
                ),
            )
        val tailB =
            decodeEvents(
                chatEventWire(
                    id = "88888888-8888-4888-8888-888888888888",
                    seq = 29,
                    thread = rowsB[0].id,
                    kind = "renamed",
                    title = "ScopeB renamed",
                ),
            )
        val checkpointA =
            ChatCheckpoint(
                ChatArchive(rowsA),
                ChatCursor(CHAT_EVENT, 17),
                tailA,
                tailA.last().cursor(),
            )
        val checkpointB =
            ChatCheckpoint(
                ChatArchive(rowsB),
                ChatCursor("99999999-9999-4999-8999-999999999999", 19),
                tailB,
                tailB.last().cursor(),
            )
        cache(root).withLeaseAndCloseStore { assertTrue(it.save(checkpointA, 1234)) }
        cache(root).withLeaseAndCloseStore(otherWorkspace) {
            assertTrue(it.save(checkpointB, 2345))
        }

        // Recreate exact v7 chat_thread_snapshot schema with reversed insertion order.
        execSql(
            root,
            "CREATE TABLE chat_thread_snapshot_v7 (scope TEXT NOT NULL, id TEXT NOT NULL, position INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY (scope, id), FOREIGN KEY (scope) REFERENCES chat_scopes(scope) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "INSERT INTO chat_thread_snapshot_v7 (scope, id, position, payload) SELECT scope, id, position, payload FROM chat_thread_snapshot ORDER BY position DESC, scope DESC",
            "DROP TABLE chat_thread_snapshot",
            "ALTER TABLE chat_thread_snapshot_v7 RENAME TO chat_thread_snapshot",
            "PRAGMA user_version = 7",
        )

        cache(root).withLeaseAndCloseStore { lease ->
            val savedA = checkNotNull(lease.load())
            assertEquals(checkpointA, savedA.checkpoint)
            assertEquals(rowsA.map { it.id }, savedA.checkpoint.archive.chatThreads.map { it.id })
            assertEquals(1234L, savedA.confirmedAt)
        }
        cache(root).withLeaseAndCloseStore(otherWorkspace) { lease ->
            val savedB = checkNotNull(lease.load())
            assertEquals(checkpointB, savedB.checkpoint)
            assertEquals(rowsB.map { it.id }, savedB.checkpoint.archive.chatThreads.map { it.id })
            assertEquals(2345L, savedB.confirmedAt)
        }

        assertEquals(0, foreignKeyViolationCount(root))
        val plan =
            queryPlan(
                root,
                "SELECT payload FROM chat_thread_snapshot WHERE scope = ? ORDER BY position",
                identity.workspaceStorageKey(),
            )
        assertFalse(
            "Expected no temporary B-tree sort after v7->v8 upgrade: $plan",
            plan.any { it.contains("TEMP B-TREE", ignoreCase = true) },
        )

        // Verify ON DELETE CASCADE removes only the deleted scope's snapshot rows.
        val scopeAKey = identity.workspaceStorageKey()
        val scopeBKey = otherWorkspace.workspaceStorageKey()
        deleteScopeCascade(root, scopeAKey)
        assertEquals(0L, snapshotRowCount(root, scopeAKey))
        assertEquals(rowsB.size.toLong(), snapshotRowCount(root, scopeBKey))
        cache(root).withLeaseAndCloseStore(otherWorkspace) { lease ->
            assertEquals(checkpointB, checkNotNull(lease.load()).checkpoint)
        }
    }
}
