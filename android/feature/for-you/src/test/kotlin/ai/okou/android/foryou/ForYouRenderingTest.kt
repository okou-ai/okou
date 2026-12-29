package ai.okou.android.foryou

import ai.okou.android.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonNull
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRenderingTest {
    @get:Rule val compose = createComposeRule()

    private fun setOkouContent(content: @Composable () -> Unit) = compose.setContent {
        OkouTheme(dark = false, content = content)
    }

    private fun updateAndSettle(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.waitForIdle()
    }

    private fun advanceAndSettle(millis: Long) {
        compose.mainClock.advanceTimeBy(millis)
        compose.waitForIdle()
    }

    @Test fun scrollRegionFadesOnlyAtScrollableEdges() = checkFade(shortDarkCard = false)

    @Test fun shortDarkCardLeavesTheMiddleOfTheScrollRegionClear() = checkFade(shortDarkCard = true)

    private fun checkFade(shortDarkCard: Boolean) {
        val scroll = ScrollState(0)
        var headingCompositions = 0
        lateinit var scope: CoroutineScope
        compose.setContent {
            scope = rememberCoroutineScope()
            OkouTheme(dark = shortDarkCard) {
                ForYouCardSurface(Modifier.width(240.dp).testTag("card")) {
                    ForYouCardLayout(
                        height = if (shortDarkCard) 30.dp else 180.dp,
                        spacing = if (shortDarkCard) 0.dp else 16.dp,
                        scroll = scroll,
                        heading = {
                            SideEffect { headingCompositions++ }
                            val ink = if (shortDarkCard) Color.White else Color.Black
                            Box(Modifier.fillMaxWidth().height(400.dp).background(ink))
                        },
                        actions = {
                            if (!shortDarkCard) Spacer(Modifier.fillMaxWidth().height(40.dp))
                        },
                    )
                }
            }
        }
        compose.waitForIdle()
        val settledCompositions = headingCompositions
        // At xhdpi the short scroll region is 108 px high, less than two 32 dp fades.
        val bottom = if (shortDarkCard) 106 else 294
        fun checkEdges(offset: Int, bottomFades: Boolean) {
            scrollTo(scope, scroll, offset)
            val frame = capturePixels("card")
            fun checkPixel(y: Int, faded: Boolean) {
                val pixel = frame[frame.width / 2, y]
                val ink = if (shortDarkCard) pixel.red else 1f - pixel.red
                assertTrue(
                    "At offset $offset, y=$y, fade=$faded, saw $pixel",
                    if (faded) ink < (if (shortDarkCard) 0.25f else 0.15f) else ink > 0.95f,
                )
            }
            // At the start, the card’s top padding hides the heading behind this probe.
            if (offset > 0) checkPixel(1, true)
            checkPixel(if (shortDarkCard) 54 else 120, false)
            checkPixel(bottom, bottomFades)
            assertEquals(settledCompositions, headingCompositions)
        }
        if (!shortDarkCard) checkEdges(0, bottomFades = true)
        checkEdges(scroll.maxValue / 2, bottomFades = true)
        if (!shortDarkCard) checkEdges(scroll.maxValue, bottomFades = false)
    }

    @Test
    fun cardLayoutTransitionsWithoutPerFrameMaxIntrinsicHeight() {
        val scroll = ScrollState(0)
        val progress = mutableFloatStateOf(0f)
        val showSource = mutableStateOf(true)
        var intrinsicCalls = 0
        var cardHeightPx = 0
        setOkouContent {
            ForYouCardSurface(Modifier.width(240.dp).onSizeChanged { cardHeightPx = it.height }) {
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
        compose.waitForIdle()
        // Resting height = top (48) + height (480) + bottom (40) = 568px.
        assertEquals(568, cardHeightPx)
        assertEquals(0, intrinsicCalls)

        for (step in listOf(0.1f, 0.25f, 0.5f, 0.75f, 0.9f, 1f)) {
            updateAndSettle { progress.floatValue = step }
            assertEquals("unexpected maxIntrinsicHeight at progress=$step", 0, intrinsicCalls)
        }
        // Settled context height = top (48) + heading (160) + textBottom (48) = 256px.
        assertEquals(256, cardHeightPx)

        // Dynamically removing source mid-transition must not keep stale sourceHeight.
        updateAndSettle { progress.floatValue = 0.5f }
        // With source (72px): natural = 48 + 36 + 160 + 24 = 268 -> lerp(568, 268, 0.5) = 418px.
        assertEquals(418, cardHeightPx)
        updateAndSettle { showSource.value = false }
        // Without source: natural = 48 + 0 + 160 + 24 = 232 -> lerp(568, 232, 0.5) = 400px.
        assertEquals(400, cardHeightPx)

        for (step in listOf(0.25f, 0f)) {
            updateAndSettle { progress.floatValue = step }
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
        setOkouContent {
            Box {
                // Actions (140dp) + spacing (16dp) leave < 1/3 of 180dp -> unpinned inline.
                val modifier = Modifier.width(240.dp).onSizeChanged { unpinnedHeightPx = it.height }
                ForYouCardSurface(modifier) {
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
        compose.runOnIdle { assertEquals(0, unpinnedIntrinsicCalls) }
        assertEquals(256, coldHeightPx)
        val diagnostic = "expected at most one cold-start intrinsic probe, got $coldIntrinsicCalls"
        assertTrue(diagnostic, coldIntrinsicCalls <= 1)

        for (step in listOf(0.25f, 0.5f, 0.75f, 1f)) {
            updateAndSettle { progress.floatValue = step }
        }
        assertEquals(0, unpinnedIntrinsicCalls)
        assertEquals(256, unpinnedHeightPx)

        val coldCallsAfterMount = coldIntrinsicCalls
        for (step in listOf(0.5f, 1f)) {
            updateAndSettle { coldProgress.floatValue = step }
        }
        assertEquals(coldCallsAfterMount, coldIntrinsicCalls)
        assertEquals(256, coldHeightPx)
    }

    @Test
    fun followingADirectionLightensTheGroundWithoutRecomposition() {
        val scene = ForYouScene(direction = null)
        var veilCompositions = 0
        lateinit var scope: CoroutineScope
        compose.setContent {
            scope = rememberCoroutineScope()
            OkouTheme(dark = false) {
                Box(Modifier.size(200.dp, 360.dp).testTag("ground")) {
                    SideEffect { veilCompositions++ }
                    Box(Modifier.fillMaxSize().forYouGround(scene))
                }
            }
        }
        compose.runOnIdle { assertEquals(1, veilCompositions) }

        fun center() = capturePixels("ground").let { it[it.width / 2, it.height / 2] }
        val centerColor = center()
        updateAndSettle { scope.launch { scene.follow(sampleDirection(), reduced = true) } }
        assertEquals(1, veilCompositions)
        assertTrue("Expected the veil to lighten the ground", center().blue > centerColor.blue)
    }

    @Test
    fun optionProgressStopsInfiniteTransitionBelowStartedAndAnimatesAtStarted() {
        var lifecycle by mutableStateOf(Lifecycle.State.CREATED)
        setOkouContent {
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

        // Settling idle under autoAdvance proves CREATED does not run rememberInfiniteTransition.
        compose.waitForIdle()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                Snapshot.withMutableSnapshot { lifecycle = Lifecycle.State.STARTED }
            }
            advanceAndSettle(160L)
            val early =
                compose
                    .onNodeWithTag("for_you_option_progress", useUnmergedTree = true)
                    .captureToImage()
                    .asAndroidBitmap()
            advanceAndSettle(400L)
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
        updateAndSettle { scope.launch { scroll.scrollTo(value) } }
    }

    private fun capturePixels(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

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
                                    draft =
                                        mapOf(
                                            "draftUserMessage" to JsonNull,
                                            "draftAttachments" to JsonNull,
                                        ),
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
