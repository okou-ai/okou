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
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.ui.test.ExperimentalTestApi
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
class MailAttachmentPreviewTest : MailReviewPanelFixture() {
    private val viewerToolbarBack =
        hasContentDescription("Back") and hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
    private val inPanel = hasAnyAncestor(hasTestTag("mail-review-panel"))
    private val inAttachmentSheet = hasAnyAncestor(isDialog()) and !inPanel

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun imageMailAttachmentOpensFullScreenZoomableViewerWithImageActionsAndSingleBack() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(MailDraftAttachment("diagram.png", "image/png", 128L, "img-1")),
                )
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.partBytes = mailDiagramPng()
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("diagram.png").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription("diagram.png"), 5_000)
            compose.onNodeWithTag("artifact_image_transform").assertIsDisplayed()
            compose.onNodeWithText("Open with").assertDoesNotExist()

            val imageActions = compose.activity.getString(MediaR.string.artifact_image_actions)
            val saveImage = compose.activity.getString(MediaR.string.artifact_save_image)
            compose.onNodeWithContentDescription(imageActions).assertIsDisplayed().performClick()
            compose.onNodeWithText(saveImage).assertIsDisplayed()
            compose
                .onNodeWithText(compose.activity.getString(MediaR.string.artifact_share_image))
                .assertIsDisplayed()
            compose.onNodeWithText(saveImage).performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            assertEquals("image/png", launch.intent.type)
            assertEquals("diagram.png", launch.intent.getStringExtra(Intent.EXTRA_TITLE))

            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("artifact_image_toolbar"), 5_000)
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun pdfMailAttachmentOpensFullScreenPdfViewerWithFileActionsAndClosesDocumentOnBack() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(
                            MailDraftAttachment(
                                "Proposal.pdf",
                                "application/octet-stream",
                                4096L,
                                "pdf-1",
                            ),
                        ),
                )
        val openedHandle = FakePdfDocumentHandle()
        var openedUri: Uri? = null
        val opener = PdfDocumentOpener { _, uri, _ ->
            openedUri = uri
            openedHandle.document
        }
        val downloadedFiles = CopyOnWriteArrayList<File>()
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.downloadPartHandler = { _, _, file, _ ->
            downloadedFiles += file
            file.writeText("%PDF-mail")
        }
        attachRobolectricDisplay(compose.activity)
        try {
            content(fixture, extraProviders = listOf(LocalPdfDocumentOpener provides opener))
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("Proposal.pdf").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            assertEquals(1, downloadedFiles.size)
            assertEquals(Uri.fromFile(downloadedFiles.single()), openedUri)
            compose.onNodeWithText("Open with").assertDoesNotExist()

            val moreActions = compose.activity.getString(UiR.string.chat_more_actions)
            val saveFile = compose.activity.getString(MediaR.string.artifact_save)
            compose.onNodeWithContentDescription(moreActions).assertIsDisplayed().performClick()
            compose.onNodeWithText(saveFile).assertIsDisplayed()
            compose
                .onNodeWithText(compose.activity.getString(MediaR.string.artifact_share_file))
                .assertIsDisplayed()
            compose.onNodeWithText(saveFile).performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            assertEquals("application/pdf", launch.intent.type)
            assertEquals("Proposal.pdf", launch.intent.getStringExtra(Intent.EXTRA_TITLE))

            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntil(5_000) { openedHandle.closed.get() && !downloadedFiles[0].exists() }
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun videoMailAttachmentOpensFullScreenPlayerAndReleasesPlayerAndTempFileOnBack() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(MailDraftAttachment("demo.mp4", "video/mp4", 2048L, "vid-1")),
                )
        val downloadedFiles = CopyOnWriteArrayList<File>()
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.downloadPartHandler = { _, _, file, _ ->
            downloadedFiles += file
            file.writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18))
        }
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("demo.mp4").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 5_000)
            compose.onNodeWithTag("artifact_video_controls").assertIsDisplayed()
            compose
                .onNodeWithTag("artifact_video_play_overlay", useUnmergedTree = true)
                .assertIsDisplayed()
            compose.onNodeWithText("Open with").assertDoesNotExist()
            assertEquals(0, players.created.size)

            compose.onNodeWithContentDescription("Play").performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { players.activeCount == 1 } }
            val activePlayer = checkNotNull(compose.runOnIdle { players.current })
            assertTrue(activePlayer.video)
            assertEquals(
                Uri.fromFile(downloadedFiles.single()).toString(),
                activePlayer.currentUriString,
            )
            assertNull(activePlayer.currentCacheKey)

            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle { players.activeCount == 0 } && !downloadedFiles[0].exists()
            }
            assertTrue(activePlayer.released)
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            app.mediaPlayerFactory = null
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun audioMailAttachmentOpensFullScreenPlayerAndReleasesPlayerAndTempFileOnBack() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(
                            MailDraftAttachment(
                                "voice-memo.m4a",
                                "application/octet-stream",
                                1536L,
                                "aud-1",
                            ),
                        ),
                )
        val downloadedFiles = CopyOnWriteArrayList<File>()
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.downloadPartHandler = { _, _, file, _ ->
            downloadedFiles += file
            file.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))
        }
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("voice-memo.m4a").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 5_000)
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            compose.onNodeWithText("Open with").assertDoesNotExist()

            compose.onNodeWithContentDescription("Play").performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { players.activeCount == 1 } }
            val activePlayer = checkNotNull(compose.runOnIdle { players.current })
            assertFalse(activePlayer.video)
            assertEquals(
                Uri.fromFile(downloadedFiles.single()).toString(),
                activePlayer.currentUriString,
            )
            assertNull(activePlayer.currentCacheKey)

            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle { players.activeCount == 0 } && !downloadedFiles[0].exists()
            }
            assertTrue(activePlayer.released)
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            app.mediaPlayerFactory = null
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun markdownAndCsvMailAttachmentsOpenFullScreenDocumentReader() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(
                            MailDraftAttachment(
                                "brief.md",
                                "application/octet-stream",
                                64L,
                                "md-1",
                            ),
                            MailDraftAttachment("metrics.csv", "text/csv", 24L, "csv-1"),
                        ),
                )
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.downloadPartHandler = { _, partId, file, _ ->
            when (partId) {
                "md-1" -> file.writeText("\uFEFF# Release Notes\n\nSummary paragraph.")
                "csv-1" -> file.writeText("name,score\nokou,100")
                else -> error("Unexpected part $partId")
            }
        }
        try {
            content(fixture)
            val textSummary =
                compose.activity.getString(
                    R.string.chat_attachment_type_size,
                    compose.activity.getString(R.string.chat_attachment_type_text),
                    Formatter.formatShortFileSize(compose.activity, 64L),
                )
            val moreActions = compose.activity.getString(UiR.string.chat_more_actions)
            val saveFile = compose.activity.getString(MediaR.string.artifact_save)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNode(hasText(textSummary) and inPanel).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("brief.md").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Release Notes"), 5_000)
            compose.onNodeWithText("Summary paragraph.").assertIsDisplayed()
            compose.onNodeWithText("# Release Notes").assertDoesNotExist()
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            compose.onNode(hasText(textSummary) and !inPanel).assertIsDisplayed()
            compose.onNodeWithText("Open with").assertDoesNotExist()
            compose.onNodeWithContentDescription(moreActions).performClick()
            compose.onNodeWithText(saveFile).performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            assertEquals("text/markdown", launch.intent.type)
            assertEquals("brief.md", launch.intent.getStringExtra(Intent.EXTRA_TITLE))
            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("artifact_image_toolbar"), 5_000)

            compose.onNodeWithText("metrics.csv").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_csv_table"), 5_000)
            compose.onNodeWithText("name").assertIsDisplayed()
            compose.onNodeWithText("okou").assertIsDisplayed()
            compose.onNodeWithText("100").assertIsDisplayed()
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("artifact_image_toolbar"), 5_000)
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun unpreviewableAndOverLimitMailAttachmentsStayInSettingsSheet() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(
                            MailDraftAttachment(
                                "bundle.bin",
                                "application/octet-stream",
                                64L,
                                "bin-1",
                            ),
                            MailDraftAttachment(
                                "huge.txt",
                                "text/plain",
                                MAX_TEXT_BYTES + 16L,
                                "big-txt",
                            ),
                            MailDraftAttachment(
                                "archive.mp4",
                                "video/mp4",
                                MaxChatAttachmentBytes + 1L,
                                "too-big",
                            ),
                        ),
                )
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.downloadPartHandler = { _, partId, file, _ ->
            when (partId) {
                "bin-1" -> file.writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                "big-txt" -> file.writeText("oversized text body")
                else -> error("Should not download oversized attachment $partId")
            }
        }
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()

            compose.onNodeWithText("bundle.bin").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Open with"), 5_000)
            compose.onNodeWithText("Save").assertIsDisplayed()
            compose.onNodeWithTag("artifact_image_toolbar").assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
            compose.waitForIdle()

            compose.onNodeWithText("huge.txt").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Open with"), 5_000)
            compose.onNodeWithText("Save").assertIsDisplayed()
            compose.onNodeWithTag("artifact_image_toolbar").assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
            compose.waitForIdle()

            compose.onNodeWithText("archive.mp4").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(
                hasText(compose.activity.getString(R.string.chat_attachment_too_large)) and
                    inAttachmentSheet,
                5_000,
            )
            val videoSummary =
                compose.activity.getString(
                    R.string.chat_attachment_type_size,
                    compose.activity.getString(R.string.chat_attachment_type_video),
                    Formatter.formatShortFileSize(compose.activity, MaxChatAttachmentBytes + 1L),
                )
            compose.onNode(hasText(videoSummary) and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText("Close") and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText("Save") and inAttachmentSheet).assertDoesNotExist()
            compose.onNode(hasText("Open with") and inAttachmentSheet).assertDoesNotExist()
            compose.onNodeWithTag("artifact_image_toolbar").assertDoesNotExist()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun unpreviewableMailAttachmentKeepsSingleSettingsSheetAcrossDownloadSuccessAndFailure() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(
                            MailDraftAttachment(
                                "bundle.bin",
                                "application/octet-stream",
                                64L,
                                "bin-1",
                            ),
                            MailDraftAttachment(
                                "broken.bin",
                                "application/octet-stream",
                                64L,
                                "bin-2",
                            ),
                        ),
                )
        val readyStarted = AtomicReference<File?>()
        val readyGate = CompletableDeferred<Unit>()
        val failStarted = AtomicReference<File?>()
        val failGate = CompletableDeferred<Unit>()
        val fixture = Fixture(batchEnabled = false, draft = draft)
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
        try {
            content(fixture)
            val fileSummary =
                compose.activity.getString(
                    R.string.chat_attachment_type_size,
                    compose.activity.getString(R.string.chat_attachment_type_file),
                    Formatter.formatShortFileSize(compose.activity, 64L),
                )
            val unavailableMessage =
                compose.activity.getString(R.string.chat_attachment_preview_unavailable)

            compose.onNodeWithTag("mail-review-card").performClick()
            val panelDialog = compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()) }

            // Loading -> Ready keeps the same SettingsSheet dialog mounted.
            compose.onNodeWithText("bundle.bin").performScrollTo().performClick()
            compose.waitUntil(5_000) { readyStarted.get() != null }
            compose.waitUntilExactlyOneExists(
                hasTestTag("mail-part-skeleton") and inAttachmentSheet,
                5_000,
            )
            compose.onNode(hasText("bundle.bin") and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText(fileSummary) and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText("Close") and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText("Save") and inAttachmentSheet).assertDoesNotExist()
            compose.onNode(hasText("Open with") and inAttachmentSheet).assertDoesNotExist()
            val loadingDialog = compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()) }
            assertNotSame(panelDialog, loadingDialog)
            assertTrue(loadingDialog.isShowing)

            readyGate.complete(Unit)
            compose.waitUntilExactlyOneExists(hasText("Open with") and inAttachmentSheet, 5_000)
            compose.onNode(hasText("Save") and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText("Close") and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText(fileSummary) and inAttachmentSheet).assertIsDisplayed()
            compose.onNodeWithTag("mail-part-skeleton").assertDoesNotExist()
            compose.runOnIdle {
                assertSame(loadingDialog, ShadowDialog.getLatestDialog())
                assertTrue(loadingDialog.isShowing)
            }

            val downloadedFile = checkNotNull(readyStarted.get())
            compose.onNode(hasText("Close") and inAttachmentSheet).performClick()
            compose.waitUntil(5_000) { !downloadedFile.exists() }
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()

            // Loading -> Unavailable also keeps the same SettingsSheet dialog mounted.
            compose.onNodeWithText("broken.bin").performScrollTo().performClick()
            compose.waitUntil(5_000) { failStarted.get() != null }
            compose.waitUntilExactlyOneExists(
                hasTestTag("mail-part-skeleton") and inAttachmentSheet,
                5_000,
            )
            compose.onNode(hasText("broken.bin") and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText(fileSummary) and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText("Close") and inAttachmentSheet).assertIsDisplayed()
            val failingDialog = compose.runOnIdle { checkNotNull(ShadowDialog.getLatestDialog()) }
            assertNotSame(panelDialog, failingDialog)
            assertTrue(failingDialog.isShowing)

            failGate.complete(Unit)
            compose.waitUntilExactlyOneExists(
                hasText(unavailableMessage) and inAttachmentSheet,
                5_000,
            )
            compose.onNode(hasText(fileSummary) and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText("Close") and inAttachmentSheet).assertIsDisplayed()
            compose.onNode(hasText("Save") and inAttachmentSheet).assertDoesNotExist()
            compose.onNode(hasText("Open with") and inAttachmentSheet).assertDoesNotExist()
            compose.onNodeWithTag("mail-part-skeleton").assertDoesNotExist()
            compose.runOnIdle {
                assertSame(failingDialog, ShadowDialog.getLatestDialog())
                assertTrue(failingDialog.isShowing)
            }

            compose.onNode(hasText("Close") and inAttachmentSheet).performClick()
            compose.waitUntilDoesNotExist(hasText("Close") and inAttachmentSheet, 5_000)
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            readyGate.complete(Unit)
            failGate.complete(Unit)
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun inFlightPreviewableDownloadStaysInFullScreenViewerAndCancelsOnBack() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(MailDraftAttachment("notes.txt", "text/plain", 32L, "txt-1")),
                )
        val startedFile = AtomicReference<File?>()
        val downloadGate = CompletableDeferred<Unit>()
        val downloadCancelled = CompletableDeferred<Unit>()
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.downloadPartHandler = { _, _, file, _ ->
            startedFile.set(file)
            try {
                downloadGate.await()
            } finally {
                if (!downloadGate.isCompleted) downloadCancelled.complete(Unit)
            }
        }
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("notes.txt").performScrollTo().performClick()
            compose.waitUntil(5_000) { startedFile.get() != null }
            val tempFile = checkNotNull(startedFile.get())
            assertTrue(tempFile.exists())

            compose.onNodeWithTag("artifact_image_toolbar").assertIsDisplayed()
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertTextEquals(compose.activity.getString(R.string.chat_attachments))
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(UiR.string.chat_more_actions),
                )
                .assertDoesNotExist()
            compose
                .onNodeWithText(
                    compose.activity.getString(MediaR.string.artifact_preview_unavailable),
                )
                .assertDoesNotExist()
            compose.onNodeWithText("Close").assertDoesNotExist()

            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntil(5_000) { downloadCancelled.isCompleted && !tempFile.exists() }
            compose.onNodeWithTag("artifact_image_toolbar").assertDoesNotExist()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            downloadGate.complete(Unit)
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun failedPreviewableDownloadShowsUnavailableInFullScreenViewer() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(MailDraftAttachment("report.pdf", "application/pdf", 512L, "pdf-1")),
                )
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.downloadPartHandler = { _, _, _, _ -> throw ApiFailure.IncompatibleResponse() }
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("report.pdf").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(
                hasText(compose.activity.getString(ArtifactsR.string.artifact_pdf_unavailable)),
                5_000,
            )
            compose.onNodeWithTag("artifact_image_toolbar").assertIsDisplayed()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(UiR.string.chat_more_actions),
                )
                .assertDoesNotExist()
            compose.onNodeWithText("Open with").assertDoesNotExist()

            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("artifact_image_toolbar"), 5_000)
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideWindowMailAttachmentOpensFullWindowWithoutExpandToggle() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(MailDraftAttachment("wide.txt", "text/plain", 24L, "wide-1")),
                )
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.partText = "Wide mail attachment body"
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("wide.txt").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Wide mail attachment body"), 5_000)
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(MediaR.string.artifact_preview_expand),
                )
                .assertDoesNotExist()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(MediaR.string.artifact_preview_collapse),
                )
                .assertDoesNotExist()

            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("artifact_image_toolbar"), 5_000)
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun gmailMessageReplacementReloadsOpenFullScreenPreviewAndCleansOldTempFile() {
        val original =
            mailDraft()
                .copy(
                    gmailMessageId = "original-message",
                    attachments = listOf(MailDraftAttachment("notes.txt", "text/plain", 16L, "1")),
                )
        val downloadedFiles = CopyOnWriteArrayList<File>()
        val fixture = Fixture(batchEnabled = false, draft = original)
        fixture.downloadPartHandler = { _, _, file, _ ->
            downloadedFiles += file
            file.writeText(if (downloadedFiles.size == 1) "Original content" else "Updated content")
        }
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("notes.txt").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Original content"), 5_000)
            assertEquals(1, downloadedFiles.size)
            assertTrue(downloadedFiles[0].exists())

            compose.runOnIdle {
                fixture.replaceFirstDraft(original.copy(gmailMessageId = "replacement-message"))
            }
            compose.waitUntilExactlyOneExists(hasText("Updated content"), 5_000)
            compose.onNodeWithText("Original content").assertDoesNotExist()
            assertEquals(2, downloadedFiles.size)
            assertFalse(downloadedFiles[0].exists())
            assertTrue(downloadedFiles[1].exists())

            compose.onNode(viewerToolbarBack).performClick()
            compose.waitUntil(5_000) { !downloadedFiles[1].exists() }
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }
}
