package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.eventsJson
import ai.okou.android.ChatReplayFixture.time
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.*
import ai.okou.android.artifacts.*
import ai.okou.android.auth.*
import androidx.sqlite.SQLiteStatement
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.*
import org.junit.Assert.*

private const val SECOND_EVENT = "77777777-7777-4777-8777-777777777777"

class ChatCacheStoreTest : ChatCacheStoreFixture() {
    private val json = Json { ignoreUnknownKeys = true }

    private fun checkpoint(events: String = chatEventWire()): ChatCheckpoint {
        val page = json.decodeFromString<ChatEvents>("""{"events":[$events],"hasMore":false}""")
        return ChatCheckpoint(
            ChatArchive(emptyList()),
            ChatCursor(),
            page.events,
            page.events.last().cursor(),
        )
    }

    private fun secondEvent(kind: String = "created", title: String = "Personal chat") =
        chatEventWire(id = SECOND_EVENT, seq = 23, kind = kind, title = title)

    private fun renamedEvent(title: String = "New title") = secondEvent("renamed", title)

    private fun project(
        name: String,
        id: String = CHAT_PROJECT,
        createdAt: String = CHAT_DATE,
    ) = ConfirmedProject(id, name, createdAt, CHAT_DATE)

    private fun projectCheckpoint(vararg items: ConfirmedProject) =
        ProjectCheckpoint(ProjectArchive(items.toList(), null, 0))

    private fun historyEvent(id: String, seq: Long) = testHistoryEvent(id = id, seq = seq)

    private fun historyCheckpoint(rows: List<HistoryEvent>, replaced: Boolean = false) =
        HistoryCheckpoint(
            CHAT_PERSONAL,
            rows,
            HistoryCursor(rows.last().id, rows.last().seqId),
            replaced = replaced,
        )

    private suspend fun assertCancelled(block: suspend () -> Unit) {
        expectFailure<CancellationException> { block() }
    }

