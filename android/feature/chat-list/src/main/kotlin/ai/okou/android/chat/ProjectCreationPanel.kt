package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouFormLayout
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.feature.chatlist.R
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive

const val ComposerProjectNameInputLimit = 256

private val ComposerProjectNameInput =
    InputTransformation.maxLengthReject(ComposerProjectNameInputLimit)

/** Confirm the draft target. The first send owns the actual project creation. */
@Composable
fun ProjectDestinationDialog(
    editor: ProjectCreationEditor,
    computers: ProjectComputers?,
    selectedName: String?,
    selectedFolder: ProjectFolder?,
    isActive: () -> Boolean,
    onFolderAccessLost: (ProjectFolder) -> Unit,
    select: (String, ProjectFolder?) -> Unit,
    dismiss: () -> Unit,
) {
    // The saved computer can disappear while the member is editing a different folder.
    if (
        selectedFolder != null &&
            computers != null &&
            computers.removed(selectedFolder.connectionId)
    ) {
        LaunchedEffect(selectedFolder) { onFolderAccessLost(selectedFolder) }
    }
    CreateProjectDialog(
        editor,
        phase = null,
        isActive = isActive,
        computers = computers,
        draftOnly = true,
        onComputerAccessLost = { id ->
            if (selectedFolder?.connectionId == id) onFolderAccessLost(selectedFolder)
        },
        changed =
            !editor.folder.matchesBinding(selectedFolder?.connectionId, selectedFolder?.path) ||
                editor.field.input.text.toString() != selectedName.orEmpty(),
        create = select,
        dismiss = dismiss,
    )
}

@Composable
internal fun CreateProjectDialog(
    editor: ProjectCreationEditor,
    phase: ProjectCreatePhase?,
    canSubmit: Boolean = true,
    isActive: () -> Boolean = { true },
    computers: ProjectComputers? = null,
    sourceTitle: String? = null,
    draftOnly: Boolean = false,
    onComputerAccessLost: (String) -> Unit = {},
    changed: Boolean = editor.folder != null || editor.field.normalizedName.isNotEmpty(),
    create: (String, ProjectFolder?) -> Unit,
    dismiss: () -> Unit,
) {
    val browser = editor.browser
    val page = browser?.page
    val folder = editor.folder
    // A restored editor can appear before the workspace has a computer directory.
    val missing = folder != null && computers != null && computers.removed(folder.connectionId)
    if (missing) LaunchedEffect(editor, folder) { editor.revoked = true }
    val denied = missing || editor.revoked
    val busy = phase?.inProgress == true || phase == ProjectCreatePhase.Confirmed
    var discarding by remember(editor) { mutableStateOf(false) }
    val dirty = phase != ProjectCreatePhase.Unconfirmed && changed
    fun allowDismiss(): Boolean {
        if (busy) return false
        if (dirty) discarding = true
        return !dirty
    }
    fun close() {
        if (allowDismiss()) dismiss()
    }
    fun back() {
        when {
            page?.input != null -> page.cancelEdit()
            page != null -> browser.page = null
            else -> editor.browser = null
        }
    }
    val panel =
        when {
            browser == null ->
                projectForm(
                    editor,
                    phase,
                    busy,
                    canSubmit && !denied && (folder == null || computers != null),
                    denied,
                    computers,
                    sourceTitle,
                    draftOnly,
                    confirm = { name, selection ->
                        if (!discarding && isActive()) {
                            editor.submit(name, selection, computers, onComputerAccessLost, create)
                        }
                    },
                    dismiss = ::close,
                )
            page == null -> computerPage(browser, computers)
            else -> directoryPage(editor, page, computers, onComputerAccessLost, ::back)
        }
    EditorPanel(
        panel,
        ::close,
        back = if (browser != null) ::back else null,
        confirmDismiss = if (dirty) ::allowDismiss else null,
    )
    if (discarding) {
        OkouConfirmationDialog(
            title = stringResource(UiR.string.workflow_discard_title),
            confirm = stringResource(UiR.string.workflow_discard),
            onDismiss = { discarding = false },
            onConfirm = {
                discarding = false
                dismiss()
            },
            destructive = true,
        ) {
            SettingsSheetDescription(stringResource(R.string.project_folder_discard))
        }
    }
}

