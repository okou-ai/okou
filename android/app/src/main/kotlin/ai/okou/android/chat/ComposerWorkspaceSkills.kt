package ai.okou.android.chat

import ai.okou.android.rememberDestinationResumed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow

// Hints and descriptions belong to the picker only. Drafts keep the selected target.
internal data class ComposerSkill(
    val target: ComposerMentionTarget.WorkspaceSkill,
    val description: String? = null,
    val argumentHint: String? = null,
)

internal sealed interface ComposerSkills {
    data object Checking : ComposerSkills

    data object Loading : ComposerSkills

    data object Failed : ComposerSkills

    data class Loaded(val skills: List<ComposerSkill>, val refreshFailed: Boolean = false) :
        ComposerSkills
}

internal data class SkillProject(val id: String, val connectionId: String?, val path: String?)

internal interface ComposerSkillWorkspaces {
    fun observe(destination: MentionDestination): Flow<SkillProject?>

    fun current(destination: MentionDestination): SkillProject?
}

internal data class SkillSuggestions(val project: SkillProject, val state: ComposerSkills?)

@Composable
internal fun rememberComposerSkills(
    model: ChatComposerModel,
    editor: ComposerTextController,
    entry: ComposerEntry,
    slashStart: Int,
): SkillSuggestions? {
    val catalog = model.skillCatalog ?: return null
    val workspaces = model.skillWorkspaces ?: return null
    if (!rememberDestinationResumed()) return null
    val destination = entry.mentionDestination(editor.target)
    val project =
        key(workspaces, destination) {
            val projectFlow = remember(workspaces, destination) { workspaces.observe(destination) }
            val initialProject =
                remember(workspaces, destination) { workspaces.current(destination) }
            projectFlow.collectAsStateWithLifecycle(initialValue = initialProject).value
        } ?: return null
    // A visit spans all edits of this token. Only the committed query changes the presentation.
    return key(catalog, editor, slashStart, project) {
        val results = remember { catalog.observe(project) }
        val state by results.collectAsStateWithLifecycle(remember { catalog.initial(project) })
        SkillSuggestions(project, state)
    }
}
