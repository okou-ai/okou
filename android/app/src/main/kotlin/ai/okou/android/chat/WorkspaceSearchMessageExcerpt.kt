package ai.okou.android.chat

import kotlinx.serialization.json.Json
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text

internal fun workspaceSearchMessageExcerpt(
    source: String,
    ranges: List<IntRange>,
    htmlPreviewEnabled: Boolean = false,
): SearchMessageExcerpt {
    val document = parseSearchMarkdown(source)
    val recap = readWorkflowRecap(source)
    // Replace only top-level cards in this search tree. Keep their block spans for navigation.
    var node = document.firstChild
    while (node != null) {
        val fence = node
        node = fence.next
        if (fence !is FencedCodeBlock || fence.closingFenceLength == null) continue
        val fields =
            when {
                recap != null -> recap.searchFields()
                fence.isOptionsFence() -> parseOptionsFencePayload(fence.literal)?.searchFields()
                else -> null
            } ?: continue
        fence.insertBefore(fence.searchParagraph(source, fields))
        fence.unlink()
    }
    return workspaceSearchMarkdownExcerpt(
        source,
        ranges,
        document,
        htmlPreview = htmlPreviewEnabled,
    )
}

private data class SearchField(val key: String, val text: String, val visible: Boolean = true)

private fun ChatOptionsPayload.searchFields() = buildList {
    add(SearchField("title", title))
    // Search has no selection snapshot. Only a multi-choice card exposes a picker.
    if (options.size > 1) {
        for (option in options) add(SearchField("label", option.label))
        // Count button labels when checking for ambiguity, but never show them.
        for (action in actions) add(SearchField("label", action.label, visible = false))
    }
    if (note != null) add(SearchField("note", note))
}

private fun HistoryWorkflowRecap.searchFields() = buildList {
    add(SearchField(if (subtitle == null) "name" else "displayName", title))
    subtitle?.let { add(SearchField("name", it)) }
    for (step in steps) {
        add(SearchField("title", step.title))
        step.description?.let { add(SearchField("description", it)) }
    }
}

// Count properties even when their values contain escapes. Only verbatim strings
// have a capture that can supply offsets for the decoder's display text.
private val jsonProperty = Regex("\"([\\w\\\\]*\\w)\"\\s*:\\s*(?:\"([^\"\\\\]*)\")?")

private fun MatchResult.propertyKey(): String {
    val key = groupValues[1]
    return if ('\\' in key) Json.decodeFromString<String>("\"$key\"") else key
}

private fun FencedCodeBlock.searchParagraph(
    source: String,
    fields: List<SearchField>,
): Paragraph {
    // A key and its value can be on separate lines. Use the indexed source so
    // indentation and CRLF offsets survive CommonMark's normalization.
    val spans = sourceSpans
    val offset = spans.first().inputIndex
    val raw = source.substring(offset, spans.last().inputIndex)
    val properties = jsonProperty.findAll(raw).groupBy({ it.propertyKey() }, { it.groups[2] })
    val decoded = fields.groupBy { it.key }
    val paragraph = Paragraph()
    paragraph.sourceSpans = spans
    for (field in fields) {
        if (!field.visible) continue
        if (paragraph.firstChild != null) paragraph.appendChild(SoftLineBreak())
        val text = Text(field.text)
        paragraph.appendChild(text)

        // JSON decoding can discard an overwritten key. Never borrow its location.
        val candidates = properties[field.key] ?: continue
        val peers = decoded.getValue(field.key)
        if (candidates.size != peers.size || peers.count { it.text == field.text } != 1) continue
        val value =
            candidates.singleOrNull {
                it != null && (it.value == field.text || it.value.trimJsWhitespace() == field.text)
            } ?: continue
        val start = offset + value.range.first + value.value.indexOf(field.text)
        val line = spans.last { it.inputIndex <= start }
        val column = start - line.inputIndex
        text.addSourceSpan(line.subSpan(column, column + field.text.length))
    }
    return paragraph
}
