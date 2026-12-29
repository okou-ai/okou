package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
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

    private fun openFindAndType(
        controller: PreviewFindController,
        query: String? = null,
        barTag: String = "artifact_find_input",
    ) {
        compose.runOnIdle { controller.open() }
        compose.awaitTag(barTag)
        if (query != null) findInput().performTextInput(query)
    }

    private fun assertFindCountFits() {
        val layout = compose.tag("artifact_find_count").textLayout()
        assertFalse(layout.isLineEllipsized(0) || layout.didOverflowHeight)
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
}
