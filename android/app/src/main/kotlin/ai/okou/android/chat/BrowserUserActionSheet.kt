package ai.okou.android.chat

import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.okouFormFooterAllowance
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun BrowserUserActionSheet(
    entry: BrowserActionEntry,
    editor: BrowserActionEditor,
    model: BrowserUserActionModel,
    onDismiss: () -> Unit = { model.dismiss(entry.request) },
) {
    val request = entry.request
    val form = editor.form
    val fields = form?.action?.fields
    val inputs = editor.textInputs
    val fieldPositions =
        remember(request, fields) {
            fields.orEmpty().associate { it.key to BringIntoViewRequester() }
        }
    val fieldFocus =
        remember(request, fields) { fields.orEmpty().associate { it.key to FocusRequester() } }
    val invalidFields = editor.invalidFields
    val validationAttempt = editor.validationAttempt
    val locked =
        entry.operation == BrowserActionOperation.Uploading ||
            entry.operation == BrowserActionOperation.Applying
    val confirmPending = locked || entry.operation == BrowserActionOperation.Preflight
    val preflightNeeded =
        editor.problem == BrowserEditorProblem.CheckFailed ||
            editor.problem == BrowserEditorProblem.InvalidValue
    val confirmLabel =
        when {
            entry.operation == BrowserActionOperation.Uploading -> R.string.browser_input_uploading
            entry.operation == BrowserActionOperation.Applying -> R.string.browser_input_applying
            entry.operation == BrowserActionOperation.Preflight ->
                R.string.browser_input_checking_website
            preflightNeeded -> R.string.browser_input_check_website
            else -> R.string.browser_input_apply
        }
    val confirmLayoutLabels =
        listOf(
            stringResource(R.string.browser_input_apply),
            stringResource(R.string.browser_input_applying),
            stringResource(R.string.browser_input_uploading),
            stringResource(R.string.browser_input_check_website),
            stringResource(R.string.browser_input_checking_website),
        )
    val secure =
        entry.action?.hasSensitiveFields == true || form?.action?.hasSensitiveFields == true
    val status =
        when {
            confirmPending -> null
            entry.operation == BrowserActionOperation.PickingFiles ->
                ActionStatusNote(R.string.browser_input_checking_files)
            editor.problem == BrowserEditorProblem.InvalidValue ->
                ActionStatusNote(R.string.browser_input_invalid, error = true)
            editor.problem == BrowserEditorProblem.CheckFailed ->
                ActionStatusNote(R.string.browser_input_preflight_failed)
            editor.problem == BrowserEditorProblem.FileFailed ->
                ActionStatusNote(R.string.browser_input_files_failed, error = true)
            entry.problem == BrowserActionProblem.WriteFailed ->
                ActionStatusNote(R.string.browser_input_write_failed, error = true)
            entry.problem == BrowserActionProblem.ReadFailed ->
                ActionStatusNote(UiR.string.conversation_action_check_failed)
            form?.resetFields == true -> ActionStatusNote(R.string.browser_input_fields_changed)
            else -> null
        }
    SettingsSheet(
        title = entry.action?.title ?: stringResource(R.string.browser_input_title),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("browser-input-sheet"),
        contentKey = request.token,
        secure = secure,
        dismissible = !locked,
        pinActions = true,
        animateSize = true,
        actionStatusHeight = okouFormFooterAllowance(),
        actions = {
            OkouFormFooter(
                statusLabels = browserFormStatusLabels,
                status = { status?.let { ConversationActionNote(it) } },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = stringResource(confirmLabel),
                    cancel = onDismiss,
                    confirm = {
                        if (preflightNeeded) model.preflight(request) else model.submit(request)
                    },
                    confirmEnabled = entry.operation == null && (preflightNeeded || form != null),
                    cancelEnabled = !locked,
                    confirmLayoutLabels = confirmLayoutLabels,
                    keepConfirmFocusWhilePending = confirmPending,
                )
            }
        },
    ) {
        entry.action?.reason?.let { ConversationActionText(it) }
        entry.action?.siteOrigin?.let { ConversationActionText(it) }
        if (form != null) {
            LaunchedEffect(validationAttempt) {
                if (validationAttempt == 0) return@LaunchedEffect
                val firstInvalid =
                    form.action.fields
                        .firstOrNull { field ->
                            val edit = form.edits[field.key]
                            val effectiveEdit = inputs[field.key]?.currentEdit(edit) ?: edit
                            field.key in invalidFields && field.isInvalidBrowserEdit(effectiveEdit)
                        }
                        ?.key ?: return@LaunchedEffect
                fieldPositions[firstInvalid]?.bringIntoView()
                fieldFocus[firstInvalid]?.requestFocus()
            }
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                for (field in form.action.fields) key(field.key) {
                    val edit = form.edits[field.key]
                    val input = inputs[field.key]
                    val effectiveEdit = input?.currentEdit(edit) ?: edit
                    val invalid =
                        field.key in invalidFields && field.isInvalidBrowserEdit(effectiveEdit)
                    BrowserInputField(
                        field = field,
                        edit = effectiveEdit,
                        text = input?.input,
                        enabled =
                            entry.operation == null ||
                                entry.operation == BrowserActionOperation.Reading,
                        invalid = invalid,
                        secure = secure,
                        change = { model.edit(request, field.key, it) },
                        pickFiles = { model.pickFiles(request, field.key, it) },
                        pickerUnavailable = { model.pickerUnavailable(request) },
                        focusRequester = fieldFocus[field.key],
                        modifier =
                            Modifier.bringIntoViewRequester(fieldPositions.getValue(field.key)),
                    )
                }
            }
        }
    }
}

private val browserFormStatusLabels =
    listOf(
        R.string.browser_input_checking_files,
        R.string.browser_input_invalid,
        R.string.browser_input_preflight_failed,
        R.string.browser_input_files_failed,
        R.string.browser_input_write_failed,
        UiR.string.conversation_action_check_failed,
        R.string.browser_input_fields_changed,
    )
