package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.artifacts.ArtifactPreviewEntry as PreviewEntry
import ai.okou.android.chat.*
import java.io.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
class ArtifactZipPreviewStoreTest : AppFilesFixture() {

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
    ) = file(id, file, bytes, ref, size = size, contentType = type, body = body)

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
        assertNotNull(await<Empty>(empty.id).access?.save)
        emptyDownloads?.let { assertEquals(1, it.get()) }

        val entries = listOf(empty, first, huge).map { PreviewEntry(it.id, it.title, item = it) }
        val visit = ArtifactPreviewVisit(CHAT_PERSONAL, entries, start = 1)
        showArtifactVisit(visit)
        select(first.id, first)
        val _ = await<Ready>(first.id)

        previewStore.prepareNeighbors(visit, index = 1, ready = true)
        assertNull(await<ArtifactContent.PreparedFile>(huge.id).access?.save)
        assertNull(await<ArtifactContent.PreparedFile>(empty.id).access?.save)
        assertEquals(0, hugeDownloads.get())
        emptyDownloads?.let { assertEquals(1, it.get()) }

        visit.selectedIndex = 2
        select(huge.id, huge)
        val hugeState = await<Oversized>(huge.id)
        expectedHugeKind?.let { assertEquals(it, hugeState.item?.kind) }
        assertNotNull(hugeState.access?.save)
        assertEquals(0, hugeDownloads.get())

        visit.selectedIndex = 0
        select(empty.id, empty)
        assertNotNull(await<Empty>(empty.id).access?.save)
        emptyDownloads?.let { assertEquals(1, it.get()) }
    }

    @Test
    fun rejectsOversizedZipFromMetadataAndStreamingWhilePreservingSave() {
        val metadataId = zipId(1)
        val streamId = zipId(2)
        val downloads = AtomicInteger()
        val sample = textZip("a.txt" to "hi")
        val oversized = ByteArray((MAX_ZIP_BYTES + 64L).toInt()) { 'A'.code.toByte() }
        withArtifactFileCatalog({
            zip(metadataId, "huge.zip", sample, "zipbig0001.zip", MAX_ZIP_BYTES + 1L) {
                downloads.incrementAndGet()
                bytesResponse(sample)
            }
            zip(streamId, "stream.zip", oversized, "zipstr0001.zip", 1024L)
        }) { model ->
            model.select(metadataId, Item(metadataId, "Huge Archive", Kind.File, null))
            val state = model.await<ArtifactContent.ZipOversized>(metadataId)
            assertEquals(Kind.Zip, state.item?.kind)
            assertTrue(state.isZip)
            assertNotNull(state.access?.save)
            assertEquals(0, downloads.get())

            model.select(streamId, Item(streamId, "Streamed Huge", Kind.File, null))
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
        withArtifactFileCatalog({
            zip(id1, "first.zip", z1) {
                dl1.incrementAndGet()
                bytesResponse(z1)
            }
            val date = "2026-12-10T09:00:00.000Z"
            zip(id2, "neighbor.zip", z2, type = "application/octet-stream", date = date) {
                dl2.incrementAndGet()
                bytesResponse(z2)
            }
        }) { model ->
            val item1 = Item(id1, "First ZIP", Kind.File, null)
            val item2 = Item(id2, "Neighbor ZIP", Kind.File, null)
            val entries = listOf(item1, item2).map { PreviewEntry(it.id, it.title, item = it) }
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
        withArtifactFileCatalog({
            zip(id, "broken.zip", validZip, "zipbad0001.zip", 128L) {
                downloads.incrementAndGet()
                if (serveValid.get()) bytesResponse(validZip)
                else MockResponse().setBody("not-a-valid-zip-file")
            }
        }) { model ->
            val item = Item(id, "Broken Archive", Kind.Zip, null)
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
        withArtifactFileCatalog({
            zip(emptyId, "empty.zip", emptyZip, "zipemp0001.zip")
            zip(manyId, "many.zip", manyZip, "zipmny0001.zip")
        }) { model ->
            model.select(emptyId)
            assertNotNull(model.await<ArtifactContent.ZipEmpty>(emptyId).access?.save)
            model.select(manyId)
            assertNotNull(model.await<ArtifactContent.ZipTooManyEntries>(manyId).access?.save)
        }
    }

    @Test
    fun liveRefreshKeepsTheArchiveReadableUntilAccessIsRevoked() {
        val id = zipId(19)
        withArtifactCatalog { api, model ->
            val store = model.previewStore
            val routes = ArtifactFileRoutes(api)
            routes.zip(id, "current.zip", textZip("current.txt" to "current"))
            routes.installOn()
            model.select(id)
            val archive = model.awaitZip(id)
            val source = checkNotNull(archive.source)
            val status = AtomicInteger(503)
            val checks = AtomicInteger()
            val original = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/$id") {
                    checks.incrementAndGet()
                    MockResponse().setResponseCode(status.get())
                } else original(request)
            }

            runStep { store.refreshActivePreviews(setOf(CHAT_PERSONAL)) }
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
        val mid = buildZipBytes("leaf.zip" to leaf)
        val bytes = buildZipBytes("a.zip" to mid, "b.zip" to mid)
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
            val expected = PreviewReturnFocus(id, child.overlayId, inner.index.entries[1].key)
            assertEquals(expected, stack.returnFocus)
            stack.popZipOverlay(child)
            assertExtractionDirectoryRemoved(inner.archiveFile)
            assertTrue(child.archiveFile.isFile)
            assertEquals(0, parent.selection.index)
            val expectedValue =
                PreviewReturnFocus(id, parent.overlayId, child.index.entries.single().key)
            assertEquals(expectedValue, stack.returnFocus)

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

            runStep { unavailable.value = emptySet() }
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
    fun skipsThumbnailFetchForDirectZipUrlsAndNormalizesOctetStreamSaveType() =
        runChatApiTest { api ->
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
                        """{"url":"$dl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$dl","publicUrl":null,"previewImageUrl":null}"""
                            .toJsonResponse()
                    else -> previous(req)
                }
            }
            val directUrl =
                api.server.url("/artifact-bytes/direct.zip?X-Amz-Signature=sig1").toString()
            val read = api.service.artifacts.thumbnail(directUrl, edge = 120)
            assertNull(checkNotNull(read).image)
            assertEquals(0, zipFetches.get())

            val chatZipId =
                ChatAttachmentReference("chat-octet-zip", "Bundle.ZIP", "application/octet-stream")
                    .attachmentPreviewId()
            val info = api.service.artifacts.info(chatZipId)
            assertEquals(Kind.Zip, info.item.kind)
            assertEquals("application/zip", info.resolvedAccess?.save?.contentType)
        }

    @Test
    fun marksNonSaveableZipOverlayPreviewOnlyAndInvalidatesLocalZipOnRevocation() {
        val directId = zipId(10)
        val localId = zipId(11)
        val zipBytes = textZip("readme.txt" to "hi")
        val localFile = temporary.newFile("sent-local.zip")
        localFile.writeBytes(zipBytes)
        val revokeLocal = AtomicBoolean(false)
        withArtifactFileCatalog({
            zip(directId, "direct.zip", zipBytes, path = "/artifact-bytes/direct-nosave.zip")
            val path = "/artifact-bytes/local-remote.zip"
            zip(localId, "sent-local.zip", zipBytes, path = path, deny = { revokeLocal.get() })
        }) { model ->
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

            val localItem = Item(localId, "Local ZIP", Kind.Zip, null)
            val entry =
                PreviewEntry(localId, localItem.title, item = localItem, localFile = localFile)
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
        withArtifactFileCatalog({
            zip(firstId, "first-neighbor.zip", firstBytes, "zipfst0001.zip")
            zip(hugeId, "huge-neighbor.zip", firstBytes, "zipbig0002.zip", MAX_ZIP_BYTES + 1L) {
                hugeDownloads.incrementAndGet()
                bytesResponse(firstBytes)
            }
            zip(emptyId, "empty-neighbor.zip", emptyBytes, "zipemp0002.zip") {
                emptyDownloads.incrementAndGet()
                bytesResponse(emptyBytes)
            }
        }) { model ->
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
            val localItem = Item(localId, "Local Neighbor", Kind.Zip, null)
            val firstItem = Item(firstId, "First Archive", Kind.File, null)
            val corruptItem = Item(corruptId, "Corrupt Cached", Kind.File, null)
            val entries =
                listOf(
                    PreviewEntry(localId, localItem.title, item = localItem, localFile = localFile),
                    PreviewEntry(firstId, firstItem.title, item = firstItem),
                    PreviewEntry(corruptId, corruptItem.title, item = corruptItem),
                )
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, entries, start = 1)
            model.showArtifactVisit(visit)
            model.select(firstId, firstItem)
            model.awaitZip(firstId)

            model.previewStore.prepareNeighbors(visit, index = 1, ready = true)
            assertNull(model.await<ArtifactContent.PreparedFile>(localId).access?.save)
            assertNull(model.await<ArtifactContent.PreparedFile>(corruptId).access?.save)
            assertEachCount(0, localDownloads.get(), corruptDownloads.get())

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
            model.select(id, Item(id, "analytics.sqlite", Kind.File, null))
            val state = model.await<ArtifactContent.Sqlite>(id)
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
        val first = temporary.createSqliteBytes("CREATE TABLE original (id INT)")
        val second = temporary.createSqliteBytes("CREATE TABLE replacement (id INT)")
        lateinit var routes: ArtifactFileRoutes
        withArtifactFileCatalog({
            routes = this
            database(id, "first.sqlite", first)
        }) { model ->
            model.select(id)
            val old = model.await<ArtifactContent.Sqlite>(id).content as ArtifactContent.Sqlite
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

            runStep { model.pause() }
            assertNull(checkNotNull(current.source).pin())
            assertNull(preview.value?.content)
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
        withArtifactFileCatalog({
            routes = this
            database(id, "original.sqlite", original, "sqlrev0001.sqlite")
        }) { model ->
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
        withArtifactFileCatalog({
            database(
                id = id,
                file = "legacy.db",
                bytes = fakeDbBytes,
                ref = "fakedb0001.db",
                type = "application/octet-stream",
            )
        }) { model ->
            model.select(id, Item(id, "legacy.db", Kind.File, null))
            val state = model.await<ArtifactContent.Unsupported>(id)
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
        val firstBytes = temporary.createSqliteBytes("CREATE TABLE t (id INT)")
        val emptyBytes = temporary.createSqliteBytes("CREATE TABLE tmp (id INT)", "DROP TABLE tmp")
        val hugeDownloads = AtomicInteger()
        withArtifactFileCatalog({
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
        }) { model ->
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
        withArtifactFileCatalog(
            setup = { database(corruptId, "corrupt.sqlite3", corruptBytes, "sqlbad0001.sqlite3") },
        ) { model ->
            model.select(corruptId, Item(corruptId, "corrupt.sqlite3", Kind.File, null))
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
            model.select(id, Item(id, "logs.sqlite", Kind.File, null))
            val sqlite = model.await<ArtifactContent.Sqlite>(id).content as ArtifactContent.Sqlite
            assertTrue(
                model.previewStore.openRootSqliteTableOverlay(id, sqlite.index.tables.single()),
            )
            assertNotNull(model.previewStore.overlays.sqliteTableOverlay)

            runStep { unavailable.value = setOf(CHAT_PERSONAL) }
            assertNull(model.previewStore.overlays.sqliteTableOverlay)
        }
    }

    @Test
    fun attachmentHelpersClassifySqlite() {
        for (type in listOf("application/vnd.sqlite3", "application/x-sqlite3")) {
            assertEquals("export.sqlite", normalizeAttachmentFilename("export", type))
        }
        assertTrue(isAttachmentSqlite("application/vnd.sqlite3", "blob"))
        assertTrue(isAttachmentSqlite("application/octet-stream", "data.db"))
        assertFalse(isAttachmentSqlite("text/plain", "data.db"))
    }
}
