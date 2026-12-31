package ai.okou.android.artifacts

import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.chat.*
import ai.okou.android.toJsonResponse
import android.graphics.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class MessageArtifactResolutionTest {
    private val fileApi = "/api/web/file-url?file_id="

    private fun withApi(block: suspend TestScope.(ArtifactsTestApi) -> Unit) = runTest {
        ArtifactsTestApi().use { block(it) }
    }

    private fun recordPaths(api: ArtifactsTestApi, encoded: Boolean = false): List<String> {
        val seen = CopyOnWriteArrayList<String>()
        api.commandResponse = { req ->
            seen += if (encoded) req.requestUrl?.encodedPath.orEmpty() else req.path.orEmpty()
            null
        }
        return seen
    }

    private suspend fun ArtifactService.readInlineWithName(link: String): Pair<Bitmap?, String?> {
        var granted: String? = null
        val bmp =
            readInlineImage(link, 120, onAuthorized = { granted = it.filename }, onCached = {})
        return bmp to granted
    }

    @Test
    fun trustedCanonicalUrlsUseReferenceGrantsForFilesThumbnailsAndInlineCovers() = withApi { api ->
        val ref = "j0cekeay38.png"
        val cover = "coverfile1.png"
        val origUrl = api.server.url("/downloads/original.png").toString()
        val coverUrl = api.server.url("/downloads/cover.png").toString()
        val coverRef = "https://pr-42-platform.vm7.ai/artifacts/$cover"
        val origBytes = samplePng(8, Color.RED)
        val coverBytes = samplePng(8, Color.BLUE)
        val seen = CopyOnWriteArrayList<String>()
        val auth = CopyOnWriteArrayList<String?>()
        api.commandResponse = { req ->
            val path = req.requestUrl?.encodedPath.orEmpty()
            seen += path
            when (path) {
                "/api/artifact-references/$ref",
                "/api/artifact-references/$cover" -> {
                    val isCover = path.endsWith(cover)
                    val url = if (isCover) coverUrl else origUrl
                    val name = if (isCover) cover else ref
                    val preview = if (isCover) "null" else "\"$coverRef\""
                    """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","downloadAllowed":true,"filename":"$name","contentType":"image/png","previewImageUrl":$preview,"target":{"kind":"file","id":"11111111-1111-4111-8111-111111111111"}}"""
                        .toJsonResponse()
                }
                "/downloads/original.png",
                "/downloads/cover.png" -> {
                    auth += req.getHeader("Authorization")
                    pngResponse(if (path.endsWith("cover.png")) coverBytes else origBytes)
                }
                else -> null
            }
        }
        val svc = api.artifacts
        val apiOrigin = api.server.url("/").toString().removeSuffix("/")
        for (origin in listOf("", apiOrigin, "https://www.okou.ai", "https://pr-42-app.vm7.ai")) {
            val link = "$origin/artifacts/$ref#page=2"
            val info = svc.info(link)
            assertEquals(link, ref, info.item.title)
            assertEquals(link, origUrl, info.resolvedAccess?.url?.toString())
            val file = (info.resource as ArtifactResource.File).copy(url = link)
            assertEquals(link, origUrl, svc.fileAccess(file, info.item).url?.toString())
            assertEquals(
                link,
                Color.RED,
                checkNotNull(svc.thumbnail(link)?.image).bitmap.getPixel(0, 0),
            )
            val updatedInfo = info.copy(resource = file.copy(cover = "/artifacts/$ref"))
            assertNull(link, svc.independentThumbnailUrl(updatedInfo, info.resolvedAccess?.url))
            val (inline, granted) = svc.readInlineWithName(link)
            assertEquals(link, ref, granted)
            assertEquals(link, Color.BLUE, checkNotNull(inline).getPixel(0, 0))
        }
        for (p in
            listOf(
                "/api/artifact-references/$ref",
                "/api/artifact-references/$cover",
                "/downloads/original.png",
                "/downloads/cover.png",
            )) assertTrue("Expected $p", p in seen)
        assertTrue(auth.isNotEmpty())
        assertTrue(auth.all { it == null })
    }

    @Test
    fun signedCanonicalShapedAndExternalFilesKeepDirectTransferIdentity() = withApi { api ->
        val seen = recordPaths(api, encoded = true)
        val signed =
            api.server
                .url("/artifacts/j0cekeay38.png?signature=a%2Bb&to=you@example.org")
                .toString() + "#page=2"
        val badUuid = api.server.url("/artifacts/01937f5e1a2b0c3d0e4f5a6b7c8d9e0f.png").toString()
        val svc = api.artifacts
        for (link in
            listOf(
                signed,
                badUuid,
                "https://files.example.org/artifacts/j0cekeay38.png?signature=example#page=2",
            )) {
            val file = ArtifactResource.File(link, "photo.png", "image/png", null)
            val access = svc.fileAccess(file, ArtifactItem(link, "Photo", Kind.Image, null))
            assertEquals(link, link, access.url?.toString())
        }
        assertTrue(seen.isEmpty())
        with(svc) {
            val r2 =
                checkNotNull(
                    parseHttpsUrl(
                        "https://bucket.r2.cloudflarestorage.com/photo.png?X-Amz-Signature=example",
                    ),
                )
            val expected =
                "https://a.okou.io/cdn-cgi/image/width=120,height=108,fit=scale-down,format=auto,quality=85,metadata=none/$r2"
            assertEquals(expected, r2.inlineThumbnail(120, "image/png")?.toString())
        }
    }

    @Test
    fun conversationLinksKeepConfiguredOriginsAndFragmentsAndRejectTraversal() =
        withArtifactCatalogModel { api, model, _ ->
            fun parse(raw: String) =
                model.parseArtifact(conversationLink(raw) as ConversationLink.Web)?.previewLink
            val apiOrigin = api.server.url("/").toString().removeSuffix("/")
            assertEquals("${fileApi}file-1", parse("$apiOrigin${fileApi}file-1"))
            val actual = parse("https://pr-42-app.vm7.ai/artifacts/j0cekeay38.png#page=2")
            assertEquals("/artifacts/j0cekeay38.png#page=2", actual)
            assertEquals("${fileApi}file-1", parse("${fileApi}file-1"))
            for (bad in
                listOf(
                    "https://app.okou.ai/parent/../artifacts/j0cekeay38.png",
                    "https://pr-42-app.vm7.ai/parent/%2e%2E/artifacts/j0cekeay38.png",
                    "https://app.okou.ai/parent/..${fileApi}file-1",
                    "https://app.okou.ai/parent/%2e%2E${fileApi}file-1",
                    "https://www.okou.ai${fileApi}file-1",
                )) {
                assertNull(bad, model.parseArtifact(bad))
                assertNull(bad, parse(bad))
            }
        }

    @Test
    fun publishedFileResolvesDirectlyWithoutArtifactDetailOrSitePreviewCalls() = withApi { api ->
        val seen = recordPaths(api)
        val url = "https://a.okou.io/j0cekeay38.png"
        val svc = api.artifacts
        val info = svc.info(url)
        assertEquals("j0cekeay38.png", info.item.title)
        assertEquals(Kind.Image, info.item.kind)
        assertTrue(info.resource is ArtifactResource.File)
        assertEquals(url, info.resolvedAccess?.url?.toString())
        assertEquals("image/png", info.resolvedAccess?.type)
        assertNotNull(info.resolvedAccess?.save)

        val inline = svc.info(checkNotNull(inlineImageSource(url)))
        assertEquals("j0cekeay38.png", inline.item.title)
        assertEquals("image/png", inline.resolvedAccess?.type)
        assertEquals(false, inline.resolvedAccess?.previewOnly)
        assertNotNull(inline.resolvedAccess?.save)

        val ext = svc.info("${ExternalImagePreviewPrefix}https://cdn.example.test/photo.png")
        assertEquals(true, ext.resolvedAccess?.previewOnly)
        assertNull(ext.resolvedAccess?.save)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun missingPublishedFilePreviewClearsUnverifiedMetadataAndRevokesInlineImage() =
        withArtifactCatalogModel { api, model, _ ->
            model.setActive(true, showCatalog = false)
            val missing = api.server.url("/artifacts/j0cekeay38.v1.md").toString()
            model.select(missing)
            val failed =
                model.observePreview(missing).first { it?.problem == ArtifactProblem.Missing }
            assertNull(failed?.item)
            assertNull(failed?.info)
            assertNull(failed?.access)
            val expectedSet = setOf("$ExternalImagePreviewPrefix$missing")
            assertEquals(expectedSet, model.inlineImages.unavailableSources(TEST_CHAT_PERSONAL))
            assertEquals(Kind.Image, model.parseArtifactKind("https://a.okou.io/j0cekeay38.png"))
            assertEquals(Kind.Video, model.parseArtifactKind("${fileApi}file-1&filename=demo.mp4"))
            for (vid in
                listOf(
                    "${fileApi}file-1&filename=demo.mp4",
                    "/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.mp4",
                    externalMediaPreviewId("https://cdn.example.org/clip.avi"),
                    externalMediaPreviewId("https://cdn.example.org/stream.flv"),
                    externalMediaPreviewId("https://cdn.example.org/mobile.3g2"),
                    externalMediaPreviewId("https://cdn.example.org/movie.mpeg"),
                    externalMediaPreviewId("https://cdn.example.org/clip.ogv"),
                    externalMediaPreviewId("https://cdn.example.org/capture.m2ts"),
                )) assertTrue(vid, model.inlineImages.isKnownVideo(TEST_CHAT_PERSONAL, vid))
            assertNull(externalVideoMimeType("https://cdn.example.org/app.ts".toHttpUrl()))
            assertNull(externalVideoMimeType("https://cdn.example.org/photo.avif".toHttpUrl()))
            val actual = model.knownArtifactKind("${fileApi}file-unknown", TEST_CHAT_PERSONAL)
            assertEquals(Kind.File, actual)

            val imgBytes = samplePng()
            val imgEndpoint = api.server.url("/downloads/chart.png").toString()
            val revoke = AtomicBoolean(false)
            api.commandResponse = { req ->
                when (req.path) {
                    "${fileApi}file-labeled" ->
                        if (revoke.get()) MockResponse().setResponseCode(403)
                        else fileUrlResponse(imgEndpoint)
                    "/downloads/chart.png" -> pngResponse(imgBytes)
                    else -> null
                }
            }
            val upload = "${fileApi}file-labeled&filename=Blueprint"
            val ready =
                model.inlineImages
                    .observe(InlineImageRequest(TEST_CHAT_PERSONAL, upload, 120))
                    .first { it?.status == InlineImageStatus.Ready }
            assertEquals("Blueprint", ready?.grant?.filename)
            assertEquals(Kind.Image, model.knownArtifactKind(upload, TEST_CHAT_PERSONAL))
            assertEquals(Kind.Image, model.knownArtifactKind(upload))

            revoke.set(true)
            model.select(upload)
            model.observePreview(upload).first { it?.problem == ArtifactProblem.Denied }
            assertTrue(upload in model.inlineImages.unavailableSources(TEST_CHAT_PERSONAL))
        }

    @Test
    fun svgArtifactsDecodeInPreviewWithoutCoverAndPublishedInlineThumbnailsUseResizeTransforms() =
        withArtifactCatalogModel { api, model, _ ->
            model.setActive(true, showCatalog = false)
            val svgBody =
                """<svg xmlns="http://www.w3.org/2000/svg" width="48" height="36" viewBox="0 0 48 36"><rect width="48" height="36" fill="#2563eb"/></svg>"""
            val svgUrl = api.server.url("/artifacts/j0cekeay38.v1.svg").toString()
            api.onPath("/artifacts/j0cekeay38.v1.svg") {
                MockResponse().setHeader("Content-Type", "image/svg+xml").setBody(svgBody)
            }
            api.onPath("/api/artifact-references/denied-cover.png") {
                MockResponse().setResponseCode(403)
            }

            val svc = api.artifacts
            model.select(svgUrl)
            val resolvedOrNull =
                model.observePreview(svgUrl).first { it?.content != null || it?.problem != null }
            val resolved = checkNotNull(resolvedOrNull)
            assertNull(resolved.problem)
            assertEquals(false, resolved.access?.isRasterImage)
            assertNotNull(resolved.access?.save)
            val bmp = (resolved.content as ArtifactContent.Image).bitmap
            assertTrue(bmp.width > 0)
            assertTrue(bmp.height > 0)

            val fallback =
                svc.fileContent(
                    ArtifactResource.File(
                        svgUrl,
                        "j0cekeay38.v1.svg",
                        "image/svg+xml",
                        "/artifacts/denied-cover.png",
                    ),
                    checkNotNull(resolved.access),
                )
            assertTrue(fallback is ArtifactContent.Image)

            with(svc) {
                fun checkThumb(raw: String, w: Int, expected: String) {
                    val url = checkNotNull(parseHttpsUrl(raw))
                    assertEquals(
                        "$raw @ $w",
                        expected,
                        url.inlineThumbnail(w, "image/png")?.toString(),
                    )
                }
                val short = "https://a.okou.io/j0cekeay38.png"
                val cdn = "https://cdn.vm0.io"
                fun thumbnail(dimensions: String) =
                    "$short?thumbnail=1&$dimensions&fit=scale-down&quality=85"
                checkThumb(short, 400, thumbnail("width=400&height=360"))
                checkThumb(short, 3000, thumbnail("width=2048&height=2048"))
                val url = short.toHttpUrl()
                val square = url.inlineThumbnail(128, "image/*", 128)
                assertEquals(thumbnail("width=128&height=128"), square.toString())
                val page = url.inlineThumbnail(588, "image/png", InlineImageRequest.PAGE_HEIGHT)
                assertEquals(thumbnail("width=588"), page.toString())
                assertEquals(
                    "$cdn/cdn-cgi/image/width=720,height=1440,fit=scale-down,format=auto,quality=85,metadata=none/photo.png",
                    "$cdn/photo.png".toHttpUrl().inlineThumbnail(720, "image/png", 1440).toString(),
                )
                checkThumb("$short?thumbnail=1&width=200", 400, "$short?thumbnail=1&width=200")
                checkThumb(
                    "$cdn/artifacts/user_1/dir/photo.png",
                    400,
                    "$cdn/cdn-cgi/image/width=400,height=360,fit=scale-down,format=auto,quality=85,metadata=none/artifacts/user_1/dir/photo.png",
                )
            }
        }
}
