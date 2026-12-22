package ai.okou.android.chat

import java.util.regex.Pattern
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

// Respect explicit inline hiding without trying to compute a stylesheet cascade offscreen.
private val hiddenStyle =
    Pattern.compile(
        """(?i)(?:^|;)\s*(?:display\s*:\s*none|visibility\s*:\s*hidden)\s*(?:!\s*important\s*)?(?:;|$)""",
    )

// A rejected document falls back to code. A valid visual such as an image can have no text.
internal fun htmlPreviewText(source: String): String? {
    val body = parseStaticChatHtml(source).body()
    if (body.childrenSize() == 0 && body.html().isBlank()) return null
    body.select("title, style, datalist, [hidden], [popover], dialog:not([open])").remove()
    body.getElementsByAttributeValueMatching("style", hiddenStyle).remove()
    // Separate chart labels without splitting a label across its styled spans.
    for (svg in body.select("svg")) {
        svg.select("desc, defs, symbol, [display=none], [visibility=hidden]").remove()
        svg.text(svg.select("text").eachText().joinToString(" "))
    }
    // Static cards cannot be expanded by tapping them.
    for (details in body.select("details")) {
        val summary = details.selectFirst("> summary")
        if (details.hasAttr("open")) summary?.appendText(" ")
        else details.text(summary?.text().orEmpty())
    }
    return body.text()
}
