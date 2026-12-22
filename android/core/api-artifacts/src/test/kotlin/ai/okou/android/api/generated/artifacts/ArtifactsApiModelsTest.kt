package ai.okou.android.api.generated.artifacts

import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactsApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun artifactReferenceDecodesSharedCanonicalTrueMarker() {
        val payload =
            """
            {
              "url": "https://cdn.example/files/report.pdf",
              "expiresAt": "2026-12-18T12:00:00Z",
              "downloadUrl": "https://cdn.example/files/report.pdf?download=1",
              "downloadAllowed": true,
              "sharedThreadSnapshot": true,
              "editorArtifactId": null,
              "filename": "report.pdf",
              "contentType": "application/pdf",
              "previewImageUrl": null,
              "artifactId": "10000000-0000-4000-8000-000000000001",
              "target": {
                "kind": "file",
                "id": "10000000-0000-4000-8000-000000000002"
              }
            }
            """
                .trimIndent()
        val decoded = json.decodeFromString<ArtifactReference>(payload)
        assertEquals(CanonicalTrue, decoded.sharedThreadSnapshot)
        assertEquals("report.pdf", decoded.filename)
        assertEquals(ArtifactReferenceTargetKind.FILE, decoded.target.kind)
    }

    @Test
    fun artifactDownloadDecodesFileAndHtmlVariants() {
        val filePayload =
            """
            {
              "kind": "file",
              "url": "https://cdn.example/download/report.pdf",
              "filename": "report.pdf",
              "contentType": "application/pdf"
            }
            """
                .trimIndent()
        val fileDownload = json.decodeFromString<ArtifactDownload>(filePayload)
        assertTrue(fileDownload is ArtifactDownloadVariant1)
        val fileVariant = fileDownload as ArtifactDownloadVariant1
        assertEquals(ArtifactDownloadVariant1Kind.FILE, fileVariant.kind)
        assertEquals("report.pdf", fileVariant.filename)

        val manifestHash = "a".repeat(64)
        val htmlPayload =
            """
            {
              "kind": "html",
              "site": {
                "siteId": "20000000-0000-4000-8000-000000000001",
                "deploymentId": "20000000-0000-4000-8000-000000000002",
                "publicSlug": "launch-site",
                "url": "https://launch-site.okou.app",
                "downloadExpiresAt": "2026-12-18T12:00:00Z",
                "manifestHash": "$manifestHash",
                "fileCount": 1,
                "size": 128,
                "files": [
                  {
                    "path": "index.html",
                    "size": 128,
                    "sha256": "abc123",
                    "contentType": "text/html",
                    "downloadUrl": "https://cdn.example/sites/index.html"
                  }
                ]
              }
            }
            """
                .trimIndent()
        val htmlDownload = json.decodeFromString<ArtifactDownload>(htmlPayload)
        assertTrue(htmlDownload is ArtifactDownloadVariant2)
        val htmlVariant = htmlDownload as ArtifactDownloadVariant2
        assertEquals(ArtifactDownloadVariant2Kind.HTML, htmlVariant.kind)
        assertEquals("launch-site", htmlVariant.site.publicSlug)
        assertEquals(manifestHash, htmlVariant.site.manifestHash)
        assertEquals("index.html", htmlVariant.site.files.single().path)
    }

    @Test
    fun artifactVisibilityDecodesAndEncodesUpdatePayload() {
        val payload =
            """
            {
              "artifactId": "30000000-0000-4000-8000-000000000001",
              "kind": "hosted-site",
              "visibility": "organization",
              "audienceRole": "editor",
              "ownerUrl": "https://app.okou.ai/artifacts/30000000-0000-4000-8000-000000000001",
              "shareUrl": "https://okou.app/s/demo",
              "shortUrl": null,
              "organization": {
                "id": "org_1",
                "name": "Okou"
              }
            }
            """
                .trimIndent()
        val visibility = json.decodeFromString<ArtifactVisibility>(payload)
        assertEquals(ArtifactVisibilityKind.HOSTED_SITE, visibility.kind)
        assertEquals(ArtifactVisibilityVisibility.ORGANIZATION, visibility.visibility)
        assertEquals(ArtifactVisibilityAudienceRole.EDITOR, visibility.audienceRole)

        val encodedUpdate =
            json.encodeToString(
                ArtifactVisibilityUpdate.serializer(),
                ArtifactVisibilityUpdate(
                    visibility = ArtifactVisibilityUpdateVisibility.PUBLIC,
                    audienceRole = ArtifactVisibilityUpdateAudienceRole.VIEWER,
                    expectedVisibility = ArtifactVisibilityUpdateExpectedVisibility.ORGANIZATION,
                ),
            )
        assertEquals(
            """{"visibility":"public","audienceRole":"viewer","expectedVisibility":"organization"}""",
            encodedUpdate,
        )
    }

    @Test
    fun artifactQueryHelpersEncodeCatalogDetailAndReferenceParameters() {
        val threadId = "40000000-0000-4000-8000-000000000001"
        val catalogQuery =
            ArtifactCatalogQuery(
                limit = 24,
                kind = ArtifactCatalogQueryKind.HOSTED_SITE,
                chatThreadId = threadId,
                direction = ArtifactCatalogQueryDirection.DESC,
            )
        assertEquals(
            mapOf(
                "limit" to "24",
                "kind" to "hosted-site",
                "chatThreadId" to threadId,
                "direction" to "desc",
            ),
            catalogQuery.toQueryParameters(),
        )

        val detailQuery =
            ArtifactDetailQuery(
                sourceKind = ArtifactDetailQuerySourceKind.SHARED_THREAD,
                chatThreadId = threadId,
                forChat = ArtifactDetailQueryForChat.VALUE_1,
            )
        assertEquals(
            mapOf(
                "sourceKind" to "shared-thread",
                "chatThreadId" to threadId,
                "forChat" to "1",
            ),
            detailQuery.toQueryParameters(),
        )

        val referenceQuery =
            ResolveArtifactReferenceQuery(kind = ResolveArtifactReferenceQueryKind.EDITABLE_FILE)
        assertEquals(mapOf("kind" to "editable-file"), referenceQuery.toQueryParameters())
    }
}
