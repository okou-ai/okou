package ai.okou.android.chat

import ai.okou.android.visibleSearchRows

internal data class SlashSuggestions(
    val directory: ComposerWorkflowState,
    val candidates: WorkflowCandidates,
    val workflowMatches: WorkflowCandidates,
    val skillMatches: List<SkillMatch>,
)

/** Keep only choices actually presented for this editor, project and committed query. */
internal class WorkflowSuggestionPresentation(query: String) {
    private val search = SlashQuery(query)
    private var retained: SlashSuggestions? = null

    fun display(
        current: ComposerWorkflowState,
        skills: ComposerSkills?,
        hasPendingInput: Boolean = false,
    ): SlashSuggestions {
        val previous = retained
        val commands =
            previous
                ?.directory
                ?.takeIf { it.accessGeneration == current.accessGeneration }
                ?.snapshot
        val snapshot =
            current.snapshot?.let {
                when {
                    commands != null -> commands.refreshTargets(it)
                    hasPendingInput -> null
                    else -> it
                }
            }
        val prior = previous?.candidates
        val shown = prior?.skills as? ComposerSkills.Loaded
        val visibleSkills =
            when {
                // A 404 confirms a workflow-only picker for this query.
                prior != null && prior.skills == null -> null
                skills !is ComposerSkills.Loaded -> skills
                shown != null -> shown.retainAuthorized(skills)
                hasPendingInput -> ComposerSkills.Loading
                else -> skills
            }
        val order = prior?.order ?: SlashOrder.Ranked
        val workflowMatches =
            when {
                snapshot == null -> WorkflowCandidates()
                previous != null && snapshot === commands -> previous.workflowMatches
                else -> snapshot.candidates(search)
            }
        val skillMatches =
            when {
                visibleSkills !is ComposerSkills.Loaded -> emptyList()
                previous != null && visibleSkills === shown -> previous.skillMatches
                else -> visibleSkills.matches(search)
            }
        val candidates = workflowMatches.withSkills(visibleSkills, skillMatches, order)
        // After access loss the surviving rows go first, even if they arrived last.
        val visibleOrder =
            when {
                candidates.rows.isEmpty() -> order
                snapshot == null -> SlashOrder.SkillsFirst
                visibleSkills != null && visibleSkills !is ComposerSkills.Loaded ->
                    SlashOrder.WorkflowsFirst
                else -> order
            }
        // Retain the viewport and workflow type lines even if a 404 removes the skill source.
        val mixedLayout =
            prior?.takeIf { it.rows.isNotEmpty() }?.mixedLayout ?: (visibleSkills != null)
        return SlashSuggestions(
            current.copy(snapshot = snapshot),
            candidates.copy(order = visibleOrder, mixedLayout = mixedLayout),
            workflowMatches,
            skillMatches,
        )
    }

    // The native consumer calls this after composition with its actual surface visibility.
    fun commit(displayed: SlashSuggestions, visible: Boolean) {
        retained = displayed.takeIf { visible }
    }
}

// Names can be reassigned to another path or scope. Never retarget an existing row.
private fun ComposerSkills.Loaded.retainAuthorized(
    latest: ComposerSkills.Loaded,
): ComposerSkills.Loaded {
    if (this === latest) return this
    return ComposerSkills.Loaded(
        skills.visibleSearchRows(latest.skills) { it.target },
        latest.refreshFailed,
    )
}
