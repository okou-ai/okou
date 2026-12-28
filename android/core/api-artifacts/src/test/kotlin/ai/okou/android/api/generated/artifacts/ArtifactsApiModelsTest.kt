package ai.okou.android.api.generated.artifacts

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ArtifactsApiModelsTest {
    private val json = Json { ignoreUnknownKeys = true }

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
        val htmlVariant = htmlDownload as ArtifactDownloadVariant2
        assertEquals(ArtifactDownloadVariant2Kind.HTML, htmlVariant.kind)
        assertEquals("launch-site", htmlVariant.site.publicSlug)
        assertEquals(manifestHash, htmlVariant.site.manifestHash)
        assertEquals("index.html", htmlVariant.site.files.single().path)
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

    @Test
    fun catalogAndFavoritesValidateKeywordLengthInCodePoints() {
        val atLimit = listOf("a".repeat(256), "a".repeat(255) + "🚀", "a".repeat(254) + "e\u0301")
        val valid = listOf("a", "🚀", "e\u0301") + atLimit.map { it.drop(1) } + atLimit
        for (keyword in valid) {
            val expected = mapOf("keyword" to keyword)
            assertEquals(expected, ArtifactCatalogQuery(keyword = keyword).toQueryParameters())
            assertEquals(expected, ArtifactFavoritesQuery(keyword = keyword).toQueryParameters())
        }
        for (keyword in listOf("") + atLimit.map { it + "a" }) {
            assertThrows(IllegalArgumentException::class.java) {
                ArtifactCatalogQuery(keyword = keyword).toQueryParameters()
            }
            assertThrows(IllegalArgumentException::class.java) {
                ArtifactFavoritesQuery(keyword = keyword).toQueryParameters()
            }
        }
    }

    @Test
    fun artifactReferenceDecodesOptionalSizeBytes() {
        val withSize =
            json.decodeFromString<ArtifactReference>(
                """
                {
                  "url": "https://cdn.example/files/report.pdf",
                  "expiresAt": "2026-12-25T00:00:00Z",
                  "downloadUrl": "https://cdn.example/download/report.pdf",
                  "filename": "report.pdf",
                  "contentType": "application/pdf",
                  "sizeBytes": 245760,
                  "target": { "kind": "file", "id": "30000000-0000-4000-8000-000000000001" }
                }
                """
                    .trimIndent(),
            )
        assertEquals(245760L, withSize.sizeBytes)

        val withoutSize =
            json.decodeFromString<ArtifactReference>(
                """
                {
                  "url": "https://cdn.example/files/report.pdf",
                  "expiresAt": "2026-12-25T00:00:00Z",
                  "downloadUrl": "https://cdn.example/download/report.pdf",
                  "filename": "report.pdf",
                  "contentType": "application/pdf",
                  "target": { "kind": "file", "id": "30000000-0000-4000-8000-000000000001" }
                }
                """
                    .trimIndent(),
            )
        assertNull(withoutSize.sizeBytes)
    }
}
