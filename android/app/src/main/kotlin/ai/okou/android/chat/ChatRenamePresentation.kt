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
        val editStatus: Boolean = false,
    ) : WorkspaceRenameTarget

    data class Project(override val id: String, val newlyCreated: Boolean = false) :
        WorkspaceRenameTarget
}

internal data class ChatStatusSubmission(
    val eventId: String,
    val emoji: String?,
    val titleAtSelection: String,
)

internal class ChatRenameEditor(
    val target: WorkspaceRenameTarget,
    initialName: String,
    val restoreFocus: Boolean,
) {
    val field = WorkspaceNameField(initialName)
    private val draft = RenameDraft(initialName, field.input)
    var submitted by mutableStateOf<RenameSubmission?>(null)
    var submittedStatus by mutableStateOf<ChatStatusSubmission?>(null)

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
    internal var editor by mutableStateOf<ChatRenameEditor?>(null)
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

    internal fun openChat(
        target: WorkspaceRenameTarget.Chat,
        restoreFocus: Boolean,
        list: ChatListUiState,
    ) {
        val id = target.id
        val thread =
            list.confirmedThreads.firstOrNull { it.id == id && it.hidden != true } ?: return
        val title = (list.threads.firstOrNull { it.id == id } ?: thread).title.orEmpty()
        open(target, title, restoreFocus)
    }

    internal fun openProject(id: String, restoreFocus: Boolean, list: ChatListUiState) {
        val project = list.projects.firstOrNull { it.id == id } ?: return
        open(WorkspaceRenameTarget.Project(id), project.name, restoreFocus)
    }

    private fun open(
        target: WorkspaceRenameTarget,
        name: String,
        restoreFocus: Boolean,
    ) {
        focusReturn = null
        editor = ChatRenameEditor(target, name, restoreFocus)
    }

    internal fun dismiss(openEditor: ChatRenameEditor) {
        if (editor !== openEditor) return
        editor = null
        focusReturn = openEditor.target.takeIf { openEditor.restoreFocus }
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
