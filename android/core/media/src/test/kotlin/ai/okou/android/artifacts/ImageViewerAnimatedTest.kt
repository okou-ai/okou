package ai.okou.android.artifacts

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.rememberSystemAnimationScale
import ai.okou.android.state.ArtifactImageViewerState
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.Options
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = MediaTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerAnimatedTest {
    private val motionScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = motionScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))
    @get:Rule val temporary = TemporaryFolder()

    private class FakeAnimatableDrawable : ColorDrawable(Color.MAGENTA), Animatable {
        @Volatile private var running = false

        override fun getIntrinsicWidth(): Int = 40

        override fun getIntrinsicHeight(): Int = 30

        override fun start() {
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun isRunning(): Boolean = running
    }

    private class AnimatedDecoderRecorder : Decoder.Factory {
        val requests = CopyOnWriteArrayList<Boolean>()
        val animatables = CopyOnWriteArrayList<FakeAnimatableDrawable>()

        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader,
        ): Decoder? {
            requests.add(options.allowAnimatedImage)
            if (!options.allowAnimatedImage) return null
            return Decoder {
                val drawable = FakeAnimatableDrawable().also(animatables::add)
                DecodeResult(image = drawable.asImage(), isSampled = false)
            }
        }
    }

    @OptIn(DelicateCoilApi::class)
    private fun withRecordedDecodes(block: (AnimatedDecoderRecorder) -> Unit) {
        val context = mediaTestContext()
        val original = SingletonImageLoader.get(context)
        val recorder = AnimatedDecoderRecorder()
        SingletonImageLoader.setUnsafe(original.newBuilder().components { add(recorder) }.build())
        try {
            block(recorder)
        } finally {
            SingletonImageLoader.setUnsafe(original)
        }
    }

    private fun awaitCondition(
        recorder: AnimatedDecoderRecorder,
        detail: String,
        condition: () -> Boolean,
    ) {
        try {
            // Compose UI Test v2 waitUntil advances only its TestCoroutineScheduler; drain
            // Robolectric's paused main looper so snapshot notifications and lifecycle-aware
            // Coil state collection progress after Dispatchers.IO work completes.
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                condition()
            }
        } catch (error: ComposeTimeoutException) {
            val states = recorder.animatables.map { it.isRunning }
            val message = "$detail (requests=${recorder.requests}, animatables=$states)"
            throw AssertionError(message, error)
        }
    }

    private fun pinnedFile(name: String, bytes: ByteArray, cacheKey: String): PinnedDiskFile {
        val file = File(temporary.root, name).apply { writeBytes(bytes) }
        return PinnedDiskFile(
            file = file,
            cacheKey = cacheKey,
            pin = { null },
            discardUnreadable = {},
        )
    }

    private fun setViewerContent(
        sourceFile: PinnedDiskFile,
        description: String,
        active: () -> Boolean = { true },
        animationScale: () -> Float = { 1f },
        maxLifecycle: (() -> Lifecycle.State)? = null,
    ): () -> ZoomState {
        lateinit var capturedZoom: ZoomState
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                    val page: @Composable () -> Unit = {
                        Surface(Modifier.size(320.dp, 240.dp)) {
                            val zoom = rememberZoomState().also { capturedZoom = it }
                            val viewer = remember { ArtifactImageViewerState() }
                            val isActive = active()
                            ImageViewerPage(
                                source = MediaImageSource(sourceFile = sourceFile),
                                description = description,
                                zoom = if (isActive) zoom else null,
                                viewer = if (isActive) viewer else null,
                                modifier = Modifier,
                                animationScale = animationScale(),
                            )
                        }
                    }
                    if (maxLifecycle != null) {
                        ScopedEntryLifecycleOwner(maxLifecycle(), content = page)
                    } else {
                        page()
                    }
                }
            }
        }
        return { capturedZoom }
    }

    @Test
    fun activeAnimatedImagePlaysDisablesSubsamplingAndPausesBelowResumed() =
        withRecordedDecodes { recorder ->
            val maxLifecycle = mutableStateOf(Lifecycle.State.RESUMED)
            val sourceFile =
                pinnedFile("active.gif", AnimatedImageTestFixtures.animatedGif, "active-gif")
            val zoom =
                setViewerContent(
                    sourceFile = sourceFile,
                    description = "Animated clip",
                    maxLifecycle = { maxLifecycle.value },
                )

            awaitCondition(recorder, "Expected active animated image to start playing") {
                recorder.animatables.lastOrNull()?.isRunning == true
            }
            compose.waitForIdle()
            val animatable = recorder.animatables.last()
            assertTrue(recorder.requests.contains(true))
            assertTrue(animatable.isRunning)
            assertNull(zoom().subsampling.subsamplingImage)

            compose.runOnIdle { maxLifecycle.value = Lifecycle.State.STARTED }
            compose.waitForIdle()
            assertFalse(animatable.isRunning)

            compose.runOnIdle { maxLifecycle.value = Lifecycle.State.RESUMED }
            compose.waitForIdle()
            assertTrue(animatable.isRunning)
        }

    @Test
    fun reducedMotionHoldsAnimatedImageOnStaticFirstFrame() = withRecordedDecodes { recorder ->
        val viewerScale = mutableFloatStateOf(0f)
        val sourceFile =
            pinnedFile("reduced.webp", AnimatedImageTestFixtures.animatedWebP, "reduced-webp")
        val zoom =
            setViewerContent(
                sourceFile = sourceFile,
                description = "Animated WebP",
                animationScale = { viewerScale.floatValue },
            )

        val memoryCache = checkNotNull(mediaTestContext().imageLoader.memoryCache)
        val frameZeroKey =
            MemoryCache.Key("reduced-webp", mapOf("viewport" to "320x240", "frame" to "0"))
        awaitCondition(recorder, "Expected reduced-motion animated WebP to cache frame 0") {
            memoryCache[frameZeroKey] != null
        }
        compose.waitForIdle()
        assertTrue(recorder.requests.isNotEmpty())
        assertTrue(recorder.requests.all { !it })
        assertTrue(recorder.animatables.isEmpty())
        assertNull(zoom().subsampling.subsamplingImage)

        // Enabling viewer scale while normal motion is active starts playback.
        compose.runOnIdle { viewerScale.floatValue = 1f }
        compose.waitForIdle()
        awaitCondition(recorder, "Expected animated playback after enabling viewer scale") {
            recorder.animatables.lastOrNull()?.isRunning == true
        }
        compose.waitForIdle()
        val animatable = recorder.animatables.last()
        assertTrue(animatable.isRunning)

        // Flipping system reduced motion stops playback and holds static frame 0.
        compose.runOnIdle { motionScale.floatValue = 0f }
        compose.waitForIdle()
        awaitCondition(recorder, "Expected animation to stop under system reduced motion") {
            !animatable.isRunning
        }
        compose.waitForIdle()
        assertFalse(animatable.isRunning)
        assertEquals(1, recorder.animatables.size)
    }

    @Test
    fun adjacentAnimatedPageStaysStaticThenPlaysWhenActiveWithoutCacheCollision() =
        withRecordedDecodes { recorder ->
            val active = mutableStateOf(false)
            val cacheKey = "adjacent-animated-gif"
            val sourceFile =
                pinnedFile("adjacent.gif", AnimatedImageTestFixtures.animatedGif, cacheKey)
            setViewerContent(
                sourceFile = sourceFile,
                description = "Gallery GIF",
                active = { active.value },
            )

            val memoryCache = checkNotNull(mediaTestContext().imageLoader.memoryCache)
            val frameZeroKey =
                MemoryCache.Key(cacheKey, mapOf("viewport" to "320x240", "frame" to "0"))
            awaitCondition(recorder, "Expected adjacent animated GIF to cache frame 0") {
                memoryCache[frameZeroKey] != null
            }
            compose.waitForIdle()
            assertTrue(recorder.requests.isNotEmpty())
            assertTrue(recorder.requests.all { !it })
            assertTrue(recorder.animatables.isEmpty())
            assertNull(memoryCache[MemoryCache.Key(cacheKey, mapOf("viewport" to "320x240"))])
            assertNotNull(memoryCache[frameZeroKey])

            compose.runOnIdle { active.value = true }
            compose.waitForIdle()
            awaitCondition(recorder, "Expected animated playback when page becomes active") {
                recorder.animatables.lastOrNull()?.isRunning == true
            }
            compose.waitForIdle()
            assertTrue(recorder.requests.contains(true))
            assertTrue(recorder.animatables.last().isRunning)
        }

    @Test
    fun staticPngDecodesStaticallyAndEnablesZoomSubsampling() = withRecordedDecodes { recorder ->
        val sourceFile = pinnedFile("static.png", AnimatedImageTestFixtures.staticPng, "static-png")
        val zoom = setViewerContent(sourceFile = sourceFile, description = "Static photo")

        awaitCondition(recorder, "Expected static PNG to configure zoom subsampling") {
            zoom().subsampling.subsamplingImage != null
        }
        compose.waitForIdle()
        assertTrue(recorder.requests.isNotEmpty())
        assertTrue(recorder.requests.all { !it })
        assertTrue(recorder.animatables.isEmpty())
        assertNotNull(zoom().subsampling.subsamplingImage)
    }

    @Test
    fun animatedImageBadgeFitsLargeTextWithoutClippingOrMergedSemantics() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                    Box(Modifier.width(320.dp)) { AnimatedImageBadge() }
                }
            }
        }

        compose.onNodeWithText("GIF").assertDoesNotExist()
        val text = compose.onNodeWithText("GIF", useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        text.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        val bounds = text.fetchSemanticsNode().boundsInRoot
        assertFalse("GIF overflowed vertically", layout.didOverflowHeight)
        assertEquals("GIF was clipped", layout.size.height.toFloat(), bounds.height, 1f)
        assertFalse("GIF was ellipsized", layout.isLineEllipsized(0))
    }

    private fun customActions() =
        compose
            .onNodeWithTag("artifact_image_transform")
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]

    private fun customAction(label: String) = customActions().single { it.label == label }

    private fun hasCustomAction(label: String) = customActions().any { it.label == label }

    private fun renderBitmapViewer(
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
        val zoom =
            renderBitmapViewer(thumbnail = thumbnail, fallbackBitmap = { originalBitmap.value })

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
            renderBitmapViewer(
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
        val zoom = renderBitmapViewer(thumbnail = thumbnail)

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
        motionScale.floatValue = 0f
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
    fun reopeningTheViewerReadsTheSystemMotionSettingForItsSkeleton() =
        withMotionSetting("artifact_image_loading_skeleton") {
            val open = mutableStateOf(true)
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    if (open.value) {
                        Surface(Modifier.size(320.dp, 300.dp)) {
                            ImageViewerPage(
                                source = MediaImageSource(),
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
            assertShimmers()
            compose.runOnIdle { Snapshot.withMutableSnapshot { open.value = false } }
            compose.mainClock.advanceTimeByFrame()
            skeleton.assertDoesNotExist()

            setScale(0f)
            compose.runOnIdle { Snapshot.withMutableSnapshot { open.value = true } }
            compose.mainClock.advanceTimeBy(352)
            assertLoading("Loading image…", visible = true)
            assertStatic()
        }

    @Test
    fun videoViewerSkeletonShimmersWhenActiveAndStaysStaticWhenAdjacentOrReducedMotion() =
        withMotionSetting("artifact_video_loading_skeleton") {
            val active = mutableStateOf(false)
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    Surface(Modifier.size(320.dp, 300.dp)) {
                        VideoViewerPage(
                            source = MediaVideoSource(),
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
            assertStatic()
            val label = "Loading video…"
            compose.onNodeWithText(label, useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithContentDescription(label).assertDoesNotExist()

            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = true } }
            compose.mainClock.advanceTimeBy(352)
            assertLoading(label, visible = false)
            assertShimmers()

            setScale(0f)
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            compose.mainClock.advanceTimeByFrame()
            assertLoading(label, visible = true)
            assertStatic()
            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = false } }
            compose.mainClock.advanceTimeByFrame()
            skeleton.assertIsDisplayed()
            compose.onNodeWithText(label, useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithContentDescription(label).assertDoesNotExist()
            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = true } }
            compose.mainClock.advanceTimeBy(352)
            assertLoading(label, visible = true)
        }

    private inner class MotionScope(tag: String) {
        private val resolver = RuntimeEnvironment.getApplication().contentResolver
        val colors = lightColorScheme()
        private val fill = OkouLightColors.fillHover
        val skeleton = compose.onNodeWithTag(tag)

        fun setScale(scale: Float) {
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)
        }

        fun sampleColor() = skeleton.captureToImage().toPixelMap().let { it[it.width / 2, 4] }

        /** The band crosses the skeleton once in every pass of the shared shimmer. */
        fun assertShimmers() {
            val shades =
                List(8) {
                    compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 8L)
                    sampleColor()
                }
            assertTrue("The skeleton did not change: $shades", shades.toSet().size > 1)
        }

        fun assertStatic() {
            assertEquals(fill, sampleColor())
            compose.mainClock.advanceTimeBy(800)
            assertEquals(fill, sampleColor())
        }
    }

    private fun withMotionSetting(tag: String, block: MotionScope.() -> Unit) {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val saved = Settings.Global.getString(resolver, setting)
        motionScale.floatValue = 0f
        compose.mainClock.autoAdvance = false
        try {
            val scope = MotionScope(tag)
            scope.setScale(1f)
            scope.block()
        } finally {
            Settings.Global.putString(resolver, setting, saved)
            compose.mainClock.autoAdvance = true
            motionScale.floatValue = 1f
        }
    }
}
