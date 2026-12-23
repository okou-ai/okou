package ai.okou.android.chat

import ai.okou.android.RenameDraft
import ai.okou.android.normalizedRenameName
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel

internal sealed interface WorkspaceRenameTarget {
    val id: String

    data class Chat(
        override val id: String,
        val fromConversation: Boolean,
    ) : WorkspaceRenameTarget

    data class Project(override val id: String, val newlyCreated: Boolean = false) :
        WorkspaceRenameTarget
}

internal data class ChatStatusSubmission(
    val eventId: String,
    val emoji: String?,
    val titleAtSelection: String,
)

internal sealed interface WorkspaceEditor {
    val target: WorkspaceRenameTarget
    val restoreFocus: Boolean
}

internal class ChatManagement(
    override val target: WorkspaceRenameTarget.Chat,
    override val restoreFocus: Boolean,
) : WorkspaceEditor {
    var page by mutableStateOf<ChatManagementPage>(ChatManagementPage.Actions)

    val openRenameId: String?
        get() =
            when (page) {
                is ChatManagementPage.Rename,
                is ChatManagementPage.Status -> target.id
                else -> null
            }
}

internal sealed interface ChatManagementPage {
    data object Actions : ChatManagementPage

    data object Move : ChatManagementPage

    data object Delete : ChatManagementPage

    class Rename(val editor: RenameEditor) : ChatManagementPage

    class Status : ChatManagementPage {
        var submitted by mutableStateOf<ChatStatusSubmission?>(null)
    }
}

internal class ProjectRename(
    override val target: WorkspaceRenameTarget.Project,
    initialName: String,
    override val restoreFocus: Boolean,
) : WorkspaceEditor {
    val editor = RenameEditor(initialName)
}

internal class RenameEditor(initialName: String) {
    val field = WorkspaceNameField(initialName)
    private val draft = RenameDraft(initialName, field.input)
    var submitted by mutableStateOf<RenameSubmission?>(null)

    fun form(confirmedName: String, enabled: Boolean) = draft.form(confirmedName, enabled, null)

    fun updateConfirmedName(name: String, readOnly: Boolean) {
        if (draft.receive(name, readOnly)) {
            field.focusedSelection = field.input.selection
        }
    }
}

internal class WorkspaceNameField(
    initialName: String = "",
    initialSelection: TextRange = TextRange(initialName.length),
) {
    val input = TextFieldState(initialText = initialName, initialSelection = initialSelection)
    var focusedSelection: TextRange = input.selection
    var overlongSubmission by mutableStateOf<String?>(null)
        private set

    fun submitProjectName(): String? {
        val name = input.text.toString().trim()
        overlongSubmission = name.takeIf { it.length > ProjectNameLimit }
        return name.takeIf { it.length in 1..ProjectNameLimit }
    }

    fun clearLengthErrorOnEdit() {
        val rejected = overlongSubmission ?: return
        if (normalizedRenameName(input.text) != rejected) overlongSubmission = null
    }
}

internal class ProjectCreationEditor(
    var restoreFocus: Boolean,
    initialName: String = "",
    val fromThreadId: String? = null,
    initialSelection: TextRange = TextRange(initialName.length),
) {
    val field = WorkspaceNameField(initialName, initialSelection)
}

/** Retains workspace name forms and their focus destinations across Activity recreation. */
class WorkspaceNamePresentation : ViewModel() {
    internal var editor by mutableStateOf<WorkspaceEditor?>(null)
        private set

    internal var focusReturn by mutableStateOf<WorkspaceRenameTarget?>(null)
        private set

    private var creationEditor by mutableStateOf<ProjectCreationEditor?>(null)
    private var creationOpen by mutableStateOf(false)
    internal val projectCreation: ProjectCreationEditor?
        get() = creationEditor.takeIf { creationOpen }

    internal var restoreCreationFocus by mutableStateOf(false)
        private set

    internal fun openProjectCreation(restoreFocus: Boolean, fromThreadId: String? = null) {
        focusReturn = null
        restoreCreationFocus = false
        val openEditor =
            creationEditor?.takeIf { it.fromThreadId == fromThreadId }
                ?: ProjectCreationEditor(restoreFocus, fromThreadId = fromThreadId)
        openEditor.restoreFocus = restoreFocus
        creationEditor = openEditor
        creationOpen = true
    }

    internal fun dismissProjectCreation(
        editor: ProjectCreationEditor,
        chats: ChatListModel?,
    ) {
        if (creationEditor !== editor) return
        val active =
            chats?.uiState?.value?.projectList?.creation?.takeIf {
                it.fromThreadId == editor.fromThreadId
            }
        val phase = active?.phase
        if (phase?.inProgress == true || phase == ProjectCreatePhase.Confirmed) return
        creationOpen = false
        if (phase != ProjectCreatePhase.Unconfirmed) {
            creationEditor = null
            if (active != null) chats.dismissProjectCreation()
        }
        restoreCreationFocus = editor.restoreFocus
    }

    internal fun settleProjectCreation(
        chats: ChatListModel,
        creation: ProjectCreation,
        expansion: ProjectExpansionModel?,
    ): Boolean {
        val editor = projectCreation
        val matches =
            editor != null &&
                editor.fromThreadId == creation.fromThreadId &&
                normalizedRenameName(editor.field.input.text) == creation.name
        val projectId =
            creation.id.takeIf { id ->
                matches && chats.uiState.value.projects.any { it.id == id }
            }
        if (!chats.settleProjectCreation(creation, expand = projectId != null, expansion))
            return false
        if (editor == null || matches) {
            finishProjectCreation(projectId.takeIf { creation.fromThreadId == null })
        }
        return projectId != null
    }

    private fun finishProjectCreation(createdId: String?) {
        projectCreation?.let { editor ->
            if (createdId == null) restoreCreationFocus = editor.restoreFocus
            else focusReturn = WorkspaceRenameTarget.Project(createdId, newlyCreated = true)
        }
        creationOpen = false
        creationEditor = null
    }

    internal fun finishCreationFocus() {
        restoreCreationFocus = false
    }

    internal fun manageChat(target: WorkspaceRenameTarget.Chat, restoreFocus: Boolean) {
        focusReturn = null
        editor = ChatManagement(target, restoreFocus)
    }

    internal fun openProject(id: String, restoreFocus: Boolean, list: ChatListUiState) {
        val project = list.projects.firstOrNull { it.id == id } ?: return
        focusReturn = null
        editor = ProjectRename(WorkspaceRenameTarget.Project(id), project.name, restoreFocus)
    }

    internal fun dismiss(
        openEditor: WorkspaceEditor,
        restoreFocus: Boolean = openEditor.restoreFocus,
    ) {
        if (editor !== openEditor) return
        editor = null
        focusReturn = openEditor.target.takeIf { restoreFocus }
    }

    internal fun finishFocus(request: WorkspaceRenameTarget) {
        if (focusReturn === request) focusReturn = null
    }

    override fun onCleared() {
        editor = null
        focusReturn = null
        creationEditor = null
        creationOpen = false
        restoreCreationFocus = false
    }
}
