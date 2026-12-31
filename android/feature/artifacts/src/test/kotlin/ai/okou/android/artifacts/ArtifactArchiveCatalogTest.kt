package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.artifacts.ArtifactPreviewEntry as PreviewEntry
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

    private suspend fun ArtifactCatalogModel.awaitZip(id: String) =
        awaitContent<ArtifactContent.Zip>(id).content as ArtifactContent.Zip

    @Test
    fun rejectsOversizedZipStreamDespiteSmallDeclaredSizeAndPreservesSave() {
        val streamId = zipId(2)
        val oversized = ByteArray((MAX_ZIP_BYTES + 1L).toInt())
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(streamId, "stream.zip", oversized, "zipstr0001.zip", size = 1024L)
            }
            model.select(streamId, Item(streamId, "Streamed Huge", Kind.File, null))
            assertNotNull(model.awaitContent<ArtifactContent.ZipOversized>(streamId).access?.save)
        }
    }

    @Test
    fun preservesSaveForTooManyZipEntries() {
        val manyId = zipId(7)
        val manyZip = buildZipBytes((1..(MAX_ZIP_ENTRIES + 1)).map { "f$it.txt" to ByteArray(0) })
        withPreviewCatalog { api, model ->
            api.installFiles {
                file(manyId, "many.zip", manyZip, "zipmny0001.zip")
            }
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
            val cache =
                (artifactsTestContext().applicationContext as ArtifactMediaHost).zipDiskCache
            assertTrue(cache.remove(checkNotNull(root.source).cacheKey))
            assertArrayEquals(bytes, root.file.readBytes())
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
}
