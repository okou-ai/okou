package ai.okou.android.chat

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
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
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.jsonResponse
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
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
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.pdf.PdfPasswordException
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class PackageOpenConfirmationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun chatAttachmentFilePreviewPromptsBeforeOpeningApkAndCancelsCleanly() {
        val attachmentsDir = File(compose.activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val apkFile =
            File(attachmentsDir, "release.apk").apply { writeBytes("apk-data".toByteArray()) }
        val replacementApk =
            File(attachmentsDir, "release-v2.apk").apply { writeBytes("apk-v2".toByteArray()) }
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(apkFile))
        try {
            mountChatAttachmentPreview(
                filename = { "release.apk" },
                contentType = { "application/octet-stream" },
                size = apkFile.length(),
                file = { fileState.value },
            )

            val openLabel = str(MediaR.string.artifact_open_with)
            val title = str(MediaR.string.artifact_open_package_title)
            val confirm = str(MediaR.string.artifact_open_package_confirm)
            val cancel = str(UiR.string.settings_cancel)

            compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose
                .onNodeWithText(
                    compose.activity.getString(
                        MediaR.string.artifact_open_package_message,
                        "release.apk",
                    ),
                )
                .assertIsDisplayed()

            compose.onNodeWithText(cancel).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            // Replacing the backing file at the same display name dismisses the pending prompt.
            compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.runOnIdle { fileState.value = LocalFileState.Ready(replacementApk) }
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()

            val view = awaitLaunchedIntent()
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals("application/vnd.android.package-archive", view.type)
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                view.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val uri = checkNotNull(view.data)
            assertEquals("content", uri.scheme)
            assertEquals(uri, view.clipData?.getItemAt(0)?.uri)
            assertEquals("release.apk", view.clipData?.description?.label)
        } finally {
            apkFile.delete()
            replacementApk.delete()
        }
    }

    @Test
    fun chatAttachmentFilePreviewPromptsForSplitBundlesAndPreservesConcreteMime() {
        val attachmentsDir = File(compose.activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val bundleFile =
            File(attachmentsDir, "split.apkm").apply { writeBytes("apkm-data".toByteArray()) }
        val filenameState = mutableStateOf("bundle.xapk")
        val contentTypeState = mutableStateOf("application/octet-stream")
        try {
            mountChatAttachmentPreview(
                filename = { filenameState.value },
                contentType = { contentTypeState.value },
                size = bundleFile.length(),
                file = { LocalFileState.Ready(bundleFile) },
            )

            val openLabel = str(MediaR.string.artifact_open_with)
            val title = str(MediaR.string.artifact_open_package_title)
            val confirm = str(MediaR.string.artifact_open_package_confirm)

            // .xapk with generic MIME prompts and opens with generic MIME + ClipData.
            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()
            val xapkLaunched = awaitLaunchedIntent()
            assertEquals("application/octet-stream", xapkLaunched.type)
            assertEquals("bundle.xapk", xapkLaunched.clipData?.description?.label)

            // .apkm with concrete MIME prompts and preserves application/vnd.apkm.
            compose.runOnIdle {
                filenameState.value = "split.apkm"
                contentTypeState.value = "application/vnd.apkm"
            }
            compose.waitForIdle()
            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()
            val apkmLaunched = awaitLaunchedIntent()
            assertEquals("application/vnd.apkm", apkmLaunched.type)
            assertEquals("split.apkm", apkmLaunched.clipData?.description?.label)

            // .apks with concrete MIME prompts and preserves application/zip.
            compose.runOnIdle {
                filenameState.value = "set.apks"
                contentTypeState.value = "application/zip"
            }
            compose.waitForIdle()
            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()
            val apksLaunched = awaitLaunchedIntent()
            assertEquals("application/zip", apksLaunched.type)
            assertEquals("set.apks", apksLaunched.clipData?.description?.label)
        } finally {
            bundleFile.delete()
        }
    }

    @Test
    fun chatAttachmentFilePreviewOpensNonPackageOfficeFileDirectlyWithConcreteMimeAndClipData() {
        val attachmentsDir = File(compose.activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val docxFile =
            File(attachmentsDir, "report.docx").apply {
                writeBytes("PK\u0003\u0004docx".toByteArray())
            }
        try {
            mountChatAttachmentPreview(
                filename = { "report.docx" },
                contentType = { "application/octet-stream" },
                size = docxFile.length(),
                file = { LocalFileState.Ready(docxFile) },
            )

            compose.onNodeWithText(str(MediaR.string.artifact_open_with)).performClick()
            compose
                .onNodeWithText(str(MediaR.string.artifact_open_package_title))
                .assertDoesNotExist()

            val view = awaitLaunchedIntent()
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                view.type,
            )
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                view.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val uri = checkNotNull(view.data)
            assertEquals(uri, view.clipData?.getItemAt(0)?.uri)
            assertEquals("report.docx", view.clipData?.description?.label)
        } finally {
            docxFile.delete()
        }
    }

    @Test
    fun localFileViewerPromptsForPackageMimeAndRespectsCancelAndAccessRevocation() {
        val file =
            File(compose.activity.cacheDir, "disguised-package.txt").apply {
                writeText("package payload")
            }
        val canAccessState = mutableStateOf(true)
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(file))
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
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
                }
            }

            val moreDesc = str(UiR.string.chat_more_actions)
            val openWithLabel = str(MediaR.string.artifact_open_with)
            val title = str(MediaR.string.artifact_open_package_title)
            val confirm = str(MediaR.string.artifact_open_package_confirm)
            val cancel = str(UiR.string.settings_cancel)
            val cache = File(compose.activity.cacheDir, "artifact-shares")
            val beforeCopies = cache.list()?.toSet().orEmpty()

            val moreControl =
                hasContentDescription(moreDesc) and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar"))

            fun tapOverflowOpenWith() {
                compose.waitUntilExactlyOneExists(moreControl, 5_000)
                compose.onNode(moreControl).performClick()
                compose.waitUntilExactlyOneExists(hasText(openWithLabel), 5_000)
                compose.onNodeWithText(openWithLabel).performClick()
            }

            // Cancel aborts without staging or launching ACTION_VIEW.
            tapOverflowOpenWith()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(cancel).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(beforeCopies, cache.list()?.toSet().orEmpty())

            // Revoking access disables confirmation so the handoff cannot proceed.
            tapOverflowOpenWith()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.runOnIdle { canAccessState.value = false }
            compose.waitForIdle()
            compose.onNodeWithText(confirm).assertIsNotEnabled()
            compose.onNodeWithText(cancel).performClick()
            compose.waitForIdle()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            compose.runOnIdle { canAccessState.value = true }
            compose.waitForIdle()

            // Revoking file availability while dialog is visible dismisses it immediately.
            tapOverflowOpenWith()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.runOnIdle { fileState.value = LocalFileState.Unavailable }
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            compose.onNode(moreControl).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            // Restoring file and confirming launches ACTION_VIEW with package-archive MIME.
            compose.runOnIdle { fileState.value = LocalFileState.Ready(file) }
            tapOverflowOpenWith()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()

            val view = awaitLaunchedIntent()
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals("application/vnd.android.package-archive", view.type)
            assertEquals("disguised-package.txt", view.clipData?.description?.label)
        } finally {
            file.delete()
        }
    }

    @Test
    fun mailPartPreviewRoutesApkAttachmentThroughConfirmationPrompt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val service =
            testMailDraftService(
                delete = {},
                downloadPart = { _, _, file, _ -> file.writeBytes("mail-apk".toByteArray()) },
            )
        val store = ViewModelStore()
        val switches = WorkspaceFeatureSwitches({ emptySet() }).also { store.put("switches", it) }
        val model = MailDraftModel(service, switches, { throw it }, scope)
        val attachment =
            MailDraftAttachment(
                filename = "ci-build.apk",
                contentType = "application/octet-stream",
                size = 8L,
                partId = "att-apk",
            )
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        MailPartPreview(
                            model = model,
                            id = "10000000-0000-4000-8000-000000000099",
                            part = attachment,
                            attachmentHost = AppMailAttachmentHost,
                            close = {},
                        )
                    }
                }
            }

            val openLabel = str(MediaR.string.artifact_open_with)
            val title = str(MediaR.string.artifact_open_package_title)
            val confirm = str(MediaR.string.artifact_open_package_confirm)
            val cancel = str(UiR.string.settings_cancel)

            compose.waitUntilExactlyOneExists(hasText(openLabel), 5_000)
            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose
                .onNodeWithText(
                    compose.activity.getString(
                        MediaR.string.artifact_open_package_message,
                        "ci-build.apk",
                    ),
                )
                .assertIsDisplayed()

            compose.onNodeWithText(cancel).performClick()
            compose.waitForIdle()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()

            val view = awaitLaunchedIntent()
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals("application/vnd.android.package-archive", view.type)
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                view.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val uri = checkNotNull(view.data)
            assertEquals("${compose.activity.packageName}.artifact-shares", uri.authority)
            assertEquals(uri, view.clipData?.getItemAt(0)?.uri)
            assertEquals("ci-build.apk", view.clipData?.description?.label)
        } finally {
            scope.cancel()
            compose.runOnIdle { store.clear() }
        }
    }

    @Test
    fun mailPartPreviewOpenWithStagesCopyThatSurvivesSheetDismissal() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var downloadedFile: File? = null
        val service =
            testMailDraftService(
                delete = {},
                downloadPart = { _, _, file, _ ->
                    downloadedFile = file
                    file.writeBytes("mail-staged-bytes".toByteArray())
                },
            )
        val store = ViewModelStore()
        val switches = WorkspaceFeatureSwitches({ emptySet() }).also { store.put("switches", it) }
        val model = MailDraftModel(service, switches, { throw it }, scope)
        val attachment =
            MailDraftAttachment(
                filename = "brief.docx",
                contentType = "application/octet-stream",
                size = 17L,
                partId = "att-docx",
            )
        val visible = mutableStateOf(true)
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        if (visible.value) {
                            MailPartPreview(
                                model = model,
                                id = "10000000-0000-4000-8000-000000000100",
                                part = attachment,
                                attachmentHost = AppMailAttachmentHost,
                                close = { visible.value = false },
                            )
                        }
                    }
                }
            }

            val openLabel = str(MediaR.string.artifact_open_with)
            compose.waitUntilExactlyOneExists(hasText(openLabel), 5_000)
            compose.onNodeWithText(openLabel).performClick()

            val uri = checkNotNull(awaitLaunchedIntent().data)
            assertEquals("${compose.activity.packageName}.artifact-shares", uri.authority)

            // Closing the preview sheet deletes MailPartPreview's temp file; the staged copy stays
            // readable.
            compose.onNodeWithText(str(UiR.string.updates_close)).performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    shadowOf(Looper.getMainLooper()).idle()
                    downloadedFile?.exists() == false
                }
            }
            val bytes =
                checkNotNull(compose.activity.contentResolver.openInputStream(uri)).use {
                    it.readBytes()
                }
            assertEquals("mail-staged-bytes", bytes.decodeToString())
        } finally {
            scope.cancel()
            compose.runOnIdle { store.clear() }
        }
    }

    @Test
    fun chatAttachmentFilePreviewReportsPrepareFailureAsOpenFailedInsteadOfDenied() {
        val missingFile = File(compose.activity.cacheDir, "missing-attachment.bin")
        missingFile.delete()
        mountChatAttachmentPreview(
            filename = { "missing-attachment.bin" },
            contentType = { "application/octet-stream" },
            size = 12L,
            file = { LocalFileState.Ready(missingFile) },
        )

        val openLabel = str(MediaR.string.artifact_open_with)
        compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
        compose.waitUntilExactlyOneExists(hasText(str(MediaR.string.artifact_open_failed)), 5_000)
        compose.onNodeWithText(str(MediaR.string.artifact_open_denied)).assertDoesNotExist()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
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

        compose.setContent {
            OkouTheme {
                ChatMessageAttachments(
                    messageId = "msg-1",
                    attachments = listOf(imageAttachment, pdfAttachment),
                    actions = actions,
                    localFiles = mapOf(pdfAttachment.id to localPdf),
                )
            }
        }

        compose.onNodeWithText("Quarterly.pdf").assertIsDisplayed()
        compose.onNodeWithText("PDF", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Quarterly.pdf").performClick()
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

            // 1. Draft PDF card shows PDF type summary and opens native viewer directly from
            // staged file.
            compose
                .onNodeWithContentDescription("Proposal.pdf")
                .assert(
                    SemanticsMatcher("stateDescription contains PDF") { node ->
                        node.config
                            .getOrNull(SemanticsProperties.StateDescription)
                            ?.contains("PDF") == true
                    },
                )
                .performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            assertEquals(Uri.fromFile(pdfFile), openedUri)
            assertTrue(openedUploaded.isEmpty())
            compose.onNodeWithText("Open with").assertDoesNotExist()

            // 2. Removing the staged PDF while viewer is open closes PdfDocument and shows
            // unavailable.
            compose.runOnIdle { attachmentsState.value = emptyList() }
            compose.waitUntilExactlyOneExists(hasText("PDF unavailable"), 5_000)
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

            compose.onNodeWithContentDescription("Remote.pdf").performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { openedUploaded.isNotEmpty() } }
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
            compose.waitUntilExactlyOneExists(hasText("Password required"), 5_000)
            assertEquals(1, visit.selectedIndex)
            compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("pass")
            compose.onNodeWithText("Unlock").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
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

            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            assertEquals(1, remoteDownloads.get())
            assertTrue(model.observePreview(pdfEntry.source).value?.content is ArtifactContent.Pdf)
            assertTrue(openedUris.any { it == localUri })
            assertTrue(openedUris.any { it != localUri })

            revoked.set(true)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            compose.waitUntilExactlyOneExists(
                hasText(str(MediaR.string.artifact_access_denied)),
                5_000,
            )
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

            compose.onNodeWithContentDescription("HugeDeck.pdf").performClick()
            compose.waitUntilExactlyOneExists(hasText("Preview unavailable"), 5_000)
            compose.onNodeWithText("PDF", substring = true).assertIsDisplayed()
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
            compose.setContent {
                val preview by previewFlow.collectAsStateWithLifecycle()
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalPdfDocumentOpener provides opener,
                ) {
                    OkouTheme {
                        if (mounted.value) {
                            PdfViewerPage(
                                source = ViewerMediaSource.Artifact(preview, model),
                                description = "Rotate.pdf",
                                modifier = Modifier.fillMaxSize(),
                                active = true,
                            )
                        }
                    }
                }
            }

            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            assertEquals(1, remoteDownloads.get())

            // Simulate config change: ON_STOP pauses model, then ON_DESTROY unmounts viewer.
            compose.runOnIdle { model.pause() }
            compose.waitForIdle()
            compose.runOnIdle { mounted.value = false }
            compose.waitForIdle()

            // Recreated Activity composes before ON_START resume(): must not flash error.
            compose.runOnIdle { mounted.value = true }
            compose.waitForIdle()
            compose
                .onNodeWithText(str(ArtifactsR.string.artifact_pdf_open_failed))
                .assertDoesNotExist()
            compose.onNodeWithTag("artifact_pdf_loading_skeleton").assertDoesNotExist()

            // ON_START resume() reopens from disk cache with no extra remote download.
            compose.runOnIdle { model.resume() }
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            assertEquals(1, remoteDownloads.get())
        }
    }

    private fun mountChatAttachmentPreview(
        filename: () -> String,
        contentType: () -> String,
        size: Long,
        file: () -> LocalFileState,
    ) {
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    ChatAttachmentFilePreview(
                        filename = filename(),
                        contentType = contentType(),
                        size = size,
                        file = file(),
                        close = {},
                    )
                }
            }
        }
    }

    private fun awaitLaunchedIntent(): Intent {
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        return checkNotNull(launched)
    }

    private fun mountDraftAttachments(
        model: ChatComposerModel,
        attachments: () -> List<DraftChatAttachment>,
        opener: PdfDocumentOpener? = null,
        openUploaded: ((ChatAttachmentReference) -> Unit)? = null,
        openLocalPreview: ((ChatDraftPreviewTarget) -> Unit)? = null,
        previewTarget: ComposerTarget? = null,
    ) {
        compose.setContent {
            val providers =
                listOfNotNull(
                        LocalDestinationInteractive provides true,
                        opener?.let { LocalPdfDocumentOpener provides it },
                    )
                    .toTypedArray()
            CompositionLocalProvider(*providers) {
                OkouTheme {
                    if (openLocalPreview != null) {
                        DraftAttachmentPreviewHost(
                            model = model,
                            attachments = attachments(),
                            openUploaded = openUploaded,
                            previewTarget = previewTarget,
                            openLocalPreview = openLocalPreview,
                        )
                    } else {
                        DraftAttachmentPreviewHost(
                            model = model,
                            attachments = attachments(),
                            openUploaded = openUploaded,
                            previewTarget = previewTarget,
                        )
                    }
                }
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
            val owners = ViewModelStore()
            val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
            owners.put("catalog", model)
            try {
                model.setActive(true, showCatalog = false)
                block(fixture, model)
            } finally {
                owners.clear()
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
        compose.setContent {
            val providers =
                listOfNotNull(
                        LocalDestinationInteractive provides true,
                        LocalPdfDocumentOpener provides opener,
                        if (unlockSupported) LocalPdfPasswordUnlockSupported provides true
                        else null,
                    )
                    .toTypedArray()
            CompositionLocalProvider(*providers) {
                OkouTheme {
                    ChatArtifactSequence(
                        model = model,
                        visit = visit,
                        wide = false,
                        onBack = {},
                        actions = rememberArtifactPreviewActions(),
                    )
                }
            }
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

    private fun str(id: Int): String = compose.activity.getString(id)
}
