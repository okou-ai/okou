package ai.okou.android.artifacts

import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.chat.ChatAttachmentReference
import android.net.Uri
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
    fun nonImageDownloadsSkipThumbnailFetches() = runTest {
        ArtifactsTestApi().use { api ->
            val requests = AtomicInteger()
            for (extension in listOf("pdf", "zip")) {
                val path = "/artifact-bytes/direct.$extension"
                api.onPath(path) {
                    requests.incrementAndGet()
                    MockResponse().setResponseCode(404)
                }
                val url = api.server.url("$path?X-Amz-Signature=sig1").toString()
                assertNull(checkNotNull(api.artifacts.thumbnail(url, edge = 120)).image)
            }
            assertEquals(0, requests.get())
        }
    }

    @Test
    fun zipAttachmentResolvesOctetStreamSaveType() = runTest {
        ArtifactsTestApi().use { api ->
            api.onPath("/api/web/file-url") {
                fileUrlResponse(api.server.url("/artifact-bytes/direct.zip").toString())
            }
            val chatZipId =
                ChatAttachmentReference("chat-octet-zip", "Bundle.ZIP", "application/octet-stream")
                    .attachmentPreviewId()
            val info = api.artifacts.info(chatZipId)
            assertEquals(Kind.Zip, info.item.kind)
            assertEquals("application/zip", info.resolvedAccess?.save?.contentType)
        }
    }
}
