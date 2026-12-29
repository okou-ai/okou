package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.AnimatedImageTestFixtures as Images
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.state.ArtifactImageViewerState
import android.graphics.Color
import android.graphics.drawable.*
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.InputMode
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

    private fun AnimatedDecoderRecorder.awaitPlaying(detail: String): FakeAnimatableDrawable {
        awaitCondition(this, detail) { animatables.lastOrNull()?.isRunning == true }
        compose.waitForIdle()
        return animatables.last().also { assertTrue(it.isRunning) }
    }

    private fun applyAndIdle(update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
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
}
