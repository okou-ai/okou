package ai.okou.android.artifacts

import ai.okou.android.TestOkouApplication
import ai.okou.android.rememberSystemAnimationScale
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.panpf.zoomimage.compose.rememberZoomState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerMotionTest {
    private val cachedMotion =
        object : MotionDurationScale {
            override val scaleFactor = 0f
        }
    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(cachedMotion))

    @Test
    fun reopeningTheViewerReadsTheSystemMotionSettingForItsSkeleton() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val saved = Settings.Global.getString(resolver, setting)
        val open = mutableStateOf(true)
        val colors = lightColorScheme()
        val skeleton = compose.onNodeWithTag("artifact_image_loading_skeleton")
        fun sampleColor() =
            skeleton.captureToImage().toPixelMap().let {
                it[it.width / 2, it.height / 2]
            }
        compose.mainClock.autoAdvance = false
        try {
            Settings.Global.putFloat(resolver, setting, 1f)
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    if (open.value) {
                        Surface(Modifier.size(320.dp, 300.dp)) {
                            ImageViewerPage(
                                preview = null,
                                model = null,
                                description = "Photo",
                                zoom = rememberZoomState(),
                                viewer = null,
                                modifier = Modifier,
                                animationScale = rememberSystemAnimationScale(),
                            )
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeBy(352)
            val firstShade = sampleColor()
            compose.mainClock.advanceTimeBy(600)
            assertNotEquals(firstShade, sampleColor())
            compose.runOnIdle { Snapshot.withMutableSnapshot { open.value = false } }
            compose.mainClock.advanceTimeByFrame()
            skeleton.assertDoesNotExist()

            Settings.Global.putFloat(resolver, setting, 0f)
            compose.runOnIdle { Snapshot.withMutableSnapshot { open.value = true } }
            compose.mainClock.advanceTimeBy(352)
            repeat(2) {
                assertEquals(colors.surfaceContainerHigh, sampleColor())
                compose.mainClock.advanceTimeBy(800)
            }
        } finally {
            Settings.Global.putString(resolver, setting, saved)
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun videoViewerSkeletonPulsesWhenActiveAndStaysStaticWhenAdjacentOrReducedMotion() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val saved = Settings.Global.getString(resolver, setting)
        val active = mutableStateOf(false)
        val colors = lightColorScheme()
        val skeleton = compose.onNodeWithTag("artifact_video_loading_skeleton")
        fun sampleColor() =
            skeleton.captureToImage().toPixelMap().let {
                it[it.width / 2, it.height / 2]
            }
        compose.mainClock.autoAdvance = false
        try {
            Settings.Global.putFloat(resolver, setting, 1f)
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    Surface(Modifier.size(320.dp, 300.dp)) {
                        VideoViewerPage(
                            preview = null,
                            model = null,
                            description = "Walkthrough",
                            modifier = Modifier,
                            active = active.value,
                            paging = false,
                            autoPlay = false,
                        )
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(colors.surfaceContainerHigh, sampleColor())
            compose.mainClock.advanceTimeBy(800)
            assertEquals(colors.surfaceContainerHigh, sampleColor())

            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = true } }
            compose.mainClock.advanceTimeBy(352)
            val firstShade = sampleColor()
            compose.mainClock.advanceTimeBy(600)
            assertNotEquals(firstShade, sampleColor())

            Settings.Global.putFloat(resolver, setting, 0f)
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            compose.mainClock.advanceTimeByFrame()
            repeat(2) {
                assertEquals(colors.surfaceContainerHigh, sampleColor())
                compose.mainClock.advanceTimeBy(800)
            }
        } finally {
            Settings.Global.putString(resolver, setting, saved)
            compose.mainClock.autoAdvance = true
        }
    }
}
