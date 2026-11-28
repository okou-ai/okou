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
import build.raft.mermaid.core.MermaidDiagramType
import build.raft.mermaid.core.MermaidParseResult
import build.raft.mermaid.core.MermaidParser
import build.raft.mermaid.core.SequenceDiagram
import build.raft.mermaid.layout.DiagramPalette
import build.raft.mermaid.layout.DrawEllipse
import build.raft.mermaid.layout.DrawLine
import build.raft.mermaid.layout.DrawPath
import build.raft.mermaid.layout.DrawPolygon
import build.raft.mermaid.layout.DrawPolyline
import build.raft.mermaid.layout.DrawRect
import build.raft.mermaid.layout.DrawText
import build.raft.mermaid.layout.LayoutConfig
import build.raft.mermaid.layout.LayoutScene
import build.raft.mermaid.layout.SceneColor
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
private const val MaxDiagramItems = 200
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
        val source = request.source
        if (source.length > 50_000 || source.lineSequence().take(501).count() > 500) return null

        when (MermaidParser.detectType(source)) {
            MermaidDiagramType.FLOWCHART -> {
                // Bound grouped-edge expansion before the parser creates the Cartesian product.
                if (source.count { it == '&' } > MaxDiagramItems) return null
            }
            MermaidDiagramType.SEQUENCE -> Unit
            else -> return null
        }

        val parsed = MermaidParser.parse(source) as? MermaidParseResult.Success ?: return null
        val diagram =
            when (val model = parsed.diagram) {
                is FlowchartDiagram -> {
                    if (
                        model.nodes.isEmpty() ||
                            model.nodes.size + model.subgraphs.size > MaxDiagramItems ||
                            model.edges.size > MaxDiagramItems
                    )
                        return null
                    model.withDecisionColors(request)
                }
                is SequenceDiagram -> {
                    if (
                        model.actors.isEmpty() ||
                            model.actors.size > MaxDiagramItems ||
                            model.events.size > MaxDiagramItems
                    )
                        return null
                    model
                }
                else -> return null
            }
        currentCoroutineContext().ensureActive()
        val scene =
            SimpleMermaidLayout.layout(diagram, mermaidTextMeasurer(textMeasurer), diagramLayout)
        currentCoroutineContext().ensureActive()
        val (width, height) = scene
        val pixels = width * height
        if (width <= 0 || height <= 0 || !pixels.isFinite() || scene.commands.isEmpty()) return null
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

private fun LayoutScene.withColors(request: MermaidRenderRequest): LayoutScene {
    val surface = request.surface.sceneColor()
    val card = request.card.sceneColor()
    val text = request.text.sceneColor()
    val muted = request.muted.sceneColor()
    fun SceneColor.shapeColor() =
        when (value) {
            DiagramPalette.SURFACE,
            DiagramPalette.SURFACE_STRONG -> surface
            DiagramPalette.CANVAS -> card
            DiagramPalette.INK,
            DiagramPalette.OUTLINE,
            DiagramPalette.FAINT,
            DiagramPalette.MUTED -> muted
            else -> this
        }
    fun SceneColor.textColor() =
        when (value) {
            DiagramPalette.INK -> text
            DiagramPalette.CANVAS -> surface
            else -> this
        }

    return copy(
        commands =
            commands.map { command ->
                when (command) {
                    is DrawRect ->
                        command.copy(
                            fill = command.fill.shapeColor(),
                            stroke = command.stroke.shapeColor(),
                        )
                    is DrawEllipse ->
                        command.copy(
                            fill = command.fill.shapeColor(),
                            stroke = command.stroke.shapeColor(),
                        )
                    is DrawLine -> command.copy(stroke = command.stroke.shapeColor())
                    is DrawPath -> command.copy(stroke = command.stroke.shapeColor())
                    is DrawPolygon -> command.copy(fill = command.fill.shapeColor())
                    is DrawPolyline -> command.copy(stroke = command.stroke.shapeColor())
                    is DrawText ->
                        command.copy(
                            style = command.style.copy(color = command.style.color.textColor()),
                        )
                }
            },
    )
}

private fun Int.sceneColor(): SceneColor =
    SceneColor("#${(this and 0xFFFFFF).toString(16).padStart(6, '0')}")
