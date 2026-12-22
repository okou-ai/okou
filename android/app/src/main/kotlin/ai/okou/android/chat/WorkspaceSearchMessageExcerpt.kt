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

private fun ChatOptionsPayload.searchFields() = buildList {
    add("title" to title)
    // Search has no selection snapshot. Only a multi-choice card exposes a picker.
    if (options.size > 1) for (option in options) add("label" to option.label)
    if (note != null) add("note" to note)
}

private fun HistoryWorkflowRecap.searchFields() = buildList {
    add((if (subtitle == null) "name" else "displayName") to title)
    subtitle?.let { add("name" to it) }
    for (step in steps) {
        add("title" to step.title)
        step.description?.let { add("description" to it) }
    }
}

// The decoders own validation and display text. Only attach offsets to unambiguous
// verbatim field values. Searching the whole JSON for a label can match an ID or preview.
private val literalField = Regex(""""(\w+)"\s*:\s*"([^"\\]*)"""")

private fun FencedCodeBlock.searchParagraph(
    source: String,
    fields: List<Pair<String, String>>,
): Paragraph {
    val positions = mutableMapOf<Pair<String, String>, SourceSpan?>()
    for (span in sourceSpans) {
        val line = source.substring(span.inputIndex, span.inputIndex + span.length)
        for (match in literalField.findAll(line)) {
            val value = checkNotNull(match.groups[2])
            val label = value.value.trimJsWhitespace()
            val field = match.groupValues[1] to label
            if (field !in fields) continue
            val start = value.range.first + value.value.indexOf(label)
            positions[field] =
                if (field in positions) null else span.subSpan(start, start + label.length)
        }
    }
    val paragraph = Paragraph()
    paragraph.sourceSpans = sourceSpans
    for (field in fields) {
        if (paragraph.firstChild != null) paragraph.appendChild(SoftLineBreak())
        val text = Text(field.second)
        positions[field]?.let { text.addSourceSpan(it) }
        paragraph.appendChild(text)
    }
    return paragraph
}
