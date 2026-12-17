package ai.okou.android.chat

import ai.okou.android.ComposerApiFixture
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalWideDetailExpandHost
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.WideDetailExpandHost
import ai.okou.android.artifacts.FakePdfDocumentHandle
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.LocalPdfDocumentOpener
import ai.okou.android.artifacts.LocalPdfPasswordUnlockSupported
import ai.okou.android.artifacts.MAX_TEXT_BYTES
import ai.okou.android.artifacts.PdfDocumentOpener
import ai.okou.android.artifacts.attachRobolectricDisplay
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.pdf.PdfPasswordException
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class LocalFileViewerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun localFilePreviewKindClassifiesSupportedTypesAndExcludesOverLimitOrUnpreviewableFiles() {
        assertEquals(
            LocalFilePreviewKind.Image,
            localFilePreviewKind("image/png", "photo.png", 1024L),
        )
        assertEquals(
            LocalFilePreviewKind.Image,
            localFilePreviewKind("application/octet-stream", "photo.webp", 1024L),
        )
        assertEquals(
            LocalFilePreviewKind.Pdf,
            localFilePreviewKind("application/pdf", "deck.pdf", 4096L),
        )
        assertEquals(
            LocalFilePreviewKind.Pdf,
            localFilePreviewKind("application/octet-stream", "deck.pdf", 4096L),
        )
        assertEquals(
            LocalFilePreviewKind.Video,
            localFilePreviewKind("video/mp4", "clip.mp4", 4096L),
        )
        assertEquals(
            LocalFilePreviewKind.Video,
            localFilePreviewKind("application/octet-stream", "clip.webm", 4096L),
        )
        assertEquals(
            LocalFilePreviewKind.Audio,
            localFilePreviewKind("audio/mpeg", "voice.mp3", 4096L),
        )
        assertEquals(
            LocalFilePreviewKind.Audio,
            localFilePreviewKind("application/octet-stream", "voice.m4a", 4096L),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("text/plain; charset=utf-8", "notes.txt", MAX_TEXT_BYTES),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("text/markdown", "README.md", 128L),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("application/octet-stream", "README.md", 128L),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("", "README.md", 128L),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("application/json", "payload.json", 128L),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("text/csv", "table.csv", 128L),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("text/comma-separated-values", "table.csv", 128L),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("text/tab-separated-values", "table.tsv", 128L),
        )
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind("application/octet-stream", "trace.log", 128L),
        )

        // Over-limit text documents and unpreviewable ephemeral files stay in SettingsSheet.
        assertNull(localFilePreviewKind("text/plain", "huge.txt", MAX_TEXT_BYTES + 1L))
        assertNull(localFilePreviewKind("text/markdown", "huge.md", MAX_TEXT_BYTES + 1L))
        assertNull(localFilePreviewKind("application/zip", "archive.zip", 128L))
        assertNull(localFilePreviewKind("text/html", "index.html", 128L))
        assertNull(localFilePreviewKind("application/octet-stream", "blob.bin", 128L))
        assertNull(
            localFilePreviewKind(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "report.docx",
                128L,
            ),
        )
    }

    @Test
    fun stagedDraftVideoOpensFullScreenPlayerAndReleasesPlayerWhenRemoved() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val videoAttachment =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000001",
                filename = "demo.mp4",
                contentType = "video/mp4",
                size = 2048L,
                staged = true,
            )
        val attachmentsState = mutableStateOf(listOf(videoAttachment))
        try {
            var videoFile: File? = null
            withDraftHost(
                attachmentsState,
                prepareFiles = { model ->
                    videoFile =
                        model.attachmentFile(videoAttachment.key).apply {
                            parentFile!!.mkdirs()
                            writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18))
                        }
                },
            ) { _, _ ->
                compose.onNodeWithContentDescription("demo.mp4").performClick()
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
                    Uri.fromFile(checkNotNull(videoFile)).toString(),
                    activePlayer.currentUriString,
                )
                assertNull(activePlayer.currentCacheKey)

                // Removing the staged attachment releases ExoPlayer and shows unavailable.
                compose.runOnIdle { attachmentsState.value = emptyList() }
                compose.waitUntilExactlyOneExists(
                    hasText(compose.activity.getString(R.string.inline_video_unavailable)),
                    5_000,
                )
                compose.waitUntil(5_000) { compose.runOnIdle { players.activeCount == 0 } }
                assertTrue(activePlayer.released)
            }
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    @Test
    fun stagedDraftAudioOpensFullScreenPlayerHandlesFailureAndReleasesOnRemoval() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val audioAttachment =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000002",
                filename = "voice-memo.m4a",
                contentType = "application/octet-stream",
                size = 1536L,
                staged = true,
            )
        val attachmentsState = mutableStateOf(listOf(audioAttachment))
        try {
            var audioFile: File? = null
            withDraftHost(
                attachmentsState,
                prepareFiles = { model ->
                    audioFile =
                        model.attachmentFile(audioAttachment.key).apply {
                            parentFile!!.mkdirs()
                            writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))
                        }
                },
            ) { _, _ ->
                compose.onNodeWithContentDescription("voice-memo.m4a").performClick()
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 5_000)
                compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
                compose.onNodeWithText("Audio", substring = true).assertIsDisplayed()
                compose.onNodeWithText("Open with").assertDoesNotExist()

                compose.onNodeWithContentDescription("Play").performClick()
                compose.waitUntil(5_000) { compose.runOnIdle { players.activeCount == 1 } }
                val activePlayer = checkNotNull(compose.runOnIdle { players.current })
                assertFalse(activePlayer.video)
                assertEquals(
                    Uri.fromFile(checkNotNull(audioFile)).toString(),
                    activePlayer.currentUriString,
                )
                assertNull(activePlayer.currentCacheKey)

                // Playback failure renders unavailable state in place.
                compose.runOnIdle { activePlayer.emitGenericError() }
                compose.waitUntilExactlyOneExists(
                    hasText(compose.activity.getString(R.string.artifact_preview_unavailable)),
                    5_000,
                )
                compose.waitUntil(5_000) { compose.runOnIdle { players.activeCount == 0 } }
                assertTrue(activePlayer.released)

                // Removing the staged audio hides export actions and keeps unavailable state.
                compose.runOnIdle { attachmentsState.value = emptyList() }
                compose.waitForIdle()
                compose
                    .onNodeWithContentDescription(
                        compose.activity.getString(R.string.artifact_more_actions),
                    )
                    .assertDoesNotExist()
            }
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    @Test
    fun stagedDraftMarkdownJsonAndCsvOpenFullScreenReaderAndShowUnavailableOnRemoval() {
        val mdAttachment =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000003",
                filename = "brief.md",
                contentType = "application/octet-stream",
                size = 64L,
                staged = true,
            )
        val jsonAttachment =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000004",
                filename = "config.json",
                contentType = "application/json",
                size = 32L,
                staged = true,
            )
        val csvAttachment =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000005",
                filename = "metrics.csv",
                contentType = "text/comma-separated-values",
                size = 24L,
                staged = true,
            )
        val attachmentsState = mutableStateOf(listOf(mdAttachment, jsonAttachment, csvAttachment))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                model.attachmentFile(mdAttachment.key).apply {
                    parentFile!!.mkdirs()
                    val codeLines = (1..16).joinToString("\n") { "val line$it = $it" }
                    writeText(
                        "\uFEFF# Release Notes\n\nBody paragraph text.\n\n" +
                            "![](diagram.png)\n\n```kotlin\n$codeLines\n```",
                    )
                }
                model.attachmentFile(jsonAttachment.key).apply {
                    parentFile!!.mkdirs()
                    writeText("""{"status":"ok"}""")
                }
                model.attachmentFile(csvAttachment.key).apply {
                    parentFile!!.mkdirs()
                    writeText("name,score\nokou,100")
                }
            },
        ) { model, _ ->

            // Markdown renders parsed heading without raw '#' syntax.
            compose.onNodeWithContentDescription("brief.md").performClick()
            compose.waitUntilExactlyOneExists(hasText("Release Notes"), 5_000)
            compose.onNodeWithText("Body paragraph text.").assertIsDisplayed()
            compose.onNodeWithText("# Release Notes").assertDoesNotExist()
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertTextEquals(compose.activity.getString(R.string.chat_attachments))
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            compose.onNodeWithText("Open with").assertDoesNotExist()
            compose.onNodeWithText("val line16 = 16", substring = true).assertExists()
            compose.onNodeWithText("\uFFFC", substring = true).assertDoesNotExist()
            compose.onNodeWithText("diagram.png", substring = true).assertExists()

            // Overflow exposes Save file and Share file.
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.artifact_more_actions),
                )
                .performClick()
            compose
                .onNodeWithText(compose.activity.getString(R.string.artifact_save))
                .assertIsDisplayed()
            compose
                .onNodeWithText(compose.activity.getString(R.string.artifact_share_file))
                .assertIsDisplayed()
            compose.runOnIdle { model.showDraftPreview(null) }
            compose.waitForIdle()

            // JSON opens formatted reader card with Copy code and dismisses via toolbar Back.
            compose.onNodeWithContentDescription("config.json").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_json_preview"), 5_000)
            compose.onNodeWithText("JSON").assertIsDisplayed()
            compose.onNodeWithText("\"status\": \"ok\"", substring = true).assertIsDisplayed()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.conversation_code_copy),
                )
                .performClick()
            val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString() ==
                        "{\n  \"status\": \"ok\"\n}"
                }
            }
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitForIdle()

            // CSV opens structured table reader with Copy table and flips to unavailable when
            // removed.
            compose
                .onNodeWithTag("chat-draft-attachments")
                .performScrollToNode(hasContentDescription("metrics.csv"))
            compose.onNodeWithContentDescription("metrics.csv").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_csv_table"), 5_000)
            compose.onNodeWithText("CSV").assertIsDisplayed()
            compose.onNodeWithText("name").assertIsDisplayed()
            compose.onNodeWithText("score").assertIsDisplayed()
            compose.onNodeWithText("okou").assertIsDisplayed()
            compose.onNodeWithText("100").assertIsDisplayed()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.conversation_table_copy),
                )
                .performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString() ==
                        "name\tscore\nokou\t100"
                }
            }
            compose.runOnIdle { attachmentsState.value = listOf(mdAttachment, jsonAttachment) }
            compose.waitUntilExactlyOneExists(
                hasText(compose.activity.getString(R.string.artifact_preview_unavailable)),
                5_000,
            )
        }
    }

    @Test
    fun stagedDraftTsvRendersTableAndMalformedStructuredFilesFallBackToRawText() {
        val tsvAttachment =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000081",
                filename = "scores.tsv",
                contentType = "text/plain",
                size = 24L,
                staged = true,
            )
        val badJson =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000082",
                filename = "broken.json",
                contentType = "application/json",
                size = 20L,
                staged = true,
            )
        val raggedCsv =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000083",
                filename = "ragged.csv",
                contentType = "text/csv",
                size = 20L,
                staged = true,
            )
        val attachmentsState = mutableStateOf(listOf(tsvAttachment, badJson, raggedCsv))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                model.attachmentFile(tsvAttachment.key).apply {
                    parentFile!!.mkdirs()
                    writeText("user\tpoints\nalice\t42")
                }
                model.attachmentFile(badJson.key).apply {
                    parentFile!!.mkdirs()
                    writeText("""{"broken":}""")
                }
                model.attachmentFile(raggedCsv.key).apply {
                    parentFile!!.mkdirs()
                    writeText("a,b\n1,2,3")
                }
            },
        ) { model, _ ->
            compose.onNodeWithContentDescription("scores.tsv").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_csv_table"), 5_000)
            compose.onNodeWithText("TSV").assertIsDisplayed()
            compose.onNodeWithText("alice").assertIsDisplayed()
            compose.onNodeWithText("42").assertIsDisplayed()
            compose.runOnIdle { model.showDraftPreview(null) }
            compose.waitForIdle()

            compose.onNodeWithContentDescription("broken.json").performClick()
            compose.waitUntilExactlyOneExists(hasText("""{"broken":}"""), 5_000)
            compose.onNodeWithTag("artifact_json_preview").assertDoesNotExist()
            compose.runOnIdle { model.showDraftPreview(null) }
            compose.waitForIdle()

            compose
                .onNodeWithTag("chat-draft-attachments")
                .performScrollToNode(hasContentDescription("ragged.csv"))
            compose.onNodeWithContentDescription("ragged.csv").performClick()
            compose.waitUntilExactlyOneExists(hasText("a,b\n1,2,3"), 5_000)
            compose.onNodeWithTag("artifact_csv_table").assertDoesNotExist()
        }
    }

    @Test
    fun oversizedTextAndUnpreviewableBinaryStayInSettingsSheet() {
        val hugeText =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000006",
                filename = "huge.log",
                contentType = "text/plain",
                size = MAX_TEXT_BYTES + 16L,
                staged = true,
            )
        val zipFile =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000007",
                filename = "bundle.zip",
                contentType = "application/zip",
                size = 64L,
                staged = true,
            )
        val attachmentsState = mutableStateOf(listOf(hugeText, zipFile))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                model.attachmentFile(hugeText.key).apply {
                    parentFile!!.mkdirs()
                    writeBytes(ByteArray((MAX_TEXT_BYTES + 16L).toInt()) { 'a'.code.toByte() })
                }
                model.attachmentFile(zipFile.key).apply {
                    parentFile!!.mkdirs()
                    writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
                }
            },
        ) { _, _ ->
            compose.onNodeWithContentDescription("huge.log").performClick()
            compose.waitUntilExactlyOneExists(hasText("Open with"), 5_000)
            compose.onNodeWithText("Save").assertIsDisplayed()
            compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
            compose.waitForIdle()

            compose.onNodeWithContentDescription("bundle.zip").performClick()
            compose.waitUntilExactlyOneExists(hasText("Open with"), 5_000)
            compose.onNodeWithText("Save").assertIsDisplayed()
            compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
        }
    }

    @Test
    fun restoredServerOnlyVideoAudioAndTextRouteToUploadedPreview() {
        val videoRef = ChatAttachmentReference("file-vid", "remote.mp4", "video/mp4", 1024L)
        val audioRef = ChatAttachmentReference("file-aud", "remote.mp3", "audio/mpeg", 512L)
        val textRef = ChatAttachmentReference("file-txt", "remote.txt", "text/plain", 128L)
        val attachmentsState =
            mutableStateOf(
                listOf(
                    videoRef.restoredAttachment(),
                    audioRef.restoredAttachment(),
                    textRef.restoredAttachment(),
                ),
            )
        withDraftHost(attachmentsState) { model, openedUploaded ->
            compose.onNodeWithContentDescription("remote.mp4").performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { openedUploaded.size == 1 } }
            compose.onNodeWithContentDescription("remote.mp3").performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { openedUploaded.size == 2 } }
            compose
                .onNodeWithTag("chat-draft-attachments")
                .performScrollToNode(hasContentDescription("remote.txt"))
            compose.onNodeWithContentDescription("remote.txt").performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { openedUploaded.size == 3 } }
            assertEquals(listOf(videoRef, audioRef, textRef), openedUploaded)
            assertNull(model.draftPreviewVisit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideLocalDocumentViewerSupportsExpandAndCollapseControls() {
        val textAttachment =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000008",
                filename = "wide-note.txt",
                contentType = "text/plain",
                size = 20L,
                staged = true,
            )
        val attachmentsState = mutableStateOf(listOf(textAttachment))
        val expandHost = WideDetailExpandHost()
        withDraftHost(
            attachmentsState,
            wide = true,
            expandHost = expandHost,
            prepareFiles = { model ->
                model.attachmentFile(textAttachment.key).apply {
                    parentFile!!.mkdirs()
                    writeText("Wide pane note body")
                }
            },
        ) { model, _ ->
            compose.onNodeWithContentDescription("wide-note.txt").performClick()
            compose.waitUntilExactlyOneExists(hasText("Wide pane note body"), 5_000)
            assertFalse(expandHost.expanded)

            val expandLabel = compose.activity.getString(R.string.artifact_preview_expand)
            val collapseLabel = compose.activity.getString(R.string.artifact_preview_collapse)
            compose.onNodeWithContentDescription(expandLabel).assertIsDisplayed().performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription(collapseLabel), 5_000)
            assertTrue(expandHost.expanded)
            compose.onNodeWithContentDescription(collapseLabel).performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription(expandLabel), 5_000)
            assertFalse(expandHost.expanded)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitForIdle()
            assertNull(model.draftPreviewVisit)
        }
    }

    @Test
    fun reusableLocalFileViewerSupportsDirectSingleImageAndOverLimitDocumentGuard() {
        val imageFile =
            File(temporary.root, "preview.png").apply {
                val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
                outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        val oversizedFile =
            File(temporary.root, "overflow.txt").apply {
                writeBytes(ByteArray((MAX_TEXT_BYTES + 8L).toInt()) { 'x'.code.toByte() })
            }
        val mode = mutableStateOf(LocalFilePreviewKind.Image)
        var backCalls = 0
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    if (mode.value == LocalFilePreviewKind.Image) {
                        LocalFileViewer(
                            item =
                                LocalFilePreviewItem(
                                    accessKey = "img-1",
                                    kind = LocalFilePreviewKind.Image,
                                    filename = "preview.png",
                                    contentType = "image/png",
                                    size = imageFile.length(),
                                    file = LocalFileState.Ready(imageFile),
                                ),
                            wide = false,
                            onBack = { backCalls++ },
                        )
                    } else {
                        LocalFileViewer(
                            item =
                                LocalFilePreviewItem(
                                    accessKey = "doc-overflow",
                                    kind = LocalFilePreviewKind.Document,
                                    filename = "overflow.txt",
                                    contentType = "text/plain",
                                    size = oversizedFile.length(),
                                    file = LocalFileState.Ready(oversizedFile),
                                ),
                            wide = false,
                            onBack = { backCalls++ },
                        )
                    }
                }
            }
        }

        // Image mode uses image-specific overflow actions (Slice 3 MailPartPreview readiness).
        val imageActionsLabel = compose.activity.getString(R.string.artifact_image_actions)
        compose.waitUntilExactlyOneExists(hasContentDescription(imageActionsLabel), 5_000)
        compose.onNodeWithContentDescription(imageActionsLabel).performClick()
        compose
            .onNodeWithText(compose.activity.getString(R.string.artifact_save_image))
            .assertIsDisplayed()
        compose
            .onNodeWithText(compose.activity.getString(R.string.artifact_share_image))
            .assertIsDisplayed()

        // Direct Document invocation enforces MAX_TEXT_BYTES defense-in-depth.
        compose.runOnIdle { mode.value = LocalFilePreviewKind.Document }
        compose.waitUntilExactlyOneExists(
            hasText(compose.activity.getString(R.string.artifact_preview_unsupported)),
            5_000,
        )
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backCalls)
    }

    @Test
    fun localFileViewerLoadingStateTransitionsCleanlyToReadyAndUnavailable() {
        val pdfFile = File(temporary.root, "deck.pdf").apply { writeText("%PDF-1.7") }
        val videoFile =
            File(temporary.root, "clip.mp4").apply { writeBytes(byteArrayOf(0, 0, 0, 24)) }
        val missingVideoFile = File(temporary.root, "missing.mp4")
        val audioFile = File(temporary.root, "clip.m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val docFile = File(temporary.root, "notes.txt").apply { writeText("Loaded local text") }
        val pdfHandle = FakePdfDocumentHandle()
        val opener = PdfDocumentOpener { _, _, _ -> pdfHandle.document }
        val kindState = mutableStateOf(LocalFilePreviewKind.Pdf)
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Loading)
        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalPdfDocumentOpener provides opener,
            ) {
                OkouTheme {
                    val kind = kindState.value
                    val (filename, contentType) =
                        when (kind) {
                            LocalFilePreviewKind.Pdf -> "deck.pdf" to "application/pdf"
                            LocalFilePreviewKind.Video -> "clip.mp4" to "video/mp4"
                            LocalFilePreviewKind.Audio -> "clip.m4a" to "audio/mp4"
                            else -> "notes.txt" to "text/plain"
                        }
                    LocalFileViewer(
                        item =
                            LocalFilePreviewItem(
                                accessKey = "load-${kind.name}",
                                kind = kind,
                                filename = filename,
                                contentType = contentType,
                                size = 64L,
                                file = fileState.value,
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        val moreActions = compose.activity.getString(R.string.artifact_more_actions)
        val pdfUnavailable = compose.activity.getString(R.string.artifact_pdf_unavailable)
        val videoUnavailable = compose.activity.getString(R.string.inline_video_unavailable)
        val previewUnavailable = compose.activity.getString(R.string.artifact_preview_unavailable)

        // PDF: loading suppresses unavailable error and hides export actions, then renders ready.
        compose.waitForIdle()
        compose.onNodeWithText(pdfUnavailable).assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(pdfFile) }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
        compose.onNodeWithContentDescription(moreActions).assertIsDisplayed()

        // Video: loading suppresses unavailable error, ready enables Play, missing flips off-main.
        compose.runOnIdle {
            kindState.value = LocalFilePreviewKind.Video
            fileState.value = LocalFileState.Loading
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_video_controls"), 5_000)
        compose.onNodeWithText(videoUnavailable).assertDoesNotExist()
        compose.onNodeWithContentDescription("Play").assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(videoFile) }
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 5_000)
        compose.onNodeWithContentDescription(moreActions).assertIsDisplayed()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(missingVideoFile) }
        compose.waitUntilExactlyOneExists(hasText(videoUnavailable), 5_000)
        compose.onNodeWithContentDescription("Play").assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()

        // Audio: loading keeps header without unavailable error, then renders ready.
        compose.runOnIdle {
            kindState.value = LocalFilePreviewKind.Audio
            fileState.value = LocalFileState.Loading
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_preview_title"), 5_000)
        compose.onNodeWithText(previewUnavailable).assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(audioFile) }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 5_000)
        compose.onNodeWithContentDescription(moreActions).assertIsDisplayed()

        // Document: loading -> ready -> failed transitions cleanly.
        compose.runOnIdle {
            kindState.value = LocalFilePreviewKind.Document
            fileState.value = LocalFileState.Loading
        }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_preview_title"), 5_000)
        compose.onNodeWithText(previewUnavailable).assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(docFile) }
        compose.waitUntilExactlyOneExists(hasText("Loaded local text"), 5_000)
        compose.runOnIdle { fileState.value = LocalFileState.Unavailable }
        compose.waitUntilExactlyOneExists(hasText(previewUnavailable), 5_000)
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
    }

    @Test
    fun stagedDraftOctetStreamImageJoinsGalleryAndExportsWithNormalizedMimeAndSanitizedName() {
        val octetImage =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000009",
                filename = "nested/shot.png",
                contentType = "application/octet-stream",
                size = 64L,
                staged = true,
            )
        val secondImage =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000010",
                filename = "second.png",
                contentType = "image/png",
                size = 64L,
                staged = true,
            )
        val attachmentsState = mutableStateOf(listOf(octetImage, secondImage))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                listOf(octetImage, secondImage).forEach { item ->
                    writeTestPng(model.attachmentFile(item.key))
                }
            },
        ) { _, _ ->
            compose.onNodeWithContentDescription("nested/shot.png").performClick()
            compose.waitUntilExactlyOneExists(
                hasTestTag("artifact_image_transform") and hasContentDescription("nested/shot.png"),
                5_000,
            )
            compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Unsent images")
            compose.onNodeWithTag("image_viewer_pager").assertExists()

            val imageActions = compose.activity.getString(R.string.artifact_image_actions)
            val saveImage = compose.activity.getString(R.string.artifact_save_image)
            compose.onNodeWithContentDescription(imageActions).performClick()
            compose.onNodeWithText(saveImage).performClick()

            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            assertEquals("image/png", launch.intent.type)
            assertEquals("shot.png", launch.intent.getStringExtra(Intent.EXTRA_TITLE))
        }
    }

    @Test
    fun removingDraftImageFromOpenGalleryMarksOnlyRemovedPageUnavailable() {
        val first =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000011",
                filename = "first.png",
                contentType = "image/png",
                size = 64L,
                staged = true,
            )
        val second =
            DraftChatAttachment(
                key = "20000000-1000-4000-8000-000000000012",
                filename = "second.png",
                contentType = "image/png",
                size = 64L,
                staged = true,
            )
        val attachmentsState = mutableStateOf(listOf(first, second))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                listOf(first, second).forEach { item ->
                    writeTestPng(model.attachmentFile(item.key))
                }
            },
        ) { _, _ ->
            compose.onNodeWithContentDescription("first.png").performClick()
            compose.waitUntilExactlyOneExists(
                hasTestTag("artifact_image_transform") and hasContentDescription("first.png"),
                5_000,
            )
            val imageActions = compose.activity.getString(R.string.artifact_image_actions)
            val unavailableLabel = compose.activity.getString(R.string.artifact_image_unavailable)
            val nextPageLabel = compose.activity.getString(R.string.artifact_image_next_page)
            compose.onNodeWithContentDescription(imageActions).assertIsDisplayed()

            compose.runOnIdle { attachmentsState.value = listOf(second) }
            compose.waitUntilExactlyOneExists(hasText(unavailableLabel), 5_000)
            compose.onNodeWithContentDescription(imageActions).assertDoesNotExist()

            val customActions =
                compose
                    .onNodeWithContentDescription(unavailableLabel)
                    .fetchSemanticsNode()
                    .config[SemanticsActions.CustomActions]
            compose.runOnIdle {
                assertTrue(customActions.single { it.label == nextPageLabel }.action())
            }
            compose.waitUntilExactlyOneExists(
                hasTestTag("artifact_image_transform") and hasContentDescription("second.png"),
                5_000,
            )
            compose.onNodeWithContentDescription(imageActions).assertIsDisplayed()
        }
    }

    @Test
    fun localFileViewerReportsShareDeniedAndShareFailedViaSnackbarInsteadOfSaveBanner() {
        val docFile = File(temporary.root, "share-notes.txt").apply { writeText("Share body") }
        val remainingAllowed = AtomicInteger(1)
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    LocalFileViewer(
                        item =
                            LocalFilePreviewItem(
                                accessKey = "share-doc",
                                kind = LocalFilePreviewKind.Document,
                                filename = "share-notes.txt",
                                contentType = "text/plain",
                                size = docFile.length(),
                                file = LocalFileState.Ready(docFile),
                            ),
                        wide = false,
                        onBack = {},
                        canAccess = { remainingAllowed.getAndDecrement() > 0 },
                    )
                }
            }
        }

        val moreActions = compose.activity.getString(R.string.artifact_more_actions)
        val shareFile = compose.activity.getString(R.string.artifact_share_file)
        val shareDenied = compose.activity.getString(R.string.artifact_share_denied)
        val shareFailed = compose.activity.getString(R.string.artifact_share_failed)
        val saveDenied = compose.activity.getString(R.string.artifact_save_denied)
        val saveFailed = compose.activity.getString(R.string.artifact_save_failed)

        compose.waitUntilExactlyOneExists(hasText("Share body"), 5_000)

        // Revoking access after the tap reports share-specific denial via snackbar.
        compose.onNodeWithContentDescription(moreActions).performClick()
        compose.onNodeWithText(shareFile).performClick()
        compose.waitUntilExactlyOneExists(hasText(shareDenied), 5_000)
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
        compose.onNodeWithText(saveDenied).assertDoesNotExist()
        compose.onNodeWithText(saveFailed).assertDoesNotExist()

        // Removing the backing file before copy reports share-specific failure via snackbar.
        remainingAllowed.set(10)
        assertTrue(docFile.delete())
        compose.onNodeWithContentDescription(moreActions).performClick()
        compose.onNodeWithText(shareFile).performClick()
        compose.waitUntilExactlyOneExists(hasText(shareFailed), 5_000)
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
        compose.onNodeWithText(shareDenied).assertDoesNotExist()
        compose.onNodeWithText(saveDenied).assertDoesNotExist()
        compose.onNodeWithText(saveFailed).assertDoesNotExist()
    }

    @Test
    fun localFileViewerDoesNotReplayShareFailureAfterPagingAwayAndBack() {
        val firstFile = File(temporary.root, "first-share.png").also(::writeTestPng)
        val secondFile = File(temporary.root, "second-share.png").also(::writeTestPng)
        val remainingAllowed = AtomicInteger(1)
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = "first-image",
                                    kind = LocalFilePreviewKind.Image,
                                    filename = "first-share.png",
                                    contentType = "image/png",
                                    size = firstFile.length(),
                                    file = LocalFileState.Ready(firstFile),
                                ),
                                LocalFilePreviewItem(
                                    accessKey = "second-image",
                                    kind = LocalFilePreviewKind.Image,
                                    filename = "second-share.png",
                                    contentType = "image/png",
                                    size = secondFile.length(),
                                    file = LocalFileState.Ready(secondFile),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                        canAccess = { remainingAllowed.getAndDecrement() > 0 },
                    )
                }
            }
        }

        val imageActions = compose.activity.getString(R.string.artifact_image_actions)
        val shareImage = compose.activity.getString(R.string.artifact_share_image)
        val shareDenied = compose.activity.getString(R.string.artifact_share_denied)
        val nextPageLabel = compose.activity.getString(R.string.artifact_image_next_page)
        val previousPageLabel = compose.activity.getString(R.string.artifact_image_previous_page)
        val first =
            hasTestTag("artifact_image_transform") and hasContentDescription("first-share.png")
        val second =
            hasTestTag("artifact_image_transform") and hasContentDescription("second-share.png")

        compose.waitUntilExactlyOneExists(first, 5_000)
        compose.onNodeWithContentDescription(imageActions).performClick()
        compose.onNodeWithText(shareImage).performClick()
        compose.waitUntilExactlyOneExists(hasText(shareDenied), 5_000)

        val nextPageActions =
            compose.onNode(first).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle {
            assertTrue(nextPageActions.single { it.label == nextPageLabel }.action())
        }
        compose.waitUntilExactlyOneExists(second, 5_000)
        compose.onNodeWithText(shareDenied).assertDoesNotExist()

        val previousPageActions =
            compose.onNode(second).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle {
            assertTrue(previousPageActions.single { it.label == previousPageLabel }.action())
        }
        compose.waitUntilExactlyOneExists(first, 5_000)
        compose.waitForIdle()
        compose.onNodeWithText(shareDenied).assertDoesNotExist()
    }

    @Test
    fun localFileViewerSaveFailsWhenVerifiedFileBecomesUnavailableDuringPicker() {
        val docFile = File(temporary.root, "save-notes.txt").apply { writeText("Save body") }
        val missingFile = File(temporary.root, "missing-save-notes.txt")
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(docFile))
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    LocalFileViewer(
                        item =
                            LocalFilePreviewItem(
                                accessKey = "save-doc",
                                kind = LocalFilePreviewKind.Document,
                                filename = "save-notes.txt",
                                contentType = "text/plain",
                                size = docFile.length(),
                                file = fileState.value,
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        val moreActions = compose.activity.getString(R.string.artifact_more_actions)
        val saveFile = compose.activity.getString(R.string.artifact_save)
        val previewUnavailable = compose.activity.getString(R.string.artifact_preview_unavailable)
        val saveFailed = compose.activity.getString(R.string.artifact_save_failed)
        val savedMessage = compose.activity.getString(R.string.artifact_saved)

        compose.waitUntilExactlyOneExists(hasText("Save body"), 5_000)
        compose.onNodeWithContentDescription(moreActions).performClick()
        compose.onNodeWithText(saveFile).performClick()
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)

        // Pointing Ready at an unreadable file flips rememberVerifiedLocalFile to Unavailable.
        compose.runOnIdle { fileState.value = LocalFileState.Ready(missingFile) }
        compose.waitUntilExactlyOneExists(hasText(previewUnavailable), 5_000)

        compose.activityRule.scenario.onActivity {
            assertTrue(
                it.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(Uri.parse("content://okou.test/save-notes.txt")),
                ),
            )
        }
        compose.waitUntilExactlyOneExists(hasText(saveFailed), 5_000)
        compose.onNodeWithText(savedMessage).assertDoesNotExist()
    }

    @Test
    fun octetStreamDocumentsResolveConcreteMimeForDisplayAndExport() {
        assertEquals(
            "text/plain",
            resolveAttachmentContentType("application/octet-stream", "a.txt"),
        )
        assertEquals(
            "text/plain",
            resolveAttachmentContentType("application/octet-stream", "a.log"),
        )
        assertEquals(
            "text/markdown",
            resolveAttachmentContentType("application/octet-stream", "brief.md"),
        )
        assertEquals("text/markdown", resolveAttachmentContentType("", "guide.markdown"))
        assertEquals("text/csv", resolveAttachmentContentType("application/octet-stream", "a.csv"))
        assertEquals(
            "text/tab-separated-values",
            resolveAttachmentContentType("application/octet-stream", "a.tsv"),
        )
        assertEquals(
            "application/json",
            resolveAttachmentContentType("application/octet-stream", "payload.json"),
        )
        assertEquals(
            "text/markdown",
            normalizeExportMediaType("application/octet-stream", "brief.md"),
        )
        assertEquals(
            "application/json",
            normalizeExportMediaType("application/octet-stream", "payload.json"),
        )

        val mdFile = File(temporary.root, "brief.md").apply { writeText("# Brief\n\nBody text.") }
        val jsonFile = File(temporary.root, "payload.json").apply { writeText("""{"ok":true}""") }
        val showJson = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    val item =
                        if (showJson.value) {
                            LocalFilePreviewItem(
                                accessKey = "json-1",
                                kind = LocalFilePreviewKind.Document,
                                filename = "payload.json",
                                contentType = "application/octet-stream",
                                size = 32L,
                                file = LocalFileState.Ready(jsonFile),
                            )
                        } else {
                            LocalFilePreviewItem(
                                accessKey = "md-1",
                                kind = LocalFilePreviewKind.Document,
                                filename = "brief.md",
                                contentType = "application/octet-stream",
                                size = 64L,
                                file = LocalFileState.Ready(mdFile),
                            )
                        }
                    LocalFileViewer(item = item, wide = false, onBack = {})
                }
            }
        }

        val moreActions = compose.activity.getString(R.string.artifact_more_actions)
        val saveFile = compose.activity.getString(R.string.artifact_save)
        val textSummary =
            compose.activity.getString(
                R.string.chat_attachment_type_size,
                compose.activity.getString(R.string.chat_attachment_type_text),
                Formatter.formatShortFileSize(compose.activity, 64L),
            )

        compose.waitUntilExactlyOneExists(hasText("Brief"), 5_000)
        compose.onNodeWithText(textSummary).assertIsDisplayed()
        compose.onNodeWithContentDescription(moreActions).performClick()
        compose.onNodeWithText(saveFile).performClick()
        val mdLaunch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, mdLaunch.intent.action)
        assertEquals("text/markdown", mdLaunch.intent.type)
        assertEquals("brief.md", mdLaunch.intent.getStringExtra(Intent.EXTRA_TITLE))
        compose.activityRule.scenario.onActivity {
            assertTrue(
                it.activityResultRegistry.dispatchResult(
                    mdLaunch.requestCode,
                    Activity.RESULT_CANCELED,
                    null,
                ),
            )
        }

        compose.runOnIdle { showJson.value = true }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_json_preview"), 5_000)
        compose.onNodeWithText("\"ok\": true", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription(moreActions).performClick()
        compose.onNodeWithText(saveFile).performClick()
        val jsonLaunch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, jsonLaunch.intent.action)
        assertEquals("application/json", jsonLaunch.intent.type)
        assertEquals("payload.json", jsonLaunch.intent.getStringExtra(Intent.EXTRA_TITLE))
    }

    @Test
    fun localMarkdownViewerOpensExternalLinksAndCopiesCodeWithFeedback() {
        val mdFile =
            File(temporary.root, "links.md").apply {
                writeText(
                    """
                    [Docs](https://example.com/guide)

                    [Email](mailto:hi@example.com)

                    [Thread](/chats/10000000-1000-4000-8000-000000000001)

                    ```kotlin
                    val greeting = "hello"
                    ```
                    """
                        .trimIndent(),
                )
            }
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme {
                    LocalFileViewer(
                        item =
                            LocalFilePreviewItem(
                                accessKey = "md-links",
                                kind = LocalFilePreviewKind.Document,
                                filename = "links.md",
                                contentType = "text/markdown",
                                size = mdFile.length(),
                                file = LocalFileState.Ready(mdFile),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText("Docs"), 5_000)

        compose.onNodeWithText("Docs").performFirstLinkClick()
        val webIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, webIntent.action)
        assertEquals("https://example.com/guide", webIntent.dataString)

        compose.onNodeWithText("Email").performFirstLinkClick()
        val mailIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_SENDTO, mailIntent.action)
        assertEquals("mailto:hi@example.com", mailIntent.dataString)

        compose.onNodeWithText("Thread", substring = true).performFirstLinkClick()
        compose.waitUntilExactlyOneExists(
            hasText(compose.activity.getString(R.string.conversation_link_unavailable)),
            5_000,
        )

        val copyCode = compose.activity.getString(R.string.conversation_code_copy)
        compose.onNodeWithContentDescription(copyCode).assertIsDisplayed().performClick()
        val clipboard =
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        compose.waitUntil(5_000) { compose.runOnIdle { clipboard.primaryClip != null } }
        assertEquals(
            "val greeting = \"hello\"\n",
            compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() },
        )
    }

    @Test
    fun localFileViewerLocksPagingWhilePdfPasswordDialogIsOpen() {
        val pdfFile = File(temporary.root, "locked.pdf").apply { writeText("%PDF-locked") }
        val imageFile = File(temporary.root, "next.png").also(::writeTestPng)
        val opener = PdfDocumentOpener { _, _, _ -> throw PdfPasswordException("Locked") }
        attachRobolectricDisplay(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                LocalPdfDocumentOpener provides opener,
                LocalPdfPasswordUnlockSupported provides true,
            ) {
                OkouTheme {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = "locked-pdf",
                                    kind = LocalFilePreviewKind.Pdf,
                                    filename = "locked.pdf",
                                    contentType = "application/pdf",
                                    size = pdfFile.length(),
                                    file = LocalFileState.Ready(pdfFile),
                                ),
                                LocalFilePreviewItem(
                                    accessKey = "next-image",
                                    kind = LocalFilePreviewKind.Image,
                                    filename = "next.png",
                                    contentType = "image/png",
                                    size = imageFile.length(),
                                    file = LocalFileState.Ready(imageFile),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(
            hasText(compose.activity.getString(R.string.artifact_pdf_password_title)),
            5_000,
        )
        compose
            .onNodeWithTag("image_viewer_pager")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.ScrollBy))

        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_unlock_button"), 5_000)
        compose
            .onNodeWithTag("image_viewer_pager")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy))
    }

    @Test
    fun unreadableReadyLocalFileStartsLoadingWithoutFlashingActionsOrReadySurface() {
        val checkStarted = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        val unreadableFile =
            object : File(temporary.root, "disappeared-note.txt") {
                override fun isFile(): Boolean {
                    checkStarted.countDown()
                    releaseCheck.await(5, TimeUnit.SECONDS)
                    return false
                }
            }
        val moreActions = compose.activity.getString(R.string.artifact_more_actions)
        val previewUnavailable = compose.activity.getString(R.string.artifact_preview_unavailable)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme {
                        LocalFileViewer(
                            item =
                                LocalFilePreviewItem(
                                    accessKey = "slow-unreadable",
                                    kind = LocalFilePreviewKind.Document,
                                    filename = "disappeared-note.txt",
                                    contentType = "text/plain",
                                    size = 32L,
                                    file = LocalFileState.Ready(unreadableFile),
                                ),
                            wide = false,
                            onBack = {},
                        )
                    }
                }
            }

            compose.waitUntil(5_000) { checkStarted.count == 0L }
            compose.waitForIdle()
            compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
            compose.onNodeWithText(previewUnavailable).assertDoesNotExist()

            releaseCheck.countDown()
            compose.waitUntilExactlyOneExists(hasText(previewUnavailable), 5_000)
            compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        } finally {
            releaseCheck.countDown()
        }
    }

    @Test
    fun localFileViewerSavesAfterStateRestorationWhileVerificationIsStillLoading() {
        val contents = "Saved while local file verification is loading"
        val backingFile = File(temporary.root, "restored-note.txt").apply { writeText(contents) }
        val blockCheck = AtomicBoolean(false)
        val checkStarted = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        val stagedFile =
            object : File(backingFile.path) {
                override fun isFile(): Boolean {
                    if (blockCheck.get()) {
                        checkStarted.countDown()
                        releaseCheck.await(5, TimeUnit.SECONDS)
                    }
                    return super.isFile()
                }
            }
        val restoration = StateRestorationTester(compose)
        val moreActions = compose.activity.getString(R.string.artifact_more_actions)
        val saveLabel = compose.activity.getString(R.string.artifact_save)
        val savedLabel = compose.activity.getString(R.string.artifact_saved)
        try {
            restoration.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme {
                        LocalFileViewer(
                            item =
                                LocalFilePreviewItem(
                                    accessKey = "restored-doc",
                                    kind = LocalFilePreviewKind.Document,
                                    filename = "restored-note.txt",
                                    contentType = "text/plain",
                                    size = backingFile.length(),
                                    file = LocalFileState.Ready(stagedFile),
                                ),
                            wide = false,
                            onBack = {},
                        )
                    }
                }
            }

            compose.waitUntilExactlyOneExists(hasContentDescription(moreActions), 5_000)
            compose.onNodeWithContentDescription(moreActions).performClick()
            compose.waitUntilExactlyOneExists(hasText(saveLabel), 5_000)
            compose.onNodeWithText(saveLabel).performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)

            blockCheck.set(true)
            restoration.emulateSavedInstanceStateRestore()
            compose.waitUntil(5_000) { checkStarted.count == 0L }

            val destination = Uri.parse("content://save-fixture/restored-note.txt")
            val written = ByteArrayOutputStream()
            shadowOf(compose.activity.contentResolver).registerOutputStream(destination, written)
            compose.activityRule.scenario.onActivity { activity ->
                assertTrue(
                    activity.activityResultRegistry.dispatchResult(
                        launch.requestCode,
                        Activity.RESULT_OK,
                        Intent().setData(destination),
                    ),
                )
            }
            compose.waitUntilExactlyOneExists(hasText(savedLabel), 5_000)
            assertEquals(contents, written.toString(Charsets.UTF_8.name()))
        } finally {
            releaseCheck.countDown()
        }
    }

    private fun writeTestPng(target: File) {
        target.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun withDraftHost(
        attachmentsState: MutableState<List<DraftChatAttachment>>,
        wide: Boolean = false,
        expandHost: WideDetailExpandHost? = null,
        prepareFiles: (ChatComposerModel) -> Unit = {},
        block: (ChatComposerModel, MutableList<ChatAttachmentReference>) -> Unit,
    ) {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
            val openedUploaded = mutableListOf<ChatAttachmentReference>()
            try {
                assertEquals(
                    ComposerCommit.Committed,
                    runBlocking {
                        journal
                            .persist(
                                fixture.identity,
                                ComposerJournal(
                                    format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                                    drafts =
                                        mapOf(
                                            ServerDraftTarget().key to
                                                EditableComposerDraft(
                                                    attachments = attachmentsState.value,
                                                ),
                                        ),
                                ),
                            )
                            .await()
                    },
                )
                val model =
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ChatComposerModel(
                                        fixture.service,
                                        journal,
                                        fixture.identity,
                                        { true },
                                        {},
                                        {},
                                    )
                                }
                            },
                        )[ChatComposerModel::class]
                val target = ComposerTarget()
                prepareFiles(model)
                compose.setContent {
                    CompositionLocalProvider(
                        LocalDestinationInteractive provides true,
                        LocalWideDetailExpandHost provides expandHost,
                    ) {
                        OkouTheme {
                            ChatDraftAttachments(
                                model = model,
                                attachments = attachmentsState.value,
                                progress = emptyMap(),
                                reselect = {},
                                openUploaded = { openedUploaded.add(it) },
                                remoteImages = null,
                                threadId = "",
                                openLocalPreview = { previewTarget ->
                                    model.showDraftPreview(
                                        ChatDraftPreviewVisit(
                                            composerTarget = target,
                                            draftKey = ServerDraftTarget().key,
                                            target = previewTarget,
                                            restoreKeyboard = false,
                                        ),
                                    )
                                },
                                restoreImage = null,
                                onImageFocusRestored = {},
                            )
                            model.draftPreviewVisit?.let { visit ->
                                ChatDraftPreviewViewer(
                                    model = model,
                                    target = target,
                                    visit = visit,
                                    attachments = attachmentsState.value,
                                    wide = wide,
                                    onBack = { model.showDraftPreview(null) },
                                )
                            }
                        }
                    }
                }
                block(model, openedUploaded)
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }
}
