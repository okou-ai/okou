package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import ai.okou.android.core.ui.R as UiR
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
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
                                scopeTitle = "Artifacts",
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
        compose.waitUntilExactlyOneExists(hasText("Find"), 5_000)
        compose.onNodeWithText("Find").performClick()

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)
        compose.onNodeWithTag("artifact_image_toolbar").assertDoesNotExist()
        assertTrue(expanded)
        assertTrue(controller.isOpen)

        // First Back closes Find, leaving wide fullscreen expanded.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 5_000)
        assertFalse(controller.isOpen)
        assertTrue(expanded)
        assertEquals(0, exitCount)

        // Second Back exits wide fullscreen.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(5_000) { !expanded }
        assertEquals(0, exitCount)
    }

    @Test
    fun singleRowAt412dp100PercentAndPrevNextNavigationControls() {
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "plain-1")
                Column(Modifier.fillMaxSize()) {
                    PreviewFindToolbarHost(
                        find = controller,
                        wide = false,
                        expanded = false,
                        wideDetailInset = true,
                    ) { onFind ->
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
                    }
                    ArtifactTextPreviewBody(
                        text = "alpha one alpha two alpha",
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        active = true,
                        find = controller,
                    )
                }
            }
        }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar_single_row"), 5_000)
        compose.onNodeWithTag("artifact_find_prev").assertIsNotEnabled()
        compose.onNodeWithTag("artifact_find_next").assertIsNotEnabled()

        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)
        compose.onNodeWithTag("artifact_find_prev").assertIsEnabled()
        compose.onNodeWithTag("artifact_find_next").assertIsEnabled()

        compose.onNodeWithTag("artifact_find_next").performClick()
        compose.waitUntilExactlyOneExists(hasText("2 / 3"), 5_000)
        compose.onNodeWithTag("artifact_find_prev").performClick()
        compose.waitUntilExactlyOneExists(hasText("1 / 3"), 5_000)
        compose.onNodeWithTag("artifact_find_prev").performClick()
        compose.waitUntilExactlyOneExists(hasText("3 / 3"), 5_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun twoRowReflowAt320dp200PercentPreserves48dpTargets() {
        lateinit var controller: PreviewFindController
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
            ) {
                OkouTheme(dark = true) {
                    controller = rememberPreviewFindController(pageKey = "narrow-1")
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = true,
                        ) {}
                        ArtifactTextPreviewBody(
                            text = "match one match two",
                            markdown = null,
                            interactiveActive = true,
                            documentActions = null,
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar_two_row"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("match")
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)

        compose
            .onNodeWithContentDescription("Close find")
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)
        compose
            .onNodeWithTag("artifact_find_prev")
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)
        compose
            .onNodeWithTag("artifact_find_next")
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)
    }

    @Test
    fun filterModeOmitsPrevNextButtonsAndClearResetsImmediately() {
        lateinit var controller: PreviewFindController
        val entries =
            listOf(
                ZipArchiveEntry(
                    0,
                    "README.md",
                    "README.md",
                    "",
                    "README.md",
                    10,
                    10,
                    false,
                    0,
                    ZipEntryKind.Document,
                    "text/markdown",
                ),
                ZipArchiveEntry(
                    1,
                    "src/Auth.kt",
                    "src/Auth.kt",
                    "src",
                    "Auth.kt",
                    20,
                    20,
                    false,
                    0,
                    ZipEntryKind.Document,
                    "text/plain",
                ),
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
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "zip-1")
                Column(Modifier.fillMaxSize()) {
                    PreviewFindToolbarHost(
                        find = controller,
                        wide = false,
                        expanded = false,
                        wideDetailInset = true,
                    ) {}
                    ArtifactZipArchiveBody(
                        index = index,
                        active = true,
                        onOpenEntry = { opened.add(it) },
                        find = controller,
                    )
                }
            }
        }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)
        compose.onNodeWithTag("artifact_find_prev").assertDoesNotExist()
        compose.onNodeWithTag("artifact_find_next").assertDoesNotExist()

        compose.onNodeWithTag("artifact_find_input").performTextInput("auth")
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)
        compose.onNodeWithTag("artifact_zip_entry_0").assertDoesNotExist()
        compose.onNodeWithTag("artifact_zip_entry_1").assertIsDisplayed().performClick()
        assertEquals(listOf(1), opened)

        // Empty filter state
        compose.onNodeWithTag("artifact_find_input").performTextInput("zzz")
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_empty_filter"), 5_000)
        compose.onNodeWithText("No matching files").assertIsDisplayed()

        // Clear restores all entries immediately and keeps input focus
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_entry_0"), 5_000)
        compose.onNodeWithTag("artifact_zip_entry_1").assertIsDisplayed()
        compose.onNodeWithTag("artifact_find_input").assertIsFocused()
    }

    @Test
    fun csvFilterKeepsHeaderStableWidthsFullTableCopyTruncationAndEmptyState() {
        lateinit var controller: PreviewFindController
        val raw = "ID,Owner,Notes\n1,Ada,Long descriptive note that sets column width\n2,Bob,Short"
        val table =
            checkNotNull(
                prepareArtifactDocumentText(ArtifactDocumentFormat.Csv, raw, byteTruncated = false)
                    .structured as? ArtifactStructuredText.Table,
            )
        val truncation = ArtifactTextTruncation(displayedRows = 2, totalBytes = 4_096)
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "csv-1")
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    PreviewFindToolbarHost(
                        find = controller,
                        wide = false,
                        expanded = false,
                        wideDetailInset = true,
                    ) {}
                    ArtifactTextPreviewBody(
                        text = raw,
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        structured = table,
                        truncation = truncation,
                        canExport = true,
                        active = true,
                        find = controller,
                    )
                }
            }
        }

        val initialWidth =
            compose.onNodeWithTag("artifact_csv_table_grid").getUnclippedBoundsInRoot().width
        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)
        compose.onNodeWithTag("artifact_find_prev").assertDoesNotExist()

        compose.onNodeWithTag("artifact_find_input").performTextInput("bob")
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)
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
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_csv_empty_filter"), 5_000)
        compose.onNodeWithText("Owner").assertIsDisplayed()
        compose.onNodeWithText("No matching rows").assertIsDisplayed()
    }

    @Test
    fun codeAndJsonPreviewShowCappedMatchCountAndPreserveTruncationNotice() {
        lateinit var controller: PreviewFindController
        val repeated = "val hit = 1\n".repeat(1_010)
        val structured =
            ArtifactStructuredText.Code(
                language = "kotlin",
                label = "Kotlin",
                displayText = repeated,
                copyText = repeated,
            )
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "code-cap")
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    PreviewFindToolbarHost(
                        find = controller,
                        wide = false,
                        expanded = false,
                        wideDetailInset = true,
                    ) {}
                    ArtifactTextPreviewBody(
                        text = repeated,
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        structured = structured,
                        truncation = ArtifactTextTruncation(previewBytes = 1024, totalBytes = 8192),
                        canExport = true,
                        active = true,
                        find = controller,
                    )
                }
            }
        }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("hit")
        compose.waitUntilExactlyOneExists(hasText("1 / 1,000+"), 5_000)
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
    }

    @Test
    fun rtlLayoutRendersFindBarWithoutOverlap() {
        lateinit var controller: PreviewFindController
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme(dark = false) {
                    controller = rememberPreviewFindController(pageKey = "rtl-1")
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = true,
                        ) {}
                        ArtifactTextPreviewBody(
                            text = "hello world",
                            markdown = null,
                            interactiveActive = true,
                            documentActions = null,
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_bar"), 5_000)
        val closeBounds =
            compose.onNodeWithContentDescription("Close find").getUnclippedBoundsInRoot()
        val inputBounds = compose.onNodeWithTag("artifact_find_input").getUnclippedBoundsInRoot()
        assertTrue(closeBounds.left >= inputBounds.right - 1.dp)
    }

    @Test
    fun escapeConsumesKeyDownAndKeyUpWithoutLeakingToParentAndImeSearchFlushesQuery() {
        var parentObservedEscape = false
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "keys-1")
                Box(
                    Modifier.fillMaxSize().onKeyEvent { event ->
                        if (event.key == Key.Escape) {
                            parentObservedEscape = true
                            true
                        } else false
                    },
                ) {
                    Column(Modifier.fillMaxSize()) {
                        PreviewFindToolbarHost(
                            find = controller,
                            wide = false,
                            expanded = false,
                            wideDetailInset = true,
                        ) {}
                        ArtifactTextPreviewBody(
                            text = "alpha one alpha two",
                            markdown = null,
                            interactiveActive = true,
                            documentActions = null,
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        compose.onNodeWithTag("artifact_find_input").performImeAction()
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)

        compose.onNodeWithTag("artifact_find_input").performKeyInput { pressKey(Key.Escape) }
        compose.waitUntil(5_000) { !controller.isOpen }
        assertFalse(parentObservedEscape)
    }

    @Test
    fun codePreviewScrollsToOffscreenActiveMatch() {
        lateinit var controller: PreviewFindController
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
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "code-scroll")
                scrollState = rememberScrollState()
                Column(Modifier.fillMaxSize()) {
                    PreviewFindToolbarHost(
                        find = controller,
                        wide = false,
                        expanded = false,
                        wideDetailInset = true,
                    ) {}
                    Column(Modifier.weight(1f).verticalScroll(scrollState)) {
                        ArtifactTextPreviewBody(
                            text = lines,
                            markdown = null,
                            interactiveActive = true,
                            documentActions = null,
                            structured = structured,
                            active = true,
                            find = controller,
                        )
                    }
                }
            }
        }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("needleFirst")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        compose.onNodeWithContentDescription("Wrap lines").performClick()
        // The same first-line match now lies below the viewport, without navigating again.
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > 0 } }
        val firstPosition = compose.runOnIdle { scrollState.value }
        compose.onNodeWithTag("artifact_find_input").performTextReplacement("needleBottom")
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        compose.waitUntil(5_000) { compose.runOnIdle { scrollState.value > firstPosition } }
    }

    @Test
    fun imeSearchWithPendingEditSearchesNewQueryInsteadOfNavigatingStaleMatches() {
        lateinit var controller: PreviewFindController
        compose.setContent {
            OkouTheme(dark = false) {
                controller = rememberPreviewFindController(pageKey = "ime-pending")
                Column(Modifier.fillMaxSize()) {
                    PreviewFindToolbarHost(
                        find = controller,
                        wide = false,
                        expanded = false,
                        wideDetailInset = true,
                    ) {}
                    ArtifactTextPreviewBody(
                        text = "alpha one alpha two beta",
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        active = true,
                        find = controller,
                    )
                }
            }
        }

        compose.runOnIdle { controller.open() }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_find_input"), 5_000)
        compose.onNodeWithTag("artifact_find_input").performTextInput("alpha")
        compose.waitUntilExactlyOneExists(hasText("1 / 2"), 5_000)

        compose.onNodeWithTag("artifact_find_input").performTextReplacement("beta")
        compose.onNodeWithTag("artifact_find_input").performImeAction()
        compose.waitUntilExactlyOneExists(hasText("1 / 1"), 5_000)
        assertEquals("beta", controller.debouncedQuery)
        assertEquals(0, controller.activeMatchIndex)
    }
}
