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
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.zoom.Edge
import com.github.panpf.zoomimage.zoom.ScrollEdge
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    private fun stateDescription(): String? =
        imageConfig().getOrNull(SemanticsProperties.StateDescription)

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
