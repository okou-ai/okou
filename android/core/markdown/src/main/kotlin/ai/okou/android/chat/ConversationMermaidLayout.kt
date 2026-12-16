package ai.okou.android.chat

import build.raft.mermaid.core.ClassDiagram
import build.raft.mermaid.core.EntityRelationshipDiagram
import build.raft.mermaid.core.FlowchartDiagram
import build.raft.mermaid.core.GanttDiagram
import build.raft.mermaid.core.MermaidDiagram
import build.raft.mermaid.core.MermaidDiagramType
import build.raft.mermaid.core.MermaidParseResult
import build.raft.mermaid.core.MermaidParser
import build.raft.mermaid.core.MindmapDiagram
import build.raft.mermaid.core.NumericAxis
import build.raft.mermaid.core.PieDiagram
import build.raft.mermaid.core.SequenceDiagram
import build.raft.mermaid.core.StateDiagram
import build.raft.mermaid.core.TimelineDiagram
import build.raft.mermaid.core.XyChartDiagram
import build.raft.mermaid.layout.DrawPath
import build.raft.mermaid.layout.DrawPolygon
import build.raft.mermaid.layout.DrawPolyline
import build.raft.mermaid.layout.LayoutConfig
import build.raft.mermaid.layout.LayoutScene
import build.raft.mermaid.layout.TextMeasurer
import build.raft.mermaid.layout.simple.SimpleMermaidLayout
import kotlin.math.abs

private const val MaxDiagramItems = 200
private const val MaxTimelineLineLength = 1_024
private const val MaxGanttLabelCharacters = 4_000
private const val MaxSceneCommands = 2_000
private const val MaxSceneSegments = 20_000
private val erGroup = Regex("subgraph", RegexOption.IGNORE_CASE)
private val mermaidEntity = Regex("#(?:([0-9]{1,7})|[A-Za-z][A-Za-z0-9]*);")
private val ganttExclusion = Regex("excludes(?: |%%\\{)")
private val diagramLayout = LayoutConfig(padding = 8.0, nodeGap = 24.0)
// The pie layout's canvas height assumes the library's default padding.
private val pieLayout = LayoutConfig()

internal fun layoutConversationMermaid(
    diagram: MermaidDiagram,
    textMeasurer: TextMeasurer,
): LayoutScene =
    SimpleMermaidLayout.layout(
        diagram,
        textMeasurer,
        if (diagram is PieDiagram) pieLayout else diagramLayout,
    )

internal fun parseConversationMermaid(source: String): MermaidDiagram? {
    if (source.length > 50_000 || source.lineSequence().take(501).count() > 500) return null

    val allowed =
        when (MermaidParser.detectType(source)) {
            // Bound Cartesian edge expansion and recursive graph validation before parsing.
            MermaidDiagramType.FLOWCHART -> source.count { it == '&' } <= MaxDiagramItems
            MermaidDiagramType.STATE -> source.count { it == '{' } <= MaxDiagramItems
            MermaidDiagramType.ER ->
                erGroup.findAll(source.forKeywordCheck()).take(MaxDiagramItems + 1).count() <=
                    MaxDiagramItems
            MermaidDiagramType.GANTT -> !source.hasGanttExclusion()
            // The timeline event regex recurses for each character in a detail line.
            MermaidDiagramType.TIMELINE ->
                source.lineSequence().all { it.length <= MaxTimelineLineLength }
            MermaidDiagramType.SEQUENCE,
            MermaidDiagramType.CLASS,
            MermaidDiagramType.XY,
            MermaidDiagramType.PIE,
            MermaidDiagramType.MINDMAP -> true
            else -> false
        }
    if (!allowed) return null

    val parsed = MermaidParser.parse(source) as? MermaidParseResult.Success ?: return null
    return parsed.diagram.takeIf { it.withinLayoutBudget() }
}

