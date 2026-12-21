package ai.okou.android.artifacts

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.state.ArtifactImageViewerState
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = MediaTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerZoomTransitionTest {
    private val motionScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = motionScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    private fun customActions() =
        compose
            .onNodeWithTag("artifact_image_transform")
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]

    private fun customAction(label: String) = customActions().single { it.label == label }

    private fun hasCustomAction(label: String) = customActions().any { it.label == label }

    private fun renderViewer(
        thumbnail: Bitmap,
        width: () -> Dp = { 240.dp },
        height: Dp = 160.dp,
        fallbackBitmap: () -> Bitmap? = { null },
    ): ZoomState {
        lateinit var zoom: ZoomState
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                    Surface(Modifier.size(width(), height)) {
                        zoom = rememberZoomState()
                        ImageViewerPage(
                            source =
                                MediaImageSource(
                                    fallbackBitmap = fallbackBitmap(),
                                    thumbnail = thumbnail,
                                ),
                            description = "Photo",
                            zoom = zoom,
                            viewer = remember { ArtifactImageViewerState() },
                            modifier = Modifier,
                            animationScale = 1f,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        return zoom
    }

    private inline fun withManualClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun zoomInActionSurvivesImmediateImageDimensionsUpgrade() = withTestBitmaps {
        val thumbnail = solid(120, 80, Color.BLUE)
        val original = solid(360, 240, Color.RED)
        val originalBitmap = mutableStateOf<Bitmap?>(null)
        val zoom = renderViewer(thumbnail = thumbnail, fallbackBitmap = { originalBitmap.value })

        val expectedRelativeScale = zoom.zoomable.mediumScale / zoom.zoomable.minScale
        val zoomIn = customAction("Zoom in")
        assertFalse(hasCustomAction("Fit image"))

        withManualClock {
            compose.runOnIdle { assertTrue(zoomIn.action()) }
            assertFalse(zoom.zoomable.isZoomed)

            compose.runOnIdle { Snapshot.withMutableSnapshot { originalBitmap.value = original } }
            compose.mainClock.advanceTimeByFrame()
        }
        compose.waitForIdle()

        assertTrue(zoom.zoomable.isZoomed)
        assertEquals(
            expectedRelativeScale,
            zoom.zoomable.transform.scaleX / zoom.zoomable.minScale,
            0.05f,
        )
        assertTrue(hasCustomAction("Fit image"))
    }

    @Test
    fun fitImageActionSurvivesImmediateViewportResize() = withTestBitmaps {
        val thumbnail = solid(160, 80, Color.BLUE)
        val viewportWidth = mutableStateOf(240.dp)
        val zoom =
            renderViewer(
                thumbnail = thumbnail,
                width = { viewportWidth.value },
                height = 240.dp,
            )

        val zoomIn = customAction("Zoom in")
        compose.runOnIdle { assertTrue(zoomIn.action()) }
        compose.waitForIdle()
        assertTrue(zoom.zoomable.isZoomed)
        val fitImage = customAction("Fit image")

        withManualClock {
            compose.runOnIdle { assertTrue(fitImage.action()) }
            assertTrue(zoom.zoomable.isZoomed)

            compose.runOnIdle { Snapshot.withMutableSnapshot { viewportWidth.value = 320.dp } }
            compose.mainClock.advanceTimeByFrame()
        }
        compose.waitForIdle()

        assertFalse(zoom.zoomable.isZoomed)
        assertFalse(hasCustomAction("Fit image"))
        assertTrue(hasCustomAction("Zoom in"))
    }

    @Test
    fun keyPlusZoomsAndKeyZeroFitsReadyImage() = withTestBitmaps {
        val thumbnail = solid(160, 80, Color.BLUE)
        val zoom = renderViewer(thumbnail = thumbnail)

        val image = compose.onNodeWithTag("artifact_image_transform")
        image.assertIsFocused()
        assertTrue(hasCustomAction("Zoom in"))

        image.performKeyInput { pressKey(Key.Plus) }
        compose.waitForIdle()
        assertTrue(zoom.zoomable.isZoomed)
        assertTrue(hasCustomAction("Fit image"))

        image.performKeyInput { pressKey(Key.Zero) }
        compose.waitForIdle()
        assertFalse(zoom.zoomable.isZoomed)
        assertFalse(hasCustomAction("Fit image"))
    }
}
