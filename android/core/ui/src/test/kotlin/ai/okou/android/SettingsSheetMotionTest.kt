package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSheetMotionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun phoneBottomSheetShrinkAndGrowKeepHeadingAnchoredToSheetTop() {
        val detail = mutableStateOf(false)
        setTwoPageSheet(detail = detail, tag = "animated-sheet") { entryDetail ->
            Box(Modifier.fillMaxWidth().height(if (entryDetail) 80.dp else 260.dp))
        }

        val sheet = compose.onNodeWithTag("animated-sheet")
        val optionsHeading = compose.onNodeWithText("Options")
        val workflowHeading = compose.onNodeWithText("Workflow")
        val tallBounds = sheet.getUnclippedBoundsInRoot()
        val tallHeight = tallBounds.bottom - tallBounds.top
        val restingBottom = tallBounds.bottom
        val headingOffset = optionsHeading.getUnclippedBoundsInRoot().top - tallBounds.top

        withManualClock {
            // Frame 1 recomposes SettingsSheet and launches SeekableTransitionState.animateTo;
            // Frame 2 is the first rendered frame where Workflow enters and size animation starts.
            val (shrinkHeights, shortBounds) =
                sampleSheetTransition(
                    sheet = sheet,
                    entering = workflowHeading,
                    departing = optionsHeading,
                    headingOffset = headingOffset,
                    anchorLabel = "Phone sheet bottom must remain anchored while shrinking",
                    headingLabel = "Heading must stay anchored to sheet top while shrinking",
                    expectedAnchor = restingBottom,
                    actualAnchor = { it.bottom },
                ) {
                    detail.value = true
                }
            val shortHeight = shortBounds.bottom - shortBounds.top
            assertTrue(
                "Expected sheet to shrink: $tallHeight -> $shortHeight",
                shortHeight < tallHeight,
            )
            assertTrue(
                "Expected intermediate shrinking height between $shortHeight and $tallHeight, saw $shrinkHeights",
                shrinkHeights.any { it < tallHeight - 2.dp && it > shortHeight + 2.dp },
            )
            assertDpClose(
                "Settled sheet bottom must stay anchored",
                restingBottom,
                shortBounds.bottom,
                1.dp,
            )

            val (growHeights, regrownBounds) =
                sampleSheetTransition(
                    sheet = sheet,
                    entering = optionsHeading,
                    departing = workflowHeading,
                    headingOffset = headingOffset,
                    anchorLabel = "Phone sheet bottom must remain anchored while growing",
                    headingLabel = "Heading must stay anchored to sheet top while growing",
                    expectedAnchor = restingBottom,
                    actualAnchor = { it.bottom },
                ) {
                    detail.value = false
                }
            assertTrue(
                "Expected intermediate growing height between $shortHeight and $tallHeight, saw $growHeights",
                growHeights.any { it > shortHeight + 2.dp && it < tallHeight - 2.dp },
            )
            assertDpClose(
                "Regrown height must match original",
                tallHeight,
                regrownBounds.bottom - regrownBounds.top,
                1.dp,
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredDialogShrinkAndGrowKeepHeadingTopAlignedWhileCardStaysCentered() {
        val detail = mutableStateOf(false)
        setTwoPageSheet(detail = detail, tag = "centered-sheet") { entryDetail ->
            Box(Modifier.fillMaxWidth().height(if (entryDetail) 80.dp else 260.dp))
        }

        val sheet = compose.onNodeWithTag("centered-sheet")
        val optionsHeading = compose.onNodeWithText("Options")
        val workflowHeading = compose.onNodeWithText("Workflow")
        val density = compose.density
        fun windowCenterY(): Dp =
            with(density) {
                val rect = sheet.fetchSemanticsNode().boundsInWindow
                ((rect.top + rect.bottom) / 2f).toDp()
            }
        val tallBounds = sheet.getUnclippedBoundsInRoot()
        val tallHeight = tallBounds.bottom - tallBounds.top
        val restingCenterY = windowCenterY()
        val headingOffset = optionsHeading.getUnclippedBoundsInRoot().top - tallBounds.top

        withManualClock {
            val (shrinkHeights, shortBounds) =
                sampleSheetTransition(
                    sheet = sheet,
                    entering = workflowHeading,
                    departing = optionsHeading,
                    headingOffset = headingOffset,
                    anchorLabel = "Dialog card must stay vertically centered while shrinking",
                    headingLabel = "Dialog heading must stay top-aligned while shrinking",
                    expectedAnchor = restingCenterY,
                    actualAnchor = { windowCenterY() },
                ) {
                    detail.value = true
                }
            val shortHeight = shortBounds.bottom - shortBounds.top
            assertTrue(
                "Expected dialog to shrink: $tallHeight -> $shortHeight",
                shortHeight < tallHeight,
            )
            assertTrue(
                "Expected intermediate shrinking height, saw $shrinkHeights",
                shrinkHeights.any { it < tallHeight - 2.dp && it > shortHeight + 2.dp },
            )

            val (growHeights, _) =
                sampleSheetTransition(
                    sheet = sheet,
                    entering = optionsHeading,
                    departing = workflowHeading,
                    headingOffset = headingOffset,
                    anchorLabel = "Dialog card must stay vertically centered while growing",
                    headingLabel = "Dialog heading must stay top-aligned while growing",
                    expectedAnchor = restingCenterY,
                    actualAnchor = { windowCenterY() },
                ) {
                    detail.value = false
                }
            assertTrue(
                "Expected intermediate growing height, saw $growHeights",
                growHeights.any { it > shortHeight + 2.dp && it < tallHeight - 2.dp },
            )
        }
    }

    @Test
    fun footerlessAnimatedShrinkDrawsDepartingLowerBodyDuringExitFade() {
        val detail = mutableStateOf(false)
        setTwoPageSheet(detail = detail, tag = "shrink-body-sheet") { entryDetail ->
            if (entryDetail) {
                Box(Modifier.fillMaxWidth().height(80.dp).background(Color.Green))
            } else {
                Column(Modifier.fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().height(80.dp).background(Color.Blue))
                    Box(
                        Modifier.fillMaxWidth()
                            .height(180.dp)
                            .background(Color.Red)
                            .testTag("departing-lower"),
                    )
                }
            }
        }

        val sheet = compose.onNodeWithTag("shrink-body-sheet")
        val sheetBounds = sheet.fetchSemanticsNode().boundsInRoot
        val lowerBounds = compose.onNodeWithTag("departing-lower").fetchSemanticsNode().boundsInRoot
        val probeX = ((lowerBounds.left + lowerBounds.right) / 2f - sheetBounds.left).toInt()
        val probeY =
            (lowerBounds.top + with(compose.density) { 40.dp.toPx() } - sheetBounds.top).toInt()

        withManualClock {
            trigger { detail.value = true }
            // Frame 1 launches animateTo, Frame 2 enters Workflow at t=0ms, Frame 3 is ~16ms into
            // the 72ms exit fade while the outer sheet is actively shrinking.
            repeat(3) { drawFrame() }
            compose.onNodeWithText("Workflow").assertExists()
            compose.onNodeWithText("Options").assertDoesNotExist()
            val sample = sheet.captureToImage().toPixelMap()[probeX, probeY]
            assertTrue(
                "Expected departing lower red body to remain visible during 72ms exit fade, saw $sample",
                sample.red > sample.green + 0.15f && sample.red > sample.blue + 0.15f,
            )
        }
    }

    @Test
    fun pinnedFooterStillClipsDepartingLowerBodyDuringAnimatedShrink() {
        val detail = mutableStateOf(false)
        setTwoPageSheet(
            detail = detail,
            tag = "footer-body-sheet",
            detailTitle = "Connectors",
            actions = {
                Box(
                    Modifier.fillMaxWidth()
                        .height(48.dp)
                        .background(Color.Blue)
                        .testTag("pinned-footer"),
                )
            },
            pinActions = true,
        ) { entryDetail ->
            if (entryDetail) {
                Box(Modifier.fillMaxWidth().height(80.dp).background(Color.Green))
            } else {
                Column(Modifier.fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().height(80.dp).background(Color.Green))
                    Box(Modifier.fillMaxWidth().height(180.dp).background(Color.Red))
                }
            }
        }

        val sheet = compose.onNodeWithTag("footer-body-sheet")
        withManualClock {
            trigger { detail.value = true }
            repeat(3) { drawFrame() }
            compose.onNodeWithText("Connectors").assertExists()
            compose.onNodeWithText("Options").assertDoesNotExist()
            val sheetBounds = sheet.fetchSemanticsNode().boundsInRoot
            val footerBounds =
                compose.onNodeWithTag("pinned-footer").fetchSemanticsNode().boundsInRoot
            val probeX = ((footerBounds.left + footerBounds.right) / 2f - sheetBounds.left).toInt()
            val probeY = ((footerBounds.top + footerBounds.bottom) / 2f - sheetBounds.top).toInt()
            val sample = sheet.captureToImage().toPixelMap()[probeX, probeY]
            assertTrue(
                "Expected pinned blue footer to stay unoccluded by departing red body, saw $sample",
                sample.blue > 0.8f && sample.red < 0.1f,
            )
        }
    }

    @Test
    fun pagedHeaderSlidesRootHeadingThroughStartInsetAndClipsStationaryBackTitle() {
        val page = mutableIntStateOf(0)
        setPagedSheet(
            page = { page.intValue },
            pageDepth = { it },
            title = {
                when (it) {
                    0 -> "MMMMMMMMMM"
                    1 -> "WWWWWWWWWW"
                    else -> "Accounts"
                }
            },
            tag = "header-clip-sheet",
            onBack = { depth -> if (depth > 0) ({ page.intValue = depth - 1 }) else null },
        ) {
            Box(Modifier.fillMaxWidth().height(120.dp))
        }

        val sheet = compose.onNodeWithTag("header-clip-sheet")
        val density = compose.density
        val startInsetX = with(density) { 4.dp.roundToPx()..15.dp.roundToPx() }
        val backGapX = with(density) { 54.dp.roundToPx()..62.dp.roundToPx() }
        val headerY = with(density) { 6.dp.roundToPx()..42.dp.roundToPx() }

        val restingPixels = sheet.captureToImage().toPixelMap()
        val background = restingPixels[startInsetX.first, headerY.first]
        assertInk(
            "Resting 16dp start inset should match sheet background",
            restingPixels,
            startInsetX,
            headerY,
            background,
            expected = false,
        )

        withManualClock {
            trigger { page.intValue = 1 }
            // Frame 1 launches animateTo, Frame 2 is t=0ms, Frame 3 is ~16ms, Frame 4 is ~32ms
            // (~8dp leftward slide into the 16dp start inset while alpha is still ~0.65).
            repeat(4) { drawFrame() }
            compose.onNodeWithText("WWWWWWWWWW").assertExists()
            compose.onNodeWithText("MMMMMMMMMM").assertDoesNotExist()
            assertInk(
                "Departing root heading should slide into 16dp start inset without inner clipping",
                sheet.captureToImage().toPixelMap(),
                startInsetX,
                headerY,
                background,
                expected = true,
            )

            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            assertInk(
                "Gap between Back arrow and title should match background at rest",
                sheet.captureToImage().toPixelMap(),
                backGapX,
                headerY,
                background,
                expected = false,
            )

            trigger { page.intValue = 2 }
            repeat(4) { drawFrame() }
            compose.onNodeWithText("Accounts").assertExists()
            compose.onNodeWithText("WWWWWWWWWW").assertDoesNotExist()
            assertInk(
                "Title transitioning beside stationary Back must stay clipped out of the Back button slot",
                sheet.captureToImage().toPixelMap(),
                backGapX,
                headerY,
                background,
                expected = false,
            )
        }
    }

    private fun setTwoPageSheet(
        detail: androidx.compose.runtime.MutableState<Boolean>,
        tag: String,
        detailTitle: String = "Workflow",
        actions: (@Composable () -> Unit)? = null,
        pinActions: Boolean = false,
        content: @Composable ColumnScope.(Boolean) -> Unit,
    ) =
        setPagedSheet(
            page = { detail.value },
            pageDepth = { if (it) 1 else 0 },
            title = { if (it) detailTitle else "Options" },
            tag = tag,
            actions = actions,
            pinActions = pinActions,
            onBack = { if (it) ({ detail.value = false }) else null },
            content = content,
        )

    private fun <P : Any> setPagedSheet(
        page: () -> P,
        pageDepth: (P) -> Int?,
        title: (P) -> String,
        tag: String,
        actions: (@Composable () -> Unit)? = null,
        pinActions: Boolean = false,
        onBack: (P) -> (() -> Unit)?,
        content: @Composable ColumnScope.(P) -> Unit,
    ) {
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            val current = page()
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    SettingsSheet(
                        page = current,
                        pageDepth = pageDepth,
                        title = title(current),
                        onDismiss = {},
                        modifier = Modifier.testTag(tag),
                        actions = actions,
                        pinActions = pinActions,
                        onBack = onBack(current),
                        animateSize = true,
                        content = content,
                    )
                }
            }
        }
    }

    private fun sampleSheetTransition(
        sheet: SemanticsNodeInteraction,
        entering: SemanticsNodeInteraction,
        departing: SemanticsNodeInteraction,
        headingOffset: Dp,
        anchorLabel: String,
        headingLabel: String,
        expectedAnchor: Dp,
        actualAnchor: (androidx.compose.ui.unit.DpRect) -> Dp,
        update: () -> Unit,
    ): Pair<List<Dp>, androidx.compose.ui.unit.DpRect> {
        trigger(update)
        drawFrame()
        val heights = mutableListOf<Dp>()
        repeat(6) {
            drawFrame()
            departing.assertDoesNotExist()
            val bounds = sheet.getUnclippedBoundsInRoot()
            heights += bounds.bottom - bounds.top
            assertDpClose(anchorLabel, expectedAnchor, actualAnchor(bounds), 1.dp)
            assertDpClose(
                headingLabel,
                headingOffset,
                entering.getUnclippedBoundsInRoot().top - bounds.top,
                1.dp,
            )
        }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        return heights to sheet.getUnclippedBoundsInRoot()
    }

    private fun withManualClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun trigger(update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
    }

    private fun drawFrame() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun assertDpClose(message: String, expected: Dp, actual: Dp, tolerance: Dp) {
        assertTrue(
            "$message: expected $expected ± $tolerance, saw $actual",
            abs(expected.value - actual.value) <= tolerance.value,
        )
    }

    private fun assertInk(
        message: String,
        pixels: PixelMap,
        xRange: IntRange,
        yRange: IntRange,
        background: Color,
        expected: Boolean,
    ) {
        val visible = hasVisibleInk(pixels, xRange, yRange, background)
        assertTrue(message, visible == expected)
    }

    private fun hasVisibleInk(
        pixels: PixelMap,
        xRange: IntRange,
        yRange: IntRange,
        background: Color,
    ): Boolean {
        for (y in yRange) {
            for (x in xRange) {
                val c = pixels[x, y]
                val diff =
                    abs(c.red - background.red) +
                        abs(c.green - background.green) +
                        abs(c.blue - background.blue)
                if (diff > 0.08f) return true
            }
        }
        return false
    }
}
