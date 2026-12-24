package ai.okou.android.artifacts

import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.jsonResponse
import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class MessageArtifactCoversTest {
    private fun withApi(block: suspend TestScope.(ArtifactsTestApi) -> Unit) = runTest {
        ArtifactsTestApi().use { block(it) }
    }

    private fun pngOf(width: Int, height: Int, color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return ByteArrayOutputStream()
            .also {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
            }
            .toByteArray()
    }

    @Test
    fun coverWidthBucketQuantizesAndBoundsRenderedCardWidths() {
        assertEquals(256, MessageCoverRequest.coverWidthBucket(0))
        assertEquals(256, MessageCoverRequest.coverWidthBucket(100))
        assertEquals(448, MessageCoverRequest.coverWidthBucket(432))
        assertEquals(704, MessageCoverRequest.coverWidthBucket(656))
        assertEquals(800, MessageCoverRequest.coverWidthBucket(769))
        assertEquals(800, MessageCoverRequest.coverWidthBucket(1140))
        assertEquals(800, MessageCoverRequest.coverWidthBucket(Int.MAX_VALUE))
    }

    @Test
    fun referenceCoverResolvesSizeInSingleInfoRequestWithoutCatalogLookup() = withApi { api ->
        val refWithSize = "sizedfile1.csv"
        val refLegacy = "legacyfil1.csv"
        val fileUrl = api.server.url("/downloads/report.csv").toString()
        val seen = CopyOnWriteArrayList<String>()
        api.commandResponse = { req ->
            val path = req.requestUrl?.encodedPath.orEmpty()
            seen += path
            when (path) {
                "/api/artifact-references/$refWithSize" ->
                    jsonResponse(
                        """{"url":"$fileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$fileUrl","downloadAllowed":true,"filename":"report.csv","contentType":"text/csv","sizeBytes":245760,"artifactId":"art-sized-1","target":{"kind":"file","id":"11111111-1111-4111-8111-111111111111"}}""",
                    )
                "/api/artifact-references/$refLegacy" ->
                    jsonResponse(
                        """{"url":"$fileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$fileUrl","downloadAllowed":true,"filename":"legacy.csv","contentType":"text/csv","artifactId":"art-legacy-1","target":{"kind":"file","id":"22222222-2222-4222-8222-222222222222"}}""",
                    )
                else -> null
            }
        }
        val covers =
            MessageArtifactCovers(api.artifacts, backgroundScope) { ArtifactProblem.Temporary }
        val sized =
            covers
                .observe(
                    MessageCoverRequest(
                        threadId = "thread-1",
                        link = "/artifacts/$refWithSize",
                        hasPicture = false,
                        maxWidth = 0,
                    ),
                )
                .first { it.status != MessageCoverStatus.Loading }
        assertEquals(MessageCoverStatus.Missing, sized.status)
        assertEquals("report.csv", sized.filename)
        assertEquals(245760L, sized.sizeBytes)

        val legacy =
            covers
                .observe(
                    MessageCoverRequest(
                        threadId = "thread-1",
                        link = "/artifacts/$refLegacy",
                        hasPicture = false,
                        maxWidth = 0,
                    ),
                )
                .first { it.status != MessageCoverStatus.Loading }
        assertEquals(MessageCoverStatus.Missing, legacy.status)
        assertEquals("legacy.csv", legacy.filename)
        assertNull(legacy.sizeBytes)

        assertFalse(seen.any { it.startsWith("/api/artifacts/catalog/") })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun coverDecodingBoundsSlidesToBoxAndKeepsCroppedDocumentsFullWidth() = withApi { api ->
        val slideRef = "slide00001.pptx"
        val docRef = "document01.pdf"
        val slideCoverUrl = api.server.url("/covers/slide.png").toString()
        val docCoverUrl = api.server.url("/covers/doc.png").toString()
        val slideFileUrl = api.server.url("/downloads/deck.pptx").toString()
        val docFileUrl = api.server.url("/downloads/spec.pdf").toString()
        val slideBytes = pngOf(1600, 1200, Color.BLUE)
        val docBytes = pngOf(1000, 1400, Color.GREEN)
        api.commandResponse = { req ->
            when (req.requestUrl?.encodedPath) {
                "/api/artifact-references/$slideRef" ->
                    jsonResponse(
                        """{"url":"$slideFileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$slideFileUrl","downloadAllowed":true,"filename":"deck.pptx","contentType":"application/vnd.openxmlformats-officedocument.presentationml.presentation","sizeBytes":1048576,"previewImageUrl":"$slideCoverUrl","target":{"kind":"file","id":"33333333-3333-4333-8333-333333333333"}}""",
                    )
                "/api/artifact-references/$docRef" ->
                    jsonResponse(
                        """{"url":"$docFileUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$docFileUrl","downloadAllowed":true,"filename":"spec.pdf","contentType":"application/pdf","sizeBytes":524288,"previewImageUrl":"$docCoverUrl","target":{"kind":"file","id":"44444444-4444-4444-8444-444444444444"}}""",
                    )
                "/covers/slide.png" -> pngResponse(slideBytes)
                "/covers/doc.png" -> pngResponse(docBytes)
                else -> null
            }
        }
        val covers =
            MessageArtifactCovers(api.artifacts, backgroundScope) { ArtifactProblem.Temporary }
        val slide =
            covers
                .observe(
                    MessageCoverRequest(
                        threadId = "thread-1",
                        link = "/artifacts/$slideRef",
                        hasPicture = true,
                        maxWidth = 640,
                        maxHeight = 360,
                    ),
                )
                .first { it.status != MessageCoverStatus.Loading }
        assertEquals(MessageCoverStatus.Ready, slide.status)
        assertEquals(1048576L, slide.sizeBytes)
        val slideBitmap = checkNotNull(slide.bitmap)
        assertEquals(480, slideBitmap.width)
        assertEquals(360, slideBitmap.height)

        val doc =
            covers
                .observe(
                    MessageCoverRequest(
                        threadId = "thread-1",
                        link = "/artifacts/$docRef",
                        hasPicture = true,
                        maxWidth = 640,
                        maxHeight = null,
                    ),
                )
                .first { it.status != MessageCoverStatus.Loading }
        assertEquals(MessageCoverStatus.Ready, doc.status)
        assertEquals(524288L, doc.sizeBytes)
        val docBitmap = checkNotNull(doc.bitmap)
        assertEquals(640, docBitmap.width)
        assertEquals(896, docBitmap.height)
    }

    @Test
    fun thumbnailResizeTransformsMatchSlideAndDocumentCoverShapes() = withApi { api ->
        with(api.artifacts) {
            val r2 =
                checkNotNull(
                    parseHttpsUrl(
                        "https://bucket.r2.cloudflarestorage.com/private-artifacts/id/cover.png?X-Amz-Signature=sig",
                    ),
                )
            assertEquals(
                "https://a.okou.io/cdn-cgi/image/width=800,height=450,fit=scale-down,format=auto,quality=85,metadata=none/$r2",
                r2.inlineThumbnail(800, "image/*", 450)?.toString(),
            )
            assertEquals(
                "https://a.okou.io/cdn-cgi/image/width=800,fit=scale-down,format=auto,quality=85,metadata=none/$r2",
                r2.inlineThumbnail(800, "image/*", InlineImageRequest.PAGE_HEIGHT)?.toString(),
            )
            val staticCover = "https://static.okou.io/templates/cover.png".toHttpUrl()
            assertNotNull(staticCover.inlineThumbnail(640, "image/*", 360))
            assertEquals(
                "https://static.okou.io/cdn-cgi/image/width=640,fit=scale-down,format=auto,quality=85,metadata=none/templates/cover.png",
                staticCover
                    .inlineThumbnail(640, "image/*", InlineImageRequest.PAGE_HEIGHT)
                    ?.toString(),
            )
        }
    }
}
