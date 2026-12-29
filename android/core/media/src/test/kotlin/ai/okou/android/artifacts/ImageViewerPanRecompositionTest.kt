package ai.okou.android.artifacts

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.keyboardInputModeManager
import ai.okou.android.rememberPagerSettlement
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    private class ViewerHarness(
        val pager: PagerState,
        private val zoomRef: () -> ZoomState,
    ) {
        val offset: Offset
            get() = zoom.zoomable.transform.offset

        val zoom: ZoomState
            get() = zoomRef()
    }

    private fun TestBitmaps.renderViewer(
        pageCount: Int,
        animationScale: Float = 1f,
        keyboard: Boolean = false,
    ): ViewerHarness {
        motionScale.floatValue = 1f
        val pager = PagerState(currentPage = 0) { pageCount }
        val bitmaps = List(pageCount) { solid(360, 360, Color.BLUE) }
        lateinit var activeZoom: ZoomState
        compose.setContent {
            MaterialTheme {
                val input =
                    if (keyboard) remember { keyboardInputModeManager() }
                    else LocalInputModeManager.current
                CompositionLocalProvider(
                    LocalInputModeManager provides input,
                    LocalPlatformAnimationScale provides motionScale,
                ) {
                    val settlement = rememberPagerSettlement(pager)
                    Box(Modifier.size(360.dp, 360.dp)) {
                        ImageViewerGroup(
                            pager = pager,
                            wide = false,
                            activeUnavailable = false,
                            keepNeighbors = pageCount > 1,
                            settlement = settlement,
                            toolbar = { _, _ -> },
                        ) { index, zoom, viewer, pagingActions, modifier, _ ->
                            val active = index == settlement.settledPage
                            if (active && zoom != null) {
                                activeZoom = zoom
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
        return ViewerHarness(pager = pager, zoomRef = { activeZoom })
    }

    private fun imageNode(description: String = "Photo 1") =
        compose.onNode(
            hasTestTag("artifact_image_transform") and hasContentDescription(description),
        )

    private fun imageConfig(): SemanticsConfiguration = imageNode().fetchSemanticsNode().config

    private fun pagerConfig(): SemanticsConfiguration =
        compose.onNodeWithTag("image_viewer_pager").fetchSemanticsNode().config

    private fun stateDescription(): String? =
        imageConfig().getOrNull(SemanticsProperties.StateDescription)

    private fun customActions(): List<CustomAccessibilityAction> =
        imageConfig().getOrNull(SemanticsActions.CustomActions).orEmpty()

    private fun actionLabels(): Set<String> = customActions().map { it.label }.toSet()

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

    private fun ViewerHarness.swipeAndRelease(
        horizontal: Boolean = false,
        settleMillis: Long = 0L,
    ): Offset {
        val atRelease: Offset
        compose.mainClock.autoAdvance = false
        try {
            imageNode().performTouchInput {
                val start = if (horizontal) Offset(140f, 180f) else Offset(140f, 140f)
                val end = if (horizontal) Offset(190f, 180f) else Offset(190f, 170f)
                swipe(start, end, durationMillis = 80L)
            }
            compose.mainClock.advanceTimeByFrame()
            atRelease = offset
            if (settleMillis > 0) compose.mainClock.advanceTimeBy(settleMillis)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        return atRelease
    }

    @Test
    fun panAndFlingKeepZoomSemanticsStableAndPagingLockedUntilFit() = withTestBitmaps {
        val harness = renderViewer(pageCount = 2)
        settleAtTwoX(harness)

        val beforeOffset = harness.offset
        val beforeConfig = imageConfig()
        val beforePagerConfig = pagerConfig()
        assertNull(beforePagerConfig.getOrNull(SemanticsActions.PageRight))

        slowDrag(deltaX = -56f, deltaY = -24f)
        val afterDragOffset = harness.offset
        assertTrue(afterDragOffset.x < beforeOffset.x - 10f)
        assertEquals(0, harness.pager.currentPage)

        val offsetAtRelease = harness.swipeAndRelease(horizontal = true)
        val afterFlingOffset = harness.offset
        assertTrue(afterFlingOffset.x > offsetAtRelease.x + 5f)
        assertEquals(0, harness.pager.currentPage)
        assertEquals(ScrollEdge(Edge.NONE, Edge.NONE), harness.zoom.zoomable.scrollEdge)

        assertSame(beforeConfig, imageConfig())
        assertSame(beforePagerConfig, pagerConfig())
        assertEquals("200%", stateDescription())
        val fit = customActions().single { it.label == "Fit image" }
        compose.runOnIdle { assertTrue(fit.action()) }
        compose.waitForIdle()
        assertEquals("Fitted to screen", stateDescription())
        assertNotNull(pagerConfig().getOrNull(SemanticsActions.PageRight))

        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(1, harness.pager.currentPage)
        imageNode("Photo 2").assertIsDisplayed().assertIsNotFocused()
    }

    @Test
    fun panOffersOnlyReachableDirectionsAtEachEdge() = withTestBitmaps {
        val harness = renderViewer(pageCount = 2)
        settleAtTwoX(harness)

        fun assertDirections(vararg directions: String) {
            val actual = actionLabels().filter { it.startsWith("Pan ") }.toSet()
            assertEquals(directions.map { "Pan $it" }.toSet(), actual)
            assertEquals("200%", stateDescription())
            assertTrue("Next image" in actionLabels())
        }
        assertDirections("left", "right", "up", "down")
        slowDrag(260f, 0f, steps = 16)
        assertDirections("right", "up", "down")
        slowDrag(-520f, 0f, steps = 26)
        assertDirections("left", "up", "down")
        slowDrag(160f, 0f, steps = 16)
        assertDirections("left", "right", "up", "down")
        slowDrag(0f, 260f, steps = 16)
        assertDirections("left", "right", "down")
        slowDrag(0f, -520f, steps = 26)
        assertDirections("left", "right", "up")
        slowDrag(0f, 160f, steps = 16)
        assertDirections("left", "right", "up", "down")
    }

    @Test
    fun pinchDoubleTapAndKeyboardZoomUpdateScaleActionsAndLocks() = withTestBitmaps {
        val harness = renderViewer(pageCount = 2, keyboard = true)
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
        assertNull(pagerConfig().getOrNull(SemanticsActions.PageRight))
        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(0, harness.pager.currentPage)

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

        val offsetBeforeArrow = harness.offset
        imageNode().performKeyInput { pressKey(Key.DirectionLeft) }
        compose.waitForIdle()
        assertEquals(0, harness.pager.currentPage)
        assertNotEquals(offsetBeforeArrow, harness.offset)

        imageNode().performKeyInput { pressKey(Key.Minus) }
        compose.waitForIdle()
        assertTrue(harness.zoom.zoomable.isZoomed)
        assertTrue("Zoom in" in actionLabels())

        imageNode().performKeyInput { pressKey(Key.Zero) }
        compose.waitForIdle()
        assertFalse(harness.zoom.zoomable.isZoomed)
        assertEquals("Fitted to screen", stateDescription())
        assertFalse("Fit image" in actionLabels())
        assertNotNull(pagerConfig().getOrNull(SemanticsActions.PageRight))

        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitForIdle()
        assertEquals(1, harness.pager.currentPage)
        imageNode("Photo 2").assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun reducedMotionSingleImageDragMovesImageWithoutFling() = withTestBitmaps {
        val harness = renderViewer(pageCount = 1, animationScale = 0f)
        settleAtTwoX(harness)

        val beforeOffset = harness.offset

        val offsetAtRelease = harness.swipeAndRelease(settleMillis = 500L)
        val afterAdvanceOffset = harness.offset
        assertTrue(offsetAtRelease.x > beforeOffset.x + 10f)
        assertTrue(abs(afterAdvanceOffset.x - offsetAtRelease.x) < 0.5f)
        assertTrue(abs(afterAdvanceOffset.y - offsetAtRelease.y) < 0.5f)
        assertEquals(ScrollEdge(Edge.NONE, Edge.NONE), harness.zoom.zoomable.scrollEdge)
        assertEquals("200%", stateDescription())
    }
}
