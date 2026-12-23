package ai.okou.android.artifacts

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.feature.artifacts.R
import ai.okou.android.resolvePalette
import android.content.ClipboardManager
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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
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
                        if (scrollable) {
                            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                                body(controller)
                            }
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
        text: String,
        dark: Boolean = false,
        fontScale: Float? = null,
        rtl: Boolean = false,
        scrollable: Boolean = false,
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
            modifier = modifier,
            toolbar = toolbar,
        ) { controller ->
            ArtifactTextPreviewBody(
                text = text,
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

    private fun awaitTag(tag: String) = compose.waitUntilExactlyOneExists(hasTestTag(tag), 5_000)

    private fun awaitText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun textLayoutOf(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        return layouts.single()
    }

    private fun openFindAndType(
        controller: PreviewFindController,
        query: String? = null,
        barTag: String = "artifact_find_input",
    ) {
        compose.runOnIdle { controller.open() }
        awaitTag(barTag)
        if (query != null) compose.onNodeWithTag("artifact_find_input").performTextInput(query)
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
                            ImageViewerToolbar(
                                backLabel = UiR.string.okou_back,
                                onBack = { exitCount += 1 },
                                wide = true,
                                expanded = fullWindow,
                                onExpand = toggle,
                                saveEnabled = true,
                                onSave = null,
                                onShare = null,
                                onSource = null,
                                title = "Artifacts",
                                imageActions = false,
                                onFind = onFind,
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

        compose.onNodeWithTag("artifact_image_toolbar").assertIsDisplayed()
        compose.onNodeWithContentDescription("More actions").performClick()
        awaitText("Find")
        compose.onNodeWithText("Find").performClick()

        awaitTag("artifact_find_bar")
        compose.onNodeWithTag("artifact_image_toolbar").assertDoesNotExist()
        assertTrue(expanded)
        assertTrue(controller.isOpen)

        // First Back closes Find, leaving wide fullscreen expanded.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitTag("artifact_image_toolbar")
        assertFalse(controller.isOpen)
        assertTrue(expanded)
        assertEquals(0, exitCount)

        // Second Back exits wide fullscreen.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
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
                toolbar = { onFind ->
                    ImageViewerToolbar(
                        backLabel = UiR.string.okou_back,
                        onBack = {},
                        wide = false,
                        expanded = false,
                        onExpand = null,
                        saveEnabled = false,
                        onSave = null,
                        onShare = null,
                        onSource = null,
                        imageActions = false,
                        onFind = onFind,
                    )
                },
            )

        openFindAndType(controller, barTag = "artifact_find_bar_single_row")
        compose.onNodeWithTag("artifact_find_prev").assertIsNotEnabled()
        compose.onNodeWithTag("artifact_find_next").assertIsNotEnabled()

        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        awaitText("1 / 3")
        compose.onNodeWithTag("artifact_find_prev").assertIsEnabled()
        compose.onNodeWithTag("artifact_find_next").assertIsEnabled()

        compose.onNodeWithTag("artifact_find_next").performClick()
        awaitText("2 / 3")
        compose.onNodeWithTag("artifact_find_prev").performClick()
        awaitText("1 / 3")
        compose.onNodeWithTag("artifact_find_prev").performClick()
        awaitText("3 / 3")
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
        awaitText("1 / 2")

        listOf(
                compose.onNodeWithContentDescription("Close find"),
                compose.onNodeWithTag("artifact_find_prev"),
                compose.onNodeWithTag("artifact_find_next"),
            )
            .forEach { it.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp) }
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
        compose.onNodeWithTag("artifact_find_prev").assertDoesNotExist()
        compose.onNodeWithTag("artifact_find_next").assertDoesNotExist()

        compose.onNodeWithTag("artifact_find_input").performTextInput("auth")
        awaitText("1 / 2")
        compose.onNodeWithTag("artifact_zip_entry_0").assertDoesNotExist()
        compose.onNodeWithTag("artifact_zip_entry_1").assertIsDisplayed().performClick()
        assertEquals(listOf(1), opened)

        // Empty filter state
        compose.onNodeWithTag("artifact_find_input").performTextInput("zzz")
        awaitTag("artifact_zip_empty_filter")
        compose.onNodeWithText("No matching files").assertIsDisplayed()

        // Clear restores all entries immediately and keeps input focus
        compose.onNodeWithContentDescription("Clear search").performClick()
        awaitTag("artifact_zip_entry_0")
        compose.onNodeWithTag("artifact_zip_entry_1").assertIsDisplayed()
        compose.onNodeWithTag("artifact_find_input").assertIsFocused()
    }

    @Test
    fun csvFilterKeepsHeaderStableWidthsFullTableCopyTruncationAndEmptyState() {
        val raw = "ID,Owner,Notes\n1,Ada,Long descriptive note that sets column width\n2,Bob,Short"
        val table =
            checkNotNull(
                prepareArtifactDocumentText(ArtifactDocumentFormat.Csv, raw, byteTruncated = false)
                    .structured as? ArtifactStructuredText.Table,
            )
        val truncation = ArtifactTextTruncation(displayedRows = 2, totalBytes = 4_096)
        val controller =
            renderTextFindPreview(
                pageKey = "csv-1",
                text = raw,
                scrollable = true,
                structured = table,
                truncation = truncation,
                canExport = true,
            )

        val initialWidth =
            compose.onNodeWithTag("artifact_csv_table_grid").getUnclippedBoundsInRoot().width
        openFindAndType(controller, barTag = "artifact_find_bar")
        compose.onNodeWithTag("artifact_find_prev").assertDoesNotExist()

        compose.onNodeWithTag("artifact_find_input").performTextInput("bob")
        awaitText("1 / 2")
        compose.onNodeWithText("Owner").assertIsDisplayed()
        compose.onNodeWithText("Bob").assertIsDisplayed()
        compose.onNodeWithText("Ada").assertDoesNotExist()
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
        assertEquals(
            initialWidth,
            compose.onNodeWithTag("artifact_csv_table_grid").getUnclippedBoundsInRoot().width,
        )

        // Copy table still copies full previewed table while filtered.
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(UiR.string.conversation_table_copy),
            )
            .performClick()
        val clipboard =
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        compose.waitUntil(5_000) { clipboard.primaryClip != null }
        val copied = checkNotNull(clipboard.primaryClip).getItemAt(0).text.toString()
        assertTrue(copied.contains("Ada"))
        assertTrue(copied.contains("Bob"))

        // Empty filter state beneath header
        compose.onNodeWithTag("artifact_find_input").performTextInput("nope")
        awaitTag("artifact_csv_empty_filter")
        compose.onNodeWithText("Owner").assertIsDisplayed()
        compose.onNodeWithText("No matching rows").assertIsDisplayed()
    }

    @Test
    fun codeAndJsonPreviewShowCappedMatchCountAndPreserveTruncationNotice() {
        val repeated = "val hit = 1\n".repeat(1_010)
        val structured =
            ArtifactStructuredText.Code(
                language = "kotlin",
                label = "Kotlin",
                displayText = repeated,
                copyText = repeated,
            )
        val controller =
            renderTextFindPreview(
                pageKey = "code-cap",
                text = repeated,
                scrollable = true,
                structured = structured,
                truncation = ArtifactTextTruncation(previewBytes = 1024, totalBytes = 8192),
                canExport = true,
            )

        openFindAndType(controller, query = "hit")
        awaitText("1 / 1,000+")
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
    }

    @Test
    fun rtlLayoutRendersFindBarWithoutOverlap() {
        val controller = renderTextFindPreview(pageKey = "rtl-1", text = "hello world", rtl = true)

        openFindAndType(controller, barTag = "artifact_find_bar")
        val closeBounds =
            compose.onNodeWithContentDescription("Close find").getUnclippedBoundsInRoot()
        val inputBounds = compose.onNodeWithTag("artifact_find_input").getUnclippedBoundsInRoot()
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
        compose.onNodeWithTag("artifact_find_input").performImeAction()
        awaitText("1 / 2")

        compose.onNodeWithTag("artifact_find_input").performKeyInput { pressKey(Key.Escape) }
        compose.waitUntil(5_000) { !controller.isOpen }
        assertFalse(parentObservedEscape)
    }

    @Test
    fun codePreviewScrollsToOffscreenActiveMatch() {
        lateinit var scrollState: ScrollState
        val lines = buildString {
            repeat(120) { index ->
                when (index) {
                    0 -> appendLine("// ${"prefix ".repeat(450)}needleFirst")
                    115 -> appendLine("val needleBottom = 2")
                    else -> appendLine("val fillerLine$index = $index")
                }
            }
        }
        val structured =
            ArtifactStructuredText.Code(
                language = "kotlin",
                label = "Kotlin",
                displayText = lines,
                copyText = lines,
            )
        val controller =
            renderFindPreview(pageKey = "code-scroll") { find ->
                scrollState = rememberScrollState()
                Column(Modifier.weight(1f).verticalScroll(scrollState)) {
                    ArtifactTextPreviewBody(
                        text = lines,
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        structured = structured,
                        active = true,
                        find = find,
                    )
                }
            }

        openFindAndType(controller, query = "needleFirst")
        awaitText("1 / 1")
        compose.onNodeWithContentDescription("Wrap lines").performClick()
        // The same first-line match now lies below the viewport, without navigating again.
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > 0 } }
        val firstPosition = compose.runOnIdle { scrollState.value }
        compose.onNodeWithTag("artifact_find_input").performTextReplacement("needleBottom")
        awaitText("1 / 1")
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > firstPosition } }
    }

    @Test
    fun imeSearchWithPendingEditSearchesNewQueryInsteadOfNavigatingStaleMatches() {
        val controller =
            renderTextFindPreview(pageKey = "ime-pending", text = "alpha one alpha two beta")

        openFindAndType(controller, query = "alpha")
        awaitText("1 / 2")

        compose.onNodeWithTag("artifact_find_input").performTextReplacement("beta")
        compose.onNodeWithTag("artifact_find_input").performImeAction()
        awaitText("1 / 1")
        assertEquals("beta", controller.debouncedQuery)
        assertEquals(0, controller.activeMatchIndex)
    }

    @Test
    fun codeFindPreservesSyntaxSpansActiveNavigationAndCappedWrap() {
        val headerLine = "fun keepSyntax(): Int = 42"
        val source = "$headerLine\n" + "val hit = \"alpha\"\n".repeat(1_010)
        val structured =
            ArtifactStructuredText.Code(
                language = "kotlin",
                label = "Kotlin",
                displayText = source,
                copyText = source,
            )
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val okou = okouColors(dark = false)
        val controller =
            renderTextFindPreview(
                pageKey = "code-shared-find",
                text = source,
                scrollable = true,
                structured = structured,
            )

        val codeNode = compose.onNodeWithText(headerLine, substring = true)
        compose.waitUntil(5_000) {
            textLayoutOf(codeNode)
                .layoutInput
                .text
                .spanStyles
                .map { it.item.color }
                .distinct()
                .size >= 3
        }
        val syntaxSpansOnHeader =
            textLayoutOf(codeNode).layoutInput.text.spanStyles.filter {
                it.end <= headerLine.length && it.item.color != Color.Unspecified
            }
        assertTrue(syntaxSpansOnHeader.isNotEmpty())

        openFindAndType(controller, query = "hit")
        awaitText("1 / 1,000+")

        val highlighted = textLayoutOf(codeNode).layoutInput.text.spanStyles
        assertTrue(
            "Expected syntax spans to remain alongside Find highlights",
            syntaxSpansOnHeader.all { expected ->
                highlighted.any {
                    it.start == expected.start &&
                        it.end == expected.end &&
                        it.item.color == expected.item.color
                }
            },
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

        compose.onNodeWithTag("artifact_find_prev").performClick()
        awaitText("1,000 / 1,000+")
        compose.onNodeWithTag("artifact_find_next").performClick()
        awaitText("1 / 1,000+")

        compose.onNodeWithTag("artifact_find_input").performTextReplacement("keepSyntax")
        awaitText("1 / 1")
        val retargeted = textLayoutOf(codeNode).layoutInput.text
        val activeSpan =
            retargeted.spanStyles.single {
                it.item.background == okou.primaryAction && it.item.color == okou.onPrimaryAction
            }
        assertEquals("keepSyntax", retargeted.text.substring(activeSpan.start, activeSpan.end))

        compose.runOnIdle { controller.close() }
        compose.waitUntil(5_000) {
            textLayoutOf(codeNode).layoutInput.text.spanStyles.none {
                it.item.background == okou.primaryAction ||
                    it.item.background == colors.secondaryContainer
            }
        }
        val afterClose = textLayoutOf(codeNode).layoutInput.text.spanStyles
        assertTrue(
            syntaxSpansOnHeader.all { expected ->
                afterClose.any {
                    it.start == expected.start &&
                        it.end == expected.end &&
                        it.item.color == expected.item.color
                }
            },
        )
    }

    @Test
    fun plainTextFindScrollsOffscreenNavigatesCappedMatchesAndHandlesQueryUpdates() {
        lateinit var scrollState: ScrollState
        var docText by
            mutableStateOf(
                "topNeedle\n" +
                    (0 until 1_010).joinToString("\n") { "line $it bulk" } +
                    "\nbottomNeedle",
            )
        val okou = okouColors(dark = false)
        val controller =
            renderFindPreview(pageKey = "plain-shared-find") { find ->
                scrollState = rememberScrollState()
                Column(Modifier.weight(1f).verticalScroll(scrollState)) {
                    ArtifactTextPreviewBody(
                        text = docText,
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        active = true,
                        find = find,
                    )
                }
            }

        openFindAndType(controller, query = "bulk")
        awaitText("1 / 1,000+")
        compose.onNodeWithTag("artifact_find_prev").performClick()
        awaitText("1,000 / 1,000+")
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > 0 } }
        val bottomScroll = compose.runOnIdle { scrollState.value }

        // Rapid query replacement cancels the intermediate query and scrolls back to topNeedle.
        compose.onNodeWithTag("artifact_find_input").performTextReplacement("bottomNeedle")
        compose.onNodeWithTag("artifact_find_input").performTextReplacement("topNeedle")
        awaitText("1 / 1")
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value < bottomScroll } }
        val plainNode = compose.onNodeWithTag("artifact_plain_text_source")
        val textAfterReplace = textLayoutOf(plainNode).layoutInput.text
        val activeSpan =
            textAfterReplace.spanStyles.single {
                it.item.background == okou.primaryAction && it.item.color == okou.onPrimaryAction
            }
        assertEquals(
            "topNeedle",
            textAfterReplace.text.substring(activeSpan.start, activeSpan.end),
        )

        // Updating plain text in place re-runs Find cleanly without stale ranges.
        compose.runOnIdle { docText = "fresh topNeedle and second topNeedle" }
        awaitText("1 / 2")
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h892dp-mdpi")
    fun singleRowReservesFullCappedCounterKeepingMinimumPillWidthWithoutOverflow() {
        val repeated = "needle ".repeat(1_010)
        val controller = renderTextFindPreview(pageKey = "single-row-cap", text = repeated)

        openFindAndType(controller, query = "needle", barTag = "artifact_find_bar_single_row")
        awaitText("1 / 1,000+")
        compose.onNodeWithTag("artifact_find_prev").performClick()
        awaitText("1,000 / 1,000+")

        compose.onNodeWithTag("artifact_find_bar_single_row").assertIsDisplayed()
        val inputWidth =
            compose.onNodeWithTag("artifact_find_input").getUnclippedBoundsInRoot().width
        assertTrue("Expected search pill >= 136dp, got $inputWidth", inputWidth >= 136.dp)
        val countLayout = textLayoutOf(compose.onNodeWithTag("artifact_find_count"))
        assertFalse(countLayout.isLineEllipsized(0) || countLayout.didOverflowHeight)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
    fun narrow412dpReflowsProactivelyForFullCappedCounterBeforeTyping() {
        val repeated = "needle ".repeat(1_010)
        val controller = renderTextFindPreview(pageKey = "narrow-412-cap", text = repeated)

        // At 412dp, "99 / 999" and "Searching…" would fit single-row, but reserving
        // "1,000 / 1,000+" leaves less than 136dp for the pill and reflows proactively.
        openFindAndType(controller, barTag = "artifact_find_bar_two_row")
        compose.onNodeWithTag("artifact_find_input").performTextInput("needle")
        awaitText("1 / 1,000+")
        compose.onNodeWithTag("artifact_find_prev").performClick()
        awaitText("1,000 / 1,000+")

        val countLayout = textLayoutOf(compose.onNodeWithTag("artifact_find_count"))
        assertFalse(countLayout.isLineEllipsized(0) || countLayout.didOverflowHeight)
        listOf(
                compose.onNodeWithContentDescription("Close find"),
                compose.onNodeWithTag("artifact_find_prev"),
                compose.onNodeWithTag("artifact_find_next"),
            )
            .forEach { it.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp) }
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
        compose.onNodeWithTag("artifact_find_input").performImeAction()
        compose.runOnIdle { controller.updateStatus(PreviewFindStatus.Searching) }
        val searchingLabel = compose.activity.getString(R.string.artifact_find_searching)
        awaitText(searchingLabel)
        val searchingLayout = textLayoutOf(compose.onNodeWithTag("artifact_find_count"))
        assertFalse(searchingLayout.isLineEllipsized(0) || searchingLayout.didOverflowHeight)

        val numberFormat = NumberFormat.getIntegerInstance(Locale.FRANCE)
        val maxFormatted = numberFormat.format(MAX_PREVIEW_TEXT_MATCHES)
        val cappedMax =
            compose.activity.getString(
                R.string.artifact_find_count_capped,
                maxFormatted,
                maxFormatted,
            )
        compose.runOnIdle {
            controller.updateStatus(
                PreviewFindStatus.Matches(
                    activeIndex = MAX_PREVIEW_TEXT_MATCHES - 1,
                    count = MAX_PREVIEW_TEXT_MATCHES,
                    hasMore = true,
                ),
            )
        }
        awaitText(cappedMax)
        val cappedLayout = textLayoutOf(compose.onNodeWithTag("artifact_find_count"))
        assertFalse(cappedLayout.isLineEllipsized(0) || cappedLayout.didOverflowHeight)

        val closeLabel = compose.activity.getString(R.string.artifact_find_close)
        listOf(
                compose.onNodeWithContentDescription(closeLabel),
                compose.onNodeWithTag("artifact_find_prev"),
                compose.onNodeWithTag("artifact_find_next"),
            )
            .forEach { it.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp) }
    }
}
