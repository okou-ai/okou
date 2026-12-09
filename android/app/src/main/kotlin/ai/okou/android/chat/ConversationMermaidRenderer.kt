package ai.okou.android.chat

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import build.raft.mermaid.compose.drawMermaidScene
import build.raft.mermaid.compose.mermaidTextMeasurer
import build.raft.mermaid.core.FlowNodeShape
import build.raft.mermaid.core.FlowchartDiagram
import build.raft.mermaid.layout.LayoutConfig
import build.raft.mermaid.layout.simple.SimpleMermaidLayout
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val CacheBytes = 16 * 1024 * 1024
private const val MaxBitmapSide = 2560.0
private const val MaxBitmapPixels = 2_000_000.0
private val diagramDensity = Density(1f)
private val diagramLayout = LayoutConfig(padding = 8.0, nodeGap = 24.0)

internal data class MermaidRenderRequest(
    val source: String,
    val surface: Int,
    val card: Int,
    val text: Int,
    val muted: Int,
    val accent: Int,
    val accentText: Int,
)

internal data class MermaidRenderResult(val bitmap: Bitmap?)

internal class ConversationMermaidRenderer(context: Context) {
    private val rendering = Mutex()
    private val textMeasurer by lazy {
        TextMeasurer(
            createFontFamilyResolver(context),
            LocaleList(context.resources.configuration.locales.toLanguageTags()),
            diagramDensity,
            LayoutDirection.Ltr,
            cacheSize = 0,
        )
    }
    private val cache =
        object : LruCache<MermaidRenderRequest, MermaidRenderResult>(CacheBytes) {
            override fun sizeOf(key: MermaidRenderRequest, value: MermaidRenderResult): Int =
                maxOf(128 * 1024, key.source.length * 2 + (value.bitmap?.allocationByteCount ?: 0))
        }

    fun cached(request: MermaidRenderRequest): MermaidRenderResult? = cache.get(request)

    suspend fun render(request: MermaidRenderRequest): MermaidRenderResult = rendering.withLock {
        cached(request)?.let {
            return@withLock it
        }
        val bitmap =
            withContext(Dispatchers.Default) {
                try {
                    draw(request)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: RuntimeException) {
                    // Malformed diagram input always leaves its source available.
                    null
                }
            }
        MermaidRenderResult(bitmap).also { cache.put(request, it) }
    }

    private suspend fun draw(request: MermaidRenderRequest): Bitmap? {
        val parsed = parseConversationMermaid(request.source) ?: return null
        val diagram = if (parsed is FlowchartDiagram) parsed.withDecisionColors(request) else parsed
        currentCoroutineContext().ensureActive()
        val scene =
            SimpleMermaidLayout.layout(diagram, mermaidTextMeasurer(textMeasurer), diagramLayout)
        currentCoroutineContext().ensureActive()
        if (!scene.withinRenderBudget()) return null
        val (width, height) = scene
        val pixels = width * height
        val scale = minOf(3.0, MaxBitmapSide / maxOf(width, height), sqrt(MaxBitmapPixels / pixels))
        val image =
            ImageBitmap(
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
            )
        CanvasDrawScope().draw(
            diagramDensity,
            LayoutDirection.Ltr,
            Canvas(image),
            Size(image.width.toFloat(), image.height.toFloat()),
        ) {
            drawRect(Color(request.card))
            drawMermaidScene(scene.withColors(request), textMeasurer, scale.toFloat())
        }
        return image.asAndroidBitmap()
    }
}

private fun FlowchartDiagram.withDecisionColors(request: MermaidRenderRequest): FlowchartDiagram {
    val decisionStyle =
        listOf(
            "fill:${request.accent.sceneColor().value}",
            "color:${request.accentText.sceneColor().value}",
        )
    return copy(
        nodes =
            nodes.map { node ->
                if (node.shape == FlowNodeShape.DIAMOND)
                    node.copy(styles = decisionStyle + node.styles)
                else node
            },
    )
}
