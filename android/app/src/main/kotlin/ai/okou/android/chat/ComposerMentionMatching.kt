package ai.okou.android.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.forEachChangeReversed
import androidx.compose.ui.text.TextRange

private const val RESERVED_MENTIONS_PER_TYPE = 3
private const val MAX_MENTION_SUGGESTIONS = 2 * RESERVED_MENTIONS_PER_TYPE

internal data class MentionToken(val range: TextRange, val query: String)

internal fun TextFieldState.activeMentionToken(
    mentions: List<ComposerInlineMention>,
): MentionToken? = activeMentionToken(text, selection, mentions)

/** Both suggestion menus match only the plain text around the caret. */
internal fun plainQueryRange(
    text: CharSequence,
    selection: TextRange,
    mentions: List<ComposerInlineMention>,
): TextRange? {
    if (!selection.collapsed) return null
    val caret = selection.start
    val previous = mentions.indexOfLast { it.start < caret }
    val start = mentions.getOrNull(previous)?.end ?: 0
    if (caret <= start) return null
    // Refreshed bindings can arrive before the editor adopts the new text.
    val end = mentions.getOrNull(previous + 1)?.start ?: text.length
    return TextRange(start, minOf(end, text.length))
}

internal fun TextRange.hasQueryTrigger(text: CharSequence, offset: Int, trigger: Char) =
    offset >= start &&
        text[offset] == trigger &&
        (offset == 0 || offset > start && text[offset - 1].isWhitespace())

internal fun activeMentionToken(
    text: CharSequence,
    selection: TextRange,
    mentions: List<ComposerInlineMention>,
): MentionToken? {
    val plain = plainQueryRange(text, selection, mentions) ?: return null
    val caret = selection.start
    var start = caret
    while (start > plain.start && !text[start - 1].isWhitespace() && text[start - 1] != '@') start--
    val at = start - 1
    if (!plain.hasQueryTrigger(text, at, '@')) return null
    var end = caret
    while (end < plain.end && !text[end].isWhitespace() && text[end] != '@') end++
    return MentionToken(TextRange(at, end), text.subSequence(start, caret).toString())
}

internal data class ComposerMentionSource(
    val projects: List<ComposerMentionTarget.Project> = emptyList(),
    val chats: List<ComposerMentionTarget.Chat> = emptyList(),
    val workspace: WorkspaceMentions = WorkspaceMentions(),
    val computers: List<ComposerMentionTarget.Computer> = emptyList(),
    val artifacts: List<ComposerMentionTarget.Artifact> = emptyList(),
    val sourceChats: Map<String, String?> = emptyMap(),
    val loading: Boolean = false,
    val unavailable: Boolean = false,
) {
    val isEmpty: Boolean
        get() = projects.isEmpty() && chats.isEmpty() && computers.isEmpty() && artifacts.isEmpty()

    fun candidates(query: String): List<MentionCandidate> {
        val needle = query.lowercase()
        val projectMatches = projects.rankMentions(needle, MAX_MENTION_SUGGESTIONS)
        val chatLimit =
            MAX_MENTION_SUGGESTIONS - minOf(projectMatches.size, RESERVED_MENTIONS_PER_TYPE)
        val chatMatches = chats.rankMentions(needle, chatLimit)
        val projectLimit =
            MAX_MENTION_SUGGESTIONS - minOf(chatMatches.size, RESERVED_MENTIONS_PER_TYPE)
        val computerMatches = computers.rankMentions(needle, RESERVED_MENTIONS_PER_TYPE)
        val artifactMatches =
            artifacts.rankMentions(needle, RESERVED_MENTIONS_PER_TYPE) {
                sourceChats[it.artifactId]
            }
        return (projectMatches.take(projectLimit) + chatMatches + computerMatches + artifactMatches)
            .sortedBy { it.position != 0 } + workspace.candidates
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
    val sourceChat: String? = null,
)

private fun <T : ComposerMentionTarget.Suggestion> List<T>.rankMentions(
    needle: String,
    limit: Int,
    sourceChat: (T) -> String? = { null },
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
        val candidate = MentionCandidate(target, position, match, sourceChat(target))
        if (position == 0) {
            prefix += candidate
            if (prefix.size == limit) break
        } else inner += candidate
    }
    return prefix + inner.take(limit - prefix.size)
}

/** Keep the IME's exact ranges until the editor publishes its next value. */
internal class ComposerInputEdit(
    private val initial: ComposerInlineContent,
    val externalRevision: Int,
) {
    private val changes = mutableListOf<ComposerTextChange>()
    var content = initial
        private set

    // Identical labels can refer to different resources by the time synchronization runs.
    fun resolve(current: ComposerInlineContent): ComposerInlineContent? =
        when {
            current == initial -> content
            current.text != initial.text -> null
            else -> current.afterChanges(content.text, changes)
        }

    @OptIn(ExperimentalFoundationApi::class)
    fun transform(buffer: TextFieldBuffer, previousComposition: TextRange?) {
        val mentions = content.mentions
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
            }
        }
        // Work from the end so earlier offsets still address the original text and bindings.
        val text = buffer.toString()
        val first = changes.size
        buffer.changes.forEachChangeReversed { newRange, originalRange ->
            changes.add(
                ComposerTextChange(
                    originalRange.min,
                    content.text.substring(originalRange.min, originalRange.max),
                    text.substring(newRange.min, newRange.max),
                ),
            )
        }
        content = content.afterChanges(text, changes.subList(first, changes.size))
    }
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
