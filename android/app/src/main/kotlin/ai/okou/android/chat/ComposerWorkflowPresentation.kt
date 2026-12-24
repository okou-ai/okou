package ai.okou.android.chat

import ai.okou.android.visibleSearchRows
import ai.okou.android.workflows.WorkflowDirectoryState

internal data class SlashSuggestions(
    val directory: WorkflowDirectoryState,
    val candidates: WorkflowCandidates,
)

/** Keep only choices actually presented for this editor, project and committed query. */
internal class WorkflowSuggestionPresentation(private val query: String) {
    private var retained: SlashSuggestions? = null

    fun display(
        current: WorkflowDirectoryState,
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
        val shown = previous?.candidates?.skills as? ComposerSkills.Loaded
        val visibleSkills =
            when {
                // A 404 confirms a workflow-only picker for this query.
                previous != null && previous.candidates.skills == null -> null
                skills !is ComposerSkills.Loaded -> skills
                shown != null -> shown.retainAuthorized(skills)
                hasPendingInput -> ComposerSkills.Loading
                else -> skills
            }
        val order = previous?.candidates?.order ?: SlashOrder.Ranked
        val candidates = snapshot.slashCandidates(query, visibleSkills, order)
        // After access loss the surviving rows go first, even if they arrived last.
        val visibleOrder =
            when {
                candidates.rows.isEmpty() -> order
                snapshot == null -> SlashOrder.SkillsFirst
                visibleSkills != null && visibleSkills !is ComposerSkills.Loaded ->
                    SlashOrder.WorkflowsFirst
                else -> order
            }
        return SlashSuggestions(
            current.copy(snapshot = snapshot),
            if (visibleOrder == order) candidates else candidates.copy(order = visibleOrder),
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
