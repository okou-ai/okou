package ai.okou.android.chat

import ai.okou.android.CoreUiContentFixture
import ai.okou.android.drawFrame
import ai.okou.android.setOkouContent
import ai.okou.android.updateAndSettle
import ai.okou.android.withManualClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SendMotionTest : CoreUiContentFixture() {

    @Test
    fun upperSurfaceNarrowsToAConnectionThenLeavesClearSpaceAboveTheComposer() {
        var fraction by mutableFloatStateOf(0f)
        compose.setOkouContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                val path = remember { Path() }
                Canvas(Modifier.size(320.dp, 208.dp).background(Color.White).testTag("surface")) {
                    val start = Rect(28f, 84f, 128f, 136f)
                    val end = Rect(200f, 18f, 300f, 70f)
                    val frame = sendFrame(start, end, fraction, grows = false)
                    val card = Rect(24f, 112f, 296f, 208f)
                    drawRect(Color.Black, card.topLeft, card.size)
                    drawSendBubble(Color.Black, frame, start, card, fraction, path)
                }
            }
        }
        fun pixels() = compose.onNodeWithTag("surface").captureToImage().toPixelMap()
        // The upper edge starts at the width of the open card, well beyond the short text.
        assertEquals(Color.Black, pixels()[240, 100])
        compose.updateAndSettle { fraction = 0.6f }
        val joined = pixels()
        assertEquals(Color.Black, joined[140, 104])
        assertEquals(Color.White, joined[100, 104])
        compose.updateAndSettle { fraction = 0.8f }
        val separated = pixels()
        assertTrue((0 until separated.width).all { separated[it, 97] == Color.White })
        compose.updateAndSettle { fraction = 1f }
        val landed = pixels()
        assertEquals(Color.Black, landed[250, 44])
        assertEquals(Color.White, landed[140, 44])
    }

    @Test
    fun singleLineSendLiftsTheVisibleEndOfTheDraft() = checkSingleLineSend(LayoutDirection.Ltr)

    @Test fun singleLineSendUsesTheFieldsReadingEdge() = checkSingleLineSend(LayoutDirection.Rtl)

    private fun checkSingleLineSend(direction: LayoutDirection) {
        val motion = SendMotion()
        val revision = mutableIntStateOf(0)
        var layout: () -> TextLayoutResult? = { null }
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f),
                LocalLayoutDirection provides direction,
            ) {
                Box(
                    Modifier.requiredSize(320.dp, 120.dp).background(Color.White).testTag("stage"),
                ) {
                    if (motion.flight?.messageId != null) {
                        Box(Modifier.size(188.dp, 88.dp).sendDestination(motion, "sent"))
                    }
                    // In either layout direction only the final word is visible, on the right.
                    val scroll =
                        rememberScrollState(
                            if (direction == LayoutDirection.Ltr) Int.MAX_VALUE else 0,
                        )
                    BasicTextField(
                        state = rememberTextFieldState("W".repeat(30) + " ".repeat(40) + "End"),
                        modifier = Modifier.align(Alignment.Center).width(100.dp),
                        lineLimits = TextFieldLineLimits.SingleLine,
                        scrollState = scroll,
                        textStyle = MaterialTheme.typography.userMessageBody,
                        onTextLayout = { layout = it },
                        decorator = { editor ->
                            Box(Modifier.sendSource(motion, revision, scroll) { layout() }) {
                                editor()
                            }
                        },
                    )
                    SendFlightOverlay(motion)
                }
            }
        }
        fun inkBounds(): IntRange {
            val pixels = compose.onNodeWithTag("stage").captureToImage().toPixelMap()
            val center = pixels.width / 2
            fun hasInk(x: Int) = (0 until pixels.height).any { y -> pixels[x, y].red < 0.5f }
            val columns = 0 until pixels.width
            val first = columns.firstOrNull(::hasInk) ?: return IntRange.EMPTY
            return (first - center)..(columns.last(::hasInk) - center)
        }
        val before = inkBounds()
        // Only the suffix is visible in the right half of the centered 100 px editor.
        assertTrue(
            "Expected the suffix: $before",
            !before.isEmpty() && before.first >= 0 && before.last < 50,
        )
        compose.withManualClock {
            compose.runOnIdle { motion.takeOff(plainText = true, opensConversation = false) }
            compose.drawFrame()
            assertNotNull(motion.flight?.departure)
            assertEquals("before the bubble appears", before, inkBounds())
            // The bubble is wider than the viewport but narrower than the full paragraph.
            compose.runOnIdle { assertTrue(motion.claim("sent")) }
            compose.drawFrame()
            compose.drawFrame()
            assertNotNull(motion.flight?.bubble)
            assertEquals("after the bubble appears", before, inkBounds())
            // The first wrapped lines must stay visible even at the end of a long editor scroll.
            compose.runOnIdle { motion.begin(0f) { 0f } }
            compose.mainClock.advanceTimeUntil { motion.fraction >= 0.4f }
            assertFalse("empty bubble during reflow", inkBounds().isEmpty())
        }
    }

    @Test
    fun rtlLinesKeepTheirRightEdgeWhenTheBubbleHasSpaceOnTheLeft() {
        // One word fits per line in both widths. The two right edges coincide throughout.
        val word = "W".repeat(11)
        checkTextHandoff("$word $word", LayoutDirection.Rtl) { before, moving, landed ->
            assertEquals(before.right, moving.right)
            assertEquals(before.right, landed.right)
        }
    }

    @Test
    fun singleLineEditorRestoresExplicitLineBreaksBeforeLanding() {
        checkTextHandoff("x\nx\nxxxxx", LayoutDirection.Ltr) { before, moving, landed ->
            // All three lines must already be visible while the real message is still hidden.
            assertTrue(landed.height > 2 * before.height)
            assertEquals(landed.height.toFloat(), moving.height.toFloat(), 1f)
        }
    }

    private fun checkTextHandoff(
        draft: String,
        direction: LayoutDirection,
        check: (IntRect, IntRect, IntRect) -> Unit,
    ) {
        val motion = SendMotion()
        val revision = mutableIntStateOf(0)
        var source: TextLayoutResult? = null
        var sent by mutableStateOf(false)
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f),
                LocalLayoutDirection provides direction,
            ) {
                Box(Modifier.size(320.dp, 200.dp).background(Color.White).testTag("stage")) {
                    val modifier =
                        if (sent) {
                            Modifier.width(238.dp)
                                .sendDestination(motion, "sent")
                                .padding(UserBubbleInset)
                        } else {
                            Modifier.align(Alignment.BottomStart)
                                .padding(start = UserBubbleInset)
                                .width(272.dp)
                                .sendSource(motion, revision) { source }
                        }
                    Text(
                        if (sent) draft else draft.replace('\n', ' '),
                        modifier,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.userMessageBody,
                        onTextLayout = { if (!sent) source = it },
                    )
                    SendFlightOverlay(motion)
                }
            }
        }
        fun inkBounds(): IntRect {
            val pixels = compose.onNodeWithTag("stage").captureToImage().toPixelMap()
            val columns = 0 until pixels.width
            val rows = 0 until pixels.height
            fun column(x: Int) = rows.any { y -> pixels[x, y].red < 0.5f }
            fun row(y: Int) = columns.any { x -> pixels[x, y].red < 0.5f }
            return IntRect(
                columns.first(::column),
                rows.first(::row),
                columns.last(::column) + 1,
                rows.last(::row) + 1,
            )
        }
        val before = inkBounds()
        lateinit var moving: IntRect
        compose.withManualClock {
            compose.runOnIdle {
                motion.takeOff(plainText = true, opensConversation = false, singleLineDraft = draft)
                assertTrue(motion.claim("sent"))
                sent = true
            }
            compose.drawFrame()
            compose.runOnIdle { motion.begin(0f) { 0f } }
            compose.mainClock.advanceTimeUntil { motion.fraction >= 0.7f }
            assertNotNull(motion.flight)
            moving = inkBounds()
        }
        compose.waitForIdle()
        check(before, moving, inkBounds())
    }

    @Test
    fun landingOnlyReflowsLinesThatNeedIntermediateWidths() {
        var measurer: TextMeasurer? = null
        var landingStyle: TextStyle? = null
        compose.setOkouContent {
            measurer = rememberTextMeasurer(cacheSize = 1)
            landingStyle = MaterialTheme.typography.userMessageBody
        }
        compose.waitForIdle()
        val textMeasurer = checkNotNull(measurer)
        val style = checkNotNull(landingStyle)
        val sourceStyle = style.copy(color = Color.Black)
        val revision = mutableIntStateOf(0)

        val annotatedString = AnnotatedString("Hi there")
        val shortLayout =
            textMeasurer.measure(
                annotatedString,
                sourceStyle,
                constraints = Constraints(maxWidth = 300),
            )
        val shortWidth = shortLayout.getLineRight(0) - shortLayout.getLineLeft(0)
        val bounds = Rect(0f, 0f, shortWidth, shortLayout.size.height.toFloat())
        val shortDeparture = Departure(shortLayout, bounds, revision)
        val endTextWidthPx = shortWidth.roundToInt() + 16
        val short = FlightLanding(shortDeparture, endTextWidthPx, style, textMeasurer)
        assertSame(shortLayout, short.text)
        assertEquals(FlightLanding.Lines.Keep, short.lines)

        val multiLayout =
            textMeasurer.measure(
                AnnotatedString(
                    "Fly from the composer into a narrower bubble and wrap onto additional lines",
                ),
                sourceStyle,
                constraints = Constraints(maxWidth = 320),
            )
        val multiDeparture =
            Departure(multiLayout, Rect(0f, 0f, 320f, multiLayout.size.height.toFloat()), revision)
        assertSame(multiLayout, FlightLanding(multiDeparture, 320, style, textMeasurer).text)

        val landing = FlightLanding(multiDeparture, 140, style, textMeasurer)
        assertEquals(FlightLanding.Lines.Reflow, landing.lines)
        val narrowed = landing.text
        assertNotSame(multiLayout, narrowed)
        val message =
            "expected narrower bubble to wrap: ${multiLayout.lineCount} -> ${narrowed.lineCount}"
        assertTrue(message, narrowed.lineCount > multiLayout.lineCount)
        assertEquals(140, narrowed.layoutInput.constraints.maxWidth)

        val line = textMeasurer.measure(multiLayout.layoutInput.text, sourceStyle, softWrap = false)
        val viewport = Rect(0f, 0f, 160f, line.size.height.toFloat())
        val clipped = Departure(line, viewport, revision, scrollX = line.size.width - 160)
        for (width in listOf(160, 240)) {
            val opening = FlightLanding(clipped, width, style, textMeasurer)
            assertTrue(opening.text.lineCount > 1)
            assertEquals(FlightLanding.Lines.Reveal, opening.lines)
        }
        assertEquals(
            FlightLanding.Lines.Reflow,
            FlightLanding(clipped, 140, style, textMeasurer).lines,
        )
    }

    @Test
    fun reflowHidesOverlaySemanticsAndUnclaimedSendsFinish() {
        val motion = SendMotion()
        val prompt =
            "Fly from the wider composer to a narrower bubble so line breaks change mid flight"
        val revision = mutableIntStateOf(0)
        var layout: TextLayoutResult? = null
        compose.setOkouContent {
            Box(Modifier.size(320.dp, 240.dp)) {
                val style = MaterialTheme.typography.userMessageBody
                Text(
                    prompt,
                    Modifier.align(Alignment.BottomStart).width(280.dp).sendSource(
                        motion,
                        revision,
                    ) {
                        layout
                    },
                    style = style,
                    onTextLayout = { layout = it },
                )
                if (motion.flight?.messageId != null) {
                    Text(
                        prompt,
                        Modifier.width(160.dp)
                            .sendDestination(motion, "sent")
                            .padding(UserBubbleInset),
                        style = style,
                    )
                }
                SendFlightOverlay(motion)
            }
        }
        compose.withManualClock {
            compose.runOnIdle {
                motion.takeOff(plainText = true, opensConversation = false)
                assertTrue(motion.claim("sent"))
            }
            val flight = checkNotNull(motion.flight)
            assertNotNull(flight.departure)
            // Wait for onPlaced within the same-page send's six-frame startup window.
            repeat(4) { if (flight.bubbleWidthPx == 0) compose.drawFrame() }
            assertTrue("Expected a laid-out destination", flight.bubbleWidthPx > 0)
            compose.runOnIdle { motion.begin(0f) { 0f } }
            compose.mainClock.advanceTimeUntil { motion.fraction >= 0.4f }
            assertNotNull(motion.flight)
            // Only the editor and destination have text semantics during reflow.
            compose.onAllNodes(hasText(prompt)).assertCountEquals(2)
        }
        compose.waitForIdle()
        assertNull(motion.flight)
        compose.updateAndSettle { motion.takeOff(plainText = true, opensConversation = false) }
        assertNull(motion.flight)
        assertEquals(1f, motion.fraction, 0.001f)
    }

    private lateinit var state: LazyListState
    private lateinit var scope: CoroutineScope
    private var endSpacerPx = 0

    private fun showReverseList(count: Int, height: Dp = 300.dp, rowHeight: (Int) -> Dp) =
        compose.setOkouContent {
            state = rememberLazyListState()
            scope = rememberCoroutineScope()
            endSpacerPx = with(LocalDensity.current) { 16.dp.roundToPx() }
            LazyColumn(
                Modifier.width(320.dp).height(height),
                state = state,
                reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Top),
            ) {
                items(count, key = { it }) { Box(Modifier.fillMaxWidth().height(rowHeight(it))) }
            }
        }

    private fun scrollTo(index: Int) {
        compose.updateAndSettle { scope.launch { state.scrollToItem(index) } }
        assertEquals(index, state.firstVisibleItemIndex)
    }

    private fun captureGlide(positions: MutableList<Pair<Int, Int>>) {
        positions += state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
        repeat(24) {
            compose.mainClock.advanceTimeByFrame()
            positions += state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
        }
    }

    @Test
    fun glideToAvoidsPreComposingOffViewportRowsAndGlidesMonotonicallyAcrossVariableHeights() {
        val composedIndices = mutableSetOf<Int>()
        showReverseList(count = 16) { index ->
            composedIndices += index
            when {
                index == 0 -> 16.dp
                index % 2 == 0 -> 220.dp
                else -> 90.dp
            }
        }
        scrollTo(6)

        composedIndices.clear()
        composedIndices += state.layoutInfo.visibleItemsInfo.map { it.index }
        assertFalse(0 in composedIndices)
        assertFalse(1 in composedIndices)

        val positions = mutableListOf<Pair<Int, Int>>()
        var glideDone = false
        compose.withManualClock {
            val job = scope.launch {
                state.glideTo(0) { if (it == 0) endSpacerPx else null }
                glideDone = true
            }
            compose.mainClock.advanceTimeByFrame()
            val message =
                "off-viewport row 0 must not be synchronously composed before glide starts"
            assertFalse(message, 0 in composedIndices)
            val reason = "off-viewport row 1 must not be synchronously composed before glide starts"
            assertFalse(reason, 1 in composedIndices)
            captureGlide(positions)
            assertTrue("expected glideTo job to finish", job.isCompleted)
        }
        assertTrue(glideDone)
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
        assertTrue("expected smooth multi-frame glide: $positions", positions.distinct().size > 5)
        for ((before, after) in positions.zipWithNext()) assertTrue(
            "expected monotonic scroll toward 0: $before -> $after in $positions",
            after.first < before.first ||
                (after.first == before.first && after.second <= before.second),
        )
    }

    @Test
    fun glideToFromBeyondGlidingRowsTeleportsCloseThenGlidesMonotonically() {
        showReverseList(count = 20) { index -> if (index == 0) 16.dp else 100.dp }
        scrollTo(16)

        val positions = mutableListOf<Pair<Int, Int>>()
        compose.withManualClock {
            val job = scope.launch { state.glideTo(0) { if (it == 0) endSpacerPx else null } }
            compose.mainClock.advanceTimeByFrame()
            val message =
                "expected teleport close to end from row 16, got ${state.firstVisibleItemIndex}"
            assertTrue(message, state.firstVisibleItemIndex in 1..8)
            captureGlide(positions)
            assertTrue(job.isCompleted)
        }
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
        val diagnostic = "expected multi-frame glide after teleport: $positions"
        assertTrue(diagnostic, positions.distinct().size > 5)
        for ((before, after) in positions.zipWithNext()) assertTrue(
            "expected monotonic scroll after teleport: $before -> $after",
            after.first < before.first ||
                (after.first == before.first && after.second <= before.second),
        )
    }

    @Test
    fun estimateScrollToAndGlideToAreNoOpsOnShortTopAlignedReverseList() {
        showReverseList(count = 2, height = 400.dp) { if (it == 0) 16.dp else 40.dp }
        compose.waitForIdle()
        val endItem = state.layoutInfo.visibleItemsInfo.first { it.index == 0 }
        val diagnostic = "short top-aligned reverse list places index 0 at positive offset"
        assertTrue(diagnostic, endItem.offset > 0)
        assertEquals(0f, state.estimateScrollTo(0), 0.01f)
        assertEquals(0f, state.estimateScrollTo(1), 0.01f)

        compose.updateAndSettle { scope.launch { state.glideTo(0) } }
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun moveWithSendUsesKnownEndSpacerWithoutPreScrollAndStopsOnUserScroll() {
        val motion = SendMotion()
        val composedIndices = mutableSetOf<Int>()
        compose.setOkouContent {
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
        compose.updateAndSettle { state.requestScrollToItem(2, -endSpacerPx) }
        assertEquals(1, state.firstVisibleItemIndex)
        val expectedTravel = (state.firstVisibleItemScrollOffset + endSpacerPx).toFloat()

        composedIndices.clear()
        composedIndices += state.layoutInfo.visibleItemsInfo.map { it.index }
        assertFalse(0 in composedIndices)

        compose.withManualClock {
            motion.takeOff(plainText = false, opensConversation = false)
            assertTrue(motion.claim("send-1"))
            val job = scope.launch {
                state.moveWithSend(motion) { if (it == 0) endSpacerPx else null }
            }
            compose.mainClock.advanceTimeByFrame()
            val diagnostic = "row 0 must not be pre-composed synchronously on send"
            assertFalse(diagnostic, 0 in composedIndices)
            assertEquals(expectedTravel, motion.remainingScroll, 1f)
            repeat(30) { compose.mainClock.advanceTimeByFrame() }
            assertTrue(job.isCompleted)
        }
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
        assertNull(motion.flight)

        // Competing user scroll cancels moveWithSend and prevents post-flight snap to 0.
        compose.updateAndSettle { state.requestScrollToItem(2, -endSpacerPx) }
        compose.withManualClock {
            motion.takeOff(plainText = false, opensConversation = false)
            assertTrue(motion.claim("send-2"))
            scope.launch { state.moveWithSend(motion) { if (it == 0) endSpacerPx else null } }
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
            scope.launch { state.scroll { scrollBy(40f) } }
            repeat(30) { compose.mainClock.advanceTimeByFrame() }
        }
        assertFalse(motion.movesList)
        assertEquals(0f, motion.remainingScroll, 0.01f)
        val scrolled = state.firstVisibleItemIndex != 0 || state.firstVisibleItemScrollOffset != 0
        assertTrue("interrupted send must not snap list back to 0", scrolled)
    }
}
