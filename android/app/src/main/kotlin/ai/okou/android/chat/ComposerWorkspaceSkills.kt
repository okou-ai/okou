package ai.okou.android.chat

import ai.okou.android.rememberDestinationResumed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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

internal fun ConfirmedProject.skillProject() = SkillProject(id, connectionId, path)

internal data class SkillSuggestions(val project: SkillProject, val state: ComposerSkills?)

// A cached Project may lack folder metadata. The skills endpoint determines availability.
internal fun ChatListUiState.skillWorkspace(
    target: ComposerTarget,
    entry: ComposerEntry,
): ConfirmedProject? {
    val destination = entry.mentionDestination(target)
    if (destination.unavailable) return null
    val threadId = destination.threadId
    val projectId =
        if (threadId == null) destination.destination.projectId
        else {
            if (threadId in inFlightProjectMoves) return null
            confirmedThreads.firstOrNull { it.id == threadId }?.projectId
        }
    if (projectId == null || projectList.isDeleting(projectId)) return null
    // Archiving removes a new chat destination, but keeps existing conversations accessible.
    return projects.firstOrNull { it.id == projectId && (threadId != null || it.archived != true) }
}

@Composable
internal fun rememberComposerSkills(
    model: ChatComposerModel,
    editor: ComposerTextController,
    entry: ComposerEntry,
    slashStart: Int,
): SkillSuggestions? {
    val catalog = model.skillCatalog ?: return null
    val context = model.skillContext ?: return null
    if (!rememberDestinationResumed()) return null
    val chats by context.collectAsStateWithLifecycle()
    val target = editor.target
    val project = chats.skillWorkspace(target, entry)?.skillProject() ?: return null
    // A visit spans all edits of this token. Only the committed query changes the presentation.
    return key(catalog, editor, slashStart, project) {
        val results = remember { catalog.observe(project) }
        val state by results.collectAsStateWithLifecycle(remember { catalog.initial(project) })
        SkillSuggestions(project, state)
    }
}
