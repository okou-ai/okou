package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.RenameFieldError
import ai.okou.android.RenameTextField
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R
import ai.okou.android.normalizedRenameName
import ai.okou.android.restoreFocusIfKeyboard
import androidx.annotation.StringRes
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource

const val ComposerProjectNameInputLimit = 256

private val ComposerProjectNameInput =
    InputTransformation.maxLengthReject(ComposerProjectNameInputLimit)

internal enum class RenameStatus {
    Editing,
    Saving,
    Rejected,
}

/** A name being edited: whether it can be saved, what to say about it, and its field. */
private class RenameForm(
    val canSave: Boolean,
    val submit: () -> Unit,
    val body: @Composable () -> Unit,
)

/** Null once the server has the name that is still in the field. */
@Composable
private fun renameForm(
    editor: RenameEditor,
    confirmedName: String,
    confirmedEventId: String?,
    @StringRes labelRes: Int,
    enabled: Boolean,
    status: RenameStatus,
    saved: () -> Unit,
    save: (String) -> RenameSubmission?,
    projectName: Boolean,
): RenameForm? {
    val input = editor.field.input
    val submitted = editor.submitted
    val saving = status == RenameStatus.Saving
    val form = editor.form(confirmedName, enabled && !saving)
    val acknowledgement = submitted?.takeIf { it.eventId == confirmedEventId }
    LaunchedEffect(editor, confirmedName, saving, acknowledgement) {
        if (acknowledgement == null) {
            editor.updateConfirmedName(confirmedName, saving)
        } else if (editor.submitted == acknowledgement) {
            if (normalizedRenameName(input.text) == acknowledgement.name) {
                saved()
            } else {
                // The newer edit can match the baseline that preceded this save.
                editor.updateConfirmedName(confirmedName, readOnly = true)
                editor.submitted = null
            }
        }
    }
    if (acknowledgement != null && normalizedRenameName(input.text) == acknowledgement.name)
        return null

    val validation = form.error ?: if (projectName) projectNameError(editor.field) else null
    val notice =
        if (
            status == RenameStatus.Rejected &&
                submitted != null &&
                submitted.name != normalizedRenameName(confirmedName)
        )
            UiR.string.chat_rename_save_failed
        else null
    val label = stringResource(labelRes)
    val submit: () -> Unit = {
        if (form.canSave) {
            val submittedName = if (projectName) editor.field.submitProjectName() else form.name
            submittedName?.let(save)?.let { editor.submitted = it }
        }
    }
    return RenameForm(form.canSave, submit) {
        WorkspaceNameFormBody(
            field = editor.field,
            label = label,
            // Keeping the field editable retains its IME session during the write.
            readOnly = false,
            validation = validation,
            projectName = projectName,
            notice = notice,
            noticeIsError = notice == UiR.string.chat_rename_save_failed,
            submit = submit,
            saveFailure = stringResource(UiR.string.chat_rename_save_failed),
        )
    }
}

/** A chat's name, as a page of the shared editor panel. */
@Composable
internal fun renamePage(
    editor: RenameEditor,
    confirmedName: String,
    confirmedEventId: String?,
    @StringRes titleRes: Int,
    @StringRes labelRes: Int,
    enabled: Boolean,
    status: RenameStatus,
    dismiss: () -> Unit,
    saved: () -> Unit,
    save: (String) -> RenameSubmission?,
): EditorPage? {
    val form =
        renameForm(
            editor,
            confirmedName,
            confirmedEventId,
            labelRes,
            enabled,
            status,
            saved,
            save,
            projectName = false,
        ) ?: return null
    val saving = status == RenameStatus.Saving
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    return EditorPage(
        title = titleRes,
        dismissible = !saving,
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.settings_cancel),
                confirmLabel = if (saving) savingLabel else saveLabel,
                cancel = dismiss,
                confirm = form.submit,
                confirmEnabled = form.canSave,
                cancelEnabled = !saving,
                confirmLayoutLabels = listOf(saveLabel, savingLabel),
                confirmPending = saving,
            )
        },
        content = form.body,
    )
}

/** iOS `OkouNameDialog` for a project's name: the shared dialog over one field. */
@Composable
internal fun RenameProjectDialog(
    editor: RenameEditor,
    confirmedName: String,
    confirmedEventId: String?,
    enabled: Boolean,
    status: RenameStatus,
    dismiss: () -> Unit,
    saved: () -> Unit,
    save: (String) -> RenameSubmission?,
) {
    val form =
        renameForm(
            editor,
            confirmedName,
            confirmedEventId,
            R.string.chat_project_name,
            enabled,
            status,
            saved,
            save,
            projectName = true,
        ) ?: return
    val saving = status == RenameStatus.Saving
    OkouConfirmationDialog(
        title = stringResource(R.string.chat_rename_project),
        confirm = stringResource(UiR.string.instructions_save),
        onDismiss = dismiss,
        onConfirm = form.submit,
        confirmEnabled = form.canSave,
        dismissEnabled = !saving,
        pendingConfirmLabel = stringResource(UiR.string.settings_saving),
        confirmPending = saving,
    ) {
        form.body()
    }
}