@Composable
private fun projectForm(
    editor: ProjectCreationEditor,
    phase: ProjectCreatePhase?,
    busy: Boolean,
    canSubmit: Boolean,
    denied: Boolean,
    computers: ProjectComputers?,
    sourceTitle: String?,
    draftOnly: Boolean,
    confirm: (String, ProjectFolder?) -> Unit,
    dismiss: () -> Unit,
): EditorPage {
    val field = editor.field
    val name = field.normalizedName
    val selection = editor.folder
    val confirmEnabled = canSubmit && !busy && name.isNotEmpty()
    val idle =
        stringResource(
            when {
                draftOnly && selection != null -> R.string.composer_use_project
                draftOnly -> R.string.composer_use_project_name
                editor.fromThreadId != null -> R.string.chat_project_create_and_move
                else -> UiR.string.okou_action_create
            },
        )
    val creating = stringResource(UiR.string.okou_action_creating)
    val checking = stringResource(UiR.string.chat_project_checking)
    val scope = rememberCoroutineScope()
    // A click or IME action can arrive after an edit, before the controls are redrawn.
    val submit: () -> Unit = {
        if (confirmEnabled && scope.isActive) confirm(name, selection)
    }
    val selected = computers?.devices?.firstOrNull { it.connectionId == selection?.connectionId }
    val keyboard = LocalSoftwareKeyboardController.current
    return EditorPage(
        title = R.string.chat_project_create,
        depth = 0,
        dismissible = !busy,
        hasFormStatus = true,
        actions = {
            OkouFormFooter(
                statusLabels =
                    listOf(
                        R.string.chat_project_create_failed,
                        R.string.chat_project_create_checking_status,
                    ),
                status = {
                    val status =
                        when (phase) {
                            ProjectCreatePhase.Rejected,
                            ProjectCreatePhase.Unconfirmed -> R.string.chat_project_create_failed
                            ProjectCreatePhase.Checking ->
                                R.string.chat_project_create_checking_status
                            else -> null
                        }
                    if (status != null) {
                        Text(
                            stringResource(status),
                            Modifier.padding(top = 8.dp).semantics {
                                liveRegion = LiveRegionMode.Polite
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color =
                                if (phase == ProjectCreatePhase.Rejected)
                                    MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel =
                        when {
                            phase == ProjectCreatePhase.Checking -> checking
                            busy -> creating
                            else -> idle
                        },
                    cancel = dismiss,
                    confirm = submit,
                    confirmEnabled = confirmEnabled,
                    cancelEnabled = !busy,
                    confirmLayoutLabels =
                        if (draftOnly)
                            listOf(
                                stringResource(R.string.composer_use_project_name),
                                stringResource(R.string.composer_use_project),
                            )
                        else listOf(idle, creating, checking),
                    confirmPending = busy,
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouFormLayout.GroupGap)) {
            if (!sourceTitle.isNullOrBlank()) SettingsSheetDescription(sourceTitle)
            WorkspaceNameFormBody(
                field,
                stringResource(R.string.chat_project_name),
                readOnly = busy,
                validation = projectNameError(field),
                projectName = true,
                notice = null,
                noticeIsError = false,
                submit = submit,
                inputTransformation = if (draftOnly) ComposerProjectNameInput else null,
                showLabel = true,
                // Keep the selection and permanent-binding note visible after returning.
                focusOnOpen = selection == null,
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OkouGroupedItem(0, 1) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SettingsRow(
                            title =
                                selected?.name
                                    ?: selection?.computerName
                                    ?: stringResource(R.string.project_folder),
                            value =
                                if (selection == null)
                                    stringResource(R.string.project_folder_optional)
                                else null,
                            supportingText = selection?.displayPath.takeUnless { denied },
                            leading = {
                                if (selected == null) SettingsIcon(UiR.drawable.okou_ic_computer)
                                else ProjectComputerPicture(selected)
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !busy,
                            onClick = {
                                keyboard?.hide()
                                editor.browser =
                                    ProjectFolderBrowser(selection.takeUnless { denied })
                            },
                        )
                        if (selection != null) {
                            IconButton(onClick = { editor.selectFolder(null) }, enabled = !busy) {
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_circle_x),
                                    stringResource(R.string.project_folder_clear),
                                )
                            }
                        }
                    }
                }
                if (denied) FolderProblem(R.string.project_folder_access)
                else if (selection != null)
                    SettingsSheetDescription(stringResource(R.string.project_folder_permanent))
                if (draftOnly)
                    SettingsSheetDescription(stringResource(R.string.composer_create_on_first_send))
            }
        }
    }
}

@Composable
internal fun ProjectComputerPicture(computer: ProjectComputer) {
    Image(
        painterResource(computer.image),
        contentDescription = null,
        modifier = Modifier.width(40.dp),
    )
}
