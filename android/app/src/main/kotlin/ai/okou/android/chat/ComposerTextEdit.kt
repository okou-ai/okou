package ai.okou.android.chat

import androidx.compose.ui.text.TextRange

/** A programmatic edit updates the text, bindings and selection together. */
internal data class ComposerTextEdit(val content: ComposerInlineContent, val selection: TextRange)

internal fun ComposerInlineContent.replaceSelection(range: TextRange, replacement: String) =
    ComposerTextEdit(
        replaceRange(range.min, range.max, replacement),
        TextRange(range.min + replacement.length),
    )

internal fun ComposerInlineContent.insertWorkflow(
    selection: TextRange,
    name: String,
    token: WorkflowToken?,
): ComposerTextEdit {
    // The options picker can commit before the editor observes a newly bound label.
    val range = token?.range ?: TextRange(snapMentionSelection(selection, null, mentions).max)
    val separator =
        if (token == null && range.min > 0 && plainWhitespaceAt(range.min - 1) == null) " " else ""
    return insertToken(range, "$separator/$name")
}

internal fun ComposerInlineContent.insertMention(
    token: MentionToken,
    target: ComposerMentionTarget,
): ComposerTextEdit = insertToken(token.range, target.displayToken(), target)

private fun ComposerInlineContent.plainWhitespaceAt(index: Int) =
    text.getOrNull(index)?.takeIf { it.isWhitespace() && !mentions.overlaps(index, index + 1) }

private fun ComposerInlineContent.insertToken(
    range: TextRange,
    token: String,
    target: ComposerMentionTarget? = null,
): ComposerTextEdit {
    val next = plainWhitespaceAt(range.max)
    val replacement = if (next == null) "$token " else token
    val edited = replaceRange(range.min, range.max, replacement)
    val content =
        if (target == null) edited
        else {
            val span = ComposerInlineMention(range.min, range.min + token.length, target)
            edited.copy(mentions = (edited.mentions + span).sortedBy { it.start })
        }
    // Step past a space already in the draft, but leave a following newline intact.
    val cursor = range.min + replacement.length + if (next == ' ') 1 else 0
    return ComposerTextEdit(content, TextRange(cursor))
}

internal fun ComposerInlineContent.insertConversationFollowup(prompt: String): ComposerTextEdit {
    plainLineStart(prompt)?.let { start ->
        return ComposerTextEdit(this, TextRange(start, start + prompt.length))
    }
    val separator = if (text.isEmpty() || text.endsWith('\n')) "" else "\n"
    val result = replaceRange(text.length, text.length, separator + prompt)
    return ComposerTextEdit(result, TextRange(result.text.length))
}
