package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouApplication
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.isAttachmentSqlite
import ai.okou.android.chat.normalizeAttachmentFilename
import ai.okou.android.jsonResponse
import ai.okou.android.testImageContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertArrayEquals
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
class ArtifactZipPreviewStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    class ZipCleanupApplication : TestOkouApplication() {
        val dispatcher = StandardTestDispatcher()

        override fun applicationDispatcher() = dispatcher
    }

    private fun assertExtractionDirectoryRemoved(file: File) {
        (testImageContext() as ZipCleanupApplication).dispatcher.scheduler.runCurrent()
        assertFalse(checkNotNull(file.parentFile).exists())
    }

    private fun zipId(n: Int) = "10000000-2000-4000-8000-" + n.toString().padStart(12, '0')

    private fun sqliteId(n: Int) = "20000000-2000-4000-8000-" + n.toString().padStart(12, '0')

    private fun ArtifactFileRoutes.zip(
        id: String,
        file: String,
        bytes: ByteArray,
        ref: String? = null,
        size: Long = bytes.size.toLong(),
        type: String = "application/zip",
        date: String = "2026-12-10T10:00:00.000Z",
        path: String = "/artifact-bytes/$file",
        deny: () -> Boolean = { false },
        body: (() -> MockResponse)? = null,
    ) =
        file(
            id = id,
            filename = file,
            bytes = bytes,
            ref = ref,
            size = size,
            contentType = type,
            refContentType = "application/zip",
            date = date,
            path = path,
            deny = deny,
            body = body,
        )

    private fun ArtifactFileRoutes.database(
        id: String,
        file: String,
        bytes: ByteArray,
        ref: String? = null,
        size: Long = bytes.size.toLong(),
        type: String = "application/vnd.sqlite3",
        body: (() -> MockResponse)? = null,
    ) =
        file(
            id = id,
            filename = file,
            bytes = bytes,
            ref = ref,
            size = size,
            contentType = type,
            body = body,
        )

    private suspend inline fun <reified T : ArtifactContent> ArtifactCatalogModel.await(
        id: String,
    ) = checkNotNull(observePreview(id).first { it?.content is T })

    private suspend fun ArtifactCatalogModel.awaitZip(id: String) =
        await<ArtifactContent.Zip>(id).content as ArtifactContent.Zip

    private suspend fun ArtifactCatalogModel.awaitProblem(id: String, problem: ArtifactProblem) =
        checkNotNull(observePreview(id).first { it?.problem == problem })

    private fun ArtifactCatalogModel.pauseResume() {
        pause()
        resume()
    }

    @Test
    fun rejectsOversizedZipFromMetadataAndStreamingWhilePreservingSave() {
        val metadataId = zipId(1)
        val streamId = zipId(2)
        val downloads = AtomicInteger()
        val sample = textZip("a.txt" to "hi")
        val oversized = ByteArray((MAX_ZIP_BYTES + 64L).toInt()) { 'A'.code.toByte() }
        withArtifactFileCatalog(
            setup = {
                zip(metadataId, "huge.zip", sample, "zipbig0001.zip", MAX_ZIP_BYTES + 1L) {
                    downloads.incrementAndGet()
                    bytesResponse(sample)
                }
                zip(streamId, "stream.zip", oversized, "zipstr0001.zip", 1024L)
            },
        ) { model ->
            model.select(
                metadataId,
                ArtifactItem(metadataId, "Huge Archive", ArtifactKind.File, null),
            )
            val state = model.await<ArtifactContent.ZipOversized>(metadataId)
            assertEquals(ArtifactKind.Zip, state.item?.kind)
            assertTrue(state.isZip)
            assertNotNull(state.access?.save)
            assertEquals(0, downloads.get())

            model.select(streamId, ArtifactItem(streamId, "Streamed Huge", ArtifactKind.File, null))
            assertNotNull(model.await<ArtifactContent.ZipOversized>(streamId).access?.save)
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
        withArtifactFileCatalog(
            setup = {
                zip(id1, "first.zip", z1) {
                    dl1.incrementAndGet()
                    bytesResponse(z1)
                }
                zip(
                    id2,
                    "neighbor.zip",
                    z2,
                    type = "application/octet-stream",
                    date = "2026-12-10T09:00:00.000Z",
                ) {
                    dl2.incrementAndGet()
                    bytesResponse(z2)
                }
            },
        ) { model ->
            val item1 = ArtifactItem(id1, "First ZIP", ArtifactKind.File, null)
            val item2 = ArtifactItem(id2, "Neighbor ZIP", ArtifactKind.File, null)
            val entries =
                listOf(item1, item2).map { ArtifactPreviewEntry(it.id, it.title, item = it) }
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, entries, start = 0)
            model.showArtifactVisit(visit)
            model.select(id1, item1)
            assertEquals(1, model.awaitZip(id1).index.entries.size)
            assertEquals(1, dl1.get())

            model.previewStore.prepareNeighbors(visit, index = 0, ready = true)
            assertNull(model.await<ArtifactContent.PreparedFile>(id2).access?.save)
            assertEquals(0, dl2.get())

            visit.selectedIndex = 1
            model.select(id2, item2)
            assertFalse(model.awaitZip(id2).prepared)
            assertEquals(1, dl2.get())
        }
    }

    @Test
    fun evictsCorruptZipFromDiskCacheAndSetsZipInvalidWhileKeepingSave() {
        val id = zipId(5)
        val downloads = AtomicInteger()
        val serveValid = AtomicBoolean(false)
        val validZip = textZip("ok.txt" to "valid")
        withArtifactFileCatalog(
            setup = {
                zip(id, "broken.zip", validZip, "zipbad0001.zip", 128L) {
                    downloads.incrementAndGet()
                    if (serveValid.get()) bytesResponse(validZip)
                    else MockResponse().setBody("not-a-valid-zip-file")
                }
            },
        ) { model ->
            val item = ArtifactItem(id, "Broken Archive", ArtifactKind.Zip, null)
            model.select(id, item)
            assertNotNull(model.await<ArtifactContent.ZipInvalid>(id).access?.save)
            assertEquals(1, downloads.get())

            serveValid.set(true)
            model.select(null)
            model.select(id, item)
            assertEquals("ok.txt", model.awaitZip(id).index.entries.single().filename)
            assertEquals(2, downloads.get())
        }
    }

    @Test
    fun classifiesEmptyAndTooManyEntriesZipArchives() {
        val emptyId = zipId(6)
        val manyId = zipId(7)
        val emptyZip = buildZipBytes(emptyList())
        val manyZip = buildZipBytes((1..(MAX_ZIP_ENTRIES + 1)).map { "f$it.txt" to ByteArray(0) })
        withArtifactFileCatalog(
            setup = {
                zip(emptyId, "empty.zip", emptyZip, "zipemp0001.zip")
                zip(manyId, "many.zip", manyZip, "zipmny0001.zip")
            },
        ) { model ->
            model.select(emptyId)
            assertNotNull(model.await<ArtifactContent.ZipEmpty>(emptyId).access?.save)
            model.select(manyId)
            assertNotNull(model.await<ArtifactContent.ZipTooManyEntries>(manyId).access?.save)
        }
    }

    @Test
    fun opensAnEquivalentArchiveIndexAfterReinspectionButRejectsChangedEntries() {
        val id = zipId(18)
        val bytes = textZip("current.txt" to "current")
        withArtifactFileCatalog(setup = { zip(id, "current.zip", bytes) }) { model ->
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
    @Config(application = ZipCleanupApplication::class)
    fun nestedPreviewsKeepTheirSourceUntilBackAndRejectClicksFromPreviousEntries() {
        val id = zipId(8)
        val leaf = textZip("a.txt" to "A", "b.txt" to "B")
        val mid = buildZipBytes(listOf("leaf.zip" to leaf))
        val bytes = buildZipBytes(listOf("a.zip" to mid, "b.zip" to mid))
        withArtifactFileCatalog(setup = { zip(id, "nested.zip", bytes) }) { model ->
            val store = model.previewStore
            val stack = store.overlays
            model.select(id)
            val root = model.awaitZip(id)
            assertTrue(store.openRootZipEntry(id, "Nested Bundle", root.index, 0))
            val parent = stack.zipEntryStack.single()
            stack.prepareEntry(parent, 0)
            val first = parent.selection
            assertTrue(stack.openNestedArchive(first, 0, false))
            val child = stack.zipEntryStack.last()

            // A pager may settle in the outgoing scene after its child has opened.
            stack.prepareEntry(parent, 1)
            stack.prepareEntry(child, 0)
            val output = ByteArrayOutputStream()
            ZipArchiveReader.extractEntryToStream(
                child.archiveFile,
                child.index.entries.single(),
                MAX_ZIP_ENTRY_EXTRACT_BYTES,
                output,
            )
            assertArrayEquals(leaf, output.toByteArray())
            assertTrue(stack.openNestedArchive(child.selection, 0, false))
            val inner = stack.zipEntryStack.last()
            stack.prepareEntry(inner, 1)
            stack.popZipOverlay(inner)
            assertEquals(
                PreviewReturnFocus(id, child.overlayId, inner.index.entries[1].key),
                stack.returnFocus,
            )
            stack.popZipOverlay(child)
            assertExtractionDirectoryRemoved(inner.archiveFile)
            assertTrue(child.archiveFile.isFile)
            assertEquals(0, parent.selection.index)
            assertEquals(
                PreviewReturnFocus(id, parent.overlayId, child.index.entries.single().key),
                stack.returnFocus,
            )

            // Both entries have the same directory. A delayed click still belongs to a.zip.
            stack.prepareEntry(parent, 1)
            assertExtractionDirectoryRemoved(child.archiveFile)
            assertNull(stack.returnFocus)
            assertFalse(stack.openNestedArchive(first, 0, false))
            val second = checkNotNull(parent.selection.prepared.extractedFile)
            stack.popZipOverlay(parent)
            assertExtractionDirectoryRemoved(second)
            assertEquals(PreviewReturnFocus(id, null, root.index.entries[1].key), stack.returnFocus)
        }
    }

    @Test
    @Config(application = ZipCleanupApplication::class)
    fun removesExtractedFilesOnChatEvictionDismissalAndAccessRevocation() {
        val id = zipId(9)
        val zipBytes = textZip("notes.pdf" to "hello")
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        val denied = AtomicBoolean(false)
        withArtifactFileCatalog(
            unavailableThreads = unavailable,
            query = ArtifactQuery(chatThreadId = CHAT_PERSONAL),
            setup = { zip(id, "private.zip", zipBytes, deny = { denied.get() }) },
        ) { model ->
            val store = model.previewStore
            suspend fun openAndExtract(): File {
                model.select(id)
                val root = model.awaitZip(id)
                assertTrue(store.openRootZipEntry(id, "Private ZIP", root.index, 0))
                val layer = store.overlays.zipEntryStack.single()
                store.overlays.prepareEntry(layer, 0)
                return checkNotNull(layer.selection.prepared.extractedFile).also {
                    assertTrue(it.isFile)
                }
            }

            val evicted = openAndExtract()
            unavailable.value = setOf(CHAT_PERSONAL)
            model.awaitProblem(id, ArtifactProblem.Missing)
            assertTrue(store.overlays.zipEntryStack.isEmpty())
            assertExtractionDirectoryRemoved(evicted)

            unavailable.value = emptySet()
            runCurrent()
            model.select(null)
            val dismissed = openAndExtract()
            model.select(null)
            assertTrue(store.overlays.zipEntryStack.isEmpty())
            assertExtractionDirectoryRemoved(dismissed)

            val revoked = openAndExtract()
            denied.set(true)
            model.pauseResume()
            model.awaitProblem(id, ArtifactProblem.Denied)
            assertTrue(store.overlays.zipEntryStack.isEmpty())
            assertExtractionDirectoryRemoved(revoked)
        }
    }

    @Test
    fun skipsThumbnailFetchForDirectZipUrlsAndNormalizesOctetStreamSaveType() = runTest {
        ChatListApiFixture().use { api ->
            val zipFetches = AtomicInteger()
            val dl = api.server.url("/artifact-bytes/direct.zip")
            val previous = api.commandResponse
            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/artifact-bytes/direct.zip" -> {
                        zipFetches.incrementAndGet()
                        MockResponse().setBody("PK")
                    }
                    "/api/web/file-url" ->
                        jsonResponse(
                            """{"url":"$dl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$dl","publicUrl":null,"previewImageUrl":null}""",
                        )
                    else -> previous(req)
                }
            }
            val directUrl =
                api.server.url("/artifact-bytes/direct.zip?X-Amz-Signature=sig1").toString()
            val read = api.service.artifacts.thumbnail(directUrl, edge = 120)
            assertNotNull(read)
            assertNull(read?.image)
            assertEquals(0, zipFetches.get())

            val chatZipId =
                ChatAttachmentReference("chat-octet-zip", "Bundle.ZIP", "application/octet-stream")
                    .attachmentPreviewId()
            val info = api.service.artifacts.info(chatZipId)
            assertEquals(ArtifactKind.Zip, info.item.kind)
            assertEquals("application/zip", info.resolvedAccess?.save?.contentType)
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
        withArtifactFileCatalog(
            setup = {
                zip(directId, "direct.zip", zipBytes, path = "/artifact-bytes/direct-nosave.zip")
                zip(
                    localId,
                    "sent-local.zip",
                    zipBytes,
                    path = "/artifact-bytes/local-remote.zip",
                    deny = { revokeLocal.get() },
                )
            },
        ) { model ->
            val store = model.previewStore
            model.select(directId)
            val direct = model.await<ArtifactContent.Zip>(directId)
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

            val localItem = ArtifactItem(localId, "Local ZIP", ArtifactKind.Zip, null)
            val entry =
                ArtifactPreviewEntry(
                    localId,
                    localItem.title,
                    item = localItem,
                    localFile = localFile,
                )
            model.showArtifactVisit(ArtifactPreviewVisit(CHAT_PERSONAL, listOf(entry), start = 0))
            model.select(localId, localItem)
            val localZip = model.await<ArtifactContent.Zip>(localId).content as ArtifactContent.Zip
            assertNull(localZip.source)
            assertEquals(localFile, localZip.file)

            revokeLocal.set(true)
            model.pauseResume()
            assertNull(model.awaitProblem(localId, ArtifactProblem.Denied).content)

            revokeLocal.set(false)
            model.pauseResume()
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
        withArtifactFileCatalog(
            setup = {
                zip(firstId, "first-neighbor.zip", firstBytes, "zipfst0001.zip")
                zip(
                    id = hugeId,
                    file = "huge-neighbor.zip",
                    bytes = firstBytes,
                    ref = "zipbig0002.zip",
                    size = MAX_ZIP_BYTES + 1L,
                ) {
                    hugeDownloads.incrementAndGet()
                    bytesResponse(firstBytes)
                }
                zip(emptyId, "empty-neighbor.zip", emptyBytes, "zipemp0002.zip") {
                    emptyDownloads.incrementAndGet()
                    bytesResponse(emptyBytes)
                }
            },
        ) { model ->
            val firstItem = ArtifactItem(firstId, "first-neighbor.zip", ArtifactKind.File, null)
            val hugeItem = ArtifactItem(hugeId, "huge-neighbor.zip", ArtifactKind.File, null)
            val emptyItem = ArtifactItem(emptyId, "empty-neighbor.zip", ArtifactKind.File, null)

            // Seed empty-neighbor.zip into the disk cache first so neighbor lookup hits cache.
            model.select(emptyId, emptyItem)
            assertNotNull(model.await<ArtifactContent.ZipEmpty>(emptyId).access?.save)
            assertEquals(1, emptyDownloads.get())

            val entries =
                listOf(emptyItem, firstItem, hugeItem).map {
                    ArtifactPreviewEntry(it.id, it.title, item = it)
                }
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, entries, start = 1)
            model.showArtifactVisit(visit)
            model.select(firstId, firstItem)
            model.awaitZip(firstId)

            model.previewStore.prepareNeighbors(visit, index = 1, ready = true)
            assertNull(model.await<ArtifactContent.PreparedFile>(hugeId).access?.save)
            assertNull(model.await<ArtifactContent.PreparedFile>(emptyId).access?.save)
            assertEquals(0, hugeDownloads.get())
            assertEquals(1, emptyDownloads.get())

            visit.selectedIndex = 2
            model.select(hugeId, hugeItem)
            val hugeState = model.await<ArtifactContent.ZipOversized>(hugeId)
            assertNotNull(hugeState.access?.save)
            assertEquals(0, hugeDownloads.get())

            visit.selectedIndex = 0
            model.select(emptyId, emptyItem)
            val emptyState = model.await<ArtifactContent.ZipEmpty>(emptyId)
            assertNotNull(emptyState.access?.save)
            assertEquals(1, emptyDownloads.get())
        }
    }

    @Test
    fun preservesSaveForNeighborLocalZipAndEvictsCachedCorruptNeighborZip() {
        val firstId = zipId(15)
        val localId = zipId(16)
        val corruptId = zipId(17)
        val firstBytes = textZip("first.txt" to "one")
        val localBytes = textZip("local.txt" to "two")
        val validRemoteBytes = textZip("recovered.txt" to "ok")
        val localFile = temporary.newFile("neighbor-local.zip")
        localFile.writeBytes(localBytes)
        val localDownloads = AtomicInteger()
        val corruptDownloads = AtomicInteger()
        withArtifactFileCatalog(
            setup = {
                zip(firstId, "first-local-neighbor.zip", firstBytes, "zipfst0002.zip")
                zip(localId, "neighbor-local.zip", localBytes, "ziploc0002.zip") {
                    localDownloads.incrementAndGet()
                    bytesResponse(localBytes)
                }
                zip(corruptId, "cached-corrupt-neighbor.zip", validRemoteBytes, "zipbad0002.zip") {
                    corruptDownloads.incrementAndGet()
                    bytesResponse(validRemoteBytes)
                }
            },
            seedCache = { service ->
                val info = service.info(corruptId)
                val access = service.fileAccess(info.resource as ArtifactResource.File, info.item)
                val cache = (testImageContext().applicationContext as OkouApplication).zipDiskCache
                val file = temporary.newFile("cached-corrupt.zip")
                file.writeText("not-a-valid-zip")
                checkNotNull(retainDiskCacheFile(cache, checkNotNull(access.version), file)).close()
            },
        ) { model ->
            val localItem = ArtifactItem(localId, "Local Neighbor", ArtifactKind.Zip, null)
            val firstItem = ArtifactItem(firstId, "First Archive", ArtifactKind.File, null)
            val corruptItem = ArtifactItem(corruptId, "Corrupt Cached", ArtifactKind.File, null)
            val entries =
                listOf(
                    ArtifactPreviewEntry(
                        localId,
                        localItem.title,
                        item = localItem,
                        localFile = localFile,
                    ),
                    ArtifactPreviewEntry(firstId, firstItem.title, item = firstItem),
                    ArtifactPreviewEntry(corruptId, corruptItem.title, item = corruptItem),
                )
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, entries, start = 1)
            model.showArtifactVisit(visit)
            model.select(firstId, firstItem)
            model.awaitZip(firstId)

            model.previewStore.prepareNeighbors(visit, index = 1, ready = true)
            assertNull(model.await<ArtifactContent.PreparedFile>(localId).access?.save)
            assertNull(model.await<ArtifactContent.PreparedFile>(corruptId).access?.save)
            assertEquals(0, localDownloads.get())
            assertEquals(0, corruptDownloads.get())

            visit.selectedIndex = 0
            model.select(localId, localItem)
            val localState = model.await<ArtifactContent.Zip>(localId)
            val localZip = localState.content as ArtifactContent.Zip
            assertNotNull(localState.access?.save)
            assertNull(localZip.source)
            assertEquals(localFile, localZip.file)
            assertEquals(0, localDownloads.get())

            visit.selectedIndex = 2
            model.select(corruptId, corruptItem)
            val corruptState = model.await<ArtifactContent.Zip>(corruptId)
            val corruptZip = corruptState.content as ArtifactContent.Zip
            assertFalse(corruptZip.prepared)
            assertEquals("recovered.txt", corruptZip.index.entries.single().filename)
            assertNotNull(corruptState.access?.save)
            assertEquals(1, corruptDownloads.get())
        }
    }

    @Test
    fun loadsRemoteSqliteDatabaseAndManagesTableOverlayAndReturnFocus() {
        val id = sqliteId(1)
        val dbBytes =
            temporary.createSqliteBytes(
                "CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT)",
                "INSERT INTO users VALUES (1, 'Ada')",
                "CREATE VIEW v_users AS SELECT name FROM users",
            )
        withArtifactFileCatalog(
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
            temporary.createSqliteBytes(
                "CREATE TABLE users (name TEXT)",
                "CREATE VIEW names AS SELECT name FROM users",
            )
        val updated =
            temporary.createSqliteBytes(
                "CREATE TABLE users (full_name TEXT)",
                "INSERT INTO users VALUES ('Bob')",
            )
        lateinit var routes: ArtifactFileRoutes
        withArtifactFileCatalog(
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
        withArtifactFileCatalog(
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
        val sample = temporary.createSqliteBytes("CREATE TABLE t (id INT)")
        withArtifactFileCatalog(
            setup = {
                database(
                    id = id,
                    file = "huge.sqlite",
                    bytes = sample,
                    ref = "sqlbig0001.sqlite",
                    size = MAX_SQLITE_BYTES + 1L,
                ) {
                    downloads.incrementAndGet()
                    bytesResponse(sample)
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
        val firstBytes = temporary.createSqliteBytes("CREATE TABLE t (id INT)")
        val emptyBytes = temporary.createSqliteBytes("CREATE TABLE tmp (id INT)", "DROP TABLE tmp")
        val hugeDownloads = AtomicInteger()
        withArtifactFileCatalog(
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
                    bytesResponse(firstBytes)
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
        val emptyBytes = temporary.createSqliteBytes("CREATE TABLE tmp (id INT)", "DROP TABLE tmp")
        val corruptBytes =
            "SQLite format 3\u0000".encodeToByteArray() + ByteArray(4080) { 0xFF.toByte() }
        withArtifactFileCatalog(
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
        val dbBytes = temporary.createSqliteBytes("CREATE TABLE logs (id INT)")
        withArtifactFileCatalog(
            unavailableThreads = unavailable,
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
