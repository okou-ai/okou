package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.ComposerApiFixture
import ai.okou.android.FakeMediaPlayer
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalWideDetailExpandHost
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.WideDetailExpandHost
import ai.okou.android.artifacts.FakePdfDocumentHandle
import ai.okou.android.artifacts.LocalFilePreviewItem
import ai.okou.android.artifacts.LocalFilePreviewKind
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.LocalPdfDocumentOpener
import ai.okou.android.artifacts.LocalPdfPasswordUnlockSupported
import ai.okou.android.artifacts.MAX_TEXT_BYTES
import ai.okou.android.artifacts.PdfDocumentOpener
import ai.okou.android.artifacts.attachRobolectricDisplay
import ai.okou.android.artifacts.normalizeExportMediaType
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.clipboardManager
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.own
import ai.okou.android.releaseLatches
import ai.okou.android.runWithCleanups
import ai.okou.android.tag
import ai.okou.android.testPngBytes
import ai.okou.android.text
import ai.okou.android.waitDesc
import ai.okou.android.waitExists
import ai.okou.android.waitGone
import ai.okou.android.waitIdle
import ai.okou.android.waitTag
import ai.okou.android.web.AuthenticatedWebOpener
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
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
import org.robolectric.shadows.ShadowDialog

internal fun withDraftComposer(
    context: Context,
    root: File,
    draft: EditableComposerDraft = EditableComposerDraft(),
    wrapService: (ChatComposerService) -> ChatComposerService = { it },
    block: (ChatComposerModel) -> Unit,
) {
    val fixture = ComposerApiFixture()
    var journal: ComposerJournalStore? = null
    val viewModels = ViewModelStore()
    runWithCleanups(
        { viewModels.clear() },
        { journal?.let { runBlocking { it.close() } } },
        { fixture.close() },
    ) {
        val store = ComposerJournalStore(context, root).also { journal = it }
        // Seed the tested attachment into the journal so ChatComposerOwner.restoreJournal()
        // retains its cache file when pruning unreferenced attachment files.
        assertEquals(
            ComposerCommit.Committed,
            runBlocking {
                store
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
                    store,
                    fixture.identity,
                    { true },
                    {},
                    {},
                ),
            )
        block(model)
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
    fun stagedDraftVideoOpensFullScreenPlayerAndReleasesPlayerWhenRemoved() =
        withFakeMediaPlayers { players ->
            val videoAttachment = stagedDraft(1, "demo.mp4", "video/mp4", 2048L)
            var videoFile: File? = null
            withDraftHost(
                videoAttachment,
                prepareFiles = { model ->
                    videoFile =
                        model.writeStagedBytes(
                            videoAttachment.key,
                            byteArrayOf(0x00, 0x00, 0x00, 0x18),
                        )
                },
            ) {
                tapAttachment("demo.mp4")
                waitDesc("Play")
                assertDisplayed(
                    tag("artifact_video_controls"),
                    tag("artifact_video_play_overlay", useUnmergedTree = true),
                )
                text("Open with").assertDoesNotExist()
                assertEquals(0, players.created.size)
                val activePlayer = assertActiveMediaPlayer(players, true, videoFile)
                // Removing the staged attachment releases ExoPlayer and shows unavailable.
                setAttachments()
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
            var audioFile: File? = null
            withDraftHost(
                audioAttachment,
                prepareFiles = { model ->
                    audioFile =
                        model.writeStagedBytes(
                            audioAttachment.key,
                            byteArrayOf(0x01, 0x02, 0x03, 0x04),
                        )
                },
            ) {
                tapAttachment("voice-memo.m4a")
                waitTag("artifact_audio_player")
                tag("artifact_preview_title").assertIsDisplayed()
                text("Open with").assertDoesNotExist()
                val activePlayer = assertActiveMediaPlayer(players, false, audioFile)
                // Playback failure renders unavailable state in place.
                compose.runOnIdle { activePlayer.emitGenericError() }
                waitText(str(MediaR.string.artifact_preview_unavailable))
                waitIdle(5_000) { players.activeCount == 0 }
                assertTrue(activePlayer.released)
                // Removing the staged audio hides export actions and keeps unavailable state.
                setAttachments()
                compose.waitForIdle()
                desc(str(UiR.string.chat_more_actions)).assertDoesNotExist()
            }
        }

    @Test
    fun stagedDraftMarkdownJsonAndCsvOpenFullScreenReaderAndShowUnavailableOnRemoval() {
        val mdAttachment = stagedDraft(3, "brief.md", "application/octet-stream")
        val jsonAttachment = stagedDraft(4, "config.json", "application/json", 32L)
        val csvAttachment = stagedDraft(5, "metrics.csv", "text/comma-separated-values", 24L)
        withDraftHost(
            mdAttachment,
            jsonAttachment,
            csvAttachment,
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
        ) {
            // Markdown renders parsed heading without raw '#' syntax.
            openAndClose("brief.md") {
                waitText("Release Notes")
                text("Body paragraph text.").assertIsDisplayed()
                tag("artifact_preview_title").assertTextEquals("brief.md")
                assertMissing(
                    text("# Release Notes"),
                    text("Open with"),
                    text("\uFFFC", substring = true),
                )
                text("val line16 = 16", substring = true).assertExists()
                text("diagram.png", substring = true).assertExists()
                // Share stands in the bar; the menu holds Open with and Save file.
                desc(str(MediaR.string.artifact_share_file)).assertIsDisplayed()
                desc(str(UiR.string.chat_more_actions)).performClick()
                assertDisplayed(
                    text(str(MediaR.string.artifact_open_with)),
                    text(str(MediaR.string.artifact_save)),
                )
            }
            // JSON opens formatted reader card with Copy code and dismisses via toolbar Back.
            tapAttachment("config.json")
            waitTag("artifact_json_preview")
            assertDisplayed(text("JSON"), text("\"status\": \"ok\"", substring = true))
            desc(str(UiR.string.conversation_code_copy)).performClick()
            assertClipboardText("{\n  \"status\": \"ok\"\n}")
            desc("Back").performClick()
            compose.waitForIdle()
            // CSV opens structured table reader with Copy table and flips to unavailable when
            // removed.
            tapAttachment("metrics.csv", scroll = true)
            waitTag("artifact_csv_table")
            assertDisplayed(text("CSV"), text("name"), text("score"), text("okou"), text("100"))
            desc(str(UiR.string.conversation_table_copy)).performClick()
            assertClipboardText("name\tscore\nokou\t100")
            setAttachments(mdAttachment, jsonAttachment)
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
        withDraftHost(
            tsvAttachment,
            badJson,
            raggedCsv,
            yamlConfig,
            binaryXml,
            prepareFiles = { model ->
                model.writeStagedText(tsvAttachment.key, "user\tpoints\nalice\t42")
                model.writeStagedText(badJson.key, """{"broken":}""")
                model.writeStagedText(raggedCsv.key, "a,b\n1,2,3")
                model.writeStagedText(yamlConfig.key, "service: okou\nreplicas: 3\n")
                model.writeStagedBytes(binaryXml.key, byteArrayOf(0x03, 0x00, 0x08, 0x00))
            },
        ) {
            openAndClose("scores.tsv") {
                waitTag("artifact_csv_table")
                assertDisplayed(text("TSV"), text("alice"), text("42"))
            }
            openAndClose("broken.json") {
                waitText("""{"broken":}""")
                tag("artifact_json_preview").assertDoesNotExist()
            }
            openAndClose("ragged.csv", scroll = true) {
                waitText("a,b\n1,2,3")
                tag("artifact_csv_table").assertDoesNotExist()
            }
            openAndClose("deploy.yaml", scroll = true) {
                waitTag("artifact_code_preview")
                assertDisplayed(text("YAML"), text("service: okou", substring = true))
            }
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
        withDraftHost(
            hugeText,
            binaryFile,
            prepareFiles = { model ->
                val prefix = "INFO startup line\n"
                val content = prefix + "a".repeat((hugeSize - prefix.length).toInt())
                model.writeStagedBytes(hugeText.key, content.encodeToByteArray())
                model.writeStagedBytes(binaryFile.key, byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
            },
        ) {
            openAndClose("huge.log") {
                waitTag("artifact_text_truncation_notice")
                assertDisplayed(
                    tag("artifact_preview_title"),
                    text("INFO startup line", substring = true),
                )
            }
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
        withDraftHost(
            videoRef.restoredAttachment(),
            audioRef.restoredAttachment(),
            textRef.restoredAttachment(),
        ) {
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
        val expandHost = WideDetailExpandHost()
        withDraftHost(
            textAttachment,
            wide = true,
            expandHost = expandHost,
            prepareFiles = { it.writeStagedText(textAttachment.key, "Wide pane note body") },
        ) {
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
        setLocalViewer(LocalPdfDocumentOpener provides opener) {
            val kind = kindState.value
            val (filename, contentType) =
                when (kind) {
                    LocalFilePreviewKind.Pdf -> "deck.pdf" to "application/pdf"
                    LocalFilePreviewKind.Video -> "clip.mp4" to "video/mp4"
                    LocalFilePreviewKind.Audio -> "clip.m4a" to "audio/mp4"
                    else -> "notes.txt" to "text/plain"
                }
            previewItem(
                "load-${kind.name}",
                kind,
                filename,
                contentType,
                fileState.value,
                size = 64L,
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
        assertMissing(desc("Play"), desc(moreActions))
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
        withDraftHost(
            octetImage,
            secondImage,
            prepareFiles = { model ->
                listOf(octetImage, secondImage).forEach {
                    writeTestPng(model.attachmentFile(it.key))
                }
            },
        ) {
            tapAttachment("nested/shot.png")
            waitImage("nested/shot.png")
            tag("artifact_preview_title").assertTextEquals("nested/shot.png")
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
        withDraftHost(
            first,
            second,
            prepareFiles = { model ->
                listOf(first, second).forEach { writeTestPng(model.attachmentFile(it.key)) }
            },
        ) {
            tapAttachment("first.png")
            waitImage("first.png")
            val imageActions = str(MediaR.string.artifact_image_actions)
            val unavailableLabel = str(MediaR.string.artifact_image_unavailable)
            desc(imageActions).assertIsDisplayed()
            setAttachments(second)
            waitText(unavailableLabel)
            desc(imageActions).assertDoesNotExist()
            performCustomAction(
                hasContentDescription(unavailableLabel),
                str(MediaR.string.artifact_image_next_page),
            )
            waitImage("second.png")
            desc(imageActions).assertIsDisplayed()
        }
    }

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
        assertMissing(text(saveDenied), text(saveFailed))
        // Removing the backing file before copy reports share-specific failure via snackbar.
        compose.runOnIdle { allowed.value = true }
        assertTrue(docFile.delete())
        desc(str(MediaR.string.artifact_share_file)).performClick()
        waitText(shareFailed)
        tag("artifact_action_feedback").assertIsDisplayed()
        assertMissing(text(shareDenied), text(saveDenied), text(saveFailed))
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
        compose.waitForIdle()
        text(shareDenied).assertDoesNotExist()
    }

    @Test
    fun localFileViewerSaveFailsWhenVerifiedFileBecomesUnavailableDuringPicker() {
        val docFile = tempTextFile("save-notes.txt", "Save body")
        val missingFile = File(temporary.root, "missing-save-notes.txt")
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(docFile))
        setLocalViewer {
            docItem("save-doc", "save-notes.txt", fileState.value, size = docFile.length())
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
        setLocalViewer {
            if (showJson.value) {
                docItem("json-1", "payload.json", jsonFile, "application/octet-stream", 32L)
            } else {
                docItem("md-1", "brief.md", mdFile, "application/octet-stream", 64L)
            }
        }
        val textSummary =
            compose.activity.getString(
                UiR.string.okou_metadata,
                str(R.string.chat_attachment_type_text),
                Formatter.formatShortFileSize(compose.activity, 64L),
            )
        waitText("Brief")
        clickOverflowAction(ArtifactsR.string.artifact_details)
        waitText(textSummary)
        compose.runOnIdle {
            val sheet = checkNotNull(ShadowDialog.getLatestDialog())
            (sheet as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        waitGone(hasText(textSummary), 5_000)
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
        setLocalViewer(LocalAuthenticatedWebOpener provides opener) {
            docItem("md-links", "links.md", mdFile, "text/markdown")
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
        val imageFile = tempPngFile("next.png")
        val opener = PdfDocumentOpener { _, _, _ -> throw PdfPasswordException("Locked") }
        attachRobolectricDisplay(compose.activity)
        setLocalViewer(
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
            LocalPdfDocumentOpener provides opener,
            LocalPdfPasswordUnlockSupported provides true,
        )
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
            setLocalViewer {
                docItem("slow-unreadable", "disappeared-note.txt", unreadableFile, size = 32L)
            }
            compose.waitUntil(5_000) { checkStarted.count == 0L }
            compose.waitForIdle()
            assertMissing(desc(moreActions), text(previewUnavailable))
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
            setLocalViewer(restoration = restoration) {
                docItem(
                    "restored-doc",
                    "restored-note.txt",
                    stagedFile,
                    size = backingFile.length(),
                )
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
        val clipboard = compose.activity.clipboardManager()
        waitIdle(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
    }

    private fun waitImage(description: String): SemanticsMatcher =
        (hasTestTag("artifact_image_transform") and hasContentDescription(description)).also {
            waitExists(it, 5_000)
        }

    private fun assertActiveMediaPlayer(
        players: FakeMediaPlayerRegistry,
        expectedVideo: Boolean,
        expectedFile: File?,
    ): FakeMediaPlayer {
        desc("Play").performClick()
        waitIdle(5_000) { players.activeCount == 1 }
        return checkNotNull(compose.runOnIdle { players.current }).also { player ->
            assertEquals(expectedVideo, player.video)
            assertEquals(
                Uri.fromFile(checkNotNull(expectedFile)).toString(),
                player.currentUriString,
            )
            assertNull(player.currentCacheKey)
        }
    }

    private fun stagedDraft(index: Int, filename: String, contentType: String, size: Long = 64L) =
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

    private fun tempPngFile(name: String): File = File(temporary.root, name).also(::writeTestPng)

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
        file: LocalFileState,
        contentType: String = "text/plain",
        size: Long = (file as? LocalFileState.Ready)?.file?.length() ?: 64L,
    ) = previewItem(accessKey, LocalFilePreviewKind.Document, filename, contentType, file, size)

    private fun docItem(
        accessKey: String,
        filename: String,
        file: File,
        contentType: String = "text/plain",
        size: Long = file.length(),
    ) = docItem(accessKey, filename, LocalFileState.Ready(file), contentType, size)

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

    private fun clickOverflowAction(actionRes: Int, menuRes: Int = UiR.string.chat_more_actions) {
        desc(str(menuRes)).performClick()
        text(str(actionRes)).performClick()
    }

    private fun clickShareAndRevoke(shareRes: Int, allowed: MutableState<Boolean>) {
        desc(str(shareRes)).performSemanticsAction(SemanticsActions.OnClick) { click ->
            assertTrue(click())
            allowed.value = false
        }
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

    private inner class DraftHostScope(
        val model: ChatComposerModel,
        val attachments: MutableState<List<DraftChatAttachment>>,
        val openedUploaded: MutableList<ChatAttachmentReference>,
    ) {
        fun setAttachments(vararg items: DraftChatAttachment) = compose.runOnIdle {
            attachments.value = items.toList()
        }

        fun openAndClose(name: String, scroll: Boolean = false, verify: () -> Unit) {
            tapAttachment(name, scroll = scroll)
            verify()
            closeDraftPreview(model)
        }
    }

    private fun withDraftHost(
        vararg initial: DraftChatAttachment,
        wide: Boolean = false,
        expandHost: WideDetailExpandHost? = null,
        prepareFiles: (ChatComposerModel) -> Unit = {},
        block: DraftHostScope.() -> Unit,
    ) {
        val attachments = mutableStateOf(initial.toList())
        val openedUploaded = mutableListOf<ChatAttachmentReference>()
        withDraftComposer(
            compose.activity,
            temporary.root,
            EditableComposerDraft(attachments = attachments.value),
        ) { model ->
            val target = ComposerTarget()
            prepareFiles(model)
            setViewerContent(LocalWideDetailExpandHost provides expandHost) {
                DraftAttachmentPreviewHost(
                    model = model,
                    attachments = attachments.value,
                    openUploaded = { openedUploaded.add(it) },
                    previewTarget = target,
                    wide = wide,
                )
            }
            DraftHostScope(model, attachments, openedUploaded).block()
        }
    }
}
