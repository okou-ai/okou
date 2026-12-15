package ai.okou.android.artifacts

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.TestOkouApplication
import ai.okou.android.rememberSystemAnimationScale
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.panpf.zoomimage.compose.rememberZoomState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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

    private fun assertLoading(label: String, visible: Boolean) {
        compose
            .onNodeWithContentDescription(label)
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
        // Only the container should speak. The visual label is in the unmerged tree.
        compose.onNodeWithText(label).assertDoesNotExist()
        val text = compose.onNodeWithText(label, useUnmergedTree = true)
        if (visible) {
            val layouts = mutableListOf<TextLayoutResult>()
            text.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            // String semantics rebuild the paragraph at the maximum allowed width.
            // Compare each centered line's actual span with the visible node instead.
            val layout = layouts.single()
            val bounds = text.fetchSemanticsNode().boundsInRoot
            assertFalse("$label overflowed vertically", layout.didOverflowHeight)
            assertEquals("$label was clipped", layout.size.height.toFloat(), bounds.height, 1f)
            for (line in 0 until layout.lineCount) {
                assertFalse("$label was ellipsized", layout.isLineEllipsized(line))
                val width = layout.getLineRight(line) - layout.getLineLeft(line)
                assertTrue("$label needs $width px in $bounds", width <= bounds.width + 1f)
            }
        } else {
            text.assertDoesNotExist()
        }
    }

    @Test
    fun startupLabelsFitLargeTextWithMotionDisabled() {
        val video = mutableStateOf(false)
        val scale = mutableFloatStateOf(0f)
        compose.setContent {
            CompositionLocalProvider(
                LocalPlatformAnimationScale provides scale,
                LocalDensity provides Density(1f, fontScale = 2f),
            ) {
                val viewport = Modifier.size(320.dp, 300.dp)
                ArtifactStartupPlaceholder(
                    mode =
                        if (video.value) ArtifactPreviewMode.Video else ArtifactPreviewMode.Image,
                    loading = true,
                    modifier = viewport,
                )
            }
        }
        assertLoading("Loading image…", visible = true)
        compose.runOnIdle { video.value = true }
        assertLoading("Loading video…", visible = true)
    }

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
                it[it.width / 2, 4]
            }
        compose.mainClock.autoAdvance = false
        try {
            Settings.Global.putFloat(resolver, setting, 1f)
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    if (open.value) {
                        Surface(Modifier.size(320.dp, 300.dp)) {
                            ImageViewerPage(
                                source = ViewerMediaSource.Artifact(preview = null, model = null),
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
            assertLoading("Loading image…", visible = false)
            val firstShade = sampleColor()
            compose.mainClock.advanceTimeBy(600)
            assertNotEquals(firstShade, sampleColor())
            compose.runOnIdle { Snapshot.withMutableSnapshot { open.value = false } }
            compose.mainClock.advanceTimeByFrame()
            skeleton.assertDoesNotExist()

            Settings.Global.putFloat(resolver, setting, 0f)
            compose.runOnIdle { Snapshot.withMutableSnapshot { open.value = true } }
            compose.mainClock.advanceTimeBy(352)
            assertLoading("Loading image…", visible = true)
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
                it[it.width / 2, 4]
            }
        compose.mainClock.autoAdvance = false
        try {
            Settings.Global.putFloat(resolver, setting, 1f)
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    Surface(Modifier.size(320.dp, 300.dp)) {
                        VideoViewerPage(
                            source = ViewerMediaSource.Artifact(preview = null, model = null),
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
            val label = "Loading video…"
            compose.onNodeWithText(label, useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithContentDescription(label).assertDoesNotExist()

            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = true } }
            compose.mainClock.advanceTimeBy(352)
            assertLoading(label, visible = false)
            val firstShade = sampleColor()
            compose.mainClock.advanceTimeBy(600)
            assertNotEquals(firstShade, sampleColor())

            Settings.Global.putFloat(resolver, setting, 0f)
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            compose.mainClock.advanceTimeByFrame()
            assertLoading(label, visible = true)
            repeat(2) {
                assertEquals(colors.surfaceContainerHigh, sampleColor())
                compose.mainClock.advanceTimeBy(800)
            }
            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = false } }
            compose.mainClock.advanceTimeByFrame()
            skeleton.assertIsDisplayed()
            compose.onNodeWithText(label, useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithContentDescription(label).assertDoesNotExist()
            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = true } }
            compose.mainClock.advanceTimeBy(352)
            assertLoading(label, visible = true)
        } finally {
            Settings.Global.putString(resolver, setting, saved)
            compose.mainClock.autoAdvance = true
        }
    }
}
