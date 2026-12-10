package ai.okou.android

import android.graphics.Bitmap
import android.graphics.RenderNode
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspacePreviewRecordingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun phoneHomeAndSearchEachTraverseTheBodyOnceForSoftwarePlayback() {
        lateinit var graphics: GraphicsContext
        compose.setContent {
            val context = LocalGraphicsContext.current
            SideEffect { graphics = context }
        }
        compose.runOnIdle {
            val shared = WorkspaceBackPreview()
            val outer = WorkspacePageSnapshot(graphics, sharedBackPreview = shared)
            val phone =
                WorkspacePageSnapshot(
                    graphics,
                    captureBackPreview = true,
                    sharedBackPreview = shared,
                )
            val home = WorkspacePageSnapshot(graphics, captureBackPreview = true)
            val search = WorkspacePageSnapshot(graphics)
            val frame = RenderNode("Workspace preview test")
            val size = Size(400f, 640f)
            try {
                for ((body, color) in listOf(home to Color.Red, search to Color.Blue)) {
                    var softwareDraws = 0
                    val canvas = frame.beginRecording(size.width.toInt(), size.height.toInt())
                    try {
                        assertTrue(canvas.isHardwareAccelerated)
                        CanvasDrawScope().draw(
                            Density(1f),
                            LayoutDirection.Ltr,
                            Canvas(canvas),
                            size,
                        ) {
                            val scope = this
                            outer.record(
                                Content(scope) {
                                    phone.record(
                                        Content(scope) {
                                            body.record(
                                                Content(scope) {
                                                    if (
                                                        !drawContext.canvas.nativeCanvas
                                                            .isHardwareAccelerated
                                                    ) {
                                                        softwareDraws++
                                                    }
                                                    drawRect(color)
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        }
                    } finally {
                        frame.endRecording()
                    }
                    assertEquals("Software traversals for $color", 1, softwareDraws)
                    assertEquals(color.toArgb(), previewPixel(phone))
                    assertEquals(color.toArgb(), previewPixel(outer))
                }
                phone.release()
                assertEquals(Color.Blue.toArgb(), previewPixel(outer))
                assertEquals(Color.Red.toArgb(), previewPixel(home))
            } finally {
                frame.discardDisplayList()
                search.release()
                home.release()
                phone.release()
                outer.release()
            }
        }
    }

    private fun previewPixel(snapshot: WorkspacePageSnapshot): Int {
        val bitmap = Bitmap.createBitmap(400, 640, Bitmap.Config.ARGB_8888)
        return try {
            CanvasDrawScope().draw(
                Density(1f),
                LayoutDirection.Ltr,
                Canvas(android.graphics.Canvas(bitmap)),
                Size(400f, 640f),
            ) {
                snapshot.draw(this, usePreview = true)
            }
            bitmap.getPixel(200, 320)
        } finally {
            bitmap.recycle()
        }
    }

    private class Content(scope: DrawScope, private val draw: DrawScope.() -> Unit) :
        ContentDrawScope, DrawScope by scope {
        override fun drawContent() = draw()
    }
}
