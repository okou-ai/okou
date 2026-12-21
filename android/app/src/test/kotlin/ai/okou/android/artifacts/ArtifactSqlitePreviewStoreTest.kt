package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.isAttachmentSqlite
import ai.okou.android.chat.localFilePreviewKind
import ai.okou.android.chat.normalizeAttachmentFilename
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelStore
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactSqlitePreviewStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private class SqliteRoutes(private val api: ChatListApiFixture) {
        private val routes = LinkedHashMap<String, () -> MockResponse>()

        fun database(
            id: String,
            file: String,
            bytes: ByteArray,
            ref: String? = null,
            size: Long = bytes.size.toLong(),
            type: String = "application/vnd.sqlite3",
            date: String = "2026-12-10T10:00:00.000Z",
            path: String = "/artifact-bytes/$file",
            body: (() -> MockResponse)? = null,
        ) {
            val fileUrl = ref?.let { "/artifacts/$it" } ?: api.server.url(path).toString()
            val detailJson =
                """{"id":"$id","title":"$file","kind":"file","createdAt":"$date","updatedAt":"$date","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-$id","filename":"$file","contentType":"$type","size":$size,"url":"$fileUrl","previewImageUrl":null}}"""
            routes["/api/artifacts/catalog/$id"] = { jsonResponse(detailJson) }
            if (ref != null) {
                val dl = api.server.url(path)
                val refJson =
                    """{"artifactId":"$id","url":"$dl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$dl","downloadAllowed":true,"filename":"$file","contentType":"$type","target":{"kind":"file","id":"file-$id"}}"""
                routes["/api/artifact-references/$ref"] = { jsonResponse(refJson) }
            }
            routes[path] = body ?: { MockResponse().setBody(Buffer().write(bytes)) }
        }

        fun resolve(path: String?): MockResponse? = path?.let(routes::get)?.invoke()
    }

    private fun sqliteId(n: Int) = "20000000-2000-4000-8000-" + n.toString().padStart(12, '0')

    private fun createSqliteBytes(vararg statements: String): ByteArray {
        val file = File(temporary.newFolder(), "fixture.sqlite")
        BundledSQLiteDriver().open(file.path).use { connection ->
            for (sql in statements) {
                connection.execSQL(sql)
            }
        }
        return file.readBytes()
    }

    private suspend inline fun <reified T : ArtifactContent> ArtifactCatalogModel.await(
        id: String,
    ) = checkNotNull(observePreview(id).first { it?.content is T })

    private fun withSqliteCatalog(
        unavailable: Flow<Set<String>> = emptyFlow(),
        setup: SqliteRoutes.() -> Unit,
        block: suspend TestScope.(ArtifactCatalogModel) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                ArtifactApiFixture(api).install()
                val sqliteRoutes = SqliteRoutes(api)
                sqliteRoutes.setup()
                val previous = api.commandResponse
                api.commandResponse = { req ->
                    sqliteRoutes.resolve(req.requestUrl?.encodedPath) ?: previous(req)
                }
                val model =
                    ArtifactCatalogModel(api.service.artifacts, unavailableThreads = unavailable) {
                        throw it
                    }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)
                block(model)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun loadsRemoteSqliteDatabaseAndManagesTableOverlayAndReturnFocus() {
        val id = sqliteId(1)
        val dbBytes =
            createSqliteBytes(
                "CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT)",
                "INSERT INTO users VALUES (1, 'Ada')",
                "CREATE VIEW v_users AS SELECT name FROM users",
            )
        withSqliteCatalog(
            setup = { database(id, "analytics.sqlite", dbBytes, "sql0000001.sqlite") },
        ) { model ->
            model.select(id, ArtifactItem(id, "analytics.sqlite", ArtifactKind.File, null))
            val state = model.await<ArtifactContent.Sqlite>(id)
            assertEquals(ArtifactKind.Database, state.item?.kind)
            assertTrue(state.isSqlite)
            val sqlite = state.content as ArtifactContent.Sqlite
            assertEquals(listOf("users"), sqlite.index.tables.map { it.name })
            assertEquals(listOf("v_users"), sqlite.index.views.map { it.name })

            val usersTable = sqlite.index.tables.single()
            assertTrue(
                model.previewStore.openRootSqliteTableOverlay(
                    artifactId = id,
                    schemaObject = usersTable,
                ),
            )
            val overlay = checkNotNull(model.previewStore.overlays.sqliteTableOverlay)
            assertEquals(id, overlay.openerArtifactId)
            assertNotNull(overlay.sourcePin)

            model.previewStore.overlays.popSqliteTableOverlay(overlay)
            assertNull(model.previewStore.overlays.sqliteTableOverlay)
            val returnFocus = checkNotNull(model.previewStore.overlays.returnFocus)
            assertEquals(id, returnFocus.targetArtifactId)
            assertEquals(usersTable.key, returnFocus.key)
            model.previewStore.overlays.consumeReturnFocus(returnFocus)
            assertNull(model.previewStore.overlays.returnFocus)
        }
    }

    @Test
    fun opensTheCurrentSchemaWhenTheDatabaseChangesBeforeATap() {
        val id = sqliteId(10)
        val original =
            createSqliteBytes(
                "CREATE TABLE users (name TEXT)",
                "CREATE VIEW names AS SELECT name FROM users",
            )
        val updated =
            createSqliteBytes(
                "CREATE TABLE users (full_name TEXT)",
                "INSERT INTO users VALUES ('Bob')",
            )
        lateinit var routes: SqliteRoutes
        withSqliteCatalog(
            setup = {
                routes = this
                database(id, "original.sqlite", original, "sqlrev0001.sqlite")
            },
        ) { model ->
            model.select(id)
            val displayed =
                model.await<ArtifactContent.Sqlite>(id).content as ArtifactContent.Sqlite
            model.pause()
            routes.database(id, "updated.sqlite", updated, "sqlrev0001.sqlite")
            model.resume()
            model.observePreview(id).first {
                it?.access?.name == "updated.sqlite" && it.content is ArtifactContent.Sqlite
            }

            val store = model.previewStore
            assertFalse(store.openRootSqliteTableOverlay(id, displayed.index.views.single()))
            assertTrue(store.openRootSqliteTableOverlay(id, displayed.index.tables.single()))
            val overlay = checkNotNull(store.overlays.sqliteTableOverlay)
            val result =
                SqliteDatabaseReader.readTablePage(overlay.databaseFile, overlay.schemaObject)
            val page = (result as SqliteTableReadResult.Ready).page
            assertEquals("full_name", page.columns.single().name)
            assertEquals(SqliteCellValue.Text("Bob"), page.rows.single().single())
        }
    }

    @Test
    fun demotesNonSqliteDbFileToGenericFileAndUnsupportedWhilePreservingSave() {
        val id = sqliteId(2)
        val fakeDbBytes = "not a sqlite header".encodeToByteArray()
        withSqliteCatalog(
            setup = {
                database(
                    id = id,
                    file = "legacy.db",
                    bytes = fakeDbBytes,
                    ref = "fakedb0001.db",
                    type = "application/octet-stream",
                )
            },
        ) { model ->
            model.select(id, ArtifactItem(id, "legacy.db", ArtifactKind.File, null))
            val state = model.await<ArtifactContent.Unsupported>(id)
            assertEquals(ArtifactKind.File, state.item?.kind)
            assertEquals(ArtifactKind.File, state.info?.item?.kind)
            assertFalse(state.isSqlite)
            assertEquals("application/octet-stream", state.access?.type)
            assertEquals("application/octet-stream", state.access?.save?.contentType)
            assertNotNull(state.access?.save)
        }
    }

    @Test
    fun rejectsOversizedSqliteFromMetadataBeforeDownloadWhilePreservingSave() {
        val id = sqliteId(3)
        val downloads = AtomicInteger()
        val sample = createSqliteBytes("CREATE TABLE t (id INT)")
        withSqliteCatalog(
            setup = {
                database(
                    id = id,
                    file = "huge.sqlite",
                    bytes = sample,
                    ref = "sqlbig0001.sqlite",
                    size = MAX_SQLITE_BYTES + 1L,
                ) {
                    downloads.incrementAndGet()
                    MockResponse().setBody(Buffer().write(sample))
                }
            },
        ) { model ->
            model.select(id, ArtifactItem(id, "huge.sqlite", ArtifactKind.File, null))
            val state = model.await<ArtifactContent.SqliteOversized>(id)
            assertEquals(ArtifactKind.Database, state.item?.kind)
            assertNotNull(state.access?.save)
            assertEquals(0, downloads.get())
        }
    }

    @Test
    fun preservesSaveWhenPromotingNeighborOversizedAndEmptySqlite() {
        val firstId = sqliteId(7)
        val hugeId = sqliteId(8)
        val emptyId = sqliteId(9)
        val firstBytes = createSqliteBytes("CREATE TABLE t (id INT)")
        val emptyBytes = createSqliteBytes("CREATE TABLE tmp (id INT)", "DROP TABLE tmp")
        val hugeDownloads = AtomicInteger()
        withSqliteCatalog(
            setup = {
                database(firstId, "first.sqlite", firstBytes, "sqlfst0001.sqlite")
                database(
                    id = hugeId,
                    file = "huge.sqlite",
                    bytes = firstBytes,
                    ref = "sqlbig0002.sqlite",
                    size = MAX_SQLITE_BYTES + 1L,
                ) {
                    hugeDownloads.incrementAndGet()
                    MockResponse().setBody(Buffer().write(firstBytes))
                }
                database(emptyId, "empty.sqlite", emptyBytes, "sqlemp0002.sqlite")
            },
        ) { model ->
            val firstItem = ArtifactItem(firstId, "first.sqlite", ArtifactKind.File, null)
            val hugeItem = ArtifactItem(hugeId, "huge.sqlite", ArtifactKind.File, null)
            val emptyItem = ArtifactItem(emptyId, "empty.sqlite", ArtifactKind.File, null)

            // Seed empty.sqlite into the disk cache first so neighbor lookup hits cache.
            model.select(emptyId, emptyItem)
            assertNotNull(model.await<ArtifactContent.SqliteEmpty>(emptyId).access?.save)

            val entries =
                listOf(emptyItem, firstItem, hugeItem).map {
                    ArtifactPreviewEntry(it.id, it.title, item = it)
                }
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, entries, start = 1)
            model.showArtifactVisit(visit)
            model.select(firstId, firstItem)
            model.await<ArtifactContent.Sqlite>(firstId)

            model.previewStore.prepareNeighbors(visit, index = 1, ready = true)
            assertNull(model.await<ArtifactContent.PreparedFile>(hugeId).access?.save)
            assertNull(model.await<ArtifactContent.PreparedFile>(emptyId).access?.save)
            assertEquals(0, hugeDownloads.get())

            visit.selectedIndex = 2
            model.select(hugeId, hugeItem)
            val hugeState = model.await<ArtifactContent.SqliteOversized>(hugeId)
            assertNotNull(hugeState.access?.save)
            assertEquals(0, hugeDownloads.get())

            visit.selectedIndex = 0
            model.select(emptyId, emptyItem)
            val emptyState = model.await<ArtifactContent.SqliteEmpty>(emptyId)
            assertNotNull(emptyState.access?.save)
        }
    }

    @Test
    fun handlesEmptyAndCorruptRemoteSqliteDatabases() {
        val emptyId = sqliteId(4)
        val corruptId = sqliteId(5)
        val emptyBytes = createSqliteBytes("CREATE TABLE tmp (id INT)", "DROP TABLE tmp")
        val corruptBytes =
            "SQLite format 3\u0000".encodeToByteArray() + ByteArray(4080) { 0xFF.toByte() }
        withSqliteCatalog(
            setup = {
                database(emptyId, "empty.sqlite", emptyBytes, "sqlempty01.sqlite")
                database(corruptId, "corrupt.sqlite3", corruptBytes, "sqlbad0001.sqlite3")
            },
        ) { model ->
            model.select(emptyId, ArtifactItem(emptyId, "empty.sqlite", ArtifactKind.File, null))
            assertTrue(
                model.await<ArtifactContent.SqliteEmpty>(emptyId).content
                    is ArtifactContent.SqliteEmpty,
            )

            model.select(
                corruptId,
                ArtifactItem(corruptId, "corrupt.sqlite3", ArtifactKind.File, null),
            )
            assertTrue(
                model.await<ArtifactContent.SqliteInvalid>(corruptId).content
                    is ArtifactContent.SqliteInvalid,
            )
        }
    }

    @Test
    fun unavailableThreadClearsActiveSqliteTableOverlay() {
        val id = sqliteId(6)
        val unavailable = MutableStateFlow(emptySet<String>())
        val dbBytes = createSqliteBytes("CREATE TABLE logs (id INT)")
        withSqliteCatalog(
            unavailable = unavailable,
            setup = { database(id, "logs.sqlite", dbBytes, "sqllog0001.sqlite") },
        ) { model ->
            model.select(id, ArtifactItem(id, "logs.sqlite", ArtifactKind.File, null))
            val sqlite = model.await<ArtifactContent.Sqlite>(id).content as ArtifactContent.Sqlite
            assertTrue(
                model.previewStore.openRootSqliteTableOverlay(
                    artifactId = id,
                    schemaObject = sqlite.index.tables.single(),
                ),
            )
            assertNotNull(model.previewStore.overlays.sqliteTableOverlay)

            unavailable.value = setOf(CHAT_PERSONAL)
            runCurrent()
            assertNull(model.previewStore.overlays.sqliteTableOverlay)
        }
    }

    @Test
    fun localFilePreviewKindAndAttachmentHelpersClassifySqlite() {
        assertEquals(
            LocalFilePreviewKind.Database,
            localFilePreviewKind("application/vnd.sqlite3", "blob"),
        )
        assertEquals(
            LocalFilePreviewKind.Database,
            localFilePreviewKind("application/x-sqlite3", "blob"),
        )
        assertEquals(
            LocalFilePreviewKind.Database,
            localFilePreviewKind("application/octet-stream", "analytics.sqlite"),
        )
        assertEquals(
            LocalFilePreviewKind.Database,
            localFilePreviewKind("", "archive.sqlite3"),
        )
        assertEquals(
            LocalFilePreviewKind.Database,
            localFilePreviewKind("application/octet-stream", "cache.db"),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("text/plain", "notes.db"),
        )

        assertTrue(isAttachmentSqlite("application/vnd.sqlite3", "blob"))
        assertTrue(isAttachmentSqlite("application/octet-stream", "data.db"))
        assertFalse(isAttachmentSqlite("text/plain", "data.db"))
        assertEquals(
            "export.sqlite",
            normalizeAttachmentFilename("export", "application/vnd.sqlite3"),
        )
        assertEquals(
            "export.sqlite",
            normalizeAttachmentFilename("export", "application/x-sqlite3"),
        )
    }
}
