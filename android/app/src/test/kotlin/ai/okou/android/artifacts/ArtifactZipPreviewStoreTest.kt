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

    private suspend inline fun <reified T : ArtifactContent> ArtifactCatalogModel.await(
        id: String,
    ) = checkNotNull(observePreview(id).first { it?.content is T })

    private suspend fun ArtifactCatalogModel.awaitZip(id: String) =
        await<ArtifactContent.Zip>(id).content as ArtifactContent.Zip

    private suspend fun ArtifactCatalogModel.awaitProblem(id: String, problem: ArtifactProblem) =
        checkNotNull(observePreview(id).first { it?.problem == problem })

    @Test
    fun evictsCorruptZipFromDiskCacheAndSetsZipInvalidWhileKeepingSave() {
        val id = zipId(5)
        val downloads = AtomicInteger()
        val serveValid = AtomicBoolean(false)
        val validZip = textZip("ok.txt" to "valid")
        withArtifactFileCatalog({
            file(id, "broken.zip", validZip, "zipbad0001.zip", size = 128L) {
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
    @Config(application = ZipCleanupApplication::class)
    fun nestedPreviewsKeepTheirSourceUntilBackAndRejectClicksFromPreviousEntries() {
        val id = zipId(8)
        val leaf = textZip("a.txt" to "A", "b.txt" to "B")
        val mid = buildZipBytes("leaf.zip" to leaf)
        val bytes = buildZipBytes("a.zip" to mid, "b.zip" to mid)
        withArtifactFileCatalog(setup = { file(id, "nested.zip", bytes) }) { model ->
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
            setup = { file(id, "private.zip", zipBytes, deny = { denied.get() }) },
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
            model.pauseAndResume()
            model.awaitProblem(id, ArtifactProblem.Denied)
            assertTrue(store.overlays.zipEntryStack.isEmpty())
            assertExtractionDirectoryRemoved(revoked)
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
                file(firstId, "first-local-neighbor.zip", firstBytes, "zipfst0002.zip")
                file(localId, "neighbor-local.zip", localBytes, "ziploc0002.zip") {
                    localDownloads.incrementAndGet()
                    bytesResponse(localBytes)
                }
                file(corruptId, "cached-corrupt-neighbor.zip", validRemoteBytes, "zipbad0002.zip") {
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
    fun attachmentHelpersClassifySqlite() {
        for (type in listOf("application/vnd.sqlite3", "application/x-sqlite3")) {
            assertEquals("export.sqlite", normalizeAttachmentFilename("export", type))
        }
        assertTrue(isAttachmentSqlite("application/vnd.sqlite3", "blob"))
        assertTrue(isAttachmentSqlite("application/octet-stream", "data.db"))
        assertFalse(isAttachmentSqlite("text/plain", "data.db"))
    }
}
