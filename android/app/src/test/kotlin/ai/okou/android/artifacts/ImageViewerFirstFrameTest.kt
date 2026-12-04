package ai.okou.android.artifacts

import ai.okou.android.TestOkouApplication
import ai.okou.android.state.ArtifactImageViewerState
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View.MeasureSpec
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ComposeView
import androidx.test.core.app.ActivityScenario
import com.github.panpf.zoomimage.compose.ZoomState
import com.github.panpf.zoomimage.compose.rememberZoomState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerFirstFrameTest {
    @Test
    fun firstFrameFitsAndTheOriginalKeepsTheZoomedThumbnailDetail() {
        val effects = StandardTestDispatcher()
        val recomposer = Recomposer(effects)
        val renders = StandardTestDispatcher()
        val clock = BroadcastFrameClock()
        val runner =
            CoroutineScope(renders + clock).launch { recomposer.runRecomposeAndApplyChanges() }
        val thumbnail = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
        val original = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        val frame = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
        try {
            thumbnail.eraseColor(Color.BLUE)
            Canvas(thumbnail).drawRect(100f, 20f, 140f, 35f, Paint().apply { color = Color.YELLOW })
            original.eraseColor(Color.RED)
            Canvas(original).drawRect(200f, 60f, 280f, 105f, Paint().apply { color = Color.GREEN })
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val preview = mutableStateOf<ArtifactPreviewState?>(null)
                    lateinit var zoom: ZoomState
                    val view = ComposeView(activity)
                    view.setParentCompositionContext(recomposer)
                    view.setContent {
                        MaterialTheme {
                            zoom = rememberZoomState()
                            ImageViewerPage(
                                preview = preview.value,
                                model = null,
                                description = "Photo",
                                zoom = zoom,
                                viewer = remember { ArtifactImageViewerState() },
                                modifier = Modifier,
                                animationScale = 1f,
                                thumbnail = thumbnail,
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
                    drawFrame()

                    val columns =
                        (0 until frame.width).filter {
                            frame.getPixel(it, frame.height / 2) == Color.BLUE
                        }
                    val rows =
                        (0 until frame.height).filter {
                            frame.getPixel(frame.width / 2, it) == Color.BLUE
                        }
                    assertEquals((0 until 240).toList(), columns)
                    assertEquals((20 until 140).toList(), rows)

                    effects.scheduler.runCurrent()
                    drawFrame()
                    runBlocking {
                        zoom.zoomable.locate(Offset(120f, 40f), zoom.zoomable.minScale * 2f)
                    }
                    drawFrame()
                    assertEquals(Color.BLUE, frame.getPixel(120, 5))
                    assertEquals(Color.YELLOW, frame.getPixel(120, 40))
                    preview.value =
                        ArtifactPreviewState(
                            "photo",
                            null,
                            content = ArtifactContent.Image(original),
                        )
                    drawFrame()

                    fun checkOriginalCrop() {
                        assertEquals(Color.GREEN, frame.getPixel(120, 40))
                        assertEquals(Color.RED, frame.getPixel(40, 40))
                        assertEquals(Color.RED, frame.getPixel(120, 100))
                    }
                    checkOriginalCrop()
                    effects.scheduler.runCurrent()
                    drawFrame()
                    checkOriginalCrop()
                }
            }
        } finally {
            recomposer.cancel()
            runner.cancel()
            renders.scheduler.runCurrent()
            effects.scheduler.runCurrent()
            frame.recycle()
            original.recycle()
            thumbnail.recycle()
        }
    }
}
