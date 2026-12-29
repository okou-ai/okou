package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.feature.artifacts.R
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.text.NumberFormat
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ArtifactPreviewFindBarTest : ArtifactPreviewFixture() {

    private fun renderFindPreview(
        pageKey: String,
        dark: Boolean = false,
        fontScale: Float? = null,
        rtl: Boolean = false,
        scrollable: Boolean = false,
        scrollState: ScrollState? = null,
        modifier: Modifier = Modifier,
        toolbar: @Composable (onFind: (() -> Unit)?) -> Unit = {},
        body: @Composable ColumnScope.(PreviewFindController) -> Unit,
    ): PreviewFindController {
        lateinit var controller: PreviewFindController
        compose.setContent {
            val baseDensity = LocalDensity.current
            val locals = buildList {
                if (fontScale != null)
                    add(LocalDensity provides Density(baseDensity.density, fontScale = fontScale))
                if (rtl) add(LocalLayoutDirection provides LayoutDirection.Rtl)
            }
            CompositionLocalProvider(*locals.toTypedArray()) {
                OkouTheme(dark = dark) {
                    controller = rememberPreviewFindController(pageKey = pageKey)
                    Column(Modifier.fillMaxSize().then(modifier)) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = true,
                            toolbar = toolbar,
                        )
                        val scroll = scrollState ?: if (scrollable) rememberScrollState() else null
                        if (scroll != null)
                            Column(Modifier.weight(1f).verticalScroll(scroll)) { body(controller) }
                        else body(controller)
                    }
                }
            }
        }
        return compose.runOnIdle { controller }
    }

    private fun renderTextFindPreview(
        pageKey: String,
        text: String = "",
        textProvider: () -> String = { text },
        dark: Boolean = false,
        fontScale: Float? = null,
        rtl: Boolean = false,
        scrollable: Boolean = false,
        scrollState: ScrollState? = null,
        structured: ArtifactStructuredText? = null,
        truncation: ArtifactTextTruncation? = null,
        canExport: Boolean = false,
        modifier: Modifier = Modifier,
        toolbar: @Composable (onFind: (() -> Unit)?) -> Unit = {},
    ): PreviewFindController =
        renderFindPreview(
            pageKey = pageKey,
            dark = dark,
            fontScale = fontScale,
            rtl = rtl,
            scrollable = scrollable,
            scrollState = scrollState,
            modifier = modifier,
            toolbar = toolbar,
        ) { controller ->
            ArtifactTextPreviewBody(
                text = textProvider(),
                markdown = null,
                interactiveActive = true,
                documentActions = null,
                structured = structured,
                truncation = truncation,
                canExport = canExport,
                active = true,
                find = controller,
            )
        }

    private fun findInput() = compose.tag("artifact_find_input")

    private fun findPrev() = compose.tag("artifact_find_prev")

    private fun findNext() = compose.tag("artifact_find_next")

    private fun kotlinCode(source: String) =
        ArtifactStructuredText.Code("kotlin", "Kotlin", source, source)

    @Composable
    private fun TestViewerToolbar(
        onFind: (() -> Unit)?,
        wide: Boolean = false,
        expanded: Boolean = false,
        onExpand: (() -> Unit)? = null,
        onBack: () -> Unit = {},
        saveEnabled: Boolean = false,
        title: String? = null,
    ) =
        ImageViewerToolbar(
            backLabel = UiR.string.okou_back,
            onBack = onBack,
            wide = wide,
            expanded = expanded,
            onExpand = onExpand,
            saveEnabled = saveEnabled,
            onSave = null,
            onShare = null,
            onSource = null,
            title = title,
            imageActions = false,
            onFind = onFind,
        )

    private fun openFindAndType(
        controller: PreviewFindController,
        query: String? = null,
        barTag: String = "artifact_find_input",
    ) {
        compose.runOnIdle { controller.open() }
        compose.awaitTag(barTag)
        if (query != null) findInput().performTextInput(query)
    }

    private fun assertFindControlTargets(closeLabel: String = "Close find") =
        listOf(compose.desc(closeLabel), findPrev(), findNext()).forEach {
            it.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        }

    private fun assertFindCountFits() {
        val layout = compose.tag("artifact_find_count").textLayout()
        assertFalse(layout.isLineEllipsized(0) || layout.didOverflowHeight)
    }

    private fun assertPreservesSpans(
        expected: List<AnnotatedString.Range<SpanStyle>>,
        actual: List<AnnotatedString.Range<SpanStyle>>,
        message: String? = null,
    ) {
        val preserved = expected.all { span ->
            actual.any {
                it.start == span.start && it.end == span.end && it.item.color == span.item.color
            }
        }
        if (message != null) assertTrue(message, preserved) else assertTrue(preserved)
    }

    private fun assertSingleActiveHighlight(
        node: SemanticsNodeInteraction,
        colors: OkouColors,
        expectedText: String,
    ) {
        val annotated = node.textLayout().layoutInput.text
        val activeSpan =
            annotated.spanStyles.single {
                it.item.background == colors.primaryAction &&
                    it.item.color == colors.onPrimaryAction
            }
        assertEquals(expectedText, annotated.text.substring(activeSpan.start, activeSpan.end))
    }

    @Test
    fun replaceToolbarSwapsInPlaceAndBackPrecedenceClosesFindBeforeFullscreenAndExit() {
        var expanded by mutableStateOf(true)
        var exitCount = 0
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "code-1")
                val mode = PreviewFindMode.NavigateMatches
                BindPreviewFindMode(controller, enabled = true, mode = mode)
                ImageViewerSurface(
                    wide = true,
                    expanded = expanded,
                    setExpanded = { expanded = it },
                    toolbar = { fullWindow, toggle ->
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = true,
                            expanded = fullWindow,
                            wideDetailInset = true,
                        ) { onFind ->
                            TestViewerToolbar(
                                onFind = onFind,
                                wide = true,
                                expanded = fullWindow,
                                onExpand = toggle,
                                onBack = { exitCount += 1 },
                                saveEnabled = true,
                                title = "Artifacts",
                            )
                        }
                    },
                ) { modifier ->
                    ArtifactTextPreviewBody(
                        text = "alpha beta alpha",
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        modifier = modifier,
                        active = true,
                        find = controller,
                    )
                }
            }
        }
        compose.tag("artifact_image_toolbar").assertIsDisplayed()
        compose.desc("More actions").performClick()
        compose.awaitText("Find")
        compose.text("Find").performClick()
        compose.awaitTag("artifact_find_bar")
        compose.tag("artifact_image_toolbar").assertDoesNotExist()
        assertAllTrue(expanded, controller.isOpen)
        // First Back closes Find, leaving wide fullscreen expanded.
        compose.pressBack()
        compose.awaitTag("artifact_image_toolbar")
        assertFalse(controller.isOpen)
        assertTrue(expanded)
        assertEquals(0, exitCount)
        // Second Back exits wide fullscreen.
        compose.pressBack()
        compose.waitUntil(5_000) { !expanded }
        assertEquals(0, exitCount)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun twoRowReflowAt320dp200PercentPreserves48dpTargets() {
        val controller =
            renderTextFindPreview("narrow-1", "match one match two", dark = true, fontScale = 2f)
        openFindAndType(controller, query = "match", barTag = "artifact_find_bar_two_row")
        compose.awaitText("1 / 2")
        assertFindControlTargets()
    }

    @Test
    fun csvFindCombinesSortingWithFilteringAndCopiesTheWholeTable() {
        // The filter hides the score that sets the column width.
        val raw = "Owner,Score,Team\nCara,10,Core\nAda,2,Core\nBob,123456789012345678,Mobile"
        val table = parseStructured(ArtifactDocumentFormat.Csv, raw)
        val controller =
            renderTextFindPreview(
                pageKey = "csv-1",
                text = raw,
                scrollable = true,
                structured = table,
                truncation = ArtifactTextTruncation(displayedRows = 3, totalBytes = 4_096),
                canExport = true,
            )
        val header = tag("artifact_csv_header_1")
        val width = header.getUnclippedBoundsInRoot().width
        assertEquals("tnum", text("10").textLayout().layoutInput.style.fontFeatureSettings)
        assertNull(text("Cara").textLayout().layoutInput.style.fontFeatureSettings)
        openFindAndType(controller, query = "core")
        compose.awaitText("2 / 3")
        tag("artifact_text_truncation_notice").assertIsDisplayed()
        header.performClick()
        compose.waitUntilRowOrder("Ada", "Cara")
        text("Bob").assertDoesNotExist()
        assertEquals(width, header.getUnclippedBoundsInRoot().width)
        copyButton(UiR.string.conversation_table_copy).performClick()
        compose.waitUntil(5_000) { clipboard() == raw.replace(',', '\t') }
        findInput().performTextReplacement("nope")
        compose.awaitTag("artifact_csv_empty_filter")
        compose.text("Owner").assertIsDisplayed()
        compose.text("No matching rows").assertIsDisplayed()
        compose.desc(compose.str(R.string.artifact_find_close)).performClick()
        compose.waitUntilRowOrder("Ada", "Cara", "Bob")
        header.performClick()
        compose.waitUntilRowOrder("Bob", "Cara", "Ada")
        header.assert(hasStateDescription(compose.str(R.string.artifact_table_sorted_descending)))
        val owner = tag("artifact_csv_header_0")
        owner.performClick()
        compose.waitUntilRowOrder("Ada", "Bob", "Cara")
        owner.assert(hasStateDescription(compose.str(R.string.artifact_table_sorted_ascending)))
        header.assert(hasStateDescription(compose.str(R.string.artifact_table_not_sorted)))
    }

    @Test
    fun rtlLayoutRendersFindBarWithoutOverlap() {
        val controller = renderTextFindPreview(pageKey = "rtl-1", text = "hello world", rtl = true)
        openFindAndType(controller, barTag = "artifact_find_bar")
        val closeBounds = compose.desc("Close find").getUnclippedBoundsInRoot()
        val inputBounds = findInput().getUnclippedBoundsInRoot()
        assertTrue(closeBounds.left >= inputBounds.right - 1.dp)
    }

    @Test
    fun escapeClosesFindWithoutLeakingKeyDownOrKeyUpToParent() {
        var parentObservedEscape = false
        val controller =
            renderTextFindPreview(
                pageKey = "keys-1",
                text = "alpha one alpha two",
                modifier =
                    Modifier.onKeyEvent { event ->
                        if (event.key == Key.Escape) {
                            parentObservedEscape = true
                            true
                        } else false
                    },
            )
        openFindAndType(controller, query = "alpha")
        compose.awaitText("1 / 2")
        findInput().performKeyInput { pressKey(Key.Escape) }
        compose.waitUntil(5_000) { !controller.isOpen }
        assertFalse(parentObservedEscape)
    }

    @Test
    fun codePreviewScrollsToOffscreenActiveMatch() {
        val scrollState = ScrollState(0)
        val lines = buildString {
            repeat(120) { index ->
                when (index) {
                    0 -> appendLine("// ${"prefix ".repeat(450)}needleFirst")
                    115 -> appendLine("val needleBottom = 2")
                    else -> appendLine("val fillerLine$index = $index")
                }
            }
        }
        val controller =
            renderTextFindPreview(
                pageKey = "code-scroll",
                text = lines,
                scrollState = scrollState,
                structured = kotlinCode(lines),
            )
        openFindAndType(controller, query = "needleFirst")
        compose.awaitText("1 / 1")
        compose.desc("Wrap lines").performClick()
        // The same first-line match now lies below the viewport, without navigating again.
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > 0 } }
        val firstPosition = compose.runOnIdle { scrollState.value }
        findInput().performTextReplacement("needleBottom")
        compose.awaitText("1 / 1")
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > firstPosition } }
    }

    @Test
    fun codeFindRevealsDistantMatchesAndUpdatesBothHighlightsWhenThePaletteChanges() {
        val source = "// hit " + "word ".repeat(40) + "hit"
        val code = kotlinCode(source)
        var palette by mutableStateOf(OkouColorPalette.DEFAULT)
        val controller =
            renderFindPreview(pageKey = "wide-code") { find ->
                OkouTheme(dark = false, palette = palette) {
                    ArtifactStructuredTextPreview(code, onCopyFeedback = null, find = find)
                }
            }
        val text = compose.text(source)
        val starts = listOf(source.indexOf("hit"), source.lastIndexOf("hit"))
        fun expectVisibleHit(index: Int) {
            val colors = okouColors(dark = false, palette = palette)
            val active =
                SpanStyle(background = colors.primaryAction, color = colors.primaryActionLabel)
            val passive =
                SpanStyle(
                    background = colors.scheme.secondaryContainer,
                    color = colors.scheme.onSecondaryContainer,
                )
            val expected = starts.mapIndexed { i, start ->
                AnnotatedString.Range(if (i == index) active else passive, start, start + 3)
            }
            compose.waitUntil(5_000) {
                val layout = text.textLayout()
                val node = text.fetchSemanticsNode()
                val center = node.positionInRoot + layout.getBoundingBox(starts[index]).center
                node.boundsInRoot.contains(center) &&
                    layout.layoutInput.text.spanStyles.takeLast(2) == expected
            }
        }

        openFindAndType(controller, query = "hit")
        compose.awaitText("1 / 2")
        expectVisibleHit(0)
        findNext().performClick()
        compose.awaitText("2 / 2")
        expectVisibleHit(1)
        compose.runOnIdle { palette = OkouColorPalette.BERRY_BLUSH }
        expectVisibleHit(1)
        findPrev().performClick()
        compose.awaitText("1 / 2")
        expectVisibleHit(0)
    }

    @Test
    fun imeSearchAppliesPendingEditImmediatelyThenNavigatesTheNewMatches() {
        val controller =
            renderTextFindPreview(pageKey = "ime-pending", text = "alpha alpha beta beta beta")
        openFindAndType(controller, query = "alpha")
        compose.awaitText("1 / 2")
        val input = findInput()
        // The delayed search would eventually show the same results even if Search did nothing.
        compose.mainClock.autoAdvance = false
        try {
            input.performTextReplacement("beta")
            assertEquals("alpha", controller.debouncedQuery)
            input.performImeAction()
            assertEquals("beta", controller.debouncedQuery)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.awaitText("1 / 3")
        input.performImeAction()
        compose.awaitText("2 / 3")
    }

    @Test
    fun codeFindPreservesSyntaxWhenChangingAndClosingTheSearch() {
        val headerLine = "fun keepSyntax(): Int = 42"
        val source = "$headerLine\nval hit = \"alpha\"\nprintln(hit)"
        val okou = okouColors(dark = false)
        val controller =
            renderTextFindPreview(
                pageKey = "code-shared-find",
                text = source,
                scrollable = true,
                structured = kotlinCode(source),
                canExport = true,
            )
        val codeNode = compose.text(headerLine, substring = true)
        compose.waitUntil(5_000) {
            codeNode
                .textLayout()
                .layoutInput
                .text
                .spanStyles
                .map { it.item.color }
                .distinct()
                .size >= 3
        }
        val syntaxSpansOnHeader =
            codeNode.textLayout().layoutInput.text.spanStyles.filter {
                it.end <= headerLine.length && it.item.color != Color.Unspecified
            }
        assertTrue(syntaxSpansOnHeader.isNotEmpty())
        openFindAndType(controller, query = "hit")
        compose.awaitText("1 / 2")
        assertSingleActiveHighlight(codeNode, okou, "hit")
        val highlighted = codeNode.textLayout().layoutInput.text.spanStyles
        val message = "Expected syntax spans to remain alongside Find highlights"
        assertPreservesSpans(syntaxSpansOnHeader, highlighted, message)
        findInput().performTextReplacement("keepSyntax")
        compose.awaitText("1 / 1")
        assertSingleActiveHighlight(codeNode, okou, "keepSyntax")
        compose.runOnIdle { controller.close() }
        compose.waitUntil(5_000) {
            codeNode.textLayout().layoutInput.text.spanStyles.none {
                it.item.background == okou.primaryAction ||
                    it.item.background == okou.scheme.secondaryContainer
            }
        }
        assertPreservesSpans(syntaxSpansOnHeader, codeNode.textLayout().layoutInput.text.spanStyles)
    }

    @Test
    fun plainTextFindScrollsOffscreenNavigatesCappedMatchesAndHandlesQueryUpdates() {
        val scrollState = ScrollState(0)
        var docText by
            mutableStateOf(
                "topNeedle\n" +
                    (0 until 1_010).joinToString("\n") { "line $it bulk" } +
                    "\nbottomNeedle",
            )
        val controller =
            renderTextFindPreview(
                pageKey = "plain-shared-find",
                textProvider = { docText },
                scrollState = scrollState,
            )
        openFindAndType(controller, query = "bulk", barTag = "artifact_find_bar_two_row")
        compose.awaitText("1 / 1,000+")
        findPrev().performClick()
        compose.awaitText("1,000 / 1,000+")
        assertFindCountFits()
        assertFindControlTargets()
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > 0 } }
        val bottomScroll = compose.runOnIdle { scrollState.value }
        // Rapid query replacement cancels the intermediate query and scrolls back to topNeedle.
        findInput().performTextReplacement("bottomNeedle")
        findInput().performTextReplacement("topNeedle")
        compose.awaitText("1 / 1")
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value < bottomScroll } }
        val contentNode = compose.tag("artifact_plain_text_source")
        assertSingleActiveHighlight(contentNode, okouColors(dark = false), "topNeedle")
        // Updating plain text in place re-runs Find cleanly without stale ranges.
        compose.runOnIdle { docText = "fresh topNeedle and second topNeedle" }
        compose.awaitText("1 / 2")
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h892dp-mdpi")
    fun singleRowReservesFullCappedCounterKeepingMinimumPillWidthWithoutOverflow() {
        val controller =
            renderTextFindPreview(pageKey = "single-row-cap", text = "needle ".repeat(1_010))
        openFindAndType(controller, barTag = "artifact_find_bar_single_row")
        findPrev().assertIsNotEnabled()
        findNext().assertIsNotEnabled()
        findInput().performTextInput("needle")
        compose.awaitText("1 / 1,000+")
        findPrev().performClick()
        compose.awaitText("1,000 / 1,000+")
        compose.tag("artifact_find_bar_single_row").assertIsDisplayed()
        val inputWidth = findInput().getUnclippedBoundsInRoot().width
        assertTrue("Expected search pill >= 136dp, got $inputWidth", inputWidth >= 136.dp)
        assertFindCountFits()
        findNext().performClick()
        compose.awaitText("1 / 1,000+")
    }

    @Test
    @Config(qualifiers = "fr-rFR-w412dp-h892dp-mdpi")
    fun localizedLongSearchingAndCappedCounterReflowToTwoRowsWith48dpTargets() {
        val controller =
            renderFindPreview(pageKey = "fr-searching") { find ->
                BindPreviewFindMode(find, enabled = true, mode = PreviewFindMode.NavigateMatches)
            }
        openFindAndType(controller, query = "test", barTag = "artifact_find_bar_two_row")
        findInput().performImeAction()
        compose.runOnIdle { controller.updateStatus(PreviewFindStatus.Searching) }
        compose.awaitText(compose.str(R.string.artifact_find_searching))
        assertFindCountFits()
        val maxFormatted =
            NumberFormat.getIntegerInstance(Locale.FRANCE).format(MAX_PREVIEW_TEXT_MATCHES)
        val cappedMax = compose.str(R.string.artifact_find_count_capped, maxFormatted, maxFormatted)
        compose.runOnIdle {
            val matches =
                PreviewFindStatus.Matches(
                    activeIndex = MAX_PREVIEW_TEXT_MATCHES - 1,
                    count = MAX_PREVIEW_TEXT_MATCHES,
                    hasMore = true,
                )
            controller.updateStatus(matches)
        }
        compose.awaitText(cappedMax)
        assertFindCountFits()
        assertFindControlTargets(compose.str(R.string.artifact_find_close))
    }
}
