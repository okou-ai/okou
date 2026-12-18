package ai.okou.android.artifacts

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.state.ArtifactImageViewerState
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

    @Test
    fun activeAnimatedImagePlaysDisablesSubsamplingAndPausesBelowResumed() =
        withRecordedDecodes { recorder ->
            val maxLifecycle = mutableStateOf(Lifecycle.State.RESUMED)
            val sourceFile =
                pinnedFile("active.gif", AnimatedImageTestFixtures.animatedGif, "active-gif")
            lateinit var zoom: ZoomState

            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                        ScopedEntryLifecycleOwner(maxLifecycle.value) {
                            Surface(Modifier.size(320.dp, 240.dp)) {
                                zoom = rememberZoomState()
                                ImageViewerPage(
                                    source = MediaImageSource(sourceFile = sourceFile),
                                    description = "Animated clip",
                                    zoom = zoom,
                                    viewer = remember { ArtifactImageViewerState() },
                                    modifier = Modifier,
                                    animationScale = 1f,
                                )
                            }
                        }
                    }
                }
            }

            awaitCondition(recorder, "Expected active animated image to start playing") {
                recorder.animatables.lastOrNull()?.isRunning == true
            }
            compose.waitForIdle()
            val animatable = recorder.animatables.last()
            assertTrue(recorder.requests.contains(true))
            assertTrue(animatable.isRunning)
            assertNull(zoom.subsampling.subsamplingImage)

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
        lateinit var zoom: ZoomState

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                    Surface(Modifier.size(320.dp, 240.dp)) {
                        zoom = rememberZoomState()
                        ImageViewerPage(
                            source = MediaImageSource(sourceFile = sourceFile),
                            description = "Animated WebP",
                            zoom = zoom,
                            viewer = remember { ArtifactImageViewerState() },
                            modifier = Modifier,
                            animationScale = viewerScale.floatValue,
                        )
                    }
                }
            }
        }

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
        assertNull(zoom.subsampling.subsamplingImage)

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

            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                        Surface(Modifier.size(320.dp, 240.dp)) {
                            val zoom = rememberZoomState()
                            val viewer = remember { ArtifactImageViewerState() }
                            ImageViewerPage(
                                source = MediaImageSource(sourceFile = sourceFile),
                                description = "Gallery GIF",
                                zoom = if (active.value) zoom else null,
                                viewer = if (active.value) viewer else null,
                                modifier = Modifier,
                                animationScale = 1f,
                            )
                        }
                    }
                }
            }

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
        lateinit var zoom: ZoomState

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalPlatformAnimationScale provides motionScale) {
                    Surface(Modifier.size(320.dp, 240.dp)) {
                        zoom = rememberZoomState()
                        ImageViewerPage(
                            source = MediaImageSource(sourceFile = sourceFile),
                            description = "Static photo",
                            zoom = zoom,
                            viewer = remember { ArtifactImageViewerState() },
                            modifier = Modifier,
                            animationScale = 1f,
                        )
                    }
                }
            }
        }

        awaitCondition(recorder, "Expected static PNG to configure zoom subsampling") {
            zoom.subsampling.subsamplingImage != null
        }
        compose.waitForIdle()
        assertTrue(recorder.requests.isNotEmpty())
        assertTrue(recorder.requests.all { !it })
        assertTrue(recorder.animatables.isEmpty())
        assertNotNull(zoom.subsampling.subsamplingImage)
    }

    @Test
    fun animatedImageBadgeFitsLargeTextWithoutClippingOrMergedSemantics() {
        val kind = mutableStateOf(AnimatedImageBadgeKind.Gif)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                    Box(Modifier.width(320.dp)) { AnimatedImageBadge(kind = kind.value) }
                }
            }
        }

        fun assertUnclippedBadge(label: String) {
            compose.onNodeWithText(label).assertDoesNotExist()
            val text = compose.onNodeWithText(label, useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            text.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            val layout = layouts.single()
            val bounds = text.fetchSemanticsNode().boundsInRoot
            assertFalse("$label overflowed vertically", layout.didOverflowHeight)
            assertEquals("$label was clipped", layout.size.height.toFloat(), bounds.height, 1f)
            assertFalse("$label was ellipsized", layout.isLineEllipsized(0))
        }

        assertUnclippedBadge("GIF")
        compose.runOnIdle { kind.value = AnimatedImageBadgeKind.Animated }
        assertUnclippedBadge("Animated")
    }
}
