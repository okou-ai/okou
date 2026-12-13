package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.isAttachmentPdf
import ai.okou.android.chat.resolvedContentType
import ai.okou.android.jsonResponse
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactPdfDetectionTest {
    @Test
    fun detectsPdfByMimeTypeAndExtensionAcrossArtifactsAndDrafts() {
        assertEquals(ArtifactKind.Pdf, fileArtifactKind("application/pdf", "document"))
        assertEquals(
            ArtifactKind.Pdf,
            fileArtifactKind("application/pdf; charset=utf-8", "document"),
        )
        assertEquals(ArtifactKind.Pdf, fileArtifactKind("application/octet-stream", "Report.PDF"))
        assertEquals(ArtifactKind.Pdf, fileArtifactKind("", "quarterly.pdf"))
        assertEquals(ArtifactKind.File, fileArtifactKind("text/plain", "notes.pdf"))
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", "archive.zip"))

        val canonical =
            parseMessageArtifact(
                "https://app.okou.ai/artifacts/j0cekeay38.pdf",
                "https://app.okou.ai",
            )
        assertEquals(ArtifactKind.Pdf, canonical?.kind)
        assertFalse(checkNotNull(canonical).mayRenderInlineMedia)

        val uploaded =
            parseMessageArtifact(
                "/api/web/file-url?file_id=file-pdf-1&filename=spec.pdf",
                "https://app.okou.ai",
            )
        assertEquals(ArtifactKind.Pdf, uploaded?.kind)
        assertFalse(checkNotNull(uploaded).mayRenderInlineMedia)

        val published =
            parseMessageArtifact(
                "https://cdn.okou.io/artifacts/j0cekeay38.pdf",
                "https://app.okou.ai",
            )
        assertEquals(ArtifactKind.Pdf, published?.kind)
        assertFalse(checkNotNull(published).mayRenderInlineMedia)

        val chatAttachment = ChatAttachmentReference("f-1", "brief.pdf", "application/octet-stream")
        assertTrue(isChatAttachmentPdf(chatAttachment.attachmentPreviewId()))

        val mimeDraft = DraftChatAttachment("k1", "unnamed", "application/pdf")
        assertTrue(mimeDraft.isAttachmentPdf)
        assertEquals("application/pdf", mimeDraft.resolvedContentType())

        val extDraft = DraftChatAttachment("k2", "Design.PDF", "application/octet-stream")
        assertTrue(extDraft.isAttachmentPdf)
        assertEquals("application/pdf", extDraft.resolvedContentType())

        val textDraft = DraftChatAttachment("k3", "fake.pdf", "text/plain")
        assertFalse(textDraft.isAttachmentPdf)

        val plainDraft = DraftChatAttachment("k4", "notes.txt", "text/plain")
        assertFalse(plainDraft.isAttachmentPdf)
    }

    @Test
    fun supportsPdfPasswordUnlockMatchesApiLevelAndSExtensionMatrix() {
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 28) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 29) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 30) { 0 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 30) { 12 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 30) { 13 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 34) { 12 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 34) { 13 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 35) { 0 })
    }

    @Test
    fun validatePdfExternalLinkAllowsOnlyHttpHttpsAndMailto() {
        val https = validatePdfExternalLink(Uri.parse("https://example.com/report?page=2"))
        assertTrue(https is PdfExternalLink.Web)
        assertEquals("https://example.com/report?page=2", https?.displayDestination)

        val http = validatePdfExternalLink(Uri.parse("http://example.com/docs"))
        assertTrue(http is PdfExternalLink.Web)

        val mailto = validatePdfExternalLink(Uri.parse("mailto:team@example.com?subject=Hi"))
        assertTrue(mailto is PdfExternalLink.Mail)
        assertEquals("team@example.com", mailto?.displayDestination)

        for (unsafe in
            listOf(
                "",
                "   ",
                "javascript:alert(1)",
                "file:///data/local/tmp/secret",
                "content://ai.okou.android.chat-attachments/secret",
                "intent://scan/#Intent;scheme=zxing;end",
                "tel:+15551234567",
                "data:text/html,<h1>x</h1>",
            )) {
            assertNull(
                "Expected unsafe URI rejected: $unsafe",
                validatePdfExternalLink(Uri.parse(unsafe)),
            )
        }
    }

    @Test
    fun catalogModelLoadsPdfEnforcesPreviewOnlyAndDefersUncachedNeighbor() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000091"
                val neighborId = "10000000-1000-4000-8000-000000000092"
                val pdfDownloads = AtomicInteger()
                val neighborDownloads = AtomicInteger()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" ->
                            jsonResponse(
                                """{"id":"$pdfId","title":"Spec PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-1","filename":"spec.pdf","contentType":"application/pdf","size":128,"url":"/artifacts/pdfspec001.pdf","previewImageUrl":null}}""",
                            )
                        "/api/artifacts/catalog/$neighborId" ->
                            jsonResponse(
                                """{"id":"$neighborId","title":"Neighbor PDF","kind":"file","createdAt":"2026-12-10T09:00:00.000Z","updatedAt":"2026-12-10T09:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-2","filename":"neighbor.pdf","contentType":"application/octet-stream","size":128,"url":"${api.server.url("/artifact-bytes/neighbor.pdf")}","previewImageUrl":null}}""",
                            )
                        "/api/artifact-references/pdfspec001.pdf" ->
                            jsonResponse(
                                """{"artifactId":"$pdfId","url":"${api.server.url("/artifact-bytes/spec.pdf")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/spec.pdf")}","downloadAllowed":false,"filename":"spec.pdf","contentType":"application/pdf","target":{"kind":"file","id":"file-pdf-1"}}""",
                            )
                        "/artifact-bytes/spec.pdf" -> {
                            pdfDownloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 spec")
                        }
                        "/artifact-bytes/neighbor.pdf" -> {
                            neighborDownloads.incrementAndGet()
                            MockResponse().setBody("%PDF-1.7 neighbor")
                        }
                        else -> previous(request)
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                val item1 = ArtifactItem(pdfId, "Spec PDF", ArtifactKind.File, null)
                val item2 = ArtifactItem(neighborId, "Neighbor PDF", ArtifactKind.File, null)
                val visit =
                    ArtifactPreviewVisit(
                        CHAT_PERSONAL,
                        listOf(
                            ArtifactPreviewEntry(pdfId, item1.title, item = item1),
                            ArtifactPreviewEntry(neighborId, item2.title, item = item2),
                        ),
                        start = 0,
                    )
                model.showArtifactVisit(visit)
                model.select(pdfId, item1)

                val loaded =
                    model.state.first { state ->
                        state.preview?.id == pdfId && state.preview.content is ArtifactContent.Pdf
                    }
                val preview = checkNotNull(loaded.preview)
                assertEquals(ArtifactKind.Pdf, preview.item?.kind)
                assertTrue(preview.isPdf)
                assertTrue(preview.isFullScreenMedia)
                assertTrue(preview.access?.previewOnly == true)
                assertNull(preview.access?.save)
                val pdfContent = preview.content as ArtifactContent.Pdf
                assertEquals("%PDF-1.7 spec", pdfContent.source.file.readText())
                assertEquals(1, pdfDownloads.get())

                model.prepareNeighbors(visit, index = 0, ready = true)
                val neighborState =
                    model.state.first { state ->
                        state.adjacentPreviews[neighborId]?.content is ArtifactContent.PreparedPdf
                    }
                assertEquals(
                    ArtifactContent.PreparedPdf,
                    neighborState.adjacentPreviews[neighborId]?.content,
                )
                assertEquals(0, neighborDownloads.get())

                // Selecting the prepared neighbor promotes it to a full download.
                visit.selectedIndex = 1
                model.select(neighborId, item2)
                val promoted =
                    model.state.first { state ->
                        state.preview?.id == neighborId &&
                            state.preview.content is ArtifactContent.Pdf
                    }
                assertNotNull(promoted.preview?.content as? ArtifactContent.Pdf)
                assertEquals(1, neighborDownloads.get())
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun catalogModelEvictsCachedPdfWhenChatCatalogIsEvictedOrAccessIsRevoked() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                fixture.install()
                val pdfId = "10000000-1000-4000-8000-000000000093"
                var denied = false
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" ->
                            if (denied) MockResponse().setResponseCode(403)
                            else
                                jsonResponse(
                                    """{"id":"$pdfId","title":"Private PDF","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-pdf-private","filename":"private.pdf","contentType":"application/pdf","size":64,"url":"${api.server.url("/artifact-bytes/private.pdf")}","previewImageUrl":null}}""",
                                )
                        "/artifact-bytes/private.pdf" -> MockResponse().setBody("%PDF-private")
                        else -> previous(request)
                    }
                }
                val unavailableChat = MutableStateFlow<String?>(null)
                val model =
                    ArtifactCatalogModel(
                        api.service.artifacts,
                        unavailableChat = unavailableChat,
                    ) {
                        throw it
                    }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select(pdfId, ArtifactItem(pdfId, "Private PDF", ArtifactKind.Pdf, null))
                val state = model.state.first { it.preview?.content is ArtifactContent.Pdf }
                val cachedFile = (state.preview?.content as ArtifactContent.Pdf).source.file
                assertTrue(cachedFile.isFile)

                // Evicting the owning chat removes its cached PDF file.
                unavailableChat.value = CHAT_PERSONAL
                runCurrent()
                api.service.artifacts.pdfs.awaitMaintenance()
                assertFalse("Expected cached PDF deleted on chat eviction", cachedFile.exists())

                // Re-open, then revoke access with 403 and confirm eviction on refresh.
                unavailableChat.value = null
                runCurrent()
                model.select(null)
                model.select(pdfId, ArtifactItem(pdfId, "Private PDF", ArtifactKind.Pdf, null))
                val reopened = model.state.first { it.preview?.content is ArtifactContent.Pdf }
                val reopenedFile = (reopened.preview?.content as ArtifactContent.Pdf).source.file
                assertTrue(reopenedFile.isFile)

                denied = true
                model.pause()
                model.resume()
                val revoked = model.state.first { it.preview?.problem == ArtifactProblem.Denied }
                assertNull(revoked.preview?.content)
                api.service.artifacts.pdfs.awaitMaintenance()
                assertFalse("Expected cached PDF deleted on revocation", reopenedFile.exists())
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }
}
