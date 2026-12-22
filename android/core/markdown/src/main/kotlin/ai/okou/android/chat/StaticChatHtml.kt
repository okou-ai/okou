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
    body.select("style, [hidden], svg title, svg desc, svg defs").remove()
    body.getElementsByAttributeValueMatching("style", hiddenStyle).remove()
    return body.text()
}
