package ai.okou.android.chat

import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Compose owns IME state. Checked form edits are volatile values owned by the workspace model. */
internal class BrowserTextEditor(initial: String) {
    val initialValue = initial
    val input = TextFieldState(initial)
}

private fun BrowserInputForm.textEditors(): Map<String, BrowserTextEditor> =
    action.fields
        .mapNotNull { field ->
            val default =
                when (field.fieldKind) {
                    FieldKind.SELECT,
                    FieldKind.RADIO,
                    FieldKind.CHECKBOX,
                    FieldKind.FILE -> return@mapNotNull null
                    FieldKind.COLOR -> field.control.colorValue.orEmpty()
                    FieldKind.RANGE -> field.control.rangeValue.orEmpty()
                    else -> ""
                }
            field.key to
                BrowserTextEditor((edits[field.key] as? BrowserFieldEdit.Text)?.value ?: default)
        }
        .toMap()

private fun BrowserInputForm.currentEdits(
    inputs: Map<String, BrowserTextEditor>,
): Map<String, BrowserFieldEdit.Text> = buildMap {
    for ((key, editor) in inputs) {
        val value = editor.input.text.toString()
        if (value != editor.initialValue || key in edits) put(key, BrowserFieldEdit.Text(value))
    }
}

@Composable
internal fun BrowserUserActionSheet(
    entry: BrowserActionEntry,
    editor: BrowserActionEditor,
    model: BrowserUserActionModel,
) {
    val request = entry.request
    val form = editor.form
    val inputs = remember(form?.action?.fields) { form?.textEditors().orEmpty() }
    DisposableEffect(inputs) { onDispose { inputs.values.forEach { it.input.clearText() } } }
    LaunchedEffect(model, request, inputs) {
        var previous = inputs.mapValues { it.value.initialValue }
        snapshotFlow { inputs.mapValues { it.value.input.text.toString() } }
            .collect { values ->
                for ((key, value) in values) {
                    if (previous[key] != value)
                        model.edit(request, key, BrowserFieldEdit.Text(value))
                }
                previous = values
            }
    }
    val locked =
        entry.operation == BrowserActionOperation.Uploading ||
            entry.operation == BrowserActionOperation.Applying
    val checkAction = entry.problem == BrowserActionProblem.ReadFailed
    val preflightNeeded =
        editor.problem == BrowserEditorProblem.CheckFailed ||
            editor.problem == BrowserEditorProblem.InvalidValue
    val invalid = form?.let {
        it.copy(edits = it.edits + it.currentEdits(inputs)).submission().invalid
    }
    val confirmLabel =
        when {
            entry.operation == BrowserActionOperation.Uploading -> R.string.browser_input_uploading
            entry.operation == BrowserActionOperation.Applying -> R.string.browser_input_applying
            entry.operation == BrowserActionOperation.Preflight ->
                R.string.browser_input_checking_website
            checkAction -> R.string.banking_check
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
            stringResource(R.string.banking_check),
        )
    val secure =
        entry.action?.hasSensitiveFields == true || form?.action?.hasSensitiveFields == true
    val dismiss = { model.dismiss(request) }
    SettingsSheet(
        title = entry.action?.title ?: stringResource(R.string.browser_input_title),
        onDismiss = dismiss,
        modifier = Modifier.testTag("browser-input-sheet"),
        contentKey = request.token,
        secure = secure,
        dismissible = !locked,
        pinActions = true,
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(R.string.settings_cancel),
                confirmLabel = stringResource(confirmLabel),
                cancel = dismiss,
                confirm = {
                    form?.currentEdits(inputs)?.forEach { (key, value) ->
                        model.edit(request, key, value)
                    }
                    when {
                        checkAction -> model.check(request)
                        preflightNeeded -> model.preflight(request)
                        else -> model.submit(request)
                    }
                },
                confirmEnabled =
                    entry.operation == null &&
                        (checkAction || preflightNeeded || invalid?.isEmpty() == true),
                cancelEnabled = !locked,
                confirmLayoutLabels = confirmLayoutLabels,
                keepConfirmFocusWhilePending = entry.operation != null,
            )
        },
    ) {
        entry.action?.reason?.let { ConversationActionText(it) }
        entry.action?.siteOrigin?.let { ConversationActionText(it) }
        val message =
            when {
                entry.operation == BrowserActionOperation.Uploading ->
                    R.string.browser_input_uploading
                entry.operation == BrowserActionOperation.Applying ->
                    R.string.browser_input_applying
                entry.operation == BrowserActionOperation.PickingFiles ->
                    R.string.browser_input_checking_files
                entry.operation == BrowserActionOperation.Preflight ->
                    R.string.browser_input_checking_website
                checkAction -> R.string.chat_remote_check_failed
                editor.problem == BrowserEditorProblem.InvalidValue ->
                    R.string.browser_input_invalid
                editor.problem == BrowserEditorProblem.CheckFailed ->
                    R.string.browser_input_preflight_failed
                editor.problem == BrowserEditorProblem.FileFailed ->
                    R.string.browser_input_files_failed
                form?.resetFields == true -> R.string.browser_input_fields_changed
                else -> null
            }
        if (message != null)
            RecoveryNote(
                stringResource(message),
                error = editor.problem != null || checkAction,
                announced = true,
            )
        if (form != null) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                for (field in form.action.fields) key(field.key) {
                    BrowserInputField(
                        field = field,
                        edit = form.edits[field.key],
                        text = inputs[field.key]?.input,
                        enabled =
                            entry.operation == null ||
                                entry.operation == BrowserActionOperation.Reading,
                        invalid = field.key in invalid.orEmpty(),
                        secure = secure,
                        change = { model.edit(request, field.key, it) },
                        pickFiles = { model.pickFiles(request, field.key, it) },
                        pickerUnavailable = { model.pickerUnavailable(request) },
                    )
                }
            }
        }
    }
}
