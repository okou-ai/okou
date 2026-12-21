package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import android.content.ClipboardManager
import android.text.format.Formatter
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
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.down
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.up
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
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

        compose.onNodeWithContentDescription("Wrap lines").performClick()
        assertTrue(textLayoutOf(sourceText).layoutInput.softWrap)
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
        val csvStructured = parseStructured(ArtifactDocumentFormat.Csv, WIDE_CSV)
        val jsonStructured = parseStructured(ArtifactDocumentFormat.Json, WIDE_JSON)

        val currentPage =
            showPager(pageCount = 3, initialPage = 1, tag = "test_pager") { page, active ->
                when (page) {
                    0 -> Text("Previous page")
                    1 ->
                        StructuredPreview(
                            "csv-wide",
                            "wide.csv",
                            WIDE_CSV,
                            csvStructured,
                            active = active,
                        )
                    else ->
                        StructuredPreview(
                            "json-wide",
                            "wide.json",
                            WIDE_JSON,
                            jsonStructured,
                            active = active,
                        )
                }
            }

        // Page 1 (wide CSV): inward drags and mid-drag/fling hits at the edge stay on Page 1.
        val csvGrid = compose.onNodeWithTag("artifact_csv_table_grid")
        assertTrue(horizontalRange(csvGrid).maxValue() > 0f)
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(1, currentPage())
        assertTrue(horizontalRange(csvGrid).value() > 0f)

        // Dragging/flinging across the right edge in one gesture does not turn the page.
        scrollBy(
            csvGrid,
            (horizontalRange(csvGrid).maxValue() - 20f) - horizontalRange(csvGrid).value(),
        )
        compose.waitForIdle()
        csvGrid.performTouchInput { swipeLeft(durationMillis = 120) }
        compose.waitForIdle()
        assertEquals(1, currentPage())
        assertEquals(horizontalRange(csvGrid).maxValue(), horizontalRange(csvGrid).value(), 1f)

        // Starting inward from the right edge and reversing past the edge stays on Page 1.
        csvGrid.performTouchInput {
            down(center)
            moveBy(Offset(80f, 0f))
            moveBy(Offset(-220f, 0f))
            up()
        }
        compose.waitForIdle()
        assertEquals(1, currentPage())
        assertEquals(horizontalRange(csvGrid).maxValue(), horizontalRange(csvGrid).value(), 1f)

        // A fresh swipe started at the right edge hands off cleanly to Page 2 (wide JSON).
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { currentPage() == 2 }

        // Page 2 (wide JSON): inward drag and fling across the left edge stay on Page 2.
        val jsonSource = compose.onNodeWithTag("artifact_json_source")
        assertTrue(horizontalRange(jsonSource).maxValue() > 0f)
        jsonSource.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(2, currentPage())
        assertTrue(horizontalRange(jsonSource).value() > 0f)

        scrollBy(jsonSource, 20f - horizontalRange(jsonSource).value())
        compose.waitForIdle()
        jsonSource.performTouchInput { swipeRight(durationMillis = 120) }
        compose.waitForIdle()
        assertEquals(2, currentPage())
        assertEquals(0f, horizontalRange(jsonSource).value(), 1f)

        // A fresh swipe started at the left edge hands off back to Page 1 (wide CSV).
        jsonSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage() == 1 }

        // Scroll CSV back to the left edge, then a fresh swipe right hands off to Page 0.
        scrollBy(csvGrid, -20_000f)
        compose.waitForIdle()
        assertEquals(0f, horizontalRange(csvGrid).value(), 1f)
        csvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage() == 0 }
    }

    @Test
    fun nonOverflowingAndRtlStructuredPreviewsHandOffToPager() {
        val narrowCsv = "A,B\n1,2"
        val narrowCsvStructured = parseStructured(ArtifactDocumentFormat.Csv, narrowCsv)
        val wideCsvStructured = parseStructured(ArtifactDocumentFormat.Csv, WIDE_CSV)
        val wideJsonStructured = parseStructured(ArtifactDocumentFormat.Json, WIDE_JSON)

        val currentPage =
            showPager(pageCount = 4, initialPage = 1, tag = "rtl_test_pager", rtl = true) {
                page,
                active ->
                when (page) {
                    0 ->
                        StructuredPreview(
                            "csv-narrow",
                            "narrow.csv",
                            narrowCsv,
                            narrowCsvStructured,
                            Modifier.testTag("rtl_page_0"),
                            active,
                        )
                    1 ->
                        StructuredPreview(
                            "csv-rtl-wide",
                            "wide-rtl.csv",
                            WIDE_CSV,
                            wideCsvStructured,
                            Modifier.testTag("rtl_page_1"),
                            active,
                        )
                    2 ->
                        StructuredPreview(
                            "json-rtl-wide",
                            "wide-rtl.json",
                            WIDE_JSON,
                            wideJsonStructured,
                            Modifier.testTag("rtl_page_2"),
                            active,
                        )
                    else -> Text("Last RTL page")
                }
            }

        // Page 1 (native RTL wide CSV): swipeRight scrolls inward; fresh swipeLeft at 0 goes to 0.
        val narrowCsvGrid = descendant("artifact_csv_table_grid", "rtl_page_0")
        val csvGrid = descendant("artifact_csv_table_grid", "rtl_page_1")
        assertTrue(horizontalRange(csvGrid).maxValue() > 0f)
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { currentPage() == 0 }

        // Page 0 (non-overflowing CSV): swipeRight turns back to Page 1.
        narrowCsvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage() == 1 }

        // Scroll RTL CSV to its far end, then fresh swipeRight hands off to Page 2 (LTR JSON).
        csvGrid.performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertEquals(1, currentPage())
        assertTrue(horizontalRange(csvGrid).value() > 0f)
        scrollBy(csvGrid, 20_000f)
        compose.waitForIdle()
        assertEquals(horizontalRange(csvGrid).maxValue(), horizontalRange(csvGrid).value(), 1f)
        csvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage() == 2 }

        // Page 2 (LTR-forced JSON inside RTL pager): swipeLeft scrolls inward, fresh swipeRight at
        // value == 0 hands off to Page 3 (next page in RTL).
        val jsonSource = descendant("artifact_json_source", "rtl_page_2")
        assertTrue(horizontalRange(jsonSource).maxValue() > 0f)
        jsonSource.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(2, currentPage())
        assertTrue(horizontalRange(jsonSource).value() > 0f)
        scrollBy(jsonSource, -20_000f)
        compose.waitForIdle()
        assertEquals(0f, horizontalRange(jsonSource).value(), 1f)
        jsonSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage() == 3 }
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
        assertFalse(
            SemanticsActions.OnClick in
                compose.onNodeWithTag("artifact_csv_header_0").fetchSemanticsNode().config,
        )
    }

    @Test
    fun csvTableSortsColumnsCyclesDirectionsPreservesWidthsAndCopiesFullTable() {
        val raw = "Owner,Score\nCara,10\nDan,\nAda,2\nBob,-5"
        val structured = parseStructured(ArtifactDocumentFormat.Csv, raw)
        showPreview(title = "scores.csv", text = raw, structured = structured)

        val ownerHeader = compose.onNodeWithTag("artifact_csv_header_0")
        val scoreHeader = compose.onNodeWithTag("artifact_csv_header_1")
        val initialOwnerWidth = ownerHeader.getUnclippedBoundsInRoot().width
        val initialScoreWidth = scoreHeader.getUnclippedBoundsInRoot().width

        // 1st click on Score: ascending (-5, 2, 10, blank last).
        scoreHeader.performClick()
        compose.waitUntil(5_000) {
            val bobTop = compose.onNodeWithText("Bob").getUnclippedBoundsInRoot().top
            val adaTop = compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top
            val caraTop = compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
            val danTop = compose.onNodeWithText("Dan").getUnclippedBoundsInRoot().top
            bobTop < adaTop && adaTop < caraTop && caraTop < danTop
        }
        scoreHeader.assert(
            hasStateDescription(
                compose.activity.getString(R.string.artifact_table_sorted_ascending),
            ),
        )
        assertEquals(initialOwnerWidth, ownerHeader.getUnclippedBoundsInRoot().width)
        assertEquals(initialScoreWidth, scoreHeader.getUnclippedBoundsInRoot().width)

        // 2nd click on Score: descending (10, 2, -5, blank still last).
        scoreHeader.performClick()
        compose.waitUntil(5_000) {
            val caraTop = compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
            val adaTop = compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top
            val bobTop = compose.onNodeWithText("Bob").getUnclippedBoundsInRoot().top
            val danTop = compose.onNodeWithText("Dan").getUnclippedBoundsInRoot().top
            caraTop < adaTop && adaTop < bobTop && bobTop < danTop
        }
        scoreHeader.assert(
            hasStateDescription(
                compose.activity.getString(R.string.artifact_table_sorted_descending),
            ),
        )

        // Copy table while sorted still copies full table in original order.
        copyButton(UiR.string.conversation_table_copy).performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals("Owner\tScore\nCara\t10\nDan\t\nAda\t2\nBob\t-5", clipboard())

        // 3rd click on Score: clears sort back to original order (Cara, Dan, Ada, Bob).
        scoreHeader.performClick()
        compose.waitUntil(5_000) {
            val caraTop = compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
            val danTop = compose.onNodeWithText("Dan").getUnclippedBoundsInRoot().top
            val adaTop = compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top
            caraTop < danTop && danTop < adaTop
        }
        scoreHeader.assert(
            hasStateDescription(compose.activity.getString(R.string.artifact_table_not_sorted)),
        )

        // Clicking a different column starts immediately at ascending.
        ownerHeader.performClick()
        compose.waitUntil(5_000) {
            val adaTop = compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top
            val bobTop = compose.onNodeWithText("Bob").getUnclippedBoundsInRoot().top
            val caraTop = compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
            val danTop = compose.onNodeWithText("Dan").getUnclippedBoundsInRoot().top
            adaTop < bobTop && bobTop < caraTop && caraTop < danTop
        }
        ownerHeader.assert(
            hasStateDescription(
                compose.activity.getString(R.string.artifact_table_sorted_ascending),
            ),
        )
    }

    @Test
    fun csvTableAppliesTabularNumeralsToNumericCellsAndComposesFilterWithSort() {
        val raw = "Owner,Score,Team\nCara,10,Core\nAda,2,Core\nBob,30,Mobile"
        val structured = parseStructured(ArtifactDocumentFormat.Csv, raw)
        lateinit var find: PreviewFindController
        setThemedContent {
            find = rememberPreviewFindController(pageKey = "csv-sort-find")
            Column(Modifier.fillMaxSize()) {
                PreviewFindToolbarHost(
                    find = find,
                    wide = false,
                    expanded = false,
                    wideDetailInset = false,
                ) {}
                StructuredPreview(
                    id = "csv-sort-find",
                    title = "metrics.csv",
                    text = raw,
                    structured = structured,
                    modifier = Modifier.weight(1f),
                    find = find,
                )
            }
        }

        assertEquals(
            "tnum",
            textLayoutOf(compose.onNodeWithText("10")).layoutInput.style.fontFeatureSettings,
        )
        assertNull(
            textLayoutOf(compose.onNodeWithText("Cara")).layoutInput.style.fontFeatureSettings,
        )

        // Filter to "Core" (Cara=10, Ada=2), then sort ascending by Score -> Ada above Cara.
        compose.runOnIdle { find.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("core")
        compose.waitUntilExactlyOneExists(hasText("2 / 3"), 5_000)
        compose.onNodeWithText("Bob").assertDoesNotExist()

        compose.onNodeWithTag("artifact_csv_header_1").performClick()
        compose.waitUntil(5_000) {
            compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top <
                compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
        }

        // Closing Find preserves the active ascending sort across all 3 rows.
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.artifact_find_close),
            )
            .performClick()
        compose.waitUntil(5_000) {
            runCatching {
                    val adaTop = compose.onNodeWithText("Ada").getUnclippedBoundsInRoot().top
                    val caraTop = compose.onNodeWithText("Cara").getUnclippedBoundsInRoot().top
                    val bobTop = compose.onNodeWithText("Bob").getUnclippedBoundsInRoot().top
                    adaTop < caraTop && caraTop < bobTop
                }
                .getOrDefault(false)
        }
    }

    @Test
    @Config(fontScale = 2f)
    fun csvTableSortableHeadersKeep48dpMinimumHeightAt320dp200PercentScale() {
        val raw = "ID,Monthly recurring revenue total\n1,200\n2,100"
        showPreview(
            title = "large.csv",
            text = raw,
            structured = parseStructured(ArtifactDocumentFormat.Csv, raw),
            dark = true,
        )
        val header0 = compose.onNodeWithTag("artifact_csv_header_0")
        val header1 = compose.onNodeWithTag("artifact_csv_header_1")
        val initial0 = header0.getUnclippedBoundsInRoot()
        val initial1 = header1.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >= 48dp header height, got ${initial0.height}",
            initial0.height >= 48.dp,
        )
        assertEquals(initial1.height, initial0.height)

        header1.performClick()
        compose.waitUntil(5_000) {
            runCatching {
                    header1.assert(
                        hasStateDescription(
                            compose.activity.getString(R.string.artifact_table_sorted_ascending),
                        ),
                    )
                    true
                }
                .getOrDefault(false)
        }
        val sorted1 = header1.getUnclippedBoundsInRoot()
        assertEquals(initial1.width, sorted1.width)
        assertEquals(initial1.height, sorted1.height)
        assertEquals(sorted1.height, header0.getUnclippedBoundsInRoot().height)
    }

    @Test
    @Config(fontScale = 2f)
    fun rtlDarkLargeFontScaleKeepsCsvRtlAndJsonSourceLtrWhileHeaderFollowsRtl() {
        val csvRaw = "رقم,اسم\n1,علي"
        val jsonRaw = """{"k":1}"""
        val csvStructured = parseStructured(ArtifactDocumentFormat.Csv, csvRaw)
        val jsonStructured = parseStructured(ArtifactDocumentFormat.Json, jsonRaw)
        val showJson = mutableStateOf(false)
        setThemedContent(dark = true, rtl = true) {
            if (!showJson.value) {
                StructuredPreview(
                    id = "rtl-csv",
                    title = "rtl.csv",
                    text = csvRaw,
                    structured = csvStructured,
                )
            } else {
                StructuredPreview(
                    id = "rtl-json",
                    title = "rtl.json",
                    text = jsonRaw,
                    structured = jsonStructured,
                )
            }
        }
        val first = compose.onNodeWithText("رقم").assertIsDisplayed().getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("اسم").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Expected RTL column order: first=$first second=$second",
            first.left >= second.right,
        )

        compose.runOnIdle { showJson.value = true }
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
    fun structureFindRevealsCollapsedOffPageValuesThenRestoresExpansion() {
        val entries =
            (0..60).joinToString { if (it == 0 || it == 60) "\"needle-$it\"" else it.toString() }
        val raw = """{"items":[$entries]}"""
        val json = parseStructured(ArtifactDocumentFormat.Json, raw)
        lateinit var find: PreviewFindController
        setThemedContent {
            find = rememberPreviewFindController(pageKey = "json-tree")
            Column(Modifier.fillMaxSize()) {
                PreviewFindToolbarHost(
                    find = find,
                    wide = false,
                    expanded = false,
                    wideDetailInset = false,
                ) {}
                StructuredPreview(
                    "json-tree",
                    "items.json",
                    raw,
                    json,
                    modifier = Modifier.weight(1f),
                    find = find,
                )
            }
        }
        compose.onNodeWithTag("artifact_json_source").assertIsDisplayed()
        compose.onNodeWithText("Structure").performClick()
        compose.onNodeWithContentDescription("Collapse all").performClick()
        val first = compose.onNodeWithText("[0]: \"needle-0\"")
        val last = compose.onNodeWithText("[60]: \"needle-60\"")
        first.assertDoesNotExist()
        compose.runOnIdle { find.open() }
        compose.onNodeWithTag("artifact_find_input").performTextInput("needle")
        compose.waitUntilExactlyOneExists(
            hasText("1 / 2") and hasTestTag("artifact_find_count"),
            5_000,
        )
        first.assertIsDisplayed()
        compose.onNodeWithTag("artifact_find_next").performClick()
        compose.waitUntilExactlyOneExists(hasText("[60]: \"needle-60\""), 5_000)
        last.assertIsDisplayed()
        compose.runOnIdle { find.close() }
        first.assertDoesNotExist()
        last.assertDoesNotExist()
        compose.onNodeWithText("items").assert(hasStateDescription("Collapsed"))
        compose.onNodeWithContentDescription("Expand all").performClick()
        first.assertIsDisplayed()
    }

    @Test
    @Config(fontScale = 2f)
    fun structureNodeActionsCopyPathAndValueAndReturnToWrappedSource() {
        val raw = "jobs:\n  - name: build\n  - name: deploy"
        val yaml = parseStructured(ArtifactDocumentFormat.Code("yaml"), raw)
        showPreview("workflow.yml", raw, yaml, dark = true)
        compose.onNodeWithContentDescription("Wrap lines").performClick()
        compose.onNodeWithText("Structure").performClick()
        compose.onNodeWithText("[1]").performScrollTo().performClick()
        val value = compose.onNodeWithText("name: deploy")
        assertTrue(value.getUnclippedBoundsInRoot().height >= 48.dp)
        value.performScrollTo().performClick()
        compose.onNodeWithText("$.jobs[1].name").assertIsDisplayed()
        compose.onNodeWithText("Copy path").performClick()
        compose.waitUntil(5_000) { clipboard() == "$.jobs[1].name" }
        compose.onNodeWithText("[1]").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Copy node").performClick()
        compose.waitUntil(5_000) { clipboard() == "name: deploy" }
        value.performClick()
        compose.onNodeWithText("View in source").performClick()
        val source = compose.onNodeWithText(raw)
        source.assertIsDisplayed()
        assertTrue(textLayoutOf(source).layoutInput.softWrap)
        compose.onNodeWithContentDescription("Copy code").performScrollTo().performClick()
        compose.waitUntil(5_000) { clipboard() == raw }
    }

    @Test
    fun xmlStructureDistinguishesSiblingsAndDoesNotAcceptDtdOrIncompleteTags() {
        val raw =
            """<manifest xmlns:a="urn:test"><item a:id="A"/><item a:id="B">b &amp; c</item></manifest>"""
        val code =
            parseStructured(ArtifactDocumentFormat.Code("xml"), raw) as ArtifactStructuredText.Code
        val tree = checkNotNull(code.structure)
        val attribute = tree.nodes.single { it.path == "/manifest/item[2]/@a:id" }
        assertEquals("B", attribute.copy())
        assertEquals(raw.lastIndexOf("a:id"), attribute.sourceOffset)
        assertEquals("""<item a:id="B">b &amp; c</item>""", checkNotNull(attribute.parent).copy())
        assertEquals("b & c", tree.nodes.last().copy())
        assertNull(documentStructure("xml", "<!DOCTYPE x SYSTEM 'file:///ignored'><x/>"))
        assertNull(documentStructure("xml", "<x><child></x>"))
        assertNull(documentStructure("xml", "<x/><x/>"))
        assertNull(documentStructure("xml", "<x id='1' id='2'/>"))
        val multiline = "<x>\n  <item\n    title='literal id=value'\n    id='target'/>\n</x>"
        val id = checkNotNull(documentStructure("xml", multiline)).nodes.last()
        assertEquals(multiline.lastIndexOf("id="), id.sourceOffset)
        assertEquals("target", id.copy())
        showPreview("manifest.xml", raw, code)
        compose.onNodeWithText("Structure").performClick()
        compose.onNodeWithText("item[2]").performClick()
        compose.onNodeWithText("@a:id: B").assertIsDisplayed()
        compose.onNodeWithText("@a:id: A").assertDoesNotExist()
    }

    @Test
    fun passiveAndIncompleteDocumentsExposeNoStructureActions() {
        val raw = "[options]\nflag = true"
        val toml = parseStructured(ArtifactDocumentFormat.Code("toml"), raw)
        val truncated = checkNotNull(prepareCodeForPreview(raw, "toml", byteTruncated = true))
        val active = mutableStateOf(false)
        setThemedContent {
            StructuredPreview(
                "a",
                "a.toml",
                raw,
                if (active.value) truncated else toml,
                active = active.value,
            )
        }
        compose.onNodeWithText("Structure").assertDoesNotExist()
        compose.runOnIdle { active.value = true }
        compose.onNodeWithText("Structure").assertDoesNotExist()
        compose.onNodeWithTag("artifact_code_source").assertIsDisplayed()
    }

    @Test
    fun patchNavigationRevealsDistantHunksAndKeepsOriginalCopy() {
        val raw =
            ("--- a/one\n+++ b/one\n@@ -1,81 +1,81 @@ start\n" +
                    "-before\n+after\n" +
                    " context\n".repeat(80) +
                    "--- a/two\n+++ b/two\n@@ -8,4 +8,4 @@ end\n" +
                    " a\n b\n c\n-\tx\n+\ty\n")
                .replace("\n", "\r\n")
        val code = parseStructured(ArtifactDocumentFormat.Code("diff"), raw)
        showPreview("sample.patch", raw, code)
        val previous = compose.onNodeWithContentDescription("Previous change")
        val next = compose.onNodeWithContentDescription("Next change")
        val chooser = compose.onNodeWithContentDescription("Jump to change")
        val text = compose.onNodeWithText("@@ -8,4 +8,4 @@ end", substring = true)
        val top = text.getUnclippedBoundsInRoot().top
        previous.assertIsNotEnabled()
        chooser.assert(hasStateDescription("one · 1 / 2")).performClick()
        compose.onNodeWithText("two · +1 −1").assertIsDisplayed()
        compose.onNodeWithText("@@ -8,4 +8,4 @@ end").performClick()
        chooser.assertIsDisplayed().assert(hasStateDescription("two · 2 / 2"))
        next.assertIsNotEnabled()
        val atEnd = text.getUnclippedBoundsInRoot()
        assertTrue(atEnd.top < top)
        assertTrue(atEnd.bottom <= chooser.getUnclippedBoundsInRoot().top + 1.dp)
        previous.performClick()
        chooser.assert(hasStateDescription("one · 1 / 2"))
        assertTrue(text.getUnclippedBoundsInRoot().top > atEnd.top)
        next.performClick()
        chooser.assert(hasStateDescription("two · 2 / 2"))
        previous.performClick()
        copyButton(UiR.string.conversation_code_copy)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.waitUntil(5_000) { clipboard() == raw }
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
    @Config(fontScale = 2f, qualifiers = "en-rUS-w320dp-h892dp-mdpi")
    fun wrapReflowsLongCodeAndPreservesSourceOnANarrowScreen() {
        val raw =
            "message Request {\r\n\tstring long_field_name = 1; // " +
                "word ".repeat(15) +
                "\r\n}\r\n"
        val code = parseStructured(ArtifactDocumentFormat.Code("proto"), raw)
        showPreview("request.proto", raw, code)
        val source = compose.onNodeWithTag("artifact_code_source")
        val text = compose.onNodeWithText("long_field_name", substring = true)
        val toggle = compose.onNodeWithContentDescription("Wrap lines").assertIsDisplayed()
        val copy = copyButton(UiR.string.conversation_code_copy).assertIsDisplayed()
        assertTrue(toggle.getUnclippedBoundsInRoot().right <= copy.getUnclippedBoundsInRoot().left)
        val original = textLayoutOf(text)
        assertTrue(horizontalRange(source).maxValue() > 0f)
        toggle.performClick()
        val wrapped = textLayoutOf(text)
        assertTrue(wrapped.lineCount > original.lineCount)
        assertEquals(original.layoutInput.text.text, wrapped.layoutInput.text.text)
        assertFalse(
            SemanticsProperties.HorizontalScrollAxisRange in source.fetchSemanticsNode().config,
        )
        copy.performClick()
        compose.waitUntil(5_000) { clipboard() == raw }
        toggle.performClick()
        assertEquals(original.lineCount, textLayoutOf(text).lineCount)
        assertTrue(horizontalRange(source).maxValue() > 0f)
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
        val currentPage =
            showPager(
                pageCount = 2,
                initialPage = 0,
                tag = "code_rtl_pager",
                dark = true,
                rtl = true,
            ) { page, active ->
                if (page == 0) {
                    StructuredPreview(
                        "rtl-yaml",
                        "deploy.yaml",
                        wideYaml,
                        structured,
                        Modifier.testTag("code_rtl_page_0"),
                        active,
                    )
                } else {
                    Text("Next RTL page")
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
        assertEquals(0, currentPage())
        assertTrue(horizontalRange(codeSource).value() > 0f)

        // Return to left edge (value == 0), then fresh swipeRight hands off to RTL page 1.
        scrollBy(codeSource, -20_000f)
        compose.waitForIdle()
        assertEquals(0f, horizontalRange(codeSource).value(), 1f)
        codeSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage() == 1 }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun truncationNoticeAdaptsToExportPermissionTotalSizeAndCsvRowTruncation() {
        val previewLabel = Formatter.formatShortFileSize(compose.activity, MAX_TEXT_BYTES)
        val totalLabel = Formatter.formatShortFileSize(compose.activity, 4_200_000L)
        val previewState =
            mutableStateOf(
                truncatedTextState(
                    title = "server.log",
                    text = "INFO started",
                    truncation = ArtifactTextTruncation(MAX_TEXT_BYTES, 4_200_000L),
                    previewOnly = false,
                    exportable = true,
                ),
            )
        setThemedContent {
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

        fun assertNotice(resId: Int, vararg args: Any) {
            compose.onNodeWithText(compose.activity.getString(resId, *args)).assertIsDisplayed()
        }

        fun updateNotice(
            state: ArtifactPreviewState,
            expectedResId: Int,
            vararg expectedArgs: Any,
        ) {
            compose.runOnIdle { previewState.value = state }
            assertNotice(expectedResId, *expectedArgs)
        }

        // 1. Byte-truncated with known distinct total + exportable access.
        assertNotice(R.string.artifact_text_truncated_of_total_exportable, previewLabel, totalLabel)

        // 2. Preview-only artifact omits Save/Open guidance while keeping scope notice.
        updateNotice(
            truncatedTextState(
                title = "restricted.log",
                text = "INFO restricted",
                truncation = ArtifactTextTruncation(MAX_TEXT_BYTES, 4_200_000L),
                previewOnly = true,
                exportable = false,
            ),
            R.string.artifact_text_truncated_of_total,
            previewLabel,
            totalLabel,
        )

        // 3. Total rounding to same label as previewBytes omits redundant "of 262 kB".
        updateNotice(
            truncatedTextState(
                title = "near-limit.log",
                text = "INFO near limit",
                truncation = ArtifactTextTruncation(MAX_TEXT_BYTES, MAX_TEXT_BYTES + 1L),
                previewOnly = false,
                exportable = true,
            ),
            R.string.artifact_text_truncated_exportable,
            previewLabel,
        )

        // 4. Row-truncated CSV without byte truncation displays row count notice above table.
        val csvRows = listOf(listOf("id", "value")) + (1..499).map { listOf("$it", "v$it") }
        val csvTable = ArtifactStructuredText.Table("CSV", csvRows, truncated = true)
        updateNotice(
            truncatedTextState(
                title = "rows.csv",
                text = "id,value",
                truncation = ArtifactTextTruncation(displayedRows = 500),
                previewOnly = false,
                exportable = true,
                structured = csvTable,
            ),
            R.string.artifact_table_truncated_exportable,
            "500",
        )
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
        compose.onNodeWithTag("artifact_csv_table").assertIsDisplayed()

        // 5. Byte + row truncated CSV on preview-only shows row count + total without export hint.
        updateNotice(
            truncatedTextState(
                title = "huge.csv",
                text = "id,value",
                truncation =
                    ArtifactTextTruncation(
                        previewBytes = MAX_TEXT_BYTES,
                        totalBytes = 4_200_000L,
                        displayedRows = 500,
                    ),
                previewOnly = true,
                exportable = false,
                structured = csvTable,
            ),
            R.string.artifact_table_truncated_of_total,
            "500",
            totalLabel,
        )
        assertNotNull(compose.onNodeWithTag("artifact_csv_table").fetchSemanticsNode())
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
            textLayoutOf(node).layoutInput.text.spanStyles.map { it.item.color }.distinct().size >=
                3
        }
    }

    private fun truncatedTextState(
        title: String,
        text: String,
        truncation: ArtifactTextTruncation,
        previewOnly: Boolean,
        exportable: Boolean,
        structured: ArtifactStructuredText? = null,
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
        return ArtifactPreviewState(
            item.id,
            item,
            access = access,
            content =
                ArtifactContent.Text(
                    text = text,
                    structured = structured,
                    truncation = truncation,
                ),
        )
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
        find: PreviewFindController? = null,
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
            find = find,
        )
    }

    private fun setThemedContent(
        dark: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            val themed: @Composable () -> Unit = { OkouTheme(dark = dark, content = content) }
            if (rtl) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    content = themed,
                )
            } else {
                themed()
            }
        }
    }

    private fun showPager(
        pageCount: Int,
        initialPage: Int,
        tag: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        pageContent: @Composable (page: Int, active: Boolean) -> Unit,
    ): () -> Int {
        var currentPage = initialPage
        setThemedContent(dark = dark, rtl = rtl) {
            val pagerState =
                rememberPagerState(initialPage = initialPage, pageCount = { pageCount })
            currentPage = pagerState.currentPage
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize().testTag(tag),
            ) { page ->
                pageContent(page, pagerState.currentPage == page)
            }
        }
        return { currentPage }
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
        setThemedContent(dark = dark, rtl = rtl) {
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

    private fun clipboard(): String? =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    private companion object {
        const val WIDE_CSV =
            "Col1,Col2,Col3,Col4,Col5,Col6\n" +
                "AlphaValue,BetaValue,GammaValue,DeltaValue,EpsilonValue,ZetaValue"
        val WIDE_JSON = """{"longKey":"${"very_long_segment_".repeat(12)}"}"""
    }
}
