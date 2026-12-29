package ai.okou.android.artifacts

import ai.okou.android.state.ArtifactImageViewerState
import android.graphics.*
import android.graphics.Bitmap
import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.test.core.app.ActivityScenario
import com.github.panpf.zoomimage.compose.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = MediaTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerFirstFrameTest {
    @Test
    fun initialTransformEffectDoesNotResetAZoomStartedBeforeReady() = withTestBitmaps {
        withManualFirstFrame(solid(160, 80, Color.BLUE)) { harness ->
            harness.drawFrame()

            runBlocking { harness.zoom.zoomable.scale(harness.zoom.zoomable.mediumScale) }
            assertTrue(harness.zoom.zoomable.isZoomed)
            val targetScale = harness.zoom.zoomable.mediumScale

            harness.runEffects()
            harness.drawFrame()
            assertTrue(harness.zoom.zoomable.isZoomed)
            assertEquals(targetScale, harness.zoom.zoomable.transform.scaleX, 0.01f)
        }
    }

    @Test
    fun staleFitActionDuringTransitionClearsRestoredZoomAndStaysFittedAcrossNextSwap() =
        withTestBitmaps {
            val thumbnail = solid(120, 80, Color.BLUE)
            val intermediate = solid(180, 120, Color.GREEN)
            val original = solid(360, 240, Color.RED)
            withManualFirstFrame(thumbnail = thumbnail, animationScale = 0f) { harness ->
                harness.settle()
                harness.zoomTo(Offset(60f, 40f), factor = 3f)
                assertTrue(harness.zoom.zoomable.isZoomed)
                val fitImage = harness.imageCustomActions().single { it.label == "Fit image" }

                harness.setOriginal(intermediate)
                harness.drawFrame()
                assertTrue(fitImage.action())

                harness.runEffects()
                harness.drawFrame()
                assertFalse(harness.zoom.zoomable.isZoomed)

                harness.setOriginal(original)
                harness.settle()
                assertFalse(harness.zoom.zoomable.isZoomed)
            }
        }

    private class ManualFirstFrameHarness(
        val frame: Bitmap,
        private val zoomRef: () -> ZoomState,
        private val setOriginalBitmap: (Bitmap?) -> Unit,
        private val readImageNode: () -> SemanticsNode,
        private val dispatchKeyEvent: (KeyEvent) -> Boolean,
        val drawFrame: () -> Unit,
        val runEffects: () -> Unit,
    ) {
        val zoom: ZoomState
            get() = zoomRef()

        fun setOriginal(bitmap: Bitmap?) = setOriginalBitmap(bitmap)

        fun settle() {
            drawFrame()
            runEffects()
            drawFrame()
        }

        fun zoomTo(point: Offset, factor: Float) {
            runBlocking { zoom.zoomable.locate(point, zoom.zoomable.minScale * factor) }
            drawFrame()
        }

        fun imageCustomActions(): List<CustomAccessibilityAction> =
            readImageNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()

        fun imageCustomActionLabels(): List<String> = imageCustomActions().map { it.label }

        fun isImageFocused(): Boolean =
            readImageNode().config.getOrNull(SemanticsProperties.Focused) == true

        fun dispatchKeyDown(keyCode: Int): Boolean =
            dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
    }

    private fun findRootForTest(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val match = findRootForTest(view.getChildAt(index))
                if (match != null) return match
            }
        }
        return null
    }

    private fun findSemanticsNodeByTag(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        for (child in node.children) {
            val match = findSemanticsNodeByTag(child, tag)
            if (match != null) return match
        }
        return null
    }

    private fun withManualFirstFrame(
        thumbnail: Bitmap,
        pagingFocus: ViewerPagingFocus = ViewerPagingFocus(),
        animationScale: Float = 1f,
        block: (ManualFirstFrameHarness) -> Unit,
    ) {
        val effects = StandardTestDispatcher()
        val recomposer = Recomposer(effects)
        val renders = StandardTestDispatcher()
        val clock = BroadcastFrameClock()
        val runner =
            CoroutineScope(renders + clock).launch { recomposer.runRecomposeAndApplyChanges() }
        val frame = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val originalBitmap = mutableStateOf<Bitmap?>(null)
                    lateinit var zoom: ZoomState
                    val view = ComposeView(activity)
                    view.setParentCompositionContext(recomposer)
                    view.setContent {
                        MaterialTheme {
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
                                animationScale = animationScale,
                                pagingFocus = pagingFocus,
                            )
                        }
                    }
                    activity.setContentView(view)
                    // Advance composition and draw without running the pending restoration effect.
                    var frameTime = 0L
                    fun drawFrame() {
                        Snapshot.sendApplyNotifications()
                        renders.scheduler.runCurrent()
                        frameTime += 16_000_000L
                        clock.sendFrame(frameTime)
                        renders.scheduler.runCurrent()
                        view.measure(
                            MeasureSpec.makeMeasureSpec(frame.width, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(frame.height, MeasureSpec.EXACTLY),
                        )
                        view.layout(0, 0, frame.width, frame.height)
                        frame.eraseColor(Color.TRANSPARENT)
                        view.draw(Canvas(frame))
                    }
                    fun readImageNode(): SemanticsNode {
                        val root = checkNotNull(findRootForTest(view))
                        val rootNode = root.semanticsOwner.rootSemanticsNode
                        val node = findSemanticsNodeByTag(rootNode, "artifact_image_transform")
                        return checkNotNull(node)
                    }
                    block(
                        ManualFirstFrameHarness(
                            frame = frame,
                            zoomRef = { zoom },
                            setOriginalBitmap = { originalBitmap.value = it },
                            readImageNode = ::readImageNode,
                            dispatchKeyEvent = view::dispatchKeyEvent,
                            drawFrame = ::drawFrame,
                            runEffects = { effects.scheduler.runCurrent() },
                        ),
                    )
                }
            }
        } finally {
            recomposer.cancel()
            runner.cancel()
            renders.scheduler.runCurrent()
            effects.scheduler.runCurrent()
            frame.recycle()
        }
    }
}

internal class TestBitmaps {
    private val allocated = mutableListOf<Bitmap>()

    fun solid(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            allocated += it
            it.eraseColor(color)
        }

    fun recycleAll() {
        for (index in allocated.lastIndex downTo 0) allocated[index].recycle()
        allocated.clear()
    }
}

internal inline fun withTestBitmaps(block: TestBitmaps.() -> Unit) {
    val bitmaps = TestBitmaps()
    try {
        bitmaps.block()
    } finally {
        bitmaps.recycleAll()
    }
}
