package ai.okou.android.screenshots

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.VideoViewerPage
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun mediaLoading() {
        capture("normal", 1f, false, false)
        capture("reduced", 0f, false, false)
        capture("light-large", 0f, false, true)
        capture("dark-large", 0f, true, true)
    }

    private fun capture(name: String, motion: Float, dark: Boolean, large: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
            activity.onActivity {
                it.setContent {
                    OkouTheme(dark = dark) {
                        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
                            val density =
                                if (large) Density(constraints.maxWidth / 320f, 2f)
                                else LocalDensity.current
                            val scale = remember { mutableFloatStateOf(motion) }
                            CompositionLocalProvider(
                                LocalPlatformAnimationScale provides scale,
                                LocalDensity provides density,
                            ) {
                                Gallery()
                            }
                        }
                    }
                }
            }
            fun frame(kind: String, resource: Int) {
                val label = instrumentation.targetContext.getString(resource)
                check(device.wait(Until.hasObject(By.descContains(label)), 10000L)) {
                    "Missing $label in $name"
                }
                instrumentation.waitForIdleSync()
                ScreenshotCapture.capture("$name-$kind.png")
            }
            frame("image", R.string.artifact_image_loading)
            val width = device.displayWidth
            val y = device.displayHeight / 2
            check(device.swipe(width * 4 / 5, y, width / 5, y, 35))
            frame("video", R.string.inline_video_loading)
        }
    }

    @Composable
    private fun Gallery() {
        val pager = rememberPagerState { 2 }
        ImageViewerGroup(
            pager,
            wide = false,
            back = {},
            activeUnavailable = false,
            mixedTypes = true,
            keepNeighbors = true,
            toolbar = { _, _ ->
                ImageViewerToolbar(
                    R.string.back,
                    {},
                    false,
                    false,
                    null,
                    false,
                    null,
                    null,
                    null,
                    null,
                    scopeTitle = "Files",
                )
            },
        ) { index, zoom, viewer, actions, modifier, scale ->
            if (index == 0) {
                ImageViewerPage(
                    null,
                    null,
                    "Photo",
                    zoom,
                    viewer,
                    modifier,
                    scale,
                    pagingActions = actions,
                )
            } else {
                VideoViewerPage(
                    null,
                    null,
                    "Clip",
                    modifier,
                    active = pager.settledPage == index,
                    paging = pager.isScrollInProgress,
                    autoPlay = false,
                    animationScale = scale,
                    pagingActions = actions,
                )
            }
        }
    }
}
