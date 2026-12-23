package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.RenameFieldError
import ai.okou.android.RenameTextField
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.normalizedRenameName
import androidx.annotation.StringRes
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource

internal const val ComposerProjectNameInputLimit = 256

private val ComposerProjectNameInput =
    InputTransformation.maxLengthReject(ComposerProjectNameInputLimit)

internal enum class RenameStatus {
    Editing,
    Saving,
    Rejected,
}

/** iOS `OkouNameDialog` for a chat's or a project's name: the shared dialog over one field. */
@Composable
internal fun RenameListItemDialog(
    editor: ChatRenameEditor,
    confirmedName: String,
    confirmedEventId: String?,
    @StringRes titleRes: Int,
    @StringRes labelRes: Int,
    enabled: Boolean,
    status: RenameStatus,
    dismiss: () -> Unit,
    saved: () -> Unit,
    save: (String) -> RenameSubmission?,
    projectName: Boolean = false,
) {
    val input = editor.field.input
    val submitted = editor.submitted
    val saving = status == RenameStatus.Saving
    val form = editor.form(confirmedName, enabled && !saving)
    val name = form.name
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
    if (acknowledgement != null && normalizedRenameName(input.text) == acknowledgement.name) return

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
    fun submit() {
        if (!form.canSave) return
        val submittedName = if (projectName) editor.field.submitProjectName() else name
        submittedName?.let(save)?.let { editor.submitted = it }
    }
    OkouConfirmationDialog(
        title = stringResource(titleRes),
        confirm = stringResource(UiR.string.instructions_save),
        onDismiss = dismiss,
        onConfirm = ::submit,
        confirmEnabled = form.canSave,
        dismissEnabled = !saving,
        pendingConfirmLabel = stringResource(UiR.string.settings_saving),
        confirmPending = saving,
    ) {
        WorkspaceNameFormBody(
            field = editor.field,
            label = label,
            // Keeping the field editable retains its IME session during the write.
            readOnly = false,
            validation = validation,
            projectName = projectName,
            notice = notice,
            noticeIsError = notice == UiR.string.chat_rename_save_failed,
            submit = ::submit,
        )
    }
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
    fun submit() {
        if (!confirmEnabled) return
        field.submitProjectName()?.let(create)
    }
    OkouConfirmationDialog(
        title = stringResource(R.string.chat_project_create),
        confirm = idleLabel,
        onDismiss = dismiss,
        onConfirm = ::submit,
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
            submit = ::submit,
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
    submit: (() -> Unit)? = null,
    inputTransformation: InputTransformation? = null,
) {
    val requiredMessage = stringResource(R.string.chat_rename_required)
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
        supportReferences = listOfNotNull(requiredMessage, lengthMessage),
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
internal fun RestoreRenameOriginFocus(
    request: WorkspaceRenameTarget,
    focus: FocusRequester,
    onFinished: (WorkspaceRenameTarget) -> Unit,
) {
    LaunchedWhenInteractive(request) {
        focus.requestFocus()
        onFinished(request)
    }
}
