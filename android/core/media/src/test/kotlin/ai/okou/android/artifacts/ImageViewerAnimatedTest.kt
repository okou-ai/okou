package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.AnimatedImageTestFixtures as Images
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.state.ArtifactImageViewerState
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.*
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.*
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import coil3.*
import coil3.annotation.DelicateCoilApi
import coil3.decode.*
import coil3.fetch.SourceFetchResult
import coil3.gif.AnimatedImageDecoder
import coil3.gif.repeatCount
import coil3.memory.MemoryCache
import coil3.request.Options
import com.github.panpf.zoomimage.compose.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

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
    @get:Rule
    val compose = createComposeRule(ComposeUiTestConfig(motion, inputMode = InputMode.Keyboard))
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
        val viewerProbes = AtomicInteger()
        val decoderProbes = AtomicInteger()
        val requests = CopyOnWriteArrayList<Boolean>()
        val repeatCounts = CopyOnWriteArrayList<Int>()
        val animatables = CopyOnWriteArrayList<FakeAnimatableDrawable>()
        private val gated = GatedAnimatedImageDecoderFactory { result ->
            decoderProbes.incrementAndGet()
            isAnimatedSource(result)
        }

        fun classify(file: File): AnimatedImageClassification {
            viewerProbes.incrementAndGet()
            return classifyAnimatedImage(file)
        }

        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader,
        ): Decoder? {
            requests.add(options.allowAnimatedImage)
            val decoder = gated.create(result, options, imageLoader) ?: return null
            assertTrue(decoder is AnimatedImageDecoder)
            repeatCounts.add(options.repeatCount)
            return Decoder {
                val drawable = FakeAnimatableDrawable().also(animatables::add)
                DecodeResult(image = drawable.asImage(), isSampled = false)
            }
        }
    }

    @OptIn(DelicateCoilApi::class)
    private fun withRecordedDecodes(block: (AnimatedDecoderRecorder) -> Unit) {
        val original = SingletonImageLoader.get(mediaTestContext())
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
            val message =
                "$detail (viewerProbes=${recorder.viewerProbes.get()}, " +
                    "decoderProbes=${recorder.decoderProbes.get()}, " +
                    "requests=${recorder.requests}, animatables=$states)"
            throw AssertionError(message, error)
        }
    }

    private fun pinnedFile(name: String, bytes: ByteArray, cacheKey: String): PinnedDiskFile {
        val file = File(temporary.root, name).apply { writeBytes(bytes) }
        return PinnedDiskFile(file, cacheKey, pin = { null }, discardUnreadable = {})
    }

    private fun setViewerContent(
        source: () -> MediaImageSource,
        description: String,
        width: () -> Dp = { 320.dp },
        height: Dp = 240.dp,
        active: () -> Boolean = { true },
        animationScale: () -> Float = { 1f },
        maxLifecycle: (() -> Lifecycle.State)? = null,
        chrome: () -> ViewerPageChrome = { ViewerPageChrome() },
        recorder: AnimatedDecoderRecorder? = null,
    ): () -> ZoomState {
        lateinit var capturedZoom: ZoomState
        val classifier: (File) -> AnimatedImageClassification =
            if (recorder != null) recorder::classify else ::classifyAnimatedImage
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalPlatformAnimationScale provides motionScale,
                    LocalAnimatedImageClassifier provides classifier,
                ) {
                    val page: @Composable () -> Unit = {
                        Surface(Modifier.size(width(), height)) {
                            val zoom = rememberZoomState().also { capturedZoom = it }
                            val viewer = remember { ArtifactImageViewerState() }
                            val isActive = active()
                            ImageViewerPage(
                                source = source(),
                                description = description,
                                zoom = if (isActive) zoom else null,
                                viewer = if (isActive) viewer else null,
                                modifier = Modifier,
                                animationScale = animationScale(),
                                chrome = chrome(),
                            )
                        }
                    }
                    if (maxLifecycle != null)
                        ScopedEntryLifecycleOwner(maxLifecycle(), content = page)
                    else page()
                }
            }
        }
        return { capturedZoom }
    }

    private fun setViewerContent(
        sourceFile: PinnedDiskFile,
        description: String,
        active: () -> Boolean = { true },
        animationScale: () -> Float = { 1f },
        maxLifecycle: (() -> Lifecycle.State)? = null,
        recorder: AnimatedDecoderRecorder? = null,
    ) =
        setViewerContent(
            source = { MediaImageSource(sourceFile = sourceFile) },
            description = description,
            active = active,
            animationScale = animationScale,
            maxLifecycle = maxLifecycle,
            recorder = recorder,
        )

    private fun AnimatedDecoderRecorder.assertStaticDecode() {
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { !it })
        assertTrue(animatables.isEmpty())
    }

    private fun AnimatedDecoderRecorder.awaitPlaying(detail: String): FakeAnimatableDrawable {
        awaitCondition(this, detail) { animatables.lastOrNull()?.isRunning == true }
        compose.waitForIdle()
        return animatables.last().also { assertTrue(it.isRunning) }
    }

    private fun AnimatedDecoderRecorder.awaitFrameZeroCached(
        cacheKey: String,
        detail: String,
    ): Pair<MemoryCache, MemoryCache.Key> {
        val memoryCache = checkNotNull(mediaTestContext().imageLoader.memoryCache)
        val frameZeroKey = MemoryCache.Key(cacheKey, mapOf("viewport" to "320x240", "frame" to "0"))
        awaitCondition(this, detail) { memoryCache[frameZeroKey] != null }
        compose.waitForIdle()
        assertStaticDecode()
        return memoryCache to frameZeroKey
    }

    private fun applyAndIdle(update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
    }

    private fun stepSnapshot(advanceMillis: Long? = null, update: () -> Unit) {
        compose.runOnIdle { Snapshot.withMutableSnapshot(update) }
        if (advanceMillis != null) compose.mainClock.advanceTimeBy(advanceMillis)
        else compose.mainClock.advanceTimeByFrame()
    }

    private fun assertUnclippedText(label: String, checkLineWidth: Boolean = false) {
        val text = compose.onNodeWithText(label, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        text.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        val bounds = text.fetchSemanticsNode().boundsInRoot
        assertFalse("$label overflowed vertically", layout.didOverflowHeight)
        assertEquals("$label was clipped", layout.size.height.toFloat(), bounds.height, 1f)
        for (line in 0 until layout.lineCount) {
            assertFalse("$label was ellipsized", layout.isLineEllipsized(line))
            if (checkLineWidth) {
                val width = layout.getLineRight(line) - layout.getLineLeft(line)
                assertTrue("$label needs $width px in $bounds", width <= bounds.width + 1f)
            }
        }
    }

    @Test
    fun activeAnimatedImagePlaysDisablesSubsamplingAndPausesBelowResumed() =
        withRecordedDecodes { recorder ->
            val maxLifecycle = mutableStateOf(Lifecycle.State.RESUMED)
            val sourceFile = pinnedFile("active.gif", Images.animatedGif, "active-gif")
            val zoom =
                setViewerContent(
                    sourceFile,
                    "Animated clip",
                    maxLifecycle = { maxLifecycle.value },
                    recorder = recorder,
                )
            val animatable =
                recorder.awaitPlaying("Expected active animated image to start playing")
            assertTrue(recorder.requests.contains(true))
            assertEquals(1, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())
            assertEquals(listOf(AnimatedImageDecoder.ENCODED_LOOP_COUNT), recorder.repeatCounts)
            assertNull(zoom().subsampling.subsamplingImage)
            awaitCondition(recorder, "Expected animated viewer zoom action to become ready") {
                hasCustomAction("Zoom in")
            }
            applyAndIdle { assertTrue(customAction("Zoom in").action()) }
            assertTrue(zoom().zoomable.isZoomed)
            assertTrue(animatable.isRunning)
            assertNull(zoom().subsampling.subsamplingImage)
            assertEquals(1, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())
            applyAndIdle { maxLifecycle.value = Lifecycle.State.STARTED }
            assertFalse(animatable.isRunning)
            applyAndIdle { maxLifecycle.value = Lifecycle.State.RESUMED }
            assertTrue(animatable.isRunning)
            assertEquals(1, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())
        }

    @Test
    fun reducedMotionHoldsAnimatedImageOnStaticFirstFrame() = withRecordedDecodes { recorder ->
        val viewerScale = mutableFloatStateOf(0f)
        val zoom =
            setViewerContent(
                pinnedFile("reduced.webp", Images.animatedWebP, "reduced-webp"),
                description = "Animated WebP",
                animationScale = { viewerScale.floatValue },
                recorder = recorder,
            )
        val message = "Expected reduced-motion animated WebP to cache frame 0"
        recorder.awaitFrameZeroCached("reduced-webp", message)
        assertNull(zoom().subsampling.subsamplingImage)
        assertEquals(1, recorder.viewerProbes.get())
        assertEquals(0, recorder.decoderProbes.get())
        // Enabling viewer scale while normal motion is active starts playback.
        applyAndIdle { viewerScale.floatValue = 1f }
        val animatable = recorder.awaitPlaying("Expected animated playback after enabling scale")
        assertEquals(1, recorder.viewerProbes.get())
        assertEquals(0, recorder.decoderProbes.get())
        assertEquals(listOf(AnimatedImageDecoder.ENCODED_LOOP_COUNT), recorder.repeatCounts)
        // Flipping system reduced motion stops playback and holds static frame 0.
        applyAndIdle { motionScale.floatValue = 0f }
        awaitCondition(recorder, "Expected animation to stop under system reduced motion") {
            !animatable.isRunning
        }
        compose.waitForIdle()
        assertFalse(animatable.isRunning)
        assertEquals(1, recorder.animatables.size)
        assertEquals(1, recorder.viewerProbes.get())
        assertEquals(0, recorder.decoderProbes.get())
    }

    @Test
    fun adjacentAnimatedPageStaysStaticThenPlaysWhenActiveWithoutCacheCollision() =
        withRecordedDecodes { recorder ->
            val active = mutableStateOf(false)
            val cacheKey = "adjacent-animated-gif"
            val sourceFile = pinnedFile("adjacent.gif", Images.animatedGif, cacheKey)
            setViewerContent(
                sourceFile,
                "Gallery GIF",
                active = { active.value },
                recorder = recorder,
            )
            val (memoryCache, frameZeroKey) =
                recorder.awaitFrameZeroCached(
                    cacheKey,
                    "Expected adjacent animated GIF to cache frame 0",
                )
            assertNull(memoryCache[MemoryCache.Key(cacheKey, mapOf("viewport" to "320x240"))])
            assertNotNull(memoryCache[frameZeroKey])
            assertEquals(1, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())
            applyAndIdle { active.value = true }
            recorder.awaitPlaying("Expected animated playback when page becomes active")
            assertTrue(recorder.requests.contains(true))
            assertEquals(1, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())
        }

    @Test
    fun staticPngDecodesStaticallyAndEnablesZoomSubsampling() = withRecordedDecodes { recorder ->
        val sourceFile = pinnedFile("static.png", Images.staticPng, "static-png")
        val zoom = setViewerContent(sourceFile, "Static photo", recorder = recorder)
        awaitCondition(recorder, "Expected static PNG to configure zoom subsampling") {
            zoom().subsampling.subsamplingImage != null
        }
        compose.waitForIdle()
        recorder.assertStaticDecode()
        assertNotNull(zoom().subsampling.subsamplingImage)
        assertEquals(1, recorder.viewerProbes.get())
        assertEquals(0, recorder.decoderProbes.get())
    }

    @Test
    fun activeViewerReclassifiesOnReplacementAccessLossAndRetry() =
        withRecordedDecodes { recorder ->
            val file =
                File(temporary.root, "changeable.img").apply { writeBytes(Images.animatedGif) }
            val sourceState =
                mutableStateOf(
                    MediaImageSource(
                        sourceFile = PinnedDiskFile(file, "changeable-v1", { null }, {}),
                    ),
                )
            val chromeState = mutableStateOf(ViewerPageChrome())
            val zoom =
                setViewerContent(
                    source = { sourceState.value },
                    description = "Changeable image",
                    chrome = { chromeState.value },
                    recorder = recorder,
                )

            val firstAnimatable = recorder.awaitPlaying("Expected initial GIF to play")
            assertEquals(1, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())
            assertNull(zoom().subsampling.subsamplingImage)

            // Replace bytes at the same path with a new PinnedDiskFile containing a static PNG.
            file.writeBytes(Images.staticPng)
            applyAndIdle {
                sourceState.value =
                    MediaImageSource(
                        sourceFile = PinnedDiskFile(file, "changeable-v2", { null }, {}),
                    )
            }
            awaitCondition(recorder, "Expected static replacement to enable subsampling") {
                zoom().subsampling.subsamplingImage != null
            }
            compose.waitForIdle()
            assertFalse(firstAnimatable.isRunning)
            assertEquals(2, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())
            assertEquals(1, recorder.animatables.size)

            // Access loss drops the previous classification; recovery classifies fresh.
            applyAndIdle {
                sourceState.value = sourceState.value.copy(problem = ArtifactProblem.Denied)
            }
            awaitCondition(recorder, "Expected unavailable state to clear subsampling") {
                zoom().subsampling.subsamplingImage == null
            }
            compose.onNodeWithText("Image unavailable").assertIsDisplayed()
            file.writeBytes(Images.animatedGif)
            applyAndIdle {
                sourceState.value =
                    MediaImageSource(
                        sourceFile = PinnedDiskFile(file, "changeable-v3", { null }, {}),
                    )
            }
            awaitCondition(recorder, "Expected recovered animated GIF to play") {
                recorder.animatables.size == 2 && recorder.animatables.last().isRunning
            }
            compose.waitForIdle()
            assertEquals(3, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())

            // Retry after a corrupt decode reclassifies even when bytes land in the same file.
            file.writeBytes(byteArrayOf(1, 2, 3, 4))
            val retrySource = PinnedDiskFile(file, "changeable-v4", { null }, {})
            applyAndIdle {
                chromeState.value =
                    ViewerPageChrome(onRetryImage = { file.writeBytes(Images.animatedGif) })
                sourceState.value = MediaImageSource(sourceFile = retrySource)
            }
            awaitCondition(recorder, "Expected retry button after corrupt decode failure") {
                compose
                    .onAllNodesWithTag("artifact_retry_button")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertEquals(4, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())

            compose.onNodeWithTag("artifact_retry_button").performClick()
            awaitCondition(recorder, "Expected retried animated GIF to play") {
                recorder.animatables.size == 3 && recorder.animatables.last().isRunning
            }
            compose.waitForIdle()
            assertEquals(5, recorder.viewerProbes.get())
            assertEquals(0, recorder.decoderProbes.get())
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
        assertUnclippedText("GIF")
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
        val zoom =
            setViewerContent(
                source = {
                    MediaImageSource(fallbackBitmap = fallbackBitmap(), thumbnail = thumbnail)
                },
                description = "Photo",
                width = width,
                height = height,
            )
        compose.waitForIdle()
        return zoom()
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
        val zoom = renderBitmapViewer(thumbnail, fallbackBitmap = { originalBitmap.value })
        val expectedRelativeScale = zoom.zoomable.mediumScale / zoom.zoomable.minScale
        val zoomIn = customAction("Zoom in")
        assertFalse(hasCustomAction("Fit image"))
        withManualClock {
            compose.runOnIdle { assertTrue(zoomIn.action()) }
            assertFalse(zoom.zoomable.isZoomed)
            stepSnapshot { originalBitmap.value = original }
        }
        compose.waitForIdle()
        assertTrue(zoom.zoomable.isZoomed)
        val expected = expectedRelativeScale
        assertEquals(expected, zoom.zoomable.transform.scaleX / zoom.zoomable.minScale, 0.05f)
        assertTrue(hasCustomAction("Fit image"))
    }

    @Test
    fun fitImageActionSurvivesImmediateViewportResize() = withTestBitmaps {
        val thumbnail = solid(160, 80, Color.BLUE)
        val viewportWidth = mutableStateOf(240.dp)
        val zoom = renderBitmapViewer(thumbnail, width = { viewportWidth.value }, height = 240.dp)
        val zoomIn = customAction("Zoom in")
        applyAndIdle { assertTrue(zoomIn.action()) }
        assertTrue(zoom.zoomable.isZoomed)
        val fitImage = customAction("Fit image")
        withManualClock {
            compose.runOnIdle { assertTrue(fitImage.action()) }
            assertTrue(zoom.zoomable.isZoomed)
            stepSnapshot { viewportWidth.value = 320.dp }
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
        if (visible) {
            // String semantics rebuild the paragraph at the maximum allowed width.
            // Compare each centered line's actual span with the visible node instead.
            assertUnclippedText(label, checkLineWidth = true)
        } else {
            compose.onNodeWithText(label, useUnmergedTree = true).assertDoesNotExist()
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
                    if (open.value)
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
            compose.mainClock.advanceTimeBy(352)
            assertLoading("Loading image…", visible = false)
            assertShimmers()
            stepSnapshot { open.value = false }
            skeleton.assertDoesNotExist()
            setScale(0f)
            stepSnapshot(352) { open.value = true }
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
            stepSnapshot(352) { active.value = true }
            assertLoading(label, visible = false)
            assertShimmers()
            setScale(0f)
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            compose.mainClock.advanceTimeByFrame()
            assertLoading(label, visible = true)
            assertStatic()
            stepSnapshot { active.value = false }
            skeleton.assertIsDisplayed()
            compose.onNodeWithText(label, useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithContentDescription(label).assertDoesNotExist()
            stepSnapshot(352) { active.value = true }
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
        motionScale.floatValue = 1f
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