    @Test
    fun restoringACacheSnapshotRestoresOnlyItsOwnUnfinishedRemovals() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val position = ConversationAnchor("old", 15f)
        suspend fun ChatCacheStore.Lease.interruptRemoval(id: String) {
            // Fail the position rewrite, leaving a durable removal marker.
            val staging = root.resolve("reading-${identity.workspaceStorageKey()}.json.new")
            assertTrue(staging.mkdir())
            deleteHistory(id)
            assertTrue(staging.delete())
        }
        store.withLease {
            it.saveReadingAnchor(CHAT_PERSONAL, position)
            it.saveReadingAnchor(CHAT_IN_PROJECT, position)
            it.interruptRemoval(CHAT_PERSONAL)
            assertNull(it.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(position, it.loadReadingAnchor(CHAT_IN_PROJECT))
        }
        val snapshot = ChatCacheSnapshot(root, store)
        store.withLease {
            it.deleteHistory(CHAT_PERSONAL)
            it.interruptRemoval(CHAT_IN_PROJECT)
            assertNull(it.loadReadingAnchor(CHAT_IN_PROJECT))
        }
        snapshot.restore()
        store.withLease {
            assertNull(it.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(position, it.loadReadingAnchor(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun startupReadIsScopedAndDoesNotReplaceTheActiveLease() = runTest {
        val store = cache()
        val checkpoint = checkpoint()
        store.withLeaseAndCloseStore { lease ->
            assertNull(store.readStartupChats(identity))
            assertTrue(lease.save(checkpoint, 1234))
        }
        store.withLease { lease ->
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

    private fun shuffledSnapshotRows(): List<ConfirmedChat> {
        val template = replayChats(checkpoint()).single()
        return listOf(
            template.copy(
                id = "99999999-9999-4999-8999-999999999999",
                title = "First by position",
            ),
            template.copy(id = CHAT_PERSONAL, title = "Personal chat"),
            template.copy(id = CHAT_IN_PROJECT, title = "Third by position"),
        )
    }

    private fun decodeChatEvents(vararg wires: String): List<ChatEventsEventsItem> =
        json
            .decodeFromString<ChatEvents>(
                """{"events":[${wires.joinToString(",")}],"hasMore":false}""",
            )
            .events

    @Test
    fun upgradingVersionTwoPreservesChatAndProjectCache() = runTest {
        val root = temporary.newFolder()
        val tail = decodeChatEvents(renamedEvent())
        val chatArchive = ChatArchive(shuffledSnapshotRows())
        val original =
            ChatCheckpoint(chatArchive, ChatCursor(CHAT_EVENT, 17), tail, tail.last().cursor())
        val projects = projectCheckpoint(project("Example"))
        cache(root).withLeaseAndCloseStore {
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

        cache(root).withLeaseAndCloseStore {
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
    fun artifactCatalogReopensConfirmedItemsCursorAndEmptyResultOnlyInTheirAuthorizedScope() =
        runTest {
            val root = temporary.newFolder()
            val first = ArtifactItem("first", "First", ArtifactKind.File, 2_000)
            val second = ArtifactItem("second", "Second", ArtifactKind.Presentation, 1_000)
            val prefix = ConfirmedArtifactCatalog(ArtifactPage(listOf(first), "page-2"), 3_000)
            val all = prefix.copy(page = ArtifactPage(listOf(first, second), null))
            val empty = ConfirmedArtifactCatalog(ArtifactPage(emptyList(), null), 4_000)
            val items =
                listOf(
                    RelatedChatResource(CHAT_PROJECT, "Related chat", CHAT_DATE, true),
                )
            val relations = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(items, 4_000))
            val workflows =
                ConfirmedWorkflowResources(listOf(WorkflowResource("workflow", "Release")), 5_000)
            withArtifactCache(root) { artifacts ->
                assertNull(artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, prefix, appendedTo = null)
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix)
                artifacts.saveArtifactCatalog(CHAT_PROJECT, empty, appendedTo = null)
                artifacts.saveRelatedResources(CHAT_PERSONAL, relations)
                artifacts.saveWorkflowResources(workflows)
            }
            val reopened = cache(root)
            for (owner in
                listOf(
                    identity.copy(workspaceId = "different"),
                    identity.copy(userId = "different"),
                    identity.copy(authorizationScope = "different"),
                )) reopened.withLease(owner) {
                val artifacts = ChatArtifactCache(it)
                assertNull("$owner", artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                assertNull("$owner", artifacts.loadRelatedResources(CHAT_PERSONAL))
                assertNull("$owner", artifacts.loadWorkflowResources())
            }
            reopened.withLease(identity.copy(sessionId = "new")) {
                val artifacts = ChatArtifactCache(it)
                assertEquals(all, artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(relations, artifacts.loadRelatedResources(CHAT_PERSONAL))
                assertEquals(workflows, artifacts.loadWorkflowResources())
                artifacts.saveRelatedResources(CHAT_PERSONAL, null)
                assertNull(artifacts.loadRelatedResources(CHAT_PERSONAL))
                assertEquals(workflows, artifacts.loadWorkflowResources())
                artifacts.deleteRelatedResources(CHAT_PERSONAL)
                assertNull(artifacts.loadRelatedResources(CHAT_PERSONAL))
                assertEquals(workflows, artifacts.loadWorkflowResources())
                artifacts.saveWorkflowResources(null)
                assertNull(artifacts.loadWorkflowResources())
                assertEquals(empty, artifacts.loadArtifactCatalog(CHAT_PROJECT))
                artifacts.invalidateArtifactCatalogs(setOf(second.id))
                assertNull(artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(empty, artifacts.loadArtifactCatalog(CHAT_PROJECT))
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, prefix, appendedTo = null)
                artifacts.deleteArtifactCatalog(CHAT_PERSONAL)
                assertNull(artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(empty, artifacts.loadArtifactCatalog(CHAT_PROJECT))
                artifacts.deleteArtifactCatalog()
                assertNull(artifacts.loadArtifactCatalog(CHAT_PROJECT))
            }
        }

    @Test
    fun artifactAppendWritesOnlyTheTailWhenTheStoredPrefixMatches() = runTest {
        val root = temporary.newFolder()
        val first = ArtifactItem("first", "First", ArtifactKind.File, 2_000)
        val second = ArtifactItem("second", "Second", ArtifactKind.Image, 1_000)
        val prefix = ConfirmedArtifactCatalog(ArtifactPage(listOf(first), "more"), 3_000)
        val all = prefix.copy(page = ArtifactPage(listOf(first, second), null))
        withArtifactCache(root) { it.saveArtifactCatalog(CHAT_PERSONAL, prefix, appendedTo = null) }
        // Make a redundant rewrite observable even when it would restore identical rows.
        execSql(
            root,
            "CREATE TRIGGER keep_prefix BEFORE INSERT ON chat_artifact_items " +
                "WHEN NEW.position = 0 BEGIN SELECT RAISE(ABORT, 'rewrote prefix'); END",
        )
        withArtifactCache(root) { it.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix) }
        withArtifactCache(root) { assertEquals(all, it.loadArtifactCatalog(CHAT_PERSONAL)) }
    }

    @Test
    fun artifactAppendReplacesTheWholePageWhenTheStoredPrefixHasChanged() = runTest {
        val first = ArtifactItem("first", "First", ArtifactKind.File, 2_000)
        val second = ArtifactItem("second", "Second", ArtifactKind.Image, 1_000)
        val prefix = ConfirmedArtifactCatalog(ArtifactPage(listOf(first), "more"), 3_000)
        val all = prefix.copy(page = ArtifactPage(listOf(first, second), null))
        val previous = prefix.copy(page = ArtifactPage(listOf(first.copy(id = "old")), "more"))
        val store = cache()

        for ((owner, stored) in
            listOf(
                identity.copy(authorizationScope = "admin") to previous,
                identity to previous.copy(confirmedAt = 2_999),
                identity to previous.copy(page = previous.page.copy(nextCursor = "other")),
            )) {
            store.withLease(owner) {
                ChatArtifactCache(it).saveArtifactCatalog(CHAT_PERSONAL, stored, appendedTo = null)
            }
            store.withLease {
                val artifacts = ChatArtifactCache(it)
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix)
                assertEquals("$owner $stored", all, artifacts.loadArtifactCatalog(CHAT_PERSONAL))
            }
        }
    }

    @Test
    fun existingRelatedRowsRestoreOnlyConfirmedSections() = runTest {
        val root = temporary.newFolder()
        val related =
            ConfirmedRelatedChats(communicating = ConfirmedRelatedChatRead(emptyList(), 4_000))
        withArtifactCache(root) {
            it.saveRelatedResources(CHAT_PERSONAL, related)
            it.saveRelatedResources(CHAT_PROJECT, related)
        }
        execSql(
            root,
            """UPDATE chat_related_resources SET payload = '{"communicating":{"items":[],"confirmedAt":4000}}' WHERE threadId = '$CHAT_PERSONAL'""",
            """UPDATE chat_related_resources SET payload = '{"created":null}' WHERE threadId = '$CHAT_PROJECT'""",
        )
        withArtifactCache(root) {
            assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            assertNull(it.loadRelatedResources(CHAT_PROJECT))
        }
    }

    @Test
    fun freshRelationsCanReplaceAnUnreadableCacheAndPreserveEachOthersData() = runTest {
        val root = temporary.newFolder()
        val workflows =
            ConfirmedWorkflowResources(listOf(WorkflowResource("workflow", "Release")), 5_000)
        val related = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(emptyList(), 6_000))
        withArtifactCache(root) {
            it.saveRelatedResources(CHAT_PERSONAL, related)
            it.saveWorkflowResources(workflows)
        }
        execSql(root, "UPDATE chat_related_resources SET payload = '{'")

        withArtifactCache(root) {
            assertNull(it.loadRelatedResources(CHAT_PERSONAL))
            assertEquals(workflows, it.loadWorkflowResources())
            it.saveRelatedResources(CHAT_PERSONAL, related)
        }
        withArtifactCache(root) {
            assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            assertEquals(workflows, it.loadWorkflowResources())
        }
    }

    @Test
    fun unreadSnapshotReopensOnlyForTheSameAuthorizedWorkspaceAndAccount() = runTest {
        val root = temporary.newFolder()
        val snapshot = CachedUnread(1_000L, mapOf(CHAT_PERSONAL to CHAT_DATE))
        cache(root).withLease { assertTrue(it.saveUnread(snapshot)) }
        val reopened = cache(root)
        val returning = reopened.open(identity.copy(sessionId = "session-b")) { true }
        assertEquals(snapshot, returning.loadUnread())

        for (replacement in
            listOf(
                identity.copy(workspaceId = "org-b"),
                identity.copy(userId = "user-b"),
                identity.copy(authorizationScope = "admin"),
                identity.copy(apiOrigin = "https://other.okou.ai/"),
            )) reopened.withLease(replacement) { assertNull("$replacement", it.loadUnread()) }
        assertCancelled { returning.saveUnread(snapshot) }
        reopened.withLease { assertEquals(snapshot, it.loadUnread()) }
    }

    @Test
    fun corruptUnreadSnapshotCanBeReplacedByAConfirmedSnapshot() = runTest {
        val root = temporary.newFolder().resolve("chat-list")
        val snapshot = CachedUnread(1_000L, mapOf(CHAT_PERSONAL to CHAT_DATE))
        cache(root).withLease { lease ->
            assertTrue(lease.saveUnread(snapshot))
            checkNotNull(root.listFiles()).single().writeText("{")
            assertNull(lease.loadUnread())

            assertTrue(lease.saveUnread(snapshot))
            assertEquals(snapshot, lease.loadUnread())
        }
    }

    @Test
    fun projectDatasetReopensWithoutAChatCacheAndRejectsStaleOrUnauthorizedWrites() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val snapshot = projectCheckpoint(project("Before"))
        val renamed =
            snapshot.copy(
                events =
                    json
                        .decodeFromString<ProjectEvents>(
                            """{"events":[{"id":"$SECOND_EVENT","seqId":23,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"2026-11-14T00:00:00Z"}],"hasMore":false}""",
                        )
                        .events,
            )
        store.withLeaseAndCloseStore {
            assertTrue(it.saveProjects(snapshot, 1234))
            assertTrue(it.saveProjects(renamed, 2345))
            assertFalse(it.saveProjects(snapshot, 1234))
            assertNull(it.load())
        }
        cache(root).withLease(identity.copy(sessionId = "renewed")) {
            val saved = checkNotNull(it.loadProjects())
            assertEquals(renamed, saved.checkpoint)
            assertEquals(2345L, saved.confirmedAt)
            assertEquals("After", replayProjects(saved.checkpoint).single().name)
        }
        store.withLease(identity.copy(workspaceId = "other")) { assertNull(it.loadProjects()) }
        store.withLease(identity.copy(authorizationScope = "restricted")) {
            assertNull(it.loadProjects())
            it.saveProjects(snapshot, 3456)
            assertEquals(snapshot, checkNotNull(it.loadProjects()).checkpoint)
        }
    }

    @Test
    fun fullTailCursorAndReferencesReopenTogetherAndRetainDeferredProjectMembership() = runTest {
        val root = temporary.newFolder()
        val projectUpdate =
            event(17, "project_updated", extra = ""","projectId":"$CHAT_PROJECT"""", at = time(1))
        val savedHost =
            event(
                18,
                "computer_use_host_updated",
                extra = ""","cloudBrowserEnabled":false""",
                at = time(2),
            )
        val deferred = checkpoint("$projectUpdate,$savedHost")
        cache(root).withLeaseAndCloseStore { it.save(deferred, 1234) }
        cache(root).withLeaseAndCloseStore(identity.copy(sessionId = "renewed-session")) { lease ->
            val saved = checkNotNull(lease.load())
            assertEquals(deferred, saved.checkpoint)
            assertEquals(ChatCursor(uuid(18), 18), saved.checkpoint.cursor)
            assertEquals(1234L, saved.confirmedAt)
            ChatListApiFixture().use { fixture ->
                val currentHost =
                    event(
                        24,
                        "computer_use_host_updated",
                        extra = ""","cloudBrowserEnabled":true""",
                        at = time(3),
                    )
                fixture.events = {
                    eventsJson(secondEvent(), currentHost).toJsonResponse()
                }
                val confirmed =
                    ChatListSync(fixture.service.chatList).synchronize(saved.checkpoint).checkpoint
                val row = replayChats(confirmed).single()
                assertEquals(CHAT_PERSONAL, row.id)
                assertEquals(CHAT_PROJECT, row.projectId)
                assertEquals(time(1), row.updatedAt)
                assertEquals(ChatCursor(uuid(24), 24), confirmed.cursor)
                lease.save(confirmed, 2345)
            }
        }
        cache(root).withLease {
            val restored = checkNotNull(it.load()).checkpoint
            assertEquals(ChatCursor(uuid(24), 24), restored.cursor)
            assertEquals(time(1), replayChats(restored).single().updatedAt)
        }
    }

    @Test
    fun scopesStayIndependentAndAuthorizationChangesRequireCanonicalRebuild() = runTest {
        val store = cache()
        store.withLease { it.save(checkpoint(), 1234) }
        for (other in
            listOf(
                identity.copy(apiOrigin = "https://preview.okou.ai"),
                identity.copy(userId = "user-b"),
                identity.copy(workspaceId = "org-b"),
            )) store.withLease(other) {
            assertNull("$other", it.load())
            it.save(checkpoint(), 2345)
        }
        store.withLease { assertEquals(1234L, it.load()?.confirmedAt) }
        store.withLease(identity.copy(authorizationScope = "restricted")) {
            assertNull(it.load())
            val rebuilt = checkpoint(secondEvent())
            it.save(rebuilt, 3456)
            assertEquals(rebuilt, checkNotNull(it.load()).checkpoint)
        }
    }

    @Test
    fun historyAuthorizationAndEventVersionMismatchesRequireAFullReplacement() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val restricted = identity.copy(authorizationScope = "restricted")
        val rows = listOf(historyEvent("first", 1), historyEvent("last", 2))
        val full = historyCheckpoint(rows)
        val visible = full.copy(rows = rows.takeLast(1))
        store.withLease { it.saveHistory(full, 1234) }
        store.withLeaseAndCloseStore(restricted) {
            assertNull(it.loadHistory(CHAT_PERSONAL))
            it.saveHistory(visible, 2345)
            assertEquals(visible, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
        val sql =
            "UPDATE history_scopes SET eventVersion = ${ApiHeaders.CHAT_EVENT_SCHEMA_VERSION - 1}"
        execSql(root, sql)
        store.withLease(restricted) {
            assertNull(it.loadHistory(CHAT_PERSONAL))
            it.saveHistory(full, 3456)
            assertEquals(full, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun corruptDatabaseReopensAndAcceptsConfirmedSnapshots() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val original = checkpoint()
        val unread = CachedUnread(1234, mapOf(CHAT_PERSONAL to CHAT_DATE))
        store.withLeaseAndCloseStore {
            it.save(original, 1234)
            assertTrue(it.saveUnread(unread))
        }
        root.resolve("chats.db").writeText("This is not a SQLite database.")
        root.resolve("chats.db-wal").writeText("stale wal")
        root.resolve("chats.db-shm").writeText("stale shm")
        root.resolve("chats.db-journal").writeText("stale journal")

        store.withLeaseAndCloseStore { lease ->
            val chats: ChatListCache = lease
            val projects: ProjectListCache = lease
            val before = projects.databaseEpoch
            assertNull(chats.load())
            assertFalse(root.resolve("chats.db-journal").exists())
            assertEquals(unread, chats.loadUnread())
            assertTrue(projects.databaseEpoch > before)
            assertEquals(projects.databaseEpoch, chats.saveWithEpoch(original, 2345))
        }
        store.withLease {
            assertEquals(original, it.load()?.checkpoint)
            assertEquals(2345L, it.load()?.confirmedAt)
        }
    }

    @Test
    fun retiredLeaseCannotOverwriteReplacementEvenForTheSameDurableScope() = runTest {
        val store = cache()
        val old = store.open(identity) { true }
        store.withLease(identity.copy(sessionId = "new-session")) { replacement ->
            val newer = checkpoint(secondEvent())
            replacement.save(newer, 2345)
            assertCancelled { old.save(checkpoint(), 1234) }
            assertEquals(newer.cursor, checkNotNull(replacement.load()).checkpoint.cursor)
        }
        old.close()
    }

    @Test
    fun olderSyncCannotReplaceNewerTailAndRebaseReplacesTheSnapshotAndTailTogether() = runTest {
        val store = cache()
        store.withLease { lease ->
            val original = checkpoint()
            assertTrue(lease.save(original, 1234))
            val newer = checkpoint(chatEventWire() + "," + renamedEvent())
            assertTrue(lease.save(newer, 2345))
            assertFalse(lease.save(original, 1234))
            assertEquals(newer, checkNotNull(lease.load()).checkpoint)
            val rebasedRows =
                shuffledSnapshotRows().map {
                    if (it.id == CHAT_PERSONAL) it.copy(title = "New title") else it
                }
            val rebased =
                ChatCheckpoint(ChatArchive(rebasedRows), newer.cursor, emptyList(), newer.cursor)
            assertTrue(lease.save(rebased, 3456))
            store.close()
            store.withLease {
                val saved = checkNotNull(it.load())
                assertEquals(rebased, saved.checkpoint)
                val expected = rebasedRows.map { row -> row.id }
                assertEquals(expected, saved.checkpoint.archive.chatThreads.map { row -> row.id })
                val actual =
                    replayChats(saved.checkpoint).first { row -> row.id == CHAT_PERSONAL }.title
                assertEquals("New title", actual)
            }
        }
    }

    @Test
    fun failedTransactionKeepsPreviousSnapshotTailCursorAndReferences() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val rawEvents =
            renamedChatWire("88888888-8888-4888-8888-888888888888", 18, "Before failure")
        val initialTail = decodeChatEvents(rawEvents)
        val original =
            ChatCheckpoint(
                ChatArchive(shuffledSnapshotRows()),
                ChatCursor(CHAT_EVENT, 17),
                initialTail,
                initialTail.last().cursor(),
            )
        store.withLeaseAndCloseStore { it.save(original, 1234) }
        // Fault at the real disk boundary after the transaction has begun replacing its snapshot.
        val sql =
            "CREATE TRIGGER fail_event BEFORE INSERT ON chat_thread_events BEGIN SELECT RAISE(ABORT, 'disk failure fixture'); END"
        execSql(root, sql)
        store.withLease { lease ->
            val cursor = original.cursor
            val replacementTail = decodeChatEvents(renamedEvent())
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
    fun foregroundReadsSeeTheCommittedSnapshotWhileHistoryWarmingHoldsTheWriter() = runTest {
        val lease = cache().open(identity) { true }
        val list = checkpoint()
        lease.save(list, 1234)
        val first = historyEvent("first", 1)
        val initial = historyCheckpoint(listOf(first))
        lease.saveHistory(initial, 1234)
        val next = historyEvent("next", 2)
        val entered = RequestBarrier()
        val writer = async {
            lease.saveWarmedHistory(
                historyCheckpoint(listOf(first, next)),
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
        assertEquals(listOf(first, next), lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.rows)
    }

    @Test
    fun retirementDuringAWriteRollsBackWithoutDeletingThePreviousConfirmedCache() = runTest {
        val root = temporary.newFolder()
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
        val store = chatCacheStoreWithDriver(root, driver).also { caches += it }
        val original = checkpoint()
        val old = store.open(identity) { true }
        try {
            old.save(original, 1234)
            holdInsert.set(true)
            val writer =
                async(Dispatchers.IO) {
                    runCatching {
                        old.save(
                            checkpoint(chatEventWire() + "," + renamedEvent("Personal chat")),
                            2345,
                        )
                    }
                }
            entered.await()
            store.withLease(identity.copy(sessionId = "replacement")) { replacement ->
                withContext(Dispatchers.IO) {
                    val reading = async(start = CoroutineStart.UNDISPATCHED) { replacement.load() }
                    assertFalse(reading.isCompleted)
                    entered.release()
                    assertTrue(writer.await().exceptionOrNull() is CancellationException)
                    assertEquals(original, checkNotNull(reading.await()).checkpoint)
                }
            }
        } finally {
            entered.release()
            old.close()
        }
    }

    @Test
    fun unreadableCacheCanBeRebuiltAndUnsupportedDatabaseVersionIsDisposable() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val original = checkpoint()
        store.withLeaseAndCloseStore { it.save(original, 1234) }
        execSql(root, "UPDATE chat_thread_events SET payload = '{'")
        store.withLeaseAndCloseStore { lease ->
            assertTrue(runCatching { lease.load() }.isFailure)
            lease.save(original, 2345)
            assertEquals(original, checkNotNull(lease.load()).checkpoint)
        }
        execSql(root, "PRAGMA user_version = 99")
        store.withLease {
            assertNull(it.load())
            it.save(original, 3456)
            assertEquals(original, checkNotNull(it.load()).checkpoint)
        }
    }

    @Test
    fun largeSnapshotAndLargeIndividualRowsReopenWithoutDroppingOtherScopes() = runTest {
        val store = cache()
        val row = replayChats(checkpoint()).single()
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
        store.withLease { it.save(snapshot, 1234) }
        store.withLeaseAndCloseStore(identity.copy(workspaceId = "org-b")) {
            it.save(checkpoint(), 2345)
        }
        store.withLease {
            val restored = checkNotNull(it.load()).checkpoint
            assertEquals(rows.map { it.id }, restored.archive.chatThreads.map { it.id })
            val rowsMatch =
                restored.archive.chatThreads.zip(rows).all { (saved, expected) ->
                    saved == expected
                }
            assertTrue(rowsMatch)
        }
        store.withLease(identity.copy(workspaceId = "org-b")) {
            val actual = replayChats(checkNotNull(it.load()).checkpoint).single().title
            assertEquals("Personal chat", actual)
        }
    }

    @Test
    fun loadProjectsReusesReplayedRowsAndHistoryAppendSlicesStrictlyNewerRows() = runTest {
        val store = cache()
        val projects =
            projectCheckpoint(
                project("Alpha", createdAt = "2026-11-13T00:00:00Z"),
                project("Beta", "99999999-9999-4999-8999-999999999999", "2026-11-12T00:00:00Z"),
            )
        val historyRows =
            (1L..10L).map { seq ->
                historyEvent(
                    "00000000-0000-4000-8000-${seq.toString().padStart(12, '0')}",
                    seq * 10,
                )
            }
        store.withLease { lease ->
            assertTrue(lease.saveProjects(projects, 1_000))
            assertEquals(replayProjects(projects), checkNotNull(lease.loadProjects()).rows)

            val initial = historyCheckpoint(historyRows.take(5), replaced = true)
            val firstSaved = checkNotNull(lease.saveHistory(initial, 1_000))
            assertFalse(firstSaved.checkpoint.replaced)
            // Re-saving at the same cursor writes zero rows cleanly.
            val sameSaved =
                checkNotNull(lease.saveHistory(firstSaved.checkpoint, 1_500, firstSaved))
            assertEquals(5, sameSaved.checkpoint.rows.size)

            // Appending strictly newer rows writes only the tail suffix via binary search.
            val secondSaved =
                checkNotNull(lease.saveHistory(historyCheckpoint(historyRows), 2_000, sameSaved))
            assertEquals(historyRows, secondSaved.checkpoint.rows)
            val actual = checkNotNull(lease.loadHistory(CHAT_PERSONAL)).checkpoint.rows
            assertEquals(historyRows, actual)
        }
    }
}
