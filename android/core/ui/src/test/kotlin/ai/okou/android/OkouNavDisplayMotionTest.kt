package ai.okou.android

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.navigationevent.NavigationEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouNavDisplayMotionTest : OkouNavDisplayFixture() {
    @Test
    fun aSecondGestureCanTakeOverWhenBackLeavesTheStackUnchanged() {
        backStack = listOf(0, 1)
        render(ignoreBack = true)
        pageNode(1).assertIsDisplayed()
        drag(progress = 0.55f)
        assertTrue(pageLeft(1) > 0f)
        withManualClock {
            applyOnIdle { backInput.backCompleted() }
            compose.drawFrame()
            assertTrue(pageLeft(1) > 0f)
            applyOnIdle { startBackDrag(0.55f, NavigationEvent.EDGE_RIGHT) }
            compose.advanceAndSettle(64)
            assertTrue(pageLeft(1) < 0f)
            assertDimmedRed(capturePixels().sample(0.94f))
            applyOnIdle { backInput.backCancelled() }
        }
        compose.waitForIdle()
        assertEquals(0f, pageLeft(1), 0.5f)
        assertEquals(listOf(0, 1), backStack)
    }

    @Test
    fun liveUnderlayPicksUpViewportAndThemeChanges() {
        renderOnPage1()
        compose.updateAndSettle { containerWidth = 399.dp }
        drag(0.9f)
        assertEquals(399f, pageUnclipped(0, unmerged = true).width.value, 0.5f)
        assertDimmedRed(capturePixels().sample(0.02f), 0.75f..1f)
        cancelBack()
        compose.updateAndSettle { primary = Color.Green }
        drag(0.9f)
        val pixel = capturePixels().sample(0.02f)
        assertTrue(pixel.green > 0.75f && pixel.red < 0.1f)
        cancelBack()
    }

    @Test
    fun reducedMotionDuringPredictiveDragClearsStaleSlideOffset() {
        renderOnPage1()
        val initial = pageUnclipped(1)
        val dragEdges = listOf(NavigationEvent.EDGE_LEFT to 1f, NavigationEvent.EDGE_RIGHT to -1f)
        for ((edge, expectedSign) in dragEdges) {
            drag(progress = 0.6f, edge = edge)
            assertEquals(
                "Expected dragged left for edge=$edge",
                initial.left.value + containerWidth.value * 0.6f * expectedSign,
                pageLeft(1),
                2f,
            )
            applyOnIdle { scale.floatValue = 0f }
            compose.waitForIdle()
            assertLeftMatchesBounds(1, expectedLeft = initial.left)
            val frame = capturePixels()
            assertEquals(Color.Blue, frame.sample(0.1f))
            assertEquals(Color.Blue, frame.sample())
            cancelBack()
            applyOnIdle { scale.floatValue = 1f }
            compose.waitForIdle()
            assertEquals(initial.left.value, pageLeft(1), 0.5f)
            assertEquals(Color.Blue, capturePixels().sample())
        }
    }
}
