package ai.okou.android.artifacts

import ai.okou.android.LocalOkouPagePull
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouPagePull
import ai.okou.android.rememberPagerSettlement
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.zoom.Edge
import com.github.panpf.zoomimage.zoom.ScrollEdge
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = MediaTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerPanRecompositionTest {
    private val motionScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = motionScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    private class RecordingPull : OkouPagePull() {
        val fractions = mutableListOf<Float>()
        val releases = mutableListOf<Boolean>()

        override val canPull = true

        override fun pull(progress: Float) {
            fractions += progress
        }

        override fun release(dismiss: Boolean) {
            releases += dismiss
        }
    }

    private class ViewerHarness(
        val pager: PagerState,
        val pull: RecordingPull,
        private val zoomRef: () -> ZoomState,
        val contentCompositions: () -> Int,
        val lockScopeExecutions: () -> Int,
        val latestPagingActions: () -> List<CustomAccessibilityAction>,
    ) {
        val zoom: ZoomState
            get() = zoomRef()
    }

    @Composable
    private fun ZoomLockObserver(zoom: ZoomState, onEvaluate: (Boolean) -> Unit) {
        val zoomed = rememberIsZoomedState(zoom.zoomable).value
        SideEffect { onEvaluate(zoomed) }
    }

    private fun renderViewer(
        pageCount: Int,
        keepNeighbors: Boolean,
        animationScale: Float = 1f,
        bitmapProvider: () -> Bitmap,
    ): ViewerHarness {
        motionScale.floatValue = 1f
        val pager = PagerState(currentPage = 0) { pageCount }
        val pull = RecordingPull()
        val bitmaps = List(pageCount) { bitmapProvider() }
        lateinit var activeZoom: ZoomState
        var contentCompositions = 0
        var lockScopeExecutions = 0
        var latestPagingActions: List<CustomAccessibilityAction> = emptyList()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalOkouPagePull provides pull,
                    LocalPlatformAnimationScale provides motionScale,
                ) {
                    val settlement = rememberPagerSettlement(pager)
                    Box(Modifier.size(360.dp, 360.dp)) {
                        ImageViewerGroup(
                            pager = pager,
                            wide = false,
                            activeUnavailable = false,
                            keepNeighbors = keepNeighbors,
                            settlement = settlement,
                            toolbar = { _, _ -> },
                        ) { index, zoom, viewer, pagingActions, modifier, _ ->
                            val active = index == settlement.settledPage
                            if (active && zoom != null) {
                                activeZoom = zoom
                                contentCompositions++
                                latestPagingActions = pagingActions
                                ZoomLockObserver(zoom) { lockScopeExecutions++ }
                            }
                            ImageViewerPage(
                                source = MediaImageSource(fallbackBitmap = bitmaps[index]),
                                description = "Photo ${index + 1}",
                                zoom = zoom,
                                viewer = viewer,
                                modifier = modifier,
                                animationScale = animationScale,
                                pagingFocus =
                                    ViewerPagingFocus(
                                        actions = pagingActions,
                                        focusForPaging = active,
                                    ),
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        return ViewerHarness(
            pager = pager,
            pull = pull,
            zoomRef = { activeZoom },
            contentCompositions = { contentCompositions },
            lockScopeExecutions = { lockScopeExecutions },
            latestPagingActions = { latestPagingActions },
        )
    }

    private fun imageNode(description: String = "Photo 1") =
        compose.onNode(
            hasTestTag("artifact_image_transform") and hasContentDescription(description),
        )

    private fun imageConfig(description: String = "Photo 1"): SemanticsConfiguration =
        imageNode(description).fetchSemanticsNode().config

    private fun stateDescription(description: String = "Photo 1"): String? =
        imageConfig(description).getOrNull(SemanticsProperties.StateDescription)

    private fun customActions(description: String = "Photo 1"): List<CustomAccessibilityAction> =
        imageConfig(description).getOrNull(SemanticsActions.CustomActions).orEmpty()

    private fun actionLabels(description: String = "Photo 1"): Set<String> =
        customActions(description).map { it.label }.toSet()

    private fun settleAtTwoX(harness: ViewerHarness) {
        compose.runOnIdle {
            runBlocking {
                harness.zoom.zoomable.scale(
                    targetScale = harness.zoom.zoomable.minScale * 2f,
                    animated = false,
                )
            }
        }
        compose.waitForIdle()
        assertTrue(harness.zoom.zoomable.isZoomed)
        assertEquals("200%", stateDescription())
        assertEquals(ScrollEdge(Edge.NONE, Edge.NONE), harness.zoom.zoomable.scrollEdge)
    }

    private fun slowDrag(deltaX: Float, deltaY: Float, steps: Int = 10) {
        imageNode().performTouchInput {
            down(center)
            repeat(steps) { moveBy(Offset(deltaX / steps, deltaY / steps), delayMillis = 160L) }
            up()
        }
        compose.waitForIdle()
    }

    private fun dragDownPreview(distance: Float) {
        compose.onNodeWithTag("artifact_preview").performTouchInput {
            down(Offset(width / 2f, height * 0.25f))
            repeat(10) { moveBy(Offset(0f, distance / 10f), delayMillis = 16L) }
            advanceEventTime(200L)
            moveBy(Offset.Zero)
            up()
        }
        compose.waitForIdle()
    }

    @Test
    fun singleImageFixedScalePanAndFlingAvoidsRecompositionAndFormatting() = withTestBitmaps {
        val harness =
            renderViewer(pageCount = 1, keepNeighbors = false) { solid(360, 360, Color.BLUE) }
        settleAtTwoX(harness)

        val beforeOffset = harness.zoom.zoomable.transform.offset
        val beforeConfig = imageConfig()
        val beforeScaleDescription = stateDescription()
        val beforeContent = harness.contentCompositions()
        val beforeLocks = harness.lockScopeExecutions()

        slowDrag(deltaX = -48f, deltaY = -32f)
        val afterDragOffset = harness.zoom.zoomable.transform.offset
        assertTrue(afterDragOffset.x < beforeOffset.x - 10f)
        assertTrue(afterDragOffset.y < beforeOffset.y - 10f)
        assertEquals(ScrollEdge(Edge.NONE, Edge.NONE), harness.zoom.zoomable.scrollEdge)

        val offsetAtRelease: Offset
        compose.mainClock.autoAdvance = false
        try {
            imageNode().performTouchInput {
                swipe(start = Offset(140f, 140f), end = Offset(190f, 170f), durationMillis = 80L)
            }
            compose.mainClock.advanceTimeByFrame()
            offsetAtRelease = harness.zoom.zoomable.transform.offset
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        val afterFlingOffset = harness.zoom.zoomable.transform.offset
        assertTrue(afterFlingOffset.x > offsetAtRelease.x + 5f)
        assertEquals(ScrollEdge(Edge.NONE, Edge.NONE), harness.zoom.zoomable.scrollEdge)

        assertEquals(beforeContent, harness.contentCompositions())
        assertEquals(beforeLocks, harness.lockScopeExecutions())
        assertSame(beforeConfig, imageConfig())
        assertEquals("200%", stateDescription())
        assertSame(beforeScaleDescription, stateDescription())
        assertTrue(harness.pull.fractions.isEmpty())

        dragDownPreview(distance = 200f)
        assertTrue(harness.pull.fractions.isEmpty())
        assertTrue(harness.pull.releases.isEmpty())

        val fitAction = customActions().single { it.label == "Fit image" }
        compose.runOnIdle { assertTrue(fitAction.action()) }
        compose.waitForIdle()
        assertFalse(harness.zoom.zoomable.isZoomed)
        assertEquals("Fitted to screen", stateDescription())
        assertTrue(harness.lockScopeExecutions() > beforeLocks)

        dragDownPreview(distance = 200f)
        assertEquals(listOf(true), harness.pull.releases)
    }

    @Test
    fun multiPageFixedScalePanAndFlingKeepsPagerLockedWithoutRebuildingPagingActions() =
        withTestBitmaps {
            val harness =
                renderViewer(pageCount = 2, keepNeighbors = true) { solid(360, 360, Color.BLUE) }
            settleAtTwoX(harness)

            val beforeOffset = harness.zoom.zoomable.transform.offset
            val beforeConfig = imageConfig()
            val beforeScaleDescription = stateDescription()
            val beforeContent = harness.contentCompositions()
            val beforeLocks = harness.lockScopeExecutions()
            val beforePagingActions = harness.latestPagingActions()
            assertEquals(listOf("Next image"), beforePagingActions.map { it.label })

            slowDrag(deltaX = -56f, deltaY = -24f)
            val afterDragOffset = harness.zoom.zoomable.transform.offset
            assertTrue(afterDragOffset.x < beforeOffset.x - 10f)
            assertEquals(0, harness.pager.currentPage)

            val offsetAtRelease: Offset
            compose.mainClock.autoAdvance = false
            try {
                imageNode().performTouchInput {
                    swipe(
                        start = Offset(140f, 180f),
                        end = Offset(190f, 180f),
                        durationMillis = 80L,
                    )
                }
                compose.mainClock.advanceTimeByFrame()
                offsetAtRelease = harness.zoom.zoomable.transform.offset
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
            val afterFlingOffset = harness.zoom.zoomable.transform.offset
            assertTrue(afterFlingOffset.x > offsetAtRelease.x + 5f)
            assertEquals(0, harness.pager.currentPage)
            assertEquals(ScrollEdge(Edge.NONE, Edge.NONE), harness.zoom.zoomable.scrollEdge)

            assertEquals(beforeContent, harness.contentCompositions())
            assertEquals(beforeLocks, harness.lockScopeExecutions())
            assertSame(beforePagingActions, harness.latestPagingActions())
            assertSame(beforeConfig, imageConfig())
            assertEquals("200%", stateDescription())
            assertSame(beforeScaleDescription, stateDescription())
            assertTrue(harness.pull.fractions.isEmpty())

            val fitAction = customActions().single { it.label == "Fit image" }
            compose.runOnIdle { assertTrue(fitAction.action()) }
            compose.waitForIdle()
            assertFalse(harness.zoom.zoomable.isZoomed)
            assertEquals("Fitted to screen", stateDescription())

            compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
            compose.waitForIdle()
            assertEquals(1, harness.pager.currentPage)
            imageNode("Photo 2").assertIsDisplayed().assertIsFocused()
        }

    @Test
    fun fixedScalePanUpdatesEdgeAccessibilityActionsWithoutReformattingOrLockRecomposition() =
        withTestBitmaps {
            val harness =
                renderViewer(pageCount = 2, keepNeighbors = true) { solid(360, 360, Color.BLUE) }
            settleAtTwoX(harness)

            val beforeScaleDescription = stateDescription()
            val beforeContent = harness.contentCompositions()
            val beforeLocks = harness.lockScopeExecutions()
            val beforePagingActions = harness.latestPagingActions()
            assertTrue(
                actionLabels().containsAll(listOf("Pan left", "Pan right", "Pan up", "Pan down")),
            )

            // Drag right to the left image edge: Pan left disappears while Pan right remains.
            slowDrag(deltaX = 260f, deltaY = 0f, steps = 16)
            assertEquals(Edge.START, harness.zoom.zoomable.scrollEdge.horizontal)
            assertFalse("Pan left" in actionLabels())
            assertTrue("Pan right" in actionLabels())

            // Drag left to the right image edge: Pan right disappears while Pan left remains.
            slowDrag(deltaX = -520f, deltaY = 0f, steps = 26)
            assertEquals(Edge.END, harness.zoom.zoomable.scrollEdge.horizontal)
            assertTrue("Pan left" in actionLabels())
            assertFalse("Pan right" in actionLabels())

            // Return to horizontal interior: both horizontal pan actions are available again.
            slowDrag(deltaX = 160f, deltaY = 0f, steps = 16)
            assertEquals(Edge.NONE, harness.zoom.zoomable.scrollEdge.horizontal)
            assertTrue("Pan left" in actionLabels())
            assertTrue("Pan right" in actionLabels())

            // Drag down to the top image edge: Pan up disappears and pull-to-dismiss stays locked.
            slowDrag(deltaX = 0f, deltaY = 260f, steps = 16)
            assertEquals(Edge.START, harness.zoom.zoomable.scrollEdge.vertical)
            assertFalse("Pan up" in actionLabels())
            assertTrue("Pan down" in actionLabels())
            dragDownPreview(distance = 200f)
            assertTrue(harness.pull.fractions.isEmpty())
            assertTrue(harness.pull.releases.isEmpty())

            // Drag up to the bottom image edge: Pan down disappears while Pan up remains.
            slowDrag(deltaX = 0f, deltaY = -520f, steps = 26)
            assertEquals(Edge.END, harness.zoom.zoomable.scrollEdge.vertical)
            assertTrue("Pan up" in actionLabels())
            assertFalse("Pan down" in actionLabels())

            // Return to vertical interior: all four pan directions are available again.
            slowDrag(deltaX = 0f, deltaY = 160f, steps = 16)
            assertEquals(ScrollEdge(Edge.NONE, Edge.NONE), harness.zoom.zoomable.scrollEdge)
            assertTrue(
                actionLabels().containsAll(listOf("Pan left", "Pan right", "Pan up", "Pan down")),
            )

            assertEquals(beforeContent, harness.contentCompositions())
            assertEquals(beforeLocks, harness.lockScopeExecutions())
            assertSame(beforePagingActions, harness.latestPagingActions())
            assertEquals("200%", stateDescription())
            assertSame(beforeScaleDescription, stateDescription())
        }

    @Test
    fun pinchDoubleTapAndKeyboardZoomUpdateScaleActionsAndLocks() = withTestBitmaps {
        val harness =
            renderViewer(pageCount = 2, keepNeighbors = true) { solid(360, 360, Color.BLUE) }
        imageNode().assertIsFocused()
        assertEquals("Fitted to screen", stateDescription())
        assertTrue("Zoom in" in actionLabels())
        assertFalse("Fit image" in actionLabels())

        // Double tap zooms to mediumScale (300%), then double tap returns to fitted.
        imageNode().performTouchInput { doubleClick(center) }
        compose.waitForIdle()
        assertTrue(harness.zoom.zoomable.isZoomed)
        assertEquals("300%", stateDescription())
        assertTrue("Zoom in" in actionLabels())
        assertTrue("Zoom out" in actionLabels())
        assertTrue("Fit image" in actionLabels())

        compose.mainClock.advanceTimeBy(500L)
        imageNode().performTouchInput { doubleClick(center) }
        compose.waitForIdle()
        assertFalse(harness.zoom.zoomable.isZoomed)
        assertEquals("Fitted to screen", stateDescription())
        assertFalse("Fit image" in actionLabels())

        // Pinch zooms in and updates scale semantics and locks.
        compose.mainClock.advanceTimeBy(500L)
        imageNode().performTouchInput {
            pinch(
                start0 = Offset(140f, 180f),
                end0 = Offset(80f, 180f),
                start1 = Offset(220f, 180f),
                end1 = Offset(280f, 180f),
                durationMillis = 120L,
            )
        }
        compose.waitForIdle()
        assertTrue(harness.zoom.zoomable.isZoomed)
        assertNotEquals("Fitted to screen", stateDescription())
        assertTrue("Fit image" in actionLabels())

        // Keyboard + reaches maxScale (removing Zoom in), arrow pans while zoomed, - restores
        // Zoom in, and 0 returns to fitted so arrow keys resume paging.
        imageNode().assertIsFocused()
        imageNode().performKeyInput { pressKey(Key.Plus) }
        compose.waitForIdle()
        if (harness.zoom.zoomable.transform.scaleX < harness.zoom.zoomable.maxScale) {
            imageNode().performKeyInput { pressKey(Key.Plus) }
            compose.waitForIdle()
        }
        assertEquals("900%", stateDescription())
        assertFalse("Zoom in" in actionLabels())
        assertTrue("Zoom out" in actionLabels())

        val offsetBeforeArrow = harness.zoom.zoomable.transform.offset
        imageNode().performKeyInput { pressKey(Key.DirectionLeft) }
        compose.waitForIdle()
        assertEquals(0, harness.pager.currentPage)
        assertNotEquals(offsetBeforeArrow, harness.zoom.zoomable.transform.offset)

        imageNode().performKeyInput { pressKey(Key.Minus) }
        compose.waitForIdle()
        assertTrue(harness.zoom.zoomable.isZoomed)
        assertTrue("Zoom in" in actionLabels())

        imageNode().performKeyInput { pressKey(Key.Zero) }
        compose.waitForIdle()
        assertFalse(harness.zoom.zoomable.isZoomed)
        assertEquals("Fitted to screen", stateDescription())
        assertFalse("Fit image" in actionLabels())

        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitForIdle()
        assertEquals(1, harness.pager.currentPage)
        imageNode("Photo 2").assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun reducedMotionFixedScaleDragMovesImageWithoutFlingOrRedundantRecomposition() =
        withTestBitmaps {
            val harness =
                renderViewer(pageCount = 1, keepNeighbors = false, animationScale = 0f) {
                    solid(360, 360, Color.BLUE)
                }
            settleAtTwoX(harness)

            val beforeOffset = harness.zoom.zoomable.transform.offset
            val beforeConfig = imageConfig()
            val beforeScaleDescription = stateDescription()
            val beforeContent = harness.contentCompositions()
            val beforeLocks = harness.lockScopeExecutions()

            val offsetAtRelease: Offset
            compose.mainClock.autoAdvance = false
            try {
                imageNode().performTouchInput {
                    swipe(
                        start = Offset(140f, 140f),
                        end = Offset(190f, 170f),
                        durationMillis = 80L,
                    )
                }
                compose.mainClock.advanceTimeByFrame()
                offsetAtRelease = harness.zoom.zoomable.transform.offset
                compose.mainClock.advanceTimeBy(500L)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
            val afterAdvanceOffset = harness.zoom.zoomable.transform.offset
            assertTrue(offsetAtRelease.x > beforeOffset.x + 10f)
            assertTrue(abs(afterAdvanceOffset.x - offsetAtRelease.x) < 0.5f)
            assertTrue(abs(afterAdvanceOffset.y - offsetAtRelease.y) < 0.5f)
            assertEquals(ScrollEdge(Edge.NONE, Edge.NONE), harness.zoom.zoomable.scrollEdge)

            assertEquals(beforeContent, harness.contentCompositions())
            assertEquals(beforeLocks, harness.lockScopeExecutions())
            assertSame(beforeConfig, imageConfig())
            assertEquals("200%", stateDescription())
            assertSame(beforeScaleDescription, stateDescription())

            val fitAction = customActions().single { it.label == "Fit image" }
            compose.runOnIdle { assertTrue(fitAction.action()) }
            compose.waitForIdle()
            assertFalse(harness.zoom.zoomable.isZoomed)
            assertEquals("Fitted to screen", stateDescription())
        }
}
