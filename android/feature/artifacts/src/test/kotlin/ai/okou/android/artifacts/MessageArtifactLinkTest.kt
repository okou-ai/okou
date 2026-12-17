package ai.okou.android.artifacts

import ai.okou.android.chat.TrustedPlatformUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageArtifactLinkTest {
    @Test
    fun canonicalReferencesKeepIdentityAcrossTrustedPlatformOrigins() {
        for ((web, api) in
            listOf(
                "https://app.okou.ai" to "https://api.okou.ai",
                "https://staging-app.example.test" to "https://staging-api.example.test",
            )) {
            val origins =
                listOf(
                    "",
                    web,
                    api,
                    web.replace("app.", "www."),
                    web.replace("app.", "platform."),
                    "https://app.okou.ai",
                    "https://pr-42-app.vm7.ai",
                    "https://pr-42-platform.vm6.ai",
                )
            for (hash in listOf("j0cekeay38", "01937f5e1a2b7c3d8e4f5a6b7c8d9e0f")) {
                for (extension in listOf("", ".png")) {
                    val reference = hash + extension
                    val expected =
                        MessageArtifact.Reference(
                            reference,
                            "page=2",
                            "/artifacts/$reference",
                            "/artifacts/$hash",
                            if (extension.isEmpty()) ArtifactKind.File else ArtifactKind.Image,
                            reference,
                        )
                    for (origin in origins) {
                        val url = "$origin/artifacts/$reference#page=2"
                        val actual = parseMessageArtifact(url, web, api)
                        assertEquals(url, expected, actual)
                        assertEquals("/artifacts/$reference#page=2", actual?.previewLink)
                        if (web == TrustedPlatformUrls.defaultWebOrigin) {
                            assertEquals("/artifacts/$reference", inlineImageSource(url))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun canonicalAndUploadRoutesRejectUntrustedOrAmbiguousInputs() {
        val web = "https://app.okou.ai"
        val api = "https://api.okou.ai"
        for (path in listOf("/artifacts/j0cekeay38.png", "/api/web/file-url?file_id=file-1")) {
            for (prefix in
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
                )) {
                assertNull(prefix + path, parseMessageArtifact(prefix + path, web, api))
            }
        }
        assertNull(
            parseMessageArtifact("$web/artifacts/j0cekeay38.png?signature=example", web, api),
        )
        val upload = "/api/web/file-url?file_id=file-1&filename=photo.png"
        for (origin in listOf("", web, api)) {
            val parsed =
                parseMessageArtifact(origin + upload, web, api)
                    as? MessageArtifact.AuthenticatedFile
            assertEquals(origin, "file-1", parsed?.fileId)
        }
        for (origin in
            listOf("https://www.okou.ai", "https://platform.okou.ai", "https://pr-42-app.vm7.ai")) {
            assertNull(origin, parseMessageArtifact(origin + upload, web, api))
        }
        for (traversal in
            listOf(
                "https://static.vm0.io/vm0/parent/../artifact-templates/illustration/assets/bb2f13d1-f849-4a5c-a493-524bc0eda5c2/ref-bookshop-interior.jpg",
                "https://launch.okou.app/parent/%2e%2E/page",
            )) {
            assertNull(traversal, parseMessageArtifact(traversal, web, api))
        }
        for (inlineTraversal in
            listOf(
                "https://app.okou.ai/parent/../artifacts/j0cekeay38.png",
                "https://pr-42-app.vm7.ai/parent/%2e%2E/artifacts/j0cekeay38.png",
                "https://app.okou.ai/parent/%2e%2E/api/web/file-url?file_id=file-1",
                "https://a.okou.io/parent/../j0cekeay38.png",
                "https://static.vm0.io/vm0/parent/../artifact-templates/illustration/assets/bb2f13d1-f849-4a5c-a493-524bc0eda5c2/ref-bookshop-interior.jpg",
            )) {
            assertNull(inlineTraversal, inlineImageSource(inlineTraversal))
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
            val artifact = parseMessageArtifact(url) as? MessageArtifact.PublishedFile
            assertEquals(url, url, artifact?.canonicalLink)
        }
        val signed =
            "https://files.example.org/user@example.org/photo.png?signature=a%2Bb&to=you@example.org#page=2"
        assertEquals(signed, artifactHttpsUrl(signed)?.toString())
        for (url in
            listOf(
                "https://@files.example.org/photo.png",
                "https://user@files.example.org/photo.png",
                "https://files.example.org/pho to.png",
                "https://files.example.org\\photo.png",
                "//files.example.org/photo.png",
                "http://files.example.org/photo.png",
            )) {
            assertNull(url, artifactHttpsUrl(url))
        }
    }

    @Test
    fun onlyCanonicalReferencesAndHostedSiteIdentitiesBecomeCards() {
        val path = "/artifacts/artifacts2.md"
        assertEquals(path, messageArtifactLink("$path#page=1"))
        assertEquals(path, messageArtifactLink(TrustedPlatformUrls.defaultWebOrigin + path))
        assertEquals(
            "https://launch.okou.app/",
            messageArtifactLink("https://launch.okou.app/path?key=example#section"),
        )
        assertEquals(
            "https://launch.okou.app/path?key=example#section",
            parseMessageArtifact("https://launch.okou.app/path?key=example#section")?.previewLink,
        )
        assertEquals(
            "/artifacts/artifacts2.md#page=1",
            parseMessageArtifact("$path#page=1")?.previewLink,
        )
        assertNull(messageArtifactLink("https://example.com$path"))
        assertNull(messageArtifactLink(TrustedPlatformUrls.defaultWebOrigin + "$path?key=example"))
        assertNull(messageArtifactLink("https://launch.okou.app.example.com/"))
        assertNull(messageArtifactLink("https://files.sites.vm7.io/"))
    }

    @Test
    fun canonicalUuidReferencesValidateVersionVariantAndNonDegenerateHashes() {
        val validUuid = "/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.pdf"
        val parsed = parseMessageArtifact(validUuid) as? MessageArtifact.Reference
        assertEquals("01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.pdf", parsed?.reference)
        assertEquals(ArtifactKind.Pdf, parsed?.kind)

        assertNull(parseMessageArtifact("/artifacts/${"0".repeat(32)}.pdf"))
        assertNull(parseMessageArtifact("/artifacts/${"f".repeat(32)}.pdf"))
        // Invalid version nibble 0 and variant nibble 0
        assertNull(parseMessageArtifact("/artifacts/01937f5e1a2b0c3d0e4f5a6b7c8d9e0f.pdf"))
    }

    @Test
    fun shortPublicOriginsAndPlatformCdnsClassifyAsPublishedFilesWithAccurateKinds() {
        val image = parseMessageArtifact("https://a.okou.io/j0cekeay38.png")
        assertTrue(image is MessageArtifact.PublishedFile)
        assertEquals(ArtifactKind.Image, image?.kind)
        assertEquals("j0cekeay38.png", image?.defaultTitle)

        val hex24 = parseMessageArtifact("https://files.sites.vm7.io/0123456789abcdef01234567.mp4")
        assertTrue(hex24 is MessageArtifact.PublishedFile)
        assertEquals(ArtifactKind.Video, hex24?.kind)

        val cdnAudio =
            parseMessageArtifact(
                "https://cdn.okou.io/artifacts/user_1/dir/clip.mp3",
                webOrigin = "https://staging-app.vm7.ai",
                apiOrigin = "https://staging-api.vm7.ai",
            )
                as? MessageArtifact.PublishedFile
        assertEquals(ArtifactKind.Audio, cdnAudio?.kind)
        assertEquals("https://cdn.okou.io/artifacts/user_1/dir/clip.mp3", cdnAudio?.canonicalLink)

        val appLegacyArtifact =
            parseMessageArtifact(
                "https://app.okou.ai/artifacts/user_1/dir/clip.mp3",
                webOrigin = "https://app.okou.ai",
                apiOrigin = "https://api.okou.ai",
            )
                as? MessageArtifact.PublishedFile
        assertEquals(
            "https://cdn.vm0.io/artifacts/user_1/dir/clip.mp3",
            appLegacyArtifact?.canonicalLink,
        )

        // Reject userinfo or non-443 port on short origin
        assertNull(parseMessageArtifact("https://user@a.okou.io/j0cekeay38.png"))
        assertNull(parseMessageArtifact("https://a.okou.io:8443/j0cekeay38.png"))
    }

    @Test
    fun legacyFilePathsNormalizeToEnvironmentCdnOrigin() {
        val prod =
            parseMessageArtifact(
                "/f/reader/id/report.pdf#page=2",
                webOrigin = "https://app.okou.ai",
                apiOrigin = "https://api.okou.ai",
            )
                as? MessageArtifact.PublishedFile
        assertEquals(
            "https://cdn.vm0.io/artifacts/user_reader/id/report.pdf#page=2",
            prod?.canonicalLink,
        )

        val staging =
            parseMessageArtifact(
                "/f/user_reader/id/slide.pptx",
                webOrigin = "https://staging-app.vm7.ai",
                apiOrigin = "https://staging-api.vm7.ai",
            )
                as? MessageArtifact.PublishedFile
        assertEquals(
            "https://cdn.vm7.io/artifacts/user_reader/id/slide.pptx",
            staging?.canonicalLink,
        )
        assertEquals(ArtifactKind.PresentationFile, staging?.kind)
    }

    @Test
    fun authenticatedWebFileUrlsClassifyWithFileIdAndFilename() {
        val relative =
            parseMessageArtifact(
                "/api/web/file-url?file_id=file-123&filename=Quarterly%20Chart.png",
            )
                as? MessageArtifact.AuthenticatedFile
        assertEquals("file-123", relative?.fileId)
        assertEquals("Quarterly Chart.png", relative?.filename)
        assertEquals(ArtifactKind.Image, relative?.kind)
        assertEquals(
            "/api/web/file-url?file_id=file-123&filename=Quarterly%20Chart.png",
            relative?.canonicalLink,
        )

        val onApi =
            parseMessageArtifact(
                "${TrustedPlatformUrls.defaultApiOrigin}/api/web/file-url?file_id=file-456",
            )
                as? MessageArtifact.AuthenticatedFile
        assertEquals("file-456", onApi?.fileId)
        assertEquals("File", onApi?.defaultTitle)

        val formPlusName =
            parseMessageArtifact(
                "/api/web/file-url?file_id=file-789&filename=Quarterly+Chart+%2B+Notes.png",
            )
                as? MessageArtifact.AuthenticatedFile
        assertEquals("Quarterly Chart + Notes.png", formPlusName?.filename)
        assertEquals(
            "/api/web/file-url?file_id=file-789&filename=Quarterly%20Chart%20%2B%20Notes.png",
            formPlusName?.canonicalLink,
        )

        assertNull(parseMessageArtifact("/api/web/file-url?file_id=+&filename=only.png"))
        assertNull(parseMessageArtifact("https://evil.example/api/web/file-url?file_id=file-123"))
        assertNull(
            parseMessageArtifact(
                "https://www.okou.ai/api/web/file-url?file_id=file-123",
                webOrigin = "https://app.okou.ai",
                apiOrigin = "https://api.okou.ai",
            ),
        )
        assertNull(parseMessageArtifact("/api/web/file-url?filename=only.png"))
    }

    @Test
    fun publishedSitesAndOfficialTemplatePreviewsAreDistinguishedFromHostedSites() {
        val previewSubdomain = parseMessageArtifact("https://pv-demo.okou.app/index.html")
        assertTrue(previewSubdomain is MessageArtifact.PublishedSite)
        assertEquals(ArtifactKind.Website, previewSubdomain?.kind)

        val vm0Site = parseMessageArtifact("https://demo.sites.vm0.io/")
        assertTrue(vm0Site is MessageArtifact.PublishedSite)

        val hostedSite = parseMessageArtifact("https://launch.okou.app/")
        assertTrue(hostedSite is MessageArtifact.HostedSite)

        val officialImage =
            parseMessageArtifact(
                "https://static.vm0.io/vm0/artifact-templates/illustration/assets/bb2f13d1-f849-4a5c-a493-524bc0eda5c2/ref-bookshop-interior.jpg",
            )
        assertTrue(officialImage is MessageArtifact.PublishedFile)
        assertEquals(ArtifactKind.Image, officialImage?.kind)

        val officialVideo =
            parseMessageArtifact(
                "https://static.vm0.io/vm0/artifact-templates/video/df99de74-8eea-420c-86d1-c104ba5ba6b6/video-df99de74.mp4",
            )
        assertTrue(officialVideo is MessageArtifact.PublishedFile)
        assertEquals(ArtifactKind.Video, officialVideo?.kind)

        val officialPresentationHtml =
            parseMessageArtifact(
                "https://static.vm0.io/vm0/artifact-templates/presentation/920c6119-1833-4902-bda9-327af1bd8f7f/data-report-presentation.html",
            )
        assertTrue(officialPresentationHtml is MessageArtifact.PublishedSite)
        assertEquals(ArtifactKind.Website, officialPresentationHtml?.kind)

        val welcomeSite =
            parseMessageArtifact(
                "https://welcome-my-okou-20261125.okou.app",
                webOrigin = "https://staging-app.vm7.ai",
                apiOrigin = "https://staging-api.vm7.ai",
            )
        assertTrue(welcomeSite is MessageArtifact.PublishedSite)

        // Unlisted static.vm0.io HTML must never be admitted
        assertNull(
            parseMessageArtifact(
                "https://static.vm0.io/vm0/artifact-templates/presentation/unlisted.html",
            ),
        )
    }

    @Test
    fun knownMessageSiteInfoReturnsInfoOnlyForSitesNotFiles() {
        assertNull(knownMessageSiteInfo("https://a.okou.io/j0cekeay38.png"))
        assertNull(knownMessageSiteInfo("/api/web/file-url?file_id=file-1&filename=photo.png"))
        val hosted = knownMessageSiteInfo("https://launch.okou.app/")
        assertTrue(hosted?.resource is ArtifactResource.Site)
        val published = knownMessageSiteInfo("https://pv-demo.okou.app/")
        assertTrue(published?.resource is ArtifactResource.ResolvedHtml)
        assertEquals("https://pv-demo.okou.app/", published?.browserUrl?.toString())
    }

    @Test
    fun inlineImageSourcesAndSavedStateGuardsNormalizePublishedFilesAndBoundLinks() {
        assertEquals(
            "external-image:https://cdn.vm0.io/artifacts/user_reader/id/photo.png",
            inlineImageSource("/f/reader/id/photo.png"),
        )
        assertEquals(
            "external-image:https://cdn.okou.io/artifacts/user_1/dir/photo.png",
            inlineImageSource("https://cdn.okou.io/artifacts/user_1/dir/photo.png"),
        )
        assertEquals(
            "external-image:https://cdn.vm0.io/artifacts/user_1/dir/photo.png",
            inlineImageSource("https://app.okou.ai/artifacts/user_1/dir/photo.png"),
        )
        assertEquals(
            "/api/web/file-url?file_id=file-1&filename=photo.png",
            inlineImageSource("/api/web/file-url?file_id=file-1&filename=photo.png"),
        )
        assertEquals(
            "/api/web/file-url?file_id=file-1",
            inlineImageSource("/api/web/file-url?file_id=file-1"),
        )
        assertEquals(
            "/api/web/file-url?file_id=file-1&filename=Fig.%201",
            inlineImageSource("/api/web/file-url?file_id=file-1&filename=Fig.+1"),
        )
        assertEquals(
            "/api/web/file-url?file_id=file-1&filename=Release%20v1.2",
            inlineImageSource("/api/web/file-url?file_id=file-1&filename=Release+v1.2"),
        )
        assertEquals(
            "/api/web/file-url?file_id=file-1&filename=clip.3gp",
            inlineImageSource("/api/web/file-url?file_id=file-1&filename=clip.3gp"),
        )
        assertEquals(
            "/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f",
            inlineImageSource("/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f"),
        )
        assertNull(inlineImageSource("https://welcome-sproutpop-20261125.okou.app"))
        assertNull(inlineImageSource("https://pv-demo.okou.app/"))
        assertNull(inlineImageSource("/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.pdf"))
        assertNull(inlineImageSource("/api/web/file-url?file_id=file-1&filename=notes.md"))
        assertEquals(
            "external-image:https://welcome-my-okou-20261125.okou.app/assets/my-okou-instructions-8ec43cd079ea.png",
            inlineImageSource(
                "https://welcome-my-okou-20261125.okou.app/assets/my-okou-instructions-8ec43cd079ea.png",
            ),
        )

        assertTrue("external-image:https://a.okou.io/j0cekeay38.png".isInMemoryOnlyArtifactLink())
        assertTrue("https://pv-demo.okou.app/slide.html".isInMemoryOnlyArtifactLink())
        assertTrue("https://ps-demo.sites.vm0.io/".isInMemoryOnlyArtifactLink())
        assertTrue(
            ("/api/web/file-url?file_id=1&filename=" + "a".repeat(600))
                .isInMemoryOnlyArtifactLink(),
        )
        assertFalse("/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.pdf".isInMemoryOnlyArtifactLink())
        assertFalse("https://a.okou.io/j0cekeay38.png".isInMemoryOnlyArtifactLink())
        assertFalse("https://launch.okou.app/".isInMemoryOnlyArtifactLink())
    }

    @Test
    fun artifactIdentityKeysDeduplicateAcrossExtensionsFilenamesAndFragments() {
        val withExt = parseMessageArtifact("/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png")
        val withoutExt = parseMessageArtifact("/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f")
        assertEquals("/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f", withExt?.identityKey)
        assertEquals(withExt?.identityKey, withoutExt?.identityKey)

        val namedUpload =
            parseMessageArtifact("/api/web/file-url?file_id=file-7&filename=Chart%20v1.png")
        val bareUpload = parseMessageArtifact("/api/web/file-url?file_id=file-7")
        assertEquals("/api/web/file-url?file_id=file-7", namedUpload?.identityKey)
        assertEquals(namedUpload?.identityKey, bareUpload?.identityKey)

        val pageOne = parseMessageArtifact("/f/reader/id/report.pdf#page=1")
        val pageTwo = parseMessageArtifact("/f/reader/id/report.pdf#page=2")
        assertEquals(
            "https://cdn.vm0.io/artifacts/user_reader/id/report.pdf",
            pageOne?.identityKey,
        )
        assertEquals(pageOne?.identityKey, pageTwo?.identityKey)

        val previewSlide =
            parseMessageArtifact("https://pv-demo.okou.app/#slide-2")
                as? MessageArtifact.PublishedSite
        assertEquals("https://pv-demo.okou.app/#slide-2", previewSlide?.canonicalLink)
        assertEquals("https://pv-demo.okou.app/", previewSlide?.identityKey)

        val hostedSubpathOne =
            parseMessageArtifact("https://launch.okou.app/page-1#top", "https://app.okou.ai")
                as? MessageArtifact.HostedSite
        val hostedSubpathOneAnchor =
            parseMessageArtifact("https://launch.okou.app/page-1#bottom", "https://app.okou.ai")
                as? MessageArtifact.HostedSite
        val hostedSubpathTwo =
            parseMessageArtifact("https://launch.okou.app/page-2", "https://app.okou.ai")
                as? MessageArtifact.HostedSite
        assertEquals("https://launch.okou.app/", hostedSubpathOne?.canonicalLink)
        assertEquals("https://launch.okou.app/page-1#top", hostedSubpathOne?.previewLink)
        assertEquals("https://launch.okou.app/page-1", hostedSubpathOne?.identityKey)
        assertEquals(hostedSubpathOne?.identityKey, hostedSubpathOneAnchor?.identityKey)
        assertFalse(hostedSubpathOne?.identityKey == hostedSubpathTwo?.identityKey)

        // On production, official okou.app welcome sites resolve via HostedSite (sitePreview),
        // while official okou.app/assets/*.png screenshots remain PublishedFile images.
        assertTrue(
            parseMessageArtifact("https://4nnp6iwpss.okou.app", "https://app.okou.ai")
                is MessageArtifact.HostedSite,
        )
        assertTrue(
            parseMessageArtifact(
                "https://sproutpop-launch-deck-p9jk.okou.app",
                "https://app.okou.ai",
            )
                is MessageArtifact.HostedSite,
        )
        val officialGuideImage =
            parseMessageArtifact(
                "https://welcome-my-okou-20261125.okou.app/assets/my-okou-instructions-8ec43cd079ea.png",
                "https://app.okou.ai",
            )
                as? MessageArtifact.PublishedFile
        assertEquals(ArtifactKind.Image, officialGuideImage?.kind)

        // On non-production origins where okou.app is not an editable hosted-site domain, exact
        // official welcome sites fall back to PublishedSite with their static welcome covers.
        val stagingOrigin = "https://staging-app.vm7.ai"
        val rootWelcome =
            parseMessageArtifact("https://sproutpop-launch-deck-p9jk.okou.app", stagingOrigin)
                as? MessageArtifact.PublishedSite
        val rootWelcomeSlash =
            parseMessageArtifact("https://sproutpop-launch-deck-p9jk.okou.app/", stagingOrigin)
                as? MessageArtifact.PublishedSite
        val expectedCover =
            "https://static.vm0.io/vm0/welcome-thread/2026-10-26-previews/sproutpop-a826bd3d2831.png"
        assertEquals(expectedCover, rootWelcome?.coverUrl)
        assertEquals(expectedCover, rootWelcomeSlash?.coverUrl)
        assertNull(parseMessageArtifact("https://unrelated-site.okou.app", stagingOrigin))
    }
}
