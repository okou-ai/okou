package ai.okou.android.chat

import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
    var invalidFields by remember(request, fields) { mutableStateOf(emptySet<String>()) }
    var validationAttempt by remember(request, fields) { mutableIntStateOf(0) }
    val locked =
        entry.operation == BrowserActionOperation.Uploading ||
            entry.operation == BrowserActionOperation.Applying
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
            locked || entry.operation == BrowserActionOperation.Preflight -> null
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
                ActionStatusNote(R.string.conversation_action_check_failed)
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
        actionStatusHeight = conversationFormFooterAllowance(),
        actions = {
            ConversationFormFooter(
                statusLabels = browserFormStatusLabels,
                status = { status?.let { ConversationActionNote(it) } },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = stringResource(confirmLabel),
                    cancel = onDismiss,
                    confirm = {
                        val effectiveForm = form?.withTextEdits(inputs)
                        if (preflightNeeded) {
                            invalidFields = emptySet()
                        } else if (effectiveForm != null) {
                            invalidFields = effectiveForm.submission().invalid
                            if (invalidFields.isNotEmpty()) {
                                validationAttempt++
                                return@OkouFormActions
                            }
                        }
                        if (preflightNeeded) model.preflight(request) else model.submit(request)
                    },
                    confirmEnabled = entry.operation == null && (preflightNeeded || form != null),
                    cancelEnabled = !locked,
                    confirmLayoutLabels = confirmLayoutLabels,
                    keepConfirmFocusWhilePending = entry.operation != null,
                )
            }
        },
    ) {
        entry.action?.reason?.let { ConversationActionText(it) }
        entry.action?.siteOrigin?.let { ConversationActionText(it) }
        if (form != null) {
            LaunchedEffect(validationAttempt) {
                fieldPositions[invalidFields.firstOrNull()]?.bringIntoView()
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
        R.string.conversation_action_check_failed,
        R.string.browser_input_fields_changed,
    )
