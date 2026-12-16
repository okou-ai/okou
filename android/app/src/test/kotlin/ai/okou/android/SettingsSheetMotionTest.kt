package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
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
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSheetMotionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun phoneBottomSheetShrinkAndGrowKeepHeadingAnchoredToSheetTop() {
        val detail = mutableStateOf(false)
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            val showingDetail = detail.value
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    SettingsSheet(
                        page = showingDetail,
                        pageDepth = { if (it) 1 else 0 },
                        title = if (showingDetail) "Workflow" else "Options",
                        onDismiss = {},
                        modifier = Modifier.testTag("animated-sheet"),
                        onBack = if (showingDetail) ({ detail.value = false }) else null,
                        animateSize = true,
                    ) { entryDetail ->
                        Box(Modifier.fillMaxWidth().height(if (entryDetail) 80.dp else 260.dp))
                    }
                }
            }
        }

        val sheet = compose.onNodeWithTag("animated-sheet")
        val optionsHeading = compose.onNodeWithText("Options")
        val workflowHeading = compose.onNodeWithText("Workflow")
        val tallBounds = sheet.getUnclippedBoundsInRoot()
        val tallHeight = tallBounds.bottom - tallBounds.top
        val restingBottom = tallBounds.bottom
        val headingOffset = optionsHeading.getUnclippedBoundsInRoot().top - tallBounds.top

        compose.mainClock.autoAdvance = false
        try {
            trigger { detail.value = true }
            // Frame 1 recomposes SettingsSheet and launches SeekableTransitionState.animateTo;
            // Frame 2 is the first rendered frame where Workflow enters and size animation starts.
            drawFrame()
            val shrinkHeights = mutableListOf<Dp>()
            repeat(6) {
                drawFrame()
                optionsHeading.assertDoesNotExist()
                val bounds = sheet.getUnclippedBoundsInRoot()
                shrinkHeights += bounds.bottom - bounds.top
                assertDpClose(
                    "Phone sheet bottom must remain anchored while shrinking",
                    restingBottom,
                    bounds.bottom,
                    1.dp,
                )
                assertDpClose(
                    "Heading must stay anchored to sheet top while shrinking",
                    headingOffset,
                    workflowHeading.getUnclippedBoundsInRoot().top - bounds.top,
                    1.dp,
                )
            }
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            val shortBounds = sheet.getUnclippedBoundsInRoot()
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

            trigger { detail.value = false }
            drawFrame()
            val growHeights = mutableListOf<Dp>()
            repeat(6) {
                drawFrame()
                workflowHeading.assertDoesNotExist()
                val bounds = sheet.getUnclippedBoundsInRoot()
                growHeights += bounds.bottom - bounds.top
                assertDpClose(
                    "Phone sheet bottom must remain anchored while growing",
                    restingBottom,
                    bounds.bottom,
                    1.dp,
                )
                assertDpClose(
                    "Heading must stay anchored to sheet top while growing",
                    headingOffset,
                    optionsHeading.getUnclippedBoundsInRoot().top - bounds.top,
                    1.dp,
                )
            }
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            val regrownBounds = sheet.getUnclippedBoundsInRoot()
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredDialogShrinkAndGrowKeepHeadingTopAlignedWhileCardStaysCentered() {
        val detail = mutableStateOf(false)
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            val showingDetail = detail.value
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    SettingsSheet(
                        page = showingDetail,
                        pageDepth = { if (it) 1 else 0 },
                        title = if (showingDetail) "Workflow" else "Options",
                        onDismiss = {},
                        modifier = Modifier.testTag("centered-sheet"),
                        onBack = if (showingDetail) ({ detail.value = false }) else null,
                        animateSize = true,
                    ) { entryDetail ->
                        Box(Modifier.fillMaxWidth().height(if (entryDetail) 80.dp else 260.dp))
                    }
                }
            }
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

        compose.mainClock.autoAdvance = false
        try {
            trigger { detail.value = true }
            drawFrame()
            val shrinkHeights = mutableListOf<Dp>()
            repeat(6) {
                drawFrame()
                optionsHeading.assertDoesNotExist()
                val bounds = sheet.getUnclippedBoundsInRoot()
                shrinkHeights += bounds.bottom - bounds.top
                assertDpClose(
                    "Dialog card must stay vertically centered while shrinking",
                    restingCenterY,
                    windowCenterY(),
                    1.dp,
                )
                assertDpClose(
                    "Dialog heading must stay top-aligned while shrinking",
                    headingOffset,
                    workflowHeading.getUnclippedBoundsInRoot().top - bounds.top,
                    1.dp,
                )
            }
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            val shortBounds = sheet.getUnclippedBoundsInRoot()
            val shortHeight = shortBounds.bottom - shortBounds.top
            assertTrue(
                "Expected dialog to shrink: $tallHeight -> $shortHeight",
                shortHeight < tallHeight,
            )
            assertTrue(
                "Expected intermediate shrinking height, saw $shrinkHeights",
                shrinkHeights.any { it < tallHeight - 2.dp && it > shortHeight + 2.dp },
            )

            trigger { detail.value = false }
            drawFrame()
            val growHeights = mutableListOf<Dp>()
            repeat(6) {
                drawFrame()
                workflowHeading.assertDoesNotExist()
                val bounds = sheet.getUnclippedBoundsInRoot()
                growHeights += bounds.bottom - bounds.top
                assertDpClose(
                    "Dialog card must stay vertically centered while growing",
                    restingCenterY,
                    windowCenterY(),
                    1.dp,
                )
                assertDpClose(
                    "Dialog heading must stay top-aligned while growing",
                    headingOffset,
                    optionsHeading.getUnclippedBoundsInRoot().top - bounds.top,
                    1.dp,
                )
            }
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            assertTrue(
                "Expected intermediate growing height, saw $growHeights",
                growHeights.any { it > shortHeight + 2.dp && it < tallHeight - 2.dp },
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun footerlessAnimatedShrinkDrawsDepartingLowerBodyDuringExitFade() {
        val detail = mutableStateOf(false)
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            val showingDetail = detail.value
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    SettingsSheet(
                        page = showingDetail,
                        pageDepth = { if (it) 1 else 0 },
                        title = if (showingDetail) "Workflow" else "Options",
                        onDismiss = {},
                        modifier = Modifier.testTag("shrink-body-sheet"),
                        onBack = if (showingDetail) ({ detail.value = false }) else null,
                        animateSize = true,
                    ) { entryDetail ->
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
                }
            }
        }

        val sheet = compose.onNodeWithTag("shrink-body-sheet")
        val sheetBounds = sheet.fetchSemanticsNode().boundsInRoot
        val lowerBounds = compose.onNodeWithTag("departing-lower").fetchSemanticsNode().boundsInRoot
        val probeX = ((lowerBounds.left + lowerBounds.right) / 2f - sheetBounds.left).toInt()
        val probeY =
            (lowerBounds.top + with(compose.density) { 40.dp.toPx() } - sheetBounds.top).toInt()

        compose.mainClock.autoAdvance = false
        try {
            trigger { detail.value = true }
            // Frame 1 launches animateTo, Frame 2 enters Workflow at t=0ms, Frame 3 is ~16ms into
            // the 72ms exit fade while the outer sheet is actively shrinking.
            repeat(3) { drawFrame() }
            compose.onNodeWithText("Workflow").assertExists()
            compose.onNodeWithText("Options").assertDoesNotExist()
            val pixels = sheet.captureToImage().toPixelMap()
            val sample = pixels[probeX, probeY]
            assertTrue(
                "Expected departing lower red body to remain visible during 72ms exit fade, saw $sample",
                sample.red > sample.green + 0.15f && sample.red > sample.blue + 0.15f,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun pinnedFooterStillClipsDepartingLowerBodyDuringAnimatedShrink() {
        val detail = mutableStateOf(false)
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            val showingDetail = detail.value
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    SettingsSheet(
                        page = showingDetail,
                        pageDepth = { if (it) 1 else 0 },
                        title = if (showingDetail) "Connectors" else "Options",
                        onDismiss = {},
                        modifier = Modifier.testTag("footer-body-sheet"),
                        actions = {
                            Box(
                                Modifier.fillMaxWidth()
                                    .height(48.dp)
                                    .background(Color.Blue)
                                    .testTag("pinned-footer"),
                            )
                        },
                        pinActions = true,
                        onBack = if (showingDetail) ({ detail.value = false }) else null,
                        animateSize = true,
                    ) { entryDetail ->
                        if (entryDetail) {
                            Box(Modifier.fillMaxWidth().height(80.dp).background(Color.Green))
                        } else {
                            Column(Modifier.fillMaxWidth()) {
                                Box(Modifier.fillMaxWidth().height(80.dp).background(Color.Green))
                                Box(
                                    Modifier.fillMaxWidth().height(180.dp).background(Color.Red),
                                )
                            }
                        }
                    }
                }
            }
        }

        val sheet = compose.onNodeWithTag("footer-body-sheet")
        compose.mainClock.autoAdvance = false
        try {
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun pagedHeaderSlidesRootHeadingThroughStartInsetAndClipsStationaryBackTitle() {
        val page = mutableIntStateOf(0)
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            val depth = page.intValue
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    SettingsSheet(
                        page = depth,
                        pageDepth = { it },
                        title =
                            when (depth) {
                                0 -> "MMMMMMMMMM"
                                1 -> "WWWWWWWWWW"
                                else -> "Accounts"
                            },
                        onDismiss = {},
                        modifier = Modifier.testTag("header-clip-sheet"),
                        onBack = if (depth > 0) ({ page.intValue = depth - 1 }) else null,
                        animateSize = true,
                    ) {
                        Box(Modifier.fillMaxWidth().height(120.dp))
                    }
                }
            }
        }

        val sheet = compose.onNodeWithTag("header-clip-sheet")
        val density = compose.density
        val startPaddingMinX = with(density) { 4.dp.roundToPx() }
        val startPaddingMaxX = with(density) { 15.dp.roundToPx() }
        val backGapMinX = with(density) { 54.dp.roundToPx() }
        val backGapMaxX = with(density) { 62.dp.roundToPx() }
        val headerMinY = with(density) { 6.dp.roundToPx() }
        val headerMaxY = with(density) { 42.dp.roundToPx() }

        val restingPixels = sheet.captureToImage().toPixelMap()
        val background = restingPixels[startPaddingMinX, headerMinY]
        assertTrue(
            "Resting 16dp start inset should match sheet background",
            !hasVisibleInk(
                restingPixels,
                startPaddingMinX,
                startPaddingMaxX,
                headerMinY,
                headerMaxY,
                background,
            ),
        )

        compose.mainClock.autoAdvance = false
        try {
            trigger { page.intValue = 1 }
            // Frame 1 launches animateTo, Frame 2 is t=0ms, Frame 3 is ~16ms, Frame 4 is ~32ms
            // (~8dp leftward slide into the 16dp start inset while alpha is still ~0.65).
            repeat(4) { drawFrame() }
            compose.onNodeWithText("WWWWWWWWWW").assertExists()
            compose.onNodeWithText("MMMMMMMMMM").assertDoesNotExist()
            val rootExitPixels = sheet.captureToImage().toPixelMap()
            assertTrue(
                "Departing root heading should slide into 16dp start inset without inner clipping",
                hasVisibleInk(
                    rootExitPixels,
                    startPaddingMinX,
                    startPaddingMaxX,
                    headerMinY,
                    headerMaxY,
                    background,
                ),
            )

            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            val subpageResting = sheet.captureToImage().toPixelMap()
            assertTrue(
                "Gap between Back arrow and title should match background at rest",
                !hasVisibleInk(
                    subpageResting,
                    backGapMinX,
                    backGapMaxX,
                    headerMinY,
                    headerMaxY,
                    background,
                ),
            )

            trigger { page.intValue = 2 }
            repeat(4) { drawFrame() }
            compose.onNodeWithText("Accounts").assertExists()
            compose.onNodeWithText("WWWWWWWWWW").assertDoesNotExist()
            val stationaryBackPixels = sheet.captureToImage().toPixelMap()
            assertTrue(
                "Title transitioning beside stationary Back must stay clipped out of the Back button slot",
                !hasVisibleInk(
                    stationaryBackPixels,
                    backGapMinX,
                    backGapMaxX,
                    headerMinY,
                    headerMaxY,
                    background,
                ),
            )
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

    private fun hasVisibleInk(
        pixels: PixelMap,
        minX: Int,
        maxX: Int,
        minY: Int,
        maxY: Int,
        background: Color,
    ): Boolean {
        for (y in minY..maxY) {
            for (x in minX..maxX) {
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
