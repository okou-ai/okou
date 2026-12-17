package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.down
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.up
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.test.runTest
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
    qualifiers = "en-rUS-w320dp-h840dp",
    application = ArtifactsTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtifactStructuredTextPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun csvTableRendersScrollsKeepsCopyActionFixedAndCopiesTsv() {
        val raw =
            "ID,Owner,Status,Region,Notes\n" +
                "1,Ada,\"Ship\nsoon\",North,\"Update the release notes before publishing\"\n" +
                "2,Bob,Draft,South,Ready"
        val structured = parseStructured(ArtifactDocumentFormat.Csv, raw)
        showPreview(title = "metrics.csv", text = raw, structured = structured)

        compose.onNodeWithTag("artifact_csv_table").assertIsDisplayed()
        compose.onNodeWithText("CSV").assertIsDisplayed()
        compose.onNodeWithText("ID").assertIsDisplayed()
        compose.onNodeWithText("Ada").assertIsDisplayed()

        val copy = copyButton(UiR.string.conversation_table_copy)
        val initialCopyBounds = copy.getUnclippedBoundsInRoot()
        val grid = compose.onNodeWithTag("artifact_csv_table_grid")
        assertTrue(horizontalRange(grid).maxValue() > 0f)
        scrollBy(grid, 400f)
        compose.waitUntil(5_000) { horizontalRange(grid).value() > 0f }
        compose.onNodeWithText("Ready").assertIsDisplayed()
        assertEquals(initialCopyBounds, copy.getUnclippedBoundsInRoot())

        copy.performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals(
            "ID\tOwner\tStatus\tRegion\tNotes\n" +
                "1\tAda\tShip soon\tNorth\tUpdate the release notes before publishing\n" +
                "2\tBob\tDraft\tSouth\tReady",
            clipboard(),
        )
    }

    @Test
    @Config(sdk = [32])
    fun csvAndJsonCopyReportFeedbackNoticesBeforeAndroid13() {
        val notices = mutableListOf<CopyFeedbackNotice>()
        val csvRaw = "k,v\na,1"
        val csvStructured = parseStructured(ArtifactDocumentFormat.Csv, csvRaw)
        val jsonRaw = """{"ok":true}"""
        val jsonStructured = parseStructured(ArtifactDocumentFormat.Json, jsonRaw)
        val codeRaw = "port = 8080"
        val codeStructured = parseStructured(ArtifactDocumentFormat.Code("toml"), codeRaw)
        compose.setContent {
            OkouTheme(dark = false) {
                Column {
                    for ((raw, structured) in
                        listOf(
                            csvRaw to csvStructured,
                            jsonRaw to jsonStructured,
                            codeRaw to codeStructured,
                        )) {
                        ArtifactTextPreviewBody(
                            text = raw,
                            markdown = null,
                            interactiveActive = true,
                            documentActions = null,
                            structured = structured,
                            onCopyFeedback = { notices.add(it) },
                        )
                    }
                }
            }
        }
        copyButton(UiR.string.conversation_table_copy).performClick()
        compose.waitUntil(5_000) { notices.size == 1 }
        compose
            .onNode(
                hasAnyAncestor(hasTestTag("artifact_json_preview")) and
                    androidx.compose.ui.test.hasContentDescription(
                        compose.activity.getString(UiR.string.conversation_code_copy),
                    ),
            )
            .performClick()
        compose.waitUntil(5_000) { notices.size == 2 }
        compose
            .onNode(
                hasAnyAncestor(hasTestTag("artifact_code_preview")) and
                    androidx.compose.ui.test.hasContentDescription(
                        compose.activity.getString(UiR.string.conversation_code_copy),
                    ),
            )
            .performClick()
        compose.waitUntil(5_000) { notices.size == 3 }
        assertEquals(
            listOf(
                CopyFeedbackNotice(UiR.string.conversation_table_copied),
                CopyFeedbackNotice(UiR.string.conversation_code_copied),
                CopyFeedbackNotice(UiR.string.conversation_code_copied),
            ),
            notices,
        )
    }

    @Test
    fun tsvTableRendersLabelAndCopiesNormalizedTsv() {
        val raw = "team\tscore\nandroid\t99"
        showPreview("scores.tsv", raw, parseStructured(ArtifactDocumentFormat.Tsv, raw))

        compose.onNodeWithTag("artifact_csv_table").assertIsDisplayed()
        compose.onNodeWithText("TSV").assertIsDisplayed()
        compose.onNodeWithText("android").assertIsDisplayed()
        compose.onNodeWithText("99").assertIsDisplayed()
        copyButton(UiR.string.conversation_table_copy).performClick()
        compose.waitUntil(5_000) { clipboard() == "team\tscore\nandroid\t99" }
    }

    @Test
    fun jsonCardFormatsHighlightsOffThreadAndCopiesFormattedJson() {
        val raw = """{"status":"ok","delta":-1.5e-3,"active":true,"items":[1,2]}"""
        val structured =
            parseStructured(ArtifactDocumentFormat.Json, raw)
                as ArtifactStructuredText.FormattedJson
        showPreview(title = "payload.json", text = raw, structured = structured)

        compose.onNodeWithTag("artifact_json_preview").assertIsDisplayed()
        compose.onNodeWithText("JSON").assertIsDisplayed()
        val sourceText = compose.onNodeWithText("\"status\": \"ok\"", substring = true)
        sourceText.assertIsDisplayed()

        // Verify off-thread syntax highlighting populates distinct spans on the rendered text.
        waitForSyntaxHighlight(sourceText)

        copyButton(UiR.string.conversation_code_copy).performClick()
        compose.waitUntil(5_000) { clipboard() == structured.formatted }
    }

    @Test
    fun jsonCardReplacesDisplayedTextImmediatelyWhenDocumentUpdatesInPlace() {
        val firstRaw = """{"version":1,"name":"first"}"""
        val secondRaw = """{"version":2,"name":"second"}"""
        val first =
            parseStructured(ArtifactDocumentFormat.Json, firstRaw)
                as ArtifactStructuredText.FormattedJson
        val second =
            parseStructured(ArtifactDocumentFormat.Json, secondRaw)
                as ArtifactStructuredText.FormattedJson
        val activeStructured = mutableStateOf<ArtifactStructuredText>(first)
        compose.setContent {
            OkouTheme(dark = false) {
                ArtifactTextPreviewBody(
                    text = firstRaw,
                    markdown = null,
                    interactiveActive = true,
                    documentActions = null,
                    structured = activeStructured.value,
                )
            }
        }
        compose.onNodeWithText("\"name\": \"first\"", substring = true).assertIsDisplayed()
        compose.runOnIdle { activeStructured.value = second }
        val updatedNode = compose.onNodeWithText("\"name\": \"second\"", substring = true)
        updatedNode.assertIsDisplayed()
        compose.onNodeWithText("\"name\": \"first\"", substring = true).assertDoesNotExist()
        waitForSyntaxHighlight(updatedNode)
    }

    @Test
    fun malformedStructuredDocumentsFallBackToRawSelectableText() {
        val brokenJson = """{"unclosed": [1, 2,"""
        assertNull(parseArtifactStructuredText(ArtifactDocumentFormat.Json, brokenJson))
        showPreview(title = "broken.json", text = brokenJson, structured = null)
        compose.onNodeWithText(brokenJson).assertIsDisplayed()
        compose.onNodeWithTag("artifact_json_preview").assertDoesNotExist()
        compose.onNodeWithTag("artifact_csv_table").assertDoesNotExist()
    }

    @Test
    fun overflowingCsvAndJsonHandOffEdgeDragsAndContainMidDragsInsidePager() {
        val wideCsv =
            "Col1,Col2,Col3,Col4,Col5,Col6\n" +
                "AlphaValue,BetaValue,GammaValue,DeltaValue,EpsilonValue,ZetaValue"
        val wideJson = """{"longKey":"${"very_long_segment_".repeat(12)}"}"""
        val csvStructured = parseStructured(ArtifactDocumentFormat.Csv, wideCsv)
        val jsonStructured = parseStructured(ArtifactDocumentFormat.Json, wideJson)

        var currentPage = 1
        compose.setContent {
            OkouTheme(dark = false) {
                val pagerState = rememberPagerState(initialPage = 1, pageCount = { 3 })
                currentPage = pagerState.currentPage
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize().testTag("test_pager"),
                ) { page ->
                    when (page) {
                        0 -> Text("Previous page")
                        1 ->
                            StructuredPreview(
                                id = "csv-wide",
                                title = "wide.csv",
                                text = wideCsv,
                                structured = csvStructured,
                                active = pagerState.currentPage == 1,
                            )
                        else ->
                            StructuredPreview(
                                id = "json-wide",
                                title = "wide.json",
                                text = wideJson,
                                structured = jsonStructured,
                                active = pagerState.currentPage == 2,
                            )
                    }
                }
            }
        }

        // Page 1 (wide CSV): inward drags and mid-drag/fling hits at the edge stay on Page 1.
        val csvGrid = compose.onNodeWithTag("artifact_csv_table_grid")
        assertTrue(horizontalRange(csvGrid).maxValue() > 0f)
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(1, currentPage)
        assertTrue(horizontalRange(csvGrid).value() > 0f)

        // Dragging/flinging across the right edge in one gesture does not turn the page.
        scrollBy(
            csvGrid,
            (horizontalRange(csvGrid).maxValue() - 20f) - horizontalRange(csvGrid).value(),
        )
        compose.waitForIdle()
        csvGrid.performTouchInput { swipeLeft(durationMillis = 120) }
        compose.waitForIdle()
        assertEquals(1, currentPage)
        assertEquals(horizontalRange(csvGrid).maxValue(), horizontalRange(csvGrid).value(), 1f)

        // Starting inward from the right edge and reversing past the edge stays on Page 1.
        csvGrid.performTouchInput {
            down(center)
            moveBy(Offset(80f, 0f))
            moveBy(Offset(-220f, 0f))
            up()
        }
        compose.waitForIdle()
        assertEquals(1, currentPage)
        assertEquals(horizontalRange(csvGrid).maxValue(), horizontalRange(csvGrid).value(), 1f)

        // A fresh swipe started at the right edge hands off cleanly to Page 2 (wide JSON).
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { currentPage == 2 }

        // Page 2 (wide JSON): inward drag and fling across the left edge stay on Page 2.
        val jsonSource = compose.onNodeWithTag("artifact_json_source")
        assertTrue(horizontalRange(jsonSource).maxValue() > 0f)
        jsonSource.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(2, currentPage)
        assertTrue(horizontalRange(jsonSource).value() > 0f)

        scrollBy(jsonSource, 20f - horizontalRange(jsonSource).value())
        compose.waitForIdle()
        jsonSource.performTouchInput { swipeRight(durationMillis = 120) }
        compose.waitForIdle()
        assertEquals(2, currentPage)
        assertEquals(0f, horizontalRange(jsonSource).value(), 1f)

        // A fresh swipe started at the left edge hands off back to Page 1 (wide CSV).
        jsonSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 1 }

        // Scroll CSV back to the left edge, then a fresh swipe right hands off to Page 0.
        scrollBy(csvGrid, -20_000f)
        compose.waitForIdle()
        assertEquals(0f, horizontalRange(csvGrid).value(), 1f)
        csvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 0 }
    }

    @Test
    fun nonOverflowingAndRtlStructuredPreviewsHandOffToPager() {
        val narrowCsv = "A,B\n1,2"
        val wideCsv =
            "Col1,Col2,Col3,Col4,Col5,Col6\n" +
                "AlphaValue,BetaValue,GammaValue,DeltaValue,EpsilonValue,ZetaValue"
        val wideJson = """{"longKey":"${"very_long_segment_".repeat(12)}"}"""
        val narrowCsvStructured = parseStructured(ArtifactDocumentFormat.Csv, narrowCsv)
        val wideCsvStructured = parseStructured(ArtifactDocumentFormat.Csv, wideCsv)
        val wideJsonStructured = parseStructured(ArtifactDocumentFormat.Json, wideJson)

        var currentPage = 1
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme(dark = false) {
                    val pagerState = rememberPagerState(initialPage = 1, pageCount = { 4 })
                    currentPage = pagerState.currentPage
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize().testTag("rtl_test_pager"),
                    ) { page ->
                        when (page) {
                            0 ->
                                StructuredPreview(
                                    id = "csv-narrow",
                                    title = "narrow.csv",
                                    text = narrowCsv,
                                    structured = narrowCsvStructured,
                                    active = pagerState.currentPage == 0,
                                    modifier = Modifier.testTag("rtl_page_0"),
                                )
                            1 ->
                                StructuredPreview(
                                    id = "csv-rtl-wide",
                                    title = "wide-rtl.csv",
                                    text = wideCsv,
                                    structured = wideCsvStructured,
                                    active = pagerState.currentPage == 1,
                                    modifier = Modifier.testTag("rtl_page_1"),
                                )
                            2 ->
                                StructuredPreview(
                                    id = "json-rtl-wide",
                                    title = "wide-rtl.json",
                                    text = wideJson,
                                    structured = wideJsonStructured,
                                    active = pagerState.currentPage == 2,
                                    modifier = Modifier.testTag("rtl_page_2"),
                                )
                            else -> Text("Last RTL page")
                        }
                    }
                }
            }
        }

        // Page 1 (native RTL wide CSV): swipeRight scrolls inward; fresh swipeLeft at 0 goes to 0.
        val narrowCsvGrid = descendant("artifact_csv_table_grid", "rtl_page_0")
        val csvGrid = descendant("artifact_csv_table_grid", "rtl_page_1")
        assertTrue(horizontalRange(csvGrid).maxValue() > 0f)
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { currentPage == 0 }

        // Page 0 (non-overflowing CSV): swipeRight turns back to Page 1.
        narrowCsvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 1 }

        // Scroll RTL CSV to its far end, then fresh swipeRight hands off to Page 2 (LTR JSON).
        csvGrid.performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertEquals(1, currentPage)
        assertTrue(horizontalRange(csvGrid).value() > 0f)
        scrollBy(csvGrid, 20_000f)
        compose.waitForIdle()
        assertEquals(horizontalRange(csvGrid).maxValue(), horizontalRange(csvGrid).value(), 1f)
        csvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 2 }

        // Page 2 (LTR-forced JSON inside RTL pager): swipeLeft scrolls inward, fresh swipeRight at
        // value == 0 hands off to Page 3 (next page in RTL).
        val jsonSource = descendant("artifact_json_source", "rtl_page_2")
        assertTrue(horizontalRange(jsonSource).maxValue() > 0f)
        jsonSource.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(2, currentPage)
        assertTrue(horizontalRange(jsonSource).value() > 0f)
        scrollBy(jsonSource, -20_000f)
        compose.waitForIdle()
        assertEquals(0f, horizontalRange(jsonSource).value(), 1f)
        jsonSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 3 }
    }

    @Test
    fun passiveStructuredPreviewHidesCopyActions() {
        val raw = "a,b\n1,2"
        showPreview(
            "passive.csv",
            raw,
            parseStructured(ArtifactDocumentFormat.Csv, raw),
            active = false,
        )

        compose.onNodeWithTag("artifact_csv_table").assertIsDisplayed()
        copyButton(UiR.string.conversation_table_copy).assertDoesNotExist()
    }

    @Test
    @Config(fontScale = 2f)
    fun rtlDarkLargeFontScaleKeepsCsvRtlAndJsonSourceLtr() {
        val csvRaw = "رقم,اسم\n1,علي"
        showPreview(
            title = "rtl.csv",
            text = csvRaw,
            structured = parseStructured(ArtifactDocumentFormat.Csv, csvRaw),
            id = "rtl-csv",
            dark = true,
            rtl = true,
        )
        val first = compose.onNodeWithText("رقم").assertIsDisplayed().getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("اسم").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Expected RTL column order: first=$first second=$second",
            first.left >= second.right,
        )
    }

    @Test
    @Config(fontScale = 2f)
    fun rtlDarkLargeFontScaleKeepsJsonSourceLtrWhileHeaderFollowsRtl() {
        val jsonRaw = """{"k":1}"""
        showPreview(
            title = "rtl.json",
            text = jsonRaw,
            structured = parseStructured(ArtifactDocumentFormat.Json, jsonRaw),
            id = "rtl-json",
            dark = true,
            rtl = true,
        )
        val label = compose.onNodeWithText("JSON").assertIsDisplayed().getUnclippedBoundsInRoot()
        val copy =
            copyButton(UiR.string.conversation_code_copy)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue("Expected RTL header with label right of copy button", label.left >= copy.right)

        val sourceNode = compose.onNodeWithText("\"k\": 1", substring = true).assertIsDisplayed()
        assertEquals(ResolvedTextDirection.Ltr, textLayoutOf(sourceNode).getParagraphDirection(0))
    }

    @Test
    fun remoteArtifactServiceLoadsBomStrippedCsvTsvJsonAndGracefulFallback() = runTest {
        ArtifactsTestApi().use { api ->
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/metrics.csv" ->
                        MockResponse().setBody("\uFEFFname,score\nokou,100")
                    "/artifact-bytes/table.tsv" -> MockResponse().setBody("\uFEFFk\tv\nalpha\t1")
                    "/artifact-bytes/config.json" -> MockResponse().setBody("\uFEFF{\"ok\":true}")
                    "/artifact-bytes/broken.json" -> MockResponse().setBody("{broken")
                    else -> previous(request)
                }
            }
            val service = api.artifacts
            suspend fun loadText(name: String, mime: String): ArtifactContent.Text {
                val url = api.server.url("/artifact-bytes/$name")
                return service.fileContent(
                    ArtifactResource.File(url.toString(), name, mime, null),
                    ArtifactAccess(url, mime, name),
                ) as ArtifactContent.Text
            }

            val csvContent = loadText("metrics.csv", "text/plain")
            assertEquals("name,score\nokou,100", csvContent.text)
            assertEquals(
                ArtifactStructuredText.Table(
                    "CSV",
                    listOf(listOf("name", "score"), listOf("okou", "100")),
                ),
                csvContent.structured,
            )

            val tsvContent = loadText("table.tsv", "text/tab-separated-values")
            assertEquals(
                ArtifactStructuredText.Table("TSV", listOf(listOf("k", "v"), listOf("alpha", "1"))),
                tsvContent.structured,
            )

            val jsonContent = loadText("config.json", "text/json")
            assertEquals("{\"ok\":true}", jsonContent.text)
            assertNotNull(jsonContent.structured)
            assertEquals(
                ArtifactStructuredText.FormattedJson("{\n  \"ok\": true\n}"),
                jsonContent.structured,
            )

            val brokenContent = loadText("broken.json", "application/json")
            assertEquals("{broken", brokenContent.text)
            assertNull(brokenContent.structured)
        }
    }

    @Test
    fun codeCardHighlightsOffThreadExpandsTabsAndCopiesRawSource() {
        val raw = "fun greet(): Int {\r\n\tval msg = \"ok\"\r\n\treturn 42 // answer\r\n}\r\n"
        val structured =
            parseStructured(ArtifactDocumentFormat.Code("kt"), raw) as ArtifactStructuredText.Code
        showPreview(title = "Main.kt", text = raw, structured = structured)

        compose.onNodeWithTag("artifact_code_preview").assertIsDisplayed()
        compose.onNodeWithText("Kotlin").assertIsDisplayed()
        val sourceNode = compose.onNodeWithText("    val msg = \"ok\"", substring = true)
        sourceNode.assertIsDisplayed()

        waitForSyntaxHighlight(sourceNode)

        copyButton(UiR.string.conversation_code_copy).performClick()
        compose.waitUntil(5_000) { clipboard() == raw }
    }

    @Test
    fun codeCardUpdatesInPlaceWhenLanguageOrSourceChanges() {
        val yaml =
            parseStructured(
                ArtifactDocumentFormat.Code("yaml"),
                "enabled: true\nport: 8080 # yaml",
            )
                as ArtifactStructuredText.Code
        val python =
            parseStructured(
                ArtifactDocumentFormat.Code("py"),
                "def run():\n    return \"ok\" # py",
            )
                as ArtifactStructuredText.Code
        val activeStructured = mutableStateOf<ArtifactStructuredText>(yaml)
        val darkTheme = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = darkTheme.value) {
                ArtifactTextPreviewBody(
                    text = yaml.copyText,
                    markdown = null,
                    interactiveActive = true,
                    documentActions = null,
                    structured = activeStructured.value,
                )
            }
        }
        compose.onNodeWithText("YAML").assertIsDisplayed()
        compose.onNodeWithText("enabled: true", substring = true).assertIsDisplayed()

        compose.runOnIdle { activeStructured.value = python }
        compose.onNodeWithText("Python").assertIsDisplayed()
        val updated = compose.onNodeWithText("def run():", substring = true)
        updated.assertIsDisplayed()
        compose.onNodeWithText("enabled: true", substring = true).assertDoesNotExist()
        waitForSyntaxHighlight(updated)
        val lightColors =
            textLayoutOf(updated).layoutInput.text.spanStyles.map { it.item.color }.distinct()

        // Toggling light -> dark re-highlights with dark-mode palette colors.
        compose.runOnIdle { darkTheme.value = true }
        compose.waitUntil(5_000) {
            val currentColors =
                textLayoutOf(updated).layoutInput.text.spanStyles.map { it.item.color }.distinct()
            currentColors.size >= 3 && currentColors != lightColors
        }

        // Switching language while keeping identical display text re-highlights for the new
        // grammar.
        val sameTextYaml =
            parseStructured(ArtifactDocumentFormat.Code("yaml"), "enabled: true")
                as ArtifactStructuredText.Code
        val sameTextPython =
            parseStructured(ArtifactDocumentFormat.Code("py"), "enabled: true")
                as ArtifactStructuredText.Code
        compose.runOnIdle { activeStructured.value = sameTextYaml }
        val sameNode = compose.onNodeWithText("enabled: true").assertIsDisplayed()
        compose.waitUntil(5_000) {
            val annotated = textLayoutOf(sameNode).layoutInput.text
            annotated.spanStyles.map { annotated.text.substring(it.start, it.end) } ==
                listOf("enabled", "true")
        }
        compose.runOnIdle { activeStructured.value = sameTextPython }
        compose.onNodeWithText("Python").assertIsDisplayed()
        compose.waitUntil(5_000) {
            textLayoutOf(sameNode).layoutInput.text.spanStyles.isEmpty()
        }
    }

    @Test
    @Config(fontScale = 2f)
    fun codeCardKeepsLtrSourceInRtlDarkPagerAndHandsOffEdgeDrags() {
        val wideYaml =
            "service: okou\nendpoint: \"https://example.invalid/${"segment_".repeat(14)}\"\nretries: 3"
        val structured = parseStructured(ArtifactDocumentFormat.Code("yaml"), wideYaml)
        var currentPage = 0
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme(dark = true) {
                    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })
                    currentPage = pagerState.currentPage
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize().testTag("code_rtl_pager"),
                    ) { page ->
                        if (page == 0) {
                            StructuredPreview(
                                id = "rtl-yaml",
                                title = "deploy.yaml",
                                text = wideYaml,
                                structured = structured,
                                active = pagerState.currentPage == 0,
                                modifier = Modifier.testTag("code_rtl_page_0"),
                            )
                        } else {
                            Text("Next RTL page")
                        }
                    }
                }
            }
        }

        val label = compose.onNodeWithText("YAML").assertIsDisplayed().getUnclippedBoundsInRoot()
        val copy =
            copyButton(UiR.string.conversation_code_copy)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue("Expected RTL header with label right of copy button", label.left >= copy.right)

        val codeSource = descendant("artifact_code_source", "code_rtl_page_0")
        val textNode = compose.onNodeWithText("service: okou", substring = true).assertIsDisplayed()
        assertEquals(ResolvedTextDirection.Ltr, textLayoutOf(textNode).getParagraphDirection(0))
        assertTrue(horizontalRange(codeSource).maxValue() > 0f)

        // Inward drag scrolls LTR code horizontally without turning the RTL pager.
        codeSource.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(0, currentPage)
        assertTrue(horizontalRange(codeSource).value() > 0f)

        // Return to left edge (value == 0), then fresh swipeRight hands off to RTL page 1.
        scrollBy(codeSource, -20_000f)
        compose.waitForIdle()
        assertEquals(0f, horizontalRange(codeSource).value(), 1f)
        codeSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 1 }
    }

    @Test
    fun remoteArtifactServiceLoadsCodeConfigFilesAndRejectsNulBytePayloads() = runTest {
        ArtifactsTestApi().use { api ->
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/deploy.yaml" ->
                        MockResponse().setBody("\uFEFFname: okou\nreplicas: 2\n")
                    "/artifact-bytes/Dockerfile" ->
                        MockResponse().setBody("FROM alpine:3.20\nRUN echo ok\n")
                    "/artifact-bytes/AndroidManifest.xml" ->
                        MockResponse()
                            .setBody(Buffer().write(byteArrayOf(0x03, 0x00, 0x08, 0x00, 0x3C)))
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

    private fun parseStructured(
        format: ArtifactDocumentFormat,
        raw: String,
    ): ArtifactStructuredText = checkNotNull(parseArtifactStructuredText(format, raw))

    private fun copyButton(labelRes: Int) =
        compose.onNodeWithContentDescription(compose.activity.getString(labelRes))

    private fun descendant(tag: String, ancestorTag: String) =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(ancestorTag)))

    private fun horizontalRange(node: SemanticsNodeInteraction) =
        node.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]

    private fun scrollBy(node: SemanticsNodeInteraction, dx: Float) {
        node.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(dx, 0f)) }
    }

    private fun textLayoutOf(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        return layouts.single()
    }

    private fun waitForSyntaxHighlight(node: SemanticsNodeInteraction) {
        compose.waitUntil(5_000) {
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            val spans = layouts.singleOrNull()?.layoutInput?.text?.spanStyles.orEmpty()
            spans.map { it.item.color }.distinct().size >= 3
        }
    }

    @Composable
    private fun StructuredPreview(
        id: String,
        title: String,
        text: String,
        structured: ArtifactStructuredText?,
        modifier: Modifier = Modifier,
        active: Boolean = true,
        onFeedback: ((CopyFeedbackNotice) -> Unit)? = null,
    ) {
        val item = ArtifactItem(id, title, ArtifactKind.File, null)
        val preview =
            ArtifactPreviewState(
                item.id,
                item,
                content = ArtifactContent.Text(text, structured = structured),
            )
        ArtifactPreview(
            source = ViewerMediaSource.Artifact(preview, model = null),
            position = rememberScrollState(),
            wide = false,
            sourceChat = null,
            restoreSourceFocus = false,
            onSourceFocusRestored = {},
            onSource = {},
            chrome = ViewerPageChrome(onFeedback = onFeedback),
            onBrowserLaunchFailure = null,
            modifier = modifier,
            active = active,
        )
    }

    private fun showPreview(
        title: String,
        text: String,
        structured: ArtifactStructuredText?,
        active: Boolean = true,
        id: String = "doc-$title",
        dark: Boolean = false,
        rtl: Boolean = false,
        onFeedback: ((CopyFeedbackNotice) -> Unit)? = null,
    ) {
        compose.setContent {
            val content: @Composable () -> Unit = {
                OkouTheme(dark = dark) {
                    StructuredPreview(
                        id = id,
                        title = title,
                        text = text,
                        structured = structured,
                        active = active,
                        onFeedback = onFeedback,
                    )
                }
            }
            if (rtl) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    content = content,
                )
            } else {
                content()
            }
        }
    }

    private fun clipboard(): String? =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()
}
