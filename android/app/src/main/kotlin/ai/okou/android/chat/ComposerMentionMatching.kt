package ai.okou.android.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

private const val RESERVED_MENTIONS_PER_TYPE = 3
private const val MAX_MENTION_SUGGESTIONS = 2 * RESERVED_MENTIONS_PER_TYPE

internal data class MentionToken(val range: TextRange, val query: String)

internal fun TextFieldValue.activeMentionToken(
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
    return MentionToken(TextRange(at, end), text.substring(start, caret))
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
    val target: ComposerMentionTarget,
    val position: Int,
    val match: IntRange?,
)

private fun List<ComposerMentionTarget>.rankMentions(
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

internal data class ComposerMentionEdit(
    val value: TextFieldValue,
    val mentions: List<ComposerInlineMention>,
)

internal fun insertMention(
    value: TextFieldValue,
    mentions: List<ComposerInlineMention>,
    token: MentionToken,
    target: ComposerMentionTarget,
): ComposerMentionEdit {
    val start = token.range.min
    val end = token.range.max
    val label = target.displayToken()
    val padding = if (value.text.getOrNull(end)?.isWhitespace() == true) "" else " "
    val replacement = label + padding
    val caret = start + replacement.length + if (value.text.getOrNull(end) == ' ') 1 else 0
    return ComposerMentionEdit(
        TextFieldValue(value.text.replaceRange(start, end, replacement), TextRange(caret)),
        (mentions.afterTextEdit(start, end, replacement.length) +
                ComposerInlineMention(start, start + label.length, target))
            .sortedBy { it.start },
    )
}

internal fun applyComposerTextEdit(
    previous: TextFieldValue,
    mentions: List<ComposerInlineMention>,
    incoming: TextFieldValue,
): ComposerMentionEdit {
    if (mentions.isEmpty()) return ComposerMentionEdit(incoming, mentions)
    if (previous.text == incoming.text)
        return ComposerMentionEdit(incoming.snapSelection(mentions, previous.selection), mentions)

    val before = previous.text
    val after = incoming.text
    // Prefer a suffix anchored at the new caret. An unrestricted common prefix can
    // misidentify edits of repeated characters on either side of a mention boundary.
    val prefixLimit = minOf(incoming.selection.min, previous.selection.min)
    var start = 0
    while (start < prefixLimit && before[start] == after[start]) start++
    var oldEnd = before.length
    var newEnd = after.length
    while (
        oldEnd > start &&
            newEnd > start &&
            before[oldEnd - 1] == after[newEnd - 1] &&
            (newEnd > incoming.selection.max || oldEnd > previous.selection.max)
    ) {
        oldEnd--
        newEnd--
    }
    // The selected text was replaced even when the paste begins with the same characters.
    val replacesSelection =
        !previous.selection.collapsed &&
            start == previous.selection.min &&
            oldEnd == previous.selection.max &&
            newEnd == incoming.selection.max
    if (!replacesSelection)
        while (start < minOf(oldEnd, newEnd) && before[start] == after[start]) start++

    val backspaced = mentions.firstOrNull {
        it.end == oldEnd && start >= it.start && start < oldEnd
    }
    if (
        backspaced != null &&
            previous.composition == null &&
            incoming.composition == null &&
            previous.selection == TextRange(oldEnd) &&
            incoming.selection == TextRange(start) &&
            newEnd == start
    ) {
        val text = before.removeRange(backspaced.start, backspaced.end)
        return ComposerMentionEdit(
            TextFieldValue(text, TextRange(backspaced.start)),
            mentions.afterTextEdit(backspaced.start, backspaced.end, 0),
        )
    }
    val remaining = mentions.afterTextEdit(start, oldEnd, newEnd - start)
    return ComposerMentionEdit(incoming.snapSelection(remaining, previous.selection), remaining)
}

private fun TextFieldValue.snapSelection(
    mentions: List<ComposerInlineMention>,
    previous: TextRange,
): TextFieldValue {
    if (composition != null || mentions.isEmpty()) return this
    val selection = selection
    val snapped =
        if (selection.collapsed) {
            val caret = selection.start
            val mention = mentions.firstOrNull { caret > it.start && caret < it.end } ?: return this
            val boundary =
                when {
                    previous == TextRange(mention.start) && caret == mention.start + 1 ->
                        mention.end
                    previous == TextRange(mention.end) && caret == mention.end - 1 -> mention.start
                    caret - mention.start <= mention.end - caret -> mention.start
                    else -> mention.end
                }
            TextRange(boundary)
        } else {
            val start =
                mentions.firstOrNull { selection.min > it.start && selection.min < it.end }?.start
                    ?: selection.min
            val end =
                mentions.firstOrNull { selection.max > it.start && selection.max < it.end }?.end
                    ?: selection.max
            if (selection.reversed) TextRange(end, start) else TextRange(start, end)
        }
    return if (snapped == selection) this else copy(selection = snapped)
}
