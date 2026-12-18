package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import ai.okou.android.feature.artifacts.R
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = ArtifactsTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtifactTruncatedTextPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun remoteArtifactServiceLoadsTruncatedLogJsonCsvZeroByte416AndRejectsBinaryPrefix() = runTest {
        ArtifactsTestApi().use { api ->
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

            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/app.log" ->
                        MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-$MAX_TEXT_BYTES/$logTotal")
                            .setBody(Buffer().write(logRangeBytes))
                    "/artifact-bytes/minified.json" ->
                        MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-$MAX_TEXT_BYTES/2000000")
                            .setBody(Buffer().write(jsonRangeBytes))
                    "/artifact-bytes/metrics.csv" ->
                        MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-$MAX_TEXT_BYTES/3000000")
                            .setBody(Buffer().write(csvRangeBytes))
                    "/artifact-bytes/empty.txt" ->
                        MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */0")
                    "/artifact-bytes/fake.log" ->
                        MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-$MAX_TEXT_BYTES/500000")
                            .setBody(Buffer().write(binaryBytes))
                    else -> previous(request)
                }
            }
            val service = api.artifacts
            suspend fun load(name: String, mime: String): ArtifactContent {
                val url = api.server.url("/artifact-bytes/$name")
                return service.fileContent(
                    ArtifactResource.File(url.toString(), name, mime, null),
                    ArtifactAccess(url, mime, name),
                )
            }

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
    fun truncationNoticeAdaptsToExportPermissionTotalSizeAndCsvRowTruncation() {
        val previewLabel = Formatter.formatShortFileSize(compose.activity, MAX_TEXT_BYTES)
        val totalLabel = Formatter.formatShortFileSize(compose.activity, 4_200_000L)
        val previewState =
            mutableStateOf(
                buildPreviewState(
                    title = "server.log",
                    content =
                        ArtifactContent.Text(
                            text = "INFO started",
                            truncation = ArtifactTextTruncation(MAX_TEXT_BYTES, 4_200_000L),
                        ),
                    previewOnly = false,
                    exportable = true,
                ),
            )
        compose.setContent {
            OkouTheme(dark = false) {
                ArtifactPreview(
                    source = ViewerMediaSource.Artifact(previewState.value, model = null),
                    position = rememberScrollState(),
                    wide = false,
                    sourceChat = null,
                    restoreSourceFocus = false,
                    onSourceFocusRestored = {},
                    onSource = {},
                    chrome = ViewerPageChrome(),
                    onBrowserLaunchFailure = null,
                )
            }
        }

        // 1. Byte-truncated with known distinct total + exportable access.
        compose
            .onNodeWithText(
                compose.activity.getString(
                    R.string.artifact_text_truncated_of_total_exportable,
                    previewLabel,
                    totalLabel,
                ),
            )
            .assertIsDisplayed()

        // 2. Preview-only artifact omits Save/Open guidance while keeping scope notice.
        compose.runOnIdle {
            previewState.value =
                buildPreviewState(
                    title = "restricted.log",
                    content =
                        ArtifactContent.Text(
                            text = "INFO restricted",
                            truncation = ArtifactTextTruncation(MAX_TEXT_BYTES, 4_200_000L),
                        ),
                    previewOnly = true,
                    exportable = false,
                )
        }
        compose
            .onNodeWithText(
                compose.activity.getString(
                    R.string.artifact_text_truncated_of_total,
                    previewLabel,
                    totalLabel,
                ),
            )
            .assertIsDisplayed()

        // 3. Total rounding to same label as previewBytes omits redundant "of 262 kB".
        compose.runOnIdle {
            previewState.value =
                buildPreviewState(
                    title = "near-limit.log",
                    content =
                        ArtifactContent.Text(
                            text = "INFO near limit",
                            truncation =
                                ArtifactTextTruncation(MAX_TEXT_BYTES, MAX_TEXT_BYTES + 1L),
                        ),
                    previewOnly = false,
                    exportable = true,
                )
        }
        compose
            .onNodeWithText(
                compose.activity.getString(
                    R.string.artifact_text_truncated_exportable,
                    previewLabel,
                ),
            )
            .assertIsDisplayed()

        // 4. Row-truncated CSV without byte truncation displays row count notice above table.
        val csvRows = listOf(listOf("id", "value")) + (1..499).map { listOf("$it", "v$it") }
        compose.runOnIdle {
            previewState.value =
                buildPreviewState(
                    title = "rows.csv",
                    content =
                        ArtifactContent.Text(
                            text = "id,value",
                            structured =
                                ArtifactStructuredText.Table("CSV", csvRows, truncated = true),
                            truncation = ArtifactTextTruncation(displayedRows = 500),
                        ),
                    previewOnly = false,
                    exportable = true,
                )
        }
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
        compose
            .onNodeWithText(
                compose.activity.getString(R.string.artifact_table_truncated_exportable, "500"),
            )
            .assertIsDisplayed()
        compose.onNodeWithTag("artifact_csv_table").assertIsDisplayed()

        // 5. Byte + row truncated CSV on preview-only shows row count + total without export hint.
        compose.runOnIdle {
            previewState.value =
                buildPreviewState(
                    title = "huge.csv",
                    content =
                        ArtifactContent.Text(
                            text = "id,value",
                            structured =
                                ArtifactStructuredText.Table("CSV", csvRows, truncated = true),
                            truncation =
                                ArtifactTextTruncation(
                                    previewBytes = MAX_TEXT_BYTES,
                                    totalBytes = 4_200_000L,
                                    displayedRows = 500,
                                ),
                        ),
                    previewOnly = true,
                    exportable = false,
                )
        }
        compose
            .onNodeWithText(
                compose.activity.getString(
                    R.string.artifact_table_truncated_of_total,
                    "500",
                    totalLabel,
                ),
            )
            .assertIsDisplayed()
        assertNotNull(compose.onNodeWithTag("artifact_csv_table").fetchSemanticsNode())
    }

    private fun buildPreviewState(
        title: String,
        content: ArtifactContent.Text,
        previewOnly: Boolean,
        exportable: Boolean,
    ): ArtifactPreviewState {
        val item = ArtifactItem("art-$title", title, ArtifactKind.File, null)
        val url = "https://cdn.okou.io/$title".toHttpUrl()
        val access =
            ArtifactAccess(
                url = url,
                type = "text/plain",
                name = title,
                save = if (exportable) ArtifactSave(item.id, title, "text/plain") else null,
                previewOnly = previewOnly,
            )
        return ArtifactPreviewState(item.id, item, access = access, content = content)
    }
}
