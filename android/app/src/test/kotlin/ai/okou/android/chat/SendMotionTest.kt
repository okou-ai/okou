package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.runWithManualClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SendMotionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun resolveFlightEndLayoutReusesUnchangedLayoutsAndMeasuresOnceOnWrapChange() {
        var measurer: TextMeasurer? = null
        var landingStyle: TextStyle? = null
        compose.setContent {
            OkouTheme {
                measurer = rememberTextMeasurer(cacheSize = 1)
                landingStyle = MaterialTheme.typography.userMessageBody
            }
        }
        compose.waitForIdle()
        val textMeasurer = checkNotNull(measurer)
        val style = checkNotNull(landingStyle)
        val sourceStyle = style.copy(color = Color.Black)

        val shortLayout =
            textMeasurer.measure(
                AnnotatedString("Hi there"),
                sourceStyle,
                constraints = Constraints(maxWidth = 300),
            )
        val shortWidth = shortLayout.getLineRight(0) - shortLayout.getLineLeft(0)
        val shortDeparture =
            Departure(
                shortLayout,
                Rect(0f, 0f, shortWidth, shortLayout.size.height.toFloat()),
                shortLayout.getLineLeft(0),
            )
        assertNull(resolveFlightEndLayout(shortDeparture, 0, style, textMeasurer))
        assertSame(
            shortLayout,
            resolveFlightEndLayout(
                shortDeparture,
                shortWidth.roundToInt() + 16,
                style,
                textMeasurer,
            ),
        )

        val multiLayout =
            textMeasurer.measure(
                AnnotatedString(
                    "Fly from the composer into a narrower bubble and wrap onto additional lines",
                ),
                sourceStyle,
                constraints = Constraints(maxWidth = 320),
            )
        val multiDeparture =
            Departure(multiLayout, Rect(0f, 0f, 320f, multiLayout.size.height.toFloat()), 0f)
        assertSame(multiLayout, resolveFlightEndLayout(multiDeparture, 320, style, textMeasurer))

        val narrowed =
            checkNotNull(resolveFlightEndLayout(multiDeparture, 140, style, textMeasurer))
        assertNotSame(multiLayout, narrowed)
        assertTrue(
            "expected narrower bubble to wrap: ${multiLayout.lineCount} -> ${narrowed.lineCount}",
            narrowed.lineCount > multiLayout.lineCount,
        )
        assertEquals(140, narrowed.layoutInput.constraints.maxWidth)
    }

    @Test
    fun sendFlightOverlayReflowsMultiLineWrapChangeAndHandlesSameWrapAndUnclaimed() {
        val motion = SendMotion()
        val multiPrompt =
            "Fly from the wider composer to a narrower bubble so line breaks change mid flight"
        var prompt by mutableStateOf(multiPrompt)
        var sourceLayout: TextLayoutResult? = null
        var showBubble by mutableStateOf(false)
        compose.setContent {
            OkouTheme {
                Box(Modifier.size(320.dp, 240.dp).background(Color.White).testTag("stage")) {
                    if (showBubble) {
                        Box(
                            Modifier.align(Alignment.TopEnd)
                                .width(160.dp)
                                .sendDestination(motion, "msg-1"),
                        ) {
                            Text(
                                prompt,
                                Modifier.padding(UserBubbleInset),
                                style = MaterialTheme.typography.userMessageBody,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Box(
                        Modifier.align(Alignment.BottomStart)
                            .width(280.dp)
                            .sendSource(motion, expansion = { 0f }, text = { sourceLayout }),
                    ) {
                        Text(
                            prompt,
                            style =
                                MaterialTheme.typography.userMessageBody.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                            onTextLayout = { sourceLayout = it },
                        )
                    }
                    SendFlightOverlay(motion)
                }
            }
        }
        compose.waitForIdle()
        assertNotNull(sourceLayout)

        // Multi-line wrap-change path reflows in Layout phase without leaking semantics.
        var sawMidFlight = false
        compose.runWithManualClock {
            compose.runOnIdle {
                motion.takeOff(plainText = true, opensConversation = false)
                assertTrue(motion.claim("msg-1"))
                showBubble = true
            }
            repeat(4) {
                if (motion.flight?.bubble == null) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                }
            }
            val active = checkNotNull(motion.flight)
            assertNotNull(active.bubble)
            assertTrue("expected bubble width to be recorded", active.bubbleWidthPx > 0)
            compose.runOnIdle { motion.begin(0f) { 0f } }
            repeat(24) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                if (!sawMidFlight && motion.flight != null && motion.fraction in 0.2f..0.8f) {
                    assertEquals(
                        "reflow overlay must not add merged text semantics",
                        2,
                        compose.onAllNodes(hasText(multiPrompt)).fetchSemanticsNodes().size,
                    )
                    val pixels = compose.onNodeWithTag("stage").captureToImage().toPixelMap()
                    var nonWhite = 0
                    for (y in 0 until pixels.height step 4) {
                        for (x in 0 until pixels.width step 4) {
                            if (pixels[x, y] != Color.White) nonWhite++
                        }
                    }
                    assertTrue("expected reflow overlay bubble and text mid-flight", nonWhite > 20)
                    sawMidFlight = true
                }
            }
        }
        assertTrue("expected to observe mid-flight reflow frame", sawMidFlight)
        assertNull(motion.flight)
        assertEquals(1f, motion.fraction, 0.001f)

        // Single-line same-wrap fast path renders statically without reflowing.
        compose.runOnIdle {
            showBubble = false
            prompt = "Hi there"
        }
        compose.waitForIdle()
        var sawFastPath = false
        compose.runWithManualClock {
            compose.runOnIdle {
                motion.takeOff(plainText = true, opensConversation = false)
                assertTrue(motion.claim("msg-1"))
                showBubble = true
            }
            repeat(4) {
                if (motion.flight?.bubble == null) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                }
            }
            assertNotNull(motion.flight?.bubble)
            compose.runOnIdle { motion.begin(0f) { 0f } }
            repeat(24) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                if (!sawFastPath && motion.flight != null && motion.fraction in 0.2f..0.8f) {
                    val pixels = compose.onNodeWithTag("stage").captureToImage().toPixelMap()
                    var nonWhite = 0
                    for (y in 0 until pixels.height step 4) {
                        for (x in 0 until pixels.width step 4) {
                            if (pixels[x, y] != Color.White) nonWhite++
                        }
                    }
                    assertTrue("expected fast-path overlay pixels mid-flight", nonWhite > 20)
                    sawFastPath = true
                }
            }
        }
        assertTrue("expected to observe fast-path mid-flight frame", sawFastPath)
        assertNull(motion.flight)
        assertEquals(1f, motion.fraction, 0.001f)

        // Unclaimed (queued) send fades out in place with end == null and completes cleanly.
        compose.runOnIdle { showBubble = false }
        compose.waitForIdle()
        compose.runWithManualClock {
            compose.runOnIdle { motion.takeOff(plainText = true, opensConversation = false) }
            repeat(30) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
        }
        assertNull(motion.flight)
        assertEquals(1f, motion.fraction, 0.001f)
    }

    @Test
    fun glideToAvoidsPreComposingOffViewportRowsAndGlidesMonotonicallyAcrossVariableHeights() {
        val composedIndices = mutableSetOf<Int>()
        lateinit var state: LazyListState
        lateinit var scope: CoroutineScope
        var endSpacerPx = 0
        compose.setContent {
            OkouTheme {
                state = rememberLazyListState()
                scope = rememberCoroutineScope()
                endSpacerPx = with(LocalDensity.current) { 16.dp.roundToPx() }
                LazyColumn(
                    Modifier.width(320.dp).height(300.dp),
                    state = state,
                    reverseLayout = true,
                    verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Top),
                ) {
                    items(16, key = { it }) { index ->
                        composedIndices += index
                        val rowHeight =
                            when {
                                index == 0 -> 16.dp
                                index % 2 == 0 -> 220.dp
                                else -> 90.dp
                            }
                        Box(Modifier.fillMaxWidth().height(rowHeight))
                    }
                }
            }
        }
        compose.runOnIdle { scope.launch { state.scrollToItem(6) } }
        compose.waitForIdle()
        assertEquals(6, state.firstVisibleItemIndex)

        composedIndices.clear()
        composedIndices += state.layoutInfo.visibleItemsInfo.map { it.index }
        assertFalse(0 in composedIndices)
        assertFalse(1 in composedIndices)

        val positions = mutableListOf<Pair<Int, Int>>()
        var glideDone = false
        compose.runWithManualClock {
            val job = scope.launch {
                state.glideTo(0) { if (it == 0) endSpacerPx else null }
                glideDone = true
            }
            compose.mainClock.advanceTimeByFrame()
            assertFalse(
                "off-viewport row 0 must not be synchronously composed before glide starts",
                0 in composedIndices,
            )
            assertFalse(
                "off-viewport row 1 must not be synchronously composed before glide starts",
                1 in composedIndices,
            )
            positions += state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
            repeat(24) {
                compose.mainClock.advanceTimeByFrame()
                positions += state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
            }
            assertTrue("expected glideTo job to finish", job.isCompleted)
        }
        assertTrue(glideDone)
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
        assertTrue("expected smooth multi-frame glide: $positions", positions.distinct().size > 5)
        for ((before, after) in positions.zipWithNext()) {
            assertTrue(
                "expected monotonic scroll toward 0: $before -> $after in $positions",
                after.first < before.first ||
                    (after.first == before.first && after.second <= before.second),
            )
        }
    }

    @Test
    fun glideToFromBeyondGlidingRowsTeleportsCloseThenGlidesMonotonically() {
        lateinit var state: LazyListState
        lateinit var scope: CoroutineScope
        var endSpacerPx = 0
        compose.setContent {
            OkouTheme {
                state = rememberLazyListState()
                scope = rememberCoroutineScope()
                endSpacerPx = with(LocalDensity.current) { 16.dp.roundToPx() }
                LazyColumn(
                    Modifier.width(320.dp).height(300.dp),
                    state = state,
                    reverseLayout = true,
                    verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Top),
                ) {
                    items(20, key = { it }) { index ->
                        Box(Modifier.fillMaxWidth().height(if (index == 0) 16.dp else 100.dp))
                    }
                }
            }
        }
        compose.runOnIdle { scope.launch { state.scrollToItem(16) } }
        compose.waitForIdle()
        assertEquals(16, state.firstVisibleItemIndex)

        val positions = mutableListOf<Pair<Int, Int>>()
        compose.runWithManualClock {
            val job = scope.launch { state.glideTo(0) { if (it == 0) endSpacerPx else null } }
            compose.mainClock.advanceTimeByFrame()
            assertTrue(
                "expected teleport close to end from row 16, got ${state.firstVisibleItemIndex}",
                state.firstVisibleItemIndex in 1..8,
            )
            positions += state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
            repeat(24) {
                compose.mainClock.advanceTimeByFrame()
                positions += state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
            }
            assertTrue(job.isCompleted)
        }
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
        assertTrue(
            "expected multi-frame glide after teleport: $positions",
            positions.distinct().size > 5,
        )
        for ((before, after) in positions.zipWithNext()) {
            assertTrue(
                "expected monotonic scroll after teleport: $before -> $after",
                after.first < before.first ||
                    (after.first == before.first && after.second <= before.second),
            )
        }
    }

    @Test
    fun estimateScrollToAndGlideToAreNoOpsOnShortTopAlignedReverseList() {
        lateinit var state: LazyListState
        lateinit var scope: CoroutineScope
        compose.setContent {
            OkouTheme {
                state = rememberLazyListState()
                scope = rememberCoroutineScope()
                LazyColumn(
                    Modifier.width(320.dp).height(400.dp),
                    state = state,
                    reverseLayout = true,
                    verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Top),
                ) {
                    items(2, key = { it }) { index ->
                        Box(Modifier.fillMaxWidth().height(if (index == 0) 16.dp else 40.dp))
                    }
                }
            }
        }
        compose.waitForIdle()
        val endItem = state.layoutInfo.visibleItemsInfo.first { it.index == 0 }
        assertTrue(
            "short top-aligned reverse list places index 0 at positive offset",
            endItem.offset > 0,
        )
        assertEquals(0f, state.estimateScrollTo(0), 0.01f)
        assertEquals(0f, state.estimateScrollTo(1), 0.01f)

        compose.runOnIdle { scope.launch { state.glideTo(0) } }
        compose.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun moveWithSendUsesKnownEndSpacerWithoutPreScrollAndStopsOnUserScroll() {
        val motion = SendMotion()
        val composedIndices = mutableSetOf<Int>()
        lateinit var state: LazyListState
        lateinit var scope: CoroutineScope
        var endSpacerPx = 0
        compose.setContent {
            OkouTheme {
                state = rememberLazyListState()
                scope = rememberCoroutineScope()
                endSpacerPx = with(LocalDensity.current) { 16.dp.roundToPx() }
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(
                        Modifier.width(320.dp).height(300.dp),
                        state = state,
                        reverseLayout = true,
                        verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Top),
                    ) {
                        items(10, key = { it }) { index ->
                            composedIndices += index
                            Box(Modifier.fillMaxWidth().height(if (index == 0) 16.dp else 120.dp))
                        }
                    }
                    SendFlightOverlay(motion)
                }
            }
        }
        compose.runOnIdle { state.requestScrollToItem(2, -endSpacerPx) }
        compose.waitForIdle()
        assertEquals(1, state.firstVisibleItemIndex)
        val expectedTravel = (state.firstVisibleItemScrollOffset + endSpacerPx).toFloat()

        composedIndices.clear()
        composedIndices += state.layoutInfo.visibleItemsInfo.map { it.index }
        assertFalse(0 in composedIndices)

        compose.runWithManualClock {
            motion.takeOff(plainText = false, opensConversation = false)
            assertTrue(motion.claim("send-1"))
            val job = scope.launch {
                state.moveWithSend(motion) { if (it == 0) endSpacerPx else null }
            }
            compose.mainClock.advanceTimeByFrame()
            assertFalse(
                "row 0 must not be pre-composed synchronously on send",
                0 in composedIndices,
            )
            assertEquals(expectedTravel, motion.remainingScroll, 1f)
            repeat(30) { compose.mainClock.advanceTimeByFrame() }
            assertTrue(job.isCompleted)
        }
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
        assertNull(motion.flight)

        // Competing user scroll cancels moveWithSend and prevents post-flight snap to 0.
        compose.runOnIdle { state.requestScrollToItem(2, -endSpacerPx) }
        compose.waitForIdle()
        compose.runWithManualClock {
            motion.takeOff(plainText = false, opensConversation = false)
            assertTrue(motion.claim("send-2"))
            scope.launch { state.moveWithSend(motion) { if (it == 0) endSpacerPx else null } }
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
            scope.launch { state.scroll { scrollBy(40f) } }
            repeat(30) { compose.mainClock.advanceTimeByFrame() }
        }
        assertFalse(motion.movesList)
        assertEquals(0f, motion.remainingScroll, 0.01f)
        assertTrue(
            "interrupted send must not snap list back to 0",
            state.firstVisibleItemIndex != 0 || state.firstVisibleItemScrollOffset != 0,
        )
    }
}
