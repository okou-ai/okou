package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.LocalFilePreviewItem
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.LocalFileViewer
import ai.okou.android.chat.ModalLocalFileViewerDialog
import ai.okou.android.runWithManualClock
import android.content.ClipboardManager
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class ArtifactPreviewFindHostTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun clipboardText() =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    private fun buildZipFile(name: String, entries: List<Pair<String, String>>): File {
        val file = temporary.newFile(name)
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        file.writeBytes(baos.toByteArray())
        return file
    }

    private fun buildEncryptedZipFile(name: String): File {
        val file = temporary.newFile(name)
        val payload = "secret".toByteArray(Charsets.UTF_8)
        val nameBytes = "locked.txt".toByteArray(Charsets.UTF_8)
        val gpbf = (0x0800 or 0x0001).toShort()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val out = ByteArrayOutputStream()
        val cd = ByteArrayOutputStream()
        fun writeLe(target: ByteArrayOutputStream, size: Int, fill: ByteBuffer.() -> Unit) {
            target.write(
                ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array(),
            )
        }
        writeLe(out, 30) {
            val _ =
                putInt(0x04034B50)
                    .putShort(20)
                    .putShort(gpbf)
                    .putShort(ZipEntry.STORED.toShort())
                    .putInt(0)
                    .putInt(crc)
                    .putInt(payload.size)
                    .putInt(payload.size)
                    .putShort(nameBytes.size.toShort())
                    .putShort(0)
        }
        out.write(nameBytes)
        out.write(payload)
        val cdOffset = out.size()
        writeLe(cd, 46) {
            val _ =
                putInt(0x02014B50)
                    .putShort(20)
                    .putShort(20)
                    .putShort(gpbf)
                    .putShort(ZipEntry.STORED.toShort())
                    .putInt(0)
                    .putInt(crc)
                    .putInt(payload.size)
                    .putInt(payload.size)
                    .putShort(nameBytes.size.toShort())
                    .putShort(0)
                    .putShort(0)
                    .putShort(0)
                    .putShort(0)
                    .putInt(0)
                    .putInt(0)
        }
        cd.write(nameBytes)
        val cdBytes = cd.toByteArray()
        out.write(cdBytes)
        writeLe(out, 22) {
            val _ =
                putInt(0x06054B50)
                    .putInt(0)
                    .putShort(1)
                    .putShort(1)
                    .putInt(cdBytes.size)
                    .putInt(cdOffset)
                    .putShort(0)
        }
        file.writeBytes(out.toByteArray())
        return file
    }

    @Test
    fun overflowMenuCopiesOnlyTheCurrentTextOrMarkdownSourceAfterFind() {
        val logFile = temporary.newFile("server.log").apply { writeText("INFO ready\nERROR boom") }
        val mdFile = temporary.newFile("guide.md").apply { writeText("# Heading\nSome markdown") }
        val items =
            listOf(
                LocalFilePreviewItem(
                    accessKey = "log-1",
                    kind = LocalFilePreviewKind.Document,
                    filename = "server.log",
                    contentType = "text/plain",
                    size = logFile.length(),
                    file = LocalFileState.Ready(logFile),
                ),
                LocalFilePreviewItem(
                    accessKey = "md-1",
                    kind = LocalFilePreviewKind.Document,
                    filename = "guide.md",
                    contentType = "text/markdown",
                    size = mdFile.length(),
                    file = LocalFileState.Ready(mdFile),
                ),
            )
        compose.setContent {
            OkouTheme(dark = false) {
                LocalFileViewer(
                    items = items,
                    wide = false,
                    onBack = {},
                    scopeTitle = "Attachments",
                )
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_plain_text_source"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("workspace_popup"), 5_000)

        val findBounds =
            compose
                .onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText("Find"))
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val saveBounds =
            compose
                .onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText("Save file"))
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val copy = compose.onNodeWithText("Copy content")
        val copyBounds = copy.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(findBounds.top < copyBounds.top && copyBounds.top < saveBounds.top)
        copy.performClick()
        compose.waitUntil(5_000) { clipboardText() == "INFO ready\nERROR boom" }
        compose.onNodeWithContentDescription("More actions").performClick()

        // The Markdown page gets a fresh Find action after switching from the log.
        compose
            .onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText("Find"))
            .performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)
        compose.onNodeWithContentDescription("Close find").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 5_000)

        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hasText("Heading"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("workspace_popup"), 5_000)
        val find = compose.onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText("Find"))
        val save =
            compose.onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText("Save file"))
        assertTrue(find.getUnclippedBoundsInRoot().top < save.getUnclippedBoundsInRoot().top)
        copy.performClick()
        compose.waitUntil(5_000) { clipboardText() == "# Heading\nSome markdown" }
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
        find.performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("heading")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
    }

    @Test
    fun truncatedLogCopiesOnlyThePreparedPrefixAndLosesCopyWhenAccessIsRevoked() {
        val file =
            temporary.newFile("large.log").apply {
                writeText("complete line\n" + "x".repeat(MAX_ARTIFACT_TEXT_BYTES.toInt()))
            }
        val item =
            LocalFilePreviewItem(
                accessKey = "large-log",
                kind = LocalFilePreviewKind.Document,
                filename = file.name,
                contentType = "text/plain",
                size = file.length(),
                file = LocalFileState.Ready(file),
            )
        var allowed by mutableStateOf(true)
        compose.setContent {
            OkouTheme(dark = false) {
                LocalFileViewer(item = item, wide = false, onBack = {}, canAccess = { allowed })
            }
        }
        compose.waitUntilExactlyOneExists(hasText("complete line"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Copy preview").performClick()
        compose.waitUntil(5_000) { clipboardText() == "complete line" }
        compose.runOnIdle { allowed = false }
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Find").assertIsDisplayed()
        compose.onNodeWithText("Copy preview").assertDoesNotExist()
        compose.onNodeWithText("Copy content").assertDoesNotExist()
    }

    @Test
    fun markdownArchiveEntryFindSearchesItsOwnDocument() {
        val zip =
            buildZipFile("docs.zip", listOf("Guide.md" to "# Steps\n\n- Step one\n- Step two"))
        val item =
            LocalFilePreviewItem(
                accessKey = "docs",
                kind = LocalFilePreviewKind.Zip,
                filename = zip.name,
                contentType = "application/zip",
                size = zip.length(),
                file = LocalFileState.Ready(zip),
            )
        compose.setContent {
            OkouTheme(dark = false) {
                LocalFileViewer(item = item, wide = false, onBack = {}, scopeTitle = "Attachments")
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_entry_0"), 5_000)
        compose.onNodeWithTag("artifact_zip_entry_0").performClick()
        compose.waitUntilExactlyOneExists(hasText("Steps"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Copy content").performClick()
        compose.waitUntil(5_000) { clipboardText() == "# Steps\n\n- Step one\n- Step two" }
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
        compose.onNodeWithText("Find").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("step")
        compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 5_000)
        compose.onNodeWithText("Steps").assertIsDisplayed()
    }

    @Test
    fun localArchiveFilterPreservesStateAcrossEntryDrillDownAndSupportsEntryFind() {
        val zipFile =
            buildZipFile(
                "bundle.zip",
                listOf(
                    "README.md" to "# Root readme",
                    "src/auth/Token.kt" to "val token = \"abc\"\nval nextToken = token",
                    "src/ui/Theme.kt" to "val palette = 1",
                ),
            )
        val item =
            LocalFilePreviewItem(
                accessKey = "zip-1",
                kind = LocalFilePreviewKind.Zip,
                filename = "bundle.zip",
                contentType = "application/zip",
                size = zipFile.length(),
                file = LocalFileState.Ready(zipFile),
            )
        compose.setContent {
            OkouTheme(dark = false) {
                LocalFileViewer(item = item, wide = false, onBack = {}, scopeTitle = "Attachments")
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_entry_1"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
        compose.onNodeWithText("Find").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)

        // Filter parent archive to "auth" -> only src/auth/Token.kt remains.
        compose.onNodeWithTag("artifact_find_input").performTextInput("auth")
        compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)
        compose.onNodeWithTag("artifact_zip_entry_0").assertDoesNotExist()
        compose.onNodeWithTag("artifact_zip_entry_1").assertIsDisplayed().performClick()

        // Inside ZipEntrySequenceScreen, open independent Find on Token.kt.
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_code_preview"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
        compose.onNodeWithText("Find").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("token")
        compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)

        // First Back closes child entry Find; second Back returns to parent archive with filter
        // intact.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 5_000)
        compose.runWithManualClock {
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.mainClock.advanceTimeUntil(1_000) {
                compose
                    .onAllNodes(hasTestTag("artifact_zip_summary"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            // The first frame back must already show the filtered directory.
            compose.onNodeWithTag("artifact_zip_entry_1").assertExists()
            compose.onNodeWithTag("artifact_zip_entry_0").assertDoesNotExist()
            compose.onNodeWithTag("artifact_zip_entry_2").assertDoesNotExist()
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)
        compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)
        compose.onNodeWithTag("artifact_zip_entry_1").assertIsDisplayed()
        compose.onNodeWithTag("artifact_zip_entry_0").assertDoesNotExist()
    }

    @Test
    fun pagerSwitchResetsOpenFindStateCleanly() {
        val file1 = temporary.newFile("a.txt").apply { writeText("needle one needle two") }
        val file2 = temporary.newFile("b.txt").apply { writeText("other content needle") }
        val items =
            listOf(
                LocalFilePreviewItem(
                    accessKey = "txt-1",
                    kind = LocalFilePreviewKind.Document,
                    filename = "a.txt",
                    contentType = "text/plain",
                    size = file1.length(),
                    file = LocalFileState.Ready(file1),
                ),
                LocalFilePreviewItem(
                    accessKey = "txt-2",
                    kind = LocalFilePreviewKind.Document,
                    filename = "b.txt",
                    contentType = "text/plain",
                    size = file2.length(),
                    file = LocalFileState.Ready(file2),
                ),
            )
        compose.setContent {
            OkouTheme(dark = false) {
                LocalFileViewer(
                    items = items,
                    wide = false,
                    onBack = {},
                    scopeTitle = "Attachments",
                )
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_plain_text_source"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
        compose.onNodeWithText("Find").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("needle")
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)

        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 5_000)
        compose.onNodeWithTag("artifact_find_bar").assertDoesNotExist()
    }

    @Test
    fun localPdfWithoutSearchFeatureHidesFindInOverflowMenu() {
        attachRobolectricDisplay(compose.activity)
        val pdfFile = temporary.newFile("old-api.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile), pageCount = 2)
        val item =
            LocalFilePreviewItem(
                accessKey = "pdf-1",
                kind = LocalFilePreviewKind.Pdf,
                filename = "old-api.pdf",
                contentType = "application/pdf",
                size = pdfFile.length(),
                file = LocalFileState.Ready(pdfFile),
            )
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides
                        PdfDocumentOpener { _, _, _ -> handle.document },
                    LocalPdfTextSearchSupported provides false,
                ) {
                    LocalFileViewer(
                        item = item,
                        wide = false,
                        onBack = {},
                        scopeTitle = "Attachments",
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("workspace_popup"), 5_000)
        compose
            .onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText("Find"))
            .assertDoesNotExist()
    }

    @Test
    fun encryptedArchiveEntryHidesFindInOverflowMenu() {
        val zipFile = buildEncryptedZipFile("locked.zip")
        val item =
            LocalFilePreviewItem(
                accessKey = "enc-zip-1",
                kind = LocalFilePreviewKind.Zip,
                filename = "locked.zip",
                contentType = "application/zip",
                size = zipFile.length(),
                file = LocalFileState.Ready(zipFile),
            )
        compose.setContent {
            OkouTheme(dark = false) {
                LocalFileViewer(item = item, wide = false, onBack = {}, scopeTitle = "Attachments")
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_entry_0"), 5_000)
        compose.onNodeWithTag("artifact_zip_entry_0").performClick()
        compose.waitUntilExactlyOneExists(
            hasText("This file is encrypted and can’t be previewed"),
            5_000,
        )
        // Encrypted archive entry has no export actions and no Find action -> overflow menu absent.
        compose.onNodeWithContentDescription("More actions").assertDoesNotExist()
    }

    @Test
    fun contentBecomingUnavailableClosesOpenFindBarAndHidesFind() {
        val logFile = temporary.newFile("ephemeral.log").apply { writeText("alpha one alpha two") }
        var fileState by mutableStateOf<LocalFileState>(LocalFileState.Ready(logFile))
        compose.setContent {
            OkouTheme(dark = false) {
                val item =
                    LocalFilePreviewItem(
                        accessKey = "doc-revoke-1",
                        kind = LocalFilePreviewKind.Document,
                        filename = "ephemeral.log",
                        contentType = "text/plain",
                        size = logFile.length(),
                        file = fileState,
                    )
                LocalFileViewer(
                    item = item,
                    wide = false,
                    onBack = {},
                    scopeTitle = "Attachments",
                )
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_plain_text_source"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
        compose.onNodeWithText("Find").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)

        compose.runOnIdle { fileState = LocalFileState.Unavailable }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 5_000)
        compose.onNodeWithTag("artifact_find_bar").assertDoesNotExist()
        compose.onNodeWithContentDescription("More actions").assertDoesNotExist()
    }

    @Test
    fun modalLocalFileViewerDialogBackClosesFindBeforeDismissingModal() {
        val logFile = temporary.newFile("modal.log").apply { writeText("alpha one alpha two") }
        val item =
            LocalFilePreviewItem(
                accessKey = "modal-doc-1",
                kind = LocalFilePreviewKind.Document,
                filename = "modal.log",
                contentType = "text/plain",
                size = logFile.length(),
                file = LocalFileState.Ready(logFile),
            )
        var modalOpen by mutableStateOf(true)
        var modalDismissed = 0
        compose.setContent {
            OkouTheme(dark = false) {
                if (modalOpen) {
                    ModalLocalFileViewerDialog(
                        onBack = {
                            modalDismissed += 1
                            modalOpen = false
                        },
                    ) {
                        LocalFileViewer(
                            item = item,
                            wide = false,
                            handleSystemBack = false,
                            onBack = {
                                modalDismissed += 1
                                modalOpen = false
                            },
                            scopeTitle = "Attachments",
                        )
                    }
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_plain_text_source"), 5_000)
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
        compose.onNodeWithText("Find").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)

        // First System Back on the modal Dialog closes Find without dismissing the modal.
        compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 5_000)
        compose.onNodeWithTag("artifact_find_bar").assertDoesNotExist()
        assertEquals(0, modalDismissed)

        // Second System Back dismisses the modal Dialog.
        compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        compose.waitUntil(5_000) { modalDismissed == 1 }
    }
}
