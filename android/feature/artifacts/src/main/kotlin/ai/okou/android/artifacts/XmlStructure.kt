package ai.okou.android.artifacts

import java.io.StringReader
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

internal fun StructureBuilder.xml() {
    // Reject declarations before feeding untrusted input to the platform XML parser.
    require("<!DOCTYPE" !in source)
    val parser = XmlPullParserFactory.newInstance().newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
    parser.setInput(StringReader(source))

    fun qualified(prefix: String?, name: String) =
        if (prefix.isNullOrEmpty()) name else "$prefix:$name"
    fun tagEnd(): Int {
        val end = offset(parser.lineNumber - 1, 0) + parser.columnNumber - 1
        require(source[end - 1] == '>')
        return end
    }

    fun element(parent: DocumentNode?, name: String) {
        var end = tagEnd()
        val start = source.lastIndexOf('<', end - 1)
        val node = add(parent, name, "/$name", start) { source.substring(start, end) }
        for (i in 0 until parser.attributeCount) {
            val attribute = qualified(parser.getAttributePrefix(i), parser.getAttributeName(i))
            val value = parser.getAttributeValue(i)
            add(node, "@$attribute", "/@$attribute", start, value) { value }
        }
        var textIndex = 0
        val counts = mutableMapOf<String, Int>()
        var contentStart = end
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    val tag = qualified(parser.prefix, parser.name)
                    val number = counts.getOrDefault(tag, 0) + 1
                    counts[tag] = number
                    element(node, "$tag[$number]")
                    contentStart = tagEnd()
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text
                    if (text.isNotBlank()) {
                        val label = "text()[${++textIndex}]"
                        add(node, label, "/$label", contentStart, text) { text }
                    }
                }
                XmlPullParser.END_TAG -> {
                    end = tagEnd()
                    return
                }
                XmlPullParser.END_DOCUMENT -> error("Unclosed XML element")
            }
        }
    }
    require(parser.nextTag() == XmlPullParser.START_TAG)
    element(null, qualified(parser.prefix, parser.name))
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        require(parser.eventType == XmlPullParser.TEXT && parser.isWhitespace)
    }
}
