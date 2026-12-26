package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactDocumentFormat as DocumentFormat
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
internal abstract class ArtifactPreviewFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    protected fun updateAndSettle(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.waitForIdle()
    }

    protected fun text(label: String, substring: Boolean = false) = compose.text(label, substring)

    protected fun tag(name: String) = compose.tag(name)

    protected fun setThemedContent(
        dark: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        val themed: @Composable () -> Unit = { OkouTheme(dark, content = content) }
        if (rtl) {
            val layoutDirectionOverride = LocalLayoutDirection provides LayoutDirection.Rtl
            CompositionLocalProvider(layoutDirectionOverride, content = themed)
        } else {
            themed()
        }
    }

    protected fun clipboard(): String? =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    protected fun parseStructured(
        format: DocumentFormat,
        raw: String,
    ): ArtifactStructuredText = checkNotNull(parseArtifactStructuredText(format, raw))

    protected fun copyButton(labelRes: Int) =
        compose.onNodeWithContentDescription(compose.activity.getString(labelRes))

    protected fun scrollBy(node: SemanticsNodeInteraction, dx: Float) {
        node.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(dx, 0f)) }
    }
}

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w320dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactLargeTablePreviewTest : ArtifactPreviewFixture() {

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp-mdpi", fontScale = 2f)
    fun narrowLargeTextCsvBoundsInitialCellLayouts() {
        checkInitialTableCells(DocumentFormat.Csv, wide = false)
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h840dp-mdpi")
    fun wideTsvBoundsInitialCellLayouts() {
        checkInitialTableCells(DocumentFormat.Tsv, wide = true)
    }

    private fun numericTable(rowCount: Int, format: DocumentFormat = DocumentFormat.Csv) =
        (0 until rowCount).joinToString("\n") { row ->
            (0..7).joinToString(if (format == DocumentFormat.Tsv) "\t" else ",") { column ->
                if (row == 0) "Header$column" else (8 * row + column).toString()
            }
        }

    private fun checkInitialTableCells(format: DocumentFormat, wide: Boolean) {
        val size = mutableIntStateOf(11)
        setThemedContent {
            key(size.intValue) {
                val raw = remember { numericTable(size.intValue, format) }
                val table = remember { parseStructured(format, raw) }
                StructuredPreview("numbers", "numbers", raw, table, wide = wide)
            }
        }

        fun bodyCells(): Int {
            val nodes =
                compose
                    .onAllNodes(
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and
                            hasAnyAncestor(hasTestTag("artifact_csv_table_grid")) and
                            !hasAnyAncestor(hasTestTag("artifact_csv_table_header")),
                        useUnmergedTree = true,
                    )
                    .fetchSemanticsNodes()
            val measured = nodes.count { it.size.width > 0 && it.size.height > 0 }
            assertEquals(nodes.size, measured)
            text("8").assertIsDisplayed()
            return measured
        }
        assertEquals(80, bodyCells())
        updateAndSettle { size.intValue = 101 }
        val initial = bodyCells()
        assertTrue("Initial body cells = $initial", initial in 80..320)
        updateAndSettle { size.intValue = 500 }
        assertEquals(initial, bodyCells())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp-mdpi", fontScale = 2f)
    fun largeCsvReachesLastCellAndHandsOffAtTheHorizontalEdge() {
        checkTableNavigation(DocumentFormat.Csv, wide = false)
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h840dp-mdpi")
    fun wideTsvReachesLastCellAndHandsOffAtTheHorizontalEdge() {
        checkTableNavigation(DocumentFormat.Tsv, wide = true)
    }

    private fun checkTableNavigation(format: DocumentFormat, wide: Boolean) {
        val raw = numericTable(500, format)
        val table = parseStructured(format, raw)
        val position = ScrollState(0)
        lateinit var scope: CoroutineScope
        setThemedContent {
            scope = rememberCoroutineScope()
            HorizontalPager(rememberPagerState(pageCount = { 2 }), Modifier.fillMaxSize()) { page ->
                if (page == 0) {
                    StructuredPreview(
                        "numbers",
                        "numbers",
                        raw,
                        table,
                        position = position,
                        wide = wide,
                    )
                } else {
                    Text("Next document")
                }
            }
        }

        val grid = tag("artifact_csv_table_grid")
        scrollBy(grid, 20_000f)
        text("Header7").assertIsDisplayed()
        // Move 49 single-line rows. Row 50 is outside the initial view on both displays.
        val rowHeight =
            text("23").fetchSemanticsNode().positionInRoot.y -
                text("15").fetchSemanticsNode().positionInRoot.y
        updateAndSettle { scope.launch { position.scrollTo((49 * rowHeight).toInt()) } }
        text("407").assertIsDisplayed()
        text("3999").assertDoesNotExist()
        updateAndSettle { scope.launch { position.scrollTo(position.maxValue) } }
        text("3999").assertExists()
        // Measuring the remaining rows can extend the reading frame beyond its initial range.
        // The cell's nearest scrollable ancestor only scrolls the grid horizontally.
        updateAndSettle { scope.launch { position.scrollTo(position.maxValue) } }
        text("3999").assertIsDisplayed()
        assertEquals("tnum", text("3999").textLayout().layoutInput.style.fontFeatureSettings)
        grid.performTouchInput { swipeLeft() }
        text("Next document").assertIsDisplayed()
    }

    @Test
    fun largeCsvSortAndFilterReachRowsBeyondTheInitialScreen() {
        val raw = numericTable(500)
        val table = parseStructured(DocumentFormat.Csv, raw)
        lateinit var find: PreviewFindController
        setThemedContent {
            find = rememberPreviewFindController("numbers")
            StructuredPreview("csv", "numbers.csv", raw, table, find = find)
        }
        val header = tag("artifact_csv_header_0")
        val width = header.getUnclippedBoundsInRoot().width
        header.performClick()
        header.performClick()
        compose.waitUntilRowOrder("3992", "3984")
        header.performClick()
        compose.waitUntilRowOrder("8", "16")
        updateAndSettle {
            find.open()
            find.commitQuery("3992")
        }
        compose.awaitText("3992")
        assertTrue(text("3992").textLayout().layoutInput.text.spanStyles.isNotEmpty())
        assertEquals(width, header.getUnclippedBoundsInRoot().width)
        copyButton(UiR.string.conversation_table_copy).performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals(numericTable(500, DocumentFormat.Tsv), clipboard())
    }
}

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w320dp-h840dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactStructuredTextPreviewTest : ArtifactPreviewFixture() {

    @Test
    fun csvTableRendersScrollsKeepsCopyActionFixedAndCopiesTsv() {
        val raw =
            "ID,Owner,Status,Region,Notes\n" +
                "1,Ada,\"Ship\nsoon\",North,\"Update the release notes before publishing\"\n" +
                "2,Bob,Draft,South,Ready"
        val structured = parseStructured(DocumentFormat.Csv, raw)
        showPreview(title = "metrics.csv", text = raw, structured = structured)

        tag("artifact_csv_table").assertIsDisplayed()
        text("CSV").assertIsDisplayed()
        text("ID").assertIsDisplayed()
        text("Ada").assertIsDisplayed()

        val copy = copyButton(UiR.string.conversation_table_copy)
        val initialCopyBounds = copy.getUnclippedBoundsInRoot()
        val grid = tag("artifact_csv_table_grid")
        assertTrue(horizontalRange(grid).maxValue() > 0f)
        scrollBy(grid, 400f)
        compose.waitUntil(5_000) { horizontalRange(grid).value() > 0f }
        text("Ready").assertIsDisplayed()
        assertEquals(initialCopyBounds, copy.getUnclippedBoundsInRoot())

        copy.performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        val expected =
            "ID\tOwner\tStatus\tRegion\tNotes\n" +
                "1\tAda\tShip soon\tNorth\tUpdate the release notes before publishing\n" +
                "2\tBob\tDraft\tSouth\tReady"
        assertEquals(expected, clipboard())
    }

    @Test
    @Config(sdk = [32])
    fun csvAndJsonCopyReportFeedbackNoticesBeforeAndroid13() {
        val notices = mutableListOf<CopyFeedbackNotice>()
        val csvRaw = "k,v\na,1"
        val csvStructured = parseStructured(DocumentFormat.Csv, csvRaw)
        val jsonRaw = """{"ok":true}"""
        val jsonStructured = parseStructured(DocumentFormat.Json, jsonRaw)
        val codeRaw = "port = 8080"
        val codeStructured = parseStructured(DocumentFormat.Code("toml"), codeRaw)
        compose.setContent {
            OkouTheme(dark = false) {
                Column {
                    for ((raw, structured) in
                        listOf(
                            csvRaw to csvStructured,
                            jsonRaw to jsonStructured,
                            codeRaw to codeStructured,
                        )) ArtifactTextPreviewBody(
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
        copyButton(UiR.string.conversation_table_copy).performClick()
        compose.waitUntil(5_000) { notices.size == 1 }
        val copy =
            hasContentDescription(compose.activity.getString(UiR.string.conversation_code_copy))
        for ((index, tag) in listOf("artifact_json_preview", "artifact_code_preview").withIndex()) {
            compose.onNode(hasAnyAncestor(hasTestTag(tag)) and copy).performClick()
            compose.waitUntil(5_000) { notices.size == index + 2 }
        }
        val expected =
            listOf(
                CopyFeedbackNotice(UiR.string.conversation_table_copied),
                CopyFeedbackNotice(UiR.string.conversation_code_copied),
                CopyFeedbackNotice(UiR.string.conversation_code_copied),
            )
        assertEquals(expected, notices)
    }

    @Test
    fun jsonCardFormatsHighlightsOffThreadAndCopiesFormattedJson() {
        val raw = """{"status":"ok","delta":-1.5e-3,"active":true,"items":[1,2]}"""
        val structured =
            parseStructured(DocumentFormat.Json, raw) as ArtifactStructuredText.FormattedJson
        showPreview(title = "payload.json", text = raw, structured = structured)

        tag("artifact_json_preview").assertIsDisplayed()
        text("JSON").assertIsDisplayed()
        val sourceText = text("\"status\": \"ok\"", substring = true)
        sourceText.assertIsDisplayed()

        // Verify off-thread syntax highlighting populates distinct spans on the rendered text.
        waitForSyntaxHighlight(sourceText)

        compose.onNodeWithContentDescription("Wrap lines").performClick()
        assertTrue(sourceText.textLayout().layoutInput.softWrap)
        copyButton(UiR.string.conversation_code_copy).performClick()
        compose.waitUntil(5_000) { clipboard() == structured.formatted }
    }

    @Test
    fun malformedStructuredDocumentsFallBackToRawSelectableText() {
        val brokenJson = """{"unclosed": [1, 2,"""
        assertNull(parseArtifactStructuredText(DocumentFormat.Json, brokenJson))
        showPreview(title = "broken.json", text = brokenJson, structured = null)
        text(brokenJson).assertIsDisplayed()
        tag("artifact_json_preview").assertDoesNotExist()
        tag("artifact_csv_table").assertDoesNotExist()
    }

    @Test
    fun overflowingCsvAndJsonHandOffEdgeDragsAndContainMidDragsInsidePager() {
        val currentPage = showPager()
        // Page 1 (wide CSV): inward drags and mid-drag/fling hits at the edge stay on Page 1.
        val csvGrid = tag("artifact_csv_table_grid")
        assertTrue(horizontalRange(csvGrid).maxValue() > 0f)
        assertScrollWithinPage(csvGrid, 1, currentPage) { swipeLeft() }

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
        val jsonSource = tag("artifact_json_source")
        assertTrue(horizontalRange(jsonSource).maxValue() > 0f)
        assertScrollWithinPage(jsonSource, 2, currentPage) { swipeLeft() }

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
        val currentPage = showPager(rtl = true)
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
        assertScrollWithinPage(csvGrid, 1, currentPage) { swipeRight() }
        scrollBy(csvGrid, 20_000f)
        compose.waitForIdle()
        assertEquals(horizontalRange(csvGrid).maxValue(), horizontalRange(csvGrid).value(), 1f)
        csvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage() == 2 }

        // Page 2 (LTR-forced JSON inside RTL pager): swipeLeft scrolls inward, fresh swipeRight at
        // value == 0 hands off to Page 3 (next page in RTL).
        val jsonSource = descendant("artifact_json_source", "rtl_page_2")
        assertTrue(horizontalRange(jsonSource).maxValue() > 0f)
        assertScrollWithinPage(jsonSource, 2, currentPage) { swipeLeft() }
        scrollBy(jsonSource, -20_000f)
        compose.waitForIdle()
        assertEquals(0f, horizontalRange(jsonSource).value(), 1f)
        jsonSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage() == 3 }
    }

    @Test
    fun passiveStructuredPreviewHidesCopyActions() {
        val raw = "a,b\n1,2"
        showPreview("passive.csv", raw, parseStructured(DocumentFormat.Csv, raw), active = false)

        tag("artifact_csv_table").assertIsDisplayed()
        copyButton(UiR.string.conversation_table_copy).assertDoesNotExist()
        assertFalse(
            SemanticsActions.OnClick in tag("artifact_csv_header_0").fetchSemanticsNode().config,
        )
    }

    @Test
    fun csvTableSortsColumnsCyclesDirectionsPreservesWidthsAndCopiesFullTable() {
        val raw = "Owner,Score\nCara,10\nDan,\nAda,2\nBob,-5"
        val structured = parseStructured(DocumentFormat.Csv, raw)
        showPreview(title = "scores.csv", text = raw, structured = structured)

        val ownerHeader = tag("artifact_csv_header_0")
        val scoreHeader = tag("artifact_csv_header_1")
        val initialOwnerWidth = ownerHeader.getUnclippedBoundsInRoot().width
        val initialScoreWidth = scoreHeader.getUnclippedBoundsInRoot().width

        fun SemanticsNodeInteraction.sortAndCheck(@StringRes state: Int, vararg names: String) {
            performClick()
            compose.waitUntil(5_000) {
                val tops = names.map { text(it).getUnclippedBoundsInRoot().top }
                tops.zipWithNext().all { (a, b) -> a < b }
            }
            assert(hasStateDescription(compose.activity.getString(state)))
        }

        val ascending = R.string.artifact_table_sorted_ascending
        scoreHeader.sortAndCheck(ascending, "Bob", "Ada", "Cara", "Dan")
        ownerHeader.assert(
            hasStateDescription(compose.activity.getString(R.string.artifact_table_not_sorted)),
        )
        assertEquals(initialOwnerWidth, ownerHeader.getUnclippedBoundsInRoot().width)
        assertEquals(initialScoreWidth, scoreHeader.getUnclippedBoundsInRoot().width)
        scoreHeader.sortAndCheck(
            R.string.artifact_table_sorted_descending,
            "Cara",
            "Ada",
            "Bob",
            "Dan",
        )

        // Copy table while sorted still copies full table in original order.
        copyButton(UiR.string.conversation_table_copy).performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals("Owner\tScore\nCara\t10\nDan\t\nAda\t2\nBob\t-5", clipboard())

        scoreHeader.sortAndCheck(R.string.artifact_table_not_sorted, "Cara", "Dan", "Ada", "Bob")
        ownerHeader.sortAndCheck(ascending, "Ada", "Bob", "Cara", "Dan")
    }

    @Test
    fun csvTableAppliesTabularNumeralsToNumericCellsAndComposesFilterWithSort() {
        val raw = "Owner,Score,Team\nCara,10,Core\nAda,2,Core\nBob,30,Mobile"
        val structured = parseStructured(DocumentFormat.Csv, raw)
        lateinit var find: PreviewFindController
        setThemedContent {
            find = rememberPreviewFindController(pageKey = "csv-sort-find")
            Column(Modifier.fillMaxSize()) {
                PreviewFindToolbarHost(
                    find,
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

        assertEquals("tnum", text("10").textLayout().layoutInput.style.fontFeatureSettings)
        assertNull(text("Cara").textLayout().layoutInput.style.fontFeatureSettings)

        // Filter to "Core" (Cara=10, Ada=2), then sort ascending by Score -> Ada above Cara.
        compose.runOnIdle { find.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        tag("artifact_find_input").performTextInput("core")
        compose.waitUntilExactlyOneExists(hasText("2 / 3"), 5_000)
        text("Bob").assertDoesNotExist()

        tag("artifact_csv_header_1").performClick()
        compose.waitUntil(5_000) {
            text("Ada").getUnclippedBoundsInRoot().top < text("Cara").getUnclippedBoundsInRoot().top
        }

        // Closing Find preserves the active ascending sort across all 3 rows.
        compose
            .onNodeWithContentDescription(compose.activity.getString(R.string.artifact_find_close))
            .performClick()
        compose.waitUntilRowOrder("Ada", "Cara", "Bob")
    }

    @Test
    @Config(fontScale = 2f)
    fun csvTableSortableHeadersKeep48dpMinimumHeightAt320dp200PercentScale() {
        val raw = "ID,Monthly recurring revenue total\n1,200\n2,100"
        showPreview("large.csv", raw, parseStructured(DocumentFormat.Csv, raw), dark = true)
        compose.assertStableSortableHeaders("artifact_csv_header")
    }

    @Test
    @Config(fontScale = 2f)
    fun rtlDarkLargeFontScaleKeepsCsvRtlAndJsonSourceLtrWhileHeaderFollowsRtl() {
        val csvRaw = "رقم,اسم\n1,علي"
        val jsonRaw = """{"k":1}"""
        val csvStructured = parseStructured(DocumentFormat.Csv, csvRaw)
        val jsonStructured = parseStructured(DocumentFormat.Json, jsonRaw)
        val showJson = mutableStateOf(false)
        setThemedContent(dark = true, rtl = true) {
            if (showJson.value) StructuredPreview("rtl-json", "rtl.json", jsonRaw, jsonStructured)
            else StructuredPreview("rtl-csv", "rtl.csv", csvRaw, csvStructured)
        }
        val first = text("رقم").assertIsDisplayed().getUnclippedBoundsInRoot()
        val second = text("اسم").assertIsDisplayed().getUnclippedBoundsInRoot()
        val diagnostic = "Expected RTL column order: first=$first second=$second"
        assertTrue(diagnostic, first.left >= second.right)

        compose.runOnIdle { showJson.value = true }
        val label = text("JSON").assertIsDisplayed().getUnclippedBoundsInRoot()
        val copy =
            copyButton(UiR.string.conversation_code_copy)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue("Expected RTL header with label right of copy button", label.left >= copy.right)

        val sourceNode = text("\"k\": 1", substring = true).assertIsDisplayed()
        assertEquals(ResolvedTextDirection.Ltr, sourceNode.textLayout().getParagraphDirection(0))
    }

    @Test
    fun pagingKeepsCheckedWrapAndDiffJumpVisibleWithoutAcceptingInput() {
        val raw = "--- a/one\n+++ b/one\n@@ -1 +1 @@\n-before\n+after\n"
        val code = parseStructured(DocumentFormat.Code("diff"), raw)
        val settled = mutableStateOf(true)
        setThemedContent {
            CompositionLocalProvider(LocalPagerSettled provides settled.value) {
                StructuredPreview("patch", "sample.patch", raw, code)
            }
        }
        val wrap = compose.onNodeWithContentDescription("Wrap lines")
        val jump = compose.onNodeWithContentDescription("Jump to change")
        // Set up the checked state without a touch ripple in the reference image.
        wrap.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        wrap.assertIsOn()
        val wrapIcon = compose.onNodeWithContentDescription("Wrap lines", useUnmergedTree = true)
        val jumpAction =
            compose.onNodeWithContentDescription("Jump to change", useUnmergedTree = true)
        val wrapped = wrapIcon.captureToImage().asAndroidBitmap()
        val chooser = jumpAction.captureToImage().asAndroidBitmap()

        compose.runOnIdle { settled.value = false }
        wrap.assertDoesNotExist()
        jump.assertDoesNotExist()
        assertTrue(wrapped.sameAs(wrapIcon.captureToImage().asAndroidBitmap()))
        assertTrue(chooser.sameAs(jumpAction.captureToImage().asAndroidBitmap()))
        wrapIcon.performTouchInput { click() }
        jumpAction.performTouchInput { click() }
        compose.runOnIdle { settled.value = true }
        wrap.assertIsOn()
        jump.assertIsDisplayed().performClick()
        text("one · +1 −1").assertIsDisplayed()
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
        showPreview("sample.patch", raw, parseStructured(DocumentFormat.Code("diff"), raw))
        val previous = compose.onNodeWithContentDescription("Previous change")
        val next = compose.onNodeWithContentDescription("Next change")
        val chooser = compose.onNodeWithContentDescription("Jump to change")
        val text = text("@@ -8,4 +8,4 @@ end", substring = true)
        val top = text.getUnclippedBoundsInRoot().top
        previous.assertIsNotEnabled()
        chooser.assert(hasStateDescription("one · 1 / 2")).performClick()
        text("two · +1 −1").assertIsDisplayed()
        text("@@ -8,4 +8,4 @@ end").performClick()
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
    @Config(fontScale = 2f, qualifiers = "en-rUS-w320dp-h892dp-mdpi")
    fun wrapReflowsLongCodeAndPreservesSourceOnANarrowScreen() {
        val raw =
            "message Request {\r\n\tstring long_field_name = 1; // " +
                "word ".repeat(15) +
                "\r\n}\r\n"
        showPreview("request.proto", raw, parseStructured(DocumentFormat.Code("proto"), raw))
        val source = tag("artifact_code_source")
        val text = text("long_field_name", substring = true)
        val toggle = compose.onNodeWithContentDescription("Wrap lines").assertIsDisplayed()
        val copy = copyButton(UiR.string.conversation_code_copy).assertIsDisplayed()
        assertTrue(toggle.getUnclippedBoundsInRoot().right <= copy.getUnclippedBoundsInRoot().left)
        val original = text.textLayout()
        assertTrue(horizontalRange(source).maxValue() > 0f)
        toggle.performClick()
        val wrapped = text.textLayout()
        assertTrue(wrapped.lineCount > original.lineCount)
        assertEquals(original.layoutInput.text.text, wrapped.layoutInput.text.text)
        assertFalse(
            SemanticsProperties.HorizontalScrollAxisRange in source.fetchSemanticsNode().config,
        )
        copy.performClick()
        compose.waitUntil(5_000) { clipboard() == raw }
        toggle.performClick()
        assertEquals(original.lineCount, text.textLayout().lineCount)
        assertTrue(horizontalRange(source).maxValue() > 0f)
    }

    @Test
    fun codeCardUpdatesInPlaceWhenLanguageOrSourceChanges() {
        val yaml =
            parseStructured(DocumentFormat.Code("yaml"), "enabled: true\nport: 8080 # yaml")
                as ArtifactStructuredText.Code
        val python =
            parseStructured(DocumentFormat.Code("py"), "def run():\n    return \"ok\" # py")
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
        text("YAML").assertIsDisplayed()
        text("enabled: true", substring = true).assertIsDisplayed()

        compose.runOnIdle { activeStructured.value = python }
        text("Python").assertIsDisplayed()
        val updated = text("def run():", substring = true)
        updated.assertIsDisplayed()
        text("enabled: true", substring = true).assertDoesNotExist()
        waitForSyntaxHighlight(updated)
        val lightColors =
            updated.textLayout().layoutInput.text.spanStyles.map { it.item.color }.distinct()

        // Toggling light -> dark re-highlights with dark-mode palette colors.
        compose.runOnIdle { darkTheme.value = true }
        compose.waitUntil(5_000) {
            val currentColors =
                updated.textLayout().layoutInput.text.spanStyles.map { it.item.color }.distinct()
            currentColors.size >= 3 && currentColors != lightColors
        }

        // Switching language while keeping identical display text re-highlights for the new
        // grammar.
        val sameTextYaml =
            parseStructured(DocumentFormat.Code("yaml"), "enabled: true")
                as ArtifactStructuredText.Code
        val sameTextPython =
            parseStructured(DocumentFormat.Code("py"), "enabled: true")
                as ArtifactStructuredText.Code
        compose.runOnIdle { activeStructured.value = sameTextYaml }
        val sameNode = text("enabled: true").assertIsDisplayed()
        compose.waitUntil(5_000) {
            val annotated = sameNode.textLayout().layoutInput.text
            annotated.spanStyles.map { annotated.text.substring(it.start, it.end) } ==
                listOf("enabled", "true")
        }
        compose.runOnIdle { activeStructured.value = sameTextPython }
        text("Python").assertIsDisplayed()
        compose.waitUntil(5_000) { sameNode.textLayout().layoutInput.text.spanStyles.isEmpty() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun truncationNoticeAdaptsToExportPermissionTotalSizeAndCsvRowTruncation() {
        val previewLabel = Formatter.formatShortFileSize(compose.activity, MAX_TEXT_BYTES)
        val totalLabel = Formatter.formatShortFileSize(compose.activity, 4_200_000L)
        val byteLimit = ArtifactTextTruncation(MAX_TEXT_BYTES, 4_200_000L)
        val previewState =
            mutableStateOf(truncatedTextState("server.log", "INFO started", byteLimit))
        setThemedContent {
            ArtifactPreview(
                source = ViewerMediaSource.Artifact(previewState.value, model = null),
                position = rememberScrollState(),
                wide = false,
                chrome = ViewerPageChrome(),
            )
        }

        fun assertNotice(resId: Int, vararg args: Any) {
            text(compose.activity.getString(resId, *args)).assertIsDisplayed()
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
            truncatedTextState("restricted.log", "INFO restricted", byteLimit, previewOnly = true),
            R.string.artifact_text_truncated_of_total,
            previewLabel,
            totalLabel,
        )

        // 3. Total rounding to same label as previewBytes omits redundant "of 262 kB".
        updateNotice(
            truncatedTextState(
                "near-limit.log",
                "INFO near limit",
                ArtifactTextTruncation(MAX_TEXT_BYTES, MAX_TEXT_BYTES + 1L),
            ),
            R.string.artifact_text_truncated_exportable,
            previewLabel,
        )

        // 4. Row-truncated CSV without byte truncation displays row count notice above table.
        val csvRows = listOf(listOf("id", "value")) + (1..499).map { listOf("$it", "v$it") }
        val csvTable = ArtifactStructuredText.Table("CSV", csvRows, truncated = true)
        updateNotice(
            truncatedTextState(
                "rows.csv",
                "id,value",
                ArtifactTextTruncation(displayedRows = 500),
                structured = csvTable,
            ),
            R.string.artifact_table_truncated_exportable,
            "500",
        )
        tag("artifact_text_truncation_notice").assertIsDisplayed()
        tag("artifact_csv_table").assertIsDisplayed()

        // 5. Byte + row truncated CSV on preview-only shows row count + total without export hint.
        updateNotice(
            truncatedTextState(
                "huge.csv",
                "id,value",
                ArtifactTextTruncation(
                    previewBytes = MAX_TEXT_BYTES,
                    totalBytes = 4_200_000L,
                    displayedRows = 500,
                ),
                previewOnly = true,
                structured = csvTable,
            ),
            R.string.artifact_table_truncated_of_total,
            "500",
            totalLabel,
        )
        assertNotNull(tag("artifact_csv_table").fetchSemanticsNode())
    }

    private fun descendant(tag: String, ancestorTag: String) =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(ancestorTag)))

    private fun horizontalRange(node: SemanticsNodeInteraction) =
        node.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]

    private fun waitForSyntaxHighlight(node: SemanticsNodeInteraction) =
        compose.waitUntil(5_000) {
            node.textLayout().layoutInput.text.spanStyles.map { it.item.color }.distinct().size >= 3
        }

    private fun truncatedTextState(
        title: String,
        text: String,
        truncation: ArtifactTextTruncation,
        previewOnly: Boolean = false,
        structured: ArtifactStructuredText? = null,
    ): ArtifactPreviewState {
        val item = ArtifactItem("art-$title", title, ArtifactKind.File, null)
        val access =
            ArtifactAccess(
                "https://cdn.okou.io/$title".toHttpUrl(),
                type = "text/plain",
                name = title,
                save = if (previewOnly) null else ArtifactSave(item.id, title, "text/plain"),
                previewOnly = previewOnly,
            )
        return ArtifactPreviewState(
            item.id,
            item,
            access = access,
            content = ArtifactContent.Text(text, structured = structured, truncation = truncation),
        )
    }

    private fun showPager(rtl: Boolean = false): () -> Int {
        val narrow = "A,B\n1,2"
        val narrowTable = if (rtl) parseStructured(DocumentFormat.Csv, narrow) else null
        val csv = parseStructured(DocumentFormat.Csv, WIDE_CSV)
        val json = parseStructured(DocumentFormat.Json, WIDE_JSON)
        val suffix = if (rtl) "-rtl" else ""
        val tag = if (rtl) "rtl_test_pager" else "test_pager"
        var currentPage = 1
        setThemedContent(rtl = rtl) {
            val pager = rememberPagerState(initialPage = 1, pageCount = { if (rtl) 4 else 3 })
            currentPage = pager.currentPage
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().testTag(tag)) { page ->
                val modifier = if (rtl) Modifier.testTag("rtl_page_$page") else Modifier
                val active = pager.currentPage == page
                when (page) {
                    0 ->
                        if (rtl)
                            StructuredPreview(
                                "csv-narrow",
                                "narrow.csv",
                                narrow,
                                narrowTable,
                                modifier,
                                active,
                            )
                        else Text("Previous page")
                    1 ->
                        StructuredPreview(
                            "csv$suffix-wide",
                            "wide$suffix.csv",
                            WIDE_CSV,
                            csv,
                            modifier,
                            active,
                        )
                    2 ->
                        StructuredPreview(
                            "json$suffix-wide",
                            "wide$suffix.json",
                            WIDE_JSON,
                            json,
                            modifier,
                            active,
                        )
                    else -> Text("Last RTL page")
                }
            }
        }
        return { currentPage }
    }

    private fun assertScrollWithinPage(
        node: SemanticsNodeInteraction,
        page: Int,
        currentPage: () -> Int,
        swipe: TouchInjectionScope.() -> Unit,
    ) {
        node.performTouchInput(swipe)
        compose.waitForIdle()
        assertEquals(page, currentPage())
        assertTrue(horizontalRange(node).value() > 0f)
    }

    private fun showPreview(
        title: String,
        text: String,
        structured: ArtifactStructuredText?,
        active: Boolean = true,
        dark: Boolean = false,
    ) =
        setThemedContent(dark = dark) {
            StructuredPreview("doc-$title", title, text, structured, active = active)
        }

    private companion object {
        const val WIDE_CSV =
            "Col1,Col2,Col3,Col4,Col5,Col6\n" +
                "AlphaValue,BetaValue,GammaValue,DeltaValue,EpsilonValue,ZetaValue"
        val WIDE_JSON = """{"longKey":"${"very_long_segment_".repeat(12)}"}"""
    }
}

@Composable
internal fun StructuredPreview(
    id: String,
    title: String,
    text: String,
    structured: ArtifactStructuredText?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    find: PreviewFindController? = null,
    wide: Boolean = false,
    position: ScrollState = rememberScrollState(),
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
        position = position,
        wide = wide,
        chrome = ViewerPageChrome(onFeedback = null),
        modifier = modifier,
        active = active,
        find = find,
    )
}