/** Names a new project for the first-send destination without creating it immediately. */
@Composable
fun CreateProjectNameDialog(
    editor: ProjectCreationEditor,
    create: (String) -> Unit,
    dismiss: () -> Unit,
) {
    CreateProjectDialog(
        editor = editor,
        phase = null,
        create = create,
        dismiss = dismiss,
        useNameOnly = true,
    )
}

/** iOS names a new project in the same dialog. */
@Composable
internal fun CreateProjectDialog(
    editor: ProjectCreationEditor,
    phase: ProjectCreatePhase?,
    canSubmit: Boolean = true,
    create: (String) -> Unit,
    dismiss: () -> Unit,
    useNameOnly: Boolean = false,
) {
    val busy = phase?.inProgress == true || phase == ProjectCreatePhase.Confirmed
    val field = editor.field
    val confirmEnabled = canSubmit && !busy && field.input.text.isNotBlank()
    val failed = phase == ProjectCreatePhase.Rejected || phase == ProjectCreatePhase.Unconfirmed
    val notice =
        when {
            failed -> R.string.chat_project_create_failed
            phase == ProjectCreatePhase.Checking -> R.string.chat_project_create_checking_status
            else -> null
        }
    val idleLabel =
        stringResource(
            when {
                useNameOnly -> R.string.composer_use_project_name
                editor.fromThreadId != null -> R.string.chat_project_create_and_move
                else -> UiR.string.okou_action_create
            },
        )
    val creatingLabel = stringResource(UiR.string.okou_action_creating)
    val checkingLabel = stringResource(UiR.string.chat_project_checking)
    val submit: () -> Unit = {
        if (confirmEnabled) field.submitProjectName()?.let(create)
    }
    OkouConfirmationDialog(
        title = stringResource(R.string.chat_project_create),
        confirm = idleLabel,
        onDismiss = dismiss,
        onConfirm = submit,
        confirmEnabled = confirmEnabled,
        dismissEnabled = !busy,
        pendingConfirmLabel =
            if (phase == ProjectCreatePhase.Checking) checkingLabel else creatingLabel,
        confirmPending = busy,
    ) {
        WorkspaceNameFormBody(
            field,
            stringResource(R.string.chat_project_name),
            readOnly = busy,
            validation = projectNameError(field),
            projectName = true,
            notice = notice,
            noticeIsError = failed,
            submit = submit,
            inputTransformation = ComposerProjectNameInput.takeIf { useNameOnly },
        )
    }
}

private fun projectNameError(field: WorkspaceNameField): RenameFieldError? =
    if (
        field.overlongSubmission != null &&
            field.overlongSubmission == normalizedRenameName(field.input.text)
    )
        RenameFieldError.TooLong
    else null

@Composable
private fun WorkspaceNameFormBody(
    field: WorkspaceNameField,
    label: String,
    readOnly: Boolean,
    validation: RenameFieldError?,
    projectName: Boolean,
    @StringRes notice: Int?,
    noticeIsError: Boolean,
    submit: () -> Unit,
    saveFailure: String? = null,
    inputTransformation: InputTransformation? = null,
) {
    val requiredMessage = stringResource(UiR.string.okou_name_required)
    val lengthMessage =
        if (projectName) stringResource(R.string.chat_project_name_too_long, ProjectNameLimit)
        else null
    val validationMessage =
        when (validation) {
            RenameFieldError.Required -> requiredMessage
            RenameFieldError.TooLong -> lengthMessage
            null -> null
        }
    RenameTextField(
        field.input,
        label,
        retainedSelection = { field.focusedSelection },
        retainSelection = { field.focusedSelection = it },
        readOnly = readOnly,
        modifier = Modifier.testTag("name_dialog_field"),
        // The dialog's title says what is named; the field only prompts for it, as on iOS.
        placeholder = label,
        message = validationMessage ?: notice?.let { stringResource(it) },
        hasError = validationMessage != null || noticeIsError,
        supportReferences = listOfNotNull(requiredMessage, lengthMessage, saveFailure),
        submit = submit,
        inputTransformation = inputTransformation,
    )
    if (field.overlongSubmission != null) {
        LaunchedEffect(field) {
            snapshotFlow { field.input.text }.collect { field.clearLengthErrorOnEdit() }
        }
    }
}

@Composable
fun RestoreRenameOriginFocus(
    request: WorkspaceRenameTarget,
    focus: FocusRequester,
    onFinished: (WorkspaceRenameTarget) -> Unit,
) {
    val inputMode = LocalInputModeManager.current
    LaunchedWhenInteractive(request) {
        focus.restoreFocusIfKeyboard(inputMode)
        onFinished(request)
    }
}
