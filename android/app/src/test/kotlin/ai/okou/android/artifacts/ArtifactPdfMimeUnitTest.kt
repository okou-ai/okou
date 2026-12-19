package ai.okou.android.artifacts

import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.isAttachmentPdf
import ai.okou.android.chat.resolvedContentType
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactPdfMimeUnitTest {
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
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", "archive.bin"))
        assertEquals(ArtifactKind.Zip, fileArtifactKind("application/octet-stream", "archive.zip"))
        assertEquals(ArtifactKind.Zip, fileArtifactKind("application/zip", "bundle"))

        for (url in
            listOf(
                "https://app.okou.ai/artifacts/j0cekeay38.pdf",
                "/api/web/file-url?file_id=file-pdf-1&filename=spec.pdf",
                "https://cdn.okou.io/artifacts/j0cekeay38.pdf",
            )) {
            val parsed = parseMessageArtifact(url, "https://app.okou.ai")
            assertEquals(ArtifactKind.Pdf, parsed?.kind)
            assertFalse(checkNotNull(parsed).mayRenderInlineMedia)
        }

        val chatAttachment = ChatAttachmentReference("f-1", "brief.pdf", "application/octet-stream")
        assertEquals(
            ArtifactKind.Pdf,
            parsePreviewTarget(chatAttachment.attachmentPreviewId()).directKind,
        )
        val previewState = ArtifactPreviewState(chatAttachment.attachmentPreviewId(), item = null)
        assertTrue(previewState.isPdf)
        assertTrue(previewState.isFullScreenMedia)

        val mimeDraft = DraftChatAttachment("k1", "unnamed", "application/pdf")
        assertTrue(mimeDraft.isAttachmentPdf)
        assertEquals("application/pdf", mimeDraft.resolvedContentType())

        val extDraft = DraftChatAttachment("k2", "Design.PDF", "application/octet-stream")
        assertTrue(extDraft.isAttachmentPdf)
        assertEquals("application/pdf", extDraft.resolvedContentType())

        assertFalse(DraftChatAttachment("k3", "fake.pdf", "text/plain").isAttachmentPdf)
        assertFalse(DraftChatAttachment("k4", "notes.txt", "text/plain").isAttachmentPdf)
    }

    @Test
    fun resolvesPreviewableDocumentExtensionsToConcreteMimeTypes() {
        val expected =
            mapOf(
                "txt" to "text/plain",
                "log" to "text/plain",
                "md" to "text/markdown",
                "markdown" to "text/markdown",
                "csv" to "text/csv",
                "tsv" to "text/tab-separated-values",
                "json" to "application/json",
                "xml" to "application/xml",
                "yaml" to "text/yaml",
                "yml" to "text/yaml",
                "css" to "text/css",
                "js" to "text/javascript",
                "ts" to "text/plain",
                "kt" to "text/plain",
                "py" to "text/plain",
                "toml" to "text/plain",
                "ini" to "text/plain",
                "sh" to "text/plain",
                "sql" to "text/plain",
                "diff" to "text/plain",
            )
        for ((extension, mime) in expected) {
            val upper = extension.uppercase(Locale.ROOT)
            assertEquals(mime, artifactFileType("application/octet-stream", extension))
            assertEquals(mime, artifactFileType("", extension))
            assertEquals(mime, artifactFileType("", upper))
            assertTrue(isPreviewableDocument("application/octet-stream", "sample.$extension"))
            assertTrue(isPreviewableDocument("", "SAMPLE.$upper"))
        }
        assertEquals("application/pdf", artifactFileType("", "PDF"))
        assertEquals("image/png", artifactFileType("", "PNG"))

        assertEquals(
            "text/plain",
            artifactFileTypeForFilename("application/octet-stream", "Dockerfile"),
        )
        assertTrue(isPreviewableDocument("application/octet-stream", "Makefile"))
        assertTrue(isPreviewableDocument("application/octet-stream", "README"))

        assertEquals("application/zip", artifactFileType("application/zip", "md"))
        assertFalse(isPreviewableDocument("application/zip", "fake.md"))
        assertFalse(isPreviewableDocument("image/png", "notes.txt"))

        assertEquals(
            "application/octet-stream",
            artifactFileType("application/octet-stream", "html"),
        )
        assertFalse(isPreviewableDocument("application/octet-stream", "index.html"))
        assertFalse(isPreviewableDocument("application/octet-stream", "archive.zip"))

        assertEquals(
            "text/markdown",
            DraftChatAttachment("k5", "brief.md", "application/octet-stream").resolvedContentType(),
        )
        assertEquals(
            "application/json",
            DraftChatAttachment("k6", "payload.json", "application/octet-stream")
                .resolvedContentType(),
        )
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
}
