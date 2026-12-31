package ai.okou.android.chat

import ai.okou.android.CoreUiContentFixture
import ai.okou.android.drawFrame
import ai.okou.android.setOkouContent
import ai.okou.android.updateAndSettle
import ai.okou.android.withManualClock
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SendMotionTest : CoreUiContentFixture() {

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
    private val measured = mutableMapOf<Int, Int>()

    private fun showReverseList(count: Int, height: Dp = 300.dp, rowHeight: (Int) -> Dp) =
        compose.setOkouContent {
            state = rememberLazyListState()
            scope = rememberCoroutineScope()
            LazyColumn(
                Modifier.width(320.dp).height(height),
                state = state,
                reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Top),
            ) {
                items(count, key = { it }) { index ->
                    Box(
                        Modifier.fillMaxWidth()
                            .layout { measurable, constraints ->
                                val row = measurable.measure(constraints)
                                measured[index] = row.height
                                layout(row.width, row.height) { row.place(0, 0) }
                            }
                            .height(rowHeight(index)),
                    )
                }
            }
        }

    @Test
    fun farGlideSkipsHiddenRowsButMeasuresTheEnteringRowBeforeMovement() {
        // Five rows span one screen. Row four enters on the first moving frame.
        showReverseList(count = 40, height = 320.dp) { 64.dp }
        val recent = compose.runOnIdle { measured.filterKeys { it <= 4 } }
        compose.updateAndSettle { scope.launch { state.scrollToItem(24) } }
        compose.withManualClock {
            compose.runOnIdle {
                measured.clear()
                scope.launch(start = CoroutineStart.UNDISPATCHED) { state.glideTo(0, recent::get) }
                assertEquals(5, state.firstVisibleItemIndex)
                assertEquals(0, state.firstVisibleItemScrollOffset)
                assertTrue(
                    "Initial layout measured ${measured.keys}",
                    measured.keys.none { it < 4 },
                )
                measured.clear()
            }
            compose.mainClock.advanceTimeUntil { state.firstVisibleItemIndex < 5 }
            compose.runOnIdle {
                assertEquals(4, state.firstVisibleItemIndex)
                assertFalse("First movement measured ${measured.keys}", 4 in measured)
            }
        }
        compose.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun farGlideDoesNotUseATallReplyAsTheHeightOfAnUnmeasuredRow() {
        // Only the first five heights are cached. Row five sits between them and a long reply.
        showReverseList(count = 40) { if (it == 6) 16_000.dp else 48.dp }
        val recent = compose.runOnIdle { measured.filterKeys { it <= 4 } }
        compose.updateAndSettle { scope.launch { state.scrollToItem(24) } }
        compose.withManualClock {
            compose.runOnIdle {
                measured.clear()
                scope.launch(start = CoroutineStart.UNDISPATCHED) { state.glideTo(0, recent::get) }
                assertEquals(6, state.firstVisibleItemIndex)
                assertFalse("Initial layout measured ${measured.keys}", 3 in measured)
                measured.clear()
            }
            compose.mainClock.advanceTimeUntil { state.firstVisibleItemIndex < 6 }
            compose.runOnIdle {
                assertFalse("First movement measured ${measured.keys}", 3 in measured)
                assertEquals(5, state.firstVisibleItemIndex)
            }
        }
        compose.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun farGlideKeepsItsPaceAsShortRowsEnterBesideALongReply() {
        checkGlidePastReply(initialHeight = 1300.dp)
    }

    @Test
    fun farGlideKeepsItsPaceWhenTheVisibleReplyGrowsAfterPositioning() {
        checkGlidePastReply(initialHeight = 36.dp)
    }

    private fun checkGlidePastReply(initialHeight: Dp) {
        var replyHeight by mutableStateOf(initialHeight)
        showReverseList(count = 40, height = 480.dp) { if (it == 13) replyHeight else 36.dp }
        val recent = compose.runOnIdle { measured.filterKeys { it <= 4 } }
        compose.updateAndSettle { scope.launch { state.scrollToItem(24) } }
        compose.withManualClock {
            compose.runOnIdle {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { state.glideTo(0, recent::get) }
                assertEquals(13, state.firstVisibleItemIndex)
                // Whether already tall or growing away from the destination, the visible reply
                // should not set the pace for the unmeasured short rows.
                replyHeight = 1300.dp
            }
            // Halfway through the glide we should still have about half a screen left.
            compose.mainClock.advanceTimeBy(128)
            val first = state.firstVisibleItemIndex
            assertTrue("First visible row at mid-glide: $first", first in 5..9)
        }
        compose.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun farGlideAccountsForNewRowsBeforeTheLastFrame() {
        checkGlideWithNewRows(replyHeight = 36.dp)
    }

    @Test
    fun farGlideScrollsPastANewTallReplyBeforeTheFinalFrame() {
        checkGlideWithNewRows(replyHeight = 320.dp)
    }

    private fun checkGlideWithNewRows(replyHeight: Dp) {
        var added by mutableIntStateOf(0)
        compose.setOkouContent {
            state = rememberLazyListState()
            scope = rememberCoroutineScope()
            val extra = added
            LazyColumn(Modifier.size(320.dp, 480.dp), state = state, reverseLayout = true) {
                item(key = "end") { Box(Modifier.fillMaxWidth().height(16.dp)) }
                items(40 + extra, key = { it - extra }) {
                    val height =
                        when (it - extra) {
                            -1 -> replyHeight
                            12 -> 1300.dp
                            else -> 36.dp
                        }
                    Box(Modifier.fillMaxWidth().height(height))
                }
            }
        }
        val end = compose.runOnIdle { state.layoutInfo.visibleItemsInfo.first().size }
        compose.updateAndSettle { scope.launch { state.scrollToItem(30) } }
        compose.withManualClock {
            compose.runOnIdle {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    state.glideTo(0, itemHeight = { if (it == 0) end else null })
                }
            }
            compose.mainClock.advanceTimeBy(80)
            compose.runOnIdle { added = 3 }
            // The new rows should enter during deceleration, without rushing past the long reply
            // or leaving all three rows to traverse on the final frame.
            compose.mainClock.advanceTimeBy(128)
            assertEquals(44, state.layoutInfo.totalItemsCount)
            val first = state.firstVisibleItemIndex
            assertTrue("First visible row during deceleration: $first", first in 1..3)
            // The first arriving reply should have scrolled past before the final frame.
            compose.mainClock.advanceTimeBy(48)
            val last = state.firstVisibleItemIndex
            assertTrue("First visible row before the final frame: $last", last < 3)
        }
        compose.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun farGlideTracksAGrowingReplyEvenWhenTheRowCountStaysTheSame() {
        checkGlideWithGrowingReply(320.dp)
    }

    @Test
    fun farGlideKeepsDeceleratingWhenAReplyGrowsBeyondOneScreen() {
        checkGlideWithGrowingReply(1200.dp)
    }

    private fun checkGlideWithGrowingReply(replyHeight: Dp) {
        var finished by mutableStateOf(false)
        fun endHeight() = if (finished) 12.dp else 2.dp
        showReverseList(count = 40, height = 480.dp) {
            when (it) {
                0 -> endHeight()
                1 -> if (finished) 48.dp else 40.dp
                2 -> if (finished) replyHeight else 64.dp
                else -> 36.dp
            }
        }
        compose.updateAndSettle { scope.launch { state.scrollToItem(30) } }
        compose.withManualClock {
            compose.runOnIdle {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    state.glideTo(
                        0,
                        itemHeight = {
                            if (it == 0) with(compose.density) { endHeight().roundToPx() } else null
                        },
                    )
                }
            }
            compose.mainClock.advanceTimeBy(80)
            // The status and reply change below the viewport without moving the visible keys.
            compose.runOnIdle { finished = true }
            compose.mainClock.advanceTimeBy(144)
            // A tall reply must not count a second time as the missing status row's height.
            assertEquals(2, state.firstVisibleItemIndex)
            assertTrue(state.firstVisibleItemScrollOffset > 0)
            compose.mainClock.advanceTimeBy(32)
            val first = state.firstVisibleItemIndex
            assertTrue("First visible row before the final frame: $first", first < 2)
        }
        compose.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun farGlideUsesTheRemeasuredCardHeightForMotionBesideATallReply() {
        showReverseList(count = 40) { if (it == 2) 4000.dp else 40.dp }
        compose.updateAndSettle { scope.launch { state.scrollToItem(24) } }
        compose.withManualClock {
            val start = compose.runOnIdle {
                measured.clear()
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    state.glideTo(0, itemHeight = measured::get)
                }
                assertEquals(2, state.firstVisibleItemIndex)
                state.firstVisibleItemScrollOffset
            }
            // Using the tall reply's height for the card would finish the glide in a few frames.
            compose.mainClock.advanceTimeBy(96)
            assertEquals(2, state.firstVisibleItemIndex)
            assertTrue(state.firstVisibleItemScrollOffset in 1 until start)
        }
        compose.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun farGlideMeasuresAnUnknownRowAndAlignsAfterTheTargetGrows() {
        var replyHeight by mutableStateOf(40.dp)
        showReverseList(count = 30) {
            when (it) {
                1 -> replyHeight
                3 -> 350.dp
                else -> 40.dp
            }
        }
        val recent = compose.runOnIdle { measured.filterKeys { it in 1..2 } }
        compose.updateAndSettle { scope.launch { state.scrollToItem(10) } }
        compose.withManualClock {
            compose.runOnIdle {
                measured.clear()
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    state.glideTo(1, startHeight = recent::get)
                }
                // Skip the target but keep the last known row before the gap in the initial layout.
                assertFalse("Initial layout measured ${measured.keys}", 1 in measured)
                assertTrue("Initial layout measured ${measured.keys}", 2 in measured)
                assertEquals(3, state.firstVisibleItemIndex)
                assertEquals(
                    state.layoutInfo.viewportSize.height - recent.values.sum(),
                    state.firstVisibleItemScrollOffset,
                )
            }
            compose.mainClock.advanceTimeUntil {
                state.firstVisibleItemScrollOffset < state.layoutInfo.viewportSize.height / 2
            }
            compose.runOnIdle { replyHeight = 500.dp }
            compose.drawFrame()
        }
        compose.waitForIdle()
        assertEquals(1, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
        assertTrue(measured.getValue(1) > state.layoutInfo.viewportSize.height)
    }

    @Test
    fun eightRowsAwayGlidesFromTheReadingPositionAndYieldsToUserScroll() {
        showReverseList(count = 30) { 60.dp }
        compose.updateAndSettle { scope.launch { state.scrollToItem(8) } }
        val glide = compose.withManualClock {
            val job = compose.runOnIdle {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { state.glideTo(0) }
            }
            assertEquals(8, state.firstVisibleItemIndex)
            compose.mainClock.advanceTimeUntil { state.firstVisibleItemIndex < 8 }
            compose.runOnIdle {
                scope.launch { state.scroll(MutatePriority.UserInput) { scrollBy(40f) } }
            }
            job
        }
        compose.waitForIdle()
        assertTrue(glide.isCancelled)
        assertTrue(state.canScrollBackward)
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
}
