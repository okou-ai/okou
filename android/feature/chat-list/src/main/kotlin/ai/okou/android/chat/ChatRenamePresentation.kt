package ai.okou.android.chat

import ai.okou.android.RenameDraft
import ai.okou.android.RenameForm
import ai.okou.android.normalizedRenameName
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel

sealed interface WorkspaceRenameTarget {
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

sealed interface WorkspaceEditor {
    val target: WorkspaceRenameTarget
    val restoreFocus: Boolean
}

class ChatManagement(
    override val target: WorkspaceRenameTarget.Chat,
    override val restoreFocus: Boolean,
) : WorkspaceEditor {
    internal var page by mutableStateOf<ChatManagementPage>(ChatManagementPage.Actions)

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

class ProjectRename(
    override val target: WorkspaceRenameTarget.Project,
    initialName: String,
    override val restoreFocus: Boolean,
) : WorkspaceEditor {
    internal val editor = RenameEditor(initialName, String::trimJsWhitespace)
}

internal class RenameEditor(
    initialName: String,
    normalize: (String) -> String = ::normalizedRenameName,
) {
    val field = WorkspaceNameField(initialName, normalize = normalize)
    private val draft = RenameDraft(initialName, field.input, normalize)
    var submitted by mutableStateOf<RenameSubmission?>(null)

    fun form(confirmedName: String, enabled: Boolean) = draft.form(confirmedName, enabled, null)

    fun nameToSave(form: RenameForm): String? = draft.nameToSave(form)

    fun updateConfirmedName(name: String, readOnly: Boolean) {
        if (draft.receive(name, readOnly)) {
            field.focusedSelection = field.input.selection
        }
    }
}

class WorkspaceNameField(
    initialName: String = "",
    initialSelection: TextRange = TextRange(initialName.length),
    internal val normalize: (String) -> String = ::normalizedRenameName,
) {
    val input = TextFieldState(initialText = initialName, initialSelection = initialSelection)
    val normalizedName: String
        get() = normalize(input.text.toString())

    var focusedSelection: TextRange = input.selection
    var overlongSubmission by mutableStateOf<String?>(null)
        private set

    fun submitProjectName(): String? {
        val name = normalizedName
        val withinLimit = name.hasAtMostCodePoints(ProjectNameLimit)
        overlongSubmission = if (withinLimit) null else name
        return name.takeIf { it.isNotEmpty() && withinLimit }
    }

    internal fun clearLengthErrorOnEdit() {
        val rejected = overlongSubmission ?: return
        if (normalizedName != rejected) overlongSubmission = null
    }
}

class ProjectCreationEditor(
    var restoreFocus: Boolean,
    initialName: String = "",
    val fromThreadId: String? = null,
    initialSelection: TextRange = TextRange(initialName.length),
    initialFolder: ProjectFolder? = null,
    initiallyRevoked: Boolean = false,
) {
    val field = WorkspaceNameField(initialName, initialSelection, String::trimJsWhitespace)
    var folder by mutableStateOf(initialFolder)
        private set

    internal var browser by mutableStateOf<ProjectFolderBrowser?>(null)
    var revoked by mutableStateOf(initiallyRevoked)
        internal set

    val needsComputers: Boolean
        get() = browser != null || folder != null

    internal fun submit(
        name: String,
        selection: ProjectFolder?,
        computers: ProjectComputers?,
        onComputerAccessLost: (String) -> Unit,
        create: (String, ProjectFolder?) -> Unit,
    ) {
        val current = folder
        if (
            browser != null ||
                revoked ||
                field.normalizedName != name ||
                !current.matchesBinding(selection?.connectionId, selection?.path)
        )
            return
        if (current != null) {
            if (computers == null) return
            if (computers.removed(current.connectionId)) {
                revoked = true
                // The panel can close before the directory change reaches composition.
                onComputerAccessLost(current.connectionId)
                return
            }
        }
        if (field.submitProjectName() != null) create(name, current)
    }

    internal fun selectFolder(choice: ProjectFolder?) {
        folder = choice
        revoked = false
        browser = null
        if (choice != null && field.normalizedName.isEmpty()) {
            val component = choice.path.projectFolderName() ?: return
            val name =
                if (component.hasAtMostCodePoints(ProjectNameLimit)) component
                else component.take(component.offsetByCodePoints(0, ProjectNameLimit))
            field.input.setTextAndPlaceCursorAtEnd(name)
            field.focusedSelection = field.input.selection
        }
    }
}

/** Retains workspace name forms and their focus destinations across Activity recreation. */
class WorkspaceNamePresentation : ViewModel() {
    var editor by mutableStateOf<WorkspaceEditor?>(null)
        private set

    var focusReturn by mutableStateOf<WorkspaceRenameTarget?>(null)
        private set

    private var creationEditor by mutableStateOf<ProjectCreationEditor?>(null)
    private var creationOpen by mutableStateOf(false)
    val projectCreation: ProjectCreationEditor?
        get() = creationEditor.takeIf { creationOpen }

    var restoreCreationFocus by mutableStateOf(false)
        private set

    fun openProjectCreation(restoreFocus: Boolean, fromThreadId: String? = null) {
        focusReturn = null
        restoreCreationFocus = false
        val openEditor =
            creationEditor?.takeIf { it.fromThreadId == fromThreadId }
                ?: ProjectCreationEditor(restoreFocus, fromThreadId = fromThreadId)
        openEditor.restoreFocus = restoreFocus
        creationEditor = openEditor
        creationOpen = true
    }

    fun dismissProjectCreation(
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
                creation.matches(editor.field.normalizedName, editor.fromThreadId, editor.folder)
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

    fun finishCreationFocus() {
        restoreCreationFocus = false
    }

    fun manageChat(target: WorkspaceRenameTarget.Chat, restoreFocus: Boolean) {
        focusReturn = null
        editor = ChatManagement(target, restoreFocus)
    }

    fun openProject(id: String, restoreFocus: Boolean, list: ChatListUiState) {
        val project = list.projects.firstOrNull { it.id == id } ?: return
        focusReturn = null
        editor = ProjectRename(WorkspaceRenameTarget.Project(id), project.name, restoreFocus)
    }

    internal fun submitRename(source: RenameEditor, form: RenameForm, chats: ChatListModel) {
        val name = source.nameToSave(form) ?: return
        val submission =
            when (val active = editor) {
                is ChatManagement -> {
                    val page = active.page as? ChatManagementPage.Rename ?: return
                    if (page.editor !== source) return
                    chats.renameThread(active.target.id, name, active.target.fromConversation)
                }
                is ProjectRename -> {
                    if (active.editor !== source || source.field.submitProjectName() == null) return
                    chats.renameProject(active.target.id, name)
                }
                null -> return
            }
        if (submission != null) source.submitted = submission
    }

    fun dismiss(
        openEditor: WorkspaceEditor,
        restoreFocus: Boolean = openEditor.restoreFocus,
    ) {
        if (editor !== openEditor) return
        editor = null
        focusReturn = openEditor.target.takeIf { restoreFocus }
    }

    fun finishFocus(request: WorkspaceRenameTarget) {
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
