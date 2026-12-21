package ai.okou.android.artifacts

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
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
class ArtifactRemoteTextServiceTest {
    @Test
    fun remoteArtifactServiceLoadsBomStrippedCsvTsvJsonAndGracefulFallback() = runTest {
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
    }

    @Test
    fun remoteArtifactServiceLoadsCodeConfigFilesAndRejectsNulBytePayloads() = runTest {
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
    }

    @Test
    fun remoteArtifactServiceLoadsTruncatedLogJsonCsvZeroByte416AndRejectsBinaryPrefix() = runTest {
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
        runTest {
            ArtifactsTestApi().use { api ->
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
        }

    private suspend fun withRemoteArtifacts(
        onFile: (String) -> MockResponse?,
        block: suspend (load: suspend (name: String, mime: String) -> ArtifactContent) -> Unit,
    ) {
        ArtifactsTestApi().use { api ->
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
}