// The parser decodes entities before it dispatches body statements. Recognize decoded ASCII
// keywords and treat named entities as possible whitespace when checking for a directive.
private fun String.forKeywordCheck() =
    mermaidEntity.replace(this) { match ->
        match.groups[1]
            ?.value
            ?.toIntOrNull()
            ?.takeIf { it in 32..Char.MAX_VALUE.code }
            ?.toChar()
            ?.toString() ?: " "
    }

private fun String.hasGanttExclusion(): Boolean =
    forKeywordCheck().lineSequence().any { line ->
        // The parser blanks init directives, so a statement can also start just after one.
        line.splitToSequence("}%%").any { ganttExclusion.matchAt(it.trimStart(), 0) != null }
    }

private fun MermaidDiagram.withinLayoutBudget(): Boolean =
    when (this) {
        is FlowchartDiagram ->
            nodes.isNotEmpty() &&
                nodes.size + subgraphs.size <= MaxDiagramItems &&
                edges.size <= MaxDiagramItems
        is SequenceDiagram ->
            actors.isNotEmpty() && actors.size <= MaxDiagramItems && events.size <= MaxDiagramItems
        is StateDiagram ->
            states.isNotEmpty() &&
                states.size <= MaxDiagramItems &&
                transitions.size + notes.size <= MaxDiagramItems &&
                states.sumOf { it.childIds.size } <= MaxDiagramItems
        is ClassDiagram ->
            classes.isNotEmpty() &&
                classes.size + namespaces.size <= MaxDiagramItems &&
                relationships.size + notes.size <= MaxDiagramItems &&
                classes.sumOf { it.members.size + it.annotations.size } <= MaxDiagramItems
        is EntityRelationshipDiagram ->
            entities.isNotEmpty() &&
                entities.size + subgraphs.size <= MaxDiagramItems &&
                relationships.size <= MaxDiagramItems &&
                entities.sumOf { it.attributes.size } <= MaxDiagramItems
        is XyChartDiagram ->
            series.isNotEmpty() &&
                series.sumOf { maxOf(it.values.size, xAxis.categories.size) } <= MaxDiagramItems &&
                yAxis.hasBoundedTicks() &&
                xAxis.range?.hasBoundedTicks() != false
        is PieDiagram ->
            sections.size in 1..MaxDiagramItems &&
                sections
                    .sumOf { it.value }
                    .let {
                        it > 0 && it.isFinite()
                    }
        is GanttDiagram -> withinGanttLayoutBudget()
        is MindmapDiagram -> nodes.size in 1..MaxDiagramItems && nodes.all { it.depth < 32 }
        is TimelineDiagram ->
            events.isNotEmpty() &&
                sections.size + events.sumOf { 1 + it.labels.size } <= MaxDiagramItems
        else -> false
    }

private fun GanttDiagram.withinGanttLayoutBudget(): Boolean {
    if (
        sections.size > MaxDiagramItems || sections.sumOf { it.tasks.size } !in 1..MaxDiagramItems
    ) {
        return false
    }
    // Gantt wraps the title, section names and task labels by measuring each candidate prefix.
    val labelCharacters =
        title.orEmpty().length +
            sections.sumOf { it.name.length + it.tasks.sumOf { task -> task.name.length } }
    return labelCharacters <= MaxGanttLabelCharacters
}

private fun NumericAxis.hasBoundedTicks(): Boolean {
    val extent = maxOf(abs(minimum), abs(maximum))
    if (!(extent * 1_000_000.0).isFinite()) return false
    val span = abs(maximum - minimum)
    // The upstream tick loop increments by a rounded fraction of the span. Leave enough
    // distance between endpoints for that increment to advance at either end of the axis.
    return span == 0.0 || span / 8.0 >= maxOf(java.lang.Double.MIN_NORMAL, 2 * Math.ulp(extent))
}

internal fun LayoutScene.withinRenderBudget(): Boolean =
    width > 0 &&
        height > 0 &&
        (width * height).isFinite() &&
        commands.size in 1..MaxSceneCommands &&
        commands.sumOf { command ->
            when (command) {
                is DrawPath -> command.segments.size
                is DrawPolygon -> command.points.size
                is DrawPolyline -> command.points.size
                else -> 1
            }
        } <= MaxSceneSegments
