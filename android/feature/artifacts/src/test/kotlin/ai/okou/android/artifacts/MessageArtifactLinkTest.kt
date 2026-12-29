package ai.okou.android.artifacts

import ai.okou.android.artifacts.MessageArtifact as Artifact
import org.junit.Assert.*
import org.junit.Test

class MessageArtifactLinkTest {
    private val prodWeb = "https://app.okou.ai"
    private val prodApi = "https://api.okou.ai"
    private val uuid = "01937f5e1a2b7c3d8e4f5a6b7c8d9e0f"
    private val fileApi = "/api/web/file-url?file_id="

    private fun parse(url: String, web: String = prodWeb, api: String = prodApi) =
        parseMessageArtifact(url, web, api)

    private fun pub(url: String, web: String = prodWeb, api: String = prodApi) =
        parse(url, web, api) as? Artifact.PublishedFile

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
            val parsed = parse(origin + upload) as? Artifact.AuthenticatedFile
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
        val actual = inlineImageSource("https://files.example.org/a/../photo.png?signature=example")
        assertEquals("external-image:https://files.example.org/photo.png?signature=example", actual)
    }

    @Test
    fun canonicalUuidReferencesValidateVersionVariantAndNonDegenerateHashes() {
        val parsed = parseMessageArtifact("/artifacts/$uuid.pdf") as? Artifact.Reference
        assertEquals("$uuid.pdf", parsed?.reference)
        assertEquals(ArtifactKind.Pdf, parsed?.kind)
        for (bad in
            listOf(
                "/artifacts/${"0".repeat(32)}.pdf",
                "/artifacts/${"f".repeat(32)}.pdf",
                "/artifacts/01937f5e1a2b0c3d0e4f5a6b7c8d9e0f.pdf",
            )) assertNull(bad, parseMessageArtifact(bad))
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
}
