package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.LocalFilePreviewKind as PreviewKind
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import androidx.compose.ui.test.*
import java.io.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class ArtifactZipPreviewUiTest : ArtifactPreviewUiFixture() {
    private fun openAndLockedZip(): ByteArray =
        buildStoredZipBytes(
            listOf(
                Triple("open.txt", "Readable".toByteArray(Charsets.UTF_8), false),
                Triple("locked.txt", byteArrayOf(1, 2, 3), true),
            ),
        )

    private fun swipePreview(right: Boolean = false) =
        tag("artifact_preview").performTouchInput { if (right) swipeRight() else swipeLeft() }

    private fun mountZipArtifact(
        zipBytes: ByteArray,
        title: String = "release.zip",
        downloadAllowed: Boolean = true,
        block: (ArtifactCatalogModel, String) -> Unit,
    ) {
        val zipId = "10000000-3000-4000-8000-000000000001"
        withRemoteArtifactPreview(
            id = zipId,
            filename = title,
            kind = ArtifactKind.Zip,
            awaitZipContent = true,
            routes = {
                file(
                    id = zipId,
                    filename = title,
                    bytes = zipBytes,
                    ref = "zipui00001.zip",
                    fileId = "file-zip-ui",
                    path = "/artifact-bytes/ui.zip",
                    downloadAllowed = downloadAllowed,
                )
            },
        ) {
            block(it, zipId)
        }
    }

    @Test
    fun hidesExportWhenPreviewOnlyOrEncryptedAndNeverExposesParentLinks() {
        // previewOnly archive: open entry still exposes Find while hiding Save/Share/Open/Link;
        // an encrypted entry has no menu at all.
        mountZipArtifact(openAndLockedZip(), title = "restricted.zip", downloadAllowed = false) {
            _,
            _ ->
            openEntry("open.txt")
            waitText("Readable")
            toolbarMore().assertDisplayedAndClick()
            waitText(str(MediaR.string.artifact_find))
            assertMissing(
                str(MediaR.string.artifact_open_with),
                str(MediaR.string.artifact_share_file),
                str(MediaR.string.artifact_save),
                str(UiR.string.okou_copy_link),
            )
        }
    }

    @Test
    fun hidesExportForAnExternalOnlyEntryMarkedEncryptedInTheLocalHeader() {
        val archive = buildZipBytes("locked.docx" to byteArrayOf(1))
        archive[6] = (archive[6].toInt() or 1).toByte()
        mountZipArtifact(archive) { _, _ ->
            waitTag("artifact_zip_all_encrypted_notice", 5_000)
            openEntry("locked.docx")
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            desc(str(MediaR.string.artifact_share_file)).assertDoesNotExist()
            assertMissing(toolbarMore(), tag("artifact_open_with_button"))
        }
    }

    @Test
    fun hidesExportWhenReadingRevealsEncryptionAfterIndexing() {
        val archive = buildZipBytes("locked.txt" to byteArrayOf(1))
        mountZipArtifact(archive) { model, id ->
            val indexed = model.observePreview(id).value?.content as ArtifactContent.Zip
            archive[6] = (archive[6].toInt() or 1).toByte()
            indexed.file.writeBytes(archive)
            openEntry("locked.txt")
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            desc(str(MediaR.string.artifact_share_file)).assertDoesNotExist()
            toolbarMore().assertDoesNotExist()
        }
    }

    @Test
    fun zipEntryOfficeOpensDirectlyWhileApkRequiresConfirmation() {
        val docxBytes = "PK\u0003\u0004zip-docx-payload".toByteArray()
        val apkBytes = "apk-bytes".toByteArray()
        val zipBytes = buildZipBytes("installer.apk" to apkBytes, "report.docx" to docxBytes)
        val openWithLabel = str(MediaR.string.artifact_open_with)
        val packageTitle = str(MediaR.string.artifact_open_package_title)
        val packageConfirm = str(MediaR.string.artifact_open_package_confirm)
        val cancelLabel = str(UiR.string.settings_cancel)

        mountZipArtifact(zipBytes, title = "deliverables.zip") { _, _ ->
            // Open report.docx -> unsupported fallback shows inline Open with and launches
            // ACTION_VIEW directly with concrete Office MIME.
            openEntry("report.docx")
            awaitTagNode("artifact_open_with_button", 5_000).performClick()
            val mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            awaitViewIntent(mimeType, "report.docx", docxBytes)
            // Swipe right to installer.apk -> Open with is shown and prompts before staging/launch.
            swipePreview(right = true)
            waitText("installer.apk")
            tag("artifact_open_with_button").assertIsDisplayed()
            toolbarMore().clickAndExpect { waitText(str(MediaR.string.artifact_save)) }
            desc(str(MediaR.string.artifact_share_file)).assertIsDisplayed()
            val overflowOpenWith = node(hasText(openWithLabel) and hasAnyAncestor(isPopup()))
            overflowOpenWith.assertIsDisplayed()
            val cache = File(compose.activity.cacheDir, "artifact-shares")
            val beforeApkCopies = cache.list()?.toSet().orEmpty()
            overflowOpenWith.clickAndExpect { waitText(packageTitle) }
            text(cancelLabel).clickAndSettle()
            text(packageTitle).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(beforeApkCopies, cache.list()?.toSet().orEmpty())
            tag("artifact_open_with_button").clickAndExpect { waitText(packageTitle) }
            text(packageConfirm).performClick()
            awaitViewIntent("application/vnd.android.package-archive", "installer.apk", apkBytes)
        }
    }

    @Test
    fun localFileViewerDemotesNonSqliteDbToUnsupportedFallback() {
        val fakeDb = File(temporary.newFolder(), "legacy.db").apply { writeText("plain text file") }
        mountLocalViewer(
            localItem("local-sql-2", PreviewKind.Database, fakeDb, "application/octet-stream"),
        )
        waitText(str(MediaR.string.artifact_preview_unsupported))
        tag("artifact_open_with_button").assertDisplayedAndClick()
        awaitViewIntent("application/octet-stream")
    }
}
