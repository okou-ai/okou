package ai.okou.android.artifacts

import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.conversationLink
import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class MessageArtifactResolutionTest {
    private val fileApi = "/api/web/file-url?file_id="

    private fun withApi(block: suspend TestScope.(ArtifactsTestApi) -> Unit) = runTest {
        ArtifactsTestApi().use { block(it) }
    }

    private fun pngResponse(bytes: ByteArray) =
        MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(bytes))

    private fun fileUrlJson(url: String, dl: String = url) =
        artifactJsonResponse(
            """{"url":"$url","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$dl","publicUrl":null,"previewImageUrl":null}""",
        )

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
        val coverRef = "https://pr-42-platform.vm6.ai/artifacts/$cover"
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
                    artifactJsonResponse(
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
        val svc = api.artifacts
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
                    parseHttpsUrl(
                        "https://bucket.r2.cloudflarestorage.com/photo.png?X-Amz-Signature=example",
                    ),
                )
            assertEquals(
                "https://a.okou.io/cdn-cgi/image/width=120,height=108,fit=scale-down,format=auto,quality=85,metadata=none/$r2",
                r2.inlineThumbnail(120, "image/png")?.toString(),
            )
        }
    }

    @Test
    fun conversationLinksKeepConfiguredOriginsAndFragmentsAndRejectTraversal() =
        withArtifactCatalogModel { api, model, _ ->
            fun parse(raw: String) =
                model.parseArtifact(conversationLink(raw) as ConversationLink.Web)?.previewLink
            val apiOrigin = api.server.url("/").toString().removeSuffix("/")
            assertEquals("${fileApi}file-1", parse("$apiOrigin${fileApi}file-1"))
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
                assertNull(bad, model.parseArtifact(bad))
                assertNull(bad, parse(bad))
            }
        }

    @Test
    fun authenticatedWebFileResolvesAndSavesViaExistingFileUrlEndpoint() = withApi { api ->
        val payload = "quarterly-summary".toByteArray()
        val fileUrl = api.server.url("/downloads/report.txt").toString()
        val imgUrl = api.server.url("/downloads/architecture-diagram.png").toString()
        val seen = CopyOnWriteArrayList<String>()
        val png = samplePng()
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
        val svc = api.artifacts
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
        val svc = api.artifacts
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
        val svc = api.artifacts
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
        val svc = api.artifacts
        val info = svc.info("https://launch.okou.app/")
        assertEquals(ArtifactKind.Website, info.item.kind)
        assertEquals(ArtifactResource.Site("https://launch.okou.app/".toHttpUrl()), info.resource)
        assertNotNull(info.linkSource)

        api.commandResponse = { req ->
            if (req.requestUrl?.encodedPath == "/api/artifact-references/slidesdeck.html") {
                artifactJsonResponse(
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
        withArtifactCatalogModel { api, model, _ ->
            model.setActive(true, showCatalog = false)
            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/host/sites/private-deck/preview" ->
                        artifactJsonResponse(
                            """{"url":"https://pv-signed-grant.okou.app/","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}""",
                        )
                    "/api/host/sites/public-deck/preview" ->
                        artifactJsonResponse(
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
    fun catalogHostedWebsiteResolvesSignedPreviewBrowserUrlAndPreservesCatalogThumbnail() =
        withArtifactCatalogModel { api, model, _ ->
            model.setActive(true, showCatalog = false)
            val privateId = "10000000-1000-4000-8000-000000000501"
            val publicId = "10000000-1000-4000-8000-000000000502"
            val catalogCover = api.server.url("/artifact-bytes/catalog-cover.png").toString()
            val coverBytes = samplePng(8)
            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/$privateId" ->
                        artifactJsonResponse(
                            """{"id":"$privateId","title":"Private Site","kind":"hosted-site","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":{"url":"$catalogCover"},"sourceChatThreadId":null,"site":{"id":"$privateId","slug":"private-site","publicSlug":"private-site","url":"https://private-site.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                        )
                    "/api/host/sites/private-site/preview" ->
                        artifactJsonResponse(
                            """{"url":"https://pv-private-site.okou.app/","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}""",
                        )
                    "/api/artifacts/catalog/$publicId" ->
                        artifactJsonResponse(
                            """{"id":"$publicId","title":"Public Site","kind":"hosted-site","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":null,"site":{"id":"$publicId","slug":"public-site","publicSlug":"public-site","url":"https://public-site.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                        )
                    "/api/host/sites/public-site/preview" ->
                        artifactJsonResponse(
                            """{"url":"https://public-site.okou.app/","expiresAt":null,"previewImageUrl":null}""",
                        )
                    "/artifact-bytes/catalog-cover.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            model.select(privateId)
            val priv =
                model.observePreview(privateId).first {
                    it?.content is ArtifactContent.WebsiteCover
                }
            assertEquals("https://pv-private-site.okou.app/", priv?.info?.browserUrl?.toString())
            assertEquals(catalogCover, priv?.info?.item?.thumbnail)
            assertEquals(
                "https://private-site.okou.app/",
                (priv?.linkSource as? ArtifactLinkSource.Website)?.address?.toString(),
            )

            model.select(publicId)
            val pub =
                model.observePreview(publicId).first { it?.content is ArtifactContent.WebsiteCover }
            assertEquals("https://public-site.okou.app/", pub?.info?.browserUrl?.toString())
        }

    @Test
    fun catalogLegacyHostedWebsiteSkipsSitePreviewAndPreservesBrowserUrl() =
        withArtifactCatalogModel { api, model, _ ->
            model.setActive(true, showCatalog = false)
            val legacyId = "10000000-1000-4000-8000-000000000505"
            val catalogCover = api.server.url("/artifact-bytes/legacy-cover.png").toString()
            val coverBytes = samplePng(8)
            val previewCalls = AtomicInteger()
            api.commandResponse = { req ->
                val path = req.requestUrl?.encodedPath.orEmpty()
                when {
                    path == "/api/artifacts/catalog/$legacyId" ->
                        artifactJsonResponse(
                            """{"id":"$legacyId","title":"Legacy Site","kind":"hosted-site","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":{"url":"$catalogCover"},"sourceChatThreadId":null,"site":{"id":"$legacyId","slug":"legacy-site","publicSlug":"legacy-site","url":"https://legacy-site.sites.vm0.io/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                        )
                    path.startsWith("/api/host/sites/") && path.endsWith("/preview") -> {
                        previewCalls.incrementAndGet()
                        MockResponse().setResponseCode(404)
                    }
                    path == "/artifact-bytes/legacy-cover.png" -> pngResponse(coverBytes)
                    else -> null
                }
            }

            model.select(legacyId)
            val loaded =
                model.observePreview(legacyId).first { it?.content is ArtifactContent.WebsiteCover }
            assertEquals(0, previewCalls.get())
            assertEquals("https://legacy-site.sites.vm0.io/", loaded?.info?.browserUrl?.toString())
            assertEquals(catalogCover, loaded?.info?.item?.thumbnail)
        }

    @Test
    fun catalogHostedPresentationResolvesSignedPreviewBrowserUrlOnceAndRefreshesInForeground() =
        withArtifactCatalogModel { api, model, _ ->
            model.setActive(true, showCatalog = false)
            val privateId = "10000000-1000-4000-8000-000000000503"
            val publicId = "10000000-1000-4000-8000-000000000504"
            val privateGrants = AtomicInteger()
            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/$privateId" ->
                        artifactJsonResponse(
                            """{"id":"$privateId","title":"Private Deck","kind":"presentation","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":null,"site":{"id":"$privateId","slug":"private-deck","publicSlug":"private-deck","url":"https://private-deck.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                        )
                    "/api/host/sites/private-deck/preview" -> {
                        val n = privateGrants.incrementAndGet()
                        artifactJsonResponse(
                            """{"url":"https://pv-private-deck-$n.okou.app/","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}""",
                        )
                    }
                    "/api/artifacts/catalog/$publicId" ->
                        artifactJsonResponse(
                            """{"id":"$publicId","title":"Public Deck","kind":"presentation","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":null,"site":{"id":"$publicId","slug":"public-deck","publicSlug":"public-deck","url":"https://public-deck.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                        )
                    "/api/host/sites/public-deck/preview" ->
                        artifactJsonResponse(
                            """{"url":"https://pv-public-deck.okou.app/","expiresAt":null,"previewImageUrl":null}""",
                        )
                    else -> null
                }
            }

            model.select(privateId)
            val first =
                model.observePreview(privateId).first {
                    it?.content is ArtifactContent.HostedPresentation
                }
            assertEquals(1, privateGrants.get())
            assertEquals(
                "https://pv-private-deck-1.okou.app/",
                (first?.content as? ArtifactContent.HostedPresentation)?.url?.toString(),
            )
            assertEquals("https://pv-private-deck-1.okou.app/", first?.info?.browserUrl?.toString())
            assertEquals(
                "https://private-deck.okou.app/",
                (first?.linkSource as? ArtifactLinkSource.Website)?.address?.toString(),
            )

            model.pause()
            model.resume()
            val refreshed =
                model.observePreview(privateId).first {
                    it?.info?.browserUrl?.toString() == "https://pv-private-deck-2.okou.app/"
                }
            assertEquals(2, privateGrants.get())
            assertEquals(
                "https://pv-private-deck-2.okou.app/",
                (refreshed?.content as? ArtifactContent.HostedPresentation)?.url?.toString(),
            )

            model.select(publicId)
            val pub =
                model.observePreview(publicId).first {
                    it?.content is ArtifactContent.HostedPresentation
                }
            assertEquals("https://public-deck.okou.app/", pub?.info?.browserUrl?.toString())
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
            assertEquals(
                setOf("$ExternalImagePreviewPrefix$missing"),
                model.inlineImages.unavailableSources(TEST_CHAT_PERSONAL),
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
                    externalMediaPreviewId("https://cdn.example.org/clip.avi"),
                    externalMediaPreviewId("https://cdn.example.org/stream.flv"),
                    externalMediaPreviewId("https://cdn.example.org/mobile.3g2"),
                    externalMediaPreviewId("https://cdn.example.org/movie.mpeg"),
                    externalMediaPreviewId("https://cdn.example.org/clip.ogv"),
                    externalMediaPreviewId("https://cdn.example.org/capture.m2ts"),
                )) {
                assertTrue(vid, model.inlineImages.isKnownVideo(TEST_CHAT_PERSONAL, vid))
            }
            assertNull(externalVideoMimeType("https://cdn.example.org/app.ts".toHttpUrl()))
            assertNull(externalVideoMimeType("https://cdn.example.org/photo.avif".toHttpUrl()))
            assertEquals(
                ArtifactKind.File,
                model.knownArtifactKind("${fileApi}file-unknown", TEST_CHAT_PERSONAL),
            )

            val imgBytes = samplePng()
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
                model.inlineImages
                    .observe(InlineImageRequest(TEST_CHAT_PERSONAL, upload, 120))
                    .first {
                        it?.status == InlineImageStatus.Ready
                    }
            assertEquals("Blueprint", ready?.grant?.filename)
            assertEquals(ArtifactKind.Image, model.knownArtifactKind(upload, TEST_CHAT_PERSONAL))
            assertEquals(ArtifactKind.Image, model.knownArtifactKind(upload))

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
            api.commandResponse = { req ->
                when (req.requestUrl?.encodedPath) {
                    "/artifacts/j0cekeay38.v1.svg" ->
                        MockResponse().setHeader("Content-Type", "image/svg+xml").setBody(svgBody)
                    "/api/artifact-references/denied-cover.png" ->
                        MockResponse().setResponseCode(403)
                    else -> null
                }
            }

            val svc = api.artifacts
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
                        checkNotNull(parseHttpsUrl(raw))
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

    @Test
    fun remoteArtifactServiceLoadsBomStrippedCsvTsvJsonAndGracefulFallback() =
        withRemoteArtifacts({ name ->
            when (name) {
                "metrics.csv" -> MockResponse().setBody("\uFEFFname,score\nokou,100")
                "table.tsv" -> MockResponse().setBody("\uFEFFk\tv\nalpha\t1")
                "config.json" -> MockResponse().setBody("\uFEFF{\"ok\":true}")
                "broken.json" -> MockResponse().setBody("{broken")
                else -> null
            }
        }) { load ->
            val csvContent = load("metrics.csv", "text/plain") as ArtifactContent.Text
            assertEquals("name,score\nokou,100", csvContent.text)
            assertEquals(
                ArtifactStructuredText.Table(
                    "CSV",
                    listOf(listOf("name", "score"), listOf("okou", "100")),
                ),
                csvContent.structured,
            )

            val tsvContent = load("table.tsv", "text/tab-separated-values") as ArtifactContent.Text
            assertEquals(
                ArtifactStructuredText.Table("TSV", listOf(listOf("k", "v"), listOf("alpha", "1"))),
                tsvContent.structured,
            )

            val jsonContent = load("config.json", "text/json") as ArtifactContent.Text
            assertEquals("{\"ok\":true}", jsonContent.text)
            assertNotNull(jsonContent.structured)
            assertEquals(
                ArtifactStructuredText.FormattedJson("{\n  \"ok\": true\n}"),
                jsonContent.structured,
            )

            val brokenContent = load("broken.json", "application/json") as ArtifactContent.Text
            assertEquals("{broken", brokenContent.text)
            assertNull(brokenContent.structured)
        }

    @Test
    fun remoteArtifactServiceLoadsCodeConfigFilesAndRejectsNulBytePayloads() =
        withRemoteArtifacts({ name ->
            when (name) {
                "deploy.yaml" -> MockResponse().setBody("\uFEFFname: okou\nreplicas: 2\n")
                "network.har" -> MockResponse().setBody("""{"log":{}}""")
                "options.jsonc" -> MockResponse().setBody("{\n// note\n\"flag\": true,\n}")
                "Dockerfile" -> MockResponse().setBody("FROM alpine:3.20\nRUN echo ok\n")
                "AndroidManifest.xml" ->
                    MockResponse()
                        .setBody(Buffer().write(byteArrayOf(0x03, 0x00, 0x08, 0x00, 0x3C)))
                else -> null
            }
        }) { load ->
            val yaml = load("deploy.yaml", "application/x-yaml") as ArtifactContent.Text
            assertEquals("name: okou\nreplicas: 2\n", yaml.text)
            assertEquals(
                ArtifactStructuredText.Code(
                    language = "yaml",
                    label = "YAML",
                    displayText = "name: okou\nreplicas: 2",
                    copyText = "name: okou\nreplicas: 2\n",
                ),
                yaml.structured,
            )

            val har = load("network.har", "application/octet-stream") as ArtifactContent.Text
            assertEquals(
                "{\n  \"log\": {}\n}",
                (har.structured as ArtifactStructuredText.FormattedJson).formatted,
            )
            val options = load("options.jsonc", "application/json") as ArtifactContent.Text
            val source = options.structured as ArtifactStructuredText.Code
            assertEquals("JSONC", source.label)
            assertEquals("{\n// note\n\"flag\": true,\n}", source.copyText)

            val docker = load("Dockerfile", "application/octet-stream") as ArtifactContent.Text
            assertEquals(
                ArtifactStructuredText.Code(
                    language = "dockerfile",
                    label = "Dockerfile",
                    displayText = "FROM alpine:3.20\nRUN echo ok",
                    copyText = "FROM alpine:3.20\nRUN echo ok\n",
                ),
                docker.structured,
            )

            // Binary NUL-byte payload with .xml extension must be rejected as Unsupported.
            assertEquals(
                ArtifactContent.Unsupported,
                load("AndroidManifest.xml", "application/xml"),
            )
        }

    @Test
    fun remoteArtifactServiceLoadsTruncatedLogJsonCsvZeroByte416AndRejectsBinaryPrefix() {
        val logPrefix = ("2026-12-18 INFO ok\n".repeat(14_000)).encodeToByteArray()
        val logTotal = 1_500_000L
        val logRangeBytes = logPrefix.copyOf((MAX_TEXT_BYTES + 1).toInt())

        val jsonPrefix =
            ("""{"items":[""" + (1..25_000).joinToString(",") { """{"id":$it}""" } + "]}")
                .encodeToByteArray()
        val jsonRangeBytes = jsonPrefix.copyOf((MAX_TEXT_BYTES + 1).toInt())

        val csvBody = buildString {
            append("id,name,amount\n")
            for (i in 1..600) {
                append("$i,item$i,${i * 1000}\n")
            }
        }
        val csvFullBytes = (csvBody + "x".repeat(MAX_TEXT_BYTES.toInt())).encodeToByteArray()
        val csvRangeBytes = csvFullBytes.copyOf((MAX_TEXT_BYTES + 1).toInt())

        val binaryBytes =
            ByteArray((MAX_TEXT_BYTES + 1).toInt()) { if (it == 42) 0 else 'a'.code.toByte() }

        fun range206(bytes: ByteArray, total: Long): MockResponse =
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-$MAX_TEXT_BYTES/$total")
                .setBody(Buffer().write(bytes))

        withRemoteArtifacts({ name ->
            when (name) {
                "app.log" -> range206(logRangeBytes, logTotal)
                "minified.json" -> range206(jsonRangeBytes, 2_000_000L)
                "metrics.csv" -> range206(csvRangeBytes, 3_000_000L)
                "empty.txt" ->
                    MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */0")
                "fake.log" -> range206(binaryBytes, 500_000L)
                else -> null
            }
        }) { load ->
            val log = load("app.log", "text/plain") as ArtifactContent.Text
            assertEquals(ArtifactTextTruncation(MAX_TEXT_BYTES, logTotal), log.truncation)
            assertTrue(log.text.endsWith("2026-12-18 INFO ok"))

            val json = load("minified.json", "application/json") as ArtifactContent.Text
            assertEquals(ArtifactTextTruncation(MAX_TEXT_BYTES, 2_000_000L), json.truncation)
            val formatted = checkNotNull(json.structured as? ArtifactStructuredText.FormattedJson)
            assertTrue(
                formatted.formatted.startsWith("{\n  \"items\": [\n    {\n      \"id\": 1\n    }"),
            )

            val csv = load("metrics.csv", "text/csv") as ArtifactContent.Text
            val table = checkNotNull(csv.structured as? ArtifactStructuredText.Table)
            assertTrue(table.truncated)
            assertEquals(MAX_STRUCTURED_TABLE_ROWS, table.rows.size)
            assertEquals(
                ArtifactTextTruncation(
                    previewBytes = MAX_TEXT_BYTES,
                    totalBytes = 3_000_000L,
                    displayedRows = MAX_STRUCTURED_TABLE_ROWS,
                ),
                csv.truncation,
            )

            val empty = load("empty.txt", "text/plain") as ArtifactContent.Text
            assertEquals("", empty.text)
            assertNull(empty.truncation)

            assertEquals(ArtifactContent.Unsupported, load("fake.log", "text/plain"))
        }
    }

    @Test
    fun artifactServiceReferenceResolvePopulatesAccessArtifactIdEvenForSharedThreadSnapshot() =
        withApi { api ->
            val ref = "abc1234567.md"
            val fileUrl = api.server.url("/artifact-bytes/shared-doc.md").toString()
            api.onPath("/api/artifact-references/$ref") {
                artifactJsonResponse(
                    """{
                      "artifactId": "art-snap-1",
                      "url": "$fileUrl",
                      "expiresAt": "2027-01-01T00:00:00.000Z",
                      "downloadUrl": "$fileUrl",
                      "downloadAllowed": true,
                      "sharedThreadSnapshot": true,
                      "filename": "shared-doc.md",
                      "contentType": "text/markdown",
                      "target": {"kind": "file", "id": "file-snap-1"}
                    }""",
                )
            }

            val info = api.artifacts.info("https://app.okou.ai/artifacts/$ref")
            val access = checkNotNull(info.resolvedAccess)
            assertNull(access.linkSource)
            assertEquals("file-snap-1", access.fileId)
            assertEquals("art-snap-1", access.artifactId)
            assertEquals("shared-doc.md", access.name)

            val preview =
                ArtifactPreviewState(
                    id = info.item.id,
                    item = info.item,
                    info = info,
                    access = access,
                )
            assertEquals(
                ArtifactQuoteMetadata(
                    fileId = "file-snap-1",
                    filenameSnapshot = "shared-doc.md",
                    artifactId = "art-snap-1",
                ),
                preview.resolveQuoteMetadata(api.artifacts::parseArtifact),
            )
        }

    private fun withRemoteArtifacts(
        onFile: (String) -> MockResponse?,
        block: suspend (load: suspend (name: String, mime: String) -> ArtifactContent) -> Unit,
    ) = withApi { api ->
        val previous = api.commandResponse
        api.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            val response =
                if (path?.startsWith("/artifact-bytes/") == true) {
                    onFile(path.removePrefix("/artifact-bytes/"))
                } else null
            response ?: previous(request)
        }
        block { name, mime ->
            val url = api.server.url("/artifact-bytes/$name")
            api.artifacts.fileContent(
                ArtifactResource.File(url.toString(), name, mime, null),
                ArtifactAccess(url, mime, name),
            )
        }
    }
}
