package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.material3.*
import androidx.compose.ui.graphics.*
import build.raft.mermaid.core.*
import build.raft.mermaid.layout.*
import build.raft.mermaid.layout.simple.FixedWidthTextMeasurer
import org.junit.Assert.*
import org.junit.Test

class ConversationCodeSourceTest {
    @Test
    fun indentedBlocksPreserveContentAndRealSeparatorsAfterRemovingContainers() {
        val markdown = "- Output\n\n  >     value\r\n  >\r\n  >       nested\r  >     last"
        val code = checkNotNull(conversationMarkdownCode(markdown, "0/0/1/0"))
        assertNull(code.language)
        assertEquals("value\r\n\r\n  nested\rlast", code.text)
        assertEquals(4, code.lineCount)
        assertEquals("first\tvalue", conversationMarkdownCode("\tfirst\tvalue", "0")?.text)
        assertNull(conversationMarkdownCode("prose\n    continuation", "0"))
    }

    @Test
    fun highlightedCodeRejectsStaleThemeBackgroundLanguageOrText() {
        val light = lightColorScheme()
        val dark = darkColorScheme()
        val source = "val answer = 42"
        val styled =
            HighlightedCode(
                language = "kt",
                colors = light,
                background = light.surfaceContainerLow,
                text = codeHighlight(source, "kt", light, light.surfaceContainerLow),
            )
        assertTrue(styled.matches("kt", light, light.surfaceContainerLow, source))
        assertFalse(styled.matches("kt", dark, dark.surfaceContainerLow, source))
        assertFalse(styled.matches("kt", dark, light.surfaceContainerLow, source))
        assertFalse(styled.matches("kt", light, light.surface, source))
        assertFalse(styled.matches("py", light, light.surfaceContainerLow, source))
        assertFalse(styled.matches("kt", light, light.surfaceContainerLow, "val answer = 43"))
    }

    @Test
    fun keepsTheEntirePieInsideTheBitmap() {
        val scene = layout("pie")
        val slices = scene.commands.filterIsInstance<DrawPolygon>()
        assertTrue(slices.isNotEmpty())
        val allInside =
            slices
                .flatMap { it.points }
                .all { it.x in 0.0..scene.width && it.y in 0.0..scene.height }
        assertTrue(allInside)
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
