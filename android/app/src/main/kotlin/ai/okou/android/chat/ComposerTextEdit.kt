package ai.okou.android.chat

import ai.okou.android.remotedevices.ChromeProfile
import androidx.compose.ui.text.TextRange

/** A programmatic edit updates the text, bindings and selection together. */
internal data class ComposerTextEdit(val content: ComposerInlineContent, val selection: TextRange)

// A picker or dictation can start before the editor observes a newly bound label.
internal fun ComposerInlineContent.atSelection(
    selection: TextRange,
    composition: TextRange? = null,
) = ComposerTextEdit(this, snapMentionSelection(selection, composition, mentions))

internal fun ComposerTextEdit.workflowToken() =
    activeWorkflowToken(content.text, selection, content.mentions)

internal fun ComposerTextEdit.mentionToken() =
    activeMentionToken(content.text, selection, content.mentions)

internal fun ComposerTextEdit.replaceSelection(replacement: String) =
    ComposerTextEdit(
        content.replaceRange(selection.min, selection.max, replacement),
        TextRange(selection.min + replacement.length),
    )

internal fun ComposerTextEdit.insertWorkflow(
    name: String,
    token: WorkflowToken?,
): ComposerTextEdit {
    val range = token?.range ?: TextRange(selection.max)
    val separator =
        if (token == null && range.min > 0 && content.plainWhitespaceAt(range.min - 1) == null) " "
        else ""
    return content.insertToken(range, "$separator/$name")
}

internal fun ComposerInlineContent.insertMention(
    token: MentionToken,
    target: ComposerMentionTarget,
): ComposerTextEdit = insertToken(token.range, target.displayToken(), target)

internal fun ComposerTextEdit.insertTemplate(
    target: ComposerMentionTarget.Template,
): ComposerTextEdit = content.insertToken(selection, target.displayToken(), target)

internal fun ComposerInlineContent.insertSkill(
    token: WorkflowToken,
    skill: ComposerMentionTarget.WorkspaceSkill,
): ComposerTextEdit = insertToken(token.range, skill.displayToken(), skill)

internal fun ComposerTextEdit.selectProfiles(
    mention: ComposerInlineMention,
    profiles: List<ChromeProfile>,
): ComposerTextEdit {
    val computer = mention.target as ComposerMentionTarget.Computer
    val replacement = mention.copy(target = computer.copy(chromeProfiles = profiles))
    return copy(
        content =
            content.copy(
                mentions =
                    content.mentions.map {
                        if (it == mention) replacement else it
                    },
            ),
    )
}

private fun ComposerInlineContent.plainWhitespaceAt(index: Int) =
    text.getOrNull(index)?.takeIf { it.isWhitespace() && !mentions.overlaps(index, index + 1) }

private fun ComposerInlineContent.insertToken(
    range: TextRange,
    token: String,
    target: ComposerMentionTarget? = null,
): ComposerTextEdit {
    val next = plainWhitespaceAt(range.max)
    // A template is a standalone part. Keep adjacent prose and template-only messages exact.
    val replacement =
        if (next == null && target !is ComposerMentionTarget.Template) "$token " else token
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
