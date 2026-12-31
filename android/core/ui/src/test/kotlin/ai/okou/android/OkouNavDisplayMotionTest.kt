package ai.okou.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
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
    fun touchesFollowTheIncomingPageAndAPressSurvivesSettlement() {
        val taps = mutableListOf<Int>()
        setThemedContent(registerBackInput = false) {
            OkouNavDisplay(
                backStack = backStack,
                modifier = Modifier.size(containerWidth, 240.dp).testTag(CONTAINER_TAG),
            ) { page ->
                Box(Modifier.fillMaxSize().testTag(pageTag(page))) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(0.5f).clickable { taps += page })
                }
            }
        }
        val surface = compose.onNodeWithTag(CONTAINER_TAG)
        val origin = pageLeft(0)
        fun edge() = (pageLeft(1) - origin) / containerWidth.value
        surface.performTouchInput { click(percentOffset(0.25f, 0.5f)) }
        assertEquals(listOf(0), taps)
        withManualClock {
            applyOnIdle { backStack = listOf(0, 1) }
            compose.advanceAndSettle(144)
            val start = edge()
            assertTrue(start > 0f && start < 1f)
            // The same point on page 0 moves with the quarter-width parallax.
            surface.performTouchInput { click(percentOffset(start / 4, 0.5f)) }
            assertEquals(listOf(0), taps)

            // Right of screen center, but inside the incoming page's translated left half.
            val shifted = edge()
            assertTrue(shifted > 0f && shifted < 1f)
            surface.performTouchInput { click(percentOffset((1f + shifted) / 2, 0.5f)) }
            assertEquals(listOf(0, 1), taps)

            compose.advanceAndSettle(96)
            val remaining = edge()
            assertTrue(remaining > 0f && remaining < 0.5f)
            // Press inside the overlap of the moving and final hit areas, then release at rest.
            surface.performTouchInput { down(percentOffset((remaining + 0.5f) / 2, 0.5f)) }
        }
        pageNode(0, unmerged = true).assertDoesNotExist()
        surface.performTouchInput { up() }
        assertEquals(listOf(0, 1, 1), taps)
    }

    @Test
    fun liveContentAppearsDuringTheSlideAndBackReversesBothPages() {
        render()
        val origin = pageLeft(0)
        val width = containerWidth.value
        fun assertSlide(): Float {
            val offset = pageLeft(1, unmerged = true) - origin
            assertTrue(
                "Top page should be partway across, offset=$offset",
                offset > 0f && offset < width,
            )
            assertEquals(-(width - offset) / 4, pageLeft(0, unmerged = true) - origin, 1f)
            return offset
        }
        withManualClock {
            applyOnIdle { backStack = listOf(0, 1) }
            compose.advanceAndSettle(144)
            val before = assertSlide()
            applyOnIdle { label = "First reply\nSecond line" }
            compose.drawFrames(2)
            compose.onNodeWithText("Page 1: First reply\nSecond line").assertIsDisplayed()
            val after = assertSlide()
            assertTrue(after < before)
            val pixels = capturePixels()
            val underlay = pixels.sample(0.02f)
            assertDimmedRed(underlay)
            val shadow = pixels.sample((after - 3f) / width)
            assertDimmedRed(shadow, 0.65f..(underlay.red - 0.01f))
            assertEquals(Color.Blue, pixels.sample(0.98f))

            applyOnIdle { backStack = listOf(0) }
            compose.drawFrames(5)
            assertTrue(assertSlide() > after)
        }
        compose.waitForIdle()
        assertLeftMatchesBounds(0, expectedLeft = origin.dp)
        pageNode(1, unmerged = true).assertDoesNotExist()
    }

    @Test
    fun rtlPopRevealsTheLiveUnderlayAndReducedMotionSettlesIt() {
        layoutDirection = LayoutDirection.Rtl
        renderOnPage1()
        val origin = pageLeft(1)
        withManualClock {
            applyOnIdle { backStack = listOf(0) }
            compose.advanceAndSettle(160)
            val offset = origin - pageLeft(1, unmerged = true)
            assertTrue(offset > 0f && offset < containerWidth.value)
            assertEquals((containerWidth.value - offset) / 4, pageLeft(0) - origin, 1f)
            val pixels = capturePixels()
            assertEquals(Color.Blue, pixels.sample(0.02f))
            assertDimmedRed(pixels.sample(0.98f))

            applyOnIdle { scale.floatValue = 0f }
            compose.drawFrames(2)
            assertLeftMatchesBounds(0, expectedLeft = origin.dp)
            assertEquals(Color.Red, capturePixels().sample())
        }
        pageNode(1, unmerged = true).assertDoesNotExist()
    }

    @Test
    fun standardPopAfterCancelledPreviewStartsFromRest() {
        renderOnPage1()
        val origin = pageLeft(1)
        drag(0.5f)
        assertTrue(pageLeft(1) > origin)
        cancelBack()
        assertLeftMatchesBounds(1, expectedLeft = origin.dp)

        withManualClock {
            applyOnIdle { backStack = listOf(0) }
            compose.drawFrames(PageSettleFrames)
            assertEquals(origin, pageLeft(1, unmerged = true), 0.5f)
            compose.advanceAndSettle(144)
            val offset = pageLeft(1, unmerged = true) - origin
            assertTrue(
                "Expected the top page to slide out, offset=$offset",
                offset > 0f && offset < containerWidth.value,
            )
            assertEquals(Color.Blue, capturePixels().sample(0.98f))
        }
        assertLeftMatchesBounds(0, expectedLeft = origin.dp)
    }

    @Test
    fun reversingAPushRestoresPredictiveBackOnTheReturningPage() {
        renderOnPage1()
        val origin = pageLeft(1)
        withManualClock {
            applyOnIdle { backStack = listOf(0, 1, 2) }
            compose.advanceAndSettle(160)
            assertTrue(pageLeft(1, unmerged = true) < origin)
            applyOnIdle { backStack = listOf(0, 1) }
        }
        assertLeftMatchesBounds(1, expectedLeft = origin.dp)
        pageNode(2, unmerged = true).assertDoesNotExist()
        drag(0.5f)
        assertEquals(origin + containerWidth.value / 2, pageLeft(1), 1f)
        cancelBack()
        assertLeftMatchesBounds(1, expectedLeft = origin.dp)
    }

    @Test
    fun consecutivePushesKeepTheMiddlePageBehindTheNewTop() {
        render()
        val origin = pageLeft(0)
        withManualClock {
            applyOnIdle { backStack = listOf(0, 1) }
            compose.advanceAndSettle(128)
            assertTrue(pageLeft(1) > origin)

            applyOnIdle { backStack = listOf(0, 1, 2) }
            compose.drawFrames(3)
            val edge = capturePixels().sample(0.02f)
            assertTrue(
                "Expected the blue middle page at the left edge, saw $edge",
                edge.blue > 0.75f && edge.red < 0.05f && edge.green < 0.05f,
            )
            compose.advanceAndSettle(96)
            val offset = pageLeft(2) - origin
            assertTrue(offset > 0f && offset < containerWidth.value)
            val underlay = pageLeft(1, unmerged = true) - origin
            assertEquals(-(containerWidth.value - offset) / 4, underlay, 1f)
        }
        assertLeftMatchesBounds(2, expectedLeft = origin.dp)
    }

    @Test
    fun consecutivePopsKeepTheMiddlePageOverTheReturningPage() {
        backStack = listOf(0, 1, 2)
        render()
        val origin = pageLeft(2)
        withManualClock {
            applyOnIdle { backStack = listOf(0, 1) }
            compose.advanceAndSettle(128)
            assertTrue(pageLeft(1) < origin)

            applyOnIdle { backStack = listOf(0) }
            compose.drawFrames(3)
            assertEquals(Color.Blue, capturePixels().sample(0.98f))
            compose.advanceAndSettle(96)
            val offset = pageLeft(1, unmerged = true) - origin
            assertTrue(offset > 0f && offset < containerWidth.value)
            assertEquals(-(containerWidth.value - offset) / 4, pageLeft(0) - origin, 1f)
        }
        assertLeftMatchesBounds(0, expectedLeft = origin.dp)
    }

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
