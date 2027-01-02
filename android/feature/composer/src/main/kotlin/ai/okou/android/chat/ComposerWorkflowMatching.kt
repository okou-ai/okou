package ai.okou.android.chat

import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1 as MessageText
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant10 as Feedback
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant10NoteItemVariant1 as NoteText
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant13 as ArtifactReference
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant14 as FileReference
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant15 as SkillReference
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant17 as ComputerReference
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant2 as ChatReference
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant3 as TemplateReference
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant4 as ProjectReference
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.flow.Flow

data class ComposerWorkflowChoice(
    val id: String,
    val name: String,
    val displayName: String? = null,
    val description: String? = null,
)

data class ComposerWorkflowCatalogSnapshot(
    val workflows: List<ComposerWorkflowChoice>,
    val recent: List<String> = emptyList(),
) {
    private val byName by lazy { workflows.associateBy { it.name } }
    private val byId by lazy { workflows.associateBy { it.id } }

    // Name and recency tie-breaks are properties of the catalog, independent of the query.
    internal val alphabetical by lazy {
        workflows.sortedWith(compareBy<ComposerWorkflowChoice> { it.name }.thenBy { it.id })
    }
    internal val searchOrder by lazy {
        if (recent.isEmpty()) alphabetical
        else {
            val priority = recent.withIndex().associate { it.value to it.index }
            alphabetical.sortedBy { priority[it.id] ?: Int.MAX_VALUE }
        }
    }
    internal val recentChoices by lazy { recent.distinct().mapNotNull(byId::get).take(3) }

    fun matches(command: ComposerWorkflowChoice): Boolean = byName[command.name]?.id == command.id

    // A visible query keeps its labels and recent order. Refresh only names or IDs it showed.
    fun refreshTargets(
        current: ComposerWorkflowCatalogSnapshot,
    ): ComposerWorkflowCatalogSnapshot {
        if (workflows === current.workflows || workflows.all(current::matches)) return this
        val updated =
            current.workflows.mapNotNull { command ->
                val shown = byId[command.id]
                when {
                    shown?.name == command.name -> shown
                    shown != null || command.name in byName -> command
                    else -> null
                }
            }
        return copy(workflows = updated)
    }
}

data class ComposerWorkflowState(
    val snapshot: ComposerWorkflowCatalogSnapshot? = null,
    val failed: Boolean = false,
    // A stopped collector can miss the denial and see only a subsequent successful read.
    val accessGeneration: Long = 0,
)

interface ComposerWorkflowCatalog {
    val updates: Flow<ComposerWorkflowState>

    fun current(): ComposerWorkflowState

    suspend fun showSuggestions(threadId: String?)
}

data class WorkflowToken(val range: TextRange, val query: String)

private val fuzzyPartPattern = Regex("[0-9]+|[^0-9]")

internal class SlashQuery(query: String) {
    val term: String = query.trim().removePrefix("/").lowercase()
    private val contiguous = listOf(term)
    private val fuzzy by lazy { fuzzyPartPattern.findAll(term).map { it.value }.toList() }

    fun nameRank(label: String): Int {
        if (term.isEmpty()) return 0
        val name = label.lowercase()
        val hit = name.indexOf(term)
        if (hit >= 0)
            return when {
                name == term -> 0
                hit == 0 -> 1
                else -> 2
            }
        if (term.length < 3) return -1
        var offset = 0
        val parts = fuzzy
        for (index in parts.indices) {
            val part = parts[index]
            val start = name.indexOf(part, offset)
            if (start < 0) return -1
            offset = start + part.length
        }
        return 3
    }

    // Only a name miss reaches metadata. Avoid a case-insensitive region comparison at every
    // offset in a long description. Leave non-ASCII case pairs to the platform.
    fun matchesText(text: String?): Boolean {
        if (text == null) return false
        val first = term.first()
        val upper = first.uppercaseChar()
        for (i in 0..text.length - term.length) {
            val c = text[i]
            if (first.code < 128 && c.code < 128 && c != first && c != upper) continue
            if (text.regionMatches(i, term, 0, term.length, ignoreCase = true)) return true
        }
        return false
    }

    fun parts(rank: Int): List<String> =
        when {
            term.isEmpty() -> emptyList()
            rank == 3 -> fuzzy
            else -> contiguous
        }
}

internal fun TextFieldState.activeWorkflowToken(
    mentions: List<ComposerInlineMention>,
): WorkflowToken? = activeWorkflowToken(text, selection, mentions)

internal fun activeWorkflowToken(
    text: CharSequence,
    selection: TextRange,
    mentions: List<ComposerInlineMention> = emptyList(),
): WorkflowToken? {
    val plain = plainQueryRange(text, selection, mentions) ?: return null
    val cursor = selection.start
    var start = cursor
    while (start > plain.start) {
        val codePoint = Character.codePointBefore(text, start)
        if (!codePoint.isWorkflowCharacter()) break
        start -= Character.charCount(codePoint)
    }
    val slash = start - 1
    if (!plain.hasQueryTrigger(text, slash, '/')) return null
    var end = cursor
    while (end < plain.end) {
        val codePoint = Character.codePointAt(text, end)
        if (!codePoint.isWorkflowCharacter()) break
        end += Character.charCount(codePoint)
    }
    if (end < plain.end && (text[end] == '/' || text[end] == '.')) return null
    return WorkflowToken(TextRange(slash, end), text.subSequence(start, cursor).toString())
}

