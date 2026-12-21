package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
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
import ai.okou.android.artifacts.normalizeExportMediaType
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.own
import ai.okou.android.releaseLatches
import ai.okou.android.tag
import ai.okou.android.testPngBytes
import ai.okou.android.text
import ai.okou.android.waitDesc
import ai.okou.android.waitExists
import ai.okou.android.waitIdle
import ai.okou.android.waitTag
import ai.okou.android.web.AuthenticatedWebOpener
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelStore
import androidx.pdf.PdfPasswordException
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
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

internal fun withDraftComposer(
    context: Context,
    root: File,
    draft: EditableComposerDraft = EditableComposerDraft(),
    wrapService: (ChatComposerService) -> ChatComposerService = { it },
    block: (ChatComposerModel) -> Unit,
) {
    val fixture = ComposerApiFixture()
    try {
        val journal = ComposerJournalStore(context, root)
        val viewModels = ViewModelStore()
        try {
            // Seed the tested attachment into the journal so ChatComposerOwner.restoreJournal()
            // retains its cache file when pruning unreferenced attachment files.
            assertEquals(
                ComposerCommit.Committed,
                runBlocking {
                    journal
                        .persist(
                            fixture.identity,
                            ComposerJournal(
                                format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                                drafts = mapOf(ServerDraftTarget().key to draft),
                            ),
                        )
                        .await()
                },
            )
            val model =
                viewModels.own(
                    "composer",
                    ChatComposerModel(
                        wrapService(fixture.service),
                        journal,
                        fixture.identity,
                        { true },
                        {},
                        {},
                    ),
                )
            block(model)
        } finally {
            try {
                viewModels.clear()
            } finally {
                runBlocking { journal.close() }
            }
        }
    } finally {
        fixture.close()
    }
}

internal fun ChatComposerModel.writeStagedText(key: String, text: String): File =
    attachmentFile(key).apply {
        parentFile!!.mkdirs()
        writeText(text)
    }

internal fun ChatComposerModel.writeStagedBytes(key: String, bytes: ByteArray): File =
    attachmentFile(key).apply {
        parentFile!!.mkdirs()
        writeBytes(bytes)
    }

