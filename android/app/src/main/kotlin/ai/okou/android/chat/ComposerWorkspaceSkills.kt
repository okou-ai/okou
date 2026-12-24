package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.rememberDestinationResumed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

// Hints and descriptions belong to the picker only. Drafts keep the selected target.
internal data class ComposerSkill(
    val target: ComposerMentionTarget.WorkspaceSkill,
    val description: String? = null,
    val argumentHint: String? = null,
)

internal sealed interface ComposerSkills {
    data object Loading : ComposerSkills

    data object Failed : ComposerSkills

    data class Loaded(val skills: List<ComposerSkill>) : ComposerSkills
}

// The Desktop workspace is the connected Project, independent of organization identity.
internal fun ChatListUiState.skillWorkspace(target: ComposerTarget, entry: ComposerEntry): String? {
    if (entry.destinationUnavailable) return null
    val threadId = entry.createdThreadId ?: target.threadId
    val projectId =
        when {
            threadId != null -> {
                if (threadId in inFlightProjectMoves) return null
                confirmedThreads.firstOrNull { it.id == threadId }?.projectId
            }
            entry.sendDestination != null -> entry.sendDestination.projectId
            else -> target.projectId
        } ?: return null
    val project = projects.firstOrNull { it.id == projectId } ?: return null
    return projectId.takeIf {
        project.connectionId != null &&
            project.path != null &&
            project.archived != true &&
            !projectList.isDeleting(it)
    }
}

@Composable
internal fun rememberComposerSkills(
    model: ChatComposerModel,
    editor: ComposerTextController,
    entry: ComposerEntry,
    slashStart: Int,
): ComposerSkills? {
    val context = model.skillContext ?: return null
    if (!rememberDestinationResumed()) return null
    val chats by context.collectAsStateWithLifecycle()
    val target = editor.target
    val id = chats.skillWorkspace(target, entry) ?: return null
    // The response contains the entire index. Query changes only re-filter it locally.
    var skills by
        remember(model, editor, slashStart, id) {
            mutableStateOf<ComposerSkills>(ComposerSkills.Loading)
        }
    LaunchedWhileInteractive(model, editor, slashStart, id) {
        if (model.currentSkillWorkspace(target) == id) {
            val result = model.readSkills(id)
            if (model.currentSkillWorkspace(target) == id) skills = result
        }
    }
    return skills
}
