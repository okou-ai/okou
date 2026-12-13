package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.artifacts.ConfirmedRelatedChatRead
import ai.okou.android.artifacts.ConfirmedRelatedChats
import ai.okou.android.artifacts.ConfirmedWorkflowResources
import ai.okou.android.artifacts.RelatedChatResource
import ai.okou.android.artifacts.WorkflowResource
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ChatCacheStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    private val json = Json { ignoreUnknownKeys = true }
    private val caches = mutableListOf<ChatCacheStore>()

    private fun cache(root: File) =
        ChatCacheStore(ApplicationProvider.getApplicationContext(), root).also { caches += it }

    @After fun closeCaches() = runBlocking { caches.forEach { it.close() } }

    private fun checkpoint(events: String = chatEventWire()): ChatCheckpoint {
        val page = json.decodeFromString<ChatEvents>("""{"events":[$events],"hasMore":false}""")
        return ChatCheckpoint(
            ChatArchive(emptyList()),
            ChatCursor(),
            page.events,
            page.events.last().cursor(),
        )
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
        store
            .open(identity) { true }
            .use {
                it.saveReadingAnchor(CHAT_PERSONAL, position)
                it.saveReadingAnchor(CHAT_IN_PROJECT, position)
                it.interruptRemoval(CHAT_PERSONAL)
                assertNull(it.loadReadingAnchor(CHAT_PERSONAL))
                assertEquals(position, it.loadReadingAnchor(CHAT_IN_PROJECT))
            }
        val snapshot = ChatCacheSnapshot(root, store)
        store
            .open(identity) { true }
            .use {
                it.deleteHistory(CHAT_PERSONAL)
                it.interruptRemoval(CHAT_IN_PROJECT)
                assertNull(it.loadReadingAnchor(CHAT_IN_PROJECT))
            }
        snapshot.restore()
        store
            .open(identity) { true }
            .use {
                assertNull(it.loadReadingAnchor(CHAT_PERSONAL))
                assertEquals(position, it.loadReadingAnchor(CHAT_IN_PROJECT))
            }
    }

    @Test
    fun startupPreparationIsScopedAndDoesNotReplaceTheActiveLease() = runTest {
        val store = cache(temporary.newFolder())
        val checkpoint = checkpoint()
        store
            .open(identity) { true }
            .use { lease ->
                assertNull(store.prepareChatList(identity, Dispatchers.Default))
                lease.save(checkpoint, 1234)

                val prepared = checkNotNull(store.prepareChatList(identity, Dispatchers.Default))
                assertEquals(identity, prepared.identity)
                assertEquals(checkpoint, prepared.saved.checkpoint)
                assertEquals(replayChatList(checkpoint), prepared.rows)
                assertNull(
                    store.prepareChatList(identity.copy(userId = "other"), Dispatchers.Default),
                )
                assertNull(
                    store.prepareChatList(
                        identity.copy(authorizationScope = "changed"),
                        Dispatchers.Default,
                    ),
                )
                assertEquals(checkpoint, lease.load()?.checkpoint)
            }
    }

    @Test
    fun upgradingVersionTwoPreservesChatAndProjectCache() = runTest {
        val root = temporary.newFolder()
        val original = checkpoint()
        val projects =
            ProjectCheckpoint(
                ProjectArchive(
                    listOf(ConfirmedProject(CHAT_PROJECT, "Example", CHAT_DATE, CHAT_DATE)),
                    null,
                    0,
                ),
            )
        val store = cache(root)
        store
            .open(identity) { true }
            .use {
                it.save(original, 1234)
                it.saveProjects(projects, 2345)
            }
        store.close()

        val database = root.resolve("chats.db")
        val driver = BundledSQLiteDriver()
        driver.open(database.path).use {
            it.execSQL(
                "ALTER TABLE chat_scopes ADD COLUMN projectsEnabled INTEGER NOT NULL DEFAULT 0",
            )
            it.execSQL("ALTER TABLE chat_scopes ADD COLUMN hasAgents INTEGER NOT NULL DEFAULT 0")
            it.execSQL(
                "CREATE TABLE chat_agents (scope TEXT NOT NULL, id TEXT NOT NULL, position INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY (scope, id), FOREIGN KEY (scope) REFERENCES chat_scopes(scope) ON DELETE CASCADE)",
            )
            it.execSQL("DROP TABLE chat_artifact_items")
            it.execSQL("DROP TABLE chat_artifact_catalogs")
            it.execSQL("DROP TABLE chat_related_resources")
            it.execSQL("ALTER TABLE project_scopes DROP COLUMN hasArchiveMetadata")
            it.execSQL("PRAGMA user_version = 2")
        }

        val upgraded = cache(root)
        upgraded
            .open(identity) { true }
            .use {
                val chats = checkNotNull(it.load())
                assertEquals(original, chats.checkpoint)
                assertEquals(1234L, chats.confirmedAt)
                val savedProjects = checkNotNull(it.loadProjects())
                assertEquals(projects, savedProjects.checkpoint)
                assertEquals(2345L, savedProjects.confirmedAt)
                assertFalse(savedProjects.hasArchiveMetadata)
            }
        upgraded.close()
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
            val relations =
                ConfirmedRelatedChats(
                    created =
                        ConfirmedRelatedChatRead(
                            listOf(
                                RelatedChatResource(CHAT_PROJECT, "Related chat", CHAT_DATE, true),
                            ),
                            4_000,
                        ),
                )
            val workflows =
                ConfirmedWorkflowResources(listOf(WorkflowResource("workflow", "Release")), 5_000)
            val store = cache(root)
            store
                .open(identity) { true }
                .use { lease ->
                    assertNull(lease.loadArtifactCatalog(CHAT_PERSONAL))
                    lease.saveArtifactCatalog(CHAT_PERSONAL, prefix, appendedTo = null)
                    lease.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix)
                    lease.saveArtifactCatalog(CHAT_PROJECT, empty, appendedTo = null)
                    lease.saveRelatedResources(CHAT_PERSONAL, relations)
                    lease.saveWorkflowResources(CHAT_PERSONAL, workflows)
                }
            store.close()
            val reopened = cache(root)
            for (owner in
                listOf(
                    identity.copy(workspaceId = "different"),
                    identity.copy(userId = "different"),
                    identity.copy(authorizationScope = "different"),
                )) {
                reopened
                    .open(owner) { true }
                    .use { lease ->
                        assertNull(lease.loadArtifactCatalog(CHAT_PERSONAL))
                        assertNull(lease.loadRelatedResources(CHAT_PERSONAL))
                        assertNull(lease.loadWorkflowResources(CHAT_PERSONAL))
                    }
            }
            reopened
                .open(identity.copy(sessionId = "new")) { true }
                .use { lease ->
                    assertEquals(all, lease.loadArtifactCatalog(CHAT_PERSONAL))
                    assertEquals(relations, lease.loadRelatedResources(CHAT_PERSONAL))
                    assertEquals(workflows, lease.loadWorkflowResources(CHAT_PERSONAL))
                    assertNull(lease.loadWorkflowResources(CHAT_PROJECT))
                    lease.saveRelatedResources(CHAT_PERSONAL, null)
                    assertNull(lease.loadRelatedResources(CHAT_PERSONAL))
                    assertEquals(workflows, lease.loadWorkflowResources(CHAT_PERSONAL))
                    lease.deleteRelatedResources(CHAT_PERSONAL)
                    assertNull(lease.loadRelatedResources(CHAT_PERSONAL))
                    assertNull(lease.loadWorkflowResources(CHAT_PERSONAL))
                    assertEquals(empty, lease.loadArtifactCatalog(CHAT_PROJECT))
                    lease.deleteArtifactCatalog(CHAT_PERSONAL)
                    assertNull(lease.loadArtifactCatalog(CHAT_PERSONAL))
                    assertEquals(empty, lease.loadArtifactCatalog(CHAT_PROJECT))
                    lease.deleteArtifactCatalog()
                    assertNull(lease.loadArtifactCatalog(CHAT_PROJECT))
                }
        }

    @Test
    fun freshRelationsCanReplaceAnUnreadableCacheAndPreserveEachOthersData() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val workflows =
            ConfirmedWorkflowResources(listOf(WorkflowResource("workflow", "Release")), 5_000)
        val related = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(emptyList(), 6_000))
        store.open(identity) { true }.use { it.saveWorkflowResources(CHAT_PERSONAL, workflows) }
        store.close()
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use {
            it.execSQL("UPDATE chat_related_resources SET payload = '{'")
        }

        val reopened = cache(root)
        reopened
            .open(identity) { true }
            .use {
                it.saveRelatedResources(CHAT_PERSONAL, related)
                it.saveWorkflowResources(CHAT_PERSONAL, workflows)
            }
        reopened.close()
        cache(root)
            .open(identity) { true }
            .use {
                assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
                assertEquals(workflows, it.loadWorkflowResources(CHAT_PERSONAL))
            }
    }

    @Test
    fun unreadSnapshotReopensOnlyForTheSameAuthorizedWorkspaceAndAccount() = runTest {
        val root = temporary.newFolder()
        val snapshot = CachedUnread(1_000L, mapOf(CHAT_PERSONAL to CHAT_DATE))
        val original = cache(root).open(identity) { true }
        assertTrue(original.saveUnread(snapshot))
        original.close()
        val reopened = cache(root)
        val returning = reopened.open(identity.copy(sessionId = "session-b")) { true }
        assertEquals(snapshot, returning.loadUnread())

        for (replacement in
            listOf(
                identity.copy(workspaceId = "org-b"),
                identity.copy(userId = "user-b"),
                identity.copy(authorizationScope = "admin"),
                identity.copy(apiOrigin = "https://other.okou.ai/"),
            )) {
            reopened.open(replacement) { true }.use { assertNull(it.loadUnread()) }
        }
        assertTrue(
            runCatching { returning.saveUnread(snapshot) }.exceptionOrNull()
                is CancellationException,
        )
        reopened.open(identity) { true }.use { assertEquals(snapshot, it.loadUnread()) }
    }

    @Test
    fun corruptUnreadSnapshotCanBeReplacedByAConfirmedSnapshot() = runTest {
        val root = temporary.newFolder().resolve("chat-list")
        val snapshot = CachedUnread(1_000L, mapOf(CHAT_PERSONAL to CHAT_DATE))
        cache(root)
            .open(identity) { true }
            .use { lease ->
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
        val snapshot =
            ProjectCheckpoint(
                ProjectArchive(
                    listOf(ConfirmedProject(CHAT_PROJECT, "Before", CHAT_DATE, CHAT_DATE)),
                    null,
                    0,
                ),
            )
        val renamed =
            snapshot.copy(
                events =
                    json
                        .decodeFromString<ProjectEvents>(
                            """{"events":[{"id":"77777777-7777-4777-8777-777777777777","seqId":23,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"2026-11-14T00:00:00Z"}],"hasMore":false}""",
                        )
                        .events,
            )
        store
            .open(identity) { true }
            .use {
                assertTrue(it.saveProjects(snapshot, 1234))
                assertTrue(it.saveProjects(renamed, 2345))
                assertFalse(it.saveProjects(snapshot, 1234))
                assertNull(it.load())
            }
        store.close()
        cache(root)
            .open(identity.copy(sessionId = "renewed")) { true }
            .use {
                val saved = checkNotNull(it.loadProjects())
                assertEquals(renamed, saved.checkpoint)
                assertEquals(2345L, saved.confirmedAt)
                assertEquals("After", replayProjects(saved.checkpoint).single().name)
            }
        store
            .open(identity.copy(workspaceId = "other")) { true }
            .use { assertNull(it.loadProjects()) }
        store
            .open(identity.copy(authorizationScope = "restricted")) { true }
            .use {
                assertNull(it.loadProjects())
                it.saveProjects(snapshot, 3456)
                assertEquals(snapshot, checkNotNull(it.loadProjects()).checkpoint)
            }
    }

    @Test
    fun fullTailCursorAndReferencesReopenTogetherAndRetainDeferredProjectMembership() = runTest {
        val root = temporary.newFolder()
        val first = cache(root)
        val deferred =
            checkpoint(
                chatEventWire(kind = "project_updated", extra = ",\"projectId\":\"$CHAT_PROJECT\""),
            )
        first.open(identity) { true }.use { it.save(deferred, 1234) }
        first.close()
        val reopened = cache(root)
        reopened
            .open(identity.copy(sessionId = "renewed-session")) { true }
            .use { lease ->
                val saved = checkNotNull(lease.load())
                assertEquals(deferred.cursor, saved.checkpoint.cursor)
                assertEquals(1234L, saved.confirmedAt)
                ChatListApiFixture().use { fixture ->
                    fixture.events = {
                        jsonResponse(
                            """{"events":[${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23)}],"hasMore":false}""",
                        )
                    }
                    val confirmed =
                        ChatListSync(fixture.service).synchronize(saved.checkpoint).checkpoint
                    assertEquals(CHAT_PROJECT, replayChats(confirmed).single().projectId)
                    assertEquals(CHAT_PERSONAL, replayChats(confirmed).single().id)
                    lease.save(confirmed, 2345)
                }
            }
        reopened.close()
        cache(root)
            .open(identity) { true }
            .use { assertEquals(23L, checkNotNull(it.load()).checkpoint.cursor.seqId) }
    }

    @Test
    fun scopesStayIndependentAndAuthorizationChangesRequireCanonicalRebuild() = runTest {
        val store = cache(temporary.newFolder())
        store.open(identity) { true }.use { it.save(checkpoint(), 1234) }
        for (other in
            listOf(
                identity.copy(apiOrigin = "https://preview.okou.ai"),
                identity.copy(userId = "user-b"),
                identity.copy(workspaceId = "org-b"),
            )) {
            store
                .open(other) { true }
                .use {
                    assertNull(it.load())
                    it.save(checkpoint(), 2345)
                }
        }
        store.open(identity) { true }.use { assertEquals(1234L, it.load()?.confirmedAt) }
        store
            .open(identity.copy(authorizationScope = "restricted")) { true }
            .use {
                assertNull(it.load())
                val rebuilt =
                    checkpoint(chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23))
                it.save(rebuilt, 3456)
                assertEquals(rebuilt, checkNotNull(it.load()).checkpoint)
            }
    }

    @Test
    fun historyAuthorizationAndEventVersionMismatchesRequireAFullReplacement() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val restricted = identity.copy(authorizationScope = "restricted")
        val rows =
            listOf(
                HistoryEvent.decode(historyEventWire(id = "first", seq = 1)),
                HistoryEvent.decode(historyEventWire(id = "last", seq = 2)),
            )
        val full = HistoryCheckpoint(CHAT_PERSONAL, rows, HistoryCursor("last", 2))
        val visible = full.copy(rows = rows.takeLast(1))
        store.open(identity) { true }.use { it.saveHistory(full, 1234) }
        store
            .open(restricted) { true }
            .use {
                assertNull(it.loadHistory(CHAT_PERSONAL))
                it.saveHistory(visible, 2345)
                assertEquals(visible, it.loadHistory(CHAT_PERSONAL)?.checkpoint)
            }
        store.close()
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use {
            it.execSQL(
                "UPDATE history_scopes SET eventVersion = ${ApiHeaders.CHAT_EVENT_SCHEMA_VERSION - 1}",
            )
        }
        store
            .open(restricted) { true }
            .use {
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
        store
            .open(identity) { true }
            .use {
                it.save(original, 1234)
                assertTrue(it.saveUnread(unread))
            }
        store.close()
        root.resolve("chats.db").writeText("This is not a SQLite database.")
        root.resolve("chats.db-wal").writeText("stale wal")
        root.resolve("chats.db-shm").writeText("stale shm")
        root.resolve("chats.db-journal").writeText("stale journal")

        store
            .open(identity) { true }
            .use {
                assertNull(it.load())
                assertFalse(root.resolve("chats.db-journal").exists())
                assertEquals(unread, it.loadUnread())
                assertTrue(it.save(original, 2345))
            }
        store.close()
        store
            .open(identity) { true }
            .use {
                assertEquals(original, it.load()?.checkpoint)
                assertEquals(2345L, it.load()?.confirmedAt)
            }
    }

    @Test
    fun retiredLeaseCannotOverwriteReplacementEvenForTheSameDurableScope() = runTest {
        val store = cache(temporary.newFolder())
        val old = store.open(identity) { true }
        store
            .open(identity.copy(sessionId = "new-session")) { true }
            .use { replacement ->
                val newer =
                    checkpoint(chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23))
                replacement.save(newer, 2345)
                assertTrue(
                    runCatching { old.save(checkpoint(), 1234) }.exceptionOrNull()
                        is CancellationException,
                )
                assertEquals(newer.cursor, checkNotNull(replacement.load()).checkpoint.cursor)
            }
        old.close()
    }

    @Test
    fun olderSyncCannotReplaceNewerTailAndRebaseReplacesTheSnapshotAndTailTogether() = runTest {
        val store = cache(temporary.newFolder())
        store
            .open(identity) { true }
            .use { lease ->
                val original = checkpoint()
                assertTrue(lease.save(original, 1234))
                val newer =
                    checkpoint(
                        chatEventWire() +
                            "," +
                            chatEventWire(
                                id = "77777777-7777-4777-8777-777777777777",
                                seq = 23,
                                kind = "renamed",
                                title = "New title",
                            ),
                    )
                assertTrue(lease.save(newer, 2345))
                assertFalse(lease.save(original, 1234))
                assertEquals(newer, checkNotNull(lease.load()).checkpoint)
                val rebased =
                    ChatCheckpoint(
                        ChatArchive(replayChats(newer)),
                        newer.cursor,
                        emptyList(),
                        newer.cursor,
                    )
                assertTrue(lease.save(rebased, 3456))
                store.close()
                store
                    .open(identity) { true }
                    .use {
                        val saved = checkNotNull(it.load())
                        assertEquals(rebased, saved.checkpoint)
                        assertEquals("New title", replayChats(saved.checkpoint).single().title)
                    }
            }
    }

    @Test
    fun failedTransactionKeepsPreviousSnapshotTailCursorAndReferences() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val original = checkpoint()
        store.open(identity) { true }.use { it.save(original, 1234) }
        store.close()
        // Fault at the real disk boundary after the transaction has begun replacing its snapshot.
        SQLiteDatabase.openDatabase(
                root.resolve("chats.db").path,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            .use {
                it.execSQL(
                    "CREATE TRIGGER fail_event BEFORE INSERT ON chat_thread_events BEGIN SELECT RAISE(ABORT, 'disk failure fixture'); END",
                )
            }
        store
            .open(identity) { true }
            .use { lease ->
                val cursor = original.cursor
                val tail =
                    checkpoint(
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 23,
                            kind = "renamed",
                            title = "New title",
                        ),
                    )
                val replacement =
                    tail.copy(archive = ChatArchive(replayChats(original)), snapshotCursor = cursor)
                assertTrue(runCatching { lease.save(replacement, 2345) }.isFailure)
                val saved = checkNotNull(lease.load())
                assertEquals(original, saved.checkpoint)
                assertEquals(1234L, saved.confirmedAt)
            }
    }

    @Test
    fun foregroundReadsSeeTheCommittedSnapshotWhileHistoryWarmingHoldsTheWriter() = runTest {
        val store = cache(temporary.newFolder())
        val lease = store.open(identity) { true }
        val list = checkpoint()
        lease.save(list, 1234)
        val first = HistoryEvent.decode(historyEventWire(id = "first", seq = 1))
        val initial = HistoryCheckpoint(CHAT_PERSONAL, listOf(first), HistoryCursor("first", 1))
        lease.saveHistory(initial, 1234)
        val next = HistoryEvent.decode(historyEventWire(id = "next", seq = 2))
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val writer = async {
            lease.saveWarmedHistory(
                HistoryCheckpoint(CHAT_PERSONAL, listOf(first, next), HistoryCursor("next", 2)),
                2345,
                lease.warmBaselineFor(CHAT_PERSONAL),
            ) {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                null
            }
        }
        try {
            entered.await()
            assertEquals(initial, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
            assertEquals(list, lease.load()?.checkpoint)
        } finally {
            release.countDown()
        }
        writer.await()
        assertEquals(listOf(first, next), lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.rows)
    }

    @Test
    fun retirementDuringAWriteRollsBackWithoutDeletingThePreviousConfirmedCache() = runTest {
        val root = temporary.newFolder()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val holdInsert = AtomicBoolean(false)
        val native = BundledSQLiteDriver()
        val driver =
            object : SQLiteDriver by native {
                override fun open(fileName: String): SQLiteConnection {
                    val connection = native.open(fileName)
                    return object : SQLiteConnection by connection {
                        override fun prepare(sql: String): SQLiteStatement {
                            val statement = connection.prepare(sql)
                            return object : SQLiteStatement by statement {
                                override fun step(): Boolean {
                                    if (
                                        sql.contains("INSERT") &&
                                            sql.contains("chat_thread_events") &&
                                            holdInsert.compareAndSet(true, false)
                                    ) {
                                        entered.complete(Unit)
                                        check(release.await(5, TimeUnit.SECONDS))
                                    }
                                    return statement.step()
                                }
                            }
                        }
                    }
                }
            }
        val store =
            ChatCacheStore(root, Dispatchers.IO) { file ->
                    Room.databaseBuilder(
                            ApplicationProvider.getApplicationContext(),
                            ChatCacheDatabase::class.java,
                            file.path,
                        )
                        .setDriver(driver)
                        .setQueryCoroutineContext(Dispatchers.IO)
                        .build()
                }
                .also { caches += it }
        val original = checkpoint()
        val old = store.open(identity) { true }
        try {
            old.save(original, 1234)
            holdInsert.set(true)
            val writer =
                async(Dispatchers.IO) {
                    runCatching {
                        old.save(
                            checkpoint(
                                chatEventWire() +
                                    "," +
                                    chatEventWire(
                                        id = "77777777-7777-4777-8777-777777777777",
                                        seq = 23,
                                        kind = "renamed",
                                    ),
                            ),
                            2345,
                        )
                    }
                }
            entered.await()
            store
                .open(identity.copy(sessionId = "replacement")) { true }
                .use { replacement ->
                    withContext(Dispatchers.IO) {
                        val reading =
                            async(start = CoroutineStart.UNDISPATCHED) { replacement.load() }
                        assertFalse(reading.isCompleted)
                        release.countDown()
                        assertTrue(writer.await().exceptionOrNull() is CancellationException)
                        assertEquals(original, checkNotNull(reading.await()).checkpoint)
                    }
                }
        } finally {
            release.countDown()
            old.close()
        }
    }

    @Test
    fun unreadableCacheCanBeRebuiltAndUnsupportedDatabaseVersionIsDisposable() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val original = checkpoint()
        store.open(identity) { true }.use { it.save(original, 1234) }
        store.close()
        SQLiteDatabase.openDatabase(
                root.resolve("chats.db").path,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            .use { it.execSQL("UPDATE chat_thread_events SET payload = '{'") }
        store
            .open(identity) { true }
            .use { lease ->
                assertTrue(runCatching { lease.load() }.isFailure)
                lease.save(original, 2345)
                assertEquals(original, checkNotNull(lease.load()).checkpoint)
            }
        store.close()
        SQLiteDatabase.openDatabase(
                root.resolve("chats.db").path,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            .use { it.version = 99 }
        store
            .open(identity) { true }
            .use {
                assertNull(it.load())
                it.save(original, 3456)
                assertEquals(original, checkNotNull(it.load()).checkpoint)
            }
    }

    @Test
    fun largeSnapshotAndLargeIndividualRowsReopenWithoutDroppingOtherScopes() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val row = replayChats(checkpoint()).single()
        val rows =
            (1..300).map {
                row.copy(
                    id = "${it.toString().padStart(8, '0')}-0000-4000-8000-000000000000",
                    title = "Title $it " + "x".repeat(if (it == 1) 3 * 1024 * 1024 else 12_000),
                )
            }
        val snapshot = ChatCheckpoint(ChatArchive(rows), ChatCursor(), emptyList(), ChatCursor())
        store.open(identity) { true }.use { it.save(snapshot, 1234) }
        store
            .open(identity.copy(workspaceId = "org-b")) { true }
            .use { it.save(checkpoint(), 2345) }
        store.close()
        store
            .open(identity) { true }
            .use {
                val restored = checkNotNull(it.load()).checkpoint
                assertEquals(rows.map { it.id }, restored.archive.chatThreads.map { it.id })
                assertTrue(
                    restored.archive.chatThreads.zip(rows).all { (saved, expected) ->
                        saved == expected
                    },
                )
            }
        store
            .open(identity.copy(workspaceId = "org-b")) { true }
            .use {
                assertEquals(
                    "Personal chat",
                    replayChats(checkNotNull(it.load()).checkpoint).single().title,
                )
            }
    }

    @Test
    fun loadProjectsReusesReplayedRowsAndHistoryAppendSlicesStrictlyNewerRows() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val p1 = ConfirmedProject(CHAT_PROJECT, "Alpha", "2026-11-13T00:00:00Z", CHAT_DATE)
        val p2 =
            ConfirmedProject(
                "99999999-9999-4999-8999-999999999999",
                "Beta",
                "2026-11-12T00:00:00Z",
                CHAT_DATE,
            )
        val projects = ProjectCheckpoint(ProjectArchive(listOf(p1, p2), null, 0))
        val historyRows =
            (1L..10L).map { seq ->
                HistoryEvent.decode(
                    ai.okou.android.historyEventWire(
                        id = "00000000-0000-4000-8000-${seq.toString().padStart(12, '0')}",
                        seq = seq * 10,
                    ),
                )
            }
        store
            .open(identity) { true }
            .use { lease ->
                assertTrue(lease.saveProjects(projects, 1_000))
                val loadedProjects = checkNotNull(lease.loadProjects())
                assertEquals(replayProjects(projects), loadedProjects.rows)

                val initial =
                    HistoryCheckpoint(
                        CHAT_PERSONAL,
                        historyRows.take(5),
                        HistoryCursor(historyRows[4].id, historyRows[4].seqId),
                        replaced = true,
                    )
                val firstSaved = checkNotNull(lease.saveHistory(initial, 1_000))
                assertFalse(firstSaved.checkpoint.replaced)
                // Re-saving at the same cursor writes zero rows cleanly.
                val sameSaved =
                    checkNotNull(lease.saveHistory(firstSaved.checkpoint, 1_500, firstSaved))
                assertEquals(5, sameSaved.checkpoint.rows.size)

                // Appending strictly newer rows writes only the tail suffix via binary search.
                val appended =
                    HistoryCheckpoint(
                        CHAT_PERSONAL,
                        historyRows,
                        HistoryCursor(historyRows.last().id, historyRows.last().seqId),
                    )
                val secondSaved = checkNotNull(lease.saveHistory(appended, 2_000, sameSaved))
                assertEquals(historyRows, secondSaved.checkpoint.rows)
                assertEquals(
                    historyRows,
                    checkNotNull(lease.loadHistory(CHAT_PERSONAL)).checkpoint.rows,
                )
            }
    }
}
