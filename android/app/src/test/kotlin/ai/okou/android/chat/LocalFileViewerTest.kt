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
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidedValue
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
        val supported =
            listOf(
                LocalFilePreviewKind.Image to Triple("image/png", "photo.png", 1024L),
                LocalFilePreviewKind.Image to
                    Triple("application/octet-stream", "photo.webp", 1024L),
                LocalFilePreviewKind.Pdf to Triple("application/pdf", "deck.pdf", 4096L),
                LocalFilePreviewKind.Pdf to Triple("application/octet-stream", "deck.pdf", 4096L),
                LocalFilePreviewKind.Video to Triple("video/mp4", "clip.mp4", 4096L),
                LocalFilePreviewKind.Video to
                    Triple("application/octet-stream", "clip.webm", 4096L),
                LocalFilePreviewKind.Audio to Triple("audio/mpeg", "voice.mp3", 4096L),
                LocalFilePreviewKind.Audio to
                    Triple("application/octet-stream", "voice.m4a", 4096L),
                LocalFilePreviewKind.Zip to Triple("application/zip", "archive.zip", 128L),
                LocalFilePreviewKind.Zip to Triple("application/octet-stream", "archive.zip", 128L),
                LocalFilePreviewKind.Document to
                    Triple("text/plain; charset=utf-8", "notes.txt", MAX_TEXT_BYTES),
                LocalFilePreviewKind.Document to Triple("text/markdown", "README.md", 128L),
                LocalFilePreviewKind.Document to
                    Triple("application/octet-stream", "README.md", 128L),
                LocalFilePreviewKind.Document to Triple("", "README.md", 128L),
                LocalFilePreviewKind.Document to Triple("application/json", "payload.json", 128L),
                LocalFilePreviewKind.Document to Triple("text/csv", "table.csv", 128L),
                LocalFilePreviewKind.Document to
                    Triple("text/comma-separated-values", "table.csv", 128L),
                LocalFilePreviewKind.Document to
                    Triple("text/tab-separated-values", "table.tsv", 128L),
                LocalFilePreviewKind.Document to
                    Triple("application/octet-stream", "trace.log", 128L),
                LocalFilePreviewKind.Document to Triple("application/xml", "config.xml", 128L),
                LocalFilePreviewKind.Document to Triple("text/yaml", "deploy.yaml", 128L),
                LocalFilePreviewKind.Document to
                    Triple("application/octet-stream", "Main.kt", 128L),
                LocalFilePreviewKind.Document to Triple("application/octet-stream", "app.ts", 128L),
                LocalFilePreviewKind.Document to
                    Triple("application/octet-stream", "Dockerfile", 128L),
            )
        supported.forEach { (expected, input) ->
            assertEquals(expected, localFilePreviewKind(input.first, input.second, input.third))
        }

        // Over-limit text documents and unpreviewable ephemeral files stay in SettingsSheet.
        val unsupported =
            listOf(
                Triple("text/plain", "huge.txt", MAX_TEXT_BYTES + 1L),
                Triple("text/markdown", "huge.md", MAX_TEXT_BYTES + 1L),
                Triple("text/html", "index.html", 128L),
                Triple("application/octet-stream", "blob.bin", 128L),
                Triple(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "report.docx",
                    128L,
                ),
            )
        unsupported.forEach { (mime, name, size) ->
            assertNull(localFilePreviewKind(mime, name, size))
        }
    }

    @Test
    fun stagedDraftVideoOpensFullScreenPlayerAndReleasesPlayerWhenRemoved() =
        withFakeMediaPlayers { players ->
            val videoAttachment =
                stagedDraft("20000000-1000-4000-8000-000000000001", "demo.mp4", "video/mp4", 2048L)
            val attachmentsState = mutableStateOf(listOf(videoAttachment))
            var videoFile: File? = null
            withDraftHost(
                attachmentsState,
                prepareFiles = { model ->
                    videoFile =
                        model.writeStagedBytes(
                            videoAttachment.key,
                            byteArrayOf(0x00, 0x00, 0x00, 0x18),
                        )
                },
            ) { _, _ ->
                compose.onNodeWithContentDescription("demo.mp4").performClick()
                waitDesc("Play")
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
                waitText(str(MediaR.string.inline_video_unavailable))
                compose.waitUntil(5_000) { compose.runOnIdle { players.activeCount == 0 } }
                assertTrue(activePlayer.released)
            }
        }

    @Test
    fun stagedDraftAudioOpensFullScreenPlayerHandlesFailureAndReleasesOnRemoval() =
        withFakeMediaPlayers { players ->
            val audioAttachment =
                stagedDraft(
                    "20000000-1000-4000-8000-000000000002",
                    "voice-memo.m4a",
                    "application/octet-stream",
                    1536L,
                )
            val attachmentsState = mutableStateOf(listOf(audioAttachment))
            var audioFile: File? = null
            withDraftHost(
                attachmentsState,
                prepareFiles = { model ->
                    audioFile =
                        model.writeStagedBytes(
                            audioAttachment.key,
                            byteArrayOf(0x01, 0x02, 0x03, 0x04),
                        )
                },
            ) { _, _ ->
                compose.onNodeWithContentDescription("voice-memo.m4a").performClick()
                waitTag("artifact_audio_player")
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
                waitText(str(MediaR.string.artifact_preview_unavailable))
                compose.waitUntil(5_000) { compose.runOnIdle { players.activeCount == 0 } }
                assertTrue(activePlayer.released)

                // Removing the staged audio hides export actions and keeps unavailable state.
                compose.runOnIdle { attachmentsState.value = emptyList() }
                compose.waitForIdle()
                compose
                    .onNodeWithContentDescription(str(UiR.string.chat_more_actions))
                    .assertDoesNotExist()
            }
        }

    @Test
    fun stagedDraftMarkdownJsonAndCsvOpenFullScreenReaderAndShowUnavailableOnRemoval() {
        val mdAttachment =
            stagedDraft(
                "20000000-1000-4000-8000-000000000003",
                "brief.md",
                "application/octet-stream",
            )
        val jsonAttachment =
            stagedDraft(
                "20000000-1000-4000-8000-000000000004",
                "config.json",
                "application/json",
                32L,
            )
        val csvAttachment =
            stagedDraft(
                "20000000-1000-4000-8000-000000000005",
                "metrics.csv",
                "text/comma-separated-values",
                24L,
            )
        val attachmentsState = mutableStateOf(listOf(mdAttachment, jsonAttachment, csvAttachment))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                val codeLines = (1..16).joinToString("\n") { "val line$it = $it" }
                model.writeStagedText(
                    mdAttachment.key,
                    "\uFEFF# Release Notes\n\nBody paragraph text.\n\n" +
                        "![](diagram.png)\n\n```kotlin\n$codeLines\n```",
                )
                model.writeStagedText(jsonAttachment.key, """{"status":"ok"}""")
                model.writeStagedText(csvAttachment.key, "name,score\nokou,100")
            },
        ) { model, _ ->
            // Markdown renders parsed heading without raw '#' syntax.
            compose.onNodeWithContentDescription("brief.md").performClick()
            waitText("Release Notes")
            compose.onNodeWithText("Body paragraph text.").assertIsDisplayed()
            compose.onNodeWithText("# Release Notes").assertDoesNotExist()
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertTextEquals(str(R.string.chat_attachments))
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            compose.onNodeWithText("Open with").assertDoesNotExist()
            compose.onNodeWithText("val line16 = 16", substring = true).assertExists()
            compose.onNodeWithText("\uFFFC", substring = true).assertDoesNotExist()
            compose.onNodeWithText("diagram.png", substring = true).assertExists()

            // Overflow exposes Open with, Save file, and Share file.
            compose.onNodeWithContentDescription(str(UiR.string.chat_more_actions)).performClick()
            compose.onNodeWithText(str(MediaR.string.artifact_open_with)).assertIsDisplayed()
            compose.onNodeWithText(str(MediaR.string.artifact_save)).assertIsDisplayed()
            compose.onNodeWithText(str(MediaR.string.artifact_share_file)).assertIsDisplayed()
            compose.runOnIdle { model.showDraftPreview(null) }
            compose.waitForIdle()

            // JSON opens formatted reader card with Copy code and dismisses via toolbar Back.
            compose.onNodeWithContentDescription("config.json").performClick()
            waitTag("artifact_json_preview")
            compose.onNodeWithText("JSON").assertIsDisplayed()
            compose.onNodeWithText("\"status\": \"ok\"", substring = true).assertIsDisplayed()
            compose
                .onNodeWithContentDescription(str(UiR.string.conversation_code_copy))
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
            waitTag("artifact_csv_table")
            listOf("CSV", "name", "score", "okou", "100").forEach {
                compose.onNodeWithText(it).assertIsDisplayed()
            }
            compose
                .onNodeWithContentDescription(str(UiR.string.conversation_table_copy))
                .performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString() ==
                        "name\tscore\nokou\t100"
                }
            }
            compose.runOnIdle { attachmentsState.value = listOf(mdAttachment, jsonAttachment) }
            waitText(str(MediaR.string.artifact_preview_unavailable))
        }
    }

    @Test
    fun stagedDraftTsvRendersTableAndMalformedStructuredFilesFallBackToRawText() {
        val tsvAttachment =
            stagedDraft("20000000-1000-4000-8000-000000000081", "scores.tsv", "text/plain", 24L)
        val badJson =
            stagedDraft(
                "20000000-1000-4000-8000-000000000082",
                "broken.json",
                "application/json",
                20L,
            )
        val raggedCsv =
            stagedDraft("20000000-1000-4000-8000-000000000083", "ragged.csv", "text/csv", 20L)
        val yamlConfig =
            stagedDraft(
                "20000000-1000-4000-8000-000000000084",
                "deploy.yaml",
                "application/octet-stream",
                28L,
            )
        val binaryXml =
            stagedDraft(
                "20000000-1000-4000-8000-000000000085",
                "binary.xml",
                "application/xml",
                8L,
            )
        val attachmentsState =
            mutableStateOf(listOf(tsvAttachment, badJson, raggedCsv, yamlConfig, binaryXml))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                model.writeStagedText(tsvAttachment.key, "user\tpoints\nalice\t42")
                model.writeStagedText(badJson.key, """{"broken":}""")
                model.writeStagedText(raggedCsv.key, "a,b\n1,2,3")
                model.writeStagedText(yamlConfig.key, "service: okou\nreplicas: 3\n")
                model.writeStagedBytes(binaryXml.key, byteArrayOf(0x03, 0x00, 0x08, 0x00))
            },
        ) { model, _ ->
            compose.onNodeWithContentDescription("scores.tsv").performClick()
            waitTag("artifact_csv_table")
            listOf("TSV", "alice", "42").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
            compose.runOnIdle { model.showDraftPreview(null) }
            compose.waitForIdle()

            compose.onNodeWithContentDescription("broken.json").performClick()
            waitText("""{"broken":}""")
            compose.onNodeWithTag("artifact_json_preview").assertDoesNotExist()
            compose.runOnIdle { model.showDraftPreview(null) }
            compose.waitForIdle()

            compose
                .onNodeWithTag("chat-draft-attachments")
                .performScrollToNode(hasContentDescription("ragged.csv"))
            compose.onNodeWithContentDescription("ragged.csv").performClick()
            waitText("a,b\n1,2,3")
            compose.onNodeWithTag("artifact_csv_table").assertDoesNotExist()
            compose.runOnIdle { model.showDraftPreview(null) }
            compose.waitForIdle()

            compose
                .onNodeWithTag("chat-draft-attachments")
                .performScrollToNode(hasContentDescription("deploy.yaml"))
            compose.onNodeWithContentDescription("deploy.yaml").performClick()
            waitTag("artifact_code_preview")
            compose.onNodeWithText("YAML").assertIsDisplayed()
            compose.onNodeWithText("service: okou", substring = true).assertIsDisplayed()
            compose.runOnIdle { model.showDraftPreview(null) }
            compose.waitForIdle()

            compose
                .onNodeWithTag("chat-draft-attachments")
                .performScrollToNode(hasContentDescription("binary.xml"))
            compose.onNodeWithContentDescription("binary.xml").performClick()
            waitText(str(MediaR.string.artifact_preview_unsupported))
            compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed()
        }
    }

    @Test
    fun oversizedTextAndUnpreviewableBinaryStayInSettingsSheet() {
        val hugeText =
            stagedDraft(
                "20000000-1000-4000-8000-000000000006",
                "huge.log",
                "text/plain",
                MAX_TEXT_BYTES + 16L,
            )
        val binaryFile =
            stagedDraft(
                "20000000-1000-4000-8000-000000000007",
                "bundle.bin",
                "application/octet-stream",
            )
        val attachmentsState = mutableStateOf(listOf(hugeText, binaryFile))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                model.writeStagedBytes(
                    hugeText.key,
                    ByteArray((MAX_TEXT_BYTES + 16L).toInt()) { 'a'.code.toByte() },
                )
                model.writeStagedBytes(binaryFile.key, byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
            },
        ) { _, _ ->
            compose.onNodeWithContentDescription("huge.log").performClick()
            waitText("Open with")
            compose.onNodeWithText("Save").assertIsDisplayed()
            compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
            compose.onNodeWithText("Close").performClick()
            compose.waitForIdle()

            compose.onNodeWithContentDescription("bundle.bin").performClick()
            waitText("Open with")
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
            stagedDraft("20000000-1000-4000-8000-000000000008", "wide-note.txt", "text/plain", 20L)
        val attachmentsState = mutableStateOf(listOf(textAttachment))
        val expandHost = WideDetailExpandHost()
        withDraftHost(
            attachmentsState,
            wide = true,
            expandHost = expandHost,
            prepareFiles = { it.writeStagedText(textAttachment.key, "Wide pane note body") },
        ) { model, _ ->
            compose.onNodeWithContentDescription("wide-note.txt").performClick()
            waitText("Wide pane note body")
            assertFalse(expandHost.expanded)

            val expandLabel = str(MediaR.string.artifact_preview_expand)
            val collapseLabel = str(MediaR.string.artifact_preview_collapse)
            compose.onNodeWithContentDescription(expandLabel).assertIsDisplayed().performClick()
            waitDesc(collapseLabel)
            assertTrue(expandHost.expanded)
            compose.onNodeWithContentDescription(collapseLabel).performClick()
            waitDesc(expandLabel)
            assertFalse(expandHost.expanded)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitForIdle()
            assertNull(model.draftPreviewVisit)
        }
    }

    @Test
    fun reusableLocalFileViewerSupportsDirectSingleImageAndOverLimitDocumentGuard() {
        val imageFile = File(temporary.root, "preview.png").also(::writeTestPng)
        val oversizedFile =
            tempBytesFile(
                "overflow.txt",
                ByteArray((MAX_TEXT_BYTES + 8L).toInt()) { 'x'.code.toByte() },
            )
        val mode = mutableStateOf(LocalFilePreviewKind.Image)
        var backCalls = 0
        setViewerContent {
            val item =
                if (mode.value == LocalFilePreviewKind.Image) {
                    previewItem(
                        "img-1",
                        LocalFilePreviewKind.Image,
                        "preview.png",
                        "image/png",
                        LocalFileState.Ready(imageFile),
                    )
                } else {
                    previewItem(
                        "doc-overflow",
                        LocalFilePreviewKind.Document,
                        "overflow.txt",
                        "text/plain",
                        LocalFileState.Ready(oversizedFile),
                    )
                }
            LocalFileViewer(item = item, wide = false, onBack = { backCalls++ })
        }

        // Image mode uses image-specific overflow actions (Slice 3 MailPartPreview readiness).
        val imageActionsLabel = str(MediaR.string.artifact_image_actions)
        waitDesc(imageActionsLabel)
        compose.onNodeWithContentDescription(imageActionsLabel).performClick()
        compose.onNodeWithText(str(MediaR.string.artifact_save_image)).assertIsDisplayed()
        compose.onNodeWithText(str(MediaR.string.artifact_share_image)).assertIsDisplayed()

        // Direct Document invocation enforces MAX_TEXT_BYTES defense-in-depth.
        compose.runOnIdle { mode.value = LocalFilePreviewKind.Document }
        waitText(str(MediaR.string.artifact_preview_unsupported))
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backCalls)
    }

    @Test
    fun localFileViewerLoadingStateTransitionsCleanlyToReadyAndUnavailable() {
        val pdfFile = tempTextFile("deck.pdf", "%PDF-1.7")
        val videoFile = tempBytesFile("clip.mp4", byteArrayOf(0, 0, 0, 24))
        val missingVideoFile = File(temporary.root, "missing.mp4")
        val audioFile = tempBytesFile("clip.m4a", byteArrayOf(1, 2, 3))
        val docFile = tempTextFile("notes.txt", "Loaded local text")
        val pdfHandle = FakePdfDocumentHandle()
        val opener = PdfDocumentOpener { _, _, _ -> pdfHandle.document }
        val kindState = mutableStateOf(LocalFilePreviewKind.Pdf)
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Loading)
        attachRobolectricDisplay(compose.activity)
        setViewerContent(LocalPdfDocumentOpener provides opener) {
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
                    previewItem(
                        "load-${kind.name}",
                        kind,
                        filename,
                        contentType,
                        fileState.value,
                        size = 64L,
                    ),
                wide = false,
                onBack = {},
            )
        }

        val moreActions = str(UiR.string.chat_more_actions)
        val pdfUnavailable = str(ArtifactsR.string.artifact_pdf_unavailable)
        val videoUnavailable = str(MediaR.string.inline_video_unavailable)
        val previewUnavailable = str(MediaR.string.artifact_preview_unavailable)

        // PDF: loading suppresses unavailable error and hides export actions, then renders ready.
        compose.waitForIdle()
        compose.onNodeWithText(pdfUnavailable).assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(pdfFile) }
        waitTag("artifact_pdf_surface")
        compose.onNodeWithContentDescription(moreActions).assertIsDisplayed()

        // Video: loading suppresses unavailable error, ready enables Play, missing flips off-main.
        compose.runOnIdle {
            kindState.value = LocalFilePreviewKind.Video
            fileState.value = LocalFileState.Loading
        }
        waitTag("artifact_video_controls")
        compose.onNodeWithText(videoUnavailable).assertDoesNotExist()
        compose.onNodeWithContentDescription("Play").assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(videoFile) }
        waitDesc("Play")
        compose.onNodeWithContentDescription(moreActions).assertIsDisplayed()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(missingVideoFile) }
        waitText(videoUnavailable)
        compose.onNodeWithContentDescription("Play").assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()

        // Audio: loading keeps header without unavailable error, then renders ready.
        compose.runOnIdle {
            kindState.value = LocalFilePreviewKind.Audio
            fileState.value = LocalFileState.Loading
        }
        waitTag("artifact_preview_title")
        compose.onNodeWithText(previewUnavailable).assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(audioFile) }
        waitTag("artifact_audio_player")
        compose.onNodeWithContentDescription(moreActions).assertIsDisplayed()

        // Document: loading -> ready -> failed transitions cleanly.
        compose.runOnIdle {
            kindState.value = LocalFilePreviewKind.Document
            fileState.value = LocalFileState.Loading
        }
        waitTag("artifact_preview_title")
        compose.onNodeWithText(previewUnavailable).assertDoesNotExist()
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        compose.runOnIdle { fileState.value = LocalFileState.Ready(docFile) }
        waitText("Loaded local text")
        compose.runOnIdle { fileState.value = LocalFileState.Unavailable }
        waitText(previewUnavailable)
        compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
    }

    @Test
    fun stagedDraftOctetStreamImageJoinsGalleryAndExportsWithNormalizedMimeAndSanitizedName() {
        val octetImage =
            stagedDraft(
                "20000000-1000-4000-8000-000000000009",
                "nested/shot.png",
                "application/octet-stream",
            )
        val secondImage =
            stagedDraft("20000000-1000-4000-8000-000000000010", "second.png", "image/png")
        val attachmentsState = mutableStateOf(listOf(octetImage, secondImage))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                listOf(octetImage, secondImage).forEach {
                    writeTestPng(model.attachmentFile(it.key))
                }
            },
        ) { _, _ ->
            compose.onNodeWithContentDescription("nested/shot.png").performClick()
            compose.waitUntilExactlyOneExists(imageTransform("nested/shot.png"), 5_000)
            compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Unsent images")
            compose.onNodeWithTag("image_viewer_pager").assertExists()

            clickOverflowAction(
                MediaR.string.artifact_save_image,
                MediaR.string.artifact_image_actions,
            )
            assertCreateDocumentLaunch("image/png", "shot.png")
        }
    }

    @Test
    fun removingDraftImageFromOpenGalleryMarksOnlyRemovedPageUnavailable() {
        val first = stagedDraft("20000000-1000-4000-8000-000000000011", "first.png", "image/png")
        val second = stagedDraft("20000000-1000-4000-8000-000000000012", "second.png", "image/png")
        val attachmentsState = mutableStateOf(listOf(first, second))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                listOf(first, second).forEach { writeTestPng(model.attachmentFile(it.key)) }
            },
        ) { _, _ ->
            compose.onNodeWithContentDescription("first.png").performClick()
            compose.waitUntilExactlyOneExists(imageTransform("first.png"), 5_000)
            val imageActions = str(MediaR.string.artifact_image_actions)
            val unavailableLabel = str(MediaR.string.artifact_image_unavailable)
            compose.onNodeWithContentDescription(imageActions).assertIsDisplayed()

            compose.runOnIdle { attachmentsState.value = listOf(second) }
            waitText(unavailableLabel)
            compose.onNodeWithContentDescription(imageActions).assertDoesNotExist()

            performCustomAction(
                hasContentDescription(unavailableLabel),
                str(MediaR.string.artifact_image_next_page),
            )
            compose.waitUntilExactlyOneExists(imageTransform("second.png"), 5_000)
            compose.onNodeWithContentDescription(imageActions).assertIsDisplayed()
        }
    }

    @Test
    fun localFileViewerReportsShareDeniedAndShareFailedViaSnackbarInsteadOfSaveBanner() {
        val docFile = tempTextFile("share-notes.txt", "Share body")
        val remainingAllowed = AtomicInteger(1)
        setViewerContent {
            LocalFileViewer(
                item =
                    previewItem(
                        "share-doc",
                        LocalFilePreviewKind.Document,
                        "share-notes.txt",
                        "text/plain",
                        LocalFileState.Ready(docFile),
                    ),
                wide = false,
                onBack = {},
                canAccess = { remainingAllowed.getAndDecrement() > 0 },
            )
        }

        val shareDenied = str(MediaR.string.artifact_share_denied)
        val shareFailed = str(MediaR.string.artifact_share_failed)
        val saveDenied = str(MediaR.string.artifact_save_denied)
        val saveFailed = str(MediaR.string.artifact_save_failed)

        waitText("Share body")

        // Revoking access after the tap reports share-specific denial via snackbar.
        clickOverflowAction(MediaR.string.artifact_share_file)
        waitText(shareDenied)
        compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
        compose.onNodeWithText(saveDenied).assertDoesNotExist()
        compose.onNodeWithText(saveFailed).assertDoesNotExist()

        // Removing the backing file before copy reports share-specific failure via snackbar.
        remainingAllowed.set(10)
        assertTrue(docFile.delete())
        clickOverflowAction(MediaR.string.artifact_share_file)
        waitText(shareFailed)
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
        setViewerContent {
            LocalFileViewer(
                items =
                    listOf(
                        previewItem(
                            "first-image",
                            LocalFilePreviewKind.Image,
                            "first-share.png",
                            "image/png",
                            LocalFileState.Ready(firstFile),
                        ),
                        previewItem(
                            "second-image",
                            LocalFilePreviewKind.Image,
                            "second-share.png",
                            "image/png",
                            LocalFileState.Ready(secondFile),
                        ),
                    ),
                wide = false,
                onBack = {},
                canAccess = { remainingAllowed.getAndDecrement() > 0 },
            )
        }

        val shareDenied = str(MediaR.string.artifact_share_denied)
        val first = imageTransform("first-share.png")
        val second = imageTransform("second-share.png")

        compose.waitUntilExactlyOneExists(first, 5_000)
        clickOverflowAction(
            MediaR.string.artifact_share_image,
            MediaR.string.artifact_image_actions,
        )
        waitText(shareDenied)

        performCustomAction(first, str(MediaR.string.artifact_image_next_page))
        compose.waitUntilExactlyOneExists(second, 5_000)
        compose.onNodeWithText(shareDenied).assertDoesNotExist()

        performCustomAction(second, str(MediaR.string.artifact_image_previous_page))
        compose.waitUntilExactlyOneExists(first, 5_000)
        compose.waitForIdle()
        compose.onNodeWithText(shareDenied).assertDoesNotExist()
    }

    @Test
    fun localFileViewerSaveFailsWhenVerifiedFileBecomesUnavailableDuringPicker() {
        val docFile = tempTextFile("save-notes.txt", "Save body")
        val missingFile = File(temporary.root, "missing-save-notes.txt")
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(docFile))
        setViewerContent {
            LocalFileViewer(
                item =
                    previewItem(
                        "save-doc",
                        LocalFilePreviewKind.Document,
                        "save-notes.txt",
                        "text/plain",
                        fileState.value,
                        size = docFile.length(),
                    ),
                wide = false,
                onBack = {},
            )
        }

        waitText("Save body")
        clickOverflowAction(MediaR.string.artifact_save)
        val launch = assertCreateDocumentLaunch()

        // Pointing Ready at an unreadable file flips rememberVerifiedLocalFile to Unavailable.
        compose.runOnIdle { fileState.value = LocalFileState.Ready(missingFile) }
        waitText(str(MediaR.string.artifact_preview_unavailable))

        dispatchActivityResult(
            launch.requestCode,
            Activity.RESULT_OK,
            Intent().setData(Uri.parse("content://okou.test/save-notes.txt")),
        )
        waitText(str(MediaR.string.artifact_save_failed))
        compose.onNodeWithText(str(MediaR.string.artifact_saved)).assertDoesNotExist()
    }

    @Test
    fun octetStreamDocumentsResolveConcreteMimeForDisplayAndExport() {
        listOf(
                Triple("text/plain", "application/octet-stream", "a.txt"),
                Triple("text/plain", "application/octet-stream", "a.log"),
                Triple("text/markdown", "application/octet-stream", "brief.md"),
                Triple("text/markdown", "", "guide.markdown"),
                Triple("text/csv", "application/octet-stream", "a.csv"),
                Triple("text/tab-separated-values", "application/octet-stream", "a.tsv"),
                Triple("application/json", "application/octet-stream", "payload.json"),
            )
            .forEach { (expected, mime, name) ->
                assertEquals(expected, resolveAttachmentContentType(mime, name))
            }
        assertEquals(
            "text/markdown",
            normalizeExportMediaType("application/octet-stream", "brief.md"),
        )
        assertEquals(
            "application/json",
            normalizeExportMediaType("application/octet-stream", "payload.json"),
        )

        val mdFile = tempTextFile("brief.md", "# Brief\n\nBody text.")
        val jsonFile = tempTextFile("payload.json", """{"ok":true}""")
        val showJson = mutableStateOf(false)
        setViewerContent {
            val item =
                if (showJson.value) {
                    previewItem(
                        "json-1",
                        LocalFilePreviewKind.Document,
                        "payload.json",
                        "application/octet-stream",
                        LocalFileState.Ready(jsonFile),
                        size = 32L,
                    )
                } else {
                    previewItem(
                        "md-1",
                        LocalFilePreviewKind.Document,
                        "brief.md",
                        "application/octet-stream",
                        LocalFileState.Ready(mdFile),
                        size = 64L,
                    )
                }
            LocalFileViewer(item = item, wide = false, onBack = {})
        }

        val textSummary =
            compose.activity.getString(
                R.string.chat_attachment_type_size,
                str(R.string.chat_attachment_type_text),
                Formatter.formatShortFileSize(compose.activity, 64L),
            )

        waitText("Brief")
        compose.onNodeWithText(textSummary).assertIsDisplayed()
        clickOverflowAction(MediaR.string.artifact_save)
        val mdLaunch = assertCreateDocumentLaunch("text/markdown", "brief.md")
        dispatchActivityResult(mdLaunch.requestCode, Activity.RESULT_CANCELED)

        compose.runOnIdle { showJson.value = true }
        waitTag("artifact_json_preview")
        compose.onNodeWithText("\"ok\": true", substring = true).assertIsDisplayed()
        clickOverflowAction(MediaR.string.artifact_save)
        assertCreateDocumentLaunch("application/json", "payload.json")
    }

    @Test
    fun localMarkdownViewerOpensExternalLinksAndCopiesCodeWithFeedback() {
        val mdFile =
            tempTextFile(
                "links.md",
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
        setViewerContent {
            LocalFileViewer(
                item =
                    previewItem(
                        "md-links",
                        LocalFilePreviewKind.Document,
                        "links.md",
                        "text/markdown",
                        LocalFileState.Ready(mdFile),
                    ),
                wide = false,
                onBack = {},
            )
        }

        waitText("Docs")

        compose.onNodeWithText("Docs").performFirstLinkClick()
        val webIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, webIntent.action)
        assertEquals("https://example.com/guide", webIntent.dataString)

        compose.onNodeWithText("Email").performFirstLinkClick()
        val mailIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_SENDTO, mailIntent.action)
        assertEquals("mailto:hi@example.com", mailIntent.dataString)

        compose.onNodeWithText("Thread", substring = true).performFirstLinkClick()
        waitText(str(R.string.conversation_link_unavailable))

        compose
            .onNodeWithContentDescription(str(UiR.string.conversation_code_copy))
            .assertIsDisplayed()
            .performClick()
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
        val pdfFile = tempTextFile("locked.pdf", "%PDF-locked")
        val imageFile = File(temporary.root, "next.png").also(::writeTestPng)
        val opener = PdfDocumentOpener { _, _, _ -> throw PdfPasswordException("Locked") }
        attachRobolectricDisplay(compose.activity)
        setViewerContent(
            LocalPdfDocumentOpener provides opener,
            LocalPdfPasswordUnlockSupported provides true,
        ) {
            LocalFileViewer(
                items =
                    listOf(
                        previewItem(
                            "locked-pdf",
                            LocalFilePreviewKind.Pdf,
                            "locked.pdf",
                            "application/pdf",
                            LocalFileState.Ready(pdfFile),
                        ),
                        previewItem(
                            "next-image",
                            LocalFilePreviewKind.Image,
                            "next.png",
                            "image/png",
                            LocalFileState.Ready(imageFile),
                        ),
                    ),
                wide = false,
                onBack = {},
            )
        }

        waitText(str(ArtifactsR.string.artifact_pdf_password_title))
        compose
            .onNodeWithTag("image_viewer_pager")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.ScrollBy))

        compose.onNodeWithText("Cancel").performClick()
        waitTag("artifact_pdf_unlock_button")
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
        val moreActions = str(UiR.string.chat_more_actions)
        val previewUnavailable = str(MediaR.string.artifact_preview_unavailable)
        try {
            setViewerContent {
                LocalFileViewer(
                    item =
                        previewItem(
                            "slow-unreadable",
                            LocalFilePreviewKind.Document,
                            "disappeared-note.txt",
                            "text/plain",
                            LocalFileState.Ready(unreadableFile),
                            size = 32L,
                        ),
                    wide = false,
                    onBack = {},
                )
            }

            compose.waitUntil(5_000) { checkStarted.count == 0L }
            compose.waitForIdle()
            compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
            compose.onNodeWithText(previewUnavailable).assertDoesNotExist()

            releaseCheck.countDown()
            waitText(previewUnavailable)
            compose.onNodeWithContentDescription(moreActions).assertDoesNotExist()
        } finally {
            releaseCheck.countDown()
        }
    }

    @Test
    fun localFileViewerSavesAfterStateRestorationWhileVerificationIsStillLoading() {
        val contents = "Saved while local file verification is loading"
        val backingFile = tempTextFile("restored-note.txt", contents)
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
        val moreActions = str(UiR.string.chat_more_actions)
        val saveLabel = str(MediaR.string.artifact_save)
        try {
            restoration.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme {
                        LocalFileViewer(
                            item =
                                previewItem(
                                    "restored-doc",
                                    LocalFilePreviewKind.Document,
                                    "restored-note.txt",
                                    "text/plain",
                                    LocalFileState.Ready(stagedFile),
                                    size = backingFile.length(),
                                ),
                            wide = false,
                            onBack = {},
                        )
                    }
                }
            }

            waitDesc(moreActions)
            compose.onNodeWithContentDescription(moreActions).performClick()
            waitText(saveLabel)
            compose.onNodeWithText(saveLabel).performClick()
            val launch = assertCreateDocumentLaunch()

            blockCheck.set(true)
            restoration.emulateSavedInstanceStateRestore()
            compose.waitUntil(5_000) { checkStarted.count == 0L }

            val destination = Uri.parse("content://save-fixture/restored-note.txt")
            val written = ByteArrayOutputStream()
            shadowOf(compose.activity.contentResolver).registerOutputStream(destination, written)
            dispatchActivityResult(
                launch.requestCode,
                Activity.RESULT_OK,
                Intent().setData(destination),
            )
            waitText(str(MediaR.string.artifact_saved))
            assertEquals(contents, written.toString(Charsets.UTF_8.name()))
        } finally {
            releaseCheck.countDown()
        }
    }

    private fun str(resId: Int): String = compose.activity.getString(resId)

    private fun waitText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun waitTag(tag: String) = compose.waitUntilExactlyOneExists(hasTestTag(tag), 5_000)

    private fun waitDesc(desc: String) =
        compose.waitUntilExactlyOneExists(hasContentDescription(desc), 5_000)

    private fun imageTransform(description: String): SemanticsMatcher =
        hasTestTag("artifact_image_transform") and hasContentDescription(description)

    private fun stagedDraft(
        key: String,
        filename: String,
        contentType: String,
        size: Long = 64L,
    ) =
        DraftChatAttachment(
            key = key,
            filename = filename,
            contentType = contentType,
            size = size,
            staged = true,
        )

    private fun ChatComposerModel.writeStagedText(key: String, text: String): File =
        attachmentFile(key).apply {
            parentFile!!.mkdirs()
            writeText(text)
        }

    private fun ChatComposerModel.writeStagedBytes(key: String, bytes: ByteArray): File =
        attachmentFile(key).apply {
            parentFile!!.mkdirs()
            writeBytes(bytes)
        }

    private fun tempTextFile(name: String, text: String): File =
        File(temporary.root, name).apply { writeText(text) }

    private fun tempBytesFile(name: String, bytes: ByteArray): File =
        File(temporary.root, name).apply { writeBytes(bytes) }

    private fun previewItem(
        accessKey: String,
        kind: LocalFilePreviewKind,
        filename: String,
        contentType: String,
        file: LocalFileState,
        size: Long = (file as? LocalFileState.Ready)?.file?.length() ?: 64L,
    ) =
        LocalFilePreviewItem(
            accessKey = accessKey,
            kind = kind,
            filename = filename,
            contentType = contentType,
            size = size,
            file = file,
        )

    private fun setViewerContent(
        vararg extraProviders: ProvidedValue<*>,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                *extraProviders,
            ) {
                OkouTheme { content() }
            }
        }
    }

    private fun withFakeMediaPlayers(block: (FakeMediaPlayerRegistry) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        try {
            block(players)
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    private fun clickOverflowAction(
        actionRes: Int,
        menuRes: Int = UiR.string.chat_more_actions,
    ) {
        compose.onNodeWithContentDescription(str(menuRes)).performClick()
        compose.onNodeWithText(str(actionRes)).performClick()
    }

    private fun performCustomAction(matcher: SemanticsMatcher, label: String) {
        val actions =
            compose.onNode(matcher).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle { assertTrue(actions.single { it.label == label }.action()) }
    }

    private fun assertCreateDocumentLaunch(
        expectedMime: String? = null,
        expectedTitle: String? = null,
    ) =
        checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult).also { launch ->
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            expectedMime?.let { assertEquals(it, launch.intent.type) }
            expectedTitle?.let {
                assertEquals(it, launch.intent.getStringExtra(Intent.EXTRA_TITLE))
            }
        }

    private fun dispatchActivityResult(requestCode: Int, resultCode: Int, data: Intent? = null) {
        compose.activityRule.scenario.onActivity {
            assertTrue(it.activityResultRegistry.dispatchResult(requestCode, resultCode, data))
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
                setViewerContent(LocalWideDetailExpandHost provides expandHost) {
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
                block(model, openedUploaded)
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }
}
