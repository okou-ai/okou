package ai.okou.android.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange

private const val RESERVED_MENTIONS_PER_TYPE = 3
private const val MAX_MENTION_SUGGESTIONS = 2 * RESERVED_MENTIONS_PER_TYPE

internal data class MentionToken(val range: TextRange, val query: String)

internal fun TextFieldState.activeMentionToken(
    mentions: List<ComposerInlineMention>,
): MentionToken? = activeMentionToken(text, selection, mentions)

internal fun activeMentionToken(
    text: CharSequence,
    selection: TextRange,
    mentions: List<ComposerInlineMention>,
): MentionToken? {
    if (!selection.collapsed) return null
    val caret = selection.start
    val previous = mentions.lastOrNull { it.start < caret }
    if (previous != null && caret <= previous.end) return null
    val floor = previous?.end ?: 0
    var start = caret
    while (start > floor && !text[start - 1].isWhitespace() && text[start - 1] != '@') start--
    val at = start - 1
    if (at < floor || text[at] != '@' || at > 0 && !text[at - 1].isWhitespace()) return null
    val limit = mentions.firstOrNull { it.start >= caret }?.start ?: text.length
    var end = caret
    while (end < limit && !text[end].isWhitespace() && text[end] != '@') end++
    return MentionToken(TextRange(at, end), text.subSequence(start, caret).toString())
}

internal data class ComposerMentionSource(
    val projects: List<ComposerMentionTarget.Project> = emptyList(),
    val chats: List<ComposerMentionTarget.Chat> = emptyList(),
) {
    val isEmpty: Boolean
        get() = projects.isEmpty() && chats.isEmpty()

    fun candidates(query: String): List<MentionCandidate> {
        val needle = query.lowercase()
        val projectMatches = projects.rankMentions(needle, MAX_MENTION_SUGGESTIONS)
        val chatLimit =
            MAX_MENTION_SUGGESTIONS - minOf(projectMatches.size, RESERVED_MENTIONS_PER_TYPE)
        val chatMatches = chats.rankMentions(needle, chatLimit)
        val projectLimit =
            MAX_MENTION_SUGGESTIONS - minOf(chatMatches.size, RESERVED_MENTIONS_PER_TYPE)
        return (projectMatches.take(projectLimit) + chatMatches).sortedBy { it.position != 0 }
    }
}

internal fun composerMentionSource(
    projects: List<ConfirmedProject>,
    chats: List<ConfirmedChat>,
): ComposerMentionSource =
    ComposerMentionSource(
        projects.mapNotNull {
            ComposerMentionTarget.Project(it.id, it.name)
                .takeIf(ComposerMentionTarget::isValidMention)
        },
        chats.mapNotNull {
            val title = it.title?.takeIf { title -> title.isNotEmpty() }
            if (it.hidden == true || title == null) null
            else
                ComposerMentionTarget.Chat(it.id, title)
                    .takeIf(ComposerMentionTarget::isValidMention)
        },
    )

internal data class MentionCandidate(
    val target: ComposerMentionTarget.Suggestion,
    val position: Int,
    val match: IntRange?,
)

private fun List<ComposerMentionTarget.Suggestion>.rankMentions(
    needle: String,
    limit: Int,
): List<MentionCandidate> {
    val prefix = mutableListOf<MentionCandidate>()
    val inner = mutableListOf<MentionCandidate>()
    for (target in this) {
        val title = target.title.lowercase()
        val position = title.indexOf(needle)
        if (position < 0 || position > 0 && inner.size == limit) continue
        val match =
            if (needle.isNotEmpty() && title.length == target.title.length)
                position until position + needle.length
            else null
        val candidate = MentionCandidate(target, position, match)
        if (position == 0) {
            prefix += candidate
            if (prefix.size == limit) break
        } else inner += candidate
    }
    return prefix + inner.take(limit - prefix.size)
}

internal data class ComposerMentionInsert(
    val text: String,
    val selection: TextRange,
    val mentions: List<ComposerInlineMention>,
)

internal fun insertMention(
    text: String,
    mentions: List<ComposerInlineMention>,
    token: MentionToken,
    target: ComposerMentionTarget,
): ComposerMentionInsert {
    val start = token.range.min
    val end = token.range.max
    val label = target.displayToken()
    val padding = if (text.getOrNull(end)?.isWhitespace() == true) "" else " "
    val replacement = label + padding
    val caret = start + replacement.length + if (text.getOrNull(end) == ' ') 1 else 0
    return ComposerMentionInsert(
        text.replaceRange(start, end, replacement),
        TextRange(caret),
        (mentions.afterTextEdit(start, end, replacement.length) +
                ComposerInlineMention(start, start + label.length, target))
            .sortedBy { it.start },
    )
}

@OptIn(ExperimentalFoundationApi::class)
internal fun applyMentionInputTransform(
    buffer: TextFieldBuffer,
    previousComposition: TextRange?,
    mentions: List<ComposerInlineMention>,
): List<ComposerInlineMention> {
    if (mentions.isEmpty() || buffer.changes.changeCount == 0) return mentions
    if (buffer.changes.changeCount == 1 && previousComposition == null) {
        val originalRange = buffer.changes.getOriginalRange(0)
        val newRange = buffer.changes.getRange(0)
        val start = originalRange.min
        val oldEnd = originalRange.max
        val backspaced = mentions.firstOrNull {
            it.end == oldEnd && start >= it.start && start < oldEnd
        }
        if (
            backspaced != null &&
                newRange.collapsed &&
                buffer.originalSelection == TextRange(oldEnd) &&
                buffer.selection == TextRange(start)
        ) {
            if (start > backspaced.start) {
                buffer.replace(backspaced.start, start, "")
            }
            buffer.selection = TextRange(backspaced.start)
            return mentions.afterTextEdit(backspaced.start, backspaced.end, 0)
        }
    }
    var remaining = mentions
    val orderedChanges =
        (0 until buffer.changes.changeCount)
            .map { index ->
                buffer.changes.getOriginalRange(index) to buffer.changes.getRange(index)
            }
            .sortedByDescending { it.first.min }
    for ((originalRange, newRange) in orderedChanges) {
        remaining = remaining.afterTextEdit(originalRange.min, originalRange.max, newRange.length)
    }
    return remaining
}

// A tap and a character key can land at the same offset inside a mention. Only the
// key moves across the entire token, regardless of the final character's UTF-16 length.
internal fun moveAcrossMention(
    selection: TextRange,
    mentions: List<ComposerInlineMention>,
    backward: Boolean,
): TextRange? {
    if (!selection.collapsed) return null
    val caret = selection.start
    return if (backward) {
        mentions.firstOrNull { it.end == caret }?.let { TextRange(it.start) }
    } else {
        mentions.firstOrNull { it.start == caret }?.let { TextRange(it.end) }
    }
}

internal fun snapMentionSelection(
    selection: TextRange,
    composition: TextRange?,
    mentions: List<ComposerInlineMention>,
): TextRange {
    if (composition != null || mentions.isEmpty()) return selection
    return if (selection.collapsed) {
        val caret = selection.start
        val mention =
            mentions.firstOrNull { caret > it.start && caret < it.end } ?: return selection
        TextRange(if (caret - mention.start <= mention.end - caret) mention.start else mention.end)
    } else {
        val start =
            mentions.firstOrNull { selection.min > it.start && selection.min < it.end }?.start
                ?: selection.min
        val end =
            mentions.firstOrNull { selection.max > it.start && selection.max < it.end }?.end
                ?: selection.max
        if (selection.reversed) TextRange(end, start) else TextRange(start, end)
    }
}
