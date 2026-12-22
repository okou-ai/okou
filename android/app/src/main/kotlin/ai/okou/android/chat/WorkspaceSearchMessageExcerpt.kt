package ai.okou.android.chat

import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.SourceSpan
import org.commonmark.node.Text

internal fun workspaceSearchMessageExcerpt(
    source: String,
    ranges: List<IntRange>,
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
    return workspaceSearchMarkdownExcerpt(source, ranges, document)
}

private data class SearchField(val key: String?, val text: String)

private fun ChatOptionsPayload.searchFields() = buildList {
    add(SearchField("title", title))
    // Search has no selection snapshot. Only a multi-choice card exposes a picker.
    if (options.size > 1) {
        for (option in options) {
            // Buttons use the same JSON key. A matching button cannot locate the choice.
            val key = "label".takeUnless { actions.any { it.label == option.label } }
            add(SearchField(key, option.label))
        }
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

// The decoders own validation and display text. Only attach offsets to unambiguous
// verbatim field values. Searching the whole JSON for a label can match an ID or preview.
private val literalField = Regex("\"(\\w+)\"\\s*:\\s*\"([^\"\\\\]*)\"")

private fun FencedCodeBlock.searchParagraph(
    source: String,
    fields: List<SearchField>,
): Paragraph {
    val positions = mutableMapOf<SearchField, SourceSpan?>()
    for (span in sourceSpans) {
        val line = source.substring(span.inputIndex, span.inputIndex + span.length)
        for (match in literalField.findAll(line)) {
            val value = checkNotNull(match.groups[2])
            val label = value.value.trimJsWhitespace()
            val field = SearchField(match.groupValues[1], label)
            if (fields.count { it == field } != 1) continue
            val start = value.range.first + value.value.indexOf(label)
            positions[field] =
                if (field in positions) null else span.subSpan(start, start + label.length)
        }
    }
    val paragraph = Paragraph()
    paragraph.sourceSpans = sourceSpans
    for (field in fields) {
        if (paragraph.firstChild != null) paragraph.appendChild(SoftLineBreak())
        val text = Text(field.text)
        positions[field]?.let { text.addSourceSpan(it) }
        paragraph.appendChild(text)
    }
    return paragraph
}
