package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.conversationLink
import ai.okou.android.jsonResponse
import android.graphics.Bitmap
import android.graphics.Color
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
class MessageArtifactResolutionTest {
    private val fileApi = "/api/web/file-url?file_id="

    private fun withApi(block: suspend TestScope.(ChatListApiFixture) -> Unit) = runTest {
        ChatListApiFixture().use { block(it) }
    }

    private suspend fun TestScope.withCatalogModel(
        service: ArtifactService,
        activate: Boolean = true,
        block: suspend (ArtifactCatalogModel) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            val model = ArtifactCatalogModel(service) { throw it }
            owners.put("catalog", model)
            if (activate) model.setActive(true, showCatalog = false)
            block(model)
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    private fun withApiModel(
        block: suspend TestScope.(ChatListApiFixture, ArtifactCatalogModel) -> Unit,
    ) = withApi { api -> withCatalogModel(api.service.artifacts) { block(api, it) } }

    private fun pngBytes(size: Int = 16, color: Int? = null): ByteArray {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        if (color != null) bmp.eraseColor(color)
        return ByteArrayOutputStream()
            .also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            .toByteArray()
    }

    private fun pngResponse(bytes: ByteArray) =
        MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(bytes))

    private fun fileUrlJson(url: String, dl: String = url) =
        jsonResponse(
            """{"url":"$url","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$dl","publicUrl":null,"previewImageUrl":null}""",
        )

