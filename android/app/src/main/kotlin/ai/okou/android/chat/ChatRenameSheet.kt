package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormLayout
import ai.okou.android.R
import ai.okou.android.RenameFieldError
import ai.okou.android.RenameTextField
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.normalizedRenameName
import ai.okou.android.restoreFocusIfKeyboard
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

internal const val ComposerProjectNameInputLimit = 256

private val ComposerProjectNameInput =
    InputTransformation.maxLengthReject(ComposerProjectNameInputLimit)

internal enum class RenameStatus {
    Editing,
    Saving,
    Rejected,
}

@Composable
internal fun RenameListItemSheet(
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
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    fun submit() {
        if (!form.canSave) return
        val submittedName = if (projectName) editor.field.submitProjectName() else name
        submittedName?.let(save)?.let { editor.submitted = it }
    }
    SettingsSheet(
        title = stringResource(titleRes),
        onDismiss = dismiss,
        actionSpacing = OkouFormLayout.GroupGap,
        pinActions = true,
        animateSize = true,
        fullScreenInShortWindow = true,
        dismissible = !saving,
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.settings_cancel),
                confirmLabel = if (saving) savingLabel else saveLabel,
                cancel = dismiss,
                confirm = ::submit,
                confirmEnabled = form.canSave,
                cancelEnabled = !saving,
                confirmLayoutLabels = listOf(saveLabel, savingLabel),
                confirmPending = saving,
            )
        },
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
            saveFailure = stringResource(UiR.string.chat_rename_save_failed),
        )
    }
}

@Composable
internal fun CreateProjectSheet(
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
    SettingsSheet(
        title = stringResource(R.string.chat_project_create),
        onDismiss = dismiss,
        modifier = Modifier.testTag("create_project_sheet"),
        actionSpacing = OkouFormLayout.GroupGap,
        scroll = SettingsSheetScroll.Panel,
        dismissible = !busy,
        fullScreenInShortWindow = true,
        actions = {
            if (useNameOnly) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    OkouActionButton(idleLabel, ::submit, enabled = confirmEnabled)
                }
            } else {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel =
                        when (phase) {
                            ProjectCreatePhase.Creating,
                            ProjectCreatePhase.Confirmed -> creatingLabel
                            ProjectCreatePhase.Checking -> checkingLabel
                            else -> idleLabel
                        },
                    cancel = dismiss,
                    confirm = ::submit,
                    cancelEnabled = !busy,
                    confirmEnabled = confirmEnabled,
                    confirmLayoutLabels = listOf(idleLabel, creatingLabel, checkingLabel),
                    confirmMinWidth = 89.dp,
                    confirmPending = busy,
                )
            }
        },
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
        showLabel = projectName,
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
internal fun RestoreRenameOriginFocus(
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
