package ai.okou.android.chat

import org.jsoup.Jsoup
import org.jsoup.nodes.Document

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
    // Separate chart labels without splitting a label across its styled spans.
    for (svg in body.select("svg")) {
        svg.select("desc, defs, symbol").remove()
        svg.text(svg.select("text").eachText().joinToString(" "))
    }
    return body.text()
}
