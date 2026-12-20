package ai.okou.android.artifacts

import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.TrustedPlatformUrls
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageArtifactLinkTest {
    private val prodWeb = "https://app.okou.ai"
    private val prodApi = "https://api.okou.ai"
    private val stagingWeb = "https://staging-app.vm7.ai"
    private val stagingApi = "https://staging-api.vm7.ai"
    private val uuid = "01937f5e1a2b7c3d8e4f5a6b7c8d9e0f"
    private val fileApi = "/api/web/file-url?file_id="

    private fun parse(url: String, web: String = prodWeb, api: String = prodApi) =
        parseMessageArtifact(url, web, api)

    private fun pub(url: String, web: String = prodWeb, api: String = prodApi) =
        parse(url, web, api) as? MessageArtifact.PublishedFile

    private fun auth(url: String) = parseMessageArtifact(url) as? MessageArtifact.AuthenticatedFile

    private fun assertSameId(expected: String, first: String, second: String) {
        val key = parseMessageArtifact(first)?.identityKey
        assertEquals(first, expected, key)
        assertEquals("$first vs $second", key, parseMessageArtifact(second)?.identityKey)
    }

    @Test
    fun canonicalReferencesKeepIdentityAcrossTrustedPlatformOrigins() {
        for ((web, api) in
            listOf(
                prodWeb to prodApi,
                "https://staging-app.example.test" to "https://staging-api.example.test",
            )) {
            val origins =
                listOf(
                    "",
                    web,
                    api,
                    web.replace("app.", "www."),
                    web.replace("app.", "platform."),
                    prodWeb,
                    "https://pr-42-app.vm7.ai",
                    "https://pr-42-platform.vm6.ai",
                )
            for (hash in listOf("j0cekeay38", uuid)) {
                for (ext in listOf("", ".png")) {
                    val ref = hash + ext
                    val kind = if (ext.isEmpty()) ArtifactKind.File else ArtifactKind.Image
                    val expected =
                        MessageArtifact.Reference(
                            ref,
                            "page=2",
                            "/artifacts/$ref",
                            "/artifacts/$hash",
                            kind,
                            ref,
                        )
                    for (origin in origins) {
                        val url = "$origin/artifacts/$ref#page=2"
                        val actual = parse(url, web, api)
                        assertEquals(url, expected, actual)
                        assertEquals(url, "/artifacts/$ref#page=2", actual?.previewLink)
                        if (web == TrustedPlatformUrls.defaultWebOrigin) {
                            assertEquals(url, "/artifacts/$ref", inlineImageSource(url))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun canonicalAndUploadRoutesRejectUntrustedOrAmbiguousInputs() {
        val prefixes =
            listOf(
                "https://evil.example",
                "http://pr-42-app.vm7.ai",
                "https://pr-42-app.vm7.ai:8443",
                "https://user@app.okou.ai",
                "https://@app.okou.ai",
                "//app.okou.ai",
                "https://app.okou.ai/parent/..",
                "https://app.okou.ai/parent/%2e%2E",
                "/parent/..",
                "/parent/.%2e",
                "https://app.okou.ai\\",
            )
        for (path in listOf("/artifacts/j0cekeay38.png", "${fileApi}file-1")) {
            for (prefix in prefixes) assertNull(prefix + path, parse(prefix + path))
        }
        val upload = "${fileApi}file-1&filename=photo.png"
        for (origin in listOf("", prodWeb, prodApi)) {
            val parsed = parse(origin + upload) as? MessageArtifact.AuthenticatedFile
            assertEquals(origin, "file-1", parsed?.fileId)
        }
        val tplBad =
            "https://static.vm0.io/vm0/parent/../artifact-templates/illustration/assets/bb2f13d1-f849-4a5c-a493-524bc0eda5c2/ref-bookshop-interior.jpg"
        for (blocked in
            listOf(
                "$prodWeb/artifacts/j0cekeay38.png?signature=example",
                "https://www.okou.ai$upload",
                "https://platform.okou.ai$upload",
                "https://pr-42-app.vm7.ai$upload",
                tplBad,
                "https://launch.okou.app/parent/%2e%2E/page",
            )) {
            assertNull(blocked, parse(blocked))
        }
        for (inlineBad in
            listOf(
                "https://app.okou.ai/parent/../artifacts/j0cekeay38.png",
                "https://pr-42-app.vm7.ai/parent/%2e%2E/artifacts/j0cekeay38.png",
                "https://app.okou.ai/parent/%2e%2E${fileApi}file-1",
                "https://a.okou.io/parent/../j0cekeay38.png",
                tplBad,
            )) {
            assertNull(inlineBad, inlineImageSource(inlineBad))
        }
        assertEquals(
            "external-image:https://files.example.org/photo.png?signature=example",
            inlineImageSource("https://files.example.org/a/../photo.png?signature=example"),
        )
    }

    @Test
    fun publishedFilesAndSignedTransfersKeepTheirUrls() {
        for (url in
            listOf(
                "https://cdn.okou.io/artifacts/j0cekeay38.png",
                "https://cdn.vm7.io/artifacts/j0cekeay38.png",
                "https://app.okou.ai/artifacts/j0cekeay38.v1.md",
                "https://pr-42-app.vm7.ai/artifacts/j0cekeay38.v1.svg",
                "https://a.okou.io/j0cekeay38.png",
                "https://files.sites.vm7.io/j0cekeay38.png",
            )) {
            assertEquals(
                url,
                url,
                (parseMessageArtifact(url) as? MessageArtifact.PublishedFile)?.canonicalLink,
            )
        }
        val signed =
            "https://files.example.org/user@example.org/photo.png?signature=a%2Bb&to=you@example.org#page=2"
        assertEquals(signed, artifactHttpsUrl(signed)?.toString())
        for (bad in
            listOf(
                "https://@files.example.org/photo.png",
                "https://user@files.example.org/photo.png",
                "https://files.example.org/pho to.png",
                "https://files.example.org\\photo.png",
                "//files.example.org/photo.png",
                "http://files.example.org/photo.png",
            )) {
            assertNull(bad, artifactHttpsUrl(bad))
        }
    }

    @Test
    fun onlyCanonicalReferencesAndHostedSiteIdentitiesBecomeCards() {
        val path = "/artifacts/artifacts2.md"
        val site = "https://launch.okou.app/path?key=example#section"
        assertEquals(path, messageArtifactLink("$path#page=1"))
        assertEquals(path, messageArtifactLink(TrustedPlatformUrls.defaultWebOrigin + path))
        assertEquals("https://launch.okou.app/", messageArtifactLink(site))
        assertEquals(site, parseMessageArtifact(site)?.previewLink)
        assertEquals("$path#page=1", parseMessageArtifact("$path#page=1")?.previewLink)
        for (bad in
            listOf(
                "https://example.com$path",
                TrustedPlatformUrls.defaultWebOrigin + "$path?key=example",
                "https://launch.okou.app.example.com/",
                "https://files.sites.vm7.io/",
            )) {
            assertNull(bad, messageArtifactLink(bad))
        }
    }

    @Test
    fun canonicalUuidReferencesValidateVersionVariantAndNonDegenerateHashes() {
        val parsed = parseMessageArtifact("/artifacts/$uuid.pdf") as? MessageArtifact.Reference
        assertEquals("$uuid.pdf", parsed?.reference)
        assertEquals(ArtifactKind.Pdf, parsed?.kind)
        for (bad in
            listOf(
                "/artifacts/${"0".repeat(32)}.pdf",
                "/artifacts/${"f".repeat(32)}.pdf",
                "/artifacts/01937f5e1a2b0c3d0e4f5a6b7c8d9e0f.pdf",
            )) {
            assertNull(bad, parseMessageArtifact(bad))
        }
    }

    @Test
    fun shortPublicOriginsAndPlatformCdnsClassifyAsPublishedFilesWithAccurateKinds() {
        val img = parseMessageArtifact("https://a.okou.io/j0cekeay38.png")
        assertTrue(img is MessageArtifact.PublishedFile)
        assertEquals(ArtifactKind.Image, img?.kind)
        assertEquals("j0cekeay38.png", img?.defaultTitle)

        val hex24 = parseMessageArtifact("https://files.sites.vm7.io/0123456789abcdef01234567.mp4")
        assertEquals(ArtifactKind.Video, (hex24 as? MessageArtifact.PublishedFile)?.kind)

        val clip = "/artifacts/user_1/dir/clip.mp3"
        val cdn = pub("https://cdn.okou.io$clip", stagingWeb, stagingApi)
        assertEquals(ArtifactKind.Audio, cdn?.kind)
        assertEquals("https://cdn.okou.io$clip", cdn?.canonicalLink)
        assertEquals("https://cdn.vm0.io$clip", pub("https://app.okou.ai$clip")?.canonicalLink)

        for (bad in
            listOf(
                "https://user@a.okou.io/j0cekeay38.png",
                "https://a.okou.io:8443/j0cekeay38.png",
            )) {
            assertNull(bad, parseMessageArtifact(bad))
        }
    }

    @Test
    fun legacyFilePathsNormalizeToEnvironmentCdnOrigin() {
        val prod = pub("/f/reader/id/report.pdf#page=2")
        assertEquals(
            "https://cdn.vm0.io/artifacts/user_reader/id/report.pdf#page=2",
            prod?.canonicalLink,
        )
        val stg = pub("/f/user_reader/id/slide.pptx", stagingWeb, stagingApi)
        assertEquals(
            "https://cdn.vm7.io/artifacts/user_reader/id/slide.pptx",
            stg?.canonicalLink,
        )
        assertEquals(ArtifactKind.PresentationFile, stg?.kind)
    }

    @Test
    fun authenticatedWebFileUrlsClassifyWithFileIdAndFilename() {
        val relUrl = "${fileApi}file-123&filename=Quarterly%20Chart.png"
        val rel = auth(relUrl)
        assertEquals("file-123", rel?.fileId)
        assertEquals("Quarterly Chart.png", rel?.filename)
        assertEquals(ArtifactKind.Image, rel?.kind)
        assertEquals(relUrl, rel?.canonicalLink)

        val onApi = auth("${TrustedPlatformUrls.defaultApiOrigin}${fileApi}file-456")
        assertEquals("file-456", onApi?.fileId)
        assertEquals("File", onApi?.defaultTitle)

        val plus = auth("${fileApi}file-789&filename=Quarterly+Chart+%2B+Notes.png")
        assertEquals("Quarterly Chart + Notes.png", plus?.filename)
        assertEquals(
            "${fileApi}file-789&filename=Quarterly%20Chart%20%2B%20Notes.png",
            plus?.canonicalLink,
        )

        for (bad in
            listOf(
                "${fileApi}+&filename=only.png",
                "https://evil.example${fileApi}file-123",
                "https://www.okou.ai${fileApi}file-123",
                "/api/web/file-url?filename=only.png",
            )) {
            assertNull(bad, parse(bad))
        }
    }

    @Test
    fun publishedSitesAndOfficialTemplatePreviewsAreDistinguishedFromHostedSites() {
        val tpl = "https://static.vm0.io/vm0/artifact-templates"
        val pv = parseMessageArtifact("https://pv-demo.okou.app/index.html")
        assertEquals(ArtifactKind.Website, (pv as? MessageArtifact.PublishedSite)?.kind)
        assertTrue(
            parseMessageArtifact("https://demo.sites.vm0.io/") is MessageArtifact.PublishedSite,
        )
        assertTrue(parseMessageArtifact("https://launch.okou.app/") is MessageArtifact.HostedSite)

        val images = "$tpl/illustration"
        for (url in
            listOf(
                "$images/assets/bb2f13d1-f849-4a5c-a493-524bc0eda5c2/ref-bookshop-interior.jpg",
                "$images/assets/62d9162d-efaf-4f61-8766-a1b14a006c90/ref-alpine-express.png",
                "$images/social-v1/in-motion/feed.webp",
                "$images/brand-guides-v1/sovra/cover.webp",
                "$images/brand-guides-v1/sovra/6.webp",
            )) {
            assertEquals(url, ArtifactKind.Image, pub(url)?.kind)
        }
        val vidUrl = "$tpl/video/df99de74-8eea-420c-86d1-c104ba5ba6b6/video-df99de74.mp4"
        assertEquals(
            ArtifactKind.Video,
            (parseMessageArtifact(vidUrl) as? MessageArtifact.PublishedFile)?.kind,
        )
        for (url in
            listOf(
                "$tpl/presentation/920c6119-1833-4902-bda9-327af1bd8f7f/data-report-presentation.html",
                "$tpl/presentation/in-motion-v1/ambient-tide.html",
            )) {
            assertTrue(url, parseMessageArtifact(url) is MessageArtifact.PublishedSite)
        }
        assertTrue(
            parse("https://welcome-my-okou-20261125.okou.app", stagingWeb, stagingApi)
                is MessageArtifact.PublishedSite,
        )
        assertNull(parseMessageArtifact("$images/brand-guides-v1/sovra/unlisted.webp"))
        assertNull(parseMessageArtifact("$tpl/presentation/in-motion-v1/unlisted.html"))
        assertNull(parseMessageArtifact("$tpl/presentation/in-motion-v1/ambient-tide.html?extra=1"))
    }

    @Test
    fun knownMessageSiteInfoReturnsInfoOnlyForSitesNotFiles() {
        assertNull(knownMessageSiteInfo("https://a.okou.io/j0cekeay38.png"))
        assertNull(knownMessageSiteInfo("${fileApi}file-1&filename=photo.png"))
        assertTrue(
            knownMessageSiteInfo("https://launch.okou.app/")?.resource is ArtifactResource.Site,
        )
        val pub = knownMessageSiteInfo("https://pv-demo.okou.app/")
        assertTrue(pub?.resource is ArtifactResource.ResolvedHtml)
        assertEquals("https://pv-demo.okou.app/", pub?.browserUrl?.toString())
    }

    @Test
    fun inlineImageSourcesAndSavedStateGuardsNormalizePublishedFilesAndBoundLinks() {
        val f1 = "${fileApi}file-1"
        val cdn = "https://cdn.vm0.io/artifacts"
        val guide =
            "https://welcome-my-okou-20261125.okou.app/assets/my-okou-instructions-8ec43cd079ea.png"
        val cases =
            listOf(
                "/f/reader/id/photo.png" to "external-image:$cdn/user_reader/id/photo.png",
                "https://cdn.okou.io/artifacts/user_1/dir/photo.png" to
                    "external-image:https://cdn.okou.io/artifacts/user_1/dir/photo.png",
                "https://app.okou.ai/artifacts/user_1/dir/photo.png" to
                    "external-image:$cdn/user_1/dir/photo.png",
                "$f1&filename=photo.png" to "$f1&filename=photo.png",
                f1 to f1,
                "$f1&filename=Fig.+1" to "$f1&filename=Fig.%201",
                "$f1&filename=Release+v1.2" to "$f1&filename=Release%20v1.2",
                "$f1&filename=clip.3gp" to "$f1&filename=clip.3gp",
                "/artifacts/$uuid" to "/artifacts/$uuid",
                guide to "external-image:$guide",
            )
        for ((input, expected) in cases) assertEquals(input, expected, inlineImageSource(input))
        for (bad in
            listOf(
                "https://welcome-sproutpop-20261125.okou.app",
                "https://pv-demo.okou.app/",
                "/artifacts/$uuid.pdf",
                "$f1&filename=notes.md",
            )) {
            assertNull(bad, inlineImageSource(bad))
        }
        for (mem in
            listOf(
                "external-image:https://a.okou.io/j0cekeay38.png",
                "https://pv-demo.okou.app/slide.html",
                "https://ps-demo.sites.vm0.io/",
                "${fileApi}1&filename=" + "a".repeat(600),
            )) {
            assertTrue(mem, mem.isInMemoryOnlyArtifactLink())
        }
        for (ok in
            listOf(
                "/artifacts/$uuid.pdf",
                "https://a.okou.io/j0cekeay38.png",
                "https://launch.okou.app/",
            )) {
            assertFalse(ok, ok.isInMemoryOnlyArtifactLink())
        }
    }

    @Test
    fun artifactIdentityKeysDeduplicateAcrossExtensionsFilenamesAndFragments() {
        assertSameId("/artifacts/$uuid", "/artifacts/$uuid.png", "/artifacts/$uuid")
        assertSameId(
            "${fileApi}file-7",
            "${fileApi}file-7&filename=Chart%20v1.png",
            "${fileApi}file-7",
        )
        assertSameId(
            "https://cdn.vm0.io/artifacts/user_reader/id/report.pdf",
            "/f/reader/id/report.pdf#page=1",
            "/f/reader/id/report.pdf#page=2",
        )

        val pv = "https://pv-demo.okou.app/"
        val slide = parseMessageArtifact("${pv}#slide-2") as? MessageArtifact.PublishedSite
        assertEquals("${pv}#slide-2", slide?.canonicalLink)
        assertEquals(pv, slide?.identityKey)

        val host = "https://launch.okou.app"
        val sub1 = parseMessageArtifact("$host/page-1#top", prodWeb) as? MessageArtifact.HostedSite
        val sub1b =
            parseMessageArtifact("$host/page-1#bottom", prodWeb) as? MessageArtifact.HostedSite
        val sub2 = parseMessageArtifact("$host/page-2", prodWeb) as? MessageArtifact.HostedSite
        assertEquals("$host/", sub1?.canonicalLink)
        assertEquals("$host/page-1#top", sub1?.previewLink)
        assertEquals("$host/page-1", sub1?.identityKey)
        assertEquals("$host/page-1", sub1b?.identityKey)
        assertFalse(sub1?.identityKey == sub2?.identityKey)

        for (site in
            listOf("https://4nnp6iwpss.okou.app", "https://sproutpop-launch-deck-p9jk.okou.app")) {
            assertTrue(site, parseMessageArtifact(site, prodWeb) is MessageArtifact.HostedSite)
        }
        val guideUrl =
            "https://welcome-my-okou-20261125.okou.app/assets/my-okou-instructions-8ec43cd079ea.png"
        assertEquals(
            ArtifactKind.Image,
            (parseMessageArtifact(guideUrl, prodWeb) as? MessageArtifact.PublishedFile)?.kind,
        )

        val cover =
            "https://static.vm0.io/vm0/welcome-thread/2026-10-26-previews/sproutpop-a826bd3d2831.png"
        val welcome = "https://sproutpop-launch-deck-p9jk.okou.app"
        for (url in listOf(welcome, "$welcome/")) {
            assertEquals(
                url,
                cover,
                (parseMessageArtifact(url, stagingWeb) as? MessageArtifact.PublishedSite)?.coverUrl,
            )
        }
        assertNull(parseMessageArtifact("https://unrelated-site.okou.app", stagingWeb))
    }

    @Test
    fun resolveQuoteMetadataExtractsCatalogArtifactIdentityAndFilenamePrecedence() {
        val id = "10000000-1000-4000-8000-000000000001"
        val item = ArtifactItem(id, "Item Title.md", ArtifactKind.File, null)
        val resource =
            ArtifactResource.File(
                url = "https://cdn.okou.io/report.md",
                name = "resource-name.md",
                type = "text/markdown",
                cover = null,
                fileId = "file-from-resource",
            )
        val info = ArtifactInfo(item, sourceChatId = TEST_CHAT_PERSONAL, resource = resource)

        // access.name takes priority over resource.name and item.title
        val withAccess =
            ArtifactPreviewState(
                id = id,
                item = item,
                info = info,
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/report.md".toHttpUrl(),
                        type = "text/markdown",
                        name = "access-name.md",
                        fileId = "file-from-access",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-from-access",
                filenameSnapshot = "access-name.md",
                artifactId = id,
            ),
            withAccess.resolveQuoteMetadata(),
        )

        // Falls back to resource.name when access is absent or has blank name
        val withoutAccess = ArtifactPreviewState(id = id, item = item, info = info)
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-from-resource",
                filenameSnapshot = "resource-name.md",
                artifactId = id,
            ),
            withoutAccess.resolveQuoteMetadata(),
        )

        // Falls back to item.title when both access.name and resource.name are blank
        val blankNames =
            ArtifactPreviewState(
                id = id,
                item = item,
                info = info.copy(resource = resource.copy(name = "   ")),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/report.md".toHttpUrl(),
                        type = "text/markdown",
                        name = "",
                        fileId = "file-from-access",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-from-access",
                filenameSnapshot = "Item Title.md",
                artifactId = id,
            ),
            blankNames.resolveQuoteMetadata(),
        )
    }

    @Test
    fun resolveQuoteMetadataExtractsReferenceArtifactIdEvenWhenLinkSourceAbsent() {
        val link = "https://app.okou.ai/artifacts/abc1234567.pdf"
        val preview =
            ArtifactPreviewState(
                id = link,
                item = ArtifactItem(link, "spec.pdf", ArtifactKind.Pdf, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/spec.pdf".toHttpUrl(),
                        type = "application/pdf",
                        name = "spec.pdf",
                        linkSource = null,
                        fileId = "file-ref-1",
                        artifactId = "art-ref-1",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-ref-1",
                filenameSnapshot = "spec.pdf",
                artifactId = "art-ref-1",
            ),
            preview.resolveQuoteMetadata(),
        )

        val withoutArtifactId = preview.copy(access = preview.access?.copy(artifactId = null))
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-ref-1",
                filenameSnapshot = "spec.pdf",
                artifactId = null,
            ),
            withoutArtifactId.resolveQuoteMetadata(),
        )
    }

    @Test
    fun resolveQuoteMetadataSupportsChatAttachmentAndAuthenticatedFileWithoutArtifactId() {
        val attachmentId =
            ChatAttachmentReference("file-att-1", "notes.txt", "text/plain").attachmentPreviewId()
        val attachmentPreview =
            ArtifactPreviewState(
                id = attachmentId,
                item = ArtifactItem(attachmentId, "notes.txt", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/notes.txt".toHttpUrl(),
                        type = "text/plain",
                        name = "notes.txt",
                        fileId = "file-att-1",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-att-1",
                filenameSnapshot = "notes.txt",
                artifactId = null,
            ),
            attachmentPreview.resolveQuoteMetadata(),
        )

        val authFileLink =
            "https://app.okou.ai/api/web/file-url?file_id=file-auth-1&filename=report.json"
        val authFilePreview =
            ArtifactPreviewState(
                id = authFileLink,
                item = ArtifactItem(authFileLink, "report.json", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/report.json".toHttpUrl(),
                        type = "application/json",
                        name = "report.json",
                        fileId = "file-auth-1",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-auth-1",
                filenameSnapshot = "report.json",
                artifactId = null,
            ),
            authFilePreview.resolveQuoteMetadata(),
        )
    }

    @Test
    fun resolveQuoteMetadataReturnsNullForPublishedExternalUnavailableOrIncompleteStates() {
        val nullPreview: ArtifactPreviewState? = null
        assertNull(nullPreview.resolveQuoteMetadata())

        val publishedLink = "https://a.okou.io/abc1234567.md"
        val published =
            ArtifactPreviewState(
                id = publishedLink,
                item = ArtifactItem(publishedLink, "public.md", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = publishedLink.toHttpUrl(),
                        type = "text/markdown",
                        name = "public.md",
                        fileId = null,
                    ),
            )
        assertNull(published.resolveQuoteMetadata())

        val externalId = externalMediaPreviewId("https://cdn.example.com/photo.png")
        val external =
            ArtifactPreviewState(
                id = externalId,
                item = ArtifactItem(externalId, "photo.png", ArtifactKind.Image, null),
            )
        assertNull(external.resolveQuoteMetadata())

        val blankFileId =
            ArtifactPreviewState(
                id = "art-1",
                item = ArtifactItem("art-1", "doc.txt", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/doc.txt".toHttpUrl(),
                        type = "text/plain",
                        name = "doc.txt",
                        fileId = "  ",
                    ),
            )
        assertNull(blankFileId.resolveQuoteMetadata())

        val blankName =
            ArtifactPreviewState(
                id = "art-2",
                item = ArtifactItem("art-2", " ", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/doc.txt".toHttpUrl(),
                        type = "text/plain",
                        name = " ",
                        fileId = "file-2",
                    ),
            )
        assertNull(blankName.resolveQuoteMetadata())

        for (problem in
            listOf(ArtifactProblem.Denied, ArtifactProblem.Missing, ArtifactProblem.Unavailable)) {
            val unavailable =
                ArtifactPreviewState(
                    id = "art-unavail",
                    item = ArtifactItem("art-unavail", "doc.txt", ArtifactKind.File, null),
                    access =
                        ArtifactAccess(
                            url = "https://cdn.okou.io/doc.txt".toHttpUrl(),
                            type = "text/plain",
                            name = "doc.txt",
                            fileId = "file-unavail",
                        ),
                    problem = problem,
                )
            assertNull(unavailable.resolveQuoteMetadata())
        }
    }
}
