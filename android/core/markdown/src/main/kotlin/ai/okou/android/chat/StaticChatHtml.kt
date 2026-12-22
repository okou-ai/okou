package ai.okou.android.chat

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

internal fun parseStaticChatHtml(source: String): Document {
    val parsed = Jsoup.parse(source)
    parsed.outputSettings().prettyPrint(false)
    parsed
        .select(
            "script,iframe,frame,object,embed,form,input,button,select,textarea,link,meta,base,foreignObject,animate,animateMotion,animateTransform,set,audio,video,source,track,template",
        )
        .remove()
    return parsed
}

// A rejected document falls back to code. A valid visual such as an image can have no text.
internal fun htmlPreviewText(source: String): String? {
    val parsed = parseStaticChatHtml(source)
    val body = parsed.body()
    if (body.childrenSize() == 0 && body.html().isBlank()) return null
    parsed.applyPreviewStyles()
    // Only the first summary is outside a closed disclosure, even when that summary is hidden.
    for (details in body.select("details")) {
        val summary = details.selectFirst("> summary")
        if (details.hasAttr("open")) summary?.appendText(" ")
        else {
            details.empty()
            if (summary != null) details.appendChild(summary)
        }
    }
    body.select("title, style, datalist, [hidden], [popover], dialog:not([open])").remove()
    body.replaceChartsWithLabels(source.length)
    return body.text()
}

private fun Element.replaceChartsWithLabels(sourceLength: Int) {
    val charts = select("svg")
    if (charts.isEmpty()) return
    charts.select("desc, metadata, clipPath, mask, marker, pattern").remove()
    // Index local targets before detaching the definitions. A use can reference another chart.
    val targets = charts.select("text[id], g[id], symbol[id]").associateBy { "#${it.id()}" }
    charts.select("defs, symbol").remove()

    // Reserve one copy of each original label. Charge only repeated visits against the
    // input size, so a reused group cannot grow a small card into a huge Find entry.
    var remaining = sourceLength
    val seen = mutableSetOf<Element>()
    val active = mutableSetOf<Element>()
    val labels = StringBuilder()
    val read =
        DeepRecursiveFunction<Element, Unit> { node ->
            val repeated = !seen.add(node)
            if (repeated && remaining <= 0) return@DeepRecursiveFunction
            val label = if (node.normalName() == "text") node.text() else null
            if (repeated) {
                remaining -= (label?.length ?: 0) + 1
                if (remaining < 0) return@DeepRecursiveFunction
            }
            if (label != null) labels.append(label).append(' ')
            else if (active.add(node)) {
                for (child in node.selectStream("text, use").iterator()) {
                    if (child.normalName() == "text") callRecursive(child)
                    else {
                        val href = child.attr("href").ifEmpty { child.attr("xlink:href") }
                        callRecursive(targets[href] ?: continue)
                    }
                }
                active.remove(node)
            }
        }
    for (svg in charts) {
        labels.clear()
        read(svg)
        svg.text(labels.toString().trimEnd())
    }
}
