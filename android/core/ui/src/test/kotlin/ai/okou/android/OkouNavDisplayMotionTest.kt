package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
    fun standardPushAndPopSlideFullWidthWithUnderlayParallaxAndScrimAcrossWidths() {
        render()
        pageNode(0).assertIsDisplayed()
        fun checkSlide(width: Float): Float = withManualClock {
            val start = pageLeft(0)
            navigateAndAwait(0, 1)
            val enter = pageLeft(1) - start
            assertTrue(
                "Expected full-width entry at $width dp, got $enter",
                enter in (width * 0.73f)..(width + 1f),
            )
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            val shift = start - pageLeft(0, unmerged = true)
            assertTrue(
                "Push parallax $shift at $width dp",
                shift in (width * 0.05f)..(width * 0.255f),
            )
            val frame = capturePixels()
            assertDimmedRed(frame.sample(0.02f), 0.8f..0.99f)
            assertEquals(Color.Blue, frame.sample(0.95f))
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            navigateAndAwait(0)
            val underlay = start - pageLeft(0)
            assertTrue(
                "Pop parallax $underlay at $width dp",
                underlay in (width * 0.15f)..(width * 0.255f),
            )
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            assertTrue(pageLeft(1, unmerged = true) - start > 100f)
            val returning = start - pageLeft(0)
            assertTrue(returning > 5f && returning < underlay)
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            assertEquals(start, pageLeft(0), 0.5f)
            enter
        }
        val compact = checkSlide(300f)
        compose.updateAndSettle { containerWidth = 400.dp }
        assertTrue(checkSlide(400f) > compact + 60f)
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
    fun predictiveBackSlidesFullWidthWithUnderlayParallaxAndScrimAcrossWidths() {
        renderOnPage1()
        val narrowInitial = pageLeft(1)
        drag(progress = 0.2f, edge = NavigationEvent.EDGE_LEFT)
        val narrowUnderlayAt02 = pageLeft(0, unmerged = true)
        assertEquals(60f, narrowInitial - narrowUnderlayAt02, 2f)
        progressBack(0.5f, NavigationEvent.EDGE_LEFT)
        assertEquals(150f, pageLeft(1) - narrowInitial, 2f)
        assertEquals(37.5f, narrowInitial - pageLeft(0, unmerged = true), 2f)
        val narrowFrame = capturePixels()
        assertDimmedRed(narrowFrame.sample(0.02f), 0.88f..0.97f)
        assertEquals(Color.Blue, narrowFrame.sample(0.75f))
        cancelBack()
        compose.updateAndSettle { containerWidth = 400.dp }
        val wideInitial = pageLeft(1)
        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        assertEquals(200f, pageLeft(1) - wideInitial, 2f)
        assertEquals(50f, wideInitial - pageLeft(0, unmerged = true), 2f)
        cancelBack()
    }

    @Test
    fun predictiveBackFromRightEdgeSlidesLeftWithMirroredUnderlayParallax() {
        renderOnPage1()
        val initial = pageUnclipped(1)
        drag(progress = 0.5f, edge = NavigationEvent.EDGE_RIGHT)
        assertEquals(150f, initial.left.value - pageLeft(1), 2f)
        assertEquals(37.5f, pageLeft(0, unmerged = true) - initial.left.value, 2f)
        val frame = capturePixels()
        assertEquals(Color.Blue, frame.sample(0.25f))
        assertDimmedRed(frame.sample(0.98f), 0.88f..0.97f)
        completeBack()
        assertEquals(initial, pageUnclipped(0))
        assertEquals(Color.Red, capturePixels().sample())
    }

    @Test
    fun rtlMirrorsStandardSlideOverPushAndPopDirections() {
        layoutDirection = LayoutDirection.Rtl
        render()
        pageNode(0).assertIsDisplayed()
        val initialLeft = pageLeft(0)
        withManualClock {
            navigateAndAwait(0, 1)
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            assertTrue(pageLeft(1) < initialLeft - 20f)
            assertTrue(pageLeft(0, unmerged = true) > initialLeft + 10f)
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            assertEquals(initialLeft, pageLeft(1), 0.5f)
            navigateAndAwait(0)
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            assertTrue(pageLeft(1, unmerged = true) < initialLeft - 100f)
            assertTrue(pageLeft(0) - initialLeft in 5f..75.5f)
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            assertEquals(initialLeft, pageLeft(0), 0.5f)
        }
        // Physical predictive-back swipe edges still drive opposite underlay parallax directions
        // in RTL (EDGE_LEFT moves right from -25%, EDGE_RIGHT moves left from +25%).
        backStack = listOf(0, 1)
        pageNode(1).assertIsDisplayed()
        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        assertEquals(37.5f, initialLeft - pageLeft(0, unmerged = true), 2f)
        cancelBack()
        drag(progress = 0.5f, edge = NavigationEvent.EDGE_RIGHT)
        assertEquals(37.5f, pageLeft(0, unmerged = true) - initialLeft, 2f)
        cancelBack()
    }

    @Test
    fun edgeFreeBackWithProgressSkipsPredictiveDragAndRunsStandardPop() {
        renderOnPage1()
        val initial = pageUnclipped(1)
        withManualClock {
            applyOnIdle { startBackDrag(0.5f, NavigationEvent.EDGE_NONE) }
            compose.drawFrames(3)
            assertEquals(initial, pageUnclipped(1))
            pageNode(0, unmerged = true).assertDoesNotExist()
            val holdFrame = capturePixels()
            assertEquals(Color.Blue, holdFrame.sample(0.02f))
            assertEquals(Color.Blue, holdFrame.sample())
            applyOnIdle { backInput.backCompleted() }
            advanceUntilExists(pageTag(0))
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            val exitingLeft = pageUnclipped(1, unmerged = true).left
            val returningLeft = pageUnclipped(0).left
            val message =
                "Expected EDGE_NONE release to run standard slide-over pop past 25% width, " +
                    "saw ${exitingLeft - initial.left}"
            assertTrue(message, (exitingLeft - initial.left) > containerWidth * 0.25f)
            val reason =
                "Expected returning underlay to parallax from left of ${initial.left} within " +
                    "25%, saw $returningLeft"
            assertTrue(reason, (initial.left - returningLeft).value in 5f..75.5f)
            assertDimmedRed(capturePixels().sample(0.02f))
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            pageNode(0).assertIsDisplayed()
            pageNode(1, unmerged = true).assertDoesNotExist()
        }
    }

    @Test
    fun leadingEdgeShadowDarkensAdjacentUnderlayDuringDragAndClearsAtRest() {
        renderOnPage1()
        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        val draggedFrame = capturePixels()
        val midY = draggedFrame.height / 2
        val farUnderlay = draggedFrame.sample(0.05f)
        val adjacentShadow = draggedFrame[(draggedFrame.width * 0.5f).toInt() - 2, midY]
        assertTrue(
            "Expected leading-edge shadow next to top page to darken underlay beyond scrim " +
                "(far=$farUnderlay, adjacent=$adjacentShadow)",
            adjacentShadow.red < farUnderlay.red - 0.02f && adjacentShadow.blue < 0.05f,
        )
        completeBack()
        assertEquals(Color.Red, capturePixels().sample())
    }

    @Test
    fun defaultStackDerivedTransitionPushesPopsAndSnapsNonPrefixInPlace() {
        var stack by mutableStateOf(listOf(0))
        setThemedContent(registerBackInput = false) {
            Box(Modifier.size(300.dp, 240.dp)) {
                OkouNavDisplay(backStack = stack, modifier = Modifier.fillMaxSize()) { page ->
                    Box(Modifier.fillMaxSize().testTag(pageTag(page)))
                }
            }
        }
        val initialLeft = pageLeft(0)
        withManualClock {
            // Prefix Push [0] -> [0, 1] animates from right on top of page 0.
            applyOnIdle { stack = listOf(0, 1) }
            advanceUntilExists(pageTag(1))
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            assertTrue(pageLeft(1) > initialLeft + 20f)
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            pageNode(0, unmerged = true).assertDoesNotExist()
            // Prefix Pop [0, 1] -> [0] slides page 1 right over parallaxed page 0.
            applyOnIdle { stack = listOf(0) }
            advanceUntilExists(pageTag(0))
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            assertTrue(pageLeft(1, unmerged = true) > initialLeft + 20f)
            assertTrue(pageLeft(0) < initialLeft)
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            pageNode(1, unmerged = true).assertDoesNotExist()
            // Non-prefix replacement [0] -> [2] resolves to null and snaps directly to rest.
            applyOnIdle { stack = listOf(2) }
            advanceUntilExists(pageTag(2))
            assertEquals(initialLeft, pageLeft(2), 0.5f)
            pageNode(0, unmerged = true).assertDoesNotExist()
        }
    }

    @Test
    fun standardPopKeepsSlideOverGeometryWhenHostRecomposesMidTransition() {
        renderStack(0, 1)
        val settledLeft = pageLeft(1)
        withManualClock {
            navigateAndAwait(0)
            compose.mainClock.advanceTimeBy(16)
            // Recompose OkouNavDisplay with an unchanged back stack mid-pop; NavDisplay's own
            // isPop flag flips to false on recomposition, so slide-over direction and z-order must
            // stay locked to the active pop rather than inverting into a full-width enter.
            applyOnIdle { hostTick++ }
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            val exitingTopOffset = pageLeft(1, unmerged = true) - settledLeft
            val returningUnderlayShift = settledLeft - pageLeft(0)
            val message =
                "Expected exiting top page to keep sliding right past 25% after host " +
                    "recomposition, saw ${exitingTopOffset}dp"
            assertTrue(message, exitingTopOffset > 75f)
            val reason =
                "Expected returning underlay to stay within 25% parallax after host " +
                    "recomposition, saw ${returningUnderlayShift}dp"
            assertTrue(reason, returningUnderlayShift in 1f..75.5f)
            val frame = capturePixels()
            assertDimmedRed(frame.sample(0.02f), 0.8f..0.99f)
            assertEquals(Color.Blue, frame.sample(0.95f))
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            assertEquals(settledLeft, pageLeft(0), 0.5f)
            assertEquals(Color.Red, capturePixels().sample())
        }
    }

    @Test
    fun popInterruptingNonPrefixPopSuppressesSupersededUnderlay() {
        renderStack(1, 2)
        withManualClock {
            // Non-prefix pop [1, 2] -> [0, 1] places departing page 2 above returning page 1.
            navigateAndAwait(0, 1)
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            // Interrupt with prefix pop [0, 1] -> [0]; page 0 sits below page 1 while superseded
            // page 2 stays suppressed instead of painting over page 1 and page 0.
            assertPopSuppressesSupersededPage2()
        }
    }

    @Test
    fun supersededAndSnapExitingScenesReleaseSharedSaveableStateHolderKeys() {
        var stack by mutableStateOf(listOf(0))
        setThemedContent(registerBackInput = false) {
            val holder = rememberSaveableStateHolder()
            Box(Modifier.size(300.dp, 240.dp)) {
                OkouNavDisplay(
                    backStack = stack,
                    modifier = Modifier.fillMaxSize(),
                    transition = { from, to, stackDirection ->
                        if (from % 2 == 0 && to % 2 == 0) null else stackDirection
                    },
                ) { page ->
                    val sharedKey = if (page % 2 == 0) "shared-even" else "page-$page"
                    holder.SaveableStateProvider(sharedKey) {
                        Box(Modifier.fillMaxSize().testTag("shared-page-$page")) {
                            Text("Page $page")
                        }
                    }
                }
            }
        }
        fun node(page: Int, unmerged: Boolean = false) =
            compose.onNodeWithTag("shared-page-$page", useUnmergedTree = unmerged)
        node(0).assertIsDisplayed()
        withManualClock {
            // Rapidly advance 0 -> 1 -> 2 -> 3 without letting AnimatedContent settle so page 0
            // (superseded) and page 2 (actively exiting to 3) share the same SaveableStateHolder
            // key without colliding.
            applyOnIdle { stack = listOf(0, 1) }
            compose.mainClock.advanceTimeBy(32)
            applyOnIdle { stack = listOf(0, 1, 2) }
            compose.mainClock.advanceTimeBy(32)
            applyOnIdle { stack = listOf(0, 1, 2, 3) }
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            node(3).assertIsDisplayed()
            node(2, unmerged = true).assertExists()
            pageNode(0, unmerged = true).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            node(3).assertIsDisplayed()
            node(2, unmerged = true).assertDoesNotExist()
            // Return to settled page 2, then snap directly from 2 -> 0 (null transition) while
            // both routes share the same SaveableStateHolder key.
            applyOnIdle { stack = listOf(0, 1, 2) }
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            node(2).assertIsDisplayed()
            applyOnIdle { stack = listOf(0) }
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            node(0).assertIsDisplayed()
            node(2, unmerged = true).assertDoesNotExist()
        }
    }

    @Test
    fun secondPopDuringPredictiveCommitSuppressesInterruptedTopPage() {
        renderStack(0, 1, 2)
        withManualClock {
            applyOnIdle { startBackDrag(0.5f) }
            compose.drawFrames(3)
            applyOnIdle { backInput.backCompleted() }
            compose.drawFrame()
            // Trigger a second pop before page 2 finishes its predictive commit; page 2 uses
            // ExitTransition.None and must not snap back to x = 0 over page 1 and page 0.
            assertPopSuppressesSupersededPage2()
        }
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

    @Test
    fun standardPushSettlesOffScreenAndAdvancesOnWallClockAcrossSlowFrames() {
        render()
        val initialLeft = pageLeft(0)
        withManualClock {
            navigateAndAwait(0, 1)
            val diagnostic = "Expected entering page to wait off screen during settle frames"
            assertTrue(diagnostic, pageLeft(1) > initialLeft + 220f)
            // Finish settle frames and start SeekableTransitionState.animateTo before stalling.
            compose.drawFrames(PageSettleFrames + 2)
            val message = "Expected entering page to remain in motion before the slow frame"
            assertTrue(message, pageLeft(1) > initialLeft + 100f)
            // A single slow frame past 24 ms must complete on wall-clock time.
            val pageMillis = OkouMotion.pageMillis.toLong()
            compose.mainClock.advanceTimeBy(pageMillis, ignoreFrameDuration = true)
            compose.drawFrame()
            assertEquals(initialLeft, pageLeft(1), 0.5f)
            pageNode(0, unmerged = true).assertDoesNotExist()

            // Half-scale pop finishes within half the nominal duration plus settle frames.
            applyOnIdle { scale.floatValue = 0.5f }
            navigateAndAwait(0)
            val halfSlideMillis = OkouMotion.pageMillis / 2L + PageSettleFrames * 16L + 48L
            compose.mainClock.advanceTimeBy(halfSlideMillis)
            assertEquals(initialLeft, pageLeft(0), 0.5f)
            pageNode(1, unmerged = true).assertDoesNotExist()
            applyOnIdle { scale.floatValue = 1f }
        }
    }

    private fun assertPopSuppressesSupersededPage2() {
        navigateAndAwait(0)
        compose.mainClock.advanceTimeBy(MidSlideMillis)
        val midFrame = capturePixels()
        assertDimmedRed(midFrame.sample(0.35f), 0.75f..1.0f, maxGreen = 0.05f)
        assertEquals(Color.Blue, midFrame.sample(0.95f))
        compose.mainClock.advanceTimeBy(WholeSlideMillis)
        val endFrame = capturePixels()
        assertEquals(Color.Red, endFrame.sample())
        assertEquals(Color.Red, endFrame.sample(0.95f))
    }

    private fun progressBack(progress: Float, edge: Int) {
        compose.runOnIdle {
            backInput.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
        }
        compose.waitForIdle()
    }
}
