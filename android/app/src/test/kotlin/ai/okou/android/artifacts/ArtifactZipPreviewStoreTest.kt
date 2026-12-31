package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.chat.*
import java.io.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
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
    fun attachmentHelpersClassifySqlite() {
        for (type in listOf("application/vnd.sqlite3", "application/x-sqlite3")) {
            assertEquals("export.sqlite", normalizeAttachmentFilename("export", type))
        }
        assertTrue(isAttachmentSqlite("application/vnd.sqlite3", "blob"))
        assertTrue(isAttachmentSqlite("application/octet-stream", "data.db"))
        assertFalse(isAttachmentSqlite("text/plain", "data.db"))
    }
}
