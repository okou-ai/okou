package ai.okou.android.foryou

import ai.okou.android.OkouTheme
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.pixels
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouRenderingTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun scrollRegionFadesIntoCardGroundWithoutRecomposingBody() {
        val scroll = ScrollState(0)
        var headingCompositions = 0
        lateinit var scope: CoroutineScope
        compose.setContent {
            scope = rememberCoroutineScope()
            OkouTheme(dark = false) {
                ForYouCardSurface(Modifier.width(240.dp).testTag("card")) {
                    ForYouCardLayout(
                        height = 180.dp,
                        spacing = 16.dp,
                        scroll = scroll,
                        heading = {
                            SideEffect { headingCompositions++ }
                            Box(Modifier.fillMaxWidth().height(400.dp).background(Color.Black))
                        },
                        actions = { Spacer(Modifier.fillMaxWidth().height(40.dp)) },
                    )
                }
            }
        }
        compose.waitForIdle()
        val settledCompositions = headingCompositions
        // At xhdpi (2px/dp): total = 448px, bottom inset = 40px, foot = 112px -> room = 296px.
        val roomBottomY = 294

        val atTop = capturePixels("card")
        val centerX = atTop.width / 2
        assertTrue(
            "expected white card ground at bottom edge fade, got ${atTop[centerX, roomBottomY]}",
            atTop[centerX, roomBottomY].red > 0.85f,
        )
        assertTrue(
            "expected solid black content above bottom fade band, got ${atTop[centerX, 200]}",
            atTop[centerX, 200].red < 0.05f,
        )

        scrollTo(scope, scroll, scroll.maxValue / 2)
        val atMiddle = capturePixels("card")
        assertTrue(
            "expected top edge fade into white card ground, got ${atMiddle[centerX, 1]}",
            atMiddle[centerX, 1].red > 0.85f,
        )
        assertTrue(
            "expected solid black content below top fade band, got ${atMiddle[centerX, 120]}",
            atMiddle[centerX, 120].red < 0.05f,
        )
        assertTrue(
            "expected bottom fade into white card ground, got ${atMiddle[centerX, roomBottomY]}",
            atMiddle[centerX, roomBottomY].red > 0.85f,
        )
        assertEquals(settledCompositions, headingCompositions)

        scrollTo(scope, scroll, scroll.maxValue)
        val atBottom = capturePixels("card")
        assertTrue(
            "expected top edge fade to remain active at bottom, got ${atBottom[centerX, 1]}",
            atBottom[centerX, 1].red > 0.85f,
        )
        assertTrue(
            "expected bottom fade to clear at scroll end, got ${atBottom[centerX, roomBottomY]}",
            atBottom[centerX, roomBottomY].red < 0.05f,
        )
        assertEquals(settledCompositions, headingCompositions)
    }

    @Test
    fun scrollRegionFadeAdaptsToDarkGroundAndShortViewport() {
        val scroll = ScrollState(0)
        var headingCompositions = 0
        lateinit var scope: CoroutineScope
        compose.setContent {
            scope = rememberCoroutineScope()
            OkouTheme(dark = true) {
                ForYouCardSurface(Modifier.width(240.dp).testTag("card")) {
                    // total = 74dp (148px), bottom inset = 20dp (40px), foot = 0 -> room = 54dp
                    // (108px), narrower than 2 * 32dp fade so both bands clamp to room / 2 (54px).
                    ForYouCardLayout(
                        height = 30.dp,
                        spacing = 0.dp,
                        scroll = scroll,
                        heading = {
                            SideEffect { headingCompositions++ }
                            Box(Modifier.fillMaxWidth().height(200.dp).background(Color.White))
                        },
                        actions = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        val settledCompositions = headingCompositions

        scrollTo(scope, scroll, scroll.maxValue / 2)
        val pixels = capturePixels("card")
        val centerX = pixels.width / 2
        assertTrue(
            "expected top edge to fade toward dark card ground, got ${pixels[centerX, 1]}",
            pixels[centerX, 1].red < 0.25f,
        )
        assertTrue(
            "expected unmasked white midpoint between clamped bands, got ${pixels[centerX, 54]}",
            pixels[centerX, 54].red > 0.95f,
        )
        assertTrue(
            "expected bottom edge to fade toward dark card ground, got ${pixels[centerX, 106]}",
            pixels[centerX, 106].red < 0.25f,
        )
        assertEquals(settledCompositions, headingCompositions)
    }

    @Test
    fun cardLayoutTransitionsWithoutPerFrameMaxIntrinsicHeight() {
        val scroll = ScrollState(0)
        val progress = mutableFloatStateOf(0f)
        val showSource = mutableStateOf(true)
        var intrinsicCalls = 0
        var cardHeightPx = 0
        compose.setContent {
            OkouTheme(dark = false) {
                ForYouCardSurface(
                    Modifier.width(240.dp).onSizeChanged { cardHeightPx = it.height },
                ) {
                    ForYouCardLayout(
                        height = 240.dp,
                        spacing = 16.dp,
                        scroll = scroll,
                        contextHeight = 200.dp,
                        composing = { progress.floatValue },
                        source =
                            if (showSource.value) {
                                { Spacer(Modifier.fillMaxWidth().height(36.dp)) }
                            } else null,
                        heading = { IntrinsicHeightProbe(80.dp) { intrinsicCalls++ } },
                        actions = { Spacer(Modifier.fillMaxWidth().height(60.dp)) },
                    )
                }
            }
        }
        compose.waitForIdle()
        // Resting height = top (48) + height (480) + bottom (40) = 568px.
        assertEquals(568, cardHeightPx)
        assertEquals(0, intrinsicCalls)

        for (step in listOf(0.1f, 0.25f, 0.5f, 0.75f, 0.9f, 1f)) {
            compose.runOnIdle { progress.floatValue = step }
            compose.waitForIdle()
            assertEquals("unexpected maxIntrinsicHeight at progress=$step", 0, intrinsicCalls)
        }
        // Settled context height = top (48) + heading (160) + textBottom (48) = 256px.
        assertEquals(256, cardHeightPx)

        // Dynamically removing source mid-transition must not keep stale sourceHeight.
        compose.runOnIdle { progress.floatValue = 0.5f }
        compose.waitForIdle()
        // With source (72px): natural = 48 + 36 + 160 + 24 = 268 -> lerp(568, 268, 0.5) = 418px.
        assertEquals(418, cardHeightPx)
        compose.runOnIdle { showSource.value = false }
        compose.waitForIdle()
        // Without source: natural = 48 + 0 + 160 + 24 = 232 -> lerp(568, 232, 0.5) = 400px.
        assertEquals(400, cardHeightPx)

        for (step in listOf(0.25f, 0f)) {
            compose.runOnIdle { progress.floatValue = step }
            compose.waitForIdle()
        }
        assertEquals(568, cardHeightPx)
        assertEquals(0, intrinsicCalls)
    }

    @Test
    fun cardLayoutUnpinnedActionsAndColdStartComposingSettleAccurately() {
        val unpinnedScroll = ScrollState(0)
        val coldScroll = ScrollState(0)
        val progress = mutableFloatStateOf(0f)
        var unpinnedIntrinsicCalls = 0
        var unpinnedHeightPx = 0
        val coldProgress = mutableFloatStateOf(1f)
        var coldIntrinsicCalls = 0
        var coldHeightPx = 0
        compose.setContent {
            OkouTheme(dark = false) {
                Box {
                    // Actions (140dp) + spacing (16dp) leave < 1/3 of 180dp -> unpinned inline.
                    ForYouCardSurface(
                        Modifier.width(240.dp).onSizeChanged { unpinnedHeightPx = it.height },
                    ) {
                        ForYouCardLayout(
                            height = 180.dp,
                            spacing = 16.dp,
                            scroll = unpinnedScroll,
                            contextHeight = 200.dp,
                            composing = { progress.floatValue },
                            source = { Spacer(Modifier.fillMaxWidth().height(36.dp)) },
                            heading = { IntrinsicHeightProbe(80.dp) { unpinnedIntrinsicCalls++ } },
                            actions = { Spacer(Modifier.fillMaxWidth().height(140.dp)) },
                        )
                    }
                    // Cold-start directly at progress == 1f before any progress == 0f layout.
                    ForYouCardSurface(
                        Modifier.width(240.dp).onSizeChanged { coldHeightPx = it.height },
                    ) {
                        ForYouCardLayout(
                            height = 240.dp,
                            spacing = 16.dp,
                            scroll = coldScroll,
                            contextHeight = 200.dp,
                            composing = { coldProgress.floatValue },
                            heading = { IntrinsicHeightProbe(80.dp) { coldIntrinsicCalls++ } },
                            actions = { Spacer(Modifier.fillMaxWidth().height(60.dp)) },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(0, unpinnedIntrinsicCalls)
        assertEquals(256, coldHeightPx)
        val diagnostic = "expected at most one cold-start intrinsic probe, got $coldIntrinsicCalls"
        assertTrue(diagnostic, coldIntrinsicCalls <= 1)

        for (step in listOf(0.25f, 0.5f, 0.75f, 1f)) {
            compose.runOnIdle { progress.floatValue = step }
            compose.waitForIdle()
        }
        assertEquals(0, unpinnedIntrinsicCalls)
        assertEquals(256, unpinnedHeightPx)

        val coldCallsAfterMount = coldIntrinsicCalls
        for (step in listOf(0.5f, 1f)) {
            compose.runOnIdle { coldProgress.floatValue = step }
            compose.waitForIdle()
        }
        assertEquals(coldCallsAfterMount, coldIntrinsicCalls)
        assertEquals(256, coldHeightPx)
    }

    @Test
    fun forYouGroundRendersCornerTextureVeilAndHeightResizeWithoutRecomposing() {
        val scene = ForYouScene(direction = null)
        val boxHeight = mutableStateOf(360.dp)
        var veilCompositions = 0
        lateinit var scope: CoroutineScope
        compose.setContent {
            scope = rememberCoroutineScope()
            OkouTheme(dark = false) {
                Box(Modifier.size(200.dp, boxHeight.value).testTag("ground")) {
                    SideEffect { veilCompositions++ }
                    Box(Modifier.fillMaxSize().forYouGround(scene))
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, veilCompositions)

        val unveiled = capturePixels("ground")
        val centerY = unveiled.height / 2
        val centerColor = unveiled[unveiled.width / 2, centerY]
        for (x in (unveiled.width / 3)..(unveiled.width * 2 / 3)) {
            val pixel = unveiled[x, centerY]
            assertTrue(
                "expected center row free of corner texture at x=$x: $centerColor vs $pixel",
                maxChannelDiff(pixel, centerColor) <= 2f / 255f,
            )
        }
        assertTrue(
            "expected textured corner pixels in top-left quadrant",
            hasHorizontalTextureVariation(unveiled, 0 until unveiled.width / 4, 8..56),
        )
        assertTrue(
            "expected textured corner pixels in bottom-right quadrant",
            hasHorizontalTextureVariation(
                unveiled,
                (unveiled.width * 3 / 4) until unveiled.width,
                (unveiled.height - 56)..(unveiled.height - 8),
            ),
        )

        compose.runOnIdle { scope.launch { scene.follow(sampleDirection(), reduced = true) } }
        compose.waitForIdle()
        assertEquals(1, veilCompositions)
        val veiled = capturePixels("ground")
        val veiledCenter = veiled[veiled.width / 2, centerY]
        assertNotEquals(centerColor, veiledCenter)
        val diagnostic = "expected veil to lighten ground: before=$centerColor after=$veiledCenter"
        assertTrue(diagnostic, veiledCenter.blue > centerColor.blue)

        compose.runOnIdle { boxHeight.value = 260.dp }
        compose.waitForIdle()
        val resized = capturePixels("ground")
        assertEquals(400, resized.width)
        assertEquals(520, resized.height)
    }

    @Test
    fun forYouGroundZeroSizeLayoutRendersWithoutThrowing() {
        val scene = ForYouScene(direction = null)
        compose.setContent {
            OkouTheme(dark = false) { Box(Modifier.requiredSize(0.dp).forYouGround(scene)) }
        }
        compose.waitForIdle()
    }

    @Test
    fun optionProgressStopsInfiniteTransitionBelowStartedAndAnimatesAtStarted() {
        var lifecycle by mutableStateOf(Lifecycle.State.CREATED)
        compose.setContent {
            OkouTheme(dark = false) {
                ScopedEntryLifecycleOwner(maxState = lifecycle) {
                    ForYouOptionButton(
                        label = "Send reply",
                        description = "",
                        sends = true,
                        pending = true,
                        enabled = false,
                        clickLabel = "Send reply",
                        onClick = {},
                        modifier = Modifier.width(240.dp),
                    )
                }
            }
        }

        // Settling idle under autoAdvance proves CREATED does not run rememberInfiniteTransition.
        compose.waitForIdle()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                Snapshot.withMutableSnapshot { lifecycle = Lifecycle.State.STARTED }
            }
            compose.mainClock.advanceTimeBy(160L)
            compose.waitForIdle()
            val early =
                compose
                    .onNodeWithTag("for_you_option_progress", useUnmergedTree = true)
                    .captureToImage()
                    .asAndroidBitmap()
            compose.mainClock.advanceTimeBy(400L)
            compose.waitForIdle()
            val later =
                compose
                    .onNodeWithTag("for_you_option_progress", useUnmergedTree = true)
                    .captureToImage()
                    .asAndroidBitmap()
            assertFalse("Expected option progress to animate while STARTED", early.sameAs(later))

            compose.runOnIdle {
                Snapshot.withMutableSnapshot { lifecycle = Lifecycle.State.CREATED }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
    }

    private fun scrollTo(scope: CoroutineScope, scroll: ScrollState, value: Int) {
        compose.runOnIdle { scope.launch { scroll.scrollTo(value) } }
        compose.waitForIdle()
    }

    private fun capturePixels(tag: String): PixelMap = compose.onNodeWithTag(tag).pixels()

    private fun hasHorizontalTextureVariation(
        pixels: PixelMap,
        xRange: IntRange,
        yRange: IntRange,
    ): Boolean = yRange.any { y ->
        val first = pixels[xRange.first, y]
        xRange.any { x -> maxChannelDiff(pixels[x, y], first) > 0.03f }
    }

    private fun maxChannelDiff(a: Color, b: Color): Float =
        maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))

    private fun sampleDirection(): ForYouDirection =
        ForYouDirection(
            card =
                ForYouCard.Suggestion(
                    id = "card-1",
                    content =
                        SuggestionContent(
                            title = "Title",
                            rationale = "Rationale",
                            options = emptyList(),
                            customOption =
                                ForYouDirectionTarget(
                                    threadId = null,
                                    draft = plainDraftDocument(""),
                                ),
                        ),
                    snapshot = null,
                    contextVersion = null,
                ),
            chat = null,
        )
}

@Composable
private fun IntrinsicHeightProbe(height: Dp, onMaxIntrinsicHeight: () -> Unit) {
    Layout(
        measurePolicy =
            object : MeasurePolicy {
                override fun MeasureScope.measure(
                    measurables: List<Measurable>,
                    constraints: Constraints,
                ): MeasureResult = layout(constraints.maxWidth, height.roundToPx()) {}

                override fun IntrinsicMeasureScope.maxIntrinsicHeight(
                    measurables: List<IntrinsicMeasurable>,
                    width: Int,
                ): Int {
                    onMaxIntrinsicHeight()
                    return height.roundToPx()
                }
            },
    )
}