    private fun recordPaths(api: ChatListApiFixture, encoded: Boolean = false): List<String> {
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
        val coverRef = "https://pr-42-platform.vm6.ai/artifacts/$cover"
        val origBytes = pngBytes(8, Color.RED)
        val coverBytes = pngBytes(8, Color.BLUE)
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
                    jsonResponse(
                        """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","downloadAllowed":true,"filename":"$name","contentType":"image/png","previewImageUrl":$preview,"target":{"kind":"file","id":"11111111-1111-4111-8111-111111111111"}}""",
                    )
                }
                "/downloads/original.png",
                "/downloads/cover.png" -> {
                    auth += req.getHeader("Authorization")
                    pngResponse(if (path.endsWith("cover.png")) coverBytes else origBytes)
                }
                else -> null
            }
        }
        val svc = api.service.artifacts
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
            assertNull(
                link,
                svc.independentThumbnailUrl(
                    info.copy(resource = file.copy(cover = "/artifacts/$ref")),
                    info.resolvedAccess?.url,
                ),
            )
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
            )) {
            assertTrue("Expected $p", p in seen)
        }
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
        val svc = api.service.artifacts
        for (link in
            listOf(
                signed,
                badUuid,
                "https://files.example.org/artifacts/j0cekeay38.png?signature=example#page=2",
            )) {
            val access =
                svc.fileAccess(
                    ArtifactResource.File(link, "photo.png", "image/png", null),
                    ArtifactItem(link, "Photo", ArtifactKind.Image, null),
                )
            assertEquals(link, link, access.url?.toString())
        }
        assertTrue(seen.isEmpty())
        with(svc) {
            val r2 =
                checkNotNull(
                    artifactHttpsUrl(
                        "https://bucket.r2.cloudflarestorage.com/photo.png?X-Amz-Signature=example",
                    ),
                )
            assertEquals(
                "https://a.okou.io/cdn-cgi/image/width=120,height=108,fit=scale-down,format=auto,quality=85,metadata=none/$r2",
                r2.inlineThumbnail(120, "image/png")?.toString(),
            )
        }
        withCatalogModel(svc, activate = false) { model ->
            fun parse(raw: String) =
                model.parseArtifactLink(conversationLink(raw) as ConversationLink.Web)
            assertEquals(
                "/artifacts/j0cekeay38.png#page=2",
                parse("https://pr-42-app.vm7.ai/artifacts/j0cekeay38.png#page=2"),
            )
            assertEquals("${fileApi}file-1", parse("${fileApi}file-1"))
            for (bad in
                listOf(
                    "https://app.okou.ai/parent/../artifacts/j0cekeay38.png",
                    "https://pr-42-app.vm7.ai/parent/%2e%2E/artifacts/j0cekeay38.png",
                    "https://app.okou.ai/parent/..${fileApi}file-1",
                    "https://app.okou.ai/parent/%2e%2E${fileApi}file-1",
                    "https://www.okou.ai${fileApi}file-1",
                )) {
                assertNull(bad, parse(bad))
            }
        }
    }

    @Test
    fun authenticatedWebFileResolvesAndSavesViaExistingFileUrlEndpoint() = withApi { api ->
        val payload = "quarterly-summary".toByteArray()
        val fileUrl = api.server.url("/downloads/report.txt").toString()
        val imgUrl = api.server.url("/downloads/architecture-diagram.png").toString()
        val seen = CopyOnWriteArrayList<String>()
        val png = pngBytes()
        api.commandResponse = { req ->
            val path = req.path.orEmpty()
            seen += path
            when (path) {
                "${fileApi}file-42" -> fileUrlJson(fileUrl)
                "${fileApi}file-bare-img" -> fileUrlJson("$imgUrl?sig=1", imgUrl)
                "/downloads/architecture-diagram.png?sig=1" -> pngResponse(png)
                "/downloads/report.txt" -> MockResponse().setBody(payload.decodeToString())
                else -> null
            }
        }
        val svc = api.service.artifacts
        suspend fun check(
            link: String,
            title: String,
            kind: ArtifactKind,
            type: String? = null,
        ): ArtifactInfo {
            val info = svc.info(link)
            assertEquals(link, title, info.item.title)
            assertEquals(link, kind, info.item.kind)
            if (type != null) assertEquals(link, type, info.resolvedAccess?.type)
            return info
        }
        val info = check("${fileApi}file-42&filename=report.txt", "report.txt", ArtifactKind.File)
        assertTrue(info.resource is ArtifactResource.File)
        assertEquals(fileUrl, info.resolvedAccess?.url?.toString())
        val out = ByteArrayOutputStream()
        svc.save(checkNotNull(info.resolvedAccess?.save)) { out }
        assertArrayEquals(payload, out.toByteArray())

        val bareImg = "${fileApi}file-bare-img"
        check(bareImg, "architecture-diagram.png", ArtifactKind.Image, "image/png")
        val (bmp, granted) = svc.readInlineWithName(bareImg)
        assertNotNull(bmp)
        assertEquals("architecture-diagram.png", granted)

        val labeled = "$bareImg&filename=Blueprint"
        check(labeled, "Blueprint", ArtifactKind.Image)
        val (bmp2, granted2) = svc.readInlineWithName(labeled)
        assertNotNull(bmp2)
        assertEquals("Blueprint", granted2)

        check("$bareImg&filename=Fig.+1", "Fig. 1", ArtifactKind.Image, "image/png")
        val txt = check("${fileApi}file-42&filename=Quarterly", "Quarterly", ArtifactKind.File)
        val content =
            svc.fileContent(txt.resource as ArtifactResource.File, checkNotNull(txt.resolvedAccess))
        assertEquals(payload.decodeToString(), (content as ArtifactContent.Text).text)
        assertTrue("${fileApi}file-42" in seen)
        assertTrue(seen.none { it.startsWith("/api/artifact-references") })
        assertTrue(seen.none { it.startsWith("/api/host/sites") })
    }

    @Test
    fun publishedFileResolvesDirectlyWithoutArtifactDetailOrSitePreviewCalls() = withApi { api ->
        val seen = recordPaths(api)
        val url = "https://a.okou.io/j0cekeay38.png"
        val svc = api.service.artifacts
        val info = svc.info(url)
        assertEquals("j0cekeay38.png", info.item.title)
        assertEquals(ArtifactKind.Image, info.item.kind)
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
    fun publishedSiteResolvesAsResolvedHtmlWhileProdWelcomeSiteUsesSitePreview() = withApi { api ->
        val seen = recordPaths(api)
        val svc = api.service.artifacts
        for (url in
            listOf(
                "https://pv-demo.okou.app/",
                "https://static.vm0.io/vm0/artifact-templates/presentation/920c6119-1833-4902-bda9-327af1bd8f7f/data-report-presentation.html",
            )) {
            val info = svc.info(url)
            assertEquals(url, ArtifactKind.Website, info.item.kind)
            assertEquals(url, url, info.browserUrl?.toString())
            assertTrue(url, info.resource is ArtifactResource.ResolvedHtml)
            assertTrue(url, seen.isEmpty())
        }
        val welcome = svc.info("https://sproutpop-launch-deck-p9jk.okou.app/")
        assertEquals(ArtifactKind.Website, welcome.item.kind)
        assertTrue(welcome.resource is ArtifactResource.Site)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun hostedSiteContinuesToReturnSiteResourceForSitePreview() = withApi { api ->
        val svc = api.service.artifacts
        val info = svc.info("https://launch.okou.app/")
        assertEquals(ArtifactKind.Website, info.item.kind)
        assertEquals(ArtifactResource.Site("https://launch.okou.app/".toHttpUrl()), info.resource)
        assertNotNull(info.linkSource)

        api.commandResponse = { req ->
            if (req.requestUrl?.encodedPath == "/api/artifact-references/slidesdeck.html") {
                jsonResponse(
                    """{"url":"https://pv-slides.okou.app/index.html","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"https://pv-slides.okou.app/index.html","downloadAllowed":false,"filename":"slidesdeck.html","contentType":"text/html","target":{"kind":"html","id":"11111111-1111-4111-8111-111111111111"}}""",
                )
            } else null
        }
        val expected = "https://pv-slides.okou.app/index.html#slide-3"
        for (link in
            listOf(
                "/artifacts/slidesdeck.html#slide-3",
                "https://pr-42-app.vm7.ai/artifacts/slidesdeck.html#slide-3",
            )) {
            val slide = svc.info(link)
            assertEquals(link, expected, slide.browserUrl?.toString())
            assertEquals(
                link,
                ArtifactResource.ResolvedHtml(checkNotNull(slide.browserUrl)),
                slide.resource,
            )
        }
    }

    @Test
    fun privateHostedSiteUsesSignedPreviewUrlForBrowserActionWhilePublicKeepsSiteUrl() =
        withApiModel { api, model ->
            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/host/sites/private-deck/preview" ->
                        jsonResponse(
                            """{"url":"https://pv-signed-grant.okou.app/","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}""",
                        )
                    "/api/host/sites/public-deck/preview" ->
                        jsonResponse(
                            """{"url":"https://public-deck.okou.app/","expiresAt":null,"previewImageUrl":null}""",
                        )
                    else -> null
                }
            }
            val privUrl = "https://private-deck.okou.app/reports/q4?tab=summary#revenue"
            model.select(privUrl)
            val priv = model.observePreview(privUrl).first { it?.info?.browserUrl != null }
            assertEquals(
                "https://pv-signed-grant.okou.app/reports/q4?tab=summary#revenue",
                priv?.info?.browserUrl?.toString(),
            )
            assertEquals(
                "https://private-deck.okou.app/",
                (priv?.linkSource as? ArtifactLinkSource.Website)?.address?.toString(),
            )

            val pubUrl = "https://public-deck.okou.app/"
            model.select(pubUrl)
            val pub = model.observePreview(pubUrl).first { it?.info?.browserUrl != null }
            assertEquals(pubUrl, pub?.info?.browserUrl?.toString())
        }

    @Test
    fun missingPublishedFilePreviewClearsUnverifiedMetadataAndRevokesInlineImage() =
        withApiModel { api, model ->
            val missing = api.server.url("/artifacts/j0cekeay38.v1.md").toString()
            model.select(missing)
            val failed =
                model.observePreview(missing).first { it?.problem == ArtifactProblem.Missing }
            assertNull(failed?.item)
            assertNull(failed?.info)
            assertNull(failed?.access)
            assertEquals(
                setOf("$ExternalImagePreviewPrefix$missing"),
                model.inlineImages.unavailableSources(CHAT_PERSONAL),
            )
            assertEquals(
                ArtifactKind.Image,
                model.parseArtifactKind("https://a.okou.io/j0cekeay38.png"),
            )
            assertEquals(
                ArtifactKind.Video,
                model.parseArtifactKind("${fileApi}file-1&filename=demo.mp4"),
            )
            for (vid in
                listOf(
                    "${fileApi}file-1&filename=demo.mp4",
                    "/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.mp4",
                    "$ExternalImagePreviewPrefixhttps://cdn.example.org/clip.avi",
                    "$ExternalImagePreviewPrefixhttps://cdn.example.org/stream.flv",
                    "$ExternalImagePreviewPrefixhttps://cdn.example.org/mobile.3g2",
                    "$ExternalImagePreviewPrefixhttps://cdn.example.org/movie.mpeg",
                    "$ExternalImagePreviewPrefixhttps://cdn.example.org/clip.ogv",
                    "$ExternalImagePreviewPrefixhttps://cdn.example.org/capture.m2ts",
                )) {
                assertTrue(vid, model.inlineImages.isKnownVideo(CHAT_PERSONAL, vid))
            }
            assertNull(externalVideoMimeType("https://cdn.example.org/app.ts".toHttpUrl()))
            assertNull(externalVideoMimeType("https://cdn.example.org/photo.avif".toHttpUrl()))
            assertEquals(
                ArtifactKind.File,
                model.knownArtifactKind("${fileApi}file-unknown", CHAT_PERSONAL),
            )

            val imgBytes = pngBytes()
            val imgEndpoint = api.server.url("/downloads/chart.png").toString()
            val revoke = AtomicBoolean(false)
            api.commandResponse = { req ->
                when (req.path) {
                    "${fileApi}file-labeled" ->
                        if (revoke.get()) MockResponse().setResponseCode(403)
                        else fileUrlJson(imgEndpoint)
                    "/downloads/chart.png" -> pngResponse(imgBytes)
                    else -> null
                }
            }
            val upload = "${fileApi}file-labeled&filename=Blueprint"
            val ready =
                model.inlineImages.observe(InlineImageRequest(CHAT_PERSONAL, upload, 120)).first {
                    it?.status == InlineImageStatus.Ready
                }
            assertEquals("Blueprint", ready?.grant?.filename)
            assertEquals(ArtifactKind.Image, model.knownArtifactKind(upload, CHAT_PERSONAL))
            assertEquals(ArtifactKind.Image, model.knownArtifactKind(upload))

            revoke.set(true)
            model.select(upload)
            model.observePreview(upload).first { it?.problem == ArtifactProblem.Denied }
            assertTrue(upload in model.inlineImages.unavailableSources(CHAT_PERSONAL))
        }

    @Test
    fun svgArtifactsDecodeInPreviewWithoutCoverAndPublishedInlineThumbnailsUseResizeTransforms() =
        withApiModel { api, model ->
            val svgBody =
                """<svg xmlns="http://www.w3.org/2000/svg" width="48" height="36" viewBox="0 0 48 36"><rect width="48" height="36" fill="#2563eb"/></svg>"""
            val svgUrl = api.server.url("/artifacts/j0cekeay38.v1.svg").toString()
            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/artifacts/j0cekeay38.v1.svg" ->
                        MockResponse().setHeader("Content-Type", "image/svg+xml").setBody(svgBody)
                    "/api/artifact-references/denied-cover.png" ->
                        MockResponse().setResponseCode(403)
                    else -> null
                }
            }

            val svc = api.service.artifacts
            model.select(svgUrl)
            val resolved =
                checkNotNull(
                    model.observePreview(svgUrl).first {
                        it?.content != null || it?.problem != null
                    },
                )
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
                fun checkThumb(raw: String, w: Int, expected: String) =
                    assertEquals(
                        "$raw @ $w",
                        expected,
                        checkNotNull(artifactHttpsUrl(raw))
                            .inlineThumbnail(w, "image/png")
                            ?.toString(),
                    )
                val short = "https://a.okou.io/j0cekeay38.png"
                val cdn = "https://cdn.vm0.io"
                checkThumb(
                    short,
                    400,
                    "$short?thumbnail=1&width=400&height=360&fit=scale-down&quality=85",
                )
                checkThumb(
                    short,
                    3000,
                    "$short?thumbnail=1&width=2048&height=2048&fit=scale-down&quality=85",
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
