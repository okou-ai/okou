package ai.okou.android.chat

import ai.okou.android.CoreUiContentFixture
import ai.okou.android.drawFrame
import ai.okou.android.setOkouContent
import ai.okou.android.updateAndSettle
import ai.okou.android.withManualClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalDensity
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
