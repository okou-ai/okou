package ai.okou.android.artifacts

import java.io.StringReader
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

private val attributeAssignment = Regex("""\s([^\s=]+)\s*=\s*(?:"[^"]*"|'[^']*')""")

// next() coalesces text around comments, processing instructions and CDATA. Locate the
// first visible source token without changing the parser's decoded value.
private val beforeXmlText =
    Regex("""\s+|<!--.*?-->|<\?.*?\?>|<!\[CDATA\[\s*]]>""", RegexOption.DOT_MATCHES_ALL)

private fun String.xmlTextStart(from: Int): Int {
    var start = from
    while (true) {
        val prefix = beforeXmlText.matchAt(this, start) ?: break
        start = prefix.range.last + 1
    }
    if (startsWith("<![CDATA[", start)) {
        start += "<![CDATA[".length
        while (this[start].isWhitespace()) start++
    }
    return start
}

internal fun StructureBuilder.xml() {
    // Subtree copy callbacks only need the text, not the builder's position indexes.
    val source = this.source
    // Reject declarations before feeding untrusted input to the platform XML parser.
    require("<!DOCTYPE" !in source)
    val parser = XmlPullParserFactory.newInstance().newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
    parser.setInput(StringReader(source))

    fun qualified(prefix: String?, name: String) =
        if (prefix.isNullOrEmpty()) name else "$prefix:$name"
    fun tagEnd(): Int {
        // Pull parsers can report the closing bracket's column or the following column.
        val position = offset(parser.lineNumber - 1, 0) + parser.columnNumber - 1
        if (source[position - 1] == '>') return position
        require(source[position] == '>')
        return position + 1
    }

    fun element(parent: DocumentNode?, name: String) {
        var end = tagEnd()
        val start = source.lastIndexOf('<', end - 1)
        val node = add(parent, name, "/$name", start) { source.substring(start, end) }
        val attributes =
            if (parser.attributeCount == 0) emptyMap()
            else
                attributeAssignment.findAll(source.substring(start, end)).associate {
                    it.groupValues[1] to (start + it.range.first + 1)
                }
        val names = mutableSetOf<Pair<String, String>>()
        for (i in 0 until parser.attributeCount) {
            require(names.add(parser.getAttributeNamespace(i) to parser.getAttributeName(i)))
            val attribute = qualified(parser.getAttributePrefix(i), parser.getAttributeName(i))
            val value = parser.getAttributeValue(i)
            add(node, "@$attribute", "/@$attribute", attributes.getValue(attribute), value) {
                value
            }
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
                        add(node, label, "/$label", source.xmlTextStart(contentStart), text) {
                            text
                        }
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
