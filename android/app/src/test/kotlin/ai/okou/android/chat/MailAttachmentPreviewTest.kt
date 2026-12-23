package ai.okou.android.chat

import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.artifacts.FakePdfDocumentHandle
import ai.okou.android.artifacts.LocalPdfDocumentOpener
import ai.okou.android.artifacts.MAX_TEXT_BYTES
import ai.okou.android.artifacts.PdfDocumentOpener
import ai.okou.android.artifacts.attachRobolectricDisplay
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.ComponentDialog
import androidx.compose.runtime.ProvidedValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class MailAttachmentPreviewTest : MailAppPanelFixture() {
    private val viewerToolbarBack =
        hasContentDescription("Back") and hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
    private val inPanel = hasAnyAncestor(hasTestTag("mail-review-panel"))
    private val inAttachmentSheet = hasAnyAncestor(isDialog()) and !inPanel

    private fun str(id: Int) = compose.activity.getString(id)

    private fun tag(name: String, unmerged: Boolean = false) = compose.onNodeWithTag(name, unmerged)

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun desc(label: String) = compose.onNodeWithContentDescription(label)

    private fun inSheet(label: String) = compose.onNode(hasText(label) and inAttachmentSheet)

    private fun waitExists(matcher: SemanticsMatcher) =
        compose.waitUntilExactlyOneExists(matcher, 5_000)

    private fun waitGone(matcher: SemanticsMatcher) = compose.waitUntilDoesNotExist(matcher, 5_000)

    private fun att(name: String, mime: String, size: Long, id: String) =
        MailDraftAttachment(name, mime, size, id)

    private fun openAttachment(name: String) {
        text(name).performScrollTo().performClick()
    }

    private fun assertSheetItems(shown: List<String>, absent: List<String> = emptyList()) {
        shown.forEach { inSheet(it).assertIsDisplayed() }
        absent.forEach { inSheet(it).assertDoesNotExist() }
    }

    /** The sheet has no Close button; Back leaves it, as a drag on its handle does. */
    private fun closeSheet() {
        compose.runOnIdle {
            val sheet = checkNotNull(ShadowDialog.getLatestDialog())
            (sheet as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun closeViewerAndAssertPanel(waitCondition: (() -> Boolean)? = null) {
        compose.onNode(viewerToolbarBack).performClick()
        if (waitCondition != null) compose.waitUntil(5_000, waitCondition)
        else waitGone(hasTestTag("artifact_image_toolbar"))
        tag("mail-review-panel").assertIsDisplayed()
    }

    private fun attachmentSummary(typeResId: Int, bytes: Long) =
        compose.activity.getString(
            UiR.string.artifact_metadata,
            str(typeResId),
            Formatter.formatShortFileSize(compose.activity, bytes),
        )

    private fun assertSaveDocumentAction(
        menuDescId: Int,
        saveTextId: Int,
        expectedMime: String,
        expectedTitle: String,
        shareTextId: Int? = null,
    ) {
        if (shareTextId != null) desc(str(shareTextId)).assertIsDisplayed()
        desc(str(menuDescId)).assertIsDisplayed().performClick()
        val save = str(saveTextId)
        text(save).assertIsDisplayed()
        text(save).performClick()
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        assertEquals(expectedMime, launch.intent.type)
        assertEquals(expectedTitle, launch.intent.getStringExtra(Intent.EXTRA_TITLE))
    }

    private fun withAttachmentPanel(
        vararg attachments: MailDraftAttachment,
        draft: MailDraft = mailDraft().copy(attachments = attachments.toList()),
        extraProviders: List<ProvidedValue<*>> = emptyList(),
        configure: (Fixture) -> Unit,
        onFinally: () -> Unit = {},
        block: (Fixture) -> Unit,
    ) =
        withMailFixture(
            draft = draft,
            mount = extraProviders.isEmpty(),
            configure = configure,
            onFinally = onFinally,
        ) { fixture ->
            if (extraProviders.isNotEmpty()) content(fixture, extraProviders = extraProviders)
            val card = hasTestTag("mail-review-card") and hasText(draft.subject)
            waitExists(card)
            compose.onNode(card).performClick()
            block(fixture)
        }

    private fun assertMediaAttachmentPlayback(
        attachment: MailDraftAttachment,
        bytes: ByteArray,
        expectVideo: Boolean,
        beforePlay: (FakeMediaPlayerRegistry) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        val downloadedFiles = CopyOnWriteArrayList<File>()
        withAttachmentPanel(
            attachment,
            configure = { fixture ->
                app.mediaPlayerFactory = players.factory()
                fixture.downloadPartHandler = { _, _, file, _ ->
                    downloadedFiles += file
                    file.writeBytes(bytes)
                }
            },
            onFinally = { app.mediaPlayerFactory = null },
        ) {
            openAttachment(attachment.filename)
            beforePlay(players)
            text("Open with").assertDoesNotExist()

            desc("Play").performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { players.activeCount == 1 } }
            val activePlayer = checkNotNull(compose.runOnIdle { players.current })
            assertEquals(expectVideo, activePlayer.video)
            assertEquals(
                Uri.fromFile(downloadedFiles.single()).toString(),
                activePlayer.currentUriString,
            )
            assertNull(activePlayer.currentCacheKey)

            closeViewerAndAssertPanel {
                compose.runOnIdle { players.activeCount == 0 } && !downloadedFiles[0].exists()
            }
            assertTrue(activePlayer.released)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun imageMailAttachmentOpensFullScreenZoomableViewerWithImageActionsAndSingleBack() {
        withAttachmentPanel(
            att("diagram.png", "image/png", 128L, "img-1"),
            configure = { it.partBytes = mailDiagramPng() },
        ) {
            openAttachment("diagram.png")
            waitExists(hasContentDescription("diagram.png"))
            tag("artifact_image_transform").assertIsDisplayed()
            text("Open with").assertDoesNotExist()
            assertSaveDocumentAction(
                MediaR.string.artifact_image_actions,
                MediaR.string.artifact_save_image,
                "image/png",
                "diagram.png",
                MediaR.string.artifact_share_image,
            )
            closeViewerAndAssertPanel()
        }
    }

    @Test
    fun pdfMailAttachmentOpensFullScreenPdfViewerWithFileActionsAndClosesDocumentOnBack() {
        val openedHandle = FakePdfDocumentHandle()
        var openedUri: Uri? = null
        val opener = PdfDocumentOpener { _, uri, _ ->
            openedUri = uri
            openedHandle.document
        }
        val downloadedFiles = CopyOnWriteArrayList<File>()
        attachRobolectricDisplay(compose.activity)
        withAttachmentPanel(
            att("Proposal.pdf", "application/octet-stream", 4096L, "pdf-1"),
            extraProviders = listOf(LocalPdfDocumentOpener provides opener),
            configure = { fixture ->
                fixture.downloadPartHandler = { _, _, file, _ ->
                    downloadedFiles += file
                    file.writeText("%PDF-mail")
                }
            },
        ) {
            openAttachment("Proposal.pdf")
            waitExists(hasTestTag("artifact_pdf_surface"))
            assertEquals(1, downloadedFiles.size)
            assertEquals(Uri.fromFile(downloadedFiles.single()), openedUri)
            text("Open with").assertDoesNotExist()
            assertSaveDocumentAction(
                UiR.string.chat_more_actions,
                MediaR.string.artifact_save,
                "application/pdf",
                "Proposal.pdf",
                MediaR.string.artifact_share_file,
            )
            closeViewerAndAssertPanel { openedHandle.closed.get() && !downloadedFiles[0].exists() }
        }
    }

    @Test
    fun videoMailAttachmentOpensFullScreenPlayerAndReleasesPlayerAndTempFileOnBack() =
        assertMediaAttachmentPlayback(
            att("demo.mp4", "video/mp4", 2048L, "vid-1"),
            byteArrayOf(0x00, 0x00, 0x00, 0x18),
            expectVideo = true,
        ) { players ->
            waitExists(hasContentDescription("Play"))
            tag("artifact_video_controls").assertIsDisplayed()
            tag("artifact_video_play_overlay", unmerged = true).assertIsDisplayed()
            assertEquals(0, players.created.size)
        }

    @Test
    fun audioMailAttachmentOpensFullScreenPlayerAndReleasesPlayerAndTempFileOnBack() =
        assertMediaAttachmentPlayback(
            att("voice-memo.m4a", "application/octet-stream", 1536L, "aud-1"),
            byteArrayOf(0x01, 0x02, 0x03, 0x04),
            expectVideo = false,
        ) {
            waitExists(hasTestTag("artifact_audio_player"))
            tag("artifact_preview_title").assertIsDisplayed()
        }

    @Test
    fun markdownAndCsvMailAttachmentsOpenFullScreenDocumentReader() {
        withAttachmentPanel(
            att("brief.md", "application/octet-stream", 64L, "md-1"),
            att("metrics.csv", "text/csv", 24L, "csv-1"),
            configure = { fixture ->
                fixture.downloadPartHandler = { _, partId, file, _ ->
                    when (partId) {
                        "md-1" -> file.writeText("\uFEFF# Release Notes\n\nSummary paragraph.")
                        "csv-1" -> file.writeText("name,score\nokou,100")
                        else -> error("Unexpected part $partId")
                    }
                }
            },
        ) {
            val textSummary = attachmentSummary(R.string.chat_attachment_type_text, 64L)
            compose.onNode(hasText(textSummary) and inPanel).performScrollTo().assertIsDisplayed()
            openAttachment("brief.md")
            waitExists(hasText("Release Notes"))
            text("Summary paragraph.").assertIsDisplayed()
            text("# Release Notes").assertDoesNotExist()
            tag("artifact_preview_title").assertIsDisplayed()
            desc(str(UiR.string.chat_more_actions)).performClick()
            text(str(ArtifactsR.string.artifact_details)).performClick()
            waitExists(hasText(textSummary) and !inPanel)
            closeSheet()
            waitGone(hasText(textSummary) and !inPanel)
            text("Open with").assertDoesNotExist()
            assertSaveDocumentAction(
                UiR.string.chat_more_actions,
                MediaR.string.artifact_save,
                "text/markdown",
                "brief.md",
            )
            closeViewerAndAssertPanel()

            openAttachment("metrics.csv")
            waitExists(hasTestTag("artifact_csv_table"))
            listOf("name", "okou", "100").forEach { text(it).assertIsDisplayed() }
            tag("artifact_preview_title").assertIsDisplayed()
            closeViewerAndAssertPanel()
        }
    }

    @Test
    fun unpreviewableAndOverLimitMailAttachmentsStayInSettingsSheet() {
        val hugeTextSize = MAX_TEXT_BYTES + 20_000L
        withAttachmentPanel(
            att("bundle.bin", "application/octet-stream", 64L, "bin-1"),
            att("huge.txt", "text/plain", hugeTextSize, "big-txt"),
            att("archive.mp4", "video/mp4", MaxChatAttachmentBytes + 1L, "too-big"),
            configure = { fixture ->
                fixture.downloadPartHandler = { _, partId, file, _ ->
                    when (partId) {
                        "bin-1" -> file.writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                        "big-txt" -> {
                            val header = "oversized mail text header\n"
                            file.writeText(
                                header + "a".repeat((hugeTextSize - header.length).toInt()),
                            )
                        }
                        else -> error("Should not download oversized attachment $partId")
                    }
                }
            },
        ) {
            openAttachment("bundle.bin")
            waitExists(hasText("Open with"))
            text("Save").assertIsDisplayed()
            tag("artifact_image_toolbar").assertDoesNotExist()
            closeSheet()
            waitGone(hasText("Open with"))

            openAttachment("huge.txt")
            waitExists(hasTestTag("artifact_text_truncation_notice"))
            tag("artifact_image_toolbar").assertIsDisplayed()
            compose
                .onNodeWithText("oversized mail text header", substring = true)
                .assertIsDisplayed()
            closeViewerAndAssertPanel()

            openAttachment("archive.mp4")
            waitExists(hasText(str(R.string.chat_attachment_too_large)) and inAttachmentSheet)
            val videoSummary =
                attachmentSummary(MediaR.string.artifact_video, MaxChatAttachmentBytes + 1L)
            assertSheetItems(listOf(videoSummary), listOf("Save", "Open with"))
            tag("artifact_image_toolbar").assertDoesNotExist()
        }
    }

    @Test
    fun unpreviewableMailAttachmentKeepsSingleSettingsSheetAcrossDownloadSuccessAndFailure() {
        val readyStarted = AtomicReference<File?>()
        val readyGate = CompletableDeferred<Unit>()
        val failStarted = AtomicReference<File?>()
        val failGate = CompletableDeferred<Unit>()
        withAttachmentPanel(
            att("bundle.bin", "application/octet-stream", 64L, "bin-1"),
            att("broken.bin", "application/octet-stream", 64L, "bin-2"),
            configure = { fixture ->
                fixture.downloadPartHandler = { _, partId, file, _ ->
                    when (partId) {
                        "bin-1" -> {
                            readyStarted.set(file)
                            readyGate.await()
                            file.writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                        }
                        "bin-2" -> {
                            failStarted.set(file)
                            failGate.await()
                            throw ApiFailure.IncompatibleResponse()
                        }
                        else -> error("Unexpected part $partId")
                    }
                }
            },
            onFinally = {
                readyGate.complete(Unit)
                failGate.complete(Unit)
            },
        ) {
            val fileSummary = attachmentSummary(ArtifactsR.string.artifact_file, 64L)
            val panelDialog = compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()) }
            fun openLoadingSheet(name: String, started: AtomicReference<File?>): Dialog {
                openAttachment(name)
                compose.waitUntil(5_000) { started.get() != null }
                waitExists(hasTestTag("mail-part-skeleton") and inAttachmentSheet)
                assertSheetItems(listOf(name, fileSummary))
                val dialog = compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()) }
                assertNotSame(panelDialog, dialog)
                assertTrue(dialog.isShowing)
                return dialog
            }
            fun assertSameDialog(dialog: Dialog) = compose.runOnIdle {
                assertSame(dialog, ShadowDialog.getLatestDialog())
                assertTrue(dialog.isShowing)
            }

            // Loading -> Ready keeps the same SettingsSheet dialog mounted.
            val loadingDialog = openLoadingSheet("bundle.bin", readyStarted)
            assertSheetItems(emptyList(), listOf("Save", "Open with"))
            readyGate.complete(Unit)
            waitExists(hasText("Open with") and inAttachmentSheet)
            assertSheetItems(listOf("Save", fileSummary))
            tag("mail-part-skeleton").assertDoesNotExist()
            assertSameDialog(loadingDialog)

            val downloadedFile = checkNotNull(readyStarted.get())
            closeSheet()
            compose.waitUntil(5_000) { !downloadedFile.exists() }
            tag("mail-review-panel").assertIsDisplayed()

            // Loading -> Unavailable also keeps the same SettingsSheet dialog mounted.
            val failingDialog = openLoadingSheet("broken.bin", failStarted)
            failGate.complete(Unit)
            waitExists(
                hasText(str(R.string.chat_attachment_preview_unavailable)) and inAttachmentSheet,
            )
            assertSheetItems(listOf(fileSummary), listOf("Save", "Open with"))
            tag("mail-part-skeleton").assertDoesNotExist()
            assertSameDialog(failingDialog)

            closeSheet()
            waitGone(hasText(fileSummary) and inAttachmentSheet)
            tag("mail-review-panel").assertIsDisplayed()
        }
    }

    @Test
    fun inFlightPreviewableDownloadStaysInFullScreenViewerAndCancelsOnBack() {
        val startedFile = AtomicReference<File?>()
        val downloadGate = CompletableDeferred<Unit>()
        val downloadCancelled = CompletableDeferred<Unit>()
        withAttachmentPanel(
            att("notes.txt", "text/plain", 32L, "txt-1"),
            configure = { fixture ->
                fixture.downloadPartHandler = { _, _, file, _ ->
                    startedFile.set(file)
                    try {
                        downloadGate.await()
                    } finally {
                        if (!downloadGate.isCompleted) downloadCancelled.complete(Unit)
                    }
                }
            },
            onFinally = { downloadGate.complete(Unit) },
        ) {
            openAttachment("notes.txt")
            compose.waitUntil(5_000) { startedFile.get() != null }
            val tempFile = checkNotNull(startedFile.get())
            assertTrue(tempFile.exists())

            tag("artifact_image_toolbar").assertIsDisplayed()
            tag("artifact_preview_title").assertTextEquals("notes.txt")
            desc(str(MediaR.string.artifact_share_file)).assertDoesNotExist()
            text(str(MediaR.string.artifact_preview_unavailable)).assertDoesNotExist()

            closeViewerAndAssertPanel { downloadCancelled.isCompleted && !tempFile.exists() }
            tag("artifact_image_toolbar").assertDoesNotExist()
        }
    }

    @Test
    fun failedPreviewableDownloadShowsUnavailableInFullScreenViewer() {
        withAttachmentPanel(
            att("report.pdf", "application/pdf", 512L, "pdf-1"),
            configure = { fixture ->
                fixture.downloadPartHandler = { _, _, _, _ ->
                    throw ApiFailure.IncompatibleResponse()
                }
            },
        ) {
            openAttachment("report.pdf")
            waitExists(hasText(str(ArtifactsR.string.artifact_pdf_unavailable)))
            tag("artifact_image_toolbar").assertIsDisplayed()
            desc(str(MediaR.string.artifact_share_file)).assertDoesNotExist()
            text("Open with").assertDoesNotExist()
            closeViewerAndAssertPanel()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideWindowMailAttachmentOpensFullWindowWithoutExpandToggle() {
        withAttachmentPanel(
            att("wide.txt", "text/plain", 24L, "wide-1"),
            configure = { it.partText = "Wide mail attachment body" },
        ) {
            openAttachment("wide.txt")
            waitExists(hasText("Wide mail attachment body"))
            desc(str(MediaR.string.artifact_preview_expand)).assertDoesNotExist()
            desc(str(MediaR.string.artifact_preview_collapse)).assertDoesNotExist()
            closeViewerAndAssertPanel()
        }
    }

    @Test
    fun gmailMessageReplacementReloadsOpenFullScreenPreviewAndCleansOldTempFile() {
        val original =
            mailDraft()
                .copy(
                    gmailMessageId = "original-message",
                    attachments = listOf(att("notes.txt", "text/plain", 16L, "1")),
                )
        val downloadedFiles = CopyOnWriteArrayList<File>()
        withAttachmentPanel(
            draft = original,
            configure = { fixture ->
                fixture.downloadPartHandler = { _, _, file, _ ->
                    downloadedFiles += file
                    file.writeText(
                        if (downloadedFiles.size == 1) "Original content" else "Updated content",
                    )
                }
            },
        ) { fixture ->
            openAttachment("notes.txt")
            waitExists(hasText("Original content"))
            assertEquals(1, downloadedFiles.size)
            assertTrue(downloadedFiles[0].exists())

            compose.runOnIdle {
                fixture.replaceFirstDraft(original.copy(gmailMessageId = "replacement-message"))
            }
            waitExists(hasText("Updated content"))
            text("Original content").assertDoesNotExist()
            assertEquals(2, downloadedFiles.size)
            assertFalse(downloadedFiles[0].exists())
            assertTrue(downloadedFiles[1].exists())

            closeViewerAndAssertPanel { !downloadedFiles[1].exists() }
        }
    }

    @Test
    fun parameterizedJsonAttachmentContentTypePreviewsTextAndCleansStaleTempFiles() {
        val mailDir = compose.activity.cacheDir.resolve("chat-attachments/mail").apply { mkdirs() }
        val orphaned = File(mailDir, "mail-orphaned.part").apply { writeText("stale") }
        withAttachmentPanel(
            att("payload.json", "application/json; charset=utf-8", 12L, "1"),
            configure = { it.partText = """{"ok":true}""" },
        ) {
            openAttachment("payload.json")
            waitExists(hasTestTag("artifact_json_preview"))
            compose.onNodeWithText("\"ok\": true", substring = true).assertIsDisplayed()
            tag("artifact_preview_title").assertIsDisplayed()
            text("Open with").assertDoesNotExist()
            assertFalse(orphaned.exists())
            closeViewerAndAssertPanel { mailDir.listFiles().orEmpty().isEmpty() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun genericPngMailAttachmentOpensTheInlineImagePreview() {
        withAttachmentPanel(
            att("Chart.PNG", "application/octet-stream", 16L, "1"),
            configure = { it.partBytes = mailDiagramPng() },
        ) {
            openAttachment("Chart.PNG")
            val image = hasContentDescription("Chart.PNG")
            waitExists(image)
            compose.onNode(image).assertIsDisplayed()
            desc(str(MediaR.string.artifact_image_actions)).assertIsDisplayed()
            text("Open").assertDoesNotExist()
            text("Open with").assertDoesNotExist()
        }
    }
}
