package ai.okou.android.chat

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

internal fun parseStaticChatHtml(source: String, trackPosition: Boolean = false): Document {
    val parsed = Jsoup.parse(source, Parser.htmlParser().setTrackPosition(trackPosition))
    parsed.outputSettings().prettyPrint(false)
    parsed
        .select(
            "script,iframe,frame,object,embed,form,input,button,select,textarea,link,meta,base,foreignObject,animate,animateMotion,animateTransform,set,audio,video,source,track,template",
        )
        .remove()
    return parsed
}

// A rejected document falls back to code. A valid visual such as an image can have no text.
internal fun htmlPreviewText(source: String): String? = htmlPreviewBody(source)?.text()

internal fun htmlPreviewBody(
    source: String,
    chartLabels: MutableMap<Element, List<TextNode>>? = null,
): Element? {
    val parsed = parseStaticChatHtml(source, trackPosition = chartLabels != null)
    val body = parsed.body()
    if (body.childrenSize() == 0 && body.html().isBlank()) return null
    val svgVisibility = parsed.applyPreviewStyles()
    val targets = body.svgTargets()
    // Only the first summary is outside a closed disclosure, even when that summary is hidden.
    for (details in body.select("details")) {
        val summary = details.selectFirst("> summary")
        if (details.hasAttr("open")) summary?.appendText(" ")
        else {
            details.empty()
            if (summary != null) details.appendChild(summary)
        }
    }
    // Jsoup looks at the next sibling to separate blocks from inline text. Comments obscure it.
    body
        .selectNodes("title, style, datalist, [hidden], [popover], dialog:not([open]), ::comment")
        .remove()
    body.replaceChartsWithLabels(source.length, targets, svgVisibility, chartLabels)
    return body
}

// The first ID in the document wins, even if its definition lives inside a hidden sheet.
private fun Element.svgTargets(): Map<String, Element> {
    if (selectFirst("svg use") == null) return emptyMap()
    val supported = setOf("text", "g", "symbol")
    return select("[id]")
        .asReversed()
        .associateBy { "#${it.id()}" }
        .filterValues {
            it.tag().namespace() == Parser.NamespaceSvg && it.normalName() in supported
        }
}

private data class SvgVisit(
    val node: Element,
    val visible: Boolean,
    // Null outside a label. All spans share the repeat decision of their enclosing text.
    val repeatedLabel: Boolean?,
)

private fun Element.replaceChartsWithLabels(
    sourceLength: Int,
    targets: Map<String, Element>,
    visibility: Map<Element, Boolean>,
    chartLabels: MutableMap<Element, List<TextNode>>?,
) {
    val charts = select("svg:not(svg svg)")
    if (charts.isEmpty()) return
    val containers = setOf("svg", "a", "g", "switch", "use", "text", "tspan", "textpath")

    // Reserve one copy of each original label. Charge only repeated visits against the
    // input size, so a reused group cannot grow a small card into a huge Find entry.
    var remaining = sourceLength
    val seen = mutableSetOf<SvgVisit>()
    val active = mutableSetOf<Element>()
    val labels = StringBuilder()
    // Search also needs the original text nodes in paint order, including reused labels.
    val nodes = chartLabels?.let { mutableListOf<TextNode>() }
    fun visit(node: Element, inherited: Boolean, repeatedLabel: Boolean? = null) =
        SvgVisit(node, visibility[node] ?: inherited, repeatedLabel)

    val read =
        DeepRecursiveFunction<SvgVisit, Unit> { current ->
            val (node, visible, repeatedLabel) = current
            val repeated = repeatedLabel ?: !seen.add(current)
            if (repeated) {
                remaining -= 1 + node.childNodeSize()
                if (remaining < 0) return@DeepRecursiveFunction
            }
            if (node.hasAttr("hidden") || !active.add(node)) return@DeepRecursiveFunction
            if (node.normalName() == "use") {
                val href = node.attr("href").ifEmpty { node.attr("xlink:href") }
                targets[href]?.let { callRecursive(visit(it, visible)) }
            } else {
                val start = labels.length
                val firstNode = nodes?.size ?: 0
                val isLabel = node.normalName() == "text"
                val label = if (isLabel) repeated else repeatedLabel
                for (child in node.childNodes()) {
                    if (repeated && remaining < 0) break
                    if (child is Element && child.normalName() in containers) {
                        callRecursive(visit(child, visible, label))
                    } else if (child is TextNode && label != null && visible) {
                        labels.append(child.wholeText)
                        nodes?.add(child)
                    }
                }
                if (isLabel) {
                    // A number and its unit can span several tspans. Keep the label whole.
                    if (repeated) remaining -= labels.length - start
                    if (repeated && remaining < 0) {
                        labels.setLength(start)
                        nodes?.subList(firstNode, nodes.size)?.clear()
                    } else labels.append(' ')
                }
            }
            active.remove(node)
        }
    for (svg in charts) {
        labels.clear()
        nodes?.clear()
        read(visit(svg, true))
        if (nodes != null) chartLabels[svg] = nodes.toList()
        svg.text(labels.toString().trimEnd())
    }
}
