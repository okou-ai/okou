package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.resolvePalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import build.raft.mermaid.core.MermaidParseResult
import build.raft.mermaid.core.MermaidParser
import build.raft.mermaid.layout.DiagramPalette
import build.raft.mermaid.layout.DrawLine
import build.raft.mermaid.layout.DrawPolygon
import build.raft.mermaid.layout.DrawPolyline
import build.raft.mermaid.layout.DrawRect
import build.raft.mermaid.layout.DrawText
import build.raft.mermaid.layout.LayoutScene
import build.raft.mermaid.layout.SceneColor
import build.raft.mermaid.layout.ScenePoint
import build.raft.mermaid.layout.TextStyle
import build.raft.mermaid.layout.simple.FixedWidthTextMeasurer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMermaidLimitsTest {
    @Test
    fun laysOutTheSupportedFamiliesAndAliases() {
        val sources =
            conversationMermaidExamples +
                mapOf(
                    "graph" to
                        conversationMermaidExamples
                            .getValue("flowchart")
                            .replaceFirst("flowchart", "graph"),
                    "stateDiagram" to
                        conversationMermaidExamples
                            .getValue("state")
                            .replaceFirst("stateDiagram-v2", "stateDiagram"),
                    "classDiagram-v2" to
                        conversationMermaidExamples
                            .getValue("class")
                            .replaceFirst("classDiagram", "classDiagram-v2"),
                    "xychart" to
                        conversationMermaidExamples
                            .getValue("xy")
                            .replaceFirst("xychart-beta", "xychart"),
                )
        for ((name, source) in sources) {
            val diagram =
                checkNotNull(parseConversationMermaid(source)) { "Expected $name to parse" }
            val scene = layoutConversationMermaid(diagram, FixedWidthTextMeasurer)
            assertTrue("Expected a renderable $name scene", scene.withinRenderBudget())
        }
    }

    @Test
    fun keepsTheEntirePieInsideTheBitmap() {
        val pie =
            requireNotNull(parseConversationMermaid(conversationMermaidExamples.getValue("pie")))
        val scene = layoutConversationMermaid(pie, FixedWidthTextMeasurer)
        val slices = scene.commands.filterIsInstance<DrawPolygon>()
        assertTrue(slices.isNotEmpty())
        assertTrue(
            slices
                .flatMap { it.points }
                .all { it.x in 0.0..scene.width && it.y in 0.0..scene.height },
        )
    }

    @Test
    fun rejectsUnsupportedMalformedOrOversizedSources() {
        val unsupported = "journey\n section Launch\n  Prepare: 5: Team"
        assertRejectedAfterUpstreamAdmission(unsupported)
        assertNull(parseConversationMermaid("classDiagram\n class {"))
        val flowchart = conversationMermaidExamples.getValue("flowchart")
        assertNull(parseConversationMermaid(flowchart + "\n%% " + "a".repeat(50_000)))
        assertNull(parseConversationMermaid(flowchart + "\n%% line".repeat(500)))
    }

    @Test
    fun rejectsExcessiveWorkInEveryAdmittedModel() {
        val oversized =
            mapOf(
                "flowchart" to "flowchart LR\n" + statements { "N$it" },
                "sequence" to "sequenceDiagram\n" + statements { "A->>B: Message $it" },
                "state" to "stateDiagram-v2\n" + statements { "state S$it" },
                "class" to
                    "classDiagram\n class Order {\n" + statements { "+String field$it" } + "\n}",
                "er" to "erDiagram\n ORDER {\n" + statements { "string field$it" } + "\n}",
                "xy" to
                    "xychart\n bar [${(1..101).joinToString()}]\n line [${(1..100).joinToString()}]",
                "pie" to "pie\n" + statements { "\"Slice $it\" : 1" },
                "gantt" to "gantt\n Start :2026-12-10, 1d\n" + statements { "Task $it :1d" },
                "mindmap" to "mindmap\n root\n" + statements { "  Child $it" },
                "timeline" to "timeline\n" + statements { "Period $it : Detail" },
            )
        for ((family, source) in oversized) assertRejectedAfterUpstreamAdmission(source, family)
        val deepMindmap = "mindmap\n" + (0..32).joinToString("\n") { " ".repeat(it) + "Node $it" }
        assertRejectedAfterUpstreamAdmission(deepMindmap)
    }

    @Test
    fun keepsUnsupportedCalendarRulesAndUnstableChartRangesAsSource() {
        val gantt = "gantt\n excludes weekends\n Review :2026-12-10, 2d"
        assertRejectedAfterUpstreamAdmission(gantt)
        val xy = "xychart\n y-axis 9999999999999990 --> 9999999999999992\n bar [9999999999999992]"
        assertRejectedAfterUpstreamAdmission(xy)
    }

    @Test
    fun keepsOversizedTimelineAndGanttLabelsAsSource() {
        val timeline = "timeline\n Release : ${"Detail ".repeat(150)}"
        assertNull(parseConversationMermaid(timeline))
        val gantt = "gantt\n ${"Release ".repeat(520)}: 2026-12-10, 2d"
        assertRejectedAfterUpstreamAdmission(gantt, "Gantt task with an over-budget label")
    }

    @Test
    fun boundsTheSceneBeforeBitmapDrawing() {
        val point = ScenePoint(0.0, 0.0)
        val line = DrawLine(point, ScenePoint(5.0, 5.0))
        val scene = LayoutScene(100.0, 100.0, listOf(line))
        assertTrue(scene.withinRenderBudget())
        assertFalse(scene.copy(width = Double.POSITIVE_INFINITY).withinRenderBudget())
        assertFalse(scene.copy(commands = emptyList()).withinRenderBudget())
        assertFalse(scene.copy(commands = List(2_001) { line }).withinRenderBudget())
        assertFalse(
            scene
                .copy(commands = listOf(DrawPolyline(List(20_001) { point })))
                .withinRenderBudget(),
        )
    }

    private fun statements(line: (Int) -> String) = (1..201).joinToString("\n", transform = line)

    private fun assertRejectedAfterUpstreamAdmission(source: String, name: String = source) {
        assertTrue(
            "Expected a valid upstream $name",
            MermaidParser.parse(source) is MermaidParseResult.Success,
        )
        assertNull("Expected $name to stay as source", parseConversationMermaid(source))
    }

    @Test
    fun chartsKeepTheirDefaultColorsLegibleAcrossWorkspacePalettes() {
        val pie = layout("pie")
        val xy = layout("xy")
        val gantt = layout("gantt")
        for (palette in OkouColorPalette.entries) {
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
        return layoutConversationMermaid(diagram, FixedWidthTextMeasurer)
    }

    private fun SceneColor.color() = Color(0xff000000 or value.drop(1).toLong(16))

    private fun assertContrast(ink: SceneColor, background: Color, minimum: Float) {
        val a = ink.color().luminance()
        val b = background.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("$ink on $background has contrast $ratio, expected $minimum", ratio >= minimum)
    }
}
