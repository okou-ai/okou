package ai.okou.android.chat

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.ChatArtifactSequence
import ai.okou.android.artifacts.FakePdfDocumentHandle
import ai.okou.android.artifacts.LocalFilePreviewItem
import ai.okou.android.artifacts.LocalFilePreviewKind
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.LocalPdfDocumentOpener
import ai.okou.android.artifacts.LocalPdfPasswordUnlockSupported
import ai.okou.android.artifacts.PdfDocumentOpener
import ai.okou.android.artifacts.PdfViewerPage
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.attachRobolectricDisplay
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.rememberArtifactPreviewActions
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.jsonResponse
import ai.okou.android.node
import ai.okou.android.setOkouContent
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitExists
import ai.okou.android.waitIdle
import ai.okou.android.waitTag
import ai.okou.android.withViewModel
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.pdf.PdfPasswordException
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class PackageOpenConfirmationTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    private val openWithLabel
        get() = str(MediaR.string.artifact_open_with)

    private val packageTitle
        get() = str(MediaR.string.artifact_open_package_title)

    private val packageConfirm
        get() = str(MediaR.string.artifact_open_package_confirm)

    private val cancelLabel
        get() = str(UiR.string.settings_cancel)

    private fun triggerOpenPackagePrompt(assertEnabled: Boolean = false) {
        val button = text(openWithLabel)
        if (assertEnabled) button.assertIsEnabled()
        button.performClick()
        waitText(packageTitle)
    }

    @Test
    fun chatAttachmentFilePreviewPromptsBeforeOpeningApkAndCancelsCleanly() {
        val apkFile =
            cacheFile("release.apk", "apk-data".toByteArray(), subdir = "chat-attachments")
        val replacementApk =
            cacheFile("release-v2.apk", "apk-v2".toByteArray(), subdir = "chat-attachments")
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(apkFile))
        withCacheFiles(apkFile, replacementApk) {
            mountChatAttachmentPreview("release.apk", apkFile.length()) { fileState.value }
            triggerOpenPackagePrompt(assertEnabled = true)
            text(str(MediaR.string.artifact_open_package_message, "release.apk"))
                .assertIsDisplayed()
            text(cancelLabel).performClick()
            assertMissing(text(packageTitle))
            assertNoLaunch()
            // Replacing the backing file at the same display name dismisses the pending prompt.
            triggerOpenPackagePrompt(assertEnabled = true)
            compose.runOnIdle { fileState.value = LocalFileState.Ready(replacementApk) }
            assertMissing(text(packageTitle))
            assertNoLaunch()
            triggerOpenPackagePrompt(assertEnabled = true)
            text(packageConfirm).performClick()
            assertReadOnlyViewIntent(
                awaitLaunchedIntent(),
                expectedMime = "application/vnd.android.package-archive",
                expectedLabel = "release.apk",
                expectedScheme = "content",
            )
        }
    }

    @Test
    fun chatAttachmentFilePreviewOpensNonPackageOfficeFileDirectlyWithConcreteMimeAndClipData() {
        val docxFile =
            cacheFile(
                "report.docx",
                "PK\u0003\u0004docx".toByteArray(),
                subdir = "chat-attachments",
            )
        withCacheFiles(docxFile) {
            mountChatAttachmentPreview("report.docx", docxFile.length()) {
                LocalFileState.Ready(docxFile)
            }
            text(openWithLabel).performClick()
            assertMissing(text(packageTitle))
            assertReadOnlyViewIntent(
                awaitLaunchedIntent(),
                expectedMime =
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                expectedLabel = "report.docx",
            )
        }
    }

    @Test
    fun localFileViewerPromptsForPackageMimeAndRespectsCancelAndAccessRevocation() {
        val file = cacheFile("disguised-package.txt", "package payload".toByteArray())
        val canAccessState = mutableStateOf(true)
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(file))
        withCacheFiles(file) {
            mountInteractive {
                LocalFileViewer(
                    item =
                        LocalFilePreviewItem(
                            accessKey = "pkg-local",
                            kind = LocalFilePreviewKind.Document,
                            filename = "disguised-package.txt",
                            contentType = "application/vnd.android.package-archive\u0000",
                            size = file.length(),
                            file = fileState.value,
                        ),
                    wide = false,
                    onBack = {},
                    canAccess = { canAccessState.value },
                )
            }
            val cache = File(compose.activity.cacheDir, "artifact-shares")
            val beforeCopies = cache.list()?.toSet().orEmpty()
            val moreControl =
                hasContentDescription(str(UiR.string.chat_more_actions)) and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
            fun openOverflowPackagePrompt() {
                waitExists(moreControl, 5_000)
                node(moreControl).performClick()
                waitText(openWithLabel)
                text(openWithLabel).performClick()
                waitText(packageTitle)
            }
            // Cancel aborts without staging or launching ACTION_VIEW.
            openOverflowPackagePrompt()
            text(cancelLabel).performClick()
            assertMissing(text(packageTitle))
            assertNoLaunch()
            assertEquals(beforeCopies, cache.list()?.toSet().orEmpty())
            // Revoking access disables confirmation so the handoff cannot proceed.
            openOverflowPackagePrompt()
            compose.runOnIdle { canAccessState.value = false }
            text(packageConfirm).assertIsNotEnabled()
            text(cancelLabel).performClick()
            compose.waitForIdle()
            assertNoLaunch()
            compose.runOnIdle { canAccessState.value = true }
            // Revoking file availability while dialog is visible dismisses it immediately.
            openOverflowPackagePrompt()
            compose.runOnIdle { fileState.value = LocalFileState.Unavailable }
            assertMissing(text(packageTitle), node(moreControl))
            assertNoLaunch()
            // Restoring file and confirming launches ACTION_VIEW with package-archive MIME.
            compose.runOnIdle { fileState.value = LocalFileState.Ready(file) }
            openOverflowPackagePrompt()
            text(packageConfirm).performClick()
            assertReadOnlyViewIntent(
                awaitLaunchedIntent(),
                expectedMime = "application/vnd.android.package-archive",
                expectedLabel = "disguised-package.txt",
            )
        }
    }

    @Test
    fun mailPartPreviewRoutesApkAttachmentThroughConfirmationPrompt() {
        val attachment =
            MailDraftAttachment("ci-build.apk", "application/octet-stream", 8L, "att-apk")
        withMailPartPreview(
            id = "10000000-0000-4000-8000-000000000099",
            attachment = attachment,
            downloadPart = { it.writeBytes("mail-apk".toByteArray()) },
        ) {
            waitText(openWithLabel)
            triggerOpenPackagePrompt()
            text(str(MediaR.string.artifact_open_package_message, "ci-build.apk"))
                .assertIsDisplayed()
            text(cancelLabel).performClick()
            compose.waitForIdle()
            assertNoLaunch()
            triggerOpenPackagePrompt()
            text(packageConfirm).performClick()
            assertReadOnlyViewIntent(
                awaitLaunchedIntent(),
                expectedMime = "application/vnd.android.package-archive",
                expectedLabel = "ci-build.apk",
                expectedAuthority = "${compose.activity.packageName}.artifact-shares",
            )
        }
    }

    @Test
    fun mailPartPreviewOpenWithStagesCopyThatSurvivesSheetDismissal() {
        var downloadedFile: File? = null
        val attachment =
            MailDraftAttachment("brief.docx", "application/octet-stream", 17L, "att-docx")
        withMailPartPreview(
            id = "10000000-0000-4000-8000-000000000100",
            attachment = attachment,
            downloadPart = { file ->
                downloadedFile = file
                file.writeBytes("mail-staged-bytes".toByteArray())
            },
        ) {
            waitText(openWithLabel)
            text(openWithLabel).performClick()
            val uri = checkNotNull(awaitLaunchedIntent().data)
            assertEquals("${compose.activity.packageName}.artifact-shares", uri.authority)
            // Closing the preview sheet deletes MailPartPreview's temp file; the staged copy stays
            // readable.
            compose.runOnIdle {
                val sheet = checkNotNull(ShadowDialog.getLatestDialog())
                (sheet as ComponentDialog).onBackPressedDispatcher.onBackPressed()
            }
            waitIdle(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                downloadedFile?.exists() == false
            }
            val bytes =
                checkNotNull(compose.activity.contentResolver.openInputStream(uri)).use {
                    it.readBytes()
                }
            assertEquals("mail-staged-bytes", bytes.decodeToString())
        }
    }

    @Test
    fun chatAttachmentFilePreviewReportsPrepareFailureAsOpenFailedInsteadOfDenied() {
        val missingFile = File(compose.activity.cacheDir, "missing-attachment.bin")
        missingFile.delete()
        mountChatAttachmentPreview("missing-attachment.bin", 12L) {
            LocalFileState.Ready(missingFile)
        }
        text(openWithLabel).assertIsEnabled().performClick()
        waitText(str(MediaR.string.artifact_open_failed))
        assertMissing(text(str(MediaR.string.artifact_open_denied)))
        assertNoLaunch()
    }

    @Test
    fun chatMessageAttachmentsRoutesPdfWithLocalFileAndPdfSummary() {
        val localPdf = temporary.newFile("sent-report.pdf").apply { writeText("%PDF-sent") }
        val pdfAttachment =
            ChatAttachmentReference(
                id = "att-pdf-1",
                filename = "Quarterly.pdf",
                contentType = "application/octet-stream",
                size = 2048L,
            )
        val imageAttachment =
            ChatAttachmentReference(
                id = "att-img-1",
                filename = "cover.png",
                contentType = "image/png",
                size = 1024L,
            )
        var openedVisit: ArtifactPreviewVisit? = null
        val actions =
            ChatArtifactActions(
                threadId = "thread-1",
                images = null,
                open = { _, _ -> error("Expected sequence visit") },
                openPreview = { visit, _ -> openedVisit = visit },
                restoreKey = null,
                restored = {},
            )
        compose.setOkouContent {
            ChatMessageAttachments(
                messageId = "msg-1",
                attachments = listOf(imageAttachment, pdfAttachment),
                actions = actions,
                localFiles = mapOf(pdfAttachment.id to localPdf),
            )
        }
        assertDisplayed(text("Quarterly.pdf"), text("PDF", substring = true))
        text("Quarterly.pdf").performClick()
        compose.waitForIdle()
        val visit = checkNotNull(openedVisit)
        assertEquals(2, visit.entries.size)
        assertEquals(1, visit.selectedIndex)
        val pdfEntry = visit.entries[1]
        assertEquals(pdfAttachment.attachmentPreviewId(), pdfEntry.source)
        assertEquals(ArtifactKind.Pdf, pdfEntry.item?.kind)
        assertTrue(pdfEntry.isPdf)
        assertEquals(localPdf, pdfEntry.localFile)
        assertFalse(visit.consumeInitialAutoPlay(1))
    }

    @Test
    fun stagedDraftPdfOpensFullScreenViewerAndShowsUnavailableWhenRemoved() {
        val openedUploaded = mutableListOf<ChatAttachmentReference>()
        val openedHandle = FakePdfDocumentHandle()
        var openedUri: Uri? = null
        val opener = PdfDocumentOpener { _, uri, _ ->
            openedUri = uri
            openedHandle.document
        }
        val pdfAttachment =
            DraftChatAttachment(
                key = "10000000-1000-4000-8000-000000000101",
                filename = "Proposal.pdf",
                contentType = "application/octet-stream",
                size = 4096L,
                staged = true,
                reference =
                    ChatAttachmentReference(
                        "file-pdf-ref",
                        "Proposal.pdf",
                        "application/octet-stream",
                        4096L,
                    ),
            )
        val attachmentsState = mutableStateOf(listOf(pdfAttachment))
        withDraftComposer(
            compose.activity,
            temporary.root,
            EditableComposerDraft(attachments = attachmentsState.value),
        ) { model ->
            val pdfFile = model.writeStagedText(pdfAttachment.key, "%PDF-draft")
            attachRobolectricDisplay(compose.activity)
            mountDraftAttachments(
                model = model,
                attachments = { attachmentsState.value },
                opener = opener,
                openUploaded = { openedUploaded.add(it) },
                previewTarget = ComposerTarget(),
            )
            // 1. Draft PDF card says its size, as on iOS, and opens native viewer directly from
            // staged file.
            desc("Proposal.pdf")
                .assert(
                    SemanticsMatcher("stateDescription is the size") { node ->
                        node.config.getOrNull(SemanticsProperties.StateDescription) ==
                            Formatter.formatShortFileSize(compose.activity, 4096L)
                    },
                )
                .performClick()
            waitTag("artifact_pdf_surface", 5_000)
            assertEquals(Uri.fromFile(pdfFile), openedUri)
            assertTrue(openedUploaded.isEmpty())
            assertMissing(text("Open with"))
            // 2. Removing the staged PDF while viewer is open closes PdfDocument and shows
            // unavailable.
            compose.runOnIdle { attachmentsState.value = emptyList() }
            waitText("PDF unavailable")
            assertTrue("Expected draft PdfDocument closed when removed", openedHandle.closed.get())
        }
    }

    @Test
    fun restoredServerOnlyDraftPdfRoutesToUploadedArtifactPreview() {
        val openedUploaded = mutableListOf<ChatAttachmentReference>()
        val openedLocalPdf = mutableListOf<String>()
        val reference =
            ChatAttachmentReference("file-remote-pdf", "Remote.pdf", "application/pdf", 512L)
        val restored = reference.restoredAttachment()
        withDraftComposer(
            compose.activity,
            temporary.root,
            EditableComposerDraft(attachments = listOf(restored)),
        ) { model ->
            mountDraftAttachments(
                model = model,
                attachments = { listOf(restored) },
                openUploaded = { openedUploaded.add(it) },
                openLocalPreview = { previewTarget -> openedLocalPdf.add(previewTarget.returnKey) },
            )
            desc("Remote.pdf").performClick()
            waitIdle(5_000) { openedUploaded.isNotEmpty() }
            assertEquals(listOf(reference), openedUploaded)
            assertTrue(openedLocalPdf.isEmpty())
        }
    }

    @Test
    fun mixedArtifactSequenceRendersPdfPageAndLocksPagingWhilePasswordDialogIsOpen() {
        val pdfCacheDir = File(compose.activity.cacheDir, "pdf_cache")
        pdfCacheDir.deleteRecursively()
        val remoteDownloads = AtomicInteger(0)
        withArtifactCatalog(
            onPath = { api, path ->
                when (path) {
                    "/api/web/file-url" -> fileUrlJson(api, "/artifact-bytes/sequence.pdf")
                    "/artifact-bytes/sequence.pdf" -> {
                        remoteDownloads.incrementAndGet()
                        MockResponse().setBody("%PDF-seq")
                    }
                    else -> null
                }
            },
        ) { fixture, model ->
            val localPdf = temporary.newFile("sequence.pdf").apply { writeText("%PDF-seq") }
            val handle = FakePdfDocumentHandle(Uri.fromFile(localPdf))
            val opener = PdfDocumentOpener { _, _, password ->
                if (password == "pass") handle.document else throw PdfPasswordException("Locked")
            }
            val imageEntry =
                ArtifactPreviewEntry(
                    source = fixture.image.id,
                    description = fixture.image.title,
                    item =
                        ArtifactItem(
                            fixture.image.id,
                            fixture.image.title,
                            ArtifactKind.Image,
                            null,
                        ),
                )
            val pdfEntry = pdfPreviewEntry("att-seq-pdf", "Sequence.pdf", localPdf)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    entries = listOf(imageEntry, pdfEntry),
                    start = 1,
                )
            model.showArtifactVisit(visit)
            mountArtifactSequence(model, visit, opener, unlockSupported = true)
            // Password dialog opens on the PDF page and stays on page 1.
            waitText("Password required")
            assertEquals(1, visit.selectedIndex)
            tag("artifact_pdf_password_input").performTextInput("pass")
            text("Unlock").performClick()
            waitTag("artifact_pdf_surface", 5_000)
            assertEquals(1, visit.selectedIndex)
            compose.waitUntil("LocalPdf preview content resolved", 5_000) {
                // Polling StateFlow does not drain Android's main looper when viewModelScope
                // resumes from MockWebServer/Dispatchers.IO under Robolectric's paused looper.
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(pdfEntry.source).value?.content == ArtifactContent.LocalPdf
            }
            assertNotNull(model.observePreview(pdfEntry.source).value?.access?.save)
            assertEquals(0, remoteDownloads.get())
            assertTrue(pdfCacheDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun corruptLocalSentPdfFallsBackToRemotePdfAndRevocationRetiresPreview() {
        val revoked = AtomicBoolean(false)
        val remoteDownloads = AtomicInteger(0)
        withArtifactCatalog(
            onPath = { api, path ->
                when (path) {
                    "/api/web/file-url" ->
                        if (revoked.get()) {
                            MockResponse().setResponseCode(403)
                        } else {
                            fileUrlJson(api, "/artifact-bytes/fallback.pdf")
                        }
                    "/artifact-bytes/fallback.pdf" -> {
                        remoteDownloads.incrementAndGet()
                        MockResponse().setBody("%PDF-1.7 remote-fallback")
                    }
                    else -> null
                }
            },
        ) { _, model ->
            val corruptLocal = temporary.newFile("corrupt.pdf").apply { writeText("not-a-pdf") }
            val localUri = Uri.fromFile(corruptLocal)
            val openedUris = mutableListOf<Uri>()
            val opener = PdfDocumentOpener { _, uri, _ ->
                openedUris.add(uri)
                if (uri == localUri) {
                    throw IOException("Corrupt local PDF")
                }
                FakePdfDocumentHandle(uri).document
            }
            val pdfEntry = pdfPreviewEntry("att-corrupt-pdf", "Corrupt.pdf", corruptLocal)
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, entries = listOf(pdfEntry), start = 0)
            model.showArtifactVisit(visit)
            mountArtifactSequence(model, visit, opener)
            waitTag("artifact_pdf_surface", 5_000)
            assertEquals(1, remoteDownloads.get())
            assertTrue(model.observePreview(pdfEntry.source).value?.content is ArtifactContent.Pdf)
            assertTrue(openedUris.any { it == localUri })
            assertTrue(openedUris.any { it != localUri })
            revoked.set(true)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            waitText(str(MediaR.string.artifact_access_denied))
            assertEquals(
                ArtifactProblem.Denied,
                model.observePreview(pdfEntry.source).value?.problem,
            )
            assertNull(model.observePreview(pdfEntry.source).value?.content)
            assertNull(model.observePreview(pdfEntry.source).value?.access)
        }
    }

    @Test
    fun unavailableDraftPdfWithGenericMimeShowsPdfSummaryInFallbackPreviewSheet() {
        val unstagedPdf =
            DraftChatAttachment(
                key = "10000000-1000-4000-8000-000000000109",
                filename = "HugeDeck.pdf",
                contentType = "application/octet-stream",
                size = 4096L,
                staged = false,
            )
        withDraftComposer(
            compose.activity,
            temporary.root,
            EditableComposerDraft(attachments = listOf(unstagedPdf)),
        ) { model ->
            mountDraftAttachments(
                model = model,
                attachments = { listOf(unstagedPdf) },
                openLocalPreview = { error("Unstaged PDF should not open viewer") },
            )
            desc("HugeDeck.pdf").performClick()
            waitText("Preview unavailable")
            text("PDF", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun remountingPdfViewerAfterPauseAndUnmountDoesNotFlashOpenFailedBeforeResume() {
        val pdfId = "10000000-1000-4000-8000-000000000110"
        val remoteDownloads = AtomicInteger(0)
        withArtifactCatalog(
            onPath = { api, path ->
                when (path) {
                    "/api/artifacts/catalog/$pdfId" ->
                        jsonResponse(
                            """{"id":"$pdfId","title":"Rotate.pdf","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-rotate-1","filename":"rotate.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/rotate.pdf")}","previewImageUrl":null}}""",
                        )
                    "/artifact-bytes/rotate.pdf" -> {
                        remoteDownloads.incrementAndGet()
                        MockResponse().setBody("%PDF-1.7 rotate")
                    }
                    else -> null
                }
            },
        ) { _, model ->
            model.select(pdfId, ArtifactItem(pdfId, "Rotate.pdf", ArtifactKind.Pdf, null))
            val opener = PdfDocumentOpener { _, uri, _ -> FakePdfDocumentHandle(uri).document }
            val mounted = mutableStateOf(true)
            val previewFlow = model.observePreview(pdfId)
            attachRobolectricDisplay(compose.activity)
            mountInteractive(LocalPdfDocumentOpener provides opener) {
                val preview by previewFlow.collectAsStateWithLifecycle()
                if (mounted.value) {
                    PdfViewerPage(
                        source = ViewerMediaSource.Artifact(preview, model),
                        description = "Rotate.pdf",
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                    )
                }
            }
            waitTag("artifact_pdf_surface", 5_000)
            assertEquals(1, remoteDownloads.get())
            // Simulate config change: ON_STOP pauses model, then ON_DESTROY unmounts viewer.
            compose.runOnIdle { model.pause() }
            compose.waitForIdle()
            compose.runOnIdle { mounted.value = false }
            compose.waitForIdle()
            // Recreated Activity composes before ON_START resume(): must not flash error.
            compose.runOnIdle { mounted.value = true }
            compose.waitForIdle()
            assertMissing(
                text(str(ArtifactsR.string.artifact_pdf_open_failed)),
                tag("artifact_pdf_loading_skeleton"),
            )
            // ON_START resume() reopens from disk cache with no extra remote download.
            compose.runOnIdle { model.resume() }
            waitTag("artifact_pdf_surface", 5_000)
            assertEquals(1, remoteDownloads.get())
        }
    }

    private fun cacheFile(name: String, bytes: ByteArray, subdir: String? = null): File {
        val dir =
            if (subdir == null) compose.activity.cacheDir
            else File(compose.activity.cacheDir, subdir).apply { mkdirs() }
        return File(dir, name).apply { writeBytes(bytes) }
    }

    private inline fun withCacheFiles(vararg files: File, block: () -> Unit) {
        try {
            block()
        } finally {
            files.forEach(File::delete)
        }
    }

    private fun mountInteractive(vararg extras: ProvidedValue<*>, content: @Composable () -> Unit) =
        compose.setOkouContent(dark = false) {
            CompositionLocalProvider(
                LocalDestinationInteractive provides true,
                *extras,
                content = content,
            )
        }

    private fun withMailPartPreview(
        id: String,
        attachment: MailDraftAttachment,
        downloadPart: (File) -> Unit,
        block: () -> Unit,
    ) {
        val service =
            testMailDraftService(
                delete = {},
                downloadPart = { _, _, file, _ -> downloadPart(file) },
            )
        val visible = mutableStateOf(true)
        compose.withViewModel("mail switches", { WorkspaceFeatureSwitches({ emptySet() }) }) {
            switches ->
            val model = MailDraftModel(service, switches, { throw it }, switches.viewModelScope)
            mountInteractive {
                if (visible.value) {
                    MailPartPreview(
                        model = model,
                        id = id,
                        part = attachment,
                        attachmentHost = AppMailAttachmentHost,
                        close = { visible.value = false },
                    )
                }
            }
            block()
        }
    }

    private fun mountChatAttachmentPreview(
        filename: String,
        size: Long,
        contentType: String = "application/octet-stream",
        file: () -> LocalFileState,
    ) = mountInteractive {
        ChatAttachmentFilePreview(filename, contentType, size, file(), close = {})
    }

    private fun awaitLaunchedIntent(): Intent {
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        return checkNotNull(launched)
    }

    private fun assertNoLaunch() {
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    private fun assertReadOnlyViewIntent(
        view: Intent,
        expectedMime: String,
        expectedLabel: String,
        expectedScheme: String? = null,
        expectedAuthority: String? = null,
    ) {
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals(expectedMime, view.type)
        assertEquals(
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
            view.flags and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
        )
        val uri = checkNotNull(view.data)
        if (expectedScheme != null) assertEquals(expectedScheme, uri.scheme)
        if (expectedAuthority != null) assertEquals(expectedAuthority, uri.authority)
        assertEquals(uri, view.clipData?.getItemAt(0)?.uri)
        assertEquals(expectedLabel, view.clipData?.description?.label)
    }

    private fun mountDraftAttachments(
        model: ChatComposerModel,
        attachments: () -> List<DraftChatAttachment>,
        opener: PdfDocumentOpener? = null,
        openUploaded: ((ChatAttachmentReference) -> Unit)? = null,
        openLocalPreview: ((ChatDraftPreviewTarget) -> Unit)? = null,
        previewTarget: ComposerTarget? = null,
    ) {
        val extras =
            listOfNotNull(opener?.let { LocalPdfDocumentOpener provides it }).toTypedArray()
        mountInteractive(*extras) {
            if (openLocalPreview != null) {
                DraftAttachmentPreviewHost(
                    model,
                    attachments(),
                    openUploaded = openUploaded,
                    previewTarget = previewTarget,
                    openLocalPreview = openLocalPreview,
                )
            } else {
                DraftAttachmentPreviewHost(
                    model,
                    attachments(),
                    openUploaded = openUploaded,
                    previewTarget = previewTarget,
                )
            }
        }
    }

    private fun withArtifactCatalog(
        onPath: (ChatListApiFixture, String?) -> MockResponse?,
        block: (ArtifactApiFixture, ArtifactCatalogModel) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api)
            fixture.install()
            api.interceptCommand { request -> onPath(api, request.requestUrl?.encodedPath) }
            compose.withViewModel(
                "artifact catalog",
                { ArtifactCatalogModel(api.service.artifacts) { throw it } },
            ) { model ->
                model.setActive(true, showCatalog = false)
                block(fixture, model)
            }
        }
    }

    private fun mountArtifactSequence(
        model: ArtifactCatalogModel,
        visit: ArtifactPreviewVisit,
        opener: PdfDocumentOpener,
        unlockSupported: Boolean = false,
    ) {
        attachRobolectricDisplay(compose.activity)
        val extras =
            listOfNotNull(
                    LocalPdfDocumentOpener provides opener,
                    if (unlockSupported) LocalPdfPasswordUnlockSupported provides true else null,
                )
                .toTypedArray()
        mountInteractive(*extras) {
            ChatArtifactSequence(
                model,
                visit,
                wide = false,
                onBack = {},
                actions = rememberArtifactPreviewActions(),
            )
        }
    }

    private fun fileUrlJson(api: ChatListApiFixture, path: String) =
        jsonResponse(
            """{"url":"${api.server.url(path)}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url(path)}","publicUrl":null,"previewImageUrl":null}""",
        )

    private fun pdfPreviewEntry(
        id: String,
        filename: String,
        localFile: File,
    ): ArtifactPreviewEntry {
        val attachment = ChatAttachmentReference(id, filename, "application/pdf", 128L)
        val previewId = attachment.attachmentPreviewId()
        return ArtifactPreviewEntry(
            source = previewId,
            description = filename,
            localFile = localFile,
            item = ArtifactItem(previewId, filename, ArtifactKind.Pdf, null),
        )
    }

    private fun waitText(label: String, timeoutMillis: Long = 5_000) =
        waitExists(hasText(label), timeoutMillis)

    private fun str(@StringRes id: Int, vararg args: Any): String =
        compose.activity.getString(id, *args)
}
