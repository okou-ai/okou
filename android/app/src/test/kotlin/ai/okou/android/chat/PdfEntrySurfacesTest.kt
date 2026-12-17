package ai.okou.android.chat

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposerApiFixture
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
import ai.okou.android.artifacts.LocalPdfDocumentOpener
import ai.okou.android.artifacts.LocalPdfPasswordUnlockSupported
import ai.okou.android.artifacts.PdfDocumentOpener
import ai.okou.android.artifacts.PdfViewerPage
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.attachRobolectricDisplay
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.jsonResponse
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
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.pdf.PdfPasswordException
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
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
internal class PdfEntrySurfacesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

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
    fun stagedDraftPdfAndTextOpenFullScreenViewersWhileBinaryOpensFilePreviewSheet() {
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
        val textAttachment =
            DraftChatAttachment(
                key = "10000000-1000-4000-8000-000000000102",
                filename = "notes.txt",
                contentType = "text/plain",
                size = 16L,
                staged = true,
            )
        val binaryAttachment =
            DraftChatAttachment(
                key = "10000000-1000-4000-8000-000000000103",
                filename = "archive.bin",
                contentType = "application/octet-stream",
                size = 128L,
                staged = true,
            )
        val attachmentsState =
            mutableStateOf(listOf(pdfAttachment, textAttachment, binaryAttachment))
        withDraftComposer(attachmentsState.value) { model ->
            val pdfFile = model.stageTextFile(pdfAttachment.key, "%PDF-draft")
            val txtFile = model.stageTextFile(textAttachment.key, "Plain note body")
            val binaryFile =
                model.attachmentFile(binaryAttachment.key).apply {
                    parentFile!!.mkdirs()
                    writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                }
            attachRobolectricDisplay(compose.activity)
            val target = ComposerTarget()
            mountDraftAttachments(
                model = model,
                attachments = { attachmentsState.value },
                opener = opener,
                openUploaded = { openedUploaded.add(it) },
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
                previewTarget = target,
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
            compose.runOnIdle { attachmentsState.value = listOf(textAttachment, binaryAttachment) }
            compose.waitUntilExactlyOneExists(hasText("PDF unavailable"), 5_000)
            assertTrue("Expected draft PdfDocument closed when removed", openedHandle.closed.get())

            // 3. Dismiss PDF viewer, then tap text draft -> opens full-screen document reader.
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitForIdle()
            compose.onNodeWithContentDescription("notes.txt").performClick()
            compose.waitUntilExactlyOneExists(hasText("Plain note body"), 5_000)
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            compose.onNodeWithText("Open with").assertDoesNotExist()
            assertNotNull(txtFile)

            // 4. Dismiss document viewer, then tap unpreviewable archive -> stays in
            // SettingsSheet.
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitForIdle()
            compose.onNodeWithContentDescription("archive.bin").performClick()
            compose.waitUntilExactlyOneExists(hasText("Open with"), 5_000)
            compose.onNodeWithText("Save").assertIsDisplayed()
            assertNotNull(binaryFile)
        }
    }

    @Test
    fun restoredServerOnlyDraftPdfRoutesToUploadedArtifactPreview() {
        val openedUploaded = mutableListOf<ChatAttachmentReference>()
        val openedLocalPdf = mutableListOf<String>()
        val reference =
            ChatAttachmentReference("file-remote-pdf", "Remote.pdf", "application/pdf", 512L)
        val restored = reference.restoredAttachment()
        withDraftComposer(listOf(restored)) { model ->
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
                hasText(compose.activity.getString(MediaR.string.artifact_access_denied)),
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
        withDraftComposer(listOf(unstagedPdf)) { model ->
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
                .onNodeWithText(
                    compose.activity.getString(ArtifactsR.string.artifact_pdf_open_failed),
                )
                .assertDoesNotExist()
            compose.onNodeWithTag("artifact_pdf_loading_skeleton").assertDoesNotExist()

            // ON_START resume() reopens from disk cache with no extra remote download.
            compose.runOnIdle { model.resume() }
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            assertEquals(1, remoteDownloads.get())
        }
    }

    private fun withDraftComposer(
        attachments: List<DraftChatAttachment>,
        block: (ChatComposerModel) -> Unit,
    ) {
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val viewModels = ViewModelStore()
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
                                                EditableComposerDraft(attachments = attachments),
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
                block(model)
            } finally {
                viewModels.clear()
                runBlocking { journal.close() }
            }
        }
    }

    private fun mountDraftAttachments(
        model: ChatComposerModel,
        attachments: () -> List<DraftChatAttachment>,
        opener: PdfDocumentOpener? = null,
        openUploaded: ((ChatAttachmentReference) -> Unit)? = null,
        openLocalPreview: (ChatDraftPreviewTarget) -> Unit,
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
                    val current = attachments()
                    ChatDraftAttachments(
                        model = model,
                        attachments = current,
                        progress = emptyMap(),
                        reselect = {},
                        openUploaded = openUploaded,
                        remoteImages = null,
                        threadId = "",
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
                                attachments = current,
                                wide = false,
                                onBack = { model.showDraftPreview(null) },
                            )
                        }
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
            val previous = api.commandResponse
            api.commandResponse = { request ->
                onPath(api, request.requestUrl?.encodedPath) ?: previous(request)
            }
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
                    ChatArtifactSequence(model = model, visit = visit, wide = false, onBack = {})
                }
            }
        }
    }

    private fun ChatComposerModel.stageTextFile(key: String, text: String): File =
        attachmentFile(key).apply {
            parentFile!!.mkdirs()
            writeText(text)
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
}
