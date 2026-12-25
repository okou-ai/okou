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

internal interface ComposerMentionLocalCatalog {
    val isEmpty: Boolean

    fun rankProjects(needle: String, limit: Int): List<MentionCandidate>

    fun rankChats(needle: String, limit: Int): List<MentionCandidate>
}

internal data class ListComposerMentionLocalCatalog(
    val projects: List<ComposerMentionTarget.Project> = emptyList(),
    val chats: List<ComposerMentionTarget.Chat> = emptyList(),
) : ComposerMentionLocalCatalog {
    override val isEmpty: Boolean
        get() = projects.isEmpty() && chats.isEmpty()

    override fun rankProjects(needle: String, limit: Int): List<MentionCandidate> =
        projects.rankMentions(needle, limit)

    override fun rankChats(needle: String, limit: Int): List<MentionCandidate> =
        chats.rankMentions(needle, limit)
}

internal data class ComposerMentionSource(
    val local: ComposerMentionLocalCatalog = ListComposerMentionLocalCatalog(),
    val workspace: WorkspaceMentions = WorkspaceMentions(),
    val computers: List<ComposerMentionTarget.Computer> = emptyList(),
    val artifacts: List<ComposerMentionTarget.Artifact> = emptyList(),
    val sourceChats: Map<String, String?> = emptyMap(),
    val loading: Boolean = false,
    val unavailable: Boolean = false,
) {
    constructor(
        projects: List<ComposerMentionTarget.Project>,
        chats: List<ComposerMentionTarget.Chat>,
        workspace: WorkspaceMentions = WorkspaceMentions(),
        computers: List<ComposerMentionTarget.Computer> = emptyList(),
        artifacts: List<ComposerMentionTarget.Artifact> = emptyList(),
        sourceChats: Map<String, String?> = emptyMap(),
        loading: Boolean = false,
        unavailable: Boolean = false,
    ) : this(
        local = ListComposerMentionLocalCatalog(projects, chats),
        workspace = workspace,
        computers = computers,
        artifacts = artifacts,
        sourceChats = sourceChats,
        loading = loading,
        unavailable = unavailable,
    )

    val isEmpty: Boolean
        get() = local.isEmpty && computers.isEmpty() && artifacts.isEmpty()

    fun candidates(query: String): List<MentionCandidate> {
        val needle = query.lowercase()
        val projectMatches = local.rankProjects(needle, MAX_MENTION_SUGGESTIONS)
        val chatLimit =
            MAX_MENTION_SUGGESTIONS - minOf(projectMatches.size, RESERVED_MENTIONS_PER_TYPE)
        val chatMatches = local.rankChats(needle, chatLimit)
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
): List<MentionCandidate> =
    rankMentionItems(
        needle = needle,
        limit = limit,
        titleOf = { it.title },
        buildTarget = { item, _ -> item },
        sourceChat = sourceChat,
    )

internal inline fun <R, T : ComposerMentionTarget.Suggestion> List<R>.rankMentionItems(
    needle: String,
    limit: Int,
    titleOf: (R) -> String?,
    buildTarget: (R, String) -> T?,
    sourceChat: (T) -> String? = { null },
): List<MentionCandidate> {
    if (limit <= 0) return emptyList()
    val prefix = ArrayList<MentionCandidate>(limit)
    var inner: ArrayList<MentionCandidate>? = null
    for (item in this) {
        val rawTitle = titleOf(item) ?: continue
        val position: Int
        val match: IntRange?
        if (needle.isEmpty()) {
            position = 0
            match = null
        } else {
            val title = rawTitle.lowercase()
            position = title.indexOf(needle)
            if (position < 0 || position > 0 && (inner?.size ?: 0) >= limit - prefix.size) {
                continue
            }
            match =
                if (title.length == rawTitle.length) position until position + needle.length
                else null
        }
        val target = buildTarget(item, rawTitle) ?: continue
        val candidate = MentionCandidate(target, position, match, sourceChat(target))
        if (position == 0) {
            prefix += candidate
            if (prefix.size == limit) break
        } else {
            val matches = inner ?: ArrayList<MentionCandidate>(limit).also { inner = it }
            matches += candidate
        }
    }
    val secondary = inner
    return if (secondary == null || prefix.size == limit) prefix
    else prefix + secondary.take(limit - prefix.size)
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
