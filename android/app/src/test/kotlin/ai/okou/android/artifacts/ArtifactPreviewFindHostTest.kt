package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.LocalFilePreviewKind as Kind
import ai.okou.android.chat.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.lifecycle.viewmodel.*
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalTestApi::class)
internal class ArtifactPreviewFindHostTest : ArtifactPreviewUiFixture() {
    private fun clipboardText() =
        compose.activity.clipboardManager().primaryClip?.getItemAt(0)?.text?.toString()

    private fun mountAttachments(items: List<LocalFilePreviewItem>) =
        mountLocalViewer(items, scopeTitle = "Attachments", interactive = false)

    private fun mountAttachments(item: LocalFilePreviewItem) = mountAttachments(listOf(item))

    private fun openPopupItem(label: String): SemanticsNodeInteraction {
        desc("More actions").clickAndExpect { waitTag("workspace_popup", 5_000) }
        return popupItem(label)
    }

    private fun popupItem(label: String) = node(inTag("workspace_popup") and hasText(label))

    private fun showLocalArchive(
        accessKey: String,
        filename: String,
        contentType: String,
        file: File,
    ) = mountLocalViewer(localItem(accessKey, Kind.Zip, file, contentType, filename = filename))

    private fun withRemoteTarPreview(
        id: String = "20000000-2000-4000-8000-000000000001",
        bytes: ByteArray,
        beforeBytes: () -> Unit = {},
        downloadBytes: () -> ByteArray = { bytes },
        block: (ArtifactCatalogModel) -> Unit,
    ) =
        withRemoteArtifactPreview(
            id = id,
            filename = "release.tar.gz",
            kind = ArtifactKind.File,
            routes = {
                file(
                    id = id,
                    filename = "release.tar.gz",
                    bytes = bytes,
                    ref = "tgzui00001.gz",
                    fileId = "file-tgz-ui",
                    contentType = "application/gzip",
                    date = "2026-12-18T10:00:00.000Z",
                    path = "/bytes/ui.tar.gz",
                    downloadPath = "/download/tgzui00001.gz",
                    downloadBody = { bytesResponse(downloadBytes()) },
                ) {
                    beforeBytes()
                    bytesResponse(bytes)
                }
            },
            block = block,
        )

    private fun openArchiveMenu() {
        toolbarMore().clickAndExpect { waitText(str(MediaR.string.artifact_save)) }
        desc(str(MediaR.string.artifact_share_file)).assertExists()
    }

    private fun assertArchiveExportWithoutOpen() {
        tag("artifact_open_with_button").assertDoesNotExist()
        openArchiveMenu()
        text(str(MediaR.string.artifact_open_with)).assertDoesNotExist()
    }

    private fun assertUnsafeArchiveChrome() {
        waitText(str(ArtifactsR.string.artifact_zip_invalid))
        assertArchiveExportWithoutOpen()
    }

    @Test
    fun truncatedLogCopiesOnlyThePreparedPrefixAndLosesCopyWhenAccessIsRevoked() {
        val file =
            temporary.newFile("large.log").apply {
                writeText("complete line\n" + "x".repeat(MAX_ARTIFACT_TEXT_BYTES.toInt()))
            }
        val item = localItem("large-log", Kind.Document, file, "text/plain")
        var allowed by mutableStateOf(true)
        compose.setOkouContent {
            LocalFileViewer(item = item, wide = false, onBack = {}, canAccess = { allowed })
        }
        waitText("complete line")
        openPopupItem("Copy preview").performClick()
        compose.waitUntil(5_000) { clipboardText() == "complete line" }
        compose.runOnIdle { allowed = false }
        openPopupItem("Find").assertIsDisplayed()
        assertMissing("Copy preview", "Copy content")
    }

    @Test
    fun openWithChecksTheDownloadedArchiveWhenALiveReferenceChangesAfterPreview() {
        val safe = buildTarGzBytes(listOf("readme.txt" to "ok".toByteArray()))
        val download = AtomicReference(buildDeclaredBombTarGzBytes())
        withRemoteTarPreview(
            bytes = safe,
            downloadBytes = download::get,
        ) {
            waitText("readme.txt")
            val openWith = str(MediaR.string.artifact_open_with)
            openArchiveMenu()
            text(openWith).clickAndExpect { waitText(str(MediaR.string.artifact_open_denied)) }
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            download.set(safe)
            openArchiveMenu()
            text(openWith).clickAndExpect { awaitViewIntent() }
        }
    }

    @Test
    fun omitsOpenWithInToolbarAndStatusForRemoteUnsafeTarGz() =
        withRemoteTarPreview(bytes = buildDeclaredBombTarGzBytes()) { assertUnsafeArchiveChrome() }

    @Test
    fun omitsOpenWithInToolbarAndStatusForLocalUnsafeTarGz() {
        val bombFile = writeFile("bomb-local.tar.gz", buildDeclaredBombTarGzBytes())
        showLocalArchive("local-bomb-targz", "bomb-local.tar.gz", "application/gzip", bombFile)
        assertUnsafeArchiveChrome()
    }
}
