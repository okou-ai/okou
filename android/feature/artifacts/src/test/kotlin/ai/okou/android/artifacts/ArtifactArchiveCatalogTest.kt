package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.artifacts.ArtifactPreviewEntry as PreviewEntry
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.util.concurrent.atomic.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactArchiveCatalogTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun zipId(n: Int) = "10000000-2000-4000-8000-" + n.toString().padStart(12, '0')

    private fun sqliteId(n: Int) = "20000000-2000-4000-8000-" + n.toString().padStart(12, '0')

    private fun sqliteBytes(vararg statements: String): ByteArray {
        val file = temporary.newFile()
        BundledSQLiteDriver().open(file.path).use { for (sql in statements) it.execSQL(sql) }
        return file.readBytes()
    }

    private fun ArtifactFileRoutes.database(
        id: String,
        file: String,
        bytes: ByteArray,
        ref: String? = null,
        size: Long = bytes.size.toLong(),
        type: String = "application/vnd.sqlite3",
        body: (() -> MockResponse)? = null,
    ) = file(id, file, bytes, ref, size = size, contentType = type, body = body)

    private suspend fun ArtifactCatalogModel.awaitZip(id: String) =
        awaitContent<ArtifactContent.Zip>(id).content as ArtifactContent.Zip

    private suspend inline fun <
        reified Ready : ArtifactContent,
        reified Oversized : ArtifactContent,
        reified Empty : ArtifactContent,
    > ArtifactCatalogModel.assertNeighborSave(
        first: Item,
        huge: Item,
        empty: Item,
        hugeDownloads: AtomicInteger,
        emptyDownloads: AtomicInteger? = null,
        expectedHugeKind: Kind? = null,
    ) {
        // Seed the empty neighbor so that preparing it takes the disk-cache path.
        select(empty.id, empty)
        assertNotNull(awaitContent<Empty>(empty.id).access?.save)
        emptyDownloads?.let { assertEquals(1, it.get()) }

        val entries = listOf(empty, first, huge).map(Item::previewEntry)
        val visit = ArtifactPreviewVisit(TEST_CHAT_PERSONAL, entries, start = 1)
        showArtifactVisit(visit)
        select(first.id, first)
        val _ = awaitContent<Ready>(first.id)

        previewStore.prepareNeighbors(visit, index = 1, ready = true)
        assertNull(awaitContent<ArtifactContent.PreparedFile>(huge.id).access?.save)
        assertNull(awaitContent<ArtifactContent.PreparedFile>(empty.id).access?.save)
        assertEquals(0, hugeDownloads.get())
        emptyDownloads?.let { assertEquals(1, it.get()) }

        visit.selectedIndex = 2
        select(huge.id, huge)
        val hugeState = awaitContent<Oversized>(huge.id)
        expectedHugeKind?.let { assertEquals(it, hugeState.item?.kind) }
        assertNotNull(hugeState.access?.save)
        assertEquals(0, hugeDownloads.get())

        visit.selectedIndex = 0
        select(empty.id, empty)
        assertNotNull(awaitContent<Empty>(empty.id).access?.save)
        emptyDownloads?.let { assertEquals(1, it.get()) }
    }

    @Test
    fun rejectsOversizedZipFromMetadataAndStreamingWhilePreservingSave() {
        val metadataId = zipId(1)
        val streamId = zipId(2)
        val downloads = AtomicInteger()
        val sample = textZip("a.txt" to "hi")
        val oversized = ByteArray((MAX_ZIP_BYTES + 64L).toInt()) { 'A'.code.toByte() }
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(metadataId, "huge.zip", sample, "zipbig0001.zip", size = MAX_ZIP_BYTES + 1L) {
                    downloads.incrementAndGet()
                    bytesResponse(sample)
                }
                file(streamId, "stream.zip", oversized, "zipstr0001.zip", size = 1024L)
            }
            model.select(metadataId, Item(metadataId, "Huge Archive", Kind.File, null))
            val state = model.awaitContent<ArtifactContent.ZipOversized>(metadataId)
            assertEquals(Kind.Zip, state.item?.kind)
            assertTrue(state.isZip)
            assertNotNull(state.access?.save)
            assertEquals(0, downloads.get())

            model.select(streamId, Item(streamId, "Streamed Huge", Kind.File, null))
            assertNotNull(model.awaitContent<ArtifactContent.ZipOversized>(streamId).access?.save)
        }
    }

    @Test
    fun defersUncachedNeighborZipAndPromotesOnSelect() {
        val id1 = zipId(3)
        val id2 = zipId(4)
        val dl1 = AtomicInteger()
        val dl2 = AtomicInteger()
        val z1 = textZip("readme.md" to "# Hello")
        val z2 = textZip("docs/guide.txt" to "Guide")
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(id1, "first.zip", z1) {
                    dl1.incrementAndGet()
                    bytesResponse(z1)
                }
                val date = "2026-12-10T09:00:00.000Z"
                file(
                    id2,
                    "neighbor.zip",
                    z2,
                    contentType = "application/octet-stream",
                    date = date,
                ) {
                    dl2.incrementAndGet()
                    bytesResponse(z2)
                }
            }
            val item1 = Item(id1, "First ZIP", Kind.File, null)
            val item2 = Item(id2, "Neighbor ZIP", Kind.File, null)
            val entries = listOf(item1, item2).map(Item::previewEntry)
            val visit = ArtifactPreviewVisit(TEST_CHAT_PERSONAL, entries, start = 0)
            model.showArtifactVisit(visit)
            model.select(id1, item1)
            assertEquals(1, model.awaitZip(id1).index.entries.size)
            assertEquals(1, dl1.get())

            model.previewStore.prepareNeighbors(visit, index = 0, ready = true)
            assertNull(model.awaitContent<ArtifactContent.PreparedFile>(id2).access?.save)
            assertEquals(0, dl2.get())

            visit.selectedIndex = 1
            model.select(id2, item2)
            assertFalse(model.awaitZip(id2).prepared)
            assertEquals(1, dl2.get())
        }
    }

    @Test
    fun classifiesEmptyAndTooManyEntriesZipArchives() {
        val emptyId = zipId(6)
        val manyId = zipId(7)
        val emptyZip = buildZipBytes(emptyList())
        val manyZip = buildZipBytes((1..(MAX_ZIP_ENTRIES + 1)).map { "f$it.txt" to ByteArray(0) })
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(emptyId, "empty.zip", emptyZip, "zipemp0001.zip")
                file(manyId, "many.zip", manyZip, "zipmny0001.zip")
            }
            model.select(emptyId)
            assertNotNull(model.awaitContent<ArtifactContent.ZipEmpty>(emptyId).access?.save)
            model.select(manyId)
            assertNotNull(
                model.awaitContent<ArtifactContent.ZipTooManyEntries>(manyId).access?.save,
            )
        }
    }

    @Test
    fun liveRefreshKeepsTheArchiveReadableUntilAccessIsRevoked() {
        val id = zipId(19)
        withPreviewCatalog { api, model ->
            val store = model.previewStore
            api.installFiles { file(id, "current.zip", textZip("current.txt" to "current")) }
            model.select(id)
            val archive = model.awaitZip(id)
            val source = checkNotNull(archive.source)
            val status = AtomicInteger(503)
            val checks = AtomicInteger()
            api.onPath("/api/artifacts/catalog/$id") {
                checks.incrementAndGet()
                MockResponse().setResponseCode(status.get())
            }

            store.refreshActivePreviews(setOf(TEST_CHAT_PERSONAL))
            runCurrent()
            assertSame(archive, model.observePreview(id).value?.content)
            assertSame(archive, model.awaitProblem(id, ArtifactProblem.Temporary).content)
            assertEquals(3, checks.get())
            assertTrue(store.openRootZipEntry(id, "Archive", archive.index, 0))

            status.set(403)
            store.refreshActivePreviews()
            val denied = model.awaitProblem(id, ArtifactProblem.Denied)
            assertAllNull(denied.content, denied.access)
            assertTrue(store.overlays.zipEntryStack.isEmpty())
            runCurrent()
            assertNull(source.pin())
            assertEquals(4, checks.get())
        }
    }

    @Test
    fun opensAnEquivalentArchiveIndexAfterReinspectionButRejectsChangedEntries() {
        val id = zipId(18)
        val bytes = textZip("current.txt" to "current")
        withPreviewCatalog { api, model ->
            api.installFiles { file(id, "current.zip", bytes) }
            model.select(id)
            val root = model.awaitZip(id)
            val displayed = (ZipArchiveReader.inspect(root.file) as ZipInspectResult.Ready).index
            val previous = temporary.newFile("previous.zip")
            previous.writeBytes(textZip("previous.txt" to "previous"))
            val stale = (ZipArchiveReader.inspect(previous) as ZipInspectResult.Ready).index

            val store = model.previewStore
            assertFalse(store.openRootZipEntry(id, "Archive", stale, 0))
            assertTrue(store.openRootZipEntry(id, "Archive", displayed, 0))
            assertEquals(root.file, store.overlays.zipEntryStack.single().archiveFile)
        }
    }

    @Test
    fun marksNonSaveableZipOverlayPreviewOnlyAndInvalidatesLocalZipOnRevocation() {
        val directId = zipId(10)
        val localId = zipId(11)
        val zipBytes = textZip("readme.txt" to "hi")
        val localFile = temporary.newFile("sent-local.zip")
        localFile.writeBytes(zipBytes)
        val revokeLocal = AtomicBoolean(false)
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(directId, "direct.zip", zipBytes, path = "/artifact-bytes/direct-nosave.zip")
                val path = "/artifact-bytes/local-remote.zip"
                file(localId, "sent-local.zip", zipBytes, path = path, deny = { revokeLocal.get() })
            }
            val store = model.previewStore
            model.select(directId)
            val direct = model.awaitContent<ArtifactContent.Zip>(directId)
            assertNull(direct.access?.save)
            assertTrue(
                store.openRootZipEntry(
                    directId,
                    "Direct ZIP",
                    (direct.content as ArtifactContent.Zip).index,
                    0,
                ),
            )
            assertTrue(store.overlays.zipEntryStack.single().previewOnly)
            store.overlays.clear()

            val localItem = Item(localId, "Local ZIP", Kind.Zip, null)
            val entry =
                PreviewEntry(localId, localItem.title, item = localItem, localFile = localFile)
            model.showArtifactVisit(
                ArtifactPreviewVisit(TEST_CHAT_PERSONAL, listOf(entry), start = 0),
            )
            model.select(localId, localItem)
            val localZip =
                model.awaitContent<ArtifactContent.Zip>(localId).content as ArtifactContent.Zip
            assertNull(localZip.source)
            assertEquals(localFile, localZip.file)

            revokeLocal.set(true)
            model.pause()
            model.resume()
            assertNull(model.awaitProblem(localId, ArtifactProblem.Denied).content)

            revokeLocal.set(false)
            model.pause()
            model.resume()
            val restored = model.awaitZip(localId)
            assertNotNull(restored.source)
            assertEquals("readme.txt", restored.index.entries.single().filename)
        }
    }

    @Test
    fun preservesSaveWhenPromotingNeighborOversizedAndCachedEmptyZip() {
        val firstId = zipId(12)
        val hugeId = zipId(13)
        val emptyId = zipId(14)
        val firstBytes = textZip("a.txt" to "hi")
        val emptyBytes = buildZipBytes(emptyList())
        val hugeDownloads = AtomicInteger()
        val emptyDownloads = AtomicInteger()
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(firstId, "first-neighbor.zip", firstBytes, "zipfst0001.zip")
                file(
                    hugeId,
                    "huge-neighbor.zip",
                    firstBytes,
                    "zipbig0002.zip",
                    size = MAX_ZIP_BYTES + 1L,
                ) {
                    hugeDownloads.incrementAndGet()
                    bytesResponse(firstBytes)
                }
                file(emptyId, "empty-neighbor.zip", emptyBytes, "zipemp0002.zip") {
                    emptyDownloads.incrementAndGet()
                    bytesResponse(emptyBytes)
                }
            }
            model.assertNeighborSave<
                ArtifactContent.Zip,
                ArtifactContent.ZipOversized,
                ArtifactContent.ZipEmpty,
            >(
                first = Item(firstId, "first-neighbor.zip", Kind.File, null),
                huge = Item(hugeId, "huge-neighbor.zip", Kind.File, null),
                empty = Item(emptyId, "empty-neighbor.zip", Kind.File, null),
                hugeDownloads = hugeDownloads,
                emptyDownloads = emptyDownloads,
            )
        }
    }

    @Test
    fun loadsRemoteSqliteDatabaseAndManagesTableOverlayAndReturnFocus() {
        val id = sqliteId(1)
        val dbBytes =
            sqliteBytes(
                "CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT)",
                "INSERT INTO users VALUES (1, 'Ada')",
                "CREATE VIEW v_users AS SELECT name FROM users",
            )
        withPreviewCatalog { api, model ->
            api.installFiles { database(id, "analytics.sqlite", dbBytes, "sql0000001.sqlite") }
            model.select(id, Item(id, "analytics.sqlite", Kind.File, null))
            val state = model.awaitContent<ArtifactContent.Sqlite>(id)
            assertEquals(Kind.Database, state.item?.kind)
            assertTrue(state.isSqlite)
            val sqlite = state.content as ArtifactContent.Sqlite
            assertEquals(listOf("users"), sqlite.index.tables.map { it.name })
            assertEquals(listOf("v_users"), sqlite.index.views.map { it.name })

            val usersTable = sqlite.index.tables.single()
            assertTrue(model.previewStore.openRootSqliteTableOverlay(id, usersTable))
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
    fun liveDatabaseReplacementReleasesOnlyTheOldFileUntilPause() {
        val id = sqliteId(11)
        val first = sqliteBytes("CREATE TABLE original (id INT)")
        val second = sqliteBytes("CREATE TABLE replacement (id INT)")
        withPreviewCatalog { api, model ->
            val routes = api.installFiles { database(id, "first.sqlite", first) }
            model.select(id)
            val old =
                model.awaitContent<ArtifactContent.Sqlite>(id).content as ArtifactContent.Sqlite
            routes.file(
                id,
                "second.sqlite",
                second,
                fileId = "replacement-$id",
                contentType = "application/vnd.sqlite3",
            )
            model.previewStore.refreshActivePreviews()
            val preview = model.observePreview(id)
            val updated = preview.first {
                it?.access?.name == "second.sqlite" && it.content is ArtifactContent.Sqlite
            }
            val current = checkNotNull(updated).content as ArtifactContent.Sqlite
            runCurrent()
            assertNull(checkNotNull(old.source).pin())
            assertEquals("replacement", current.index.tables.single().name)
            assertSame(current, preview.value?.content)

            model.pause()
            runCurrent()
            assertNull(checkNotNull(current.source).pin())
            assertNull(preview.value?.content)
        }
    }

    @Test
    fun opensTheCurrentSchemaWhenTheDatabaseChangesBeforeATap() {
        val id = sqliteId(10)
        val original =
            sqliteBytes(
                "CREATE TABLE users (name TEXT)",
                "CREATE VIEW names AS SELECT name FROM users",
            )
        val updated =
            sqliteBytes(
                "CREATE TABLE users (full_name TEXT)",
                "INSERT INTO users VALUES ('Bob')",
            )
        withPreviewCatalog { api, model ->
            val routes = api.installFiles {
                database(id, "original.sqlite", original, "sqlrev0001.sqlite")
            }
            model.select(id)
            val displayed =
                model.awaitContent<ArtifactContent.Sqlite>(id).content as ArtifactContent.Sqlite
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
        withPreviewCatalog { api, model ->
            api.installFiles {
                database(
                    id = id,
                    file = "legacy.db",
                    bytes = fakeDbBytes,
                    ref = "fakedb0001.db",
                    type = "application/octet-stream",
                )
            }
            model.select(id, Item(id, "legacy.db", Kind.File, null))
            val state = model.awaitContent<ArtifactContent.Unsupported>(id)
            assertEquals(Kind.File, state.item?.kind)
            assertEquals(Kind.File, state.info?.item?.kind)
            assertFalse(state.isSqlite)
            assertEquals("application/octet-stream", state.access?.type)
            assertEquals("application/octet-stream", state.access?.save?.contentType)
            assertNotNull(state.access?.save)
        }
    }

    @Test
    fun preservesSaveWhenPromotingNeighborOversizedAndEmptySqlite() {
        val firstId = sqliteId(7)
        val hugeId = sqliteId(8)
        val emptyId = sqliteId(9)
        val firstBytes = sqliteBytes("CREATE TABLE t (id INT)")
        val emptyBytes = sqliteBytes("CREATE TABLE tmp (id INT)", "DROP TABLE tmp")
        val hugeDownloads = AtomicInteger()
        withPreviewCatalog { api, model ->
            api.installFiles {
                database(firstId, "first.sqlite", firstBytes, "sqlfst0001.sqlite")
                database(
                    id = hugeId,
                    file = "huge.sqlite",
                    bytes = firstBytes,
                    ref = "sqlbig0002.sqlite",
                    size = MAX_SQLITE_BYTES + 1L,
                ) {
                    hugeDownloads.incrementAndGet()
                    bytesResponse(firstBytes)
                }
                database(emptyId, "empty.sqlite", emptyBytes, "sqlemp0002.sqlite")
            }
            model.assertNeighborSave<
                ArtifactContent.Sqlite,
                ArtifactContent.SqliteOversized,
                ArtifactContent.SqliteEmpty,
            >(
                first = Item(firstId, "first.sqlite", Kind.File, null),
                huge = Item(hugeId, "huge.sqlite", Kind.File, null),
                empty = Item(emptyId, "empty.sqlite", Kind.File, null),
                hugeDownloads = hugeDownloads,
                expectedHugeKind = Kind.Database,
            )
        }
    }

    @Test
    fun handlesCorruptRemoteSqliteDatabase() {
        val corruptId = sqliteId(5)
        val corruptBytes =
            "SQLite format 3\u0000".encodeToByteArray() + ByteArray(4080) { 0xFF.toByte() }
        withPreviewCatalog { api, model ->
            api.installFiles {
                database(corruptId, "corrupt.sqlite3", corruptBytes, "sqlbad0001.sqlite3")
            }
            model.select(corruptId, Item(corruptId, "corrupt.sqlite3", Kind.File, null))
            assertTrue(
                model.awaitContent<ArtifactContent.SqliteInvalid>(corruptId).content
                    is ArtifactContent.SqliteInvalid,
            )
        }
    }

    @Test
    fun unavailableThreadClearsActiveSqliteTableOverlay() {
        val id = sqliteId(6)
        val unavailable = MutableStateFlow(emptySet<String>())
        val dbBytes = sqliteBytes("CREATE TABLE logs (id INT)")
        withPreviewCatalog(unavailableThreads = unavailable) { api, model ->
            api.installFiles { database(id, "logs.sqlite", dbBytes, "sqllog0001.sqlite") }
            model.select(id, Item(id, "logs.sqlite", Kind.File, null))
            val sqlite =
                model.awaitContent<ArtifactContent.Sqlite>(id).content as ArtifactContent.Sqlite
            assertTrue(
                model.previewStore.openRootSqliteTableOverlay(id, sqlite.index.tables.single()),
            )
            assertNotNull(model.previewStore.overlays.sqliteTableOverlay)

            unavailable.value = setOf(TEST_CHAT_PERSONAL)
            runCurrent()
            assertNull(model.previewStore.overlays.sqliteTableOverlay)
        }
    }
}