private fun Int.isWorkflowCharacter(): Boolean =
    this == '-'.code ||
        Character.isLetterOrDigit(this) ||
        when (Character.getType(this)) {
            Character.NON_SPACING_MARK.toInt(),
            Character.COMBINING_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt(),
            Character.LETTER_NUMBER.toInt(),
            Character.OTHER_NUMBER.toInt() -> true
            else -> false
        }

// The display prompt includes quoted passages and labels such as /skill. Keep each
// inline reference as a non-whitespace boundary so adjacent text cannot start a command.
fun sentWorkflowNames(message: SendRequestVariant1UserMessage): Set<String> {
    val single = message.parts.singleOrNull()
    if (single is MessageText) return sentWorkflowNames(single.text)
    val text = buildString {
        for (part in message.parts) {
            when (part) {
                is MessageText -> append(part.text)
                is Feedback -> {
                    append('\n')
                    for (item in part.note) {
                        if (item is NoteText) append(item.text) else append('\uFFFC')
                    }
                    append('\n')
                }
                is ChatReference -> if (part.runId == null) append('\uFFFC')
                is TemplateReference,
                is ProjectReference,
                is ArtifactReference,
                is FileReference,
                is SkillReference,
                is ComputerReference -> append('\uFFFC')
                else -> Unit
            }
        }
    }
    return sentWorkflowNames(text)
}

// Search can match display names and purposes. Sent commands must match workflowNameSchema.
private val workflowNamePattern = Regex("[a-z0-9][a-z0-9-]{0,62}[a-z0-9]")

fun sentWorkflowNames(text: String): Set<String> {
    if ('/' !in text) return emptySet()
    return buildSet {
        var start = 0
        for (end in 0..text.length) {
            if (end < text.length && !text[end].isWhitespace()) continue
            if (end > start + 1 && text[start] == '/') {
                val name = text.substring(start + 1, end)
                if (workflowNamePattern.matches(name)) add(name)
            }
            start = end + 1
        }
    }
}

sealed interface SlashMatch {
    val id: String
    val name: String
    val parts: List<String>
    val rank: Int

    // A lazy row needs highlight offsets only when it is actually composed.
    val ranges: List<IntRange>
        get() {
            if (parts.isEmpty()) return emptyList()
            val lower = name.lowercase()
            if (lower.length != name.length) return emptyList()
            var offset = 0
            return parts.map { part ->
                val start = lower.indexOf(part, offset)
                offset = start + part.length
                start until offset
            }
        }
}

data class WorkflowMatch(
    val workflow: ComposerWorkflowChoice,
    override val parts: List<String>,
    override val rank: Int,
) : SlashMatch {
    override val id
        get() = workflow.id

    override val name
        get() = workflow.name
}

data class SkillMatch(
    val skill: ComposerSkill,
    override val parts: List<String>,
    override val rank: Int,
) : SlashMatch {
    val target
        get() = skill.target

    override val id
        get() = with(target) { "skill:$workspaceId:$scope:${name.length}:$name:$path" }

    override val name
        get() = target.name
}

enum class SlashOrder {
    Ranked,
    WorkflowsFirst,
    SkillsFirst,
}

data class WorkflowCandidates(
    val recent: List<WorkflowMatch> = emptyList(),
    val all: List<SlashMatch> = emptyList(),
    val skills: ComposerSkills? = null,
    val order: SlashOrder = SlashOrder.Ranked,
    val mixedLayout: Boolean = false,
) {
    val rows = if (recent.isEmpty()) all else recent + all
    val skillRefreshFailed = (skills as? ComposerSkills.Loaded)?.refreshFailed == true
}

internal fun WorkflowCandidates.withSkills(
    skills: ComposerSkills?,
    matches: List<SkillMatch>,
    order: SlashOrder,
): WorkflowCandidates {
    // A late first response can fill the tail, but cannot insert a row or heading above a hit.
    if (skills !is ComposerSkills.Loaded) return copy(skills = skills, order = order)
    return when (order) {
        SlashOrder.Ranked -> copy(all = (all + matches).sortedBy { it.rank }, skills = skills)
        SlashOrder.WorkflowsFirst -> copy(all = all + matches, skills = skills, order = order)
        SlashOrder.SkillsFirst ->
            WorkflowCandidates(all = matches + rows, skills = skills, order = order)
    }
}

internal fun ComposerSkills.Loaded.matches(query: SlashQuery): List<SkillMatch> =
    alphabetical
        .mapNotNull { skill ->
            val rank = query.nameRank(skill.target.name)
            if (rank >= 0) SkillMatch(skill, query.parts(rank), rank)
            else if (query.matchesText(skill.description)) SkillMatch(skill, emptyList(), 3)
            else null
        }
        .sortedBy { it.rank }

fun ComposerWorkflowCatalogSnapshot.candidates(query: String): WorkflowCandidates =
    candidates(SlashQuery(query))

internal fun ComposerWorkflowCatalogSnapshot.candidates(query: SlashQuery): WorkflowCandidates {
    if (query.term.isEmpty()) {
        val recentMatches = recentChoices.map { WorkflowMatch(it, emptyList(), 0) }
        val remaining = alphabetical.mapNotNull {
            if (it in recentChoices) null else WorkflowMatch(it, emptyList(), 0)
        }
        return WorkflowCandidates(recentMatches, remaining)
    }
    val matches = searchOrder.mapNotNull { item ->
        val rank = query.nameRank(item.name)
        if (rank >= 0) WorkflowMatch(item, query.parts(rank), rank)
        else if (query.matchesText(item.displayName) || query.matchesText(item.description))
            WorkflowMatch(item, emptyList(), 3)
        else null
    }
    return WorkflowCandidates(all = matches.sortedBy { it.rank })
}
