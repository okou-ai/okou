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

internal data class ComposerWorkflowChoice(
    val id: String,
    val name: String,
    val displayName: String? = null,
    val description: String? = null,
)

internal data class ComposerWorkflowCatalogSnapshot(
    val workflows: List<ComposerWorkflowChoice>,
    val recent: List<String> = emptyList(),
) {
    private val byName by lazy { workflows.associateBy { it.name } }
    private val byId by lazy { workflows.associateBy { it.id } }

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

internal data class ComposerWorkflowState(
    val snapshot: ComposerWorkflowCatalogSnapshot? = null,
    val failed: Boolean = false,
    // A stopped collector can miss the denial and see only a subsequent successful read.
    val accessGeneration: Long = 0,
)

internal interface ComposerWorkflowCatalog {
    val updates: Flow<ComposerWorkflowState>

    fun current(): ComposerWorkflowState

    suspend fun showSuggestions(threadId: String?)
}

internal data class WorkflowToken(val range: TextRange, val query: String)

private val fuzzyPartPattern = Regex("[0-9]+|[^0-9]")

internal class SlashQuery(query: String) {
    val term: String = query.trim().removePrefix("/").lowercase()
    private var cachedFuzzyParts: List<String>? = null

    fun fuzzyParts(): List<String> =
        cachedFuzzyParts
            ?: fuzzyPartPattern
                .findAll(term)
                .map { it.value }
                .toList()
                .also { cachedFuzzyParts = it }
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
internal fun sentWorkflowNames(message: SendRequestVariant1UserMessage): Set<String> {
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

internal fun sentWorkflowNames(text: String): Set<String> {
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

internal sealed interface SlashMatch {
    val id: String
    val name: String
    val ranges: List<IntRange>
    val rank: Int
}

internal data class WorkflowMatch(
    val workflow: ComposerWorkflowChoice,
    override val ranges: List<IntRange>,
    override val rank: Int,
) : SlashMatch {
    override val id
        get() = workflow.id

    override val name
        get() = workflow.name
}

internal data class SkillMatch(
    val skill: ComposerSkill,
    override val ranges: List<IntRange>,
    override val rank: Int,
) : SlashMatch {
    val target
        get() = skill.target

    override val id = with(target) { "skill:$workspaceId:$scope:${name.length}:$name:$path" }
    override val name
        get() = target.name
}

internal enum class SlashOrder {
    Ranked,
    WorkflowsFirst,
    SkillsFirst,
}

internal data class WorkflowCandidates(
    val recent: List<WorkflowMatch> = emptyList(),
    val all: List<SlashMatch> = emptyList(),
    val skills: ComposerSkills? = null,
    val order: SlashOrder = SlashOrder.Ranked,
    val mixedLayout: Boolean = false,
) {
    val rows = recent + all
    val skillRefreshFailed = (skills as? ComposerSkills.Loaded)?.refreshFailed == true
}

internal fun ComposerWorkflowCatalogSnapshot?.slashCandidates(
    query: String,
    skills: ComposerSkills?,
    order: SlashOrder = SlashOrder.Ranked,
): WorkflowCandidates = slashCandidates(SlashQuery(query), skills, order)

internal fun ComposerWorkflowCatalogSnapshot?.slashCandidates(
    query: SlashQuery,
    skills: ComposerSkills?,
    order: SlashOrder = SlashOrder.Ranked,
): WorkflowCandidates {
    val commands = this?.candidates(query) ?: WorkflowCandidates()
    if (skills !is ComposerSkills.Loaded) return commands.copy(skills = skills, order = order)
    val term = query.term
    val matches =
        skills.skills
            .mapNotNull { skill ->
                val hit = slashHit(skill.target.name, query)
                if (hit != null) SkillMatch(skill, hit.ranges, hit.rank)
                else if (skill.description?.contains(term, ignoreCase = true) == true)
                    SkillMatch(skill, emptyList(), 3)
                else null
            }
            .sortedWith(compareBy({ it.rank }, { it.name }))
    // A late first response can fill the tail, but cannot insert a row or heading above a hit.
    return when (order) {
        SlashOrder.Ranked ->
            commands.copy(all = (commands.all + matches).sortedBy { it.rank }, skills = skills)
        SlashOrder.WorkflowsFirst ->
            commands.copy(all = commands.all + matches, skills = skills, order = order)
        SlashOrder.SkillsFirst ->
            WorkflowCandidates(all = matches + commands.rows, skills = skills, order = order)
    }
}

internal fun ComposerWorkflowCatalogSnapshot.candidates(query: String): WorkflowCandidates =
    candidates(SlashQuery(query))

private fun ComposerWorkflowCatalogSnapshot.candidates(query: SlashQuery): WorkflowCandidates {
    val term = query.term
    val nameOrder = compareBy<WorkflowMatch> { it.workflow.name }.thenBy { it.workflow.id }
    if (term.isEmpty()) {
        val sorted = workflows.map { WorkflowMatch(it, emptyList(), 0) }.sortedWith(nameOrder)
        val byId = sorted.associateBy { it.workflow.id }
        val recentMatches = recent.distinct().mapNotNull(byId::get).take(3)
        return WorkflowCandidates(recentMatches, sorted - recentMatches.toSet())
    }
    val order = recent.withIndex().associate { it.value to it.index }
    val matches = workflows.mapNotNull { item ->
        val hit = slashHit(item.name, query)
        if (hit != null) WorkflowMatch(item, hit.ranges, hit.rank)
        else if (
            item.displayName?.contains(term, ignoreCase = true) == true ||
                item.description?.contains(term, ignoreCase = true) == true
        )
            WorkflowMatch(item, emptyList(), 3)
        else null
    }
    return WorkflowCandidates(
        all =
            matches.sortedWith(
                compareBy<WorkflowMatch> { it.rank }
                    .thenBy { order[it.workflow.id] ?: Int.MAX_VALUE }
                    .then(nameOrder),
            ),
    )
}

private data class SlashHit(val ranges: List<IntRange>, val rank: Int)

private fun slashHit(label: String, query: SlashQuery): SlashHit? {
    val term = query.term
    if (term.isEmpty()) return SlashHit(emptyList(), 0)
    val name = label.lowercase()
    val hit = name.indexOf(term)
    if (hit >= 0) {
        val rank =
            when {
                name == term -> 0
                hit == 0 -> 1
                else -> 2
            }
        val ranges =
            if (name.length == label.length) listOf(hit until hit + term.length) else emptyList()
        return SlashHit(ranges, rank)
    }
    if (term.length < 3) return null
    val ranges =
        fuzzyWorkflowRanges(name, query.fuzzyParts(), collectRanges = name.length == label.length)
            ?: return null
    return SlashHit(ranges, 3)
}

private fun fuzzyWorkflowRanges(
    name: String,
    parts: List<String>,
    collectRanges: Boolean,
): List<IntRange>? {
    var offset = 0
    for (index in parts.indices) {
        val part = parts[index]
        val start = name.indexOf(part, offset)
        if (start < 0) return null
        offset = start + part.length
    }
    if (!collectRanges) return emptyList()
    offset = 0
    return List(parts.size) { index ->
        val part = parts[index]
        val start = name.indexOf(part, offset)
        offset = start + part.length
        start until offset
    }
}
