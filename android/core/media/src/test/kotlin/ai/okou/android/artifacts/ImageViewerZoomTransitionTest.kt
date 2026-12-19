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

    @Test
    fun zoomInActionSurvivesImmediateImageDimensionsUpgrade() {
        val thumbnail = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        val original = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888)
        val originalBitmap = mutableStateOf<Bitmap?>(null)
        lateinit var zoom: ZoomState
        try {
            thumbnail.eraseColor(Color.BLUE)
            original.eraseColor(Color.RED)
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                        Surface(Modifier.size(240.dp, 160.dp)) {
                            zoom = rememberZoomState()
                            ImageViewerPage(
                                source =
                                    MediaImageSource(
                                        fallbackBitmap = originalBitmap.value,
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
            val expectedRelativeScale = zoom.zoomable.mediumScale / zoom.zoomable.minScale
            val zoomIn = customActions().single { it.label == "Zoom in" }
            assertFalse(customActions().any { it.label == "Fit image" })

            compose.mainClock.autoAdvance = false
            compose.runOnIdle { assertTrue(zoomIn.action()) }
            assertFalse(zoom.zoomable.isZoomed)

            compose.runOnIdle { Snapshot.withMutableSnapshot { originalBitmap.value = original } }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()

            assertTrue(zoom.zoomable.isZoomed)
            assertEquals(
                expectedRelativeScale,
                zoom.zoomable.transform.scaleX / zoom.zoomable.minScale,
                0.05f,
            )
            assertTrue(customActions().any { it.label == "Fit image" })
        } finally {
            compose.mainClock.autoAdvance = true
            original.recycle()
            thumbnail.recycle()
        }
    }

    @Test
    fun fitImageActionSurvivesImmediateViewportResize() {
        val thumbnail = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
        val viewportWidth = mutableStateOf(240.dp)
        lateinit var zoom: ZoomState
        try {
            thumbnail.eraseColor(Color.BLUE)
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                        Surface(Modifier.size(viewportWidth.value, 240.dp)) {
                            zoom = rememberZoomState()
                            ImageViewerPage(
                                source = MediaImageSource(thumbnail = thumbnail),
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
            val zoomIn = customActions().single { it.label == "Zoom in" }
            compose.runOnIdle { assertTrue(zoomIn.action()) }
            compose.waitForIdle()
            assertTrue(zoom.zoomable.isZoomed)
            val fitImage = customActions().single { it.label == "Fit image" }

            compose.mainClock.autoAdvance = false
            compose.runOnIdle { assertTrue(fitImage.action()) }
            assertTrue(zoom.zoomable.isZoomed)

            compose.runOnIdle { Snapshot.withMutableSnapshot { viewportWidth.value = 320.dp } }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()

            assertFalse(zoom.zoomable.isZoomed)
            assertFalse(customActions().any { it.label == "Fit image" })
            assertTrue(customActions().any { it.label == "Zoom in" })
        } finally {
            compose.mainClock.autoAdvance = true
            thumbnail.recycle()
        }
    }

    @Test
    fun keyPlusZoomsAndKeyZeroFitsReadyImage() {
        val thumbnail = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
        lateinit var zoom: ZoomState
        try {
            thumbnail.eraseColor(Color.BLUE)
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                        Surface(Modifier.size(240.dp, 160.dp)) {
                            zoom = rememberZoomState()
                            ImageViewerPage(
                                source = MediaImageSource(thumbnail = thumbnail),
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
            val image = compose.onNodeWithTag("artifact_image_transform")
            image.assertIsFocused()
            assertTrue(customActions().any { it.label == "Zoom in" })

            image.performKeyInput { pressKey(Key.Plus) }
            compose.waitForIdle()
            assertTrue(zoom.zoomable.isZoomed)
            assertTrue(customActions().any { it.label == "Fit image" })

            image.performKeyInput { pressKey(Key.Zero) }
            compose.waitForIdle()
            assertFalse(zoom.zoomable.isZoomed)
            assertFalse(customActions().any { it.label == "Fit image" })
        } finally {
            thumbnail.recycle()
        }
    }
}
