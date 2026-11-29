package ai.okou.android

import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.MermaidRenderRequest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeMermaidTest {
    @Test
    fun packagedRendererDrawsChineseFlowchartsAndSequenceDiagramsOffline() =
        runBlocking(Dispatchers.Main) {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            val renderer = ConversationMermaidRenderer(app)
            val flowchart = request("flowchart LR\n A[收到回复] --> B{正式回复？} --> C[发送提醒]")

            val flow = renderer.render(flowchart)
            val bitmap = requireNotNull(flow.bitmap)
            assertSame(flow, renderer.render(flowchart))
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            assertTrue(flowchart.surface in pixels)
            assertTrue(flowchart.accent in pixels)
            assertNotNull(renderer.render(request("graph TD\n A & B --> C")).bitmap)
            assertNotNull(
                renderer.render(request("sequenceDiagram\n A->>B: 发送提醒\n B-->>A: 收到")).bitmap,
            )
            assertNull(renderer.render(request("flowchart LR\n A --> B\n B -->")).bitmap)
            assertNull(renderer.render(request("classDiagram\n class Message")).bitmap)
        }

    private fun request(source: String) =
        MermaidRenderRequest(
            source,
            surface = 0xfffcf6f2.toInt(),
            card = 0xfffcefe3.toInt(),
            text = 0xff201b15.toInt(),
            muted = 0xff4f4134.toInt(),
            accent = 0xfffee1bc.toInt(),
            accentText = 0xff251707.toInt(),
        )
}
