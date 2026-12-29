package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import ai.okou.android.artifacts.LocalFilePreviewKind as PreviewKind
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.pdf.PdfPasswordException
import java.io.*
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
internal class LocalFileViewerTest : ActivityFileFixture() {
    @Test
    fun localFileViewerReportsShareDeniedAndShareFailedViaSnackbarInsteadOfSaveBanner() {
        val docFile = tempTextFile("share-notes.txt", "Share body")
        val allowed = mutableStateOf(true)
        setLocalViewer(canAccess = { allowed.value }) {
            docItem("share-doc", "share-notes.txt", docFile)
        }
        val shareDenied = str(MediaR.string.artifact_share_denied)
        val shareFailed = str(MediaR.string.artifact_share_failed)
        val saveDenied = str(MediaR.string.artifact_save_denied)
        val saveFailed = str(MediaR.string.artifact_save_failed)
        waitText("Share body")
        // Revoking access after the tap reports share-specific denial via snackbar.
        clickShareAndRevoke(MediaR.string.artifact_share_file, allowed)
        waitText(shareDenied)
        tag("artifact_action_feedback").assertIsDisplayed()
        assertMissing(saveDenied, saveFailed)
        // Removing the backing file before copy reports share-specific failure via snackbar.
        compose.runOnIdle { allowed.value = true }
        assertTrue(docFile.delete())
        desc(str(MediaR.string.artifact_share_file)).clickAndExpect { waitText(shareFailed) }
        tag("artifact_action_feedback").assertIsDisplayed()
        assertMissing(shareDenied, saveDenied, saveFailed)
    }

    @Test
    fun localFileViewerDoesNotReplayShareFailureAfterPagingAwayAndBack() {
        val firstFile = tempPngFile("first-share.png")
        val secondFile = tempPngFile("second-share.png")
        val allowed = mutableStateOf(true)
        setLocalViewer(
            listOf(
                imageItem("first-image", "first-share.png", firstFile),
                imageItem("second-image", "second-share.png", secondFile),
            ),
            canAccess = { allowed.value },
        )
        val shareDenied = str(MediaR.string.artifact_share_denied)
        val first = waitImage("first-share.png")
        clickShareAndRevoke(MediaR.string.artifact_share_image, allowed)
        waitText(shareDenied)
        performCustomAction(first, str(MediaR.string.artifact_image_next_page))
        val second = waitImage("second-share.png")
        text(shareDenied).assertDoesNotExist()
        performCustomAction(second, str(MediaR.string.artifact_image_previous_page))
        waitImage("first-share.png")
        compose.expectAfterIdle { text(shareDenied).assertDoesNotExist() }
    }

    @Test
    fun localFileViewerLocksPagingWhilePdfPasswordDialogIsOpen() {
        val pdfFile = tempTextFile("locked.pdf", "%PDF-locked")
        val imageFile = tempPngFile("next.png")
        val opener = PdfDocumentOpener { _, _, _ -> throw PdfPasswordException("Locked") }
        attachRobolectricDisplay(compose.activity)
        setLocalViewer(
            listOf(
                previewItem(
                    "locked-pdf",
                    PreviewKind.Pdf,
                    "locked.pdf",
                    "application/pdf",
                    LocalFileState.Ready(pdfFile),
                ),
                imageItem("next-image", "next.png", imageFile),
            ),
            LocalPdfDocumentOpener provides opener,
            LocalPdfPasswordUnlockSupported provides true,
        )
        waitText(str(ArtifactsR.string.artifact_pdf_password_title))
        tag("image_viewer_pager").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.ScrollBy))
        text("Cancel").clickAndExpect { waitTag("artifact_pdf_unlock_button") }
        tag("image_viewer_pager").assert(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy))
    }

    private fun str(resId: Int): String = compose.activity.getString(resId)

    private fun waitText(label: String) = waitExists(hasText(label), 5_000)

    private fun waitImage(description: String): SemanticsMatcher =
        (hasTestTag("artifact_image_transform") and hasContentDescription(description)).also {
            waitExists(it, 5_000)
        }

    private fun tempTextFile(name: String, text: String): File =
        File(temporary.root, name).apply { writeText(text) }

    private fun tempPngFile(name: String): File = File(temporary.root, name).also(::writeTestPng)

    private fun previewItem(
        accessKey: String,
        kind: PreviewKind,
        filename: String,
        contentType: String,
        file: LocalFileState,
        size: Long = (file as? LocalFileState.Ready)?.file?.length() ?: 64L,
    ) = LocalFilePreviewItem(accessKey, kind, filename, contentType, size = size, file = file)

    private fun docItem(
        accessKey: String,
        filename: String,
        file: LocalFileState,
        contentType: String = "text/plain",
        size: Long = (file as? LocalFileState.Ready)?.file?.length() ?: 64L,
    ) = previewItem(accessKey, PreviewKind.Document, filename, contentType, file, size)

    private fun docItem(
        accessKey: String,
        filename: String,
        file: File,
        contentType: String = "text/plain",
        size: Long = file.length(),
    ) = docItem(accessKey, filename, LocalFileState.Ready(file), contentType, size)

    private fun imageItem(accessKey: String, filename: String, file: File) =
        previewItem(accessKey, PreviewKind.Image, filename, "image/png", LocalFileState.Ready(file))

    private fun setViewerContent(
        vararg extraProviders: ProvidedValue<*>,
        restoration: StateRestorationTester? = null,
        content: @Composable () -> Unit,
    ) {
        val body: @Composable () -> Unit = {
            CompositionLocalProvider(LocalDestinationInteractive provides true, *extraProviders) {
                OkouTheme(content = content)
            }
        }
        if (restoration != null) restoration.setContent(body) else compose.setContent(body)
    }

    private fun setLocalViewer(
        vararg extraProviders: ProvidedValue<*>,
        restoration: StateRestorationTester? = null,
        canAccess: (String) -> Boolean = { true },
        item: () -> LocalFilePreviewItem,
    ) =
        setViewerContent(*extraProviders, restoration = restoration) {
            LocalFileViewer(item = item(), wide = false, onBack = {}, canAccess = canAccess)
        }

    private fun setLocalViewer(
        items: List<LocalFilePreviewItem>,
        vararg extraProviders: ProvidedValue<*>,
        canAccess: (String) -> Boolean = { true },
    ) =
        setViewerContent(*extraProviders) {
            LocalFileViewer(items = items, wide = false, onBack = {}, canAccess = canAccess)
        }

    private fun clickShareAndRevoke(shareRes: Int, allowed: MutableState<Boolean>) {
        desc(str(shareRes)).performSemanticsAction(SemanticsActions.OnClick) { click ->
            assertTrue(click())
            allowed.value = false
        }
    }

    private fun performCustomAction(matcher: SemanticsMatcher, label: String) {
        val actions = node(matcher).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle { assertTrue(actions.single { it.label == label }.action()) }
    }

    private fun writeTestPng(target: File) {
        target.parentFile!!.mkdirs()
        target.writeBytes(testPngBytes())
    }
}
