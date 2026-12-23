package ai.okou.android.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
enum class VisualizationOutput(val wire: String) {
    Presentation("presentation"),
    Website("website"),
    Spreadsheet("spreadsheet"),
    Report("report"),
}

@Serializable
enum class VisualizationChart(val wire: String) {
    Bar("bar"),
    Line("line"),
    Pie("pie"),
    Scatter("scatter"),
    Area("area"),
    StackedBar("stacked-bar"),
    Heatmap("heatmap"),
    Bubble("bubble"),
    Radar("radar"),
    Sankey("sankey"),
    Gantt("gantt"),
    BarRace("bar-race"),
    Candlestick("candlestick"),
    Funnel("funnel"),
    NestedDonut("nested-donut"),
    RouteMap("route-map"),
    ChoroplethMap("choropleth-map"),
    WordCloud("word-cloud"),
}

private const val PreferredHeader = "# Visualization\n"
private const val SelectionHeader = "# Visualization Selection\n"

@Serializable
data class VisualizationSelection(
    val output: VisualizationOutput? = null,
    val charts: List<VisualizationChart> = emptyList(),
) {
    internal fun nonEmpty() = takeIf { output != null || charts.isNotEmpty() }

    // Match the Web composer's agent instructions separately from what the user actually chose.
    internal fun preferredSection() = buildString {
        append(PreferredHeader)
        appendLine("The user wants a visualized result for this run.")
        appendLine("- Preferred output format: ${output?.wire ?: "report"}")
        if (charts.isNotEmpty())
            appendLine("- Preferred chart types: ${charts.joinToString { it.wire }}")
        appendLine(
            "Chart selections are preferences, not requirements. Never invent or alter data to force a preferred chart; use another suitable visual treatment when the data does not support one.",
        )
        append(
            "Where this run's message asks for a different output or visual treatment, the message wins.",
        )
    }

    internal fun selectionSection() = buildString {
        append(SelectionHeader)
        appendLine("These are the preferences the user explicitly selected in the composer:")
        append("- User-selected output format: ${output?.wire ?: "none"}")
        if (charts.isNotEmpty())
            append("\n- User-selected chart types: ${charts.joinToString { it.wire }}")
    }

    internal fun part() = buildJsonObject {
        put("type", "additional_info")
        put("text", preferredSection() + "\n\n" + selectionSection())
    }
}

/** Only allowlisted values leave this boundary. Explicit selections override legacy defaults. */
internal fun Sequence<String>.visualizationSelection(): VisualizationSelection? {
    var preferred: String? = null
    for (context in this) {
        if (!context.contains("# Visualization")) continue
        for (section in context.splitToSequence("\n\n")) {
            if (section.startsWith(SelectionHeader)) return section.readSelection(explicit = true)
            if (preferred == null && section.startsWith(PreferredHeader)) preferred = section
        }
    }
    return preferred?.readSelection(explicit = false)
}

private fun String.readSelection(explicit: Boolean): VisualizationSelection? {
    val prefix = if (explicit) "- User-selected " else "- Preferred "
    fun value(name: String): String? {
        val start = "$prefix$name: "
        return lineSequence().firstOrNull { it.startsWith(start) }?.removePrefix(start)
    }
    val format = value("output format")
    val output =
        VisualizationOutput.entries.firstOrNull {
            it.wire == format && (explicit || it != VisualizationOutput.Report)
        }
    val charts =
        value("chart types")
            ?.splitToSequence(',')
            ?.mapNotNull { value ->
                val token = value.trim()
                VisualizationChart.entries.firstOrNull { it.wire == token }
            }
            ?.distinct()
            ?.toList()
            .orEmpty()
    return VisualizationSelection(output, charts).nonEmpty()
}

/**
 * Display can ignore unknown text. Editing must account for the entire part before replacing it.
 */
internal fun JsonObject.editableVisualization(): VisualizationSelection? {
    if (keys != setOf("type", "text")) return null
    val context = stringField("text") ?: return null
    val selection = sequenceOf(context).visualizationSelection() ?: return null
    return selection.takeIf {
        context == it.selectionSection() || context == it.preferredSection() || this == it.part()
    }
}
