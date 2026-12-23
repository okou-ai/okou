package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.resolvePalette
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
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
import java.util.Locale
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun languageTokensKeepTheirTextAndContrastOnCardAndReaderSurfaces() {
        val samples =
            listOf(
                "jsx" to "<Badge active />",
                "tsx" to "<Label title=\"1\" />",
                "java" to "public class App {}",
                "rust" to "fn read<'a>(s: &'a str) {}",
                "go" to "func main() {}",
                "SQL" to "sElEcT 'from' -- where",
                "html" to "<h1>Title</h1>",
                "xml" to "<node id=\"7\"/>",
                "css" to "color: #abc;",
                "bash" to "echo \"ok\"",
                "sh" to "export PATH",
                "shell" to "if true",
                "yaml" to "display-name: OK",
                "toml" to "retries = 3",
                "markdown" to "# Heading",
                "swift" to "let value = 4",
                "c" to "#include <stdio.h>",
                "cpp" to "namespace app {}",
                "diff" to "+added\n-removed\n unchanged",
                "json" to "\"status\": \"ok\", \"delta\": -1.5e-3, \"live\": true",
                "mjs" to "export const mode = 'esm'",
                "cjs" to "const x = 1",
                "htm" to "<p id=\"x\">ok</p>",
                "scss" to "color: #abc;",
                "h" to "#define OK 1",
                "hpp" to "class Box {};",
                "cc" to "namespace core {}",
                "cxx" to "return 0;",
                "zsh" to "export ZSH_THEME=\"clean\"",
                "gradle" to "val version = \"1.0\"",
                "rb" to "def greet(name) end",
                "cs" to "public sealed class App {}",
                "ini" to "[database]\nport = 5432",
                "conf" to "timeout = 30",
                "properties" to "app.port = 8080",
                "env" to "APP_ENV=\"prod\"",
                "dockerfile" to "FROM alpine:3.20\nRUN echo ok",
                "makefile" to ".PHONY: build\nbuild: main.c",
                "jsonc" to "// prefs\n{\"active\": true,}",
                "proto" to "message Person { string name = 1; }",
                "graphql" to "query Viewer { viewer { name } }",
                "tf" to "resource \"example\" \"dev\" {}",
                "hcl" to "# settings\nenabled = true",
                "dart" to "final enabled = true;",
                "php" to "function greet() { echo 'ok'; }",
                "ps1" to "Function Start { return 1 }",
            )
        val palettes =
            OkouColorPalette.entries.flatMap {
                listOf(resolvePalette(it, false), resolvePalette(it, true))
            }
        for (palette in palettes) {
            for (surface in listOf(palette.surface, palette.surfaceContainerLow)) {
                for ((language, sample) in samples) {
                    val result = codeHighlight(sample, language, palette, surface)
                    assertEquals(sample, result.text)
                    assertEquals(language, 0, result.spanStyles.first().start)
                    for (span in result.spanStyles) {
                        val a = span.item.color.luminance()
                        val b = surface.luminance()
                        assertTrue(language, (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f) >= 4.5f)
                    }
                }
            }
        }
    }

    @Test
    fun jsoncKeepsCommentDelimitersInStringsAndHighlightsRealComments() {
        val colors = lightColorScheme()
        val sample = """{"url":"https://host",/* config */"value":-1e+2,} // preserve"""
        val styled = codeHighlight(sample, "jsonc", colors, colors.surface)
        assertEquals(
            listOf(
                "\"url\"",
                "\"https://host\"",
                "/* config */",
                "\"value\"",
                "-1e+2",
                "// preserve",
            ),
            styled.spanStyles.map { sample.substring(it.start, it.end) },
        )
        assertEquals(styled.spanStyles[2].item, styled.spanStyles.last().item)
        assertEquals("JSONC", codeLanguageName("jsonc"))
        assertEquals("Protobuf", codeLanguageName("proto"))
        assertEquals("GraphQL", codeLanguageName("gql"))
        assertEquals("PowerShell", codeLanguageName("ps1"))
    }

    @Test
    fun appSchemesKeepSyntaxInColor() {
        for (dark in listOf(false, true)) {
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark)
            val source = "return 1 // note\n\"text\""
            val code = codeHighlight(source, "kotlin", colors, colors.surface)
            assertEquals(4, code.spanStyles.map { it.item.color }.distinct().size)
            val diff = codeHighlight("-old\n+new", "diff", colors, colors.surface)
            val (deleted, inserted) = diff.spanStyles.map { it.item.color }
            assertTrue("A deleted line reads red", deleted.red > deleted.green + 0.2f)
            assertTrue("An added line reads green", inserted.green > inserted.red + 0.2f)
            for (span in code.spanStyles + diff.spanStyles) {
                assertTrue(span.item.color != colors.onSurface)
            }
        }
    }

    @Test
    fun sqlStringsAndCommentsAndChangedDiffLinesHaveDistinctRoles() {
        val colors = lightColorScheme()
        val sql = codeHighlight("select '--from' -- limit", "sql", colors, colors.surface)
        assertEquals(
            listOf("select", "'--from'", "-- limit"),
            sql.spanStyles.map {
                sql.text.substring(it.start, it.end)
            },
        )
        val diff = codeHighlight("@@ range\n unchanged\n-old\n+new", "diff", colors, colors.surface)
        assertEquals(
            listOf("@@ range", "-old", "+new"),
            diff.spanStyles.map {
                diff.text.substring(it.start, it.end)
            },
        )
        assertEquals(3, diff.spanStyles.map { it.item.color }.distinct().size)
    }

    @Test
    fun jsonSyntaxDistinguishesKeysStringsNumbersKeywordsAndIgnoresSingleQuotes() {
        val colors = lightColorScheme()
        val sample =
            "{\n" +
                "  \"key\": \"value\",\n" +
                "  \"neg\": -42,\n" +
                "  \"exp\": 1.5e-10,\n" +
                "  \"big\": 2E+8,\n" +
                "  \"flag\": true,\n" +
                "  \"nil\": null,\n" +
                "  'single': 1\n" +
                "}"
        val styled = codeHighlight(sample, "json", colors, colors.surfaceContainerLow)
        assertEquals(sample, styled.text)
        val tokens =
            styled.spanStyles.associate { styled.text.substring(it.start, it.end) to it.item.color }
        assertTrue(tokens.containsKey("\"key\""))
        assertTrue(tokens.containsKey("\"value\""))
        assertTrue(tokens.containsKey("-42"))
        assertTrue(tokens.containsKey("1.5e-10"))
        assertTrue(tokens.containsKey("2E+8"))
        assertTrue(tokens.containsKey("true"))
        assertTrue(tokens.containsKey("null"))
        assertFalse(tokens.containsKey("'single'"))
        assertEquals(tokens["\"key\""], tokens["true"])
        assertEquals(tokens["\"key\""], tokens["null"])
        assertEquals(tokens["-42"], tokens["1.5e-10"])
        assertEquals(tokens["-42"], tokens["2E+8"])
        assertTrue(tokens["\"key\""] != tokens["\"value\""])
        assertTrue(tokens["\"key\""] != tokens["-42"])
        assertTrue(tokens["\"value\""] != tokens["-42"])
    }

    @Test
    fun unclosedFencePreservesTerminatorsAndCountsBlankAndPartialLines() {
        val preview =
            "val first = 1\r\n\tval aligned = 2\r\n\r\n" +
                (4..12).joinToString("", transform = { "val line$it = $it\n" })
        val original = preview + "val last = 13"
        val source = checkNotNull(conversationMarkdownCode("```kt\r\n$original", "0"))

        assertEquals("kt", source.language)
        assertEquals(original, source.text)
        assertEquals(13, source.lineCount)
        assertEquals(preview, source.preview)
        assertTrue(
            codeDisplayText(source.preview).startsWith("val first = 1\n    val aligned = 2\n\n"),
        )
        assertEquals(12, codeDisplayText(source.preview).lines().size)
    }

    @Test
    fun nestedFencesUseParsedContainerIndentWithoutLosingSourceIndent() {
        val markdown = "- Output\n\n  > ~~~~example\r\n  >  literal\ttext\r\n  > \r\n  > ~~~~\n"
        val source = checkNotNull(conversationMarkdownCode(markdown, "0/0/1/0"))

        assertEquals("example", source.language)
        assertEquals(" literal\ttext\r\n\r\n", source.text)
        assertEquals(2, source.lineCount)
        assertEquals(" literal    text\n", codeDisplayText(source.preview))
        assertNull(conversationMarkdownCode("```math\nx^2\n```", "0"))
        assertNull(conversationMarkdownCode("```js\n```", "0"))
    }

    @Test
    fun mermaidBecomesRenderableOnlyAfterItsParsedClosingFence() {
        val source = "flowchart LR\r\n  A[收到回复] --> B[发送提醒]\r\n"
        val opening = "> ~~~~Mermaid extra\r\n"
        val quoted =
            opening + source.lines().dropLast(1).joinToString("", transform = { "> $it\r\n" })
        val pending = checkNotNull(conversationMarkdownCode(quoted, "0/0"))
        val closed = checkNotNull(conversationMarkdownCode("$quoted> ~~~~", "0/0"))
        val shorter = checkNotNull(conversationMarkdownCode("$quoted> ~~~", "0/0"))

        assertTrue(pending.isMermaid)
        assertFalse(pending.closed)
        assertFalse(shorter.closed)
        assertTrue(closed.closed)
        assertEquals(source, pending.text)
        assertEquals(source, closed.text)
    }

    @Test
    fun staticReplyDocumentRemovesNavigationAndOnlyEmbedsResolvedImages() = runTest {
        val url = "https://chat.invalid/artifacts/abcdefgh01.png"
        val source =
            """
            <style>p{color:green}</style>
            <p onclick="notify()">Growth <a href="https://example.invalid">24%</a></p>
            <svg viewBox="0 0 50 20"><text>Sales</text></svg>
            <img src="$url" srcset="https://example.invalid/pixel">
            <script>notify()</script><form><input></form><iframe></iframe>
        """
                .trimIndent()
        val bytes = "data:image/png;base64,dGVzdA=="
        val html =
            checkNotNull(
                staticChatDocument(source, ink = 0xff123456.toInt()) {
                    assertEquals(url, it)
                    bytes
                },
            )
        val document = Jsoup.parse(html)
        val styles = document.head().select("style").map { it.data() }
        assertTrue(styles.first().contains("background:transparent;color:#123456"))
        assertEquals("p{color:green}", styles.last())
        assertEquals("Growth 24%", document.select("p").text())
        assertEquals("Sales", document.select("svg text").text())
        assertEquals(bytes, document.select("img").attr("src"))
        assertTrue(document.select("script,iframe,form,input,[srcset],[onclick],a[href]").isEmpty())
        assertFalse(html.contains(url))
        assertNull(staticChatDocument(source) { null })
    }

    @Test
    fun syntaxKeepsTheTextAndMovesUnreadableInksTowardItsColor() {
        val colors = lightColorScheme(onSurface = Color.Black)
        val text = "val attempt = 3 // result"
        val readable = codeHighlight(text, "kt", colors, Color.White)
        // No syntax ink reads on a middle gray.
        val gray = Color(0xff808080)
        val moved = codeHighlight(text, "kt", colors, gray)

        assertEquals(text, readable.text)
        assertEquals(3, readable.spanStyles.size)
        assertEquals(FontWeight.SemiBold, readable.spanStyles.first().item.fontWeight)
        assertEquals(
            readable.spanStyles.map { it.start to it.end },
            moved.spanStyles.map { it.start to it.end },
        )
        for (span in moved.spanStyles) {
            val ink = span.item.color.luminance()
            assertTrue((gray.luminance() + 0.05f) / (ink + 0.05f) >= 4.5f)
        }
        assertTrue(codeHighlight(text, "unknown", colors, Color.White).spanStyles.isEmpty())
    }

    @Test
    fun configAndBuildGrammarsHighlightCommentsSectionsKeysAndIgnoreMidLineColons() {
        val colors = lightColorScheme()
        val iniSample =
            "; semicolon comment\n" +
                "[service]\n" +
                "app.port = 8080\n" +
                "url = https://example.com\n" +
                "enabled = true # inline"
        val ini = codeHighlight(iniSample, "ini", colors, colors.surfaceContainerLow)
        assertEquals(iniSample, ini.text)
        val iniTokens =
            ini.spanStyles.associate { ini.text.substring(it.start, it.end) to it.item.color }
        assertTrue(iniTokens.containsKey("; semicolon comment"))
        assertTrue(iniTokens.containsKey("[service]"))
        assertTrue(iniTokens.containsKey("app.port"))
        assertTrue(iniTokens.containsKey("8080"))
        assertTrue(iniTokens.containsKey("url"))
        assertFalse(iniTokens.containsKey("https"))
        assertTrue(iniTokens.containsKey("enabled"))
        assertTrue(iniTokens.containsKey("true"))
        assertTrue(iniTokens.containsKey("# inline"))

        val dockerSample = "from alpine:3.20\nWORKDIR /app\n# note"
        val docker = codeHighlight(dockerSample, "dockerfile", colors, colors.surfaceContainerLow)
        assertEquals(
            listOf("from", "3.20", "WORKDIR", "# note"),
            docker.spanStyles.map { docker.text.substring(it.start, it.end) },
        )

        val makeSample = ".PHONY: build\napp.o: app.c\nCC := clang\n\t\$CC main.c # build"
        val make = codeHighlight(makeSample, "makefile", colors, colors.surfaceContainerLow)
        assertEquals(
            listOf(".PHONY", "app.o", "CC", "\$CC", "# build"),
            make.spanStyles.map { make.text.substring(it.start, it.end) },
        )

        assertEquals("INI", codeLanguageName("ini"))
        assertEquals("Config", codeLanguageName("conf"))
        assertEquals("Properties", codeLanguageName("properties"))
        assertEquals("Env", codeLanguageName("env"))
        assertEquals("Dockerfile", codeLanguageName("dockerfile"))
        assertEquals("Makefile", codeLanguageName("mk"))
        assertEquals("C#", codeLanguageName("cs"))
        assertEquals("Ruby", codeLanguageName("rb"))
        assertEquals("Zsh", codeLanguageName("zsh"))
        assertEquals("Gradle", codeLanguageName("gradle"))

        // Language lookup and case-insensitive keywords must stay locale-independent (e.g. tr-TR).
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("INI", codeLanguageName("INI"))
            val trDocker =
                codeHighlight(
                    "WORKDIR /app\nENTRYPOINT [\"/bin/app\"]",
                    "DOCKERFILE",
                    colors,
                    colors.surface,
                )
            assertEquals(
                listOf("WORKDIR", "ENTRYPOINT", "\"/bin/app\""),
                trDocker.spanStyles.map { trDocker.text.substring(it.start, it.end) },
            )
            val trSql =
                codeHighlight("SELECT DISTINCT id FROM t LIMIT 5", "SQL", colors, colors.surface)
            assertEquals(
                listOf("SELECT", "DISTINCT", "FROM", "LIMIT", "5"),
                trSql.spanStyles.map { trSql.text.substring(it.start, it.end) },
            )
        } finally {
            Locale.setDefault(previousLocale)
        }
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
    fun rejectsUnsupportedMalformedOversizedAndUnstableSources() {
        val unsupported = "journey\n section Launch\n  Prepare: 5: Team"
        assertRejectedAfterUpstreamAdmission(unsupported)
        assertNull(parseConversationMermaid("classDiagram\n class {"))
        val flowchart = conversationMermaidExamples.getValue("flowchart")
        assertNull(parseConversationMermaid(flowchart + "\n%% " + "a".repeat(50_000)))
        assertNull(parseConversationMermaid(flowchart + "\n%% line".repeat(500)))

        assertRejectedAfterUpstreamAdmission("gantt\n excludes weekends\n Review :2026-12-10, 2d")
        assertRejectedAfterUpstreamAdmission(
            "xychart\n y-axis 9999999999999990 --> 9999999999999992\n bar [9999999999999992]",
        )
        assertNull(parseConversationMermaid("timeline\n Release : ${"Detail ".repeat(150)}"))
        assertRejectedAfterUpstreamAdmission(
            "gantt\n ${"Release ".repeat(520)}: 2026-12-10, 2d",
            "Gantt task with an over-budget label",
        )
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

    private fun statements(line: (Int) -> String) = (1..201).joinToString("\n", transform = line)

    private fun assertRejectedAfterUpstreamAdmission(source: String, name: String = source) {
        assertTrue(
            "Expected a valid upstream $name",
            MermaidParser.parse(source) is MermaidParseResult.Success,
        )
        assertNull("Expected $name to stay as source", parseConversationMermaid(source))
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
