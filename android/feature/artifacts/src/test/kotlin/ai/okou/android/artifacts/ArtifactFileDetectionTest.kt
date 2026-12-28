package ai.okou.android.artifacts

import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.assertAllTrue
import ai.okou.android.chat.ChatAttachmentReference
import android.net.Uri
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactFileDetectionTest {
    @Test
    fun detectsPdfAndZipByMimeTypeAndExtension() {
        assertEquals(Kind.Pdf, fileArtifactKind("application/pdf", "document"))
        assertEquals(Kind.Pdf, fileArtifactKind("application/pdf; charset=utf-8", "document"))
        assertEquals(Kind.Pdf, fileArtifactKind("application/octet-stream", "Report.PDF"))
        assertEquals(Kind.Pdf, fileArtifactKind("", "quarterly.pdf"))
        assertEquals(Kind.File, fileArtifactKind("text/plain", "notes.pdf"))
        assertEquals(Kind.File, fileArtifactKind("application/octet-stream", "archive.bin"))
        assertEquals(Kind.Zip, fileArtifactKind("application/octet-stream", "archive.zip"))
        assertEquals(Kind.Zip, fileArtifactKind("application/zip", "bundle"))

        for (url in
            listOf(
                "https://app.okou.ai/artifacts/j0cekeay38.pdf",
                "/api/web/file-url?file_id=file-pdf-1&filename=spec.pdf",
                "https://cdn.okou.io/artifacts/j0cekeay38.pdf",
            )) {
            val parsed = parseMessageArtifact(url, "https://app.okou.ai")
            assertEquals(Kind.Pdf, parsed?.kind)
            assertFalse(checkNotNull(parsed).mayRenderInlineMedia)
        }

        val chatAttachment = ChatAttachmentReference("f-1", "brief.pdf", "application/octet-stream")
        assertEquals(Kind.Pdf, parsePreviewTarget(chatAttachment.attachmentPreviewId()).directKind)
        val previewState = ArtifactPreviewState(chatAttachment.attachmentPreviewId(), item = null)
        assertAllTrue(previewState.isPdf, previewState.isFullScreenMedia)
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
            val diagnostic = "Expected unsafe URI rejected: $unsafe"
            assertNull(diagnostic, validatePdfExternalLink(Uri.parse(unsafe)))
        }
    }

    @Test
    fun resolvesPreviewableDocumentExtensionsToConcreteMimeTypes() {
        val expected =
            mapOf(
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
            ) +
                listOf("txt", "log", "ts", "kt", "py", "toml", "ini", "sh", "sql", "diff")
                    .associateWith { "text/plain" }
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

        val actual = artifactFileTypeForFilename("application/octet-stream", "Dockerfile")
        assertEquals("text/plain", actual)

        assertEquals("application/zip", artifactFileType("application/zip", "md"))
        assertFalse(isPreviewableDocument("application/zip", "fake.md"))
        assertFalse(isPreviewableDocument("image/png", "notes.txt"))

        val expectedText = "application/octet-stream"
        assertEquals(expectedText, artifactFileType("application/octet-stream", "html"))
        assertFalse(isPreviewableDocument("application/octet-stream", "archive.zip"))
    }

    @Test
    fun thumbnailSkipsCoilDecodeForDirectPdfUrls() = runTest {
        ArtifactsTestApi().use { api ->
            val pdfFetches = AtomicInteger()
            api.onPath("/artifact-bytes/direct.pdf") {
                pdfFetches.incrementAndGet()
                MockResponse().setBody("%PDF-1.7 direct")
            }
            val directPdfUrl =
                api.server.url("/artifact-bytes/direct.pdf?X-Amz-Signature=sig1").toString()
            val read = api.artifacts.thumbnail(directPdfUrl, edge = 120)
            assertNull(checkNotNull(read).image)
            assertEquals(0, pdfFetches.get())
        }
    }

    @Test
    fun skipsThumbnailFetchForDirectZipUrlsAndNormalizesOctetStreamSaveType() = runTest {
        ArtifactsTestApi().use { api ->
            val zipFetches = AtomicInteger()
            api.onPath("/artifact-bytes/direct.zip") {
                zipFetches.incrementAndGet()
                MockResponse().setBody("PK")
            }
            api.onPath("/api/web/file-url") {
                fileUrlResponse(api.server.url("/artifact-bytes/direct.zip").toString())
            }
            val directUrl =
                api.server.url("/artifact-bytes/direct.zip?X-Amz-Signature=sig1").toString()
            val read = api.artifacts.thumbnail(directUrl, edge = 120)
            assertNull(checkNotNull(read).image)
            assertEquals(0, zipFetches.get())

            val chatZipId =
                ChatAttachmentReference("chat-octet-zip", "Bundle.ZIP", "application/octet-stream")
                    .attachmentPreviewId()
            val info = api.artifacts.info(chatZipId)
            assertEquals(Kind.Zip, info.item.kind)
            assertEquals("application/zip", info.resolvedAccess?.save?.contentType)
        }
    }
}