@Composable
internal fun DraftAttachmentPreviewHost(
    model: ChatComposerModel,
    attachments: List<DraftChatAttachment>,
    progress: Map<String, Int> = emptyMap(),
    threadId: String = "",
    openUploaded: ((ChatAttachmentReference) -> Unit)? = null,
    previewTarget: ComposerTarget? = null,
    wide: Boolean = false,
    openLocalPreview: (ChatDraftPreviewTarget) -> Unit = { preview ->
        if (previewTarget != null) {
            model.showDraftPreview(
                ChatDraftPreviewVisit(
                    composerTarget = previewTarget,
                    draftKey = ServerDraftTarget().key,
                    target = preview,
                    restoreKeyboard = false,
                ),
            )
        } else {
            error("Unexpected local preview")
        }
    },
) {
    ChatDraftAttachments(
        model = model,
        attachments = attachments,
        progress = progress,
        reselect = {},
        openUploaded = openUploaded,
        remoteImages = null,
        threadId = threadId,
        openLocalPreview = openLocalPreview,
        restoreImage = null,
        onImageFocusRestored = {},
    )
    if (previewTarget != null) {
        model.draftPreviewVisit?.let { visit ->
            ChatDraftPreviewViewer(
                model = model,
                target = previewTarget,
                visit = visit,
                attachments = attachments,
                wide = wide,
                onBack = { model.showDraftPreview(null) },
            )
        }
    }
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class LocalFileViewerTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun localFilePreviewKindClassifiesSupportedTypesAndExcludesUnpreviewableFiles() {
        val supported =
            listOf(
                LocalFilePreviewKind.Image to ("image/png" to "photo.png"),
                LocalFilePreviewKind.Image to ("application/octet-stream" to "photo.webp"),
                LocalFilePreviewKind.Pdf to ("application/pdf" to "deck.pdf"),
                LocalFilePreviewKind.Pdf to ("application/octet-stream" to "deck.pdf"),
                LocalFilePreviewKind.Video to ("video/mp4" to "clip.mp4"),
                LocalFilePreviewKind.Video to ("application/octet-stream" to "clip.webm"),
                LocalFilePreviewKind.Audio to ("audio/mpeg" to "voice.mp3"),
                LocalFilePreviewKind.Audio to ("application/octet-stream" to "voice.m4a"),
                LocalFilePreviewKind.Zip to ("application/zip" to "archive.zip"),
                LocalFilePreviewKind.Zip to ("application/octet-stream" to "archive.zip"),
                LocalFilePreviewKind.Document to ("text/plain; charset=utf-8" to "notes.txt"),
                LocalFilePreviewKind.Document to ("text/markdown" to "README.md"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "README.md"),
                LocalFilePreviewKind.Document to ("" to "README.md"),
                LocalFilePreviewKind.Document to ("application/json" to "payload.json"),
                LocalFilePreviewKind.Document to ("text/csv" to "table.csv"),
                LocalFilePreviewKind.Document to ("text/comma-separated-values" to "table.csv"),
                LocalFilePreviewKind.Document to ("text/tab-separated-values" to "table.tsv"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "trace.log"),
                LocalFilePreviewKind.Document to ("application/xml" to "config.xml"),
                LocalFilePreviewKind.Document to ("text/yaml" to "deploy.yaml"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "Main.kt"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "app.ts"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "Dockerfile"),
            )
        supported.forEach { (expected, input) ->
            assertEquals(expected, localFilePreviewKind(input.first, input.second))
        }

        // Unpreviewable ephemeral files stay in SettingsSheet.
        val unsupported =
            listOf(
                "text/html" to "index.html",
                "application/octet-stream" to "blob.bin",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to
                    "report.docx",
            )
        unsupported.forEach { (mime, name) -> assertNull(localFilePreviewKind(mime, name)) }
    }

    @Test
    fun stagedDraftVideoOpensFullScreenPlayerAndReleasesPlayerWhenRemoved() =
        withFakeMediaPlayers { players ->
            val videoAttachment = stagedDraft(1, "demo.mp4", "video/mp4", 2048L)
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
                tapAttachment("demo.mp4")
                waitDesc("Play")
                tag("artifact_video_controls").assertIsDisplayed()
                tag("artifact_video_play_overlay", useUnmergedTree = true).assertIsDisplayed()
                text("Open with").assertDoesNotExist()
                assertEquals(0, players.created.size)

                desc("Play").performClick()
                waitIdle(5_000) { players.activeCount == 1 }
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
                waitIdle(5_000) { players.activeCount == 0 }
                assertTrue(activePlayer.released)
            }
        }

    @Test
    fun stagedDraftAudioOpensFullScreenPlayerHandlesFailureAndReleasesOnRemoval() =
        withFakeMediaPlayers { players ->
            val audioAttachment =
                stagedDraft(2, "voice-memo.m4a", "application/octet-stream", 1536L)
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
                tapAttachment("voice-memo.m4a")
                waitTag("artifact_audio_player")
                tag("artifact_preview_title").assertIsDisplayed()
                text("Audio", substring = true).assertIsDisplayed()
                text("Open with").assertDoesNotExist()

                desc("Play").performClick()
                waitIdle(5_000) { players.activeCount == 1 }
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
                waitIdle(5_000) { players.activeCount == 0 }
                assertTrue(activePlayer.released)

                // Removing the staged audio hides export actions and keeps unavailable state.
                compose.runOnIdle { attachmentsState.value = emptyList() }
                compose.waitForIdle()
                desc(str(UiR.string.chat_more_actions)).assertDoesNotExist()
            }
        }

    @Test
    fun stagedDraftMarkdownJsonAndCsvOpenFullScreenReaderAndShowUnavailableOnRemoval() {
        val mdAttachment = stagedDraft(3, "brief.md", "application/octet-stream")
        val jsonAttachment = stagedDraft(4, "config.json", "application/json", 32L)
        val csvAttachment = stagedDraft(5, "metrics.csv", "text/comma-separated-values", 24L)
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
            tapAttachment("brief.md")
            waitText("Release Notes")
            text("Body paragraph text.").assertIsDisplayed()
            text("# Release Notes").assertDoesNotExist()
            tag("artifact_preview_scope_title").assertTextEquals(str(R.string.chat_attachments))
            tag("artifact_preview_title").assertIsDisplayed()
            text("Open with").assertDoesNotExist()
            text("val line16 = 16", substring = true).assertExists()
            text("\uFFFC", substring = true).assertDoesNotExist()
            text("diagram.png", substring = true).assertExists()

            // Overflow exposes Open with, Save file, and Share file.
            desc(str(UiR.string.chat_more_actions)).performClick()
            text(str(MediaR.string.artifact_open_with)).assertIsDisplayed()
            text(str(MediaR.string.artifact_save)).assertIsDisplayed()
            text(str(MediaR.string.artifact_share_file)).assertIsDisplayed()
            closeDraftPreview(model)

            // JSON opens formatted reader card with Copy code and dismisses via toolbar Back.
            tapAttachment("config.json")
            waitTag("artifact_json_preview")
            text("JSON").assertIsDisplayed()
            text("\"status\": \"ok\"", substring = true).assertIsDisplayed()
            desc(str(UiR.string.conversation_code_copy)).performClick()
            assertClipboardText("{\n  \"status\": \"ok\"\n}")
            desc("Back").performClick()
            compose.waitForIdle()

            // CSV opens structured table reader with Copy table and flips to unavailable when
            // removed.
            tapAttachment("metrics.csv", scroll = true)
            waitTag("artifact_csv_table")
            listOf("CSV", "name", "score", "okou", "100").forEach { text(it).assertIsDisplayed() }
            desc(str(UiR.string.conversation_table_copy)).performClick()
            assertClipboardText("name\tscore\nokou\t100")
            compose.runOnIdle { attachmentsState.value = listOf(mdAttachment, jsonAttachment) }
            waitText(str(MediaR.string.artifact_preview_unavailable))
        }
    }

    @Test
    fun stagedDraftTsvRendersTableAndMalformedStructuredFilesFallBackToRawText() {
        val tsvAttachment = stagedDraft(81, "scores.tsv", "text/plain", 24L)
        val badJson = stagedDraft(82, "broken.json", "application/json", 20L)
        val raggedCsv = stagedDraft(83, "ragged.csv", "text/csv", 20L)
        val yamlConfig = stagedDraft(84, "deploy.yaml", "application/octet-stream", 28L)
        val binaryXml = stagedDraft(85, "binary.xml", "application/xml", 8L)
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
            tapAttachment("scores.tsv")
            waitTag("artifact_csv_table")
            listOf("TSV", "alice", "42").forEach { text(it).assertIsDisplayed() }
            closeDraftPreview(model)

            tapAttachment("broken.json")
            waitText("""{"broken":}""")
            tag("artifact_json_preview").assertDoesNotExist()
            closeDraftPreview(model)

            tapAttachment("ragged.csv", scroll = true)
            waitText("a,b\n1,2,3")
            tag("artifact_csv_table").assertDoesNotExist()
            closeDraftPreview(model)

            tapAttachment("deploy.yaml", scroll = true)
            waitTag("artifact_code_preview")
            text("YAML").assertIsDisplayed()
            text("service: okou", substring = true).assertIsDisplayed()
            closeDraftPreview(model)

            tapAttachment("binary.xml", scroll = true)
            waitText(str(MediaR.string.artifact_preview_unsupported))
            tag("artifact_open_with_button").assertIsDisplayed()
        }
    }

    @Test
    fun oversizedTextOpensTruncatedPreviewWhileUnpreviewableBinaryStaysInSettingsSheet() {
        val hugeSize = MAX_TEXT_BYTES + 20_000L
        val hugeText = stagedDraft(6, "huge.log", "text/plain", hugeSize)
        val binaryFile = stagedDraft(7, "bundle.bin", "application/octet-stream")
        val attachmentsState = mutableStateOf(listOf(hugeText, binaryFile))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                val prefix = "INFO startup line\n"
                val content = prefix + "a".repeat((hugeSize - prefix.length).toInt())
                model.writeStagedBytes(hugeText.key, content.encodeToByteArray())
                model.writeStagedBytes(binaryFile.key, byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
            },
        ) { model, _ ->
            tapAttachment("huge.log")
            waitTag("artifact_text_truncation_notice")
            tag("artifact_preview_title").assertIsDisplayed()
            text("INFO startup line", substring = true).assertIsDisplayed()
            closeDraftPreview(model)

            tapAttachment("bundle.bin")
            waitText("Open with")
            text("Save").assertIsDisplayed()
            tag("artifact_preview_title").assertDoesNotExist()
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
            tapAttachment("remote.mp4")
            waitIdle(5_000) { openedUploaded.size == 1 }
            tapAttachment("remote.mp3")
            waitIdle(5_000) { openedUploaded.size == 2 }
            tapAttachment("remote.txt", scroll = true)
            waitIdle(5_000) { openedUploaded.size == 3 }
            assertEquals(listOf(videoRef, audioRef, textRef), openedUploaded)
            assertNull(model.draftPreviewVisit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideLocalDocumentViewerSupportsExpandAndCollapseControls() {
        val textAttachment = stagedDraft(8, "wide-note.txt", "text/plain", 20L)
        val attachmentsState = mutableStateOf(listOf(textAttachment))
        val expandHost = WideDetailExpandHost()
        withDraftHost(
            attachmentsState,
            wide = true,
            expandHost = expandHost,
            prepareFiles = { it.writeStagedText(textAttachment.key, "Wide pane note body") },
        ) { model, _ ->
            tapAttachment("wide-note.txt")
            waitText("Wide pane note body")
            assertFalse(expandHost.expanded)

            val expandLabel = str(MediaR.string.artifact_preview_expand)
            val collapseLabel = str(MediaR.string.artifact_preview_collapse)
            desc(expandLabel).assertIsDisplayed().performClick()
            waitDesc(collapseLabel)
            assertTrue(expandHost.expanded)
            desc(collapseLabel).performClick()
            waitDesc(expandLabel)
            assertFalse(expandHost.expanded)
            desc("Back").performClick()
            compose.waitForIdle()
            assertNull(model.draftPreviewVisit)
        }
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

        fun verifyLoadingToReady(
            kind: LocalFilePreviewKind?,
            readyFile: File,
            unavailableText: String,
            waitLoading: () -> Unit,
            waitReady: () -> Unit,
            extraLoadingCheck: () -> Unit = {},
            checkMoreActionsReady: Boolean = true,
        ) {
            if (kind != null) {
                compose.runOnIdle {
                    kindState.value = kind
                    fileState.value = LocalFileState.Loading
                }
            }
            waitLoading()
            text(unavailableText).assertDoesNotExist()
            extraLoadingCheck()
            desc(moreActions).assertDoesNotExist()
            compose.runOnIdle { fileState.value = LocalFileState.Ready(readyFile) }
            waitReady()
            if (checkMoreActionsReady) desc(moreActions).assertIsDisplayed()
        }

        // PDF: loading suppresses unavailable error and hides export actions, then renders ready.
        verifyLoadingToReady(
            kind = null,
            readyFile = pdfFile,
            unavailableText = pdfUnavailable,
            waitLoading = { compose.waitForIdle() },
            waitReady = { waitTag("artifact_pdf_surface") },
        )

        // Video: loading suppresses unavailable error, ready enables Play, missing flips off-main.
        verifyLoadingToReady(
            kind = LocalFilePreviewKind.Video,
            readyFile = videoFile,
            unavailableText = videoUnavailable,
            waitLoading = { waitTag("artifact_video_controls") },
            waitReady = { waitDesc("Play") },
            extraLoadingCheck = { desc("Play").assertDoesNotExist() },
        )
        compose.runOnIdle { fileState.value = LocalFileState.Ready(missingVideoFile) }
        waitText(videoUnavailable)
        desc("Play").assertDoesNotExist()
        desc(moreActions).assertDoesNotExist()

        // Audio: loading keeps header without unavailable error, then renders ready.
        verifyLoadingToReady(
            kind = LocalFilePreviewKind.Audio,
            readyFile = audioFile,
            unavailableText = previewUnavailable,
            waitLoading = { waitTag("artifact_preview_title") },
            waitReady = { waitTag("artifact_audio_player") },
        )

        // Document: loading -> ready -> failed transitions cleanly.
        verifyLoadingToReady(
            kind = LocalFilePreviewKind.Document,
            readyFile = docFile,
            unavailableText = previewUnavailable,
            waitLoading = { waitTag("artifact_preview_title") },
            waitReady = { waitText("Loaded local text") },
            checkMoreActionsReady = false,
        )
        compose.runOnIdle { fileState.value = LocalFileState.Unavailable }
        waitText(previewUnavailable)
        desc(moreActions).assertDoesNotExist()
    }

    @Test
    fun stagedDraftOctetStreamImageJoinsGalleryAndExportsWithNormalizedMimeAndSanitizedName() {
        val octetImage = stagedDraft(9, "nested/shot.png", "application/octet-stream")
        val secondImage = stagedDraft(10, "second.png", "image/png")
        val attachmentsState = mutableStateOf(listOf(octetImage, secondImage))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                listOf(octetImage, secondImage).forEach {
                    writeTestPng(model.attachmentFile(it.key))
                }
            },
        ) { _, _ ->
            tapAttachment("nested/shot.png")
            compose.waitUntilExactlyOneExists(imageTransform("nested/shot.png"), 5_000)
            tag("artifact_preview_scope_title").assertTextEquals("Unsent images")
            tag("image_viewer_pager").assertExists()

            clickOverflowAction(
                MediaR.string.artifact_save_image,
                MediaR.string.artifact_image_actions,
            )
            assertCreateDocumentLaunch("image/png", "shot.png")
        }
    }

    @Test
    fun removingDraftImageFromOpenGalleryMarksOnlyRemovedPageUnavailable() {
        val first = stagedDraft(11, "first.png", "image/png")
        val second = stagedDraft(12, "second.png", "image/png")
        val attachmentsState = mutableStateOf(listOf(first, second))
        withDraftHost(
            attachmentsState,
            prepareFiles = { model ->
                listOf(first, second).forEach { writeTestPng(model.attachmentFile(it.key)) }
            },
        ) { _, _ ->
            tapAttachment("first.png")
            compose.waitUntilExactlyOneExists(imageTransform("first.png"), 5_000)
            val imageActions = str(MediaR.string.artifact_image_actions)
            val unavailableLabel = str(MediaR.string.artifact_image_unavailable)
            desc(imageActions).assertIsDisplayed()

            compose.runOnIdle { attachmentsState.value = listOf(second) }
            waitText(unavailableLabel)
            desc(imageActions).assertDoesNotExist()

            performCustomAction(
                hasContentDescription(unavailableLabel),
                str(MediaR.string.artifact_image_next_page),
            )
            compose.waitUntilExactlyOneExists(imageTransform("second.png"), 5_000)
            desc(imageActions).assertIsDisplayed()
        }
    }

    @Test
    fun localFileViewerReportsShareDeniedAndShareFailedViaSnackbarInsteadOfSaveBanner() {
        val docFile = tempTextFile("share-notes.txt", "Share body")
        val allowed = mutableStateOf(true)
        setViewerContent {
            LocalFileViewer(
                item =
                    docItem(
                        "share-doc",
                        "share-notes.txt",
                        "text/plain",
                        LocalFileState.Ready(docFile),
                    ),
                wide = false,
                onBack = {},
                canAccess = { allowed.value },
            )
        }

        val shareDenied = str(MediaR.string.artifact_share_denied)
        val shareFailed = str(MediaR.string.artifact_share_failed)
        val saveDenied = str(MediaR.string.artifact_save_denied)
        val saveFailed = str(MediaR.string.artifact_save_failed)

        waitText("Share body")

        // Revoking access after the tap reports share-specific denial via snackbar.
        desc(str(UiR.string.chat_more_actions)).performClick()
        text(str(MediaR.string.artifact_share_file)).performSemanticsAction(
            SemanticsActions.OnClick,
        ) { click ->
            assertTrue(click())
            allowed.value = false
        }
        waitText(shareDenied)
        tag("artifact_action_feedback").assertIsDisplayed()
        text(saveDenied).assertDoesNotExist()
        text(saveFailed).assertDoesNotExist()

        // Removing the backing file before copy reports share-specific failure via snackbar.
        compose.runOnIdle { allowed.value = true }
        assertTrue(docFile.delete())
        clickOverflowAction(MediaR.string.artifact_share_file)
        waitText(shareFailed)
        tag("artifact_action_feedback").assertIsDisplayed()
        text(shareDenied).assertDoesNotExist()
        text(saveDenied).assertDoesNotExist()
        text(saveFailed).assertDoesNotExist()
    }

    @Test
    fun localFileViewerDoesNotReplayShareFailureAfterPagingAwayAndBack() {
        val firstFile = File(temporary.root, "first-share.png").also(::writeTestPng)
        val secondFile = File(temporary.root, "second-share.png").also(::writeTestPng)
        val allowed = mutableStateOf(true)
        setViewerContent {
            LocalFileViewer(
                items =
                    listOf(
                        imageItem("first-image", "first-share.png", firstFile),
                        imageItem("second-image", "second-share.png", secondFile),
                    ),
                wide = false,
                onBack = {},
                canAccess = { allowed.value },
            )
        }

        val shareDenied = str(MediaR.string.artifact_share_denied)
        val first = imageTransform("first-share.png")
        val second = imageTransform("second-share.png")

        compose.waitUntilExactlyOneExists(first, 5_000)
        desc(str(MediaR.string.artifact_image_actions)).performClick()
        text(str(MediaR.string.artifact_share_image)).performSemanticsAction(
            SemanticsActions.OnClick,
        ) { click ->
            assertTrue(click())
            allowed.value = false
        }
        waitText(shareDenied)

        performCustomAction(first, str(MediaR.string.artifact_image_next_page))
        compose.waitUntilExactlyOneExists(second, 5_000)
        text(shareDenied).assertDoesNotExist()

        performCustomAction(second, str(MediaR.string.artifact_image_previous_page))
        compose.waitUntilExactlyOneExists(first, 5_000)
        compose.waitForIdle()
        text(shareDenied).assertDoesNotExist()
    }

    @Test
    fun localFileViewerSaveFailsWhenVerifiedFileBecomesUnavailableDuringPicker() {
        val docFile = tempTextFile("save-notes.txt", "Save body")
        val missingFile = File(temporary.root, "missing-save-notes.txt")
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(docFile))
        setViewerContent {
            LocalFileViewer(
                item =
                    docItem(
                        "save-doc",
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
        text(str(MediaR.string.artifact_saved)).assertDoesNotExist()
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
                    docItem(
                        "json-1",
                        "payload.json",
                        "application/octet-stream",
                        LocalFileState.Ready(jsonFile),
                        size = 32L,
                    )
                } else {
                    docItem(
                        "md-1",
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
                UiR.string.artifact_metadata,
                str(R.string.chat_attachment_type_text),
                Formatter.formatShortFileSize(compose.activity, 64L),
            )

        waitText("Brief")
        text(textSummary).assertIsDisplayed()
        clickOverflowAction(MediaR.string.artifact_save)
        val mdLaunch = assertCreateDocumentLaunch("text/markdown", "brief.md")
        dispatchActivityResult(mdLaunch.requestCode, Activity.RESULT_CANCELED)

        compose.runOnIdle { showJson.value = true }
        waitTag("artifact_json_preview")
        text("\"ok\": true", substring = true).assertIsDisplayed()
        clickOverflowAction(MediaR.string.artifact_save)
        assertCreateDocumentLaunch("application/json", "payload.json")
    }

    @Test
    fun localMarkdownViewerOpensExternalLinksAndCopiesCodeWithFeedback() {
        val mdFile =
            tempTextFile(
                "links.md",
                """
                [Billing](https://app.okou.ai/settings/workspace)

                [Docs](https://example.com/guide)

                [Email](mailto:hi@example.com)

                [Thread](/chats/10000000-1000-4000-8000-000000000001)

                ```kotlin
                val greeting = "hello"
                ```
                """
                    .trimIndent(),
            )
        val openedInApp = mutableListOf<Pair<HttpUrl, String>>()
        val opener =
            AuthenticatedWebOpener(
                canOpen = { it.host == "app.okou.ai" },
                open = { target, title -> openedInApp += target to title },
            )
        setViewerContent(LocalAuthenticatedWebOpener provides opener) {
            LocalFileViewer(
                item =
                    docItem(
                        "md-links",
                        "links.md",
                        "text/markdown",
                        LocalFileState.Ready(mdFile),
                    ),
                wide = false,
                onBack = {},
            )
        }

        waitText("Docs")

        text("Billing").performFirstLinkClick()
        assertEquals(
            listOf("https://app.okou.ai/settings/workspace".toHttpUrl() to ""),
            openedInApp,
        )
        assertNull(shadowOf(compose.activity).nextStartedActivity)

        text("Docs").performFirstLinkClick()
        val webIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, webIntent.action)
        assertEquals("https://example.com/guide", webIntent.dataString)
        assertTrue(webIntent.hasExtra(CustomTabsIntent.EXTRA_SESSION))

        text("Email").performFirstLinkClick()
        val mailIntent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_SENDTO, mailIntent.action)
        assertEquals("mailto:hi@example.com", mailIntent.dataString)

        text("Thread", substring = true).performFirstLinkClick()
        waitText(str(R.string.conversation_link_unavailable))

        desc(str(UiR.string.conversation_code_copy)).assertIsDisplayed().performClick()
        assertClipboardText("val greeting = \"hello\"\n")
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
                        imageItem("next-image", "next.png", imageFile),
                    ),
                wide = false,
                onBack = {},
            )
        }

        waitText(str(ArtifactsR.string.artifact_pdf_password_title))
        tag("image_viewer_pager").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.ScrollBy))

        text("Cancel").performClick()
        waitTag("artifact_pdf_unlock_button")
        tag("image_viewer_pager").assert(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy))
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
        releaseLatches(releaseCheck) {
            setViewerContent {
                LocalFileViewer(
                    item =
                        docItem(
                            "slow-unreadable",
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
            desc(moreActions).assertDoesNotExist()
            text(previewUnavailable).assertDoesNotExist()

            releaseCheck.countDown()
            waitText(previewUnavailable)
            desc(moreActions).assertDoesNotExist()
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
        releaseLatches(releaseCheck) {
            restoration.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme {
                        LocalFileViewer(
                            item =
                                docItem(
                                    "restored-doc",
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
            desc(moreActions).performClick()
            waitText(saveLabel)
            text(saveLabel).performClick()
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
        }
    }

    private fun str(resId: Int): String = compose.activity.getString(resId)

    private fun waitText(label: String) = waitExists(hasText(label), 5_000)

    private fun tapAttachment(name: String, scroll: Boolean = false) {
        if (scroll) tag("chat-draft-attachments").performScrollToNode(hasContentDescription(name))
        desc(name).performClick()
    }

    private fun closeDraftPreview(model: ChatComposerModel) {
        compose.runOnIdle { model.showDraftPreview(null) }
        compose.waitForIdle()
    }

    private fun assertClipboardText(expected: String) {
        val clipboard =
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        waitIdle(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
    }

    private fun imageTransform(description: String): SemanticsMatcher =
        hasTestTag("artifact_image_transform") and hasContentDescription(description)

    private fun stagedDraft(
        index: Int,
        filename: String,
        contentType: String,
        size: Long = 64L,
    ) =
        DraftChatAttachment(
            key = "20000000-1000-4000-8000-%012d".format(index),
            filename = filename,
            contentType = contentType,
            size = size,
            staged = true,
        )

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

    private fun docItem(
        accessKey: String,
        filename: String,
        contentType: String,
        file: LocalFileState,
        size: Long = (file as? LocalFileState.Ready)?.file?.length() ?: 64L,
    ) = previewItem(accessKey, LocalFilePreviewKind.Document, filename, contentType, file, size)

    private fun imageItem(accessKey: String, filename: String, file: File) =
        previewItem(
            accessKey,
            LocalFilePreviewKind.Image,
            filename,
            "image/png",
            LocalFileState.Ready(file),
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
        desc(str(menuRes)).performClick()
        text(str(actionRes)).performClick()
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
        target.writeBytes(testPngBytes())
    }

    private fun withDraftHost(
        attachmentsState: MutableState<List<DraftChatAttachment>>,
        wide: Boolean = false,
        expandHost: WideDetailExpandHost? = null,
        prepareFiles: (ChatComposerModel) -> Unit = {},
        block: (ChatComposerModel, MutableList<ChatAttachmentReference>) -> Unit,
    ) {
        val openedUploaded = mutableListOf<ChatAttachmentReference>()
        withDraftComposer(
            compose.activity,
            temporary.root,
            EditableComposerDraft(attachments = attachmentsState.value),
        ) { model ->
            val target = ComposerTarget()
            prepareFiles(model)
            setViewerContent(LocalWideDetailExpandHost provides expandHost) {
                DraftAttachmentPreviewHost(
                    model = model,
                    attachments = attachmentsState.value,
                    openUploaded = { openedUploaded.add(it) },
                    previewTarget = target,
                    wide = wide,
                )
            }
            block(model, openedUploaded)
        }
    }
}
