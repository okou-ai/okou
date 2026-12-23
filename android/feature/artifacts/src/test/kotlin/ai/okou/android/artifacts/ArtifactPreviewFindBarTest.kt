package ai.okou.android.artifacts

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouColors
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.feature.artifacts.R
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import java.text.NumberFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    application = ArtifactsTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtifactPreviewFindBarTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
                if (fontScale != null) {
                    add(LocalDensity provides Density(baseDensity.density, fontScale = fontScale))
                }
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
                        if (scroll != null) {
                            Column(Modifier.weight(1f).verticalScroll(scroll)) { body(controller) }
                        } else {
                            body(controller)
                        }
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
        ArtifactStructuredText.Code(
            language = "kotlin",
            label = "Kotlin",
            displayText = source,
            copyText = source,
        )

    @Composable
    private fun TestViewerToolbar(
        onFind: (() -> Unit)?,
        wide: Boolean = false,
        expanded: Boolean = false,
        onExpand: (() -> Unit)? = null,
        onBack: () -> Unit = {},
        saveEnabled: Boolean = false,
        title: String? = null,
    ) {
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
    }

    private fun openFindAndType(
        controller: PreviewFindController,
        query: String? = null,
        barTag: String = "artifact_find_input",
    ) {
        compose.runOnIdle { controller.open() }
        compose.awaitTag(barTag)
        if (query != null) findInput().performTextInput(query)
    }

    private fun assertFindControlTargets(closeLabel: String = "Close find") {
        listOf(compose.desc(closeLabel), findPrev(), findNext()).forEach {
            it.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        }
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

    private fun zipEntry(index: Int, path: String, size: Long, mime: String): ZipArchiveEntry {
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        return ZipArchiveEntry(
            index,
            path,
            path,
            dir,
            name,
            size,
            size,
            false,
            0,
            ZipEntryKind.Document,
            mime,
        )
    }

    @Test
    fun replaceToolbarSwapsInPlaceAndBackPrecedenceClosesFindBeforeFullscreenAndExit() {
        var expanded by mutableStateOf(true)
        var exitCount = 0
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "code-1")
                BindPreviewFindMode(
                    controller,
                    enabled = true,
                    mode = PreviewFindMode.NavigateMatches,
                )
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
        assertTrue(expanded)
        assertTrue(controller.isOpen)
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
    @Config(qualifiers = "en-rUS-w480dp-h892dp-mdpi")
    fun singleRowAt480dp100PercentAndPrevNextNavigationControls() {
        val controller =
            renderTextFindPreview(
                pageKey = "plain-1",
                text = "alpha one alpha two alpha",
                toolbar = { onFind -> TestViewerToolbar(onFind = onFind) },
            )
        openFindAndType(controller, barTag = "artifact_find_bar_single_row")
        findPrev().assertIsNotEnabled()
        findNext().assertIsNotEnabled()
        findInput().performTextInput("alpha")
        compose.awaitText("1 / 3")
        findPrev().assertIsEnabled()
        findNext().assertIsEnabled()
        findNext().performClick()
        compose.awaitText("2 / 3")
        findPrev().performClick()
        compose.awaitText("1 / 3")
        findPrev().performClick()
        compose.awaitText("3 / 3")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun twoRowReflowAt320dp200PercentPreserves48dpTargets() {
        val controller =
            renderTextFindPreview(
                pageKey = "narrow-1",
                text = "match one match two",
                dark = true,
                fontScale = 2f,
            )
        openFindAndType(controller, query = "match", barTag = "artifact_find_bar_two_row")
        compose.awaitText("1 / 2")
        assertFindControlTargets()
    }

    @Test
    fun filterModeOmitsPrevNextButtonsAndClearResetsImmediately() {
        val entries =
            listOf(
                zipEntry(0, "README.md", 10, "text/markdown"),
                zipEntry(1, "src/Auth.kt", 20, "text/plain"),
            )
        val index =
            ZipArchiveIndex(
                entries = entries,
                groups =
                    listOf(
                        ZipDirectoryGroup("", listOf(entries[0])),
                        ZipDirectoryGroup("src", listOf(entries[1])),
                    ),
                totalUncompressedBytes = 30,
                encryptedCount = 0,
                charsetName = "UTF-8",
            )
        val opened = mutableListOf<Int>()
        val controller =
            renderFindPreview(pageKey = "zip-1") { find ->
                ArtifactZipArchiveBody(
                    index = index,
                    active = true,
                    onOpenEntry = { opened.add(it) },
                    find = find,
                )
            }
        openFindAndType(controller, barTag = "artifact_find_bar")
        findPrev().assertDoesNotExist()
        findNext().assertDoesNotExist()
        findInput().performTextInput("auth")
        compose.awaitText("1 / 2")
        compose.tag("artifact_zip_entry_0").assertDoesNotExist()
        compose.tag("artifact_zip_entry_1").assertIsDisplayed().performClick()
        assertEquals(listOf(1), opened)
        // Empty filter state
        findInput().performTextInput("zzz")
        compose.awaitTag("artifact_zip_empty_filter")
        compose.text("No matching files").assertIsDisplayed()
        // Clear restores all entries immediately and keeps input focus
        compose.desc("Clear search").performClick()
        compose.awaitTag("artifact_zip_entry_0")
        compose.tag("artifact_zip_entry_1").assertIsDisplayed()
        findInput().assertIsFocused()
    }

    @Test
    fun csvFilterKeepsHeaderStableWidthsFullTableCopyTruncationAndEmptyState() {
        val raw = "ID,Owner,Notes\n1,Ada,Long descriptive note that sets column width\n2,Bob,Short"
        val table =
            checkNotNull(
                prepareArtifactDocumentText(ArtifactDocumentFormat.Csv, raw, byteTruncated = false)
                    .structured as? ArtifactStructuredText.Table,
            )
        val controller =
            renderTextFindPreview(
                pageKey = "csv-1",
                text = raw,
                scrollable = true,
                structured = table,
                truncation = ArtifactTextTruncation(displayedRows = 2, totalBytes = 4_096),
                canExport = true,
            )
        val grid = compose.tag("artifact_csv_table_grid")
        val initialWidth = grid.getUnclippedBoundsInRoot().width
        openFindAndType(controller, barTag = "artifact_find_bar")
        findPrev().assertDoesNotExist()
        findInput().performTextInput("bob")
        compose.awaitText("1 / 2")
        compose.text("Owner").assertIsDisplayed()
        compose.text("Bob").assertIsDisplayed()
        compose.text("Ada").assertDoesNotExist()
        compose.tag("artifact_text_truncation_notice").assertIsDisplayed()
        assertEquals(initialWidth, grid.getUnclippedBoundsInRoot().width)
        // Copy table still copies full previewed table while filtered.
        compose.desc(compose.str(UiR.string.conversation_table_copy)).performClick()
        compose.waitUntil(5_000) { compose.clipboardText() != null }
        val copied = checkNotNull(compose.clipboardText())
        assertTrue(copied.contains("Ada"))
        assertTrue(copied.contains("Bob"))
        // Empty filter state beneath header
        findInput().performTextInput("nope")
        compose.awaitTag("artifact_csv_empty_filter")
        compose.text("Owner").assertIsDisplayed()
        compose.text("No matching rows").assertIsDisplayed()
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
    fun escapeConsumesKeyDownAndKeyUpWithoutLeakingToParentAndImeSearchFlushesQuery() {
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
        findInput().performImeAction()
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
    fun imeSearchWithPendingEditSearchesNewQueryInsteadOfNavigatingStaleMatches() {
        val controller =
            renderTextFindPreview(pageKey = "ime-pending", text = "alpha one alpha two beta")
        openFindAndType(controller, query = "alpha")
        compose.awaitText("1 / 2")
        findInput().performTextReplacement("beta")
        findInput().performImeAction()
        compose.awaitText("1 / 1")
        assertEquals("beta", controller.debouncedQuery)
        assertEquals(0, controller.activeMatchIndex)
    }

    @Test
    fun codeFindPreservesSyntaxSpansActiveNavigationAndCappedWrap() {
        val headerLine = "fun keepSyntax(): Int = 42"
        val source = "$headerLine\n" + "val hit = \"alpha\"\n".repeat(1_010)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val okou = okouColors(dark = false)
        val controller =
            renderTextFindPreview(
                pageKey = "code-shared-find",
                text = source,
                scrollable = true,
                structured = kotlinCode(source),
                truncation = ArtifactTextTruncation(previewBytes = 1024, totalBytes = 8192),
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
        compose.awaitText("1 / 1,000+")
        compose.tag("artifact_text_truncation_notice").assertIsDisplayed()
        val highlighted = codeNode.textLayout().layoutInput.text.spanStyles
        assertPreservesSpans(
            syntaxSpansOnHeader,
            highlighted,
            "Expected syntax spans to remain alongside Find highlights",
        )
        assertTrue(
            highlighted.any {
                it.item.background == okou.primaryAction && it.item.color == okou.onPrimaryAction
            },
        )
        assertTrue(
            highlighted.any {
                it.item.background == colors.secondaryContainer &&
                    it.item.color == colors.onSecondaryContainer
            },
        )
        findPrev().performClick()
        compose.awaitText("1,000 / 1,000+")
        findNext().performClick()
        compose.awaitText("1 / 1,000+")
        findInput().performTextReplacement("keepSyntax")
        compose.awaitText("1 / 1")
        assertSingleActiveHighlight(codeNode, okou, "keepSyntax")
        compose.runOnIdle { controller.close() }
        compose.waitUntil(5_000) {
            codeNode.textLayout().layoutInput.text.spanStyles.none {
                it.item.background == okou.primaryAction ||
                    it.item.background == colors.secondaryContainer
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
        openFindAndType(controller, query = "bulk")
        compose.awaitText("1 / 1,000+")
        findPrev().performClick()
        compose.awaitText("1,000 / 1,000+")
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > 0 } }
        val bottomScroll = compose.runOnIdle { scrollState.value }
        // Rapid query replacement cancels the intermediate query and scrolls back to topNeedle.
        findInput().performTextReplacement("bottomNeedle")
        findInput().performTextReplacement("topNeedle")
        compose.awaitText("1 / 1")
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value < bottomScroll } }
        assertSingleActiveHighlight(
            compose.tag("artifact_plain_text_source"),
            okouColors(dark = false),
            "topNeedle",
        )
        // Updating plain text in place re-runs Find cleanly without stale ranges.
        compose.runOnIdle { docText = "fresh topNeedle and second topNeedle" }
        compose.awaitText("1 / 2")
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h892dp-mdpi")
    fun singleRowReservesFullCappedCounterKeepingMinimumPillWidthWithoutOverflow() {
        val controller =
            renderTextFindPreview(pageKey = "single-row-cap", text = "needle ".repeat(1_010))
        openFindAndType(controller, query = "needle", barTag = "artifact_find_bar_single_row")
        compose.awaitText("1 / 1,000+")
        findPrev().performClick()
        compose.awaitText("1,000 / 1,000+")
        compose.tag("artifact_find_bar_single_row").assertIsDisplayed()
        val inputWidth = findInput().getUnclippedBoundsInRoot().width
        assertTrue("Expected search pill >= 136dp, got $inputWidth", inputWidth >= 136.dp)
        assertFindCountFits()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
    fun narrow412dpReflowsProactivelyForFullCappedCounterBeforeTyping() {
        val controller =
            renderTextFindPreview(pageKey = "narrow-412-cap", text = "needle ".repeat(1_010))
        // At 412dp, "99 / 999" and "Searching…" would fit single-row, but reserving
        // "1,000 / 1,000+" leaves less than 136dp for the pill and reflows proactively.
        openFindAndType(controller, barTag = "artifact_find_bar_two_row")
        findInput().performTextInput("needle")
        compose.awaitText("1 / 1,000+")
        findPrev().performClick()
        compose.awaitText("1,000 / 1,000+")
        assertFindCountFits()
        assertFindControlTargets()
    }

    @Test
    @Config(qualifiers = "fr-rFR-w412dp-h892dp-mdpi")
    fun localizedLongSearchingAndCappedCounterReflowToTwoRowsWith48dpTargets() {
        val controller =
            renderFindPreview(pageKey = "fr-searching") { find ->
                BindPreviewFindMode(
                    find = find,
                    enabled = true,
                    mode = PreviewFindMode.NavigateMatches,
                )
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
            controller.updateStatus(
                PreviewFindStatus.Matches(
                    activeIndex = MAX_PREVIEW_TEXT_MATCHES - 1,
                    count = MAX_PREVIEW_TEXT_MATCHES,
                    hasMore = true,
                ),
            )
        }
        compose.awaitText(cappedMax)
        assertFindCountFits()
        assertFindControlTargets(compose.str(R.string.artifact_find_close))
    }
}
