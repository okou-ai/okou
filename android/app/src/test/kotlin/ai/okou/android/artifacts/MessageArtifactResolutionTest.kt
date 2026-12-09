package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.conversationLink
import android.graphics.Bitmap
import android.graphics.Color
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
    @Test
    fun trustedCanonicalUrlsUseReferenceGrantsForFilesThumbnailsAndInlineCovers() = runTest {
        ChatListApiFixture().use { api ->
            val reference = "j0cekeay38.png"
            val cover = "coverfile1.png"
            val originalUrl = api.server.url("/downloads/original.png").toString()
            val coverUrl = api.server.url("/downloads/cover.png").toString()
            val coverReference = "https://pr-42-platform.vm6.ai/artifacts/$cover"
            val originalBitmap =
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            val coverBitmap =
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            val originalBytes =
                ByteArrayOutputStream()
                    .also { originalBitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    .toByteArray()
            val coverBytes =
                ByteArrayOutputStream()
                    .also { coverBitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    .toByteArray()
            val seenPaths = CopyOnWriteArrayList<String>()
            val downloadAuthHeaders = CopyOnWriteArrayList<String?>()
            api.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                seenPaths += path
                when (path) {
                    "/api/artifact-references/$reference",
                    "/api/artifact-references/$cover" -> {
                        val isCover = path.endsWith(cover)
                        val url = if (isCover) coverUrl else originalUrl
                        val name = if (isCover) cover else reference
                        val preview = if (isCover) "null" else "\"$coverReference\""
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","downloadAllowed":true,"filename":"$name","contentType":"image/png","previewImageUrl":$preview,"target":{"kind":"file","id":"11111111-1111-4111-8111-111111111111"}}""",
                            )
                    }
                    "/downloads/original.png",
                    "/downloads/cover.png" -> {
                        downloadAuthHeaders += request.getHeader("Authorization")
                        val payload = if (path.endsWith("cover.png")) coverBytes else originalBytes
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(payload))
                    }
                    else -> null
                }
            }
            val service = api.service.artifacts
            for (origin in
                listOf(
                    "",
                    api.server.url("/").toString().removeSuffix("/"),
                    "https://www.okou.ai",
                    "https://pr-42-app.vm7.ai",
                )) {
                val link = "$origin/artifacts/$reference#page=2"
                val info = service.info(link)
                assertEquals(reference, info.item.title)
                assertEquals(originalUrl, info.resolvedAccess?.url?.toString())
                val file = (info.resource as ArtifactResource.File).copy(url = link)
                assertEquals(originalUrl, service.fileAccess(file, info.item).url?.toString())
                val thumb = checkNotNull(service.thumbnail(link)?.image)
                assertEquals(Color.RED, thumb.bitmap.getPixel(0, 0))
                val sameImageInfo = info.copy(resource = file.copy(cover = "/artifacts/$reference"))
                assertNull(service.independentThumbnailUrl(sameImageInfo, info.resolvedAccess?.url))
                var authorizedName: String? = null
                val inline =
                    service.readInlineImage(
                        link,
                        120,
                        onAuthorized = { authorizedName = it.filename },
                        onCached = {},
                    )
                assertEquals(reference, authorizedName)
                assertEquals(Color.BLUE, checkNotNull(inline).getPixel(0, 0))
            }
            assertTrue("/api/artifact-references/$reference" in seenPaths)
            assertTrue("/api/artifact-references/$cover" in seenPaths)
            assertTrue("/downloads/original.png" in seenPaths)
            assertTrue("/downloads/cover.png" in seenPaths)
            assertTrue(downloadAuthHeaders.isNotEmpty())
            assertTrue(downloadAuthHeaders.all { it == null })
        }
    }

    @Test
    fun signedCanonicalShapedAndExternalFilesKeepDirectTransferIdentity() = runTest {
        ChatListApiFixture().use { api ->
            val seenPaths = CopyOnWriteArrayList<String>()
            api.commandResponse = { request ->
                seenPaths += request.requestUrl?.encodedPath.orEmpty()
                null
            }
            val signed =
                api.server
                    .url("/artifacts/j0cekeay38.png?signature=a%2Bb&to=you@example.org")
                    .toString() + "#page=2"
            val invalidUuid =
                api.server.url("/artifacts/01937f5e1a2b0c3d0e4f5a6b7c8d9e0f.png").toString()
            val service = api.service.artifacts
            for (link in
                listOf(
                    signed,
                    invalidUuid,
                    "https://files.example.org/artifacts/j0cekeay38.png?signature=example#page=2",
                )) {
                val access =
                    service.fileAccess(
                        ArtifactResource.File(link, "photo.png", "image/png", null),
                        ArtifactItem(link, "Photo", ArtifactKind.Image, null),
                    )
                assertEquals(link, access.url?.toString())
            }
            assertTrue(seenPaths.isEmpty())
            with(service) {
                val signedR2 =
                    checkNotNull(
                        artifactHttpsUrl(
                            "https://bucket.r2.cloudflarestorage.com/photo.png?X-Amz-Signature=example",
                        ),
                    )
                assertEquals(
                    "https://a.okou.io/cdn-cgi/image/width=120,height=108,fit=scale-down,format=auto,quality=85,metadata=none/$signedR2",
                    signedR2.inlineThumbnail(120, "image/png")?.toString(),
                )
            }
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                val model = ArtifactCatalogModel(service) { throw it }
                owners.put("catalog", model)
                assertEquals(
                    "/artifacts/j0cekeay38.png#page=2",
                    model.parseArtifactLink(
                        conversationLink("https://pr-42-app.vm7.ai/artifacts/j0cekeay38.png#page=2")
                            as ConversationLink.Web,
                    ),
                )
                assertEquals(
                    "/api/web/file-url?file_id=file-1",
                    model.parseArtifactLink(
                        conversationLink("/api/web/file-url?file_id=file-1")
                            as ConversationLink.Web,
                    ),
                )
                for (blocked in
                    listOf(
                        "https://app.okou.ai/parent/../artifacts/j0cekeay38.png",
                        "https://pr-42-app.vm7.ai/parent/%2e%2E/artifacts/j0cekeay38.png",
                        "https://app.okou.ai/parent/../api/web/file-url?file_id=file-1",
                        "https://app.okou.ai/parent/%2e%2E/api/web/file-url?file_id=file-1",
                        "https://www.okou.ai/api/web/file-url?file_id=file-1",
                    )) {
                    assertNull(
                        blocked,
                        model.parseArtifactLink(conversationLink(blocked) as ConversationLink.Web),
                    )
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun authenticatedWebFileResolvesAndSavesViaExistingFileUrlEndpoint() = runTest {
        ChatListApiFixture().use { api ->
            val payload = "quarterly-summary".toByteArray()
            val fileEndpoint = api.server.url("/downloads/report.txt").toString()
            val seenPaths = mutableListOf<String>()
            val imageEndpoint = api.server.url("/downloads/architecture-diagram.png").toString()
            val pngBuffer =
                ByteArrayOutputStream()
                    .also {
                        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                            .compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    .toByteArray()
            api.commandResponse = { request ->
                val path = request.path.orEmpty()
                seenPaths += path
                when {
                    path == "/api/web/file-url?file_id=file-42" ->
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"url":"$fileEndpoint","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$fileEndpoint","publicUrl":null,"previewImageUrl":null}""",
                            )
                    path == "/api/web/file-url?file_id=file-bare-img" ->
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"url":"$imageEndpoint?sig=1","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$imageEndpoint","publicUrl":null,"previewImageUrl":null}""",
                            )
                    path == "/downloads/architecture-diagram.png?sig=1" ->
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(pngBuffer))
                    path == "/downloads/report.txt" ->
                        MockResponse().setBody(payload.decodeToString())
                    else -> null
                }
            }
            val link = "/api/web/file-url?file_id=file-42&filename=report.txt"
            val info = api.service.artifacts.info(link)
            assertEquals("report.txt", info.item.title)
            assertEquals(ArtifactKind.File, info.item.kind)
            assertTrue(info.resource is ArtifactResource.File)
            assertEquals(fileEndpoint, info.resolvedAccess?.url?.toString())
            val save = checkNotNull(info.resolvedAccess?.save)

            val output = ByteArrayOutputStream()
            api.service.artifacts.save(save) { output }
            assertArrayEquals(payload, output.toByteArray())

            val bareImageInfo =
                api.service.artifacts.info("/api/web/file-url?file_id=file-bare-img")
            assertEquals("architecture-diagram.png", bareImageInfo.item.title)
            assertEquals(ArtifactKind.Image, bareImageInfo.item.kind)
            assertEquals("image/png", bareImageInfo.resolvedAccess?.type)

            // Verify inline image authorization also succeeds for extensionless file-url links
            var grantedFilename: String? = null
            val bitmap =
                api.service.artifacts.readInlineImage(
                    "/api/web/file-url?file_id=file-bare-img",
                    width = 120,
                    onAuthorized = { grantedFilename = it.filename },
                    onCached = {},
                )
            assertNotNull(bitmap)
            assertEquals("architecture-diagram.png", grantedFilename)

            val labeledImage = "/api/web/file-url?file_id=file-bare-img&filename=Blueprint"
            val labeledInfo = api.service.artifacts.info(labeledImage)
            assertEquals("Blueprint", labeledInfo.item.title)
            assertEquals(ArtifactKind.Image, labeledInfo.item.kind)
            assertNotNull(
                api.service.artifacts.readInlineImage(
                    labeledImage,
                    120,
                    onAuthorized = { grantedFilename = it.filename },
                    onCached = {},
                ),
            )
            assertEquals("Blueprint", grantedFilename)

            val dottedLabelImage = "/api/web/file-url?file_id=file-bare-img&filename=Fig.+1"
            val dottedLabelInfo = api.service.artifacts.info(dottedLabelImage)
            assertEquals("Fig. 1", dottedLabelInfo.item.title)
            assertEquals(ArtifactKind.Image, dottedLabelInfo.item.kind)
            assertEquals("image/png", dottedLabelInfo.resolvedAccess?.type)

            val labeledText =
                api.service.artifacts.info("/api/web/file-url?file_id=file-42&filename=Quarterly")
            val content =
                api.service.artifacts.fileContent(
                    labeledText.resource as ArtifactResource.File,
                    checkNotNull(labeledText.resolvedAccess),
                )
            assertEquals("Quarterly", labeledText.item.title)
            assertEquals(payload.decodeToString(), (content as ArtifactContent.Text).rendered.text)

            assertTrue(seenPaths.any { it == "/api/web/file-url?file_id=file-42" })
            assertTrue(seenPaths.none { it.startsWith("/api/artifact-references") })
            assertTrue(seenPaths.none { it.startsWith("/api/host/sites") })
        }
    }

    @Test
    fun publishedFileResolvesDirectlyWithoutArtifactDetailOrSitePreviewCalls() = runTest {
        ChatListApiFixture().use { api ->
            val seenPaths = mutableListOf<String>()
            api.commandResponse = { request ->
                seenPaths += request.path.orEmpty()
                null
            }
            val url = "https://a.okou.io/j0cekeay38.png"
            val info = api.service.artifacts.info(url)
            assertEquals("j0cekeay38.png", info.item.title)
            assertEquals(ArtifactKind.Image, info.item.kind)
            assertTrue(info.resource is ArtifactResource.File)
            assertEquals(url, info.resolvedAccess?.url?.toString())
            assertEquals("image/png", info.resolvedAccess?.type)
            assertNotNull(info.resolvedAccess?.save)

            val inlinePublishedSource = checkNotNull(inlineImageSource(url))
            val inlinePublishedInfo = api.service.artifacts.info(inlinePublishedSource)
            assertEquals("j0cekeay38.png", inlinePublishedInfo.item.title)
            assertEquals("image/png", inlinePublishedInfo.resolvedAccess?.type)
            assertEquals(false, inlinePublishedInfo.resolvedAccess?.previewOnly)
            assertNotNull(inlinePublishedInfo.resolvedAccess?.save)

            val thirdPartyExternalInfo =
                api.service.artifacts.info(
                    "${ExternalImagePreviewPrefix}https://cdn.example.test/photo.png",
                )
            assertEquals(true, thirdPartyExternalInfo.resolvedAccess?.previewOnly)
            assertNull(thirdPartyExternalInfo.resolvedAccess?.save)
            assertTrue(seenPaths.isEmpty())
        }
    }

    @Test
    fun publishedSiteResolvesAsResolvedHtmlWhileProdWelcomeSiteUsesSitePreview() = runTest {
        ChatListApiFixture().use { api ->
            val seenPaths = mutableListOf<String>()
            api.commandResponse = { request ->
                seenPaths += request.path.orEmpty()
                null
            }
            val publishedPreview = "https://pv-demo.okou.app/"
            val previewInfo = api.service.artifacts.info(publishedPreview)
            assertEquals(ArtifactKind.Website, previewInfo.item.kind)
            assertTrue(previewInfo.resource is ArtifactResource.ResolvedHtml)
            assertEquals(publishedPreview, previewInfo.browserUrl?.toString())
            assertTrue(seenPaths.isEmpty())

            val welcome = "https://sproutpop-launch-deck-p9jk.okou.app/"
            val welcomeInfo = api.service.artifacts.info(welcome)
            assertEquals(ArtifactKind.Website, welcomeInfo.item.kind)
            assertTrue(welcomeInfo.resource is ArtifactResource.Site)
            assertTrue(seenPaths.isEmpty())

            val presentationEmbed =
                "https://static.vm0.io/vm0/artifact-templates/presentation/920c6119-1833-4902-bda9-327af1bd8f7f/data-report-presentation.html"
            val embedInfo = api.service.artifacts.info(presentationEmbed)
            assertEquals(ArtifactKind.Website, embedInfo.item.kind)
            assertTrue(embedInfo.resource is ArtifactResource.ResolvedHtml)
            assertEquals(presentationEmbed, embedInfo.browserUrl?.toString())
            assertTrue(seenPaths.isEmpty())
        }
    }

    @Test
    fun hostedSiteContinuesToReturnSiteResourceForSitePreview() = runTest {
        ChatListApiFixture().use { api ->
            val url = "https://launch.okou.app/"
            val info = api.service.artifacts.info(url)
            assertEquals(ArtifactKind.Website, info.item.kind)
            assertEquals(
                ArtifactResource.Site(
                    okhttp3.HttpUrl.Builder().scheme("https").host("launch.okou.app").build(),
                ),
                info.resource,
            )
            assertNotNull(info.linkSource)

            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifact-references/slidesdeck.html" ->
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"url":"https://pv-slides.okou.app/index.html","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"https://pv-slides.okou.app/index.html","downloadAllowed":false,"filename":"slidesdeck.html","contentType":"text/html","target":{"kind":"html","id":"11111111-1111-4111-8111-111111111111"}}""",
                            )
                    else -> null
                }
            }
            for (slideLink in
                listOf(
                    "/artifacts/slidesdeck.html#slide-3",
                    "https://pr-42-app.vm7.ai/artifacts/slidesdeck.html#slide-3",
                )) {
                val htmlSlide = api.service.artifacts.info(slideLink)
                assertEquals(
                    "https://pv-slides.okou.app/index.html#slide-3",
                    htmlSlide.browserUrl?.toString(),
                )
                assertEquals(
                    ArtifactResource.ResolvedHtml(checkNotNull(htmlSlide.browserUrl)),
                    htmlSlide.resource,
                )
            }
        }
    }

    @Test
    fun privateHostedSiteUsesSignedPreviewUrlForBrowserActionWhilePublicKeepsSiteUrl() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val signedPreview = "https://pv-signed-grant.okou.app/"
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/host/sites/private-deck/preview" ->
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"url":"$signedPreview","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}""",
                                )
                        "/api/host/sites/public-deck/preview" ->
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"url":"https://public-deck.okou.app/","expiresAt":null,"previewImageUrl":null}""",
                                )
                        else -> null
                    }
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)

                model.select("https://private-deck.okou.app/reports/q4?tab=summary#revenue")
                val resolvedPrivate =
                    model.state.first {
                        it.preview?.id ==
                            "https://private-deck.okou.app/reports/q4?tab=summary#revenue" &&
                            it.preview.info?.browserUrl != null
                    }
                assertEquals(
                    "https://pv-signed-grant.okou.app/reports/q4?tab=summary#revenue",
                    resolvedPrivate.preview?.info?.browserUrl?.toString(),
                )
                assertEquals(
                    "https://private-deck.okou.app/",
                    (resolvedPrivate.preview?.linkSource as? ArtifactLinkSource.Website)
                        ?.address
                        ?.toString(),
                )

                model.select("https://public-deck.okou.app/")
                val resolvedPublic =
                    model.state.first {
                        it.preview?.id == "https://public-deck.okou.app/" &&
                            it.preview.info?.browserUrl != null
                    }
                assertEquals(
                    "https://public-deck.okou.app/",
                    resolvedPublic.preview?.info?.browserUrl?.toString(),
                )
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun missingPublishedFilePreviewClearsUnverifiedMetadataAndRevokesInlineImage() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)
                val missingUrl = api.server.url("/artifacts/j0cekeay38.v1.md").toString()
                model.select(missingUrl)
                val failed =
                    model.state.first {
                        it.preview?.id == missingUrl &&
                            it.preview.problem == ArtifactProblem.Missing
                    }
                assertNull(failed.preview?.item)
                assertNull(failed.preview?.info)
                assertNull(failed.preview?.access)
                assertEquals(
                    setOf("$ExternalImagePreviewPrefix$missingUrl"),
                    model.inlineImages.unavailableSources(CHAT_PERSONAL),
                )
                assertEquals(
                    ArtifactKind.Image,
                    model.parseArtifactKind("https://a.okou.io/j0cekeay38.png"),
                )
                assertEquals(
                    ArtifactKind.Video,
                    model.parseArtifactKind("/api/web/file-url?file_id=file-1&filename=demo.mp4"),
                )
                assertTrue(
                    model.inlineImages.isKnownVideo(
                        CHAT_PERSONAL,
                        "/api/web/file-url?file_id=file-1&filename=demo.mp4",
                    ),
                )
                assertTrue(
                    model.inlineImages.isKnownVideo(
                        CHAT_PERSONAL,
                        "/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.mp4",
                    ),
                )
                assertEquals(
                    ArtifactKind.File,
                    model.knownArtifactKind(
                        "/api/web/file-url?file_id=file-unknown",
                        CHAT_PERSONAL,
                    ),
                )

                val pngBytes =
                    ByteArrayOutputStream()
                        .also {
                            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                                .compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                        .toByteArray()
                val imageEndpoint = api.server.url("/downloads/chart.png").toString()
                var revokeUpload = false
                api.commandResponse = { request ->
                    when (request.path) {
                        "/api/web/file-url?file_id=file-labeled" ->
                            if (revokeUpload) {
                                MockResponse().setResponseCode(403)
                            } else {
                                MockResponse()
                                    .setHeader("Content-Type", "application/json")
                                    .setBody(
                                        """{"url":"$imageEndpoint","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$imageEndpoint","publicUrl":null,"previewImageUrl":null}""",
                                    )
                            }
                        "/downloads/chart.png" ->
                            MockResponse()
                                .setHeader("Content-Type", "image/png")
                                .setBody(Buffer().write(pngBytes))
                        else -> null
                    }
                }
                val labeledUpload = "/api/web/file-url?file_id=file-labeled&filename=Blueprint"
                val readyInline =
                    model.inlineImages
                        .observe(InlineImageRequest(CHAT_PERSONAL, labeledUpload, 120))
                        .first { it?.status == InlineImageStatus.Ready }
                assertEquals("Blueprint", readyInline?.grant?.filename)
                assertEquals(
                    ArtifactKind.Image,
                    model.knownArtifactKind(labeledUpload, CHAT_PERSONAL),
                )
                assertEquals(ArtifactKind.Image, model.knownArtifactKind(labeledUpload))

                revokeUpload = true
                model.select(labeledUpload)
                model.state.first {
                    it.preview?.id == labeledUpload && it.preview.problem == ArtifactProblem.Denied
                }
                assertTrue(labeledUpload in model.inlineImages.unavailableSources(CHAT_PERSONAL))
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun svgArtifactsDecodeInPreviewWithoutCoverAndPublishedInlineThumbnailsUseResizeTransforms() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val svgBody =
                        """<svg xmlns="http://www.w3.org/2000/svg" width="48" height="36" viewBox="0 0 48 36"><rect width="48" height="36" fill="#2563eb"/></svg>"""
                    val svgEndpoint = api.server.url("/artifacts/j0cekeay38.v1.svg").toString()
                    api.commandResponse = { request ->
                        when (request.requestUrl?.encodedPath) {
                            "/artifacts/j0cekeay38.v1.svg" ->
                                MockResponse()
                                    .setHeader("Content-Type", "image/svg+xml")
                                    .setBody(svgBody)
                            "/api/artifact-references/denied-cover.png" ->
                                MockResponse().setResponseCode(403)
                            else -> null
                        }
                    }

                    val service = api.service.artifacts
                    val model = ArtifactCatalogModel(service) { throw it }
                    owners.put("catalog", model)
                    model.setActive(true, showCatalog = false)

                    model.select(svgEndpoint)
                    val previewedSvg =
                        model.state.first {
                            it.preview?.id == svgEndpoint &&
                                (it.preview.content != null || it.preview.problem != null)
                        }
                    val resolvedPreview = checkNotNull(previewedSvg.preview)
                    assertNull(resolvedPreview.problem)
                    assertEquals(false, resolvedPreview.access?.isRasterImage)
                    assertNotNull(resolvedPreview.access?.save)
                    assertTrue(resolvedPreview.content is ArtifactContent.Image)
                    val svgBitmap = (resolvedPreview.content as ArtifactContent.Image).bitmap
                    assertTrue(svgBitmap.width > 0 && svgBitmap.height > 0)

                    // An inaccessible separate cover falls back to the authorized original SVG.
                    val svgWithDeniedCover =
                        service.fileContent(
                            ArtifactResource.File(
                                svgEndpoint,
                                "j0cekeay38.v1.svg",
                                "image/svg+xml",
                                "/artifacts/denied-cover.png",
                            ),
                            checkNotNull(resolvedPreview.access),
                        )
                    assertTrue(svgWithDeniedCover is ArtifactContent.Image)

                    with(service) {
                        val shortUrl =
                            checkNotNull(artifactHttpsUrl("https://a.okou.io/j0cekeay38.png"))
                        assertEquals(
                            "https://a.okou.io/j0cekeay38.png?thumbnail=1&width=400&height=360&fit=scale-down&quality=85",
                            shortUrl.inlineThumbnail(400, "image/png")?.toString(),
                        )
                        assertEquals(
                            "https://a.okou.io/j0cekeay38.png?thumbnail=1&width=2048&height=2048&fit=scale-down&quality=85",
                            shortUrl.inlineThumbnail(3000, "image/png")?.toString(),
                        )
                        val alreadyThumbnailed =
                            checkNotNull(
                                artifactHttpsUrl(
                                    "https://a.okou.io/j0cekeay38.png?thumbnail=1&width=200",
                                ),
                            )
                        assertEquals(
                            alreadyThumbnailed,
                            alreadyThumbnailed.inlineThumbnail(400, "image/png"),
                        )
                        val cdnUrl =
                            checkNotNull(
                                artifactHttpsUrl(
                                    "https://cdn.vm0.io/artifacts/user_1/dir/photo.png",
                                ),
                            )
                        assertEquals(
                            "https://cdn.vm0.io/cdn-cgi/image/width=400,height=360,fit=scale-down,format=auto,quality=85,metadata=none/artifacts/user_1/dir/photo.png",
                            cdnUrl.inlineThumbnail(400, "image/png")?.toString(),
                        )
                    }
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }
}
