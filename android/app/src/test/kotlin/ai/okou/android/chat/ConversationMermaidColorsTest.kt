package ai.okou.android.chat

import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.conversationMermaidExamples
import ai.okou.android.resolvePalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import build.raft.mermaid.layout.DiagramPalette
import build.raft.mermaid.layout.DrawLine
import build.raft.mermaid.layout.DrawPolygon
import build.raft.mermaid.layout.DrawPolyline
import build.raft.mermaid.layout.DrawRect
import build.raft.mermaid.layout.DrawText
import build.raft.mermaid.layout.LayoutConfig
import build.raft.mermaid.layout.LayoutScene
import build.raft.mermaid.layout.SceneColor
import build.raft.mermaid.layout.ScenePoint
import build.raft.mermaid.layout.TextStyle
import build.raft.mermaid.layout.simple.FixedWidthTextMeasurer
import build.raft.mermaid.layout.simple.SimpleMermaidLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMermaidColorsTest {
    @Test
    fun chartsKeepTheirDefaultColorsLegibleAcrossWorkspacePalettes() {
        val pie = layout("pie")
        val xy = layout("xy")
        val gantt = layout("gantt")
        for (palette in UserPreferencesColorTheme.entries) {
            for (dark in listOf(false, true)) {
                val colors = resolvePalette(palette, dark)
                val request =
                    MermaidRenderRequest(
                        "",
                        colors.surface.toArgb(),
                        colors.surfaceContainerLow.toArgb(),
                        colors.onSurface.toArgb(),
                        colors.onSurfaceVariant.toArgb(),
                        colors.secondaryContainer.toArgb(),
                        colors.onSecondaryContainer.toArgb(),
                    )
                val card = colors.surfaceContainerLow
                val pieCommands = pie.withColors(request).commands
                val slices = pieCommands.filterIsInstance<DrawPolygon>()
                assertEquals(3, slices.map { it.fill }.distinct().size)
                val pieLabels =
                    pieCommands.filterIsInstance<DrawText>().filter { it.text.endsWith('%') }
                assertEquals(slices.size, pieLabels.size)
                for ((slice, label) in slices.zip(pieLabels)) {
                    assertContrast(label.style.color, slice.fill.color(), 4.5f)
                }

                val xyCommands = xy.withColors(request).commands
                val line = xyCommands.filterIsInstance<DrawPolyline>().single()
                assertContrast(line.stroke, card, 3f)
                assertTrue(xyCommands.filterIsInstance<DrawRect>().any { it.fill != line.stroke })
                for (label in xyCommands.filterIsInstance<DrawText>()) {
                    assertContrast(label.style.color, card, 4.5f)
                }

                val ganttCommands = gantt.withColors(request).commands
                for (stroke in ganttCommands.filterIsInstance<DrawLine>()) {
                    assertContrast(stroke.stroke, card, 3f)
                }
                for (label in ganttCommands.filterIsInstance<DrawText>()) {
                    assertContrast(label.style.color, card, 4.5f)
                }
            }
        }
    }

    @Test
    fun themeUsesTheMutedRoleAndPreservesExplicitCustomPaint() {
        val muted = SceneColor(DiagramPalette.MUTED)
        val custom = SceneColor("#f931b6")
        val origin = ScenePoint(0.0, 0.0)
        val labels =
            listOf(
                DrawText("Attribute type", origin, style = TextStyle(color = muted)),
                DrawText("Explicit color", origin, style = TextStyle(color = custom)),
            )
        val request =
            MermaidRenderRequest(
                "",
                0xff101820.toInt(),
                0xff182028.toInt(),
                0xfff3f4f5.toInt(),
                0xffd3d4d5.toInt(),
                0xff354565.toInt(),
                0xffededf9.toInt(),
            )
        val scene = LayoutScene(100.0, 100.0, labels).withColors(request)
        assertEquals(
            listOf(SceneColor("#d3d4d5"), custom),
            scene.commands.filterIsInstance<DrawText>().map { it.style.color },
        )
    }

    private fun layout(family: String): LayoutScene {
        val diagram =
            requireNotNull(parseConversationMermaid(conversationMermaidExamples.getValue(family)))
        return SimpleMermaidLayout.layout(diagram, FixedWidthTextMeasurer, LayoutConfig())
    }

    private fun SceneColor.color() = Color(0xff000000 or value.drop(1).toLong(16))

    private fun assertContrast(ink: SceneColor, background: Color, minimum: Float) {
        val a = ink.color().luminance()
        val b = background.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("$ink on $background has contrast $ratio, expected $minimum", ratio >= minimum)
    }
}
