package ai.okou.android.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import build.raft.mermaid.layout.DiagramPalette
import build.raft.mermaid.layout.DrawEllipse
import build.raft.mermaid.layout.DrawLine
import build.raft.mermaid.layout.DrawPath
import build.raft.mermaid.layout.DrawPolygon
import build.raft.mermaid.layout.DrawPolyline
import build.raft.mermaid.layout.DrawRect
import build.raft.mermaid.layout.DrawText
import build.raft.mermaid.layout.LayoutScene
import build.raft.mermaid.layout.SceneColor

internal fun LayoutScene.withColors(request: MermaidRenderRequest): LayoutScene {
    val surface = request.surface.sceneColor()
    val card = request.card.sceneColor()
    val text = request.text.sceneColor()
    val muted = request.muted.sceneColor()
    val background = Color(request.card)
    val dark = background.luminance() < Color(request.text).luminance()
    val grid by lazy { Color(request.muted).tintOver(background, 0.65f) }
    val chartColors = mutableMapOf<String, SceneColor>()

    fun SceneColor.chartColor() =
        when (value) {
            DiagramPalette.BLUE,
            DiagramPalette.GREEN,
            DiagramPalette.RED,
            DiagramPalette.AMBER,
            DiagramPalette.PURPLE,
            DiagramPalette.CYAN ->
                chartColors.getOrPut(value) {
                    if (dark) Color.White.tintOver(toColor(), 0.42f)
                    else Color.Black.tintOver(toColor(), 0.18f)
                }
            DiagramPalette.BLUE_SURFACE,
            DiagramPalette.GREEN_SURFACE,
            DiagramPalette.RED_SURFACE ->
                if (dark) chartColors.getOrPut(value) { toColor().tintOver(background, 0.27f) }
                else this
            // Pie percentages use OnSurface on the slice, so keep dark fills subdued.
            DiagramPalette.BLUE_TINT,
            DiagramPalette.GREEN_TINT,
            DiagramPalette.RED_TINT,
            DiagramPalette.AMBER_TINT,
            DiagramPalette.PURPLE_TINT,
            DiagramPalette.CYAN_TINT ->
                if (dark) chartColors.getOrPut(value) { toColor().tintOver(background, 0.36f) }
                else this
            else -> this
        }

    fun SceneColor.shapeColor() =
        when (value) {
            DiagramPalette.SURFACE,
            DiagramPalette.SURFACE_STRONG,
            DiagramPalette.NEUTRAL_SURFACE -> surface
            DiagramPalette.CANVAS -> card
            DiagramPalette.INK, // SECONDARY is the same default literal.
            DiagramPalette.OUTLINE,
            DiagramPalette.FAINT,
            DiagramPalette.MUTED,
            DiagramPalette.BORDER,
            DiagramPalette.GRID -> muted
            DiagramPalette.GRID_FAINT -> grid
            else -> chartColor()
        }

    fun SceneColor.textColor() =
        when (value) {
            DiagramPalette.INK -> text
            DiagramPalette.MUTED,
            DiagramPalette.FAINT -> muted
            DiagramPalette.CANVAS -> surface
            else -> chartColor()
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

private fun Color.tintOver(background: Color, opacity: Float): SceneColor =
    copy(alpha = opacity).compositeOver(background).toArgb().sceneColor()

private fun SceneColor.toColor(): Color = Color(0xff000000 or value.drop(1).toLong(16))

internal fun Int.sceneColor(): SceneColor =
    SceneColor("#${(this and 0xFFFFFF).toString(16).padStart(6, '0')}")
