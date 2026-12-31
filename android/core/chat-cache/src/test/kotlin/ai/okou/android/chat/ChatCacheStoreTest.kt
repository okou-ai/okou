package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.decodeEvents
import ai.okou.android.ChatReplayFixture.deferredProjectTail
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.tail
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.api.OkouJson
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.*
import ai.okou.android.auth.workspaceStorageKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class ChatCacheStoreTest : ChatStorageFixture() {
    private fun renamedEvent() = renamedChatWire(uuid(23), 23, "New title")

    private fun project(
        name: String,
        id: String = CHAT_PROJECT,
        createdAt: String = CHAT_DATE,
    ) = ConfirmedProject(id, name, createdAt, CHAT_DATE)

    private fun projectCheckpoint(vararg items: ConfirmedProject) =
        ProjectCheckpoint(ProjectArchive(items.toList(), null, 0))

    private fun shuffledSnapshotRows(): List<ConfirmedChat> {
        val template = replayChats(tail(chatEventWire())).single()
        return listOf(
            template.copy(
                id = "99999999-9999-4999-8999-999999999999",
                title = "First by position",
            ),
            template.copy(id = CHAT_PERSONAL, title = "Personal chat"),
            template.copy(id = CHAT_IN_PROJECT, title = "Third by position"),
        )
    }

    @Test
    fun upgradingVersionTwoPreservesChatAndProjectCache() = runTest {
        val tail = decodeEvents(renamedEvent())
        val chatArchive = ChatArchive(shuffledSnapshotRows())
        val original =
            ChatCheckpoint(chatArchive, ChatCursor(CHAT_EVENT, 17), tail, tail.last().cursor())
        val projects = projectCheckpoint(project("Example"))
        withCache {
            it.save(original, 1234)
            it.saveProjects(projects, 2345)
        }

        execSql(
            root,
            "ALTER TABLE chat_scopes ADD COLUMN projectsEnabled INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE chat_scopes ADD COLUMN hasAgents INTEGER NOT NULL DEFAULT 0",
            "CREATE TABLE chat_agents (scope TEXT NOT NULL, id TEXT NOT NULL, position INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY (scope, id), FOREIGN KEY (scope) REFERENCES chat_scopes(scope) ON DELETE CASCADE)",
            "CREATE TABLE chat_thread_snapshot_v2 (scope TEXT NOT NULL, id TEXT NOT NULL, position INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY (scope, id), FOREIGN KEY (scope) REFERENCES chat_scopes(scope) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "INSERT INTO chat_thread_snapshot_v2 (scope, id, position, payload) SELECT scope, id, position, payload FROM chat_thread_snapshot",
            "DROP TABLE chat_thread_snapshot",
            "ALTER TABLE chat_thread_snapshot_v2 RENAME TO chat_thread_snapshot",
            "DROP TABLE chat_artifact_items",
            "DROP TABLE chat_artifact_catalogs",
            "DROP TABLE chat_related_resources",
            "ALTER TABLE project_scopes DROP COLUMN hasArchiveMetadata",
            "PRAGMA user_version = 2",
        )

        withCache {
            val chats = checkNotNull(it.load())
            assertEquals(original, chats.checkpoint)
            val expected = original.archive.chatThreads.map { row -> row.id }
            assertEquals(expected, chats.checkpoint.archive.chatThreads.map { row -> row.id })
            assertEquals(1234L, chats.confirmedAt)
            val savedProjects = checkNotNull(it.loadProjects())
            assertEquals(projects, savedProjects.checkpoint)
            assertEquals(2345L, savedProjects.confirmedAt)
            assertFalse(savedProjects.hasArchiveMetadata)
        }
    }

    @Test
    fun existingUnreadFileRestoresTheConfirmedSnapshot() = runTest {
        root
            .resolve("${identity.workspaceStorageKey()}-unread.json")
            .writeText(
                """{"authorization":"member","snapshot":{"confirmedAt":1000,"unreadAt":{"$CHAT_PERSONAL":"$CHAT_DATE"}}}""",
            )
        withCache {
            assertEquals(CachedUnread(1_000L, mapOf(CHAT_PERSONAL to CHAT_DATE)), it.loadUnread())
        }
    }

    @Test
    fun unreadSnapshotReopensOnlyForTheSameAuthorizedWorkspaceAndAccount() = runTest {
        val snapshot = CachedUnread(1_000L, mapOf(CHAT_PERSONAL to CHAT_DATE))
        withCache { assertTrue(it.saveUnread(snapshot)) }
        testChatCacheStore(root).useCache { reopened ->
            reopened.withLease(identity.copy(sessionId = "session-b")) { returning ->
                assertEquals(snapshot, returning.loadUnread())

                for (replacement in
                    listOf(
                        identity.copy(workspaceId = "org-b"),
                        identity.copy(userId = "user-b"),
                        identity.copy(authorizationScope = "admin"),
                        identity.copy(apiOrigin = "https://other.okou.ai/"),
                    )) reopened.withLease(replacement) {
                    assertNull("$replacement", it.loadUnread())
                }
                expectFailure<CancellationException> { returning.saveUnread(snapshot) }
                reopened.withLease { assertEquals(snapshot, it.loadUnread()) }
            }
        }
    }

    @Test
    fun corruptUnreadSnapshotCanBeReplacedByAConfirmedSnapshot() = runTest {
        val directory = root.resolve("chat-list")
        val snapshot = CachedUnread(1_000L, mapOf(CHAT_PERSONAL to CHAT_DATE))
        withCache(directory = directory) { lease ->
            assertTrue(lease.saveUnread(snapshot))
            checkNotNull(directory.listFiles()).single().writeText("{")
            assertNull(lease.loadUnread())

            assertTrue(lease.saveUnread(snapshot))
            assertEquals(snapshot, lease.loadUnread())
        }
    }

    @Test
    fun projectDatasetReopensWithoutAChatCacheAndRejectsStaleOrUnauthorizedWrites() = runTest {
        val snapshot = projectCheckpoint(project("Before"))
        val renamed =
            snapshot.copy(
                events =
                    OkouJson.decodeFromString<ProjectEvents>(
                            """{"events":[{"id":"${uuid(23)}","seqId":23,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"2026-11-14T00:00:00Z"}],"hasMore":false}""",
                        )
                        .events,
            )
        withCache {
            assertTrue(it.saveProjects(snapshot, 1234))
            assertTrue(it.saveProjects(renamed, 2345))
            assertFalse(it.saveProjects(snapshot, 1234))
            assertNull(it.load())
        }
        withCache(identity.copy(sessionId = "renewed")) {
            val saved = checkNotNull(it.loadProjects())
            assertEquals(renamed, saved.checkpoint)
            assertEquals(2345L, saved.confirmedAt)
            assertEquals("After", replayProjects(saved.checkpoint).single().name)
        }
        withCache(identity.copy(workspaceId = "other")) { assertNull(it.loadProjects()) }
        withCache(identity.copy(authorizationScope = "restricted")) {
            assertNull(it.loadProjects())
            it.saveProjects(snapshot, 3456)
            assertEquals(snapshot, checkNotNull(it.loadProjects()).checkpoint)
        }
    }

    @Test
    fun fullTailCursorAndReferencesReopenTogether() = runTest {
        val deferred = deferredProjectTail()
        withCache { it.save(deferred, 1234) }
        withCache(identity.copy(sessionId = "renewed-session")) { lease ->
            val saved = checkNotNull(lease.load())
            assertEquals(deferred, saved.checkpoint)
            assertEquals(ChatCursor(uuid(18), 18), saved.checkpoint.cursor)
            assertEquals(1234L, saved.confirmedAt)
        }
    }

    @Test
    fun scopesStayIndependentAndAuthorizationChangesRequireCanonicalRebuild() = runTest {
        testChatCacheStore(root).useCache { store ->
            store.withLease { it.save(tail(chatEventWire()), 1234) }
            for (other in
                listOf(
                    identity.copy(apiOrigin = "https://preview.okou.ai"),
                    identity.copy(userId = "user-b"),
                    identity.copy(workspaceId = "org-b"),
                )) store.withLease(other) {
                assertNull("$other", it.load())
                it.save(tail(chatEventWire()), 2345)
            }
            store.withLease { assertEquals(1234L, it.load()?.confirmedAt) }
            store.withLease(identity.copy(authorizationScope = "restricted")) {
                assertNull(it.load())
                val rebuilt = tail(event(23, "created"))
                it.save(rebuilt, 3456)
                assertEquals(rebuilt, checkNotNull(it.load()).checkpoint)
            }
        }
    }

    @Test
    fun corruptDatabaseReopensAndAcceptsConfirmedSnapshots() = runTest {
        val original = tail(chatEventWire())
        val unread = CachedUnread(1234, mapOf(CHAT_PERSONAL to CHAT_DATE))
        withCache {
            it.save(original, 1234)
            assertTrue(it.saveUnread(unread))
        }
        root.resolve("chats.db").writeText("This is not a SQLite database.")
        root.resolve("chats.db-wal").writeText("stale wal")
        root.resolve("chats.db-shm").writeText("stale shm")
        root.resolve("chats.db-journal").writeText("stale journal")

        withCache { lease ->
            val chats: ChatListCache = lease
            val projects: ProjectListCache = lease
            val before = projects.databaseEpoch
            assertNull(chats.load())
            assertFalse(root.resolve("chats.db-journal").exists())
            assertEquals(unread, chats.loadUnread())
            assertTrue(projects.databaseEpoch > before)
            assertEquals(projects.databaseEpoch, chats.saveWithEpoch(original, 2345))
        }
        withCache {
            assertEquals(original, it.load()?.checkpoint)
            assertEquals(2345L, it.load()?.confirmedAt)
        }
    }

    @Test
    fun olderSyncCannotReplaceNewerTailAndRebaseReplacesTheSnapshotAndTailTogether() = runTest {
        val original = tail(chatEventWire())
        val newer = tail(chatEventWire(), renamedEvent())
        val rebasedRows =
            shuffledSnapshotRows().map {
                if (it.id == CHAT_PERSONAL) it.copy(title = "New title") else it
            }
        val rebased =
            ChatCheckpoint(ChatArchive(rebasedRows), newer.cursor, emptyList(), newer.cursor)
        withCache { lease ->
            assertTrue(lease.save(original, 1234))
            assertTrue(lease.save(newer, 2345))
            assertFalse(lease.save(original, 1234))
            assertEquals(newer, checkNotNull(lease.load()).checkpoint)
            assertTrue(lease.save(rebased, 3456))
        }
        withCache {
            val saved = checkNotNull(it.load())
            assertEquals(rebased, saved.checkpoint)
            val expected = rebasedRows.map { row -> row.id }
            assertEquals(expected, saved.checkpoint.archive.chatThreads.map { row -> row.id })
            val actual =
                replayChats(saved.checkpoint).first { row -> row.id == CHAT_PERSONAL }.title
            assertEquals("New title", actual)
        }
    }

    @Test
    fun failedTransactionKeepsPreviousSnapshotTailCursorAndReferences() = runTest {
        val rawEvents =
            renamedChatWire("88888888-8888-4888-8888-888888888888", 18, "Before failure")
        val initialTail = decodeEvents(rawEvents)
        val original =
            ChatCheckpoint(
                ChatArchive(shuffledSnapshotRows()),
                ChatCursor(CHAT_EVENT, 17),
                initialTail,
                initialTail.last().cursor(),
            )
        withCache { it.save(original, 1234) }
        // Fault at the real disk boundary after the transaction has begun replacing its snapshot.
        val sql =
            "CREATE TRIGGER fail_event BEFORE INSERT ON chat_thread_events BEGIN SELECT RAISE(ABORT, 'disk failure fixture'); END"
        execSql(root, sql)
        withCache { lease ->
            val cursor = original.cursor
            val replacementTail = decodeEvents(renamedEvent())
            val replacement =
                ChatCheckpoint(
                    ChatArchive(shuffledSnapshotRows().reversed()),
                    cursor,
                    replacementTail,
                    replacementTail.last().cursor(),
                )
            assertTrue(runCatching { lease.save(replacement, 2345) }.isFailure)
            val saved = checkNotNull(lease.load())
            assertEquals(original, saved.checkpoint)
            val expected = original.archive.chatThreads.map { row -> row.id }
            assertEquals(expected, saved.checkpoint.archive.chatThreads.map { row -> row.id })
            assertEquals(1234L, saved.confirmedAt)
        }
    }

    @Test
    fun unreadableCacheCanBeRebuiltAndUnsupportedDatabaseVersionIsDisposable() = runTest {
        val original = tail(chatEventWire())
        withCache { it.save(original, 1234) }
        execSql(root, "UPDATE chat_thread_events SET payload = '{'")
        withCache { lease ->
            assertTrue(runCatching { lease.load() }.isFailure)
            lease.save(original, 2345)
            assertEquals(original, checkNotNull(lease.load()).checkpoint)
        }
        execSql(root, "PRAGMA user_version = 99")
        withCache {
            assertNull(it.load())
            it.save(original, 3456)
            assertEquals(original, checkNotNull(it.load()).checkpoint)
        }
    }

    @Test
    fun largeSnapshotAndLargeIndividualRowsReopenWithoutDroppingOtherScopes() = runTest {
        val row = replayChats(tail(chatEventWire())).single()
        val rows =
            (1..300).map { position ->
                val shuffled = (position * 137) % 300 + 1
                row.copy(
                    id = "${shuffled.toString().padStart(8, '0')}-0000-4000-8000-000000000000",
                    title =
                        "Title $position " +
                            "x".repeat(if (position == 1) 3 * 1024 * 1024 else 12_000),
                )
            }
        assertNotEquals(rows.map { it.id }.sorted(), rows.map { it.id })
        val snapshot = ChatCheckpoint(ChatArchive(rows), ChatCursor(), emptyList(), ChatCursor())
        withCache { it.save(snapshot, 1234) }
        withCache(identity.copy(workspaceId = "org-b")) {
            it.save(tail(chatEventWire()), 2345)
        }
        withCache {
            val restored = checkNotNull(it.load()).checkpoint
            assertEquals(rows.map { it.id }, restored.archive.chatThreads.map { it.id })
            val rowsMatch =
                restored.archive.chatThreads.zip(rows).all { (saved, expected) ->
                    saved == expected
                }
            assertTrue(rowsMatch)
        }
        withCache(identity.copy(workspaceId = "org-b")) {
            val actual = replayChats(checkNotNull(it.load()).checkpoint).single().title
            assertEquals("Personal chat", actual)
        }
    }

    @Test
    fun loadProjectsReturnsTheReplayedRows() = runTest {
        val projects =
            projectCheckpoint(
                project("Alpha", createdAt = "2026-11-13T00:00:00Z"),
                project("Beta", "99999999-9999-4999-8999-999999999999", "2026-11-12T00:00:00Z"),
            )
        withCache { lease ->
            assertTrue(lease.saveProjects(projects, 1_000))
            assertEquals(replayProjects(projects), checkNotNull(lease.loadProjects()).rows)
        }
    }
}
