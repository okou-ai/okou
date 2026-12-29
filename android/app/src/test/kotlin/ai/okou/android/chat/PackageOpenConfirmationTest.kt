package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.artifacts.ArtifactPreviewEntry as PreviewEntry
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.annotation.StringRes
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.lifecycle.viewModelScope
import androidx.pdf.PdfPasswordException
import java.io.*
import java.util.concurrent.atomic.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
internal class PackageOpenConfirmationTest : ActivityFileFixture() {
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
        button.clickAndExpect { waitText(packageTitle) }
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
            text(cancelLabel).clickAndExpect { assertMissing(packageTitle) }
            assertNoLaunch()
            // Replacing the backing file at the same display name dismisses the pending prompt.
            triggerOpenPackagePrompt(assertEnabled = true)
            compose.runOnIdle { fileState.value = LocalFileState.Ready(replacementApk) }
            assertMissing(packageTitle)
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
            cacheFile("report.docx", "PK\u0003\u0004docx".toByteArray(), "chat-attachments")
        withCacheFiles(docxFile) {
            mountChatAttachmentPreview("report.docx", docxFile.length()) {
                LocalFileState.Ready(docxFile)
            }
            text(openWithLabel).clickAndExpect { assertMissing(packageTitle) }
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
                    inTag("artifact_image_toolbar")
            fun openOverflowPackagePrompt() {
                awaitMatch(moreControl, 5_000).performClick()
                awaitLabel(openWithLabel, 5_000).performClick()
                waitText(packageTitle)
            }
            // Cancel aborts without staging or launching ACTION_VIEW.
            openOverflowPackagePrompt()
            text(cancelLabel).clickAndExpect { assertMissing(packageTitle) }
            assertNoLaunch()
            assertEquals(beforeCopies, cache.list()?.toSet().orEmpty())
            // Revoking access disables confirmation so the handoff cannot proceed.
            openOverflowPackagePrompt()
            compose.runOnIdle { canAccessState.value = false }
            text(packageConfirm).assertIsNotEnabled()
            text(cancelLabel).clickAndSettle()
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

            text(cancelLabel).clickAndSettle()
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
    fun chatAttachmentFilePreviewReportsPrepareFailureAsOpenFailedInsteadOfDenied() {
        val missingFile = File(compose.activity.cacheDir, "missing-attachment.bin")
        missingFile.delete()
        mountChatAttachmentPreview("missing-attachment.bin", 12L) {
            LocalFileState.Ready(missingFile)
        }
        text(openWithLabel).assertEnabledAndClick()
        waitText(str(MediaR.string.artifact_open_failed))
        assertMissing(str(MediaR.string.artifact_open_denied))
        assertNoLaunch()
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
                PreviewEntry(
                    source = fixture.image.id,
                    description = fixture.image.title,
                    item = ArtifactItem(fixture.image.id, fixture.image.title, Kind.Image, null),
                )
            val pdfEntry = pdfPreviewEntry("att-seq-pdf", "Sequence.pdf", localPdf)
            val visit = ArtifactPreviewVisit(CHAT_PERSONAL, listOf(imageEntry, pdfEntry), start = 1)
            model.showArtifactVisit(visit)
            mountArtifactSequence(model, visit, opener, unlockSupported = true)
            // Password dialog opens on the PDF page and stays on page 1.
            waitText("Password required")
            assertEquals(1, visit.selectedIndex)
            tag("artifact_pdf_password_input").performTextInput("pass")
            text("Unlock").clickAndExpect { waitTag("artifact_pdf_surface", 5_000) }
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
                        if (revoked.get()) MockResponse().setResponseCode(403)
                        else fileUrlJson(api, "/artifact-bytes/fallback.pdf")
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
                if (uri == localUri) throw IOException("Corrupt local PDF")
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
            val actualProblem = model.observePreview(pdfEntry.source).value?.problem
            assertEquals(ArtifactProblem.Denied, actualProblem)
            assertNull(model.observePreview(pdfEntry.source).value?.content)
            assertNull(model.observePreview(pdfEntry.source).value?.access)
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

    private fun mountInteractive(
        vararg extras: ProvidedValue<*>,
        content: @Composable () -> Unit,
    ) = compose.setOkouContent {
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
        val service = testMailDraftService(delete = {}) { _, _, file, _ -> downloadPart(file) }
        val visible = mutableStateOf(true)
        compose.withViewModel("mail switches", { WorkspaceFeatureSwitches({ emptySet() }) }) {
            switches ->
            val model = MailDraftModel(service, switches, { throw it }, switches.viewModelScope)
            mountInteractive {
                if (visible.value)
                    MailPartPreview(
                        model = model,
                        id = id,
                        part = attachment,
                        attachmentHost = AppMailAttachmentHost,
                        canAccess = { true },
                        close = { visible.value = false },
                    )
            }
            block()
        }
    }

    private fun mountChatAttachmentPreview(
        filename: String,
        size: Long,
        file: () -> LocalFileState,
    ) = mountInteractive {
        ChatAttachmentFilePreview(filename, "application/octet-stream", size, file(), close = {})
    }

    private fun awaitLaunchedIntent(): Intent {
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        return checkNotNull(launched)
    }

    private fun assertNoLaunch() = assertNull(shadowOf(compose.activity).nextStartedActivity)

    private fun assertReadOnlyViewIntent(
        view: Intent,
        expectedMime: String,
        expectedLabel: String,
        expectedScheme: String? = null,
        expectedAuthority: String? = null,
    ) {
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals(expectedMime, view.type)
        assertReadOnlyGrant(view)
        val uri = checkNotNull(view.data)
        if (expectedScheme != null) assertEquals(expectedScheme, uri.scheme)
        if (expectedAuthority != null) assertEquals(expectedAuthority, uri.authority)
        assertEquals(uri, view.clipData?.getItemAt(0)?.uri)
        assertEquals(expectedLabel, view.clipData?.description?.label)
    }

    private fun withArtifactCatalog(
        onPath: (ChatListApiFixture, String?) -> MockResponse?,
        block: (ArtifactApiFixture, ArtifactCatalogModel) -> Unit,
    ): Unit =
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
            val actions = rememberArtifactPreviewActions()
            ChatArtifactSequence(model, visit, wide = false, onBack = {}, actions = actions)
        }
    }

    private fun fileUrlJson(api: ChatListApiFixture, path: String) =
        """{"url":"${api.server.url(path)}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url(path)}","publicUrl":null,"previewImageUrl":null}"""
            .toJsonResponse()

    private fun pdfPreviewEntry(id: String, filename: String, localFile: File): PreviewEntry {
        val attachment = ChatAttachmentReference(id, filename, "application/pdf", 128L)
        val previewId = attachment.attachmentPreviewId()
        return PreviewEntry(
            source = previewId,
            description = filename,
            localFile = localFile,
            item = ArtifactItem(previewId, filename, Kind.Pdf, null),
        )
    }

    private fun waitText(label: String) = waitExists(hasText(label), 5_000)

    private fun str(@StringRes id: Int, vararg args: Any): String =
        compose.activity.getString(id, *args)
}
