package ai.okou.android.chat

import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Compose owns IME state. Checked form edits are volatile values owned by the workspace model. */
internal class BrowserTextEditor(initial: String) {
    val initialValue = initial
    val input = TextFieldState(initial)

    fun currentEdit(previous: BrowserFieldEdit?): BrowserFieldEdit.Text? {
        val value = input.text.toString()
        return if (value != initialValue || previous != null) BrowserFieldEdit.Text(value) else null
    }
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
        editor.currentEdit(edits[key])?.let { put(key, it) }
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
    val fields = form?.action?.fields
    val inputs = remember(request, fields) { form?.textEditors().orEmpty() }
    val fieldPositions =
        remember(request, fields) {
            fields.orEmpty().associate { it.key to BringIntoViewRequester() }
        }
    var invalidFields by remember(request, fields) { mutableStateOf(emptySet<String>()) }
    var validationAttempt by remember(request, fields) { mutableIntStateOf(0) }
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
            entry.operation == BrowserActionOperation.Uploading ->
                R.string.browser_input_uploading to false
            entry.operation == BrowserActionOperation.Applying ->
                R.string.browser_input_applying to false
            entry.operation == BrowserActionOperation.PickingFiles ->
                R.string.browser_input_checking_files to false
            entry.operation == BrowserActionOperation.Preflight ->
                R.string.browser_input_checking_website to false
            editor.problem == BrowserEditorProblem.InvalidValue ->
                R.string.browser_input_invalid to true
            editor.problem == BrowserEditorProblem.CheckFailed ->
                R.string.browser_input_preflight_failed to true
            editor.problem == BrowserEditorProblem.FileFailed ->
                R.string.browser_input_files_failed to true
            entry.problem == BrowserActionProblem.ReadFailed ->
                R.string.chat_remote_check_failed to true
            form?.resetFields == true -> R.string.browser_input_fields_changed to false
            else -> null
        }
    val dismiss = { model.dismiss(request) }
    SettingsSheet(
        title = entry.action?.title ?: stringResource(R.string.browser_input_title),
        onDismiss = dismiss,
        modifier = Modifier.testTag("browser-input-sheet"),
        contentKey = request.token,
        secure = secure,
        dismissible = !locked,
        pinActions = true,
        actionStatusHeight = conversationFormFooterAllowance(),
        actions = {
            ConversationFormFooter(
                statusLabels = browserFormStatusLabels,
                status = {
                    if (status != null) {
                        RecoveryNote(
                            stringResource(status.first),
                            error = status.second,
                            announced = true,
                        )
                    }
                },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(R.string.settings_cancel),
                    confirmLabel = stringResource(confirmLabel),
                    cancel = dismiss,
                    confirm = {
                        val textEdits = form?.currentEdits(inputs).orEmpty()
                        if (preflightNeeded) {
                            invalidFields = emptySet()
                        } else if (form != null) {
                            invalidFields =
                                form.copy(edits = form.edits + textEdits).submission().invalid
                            if (invalidFields.isNotEmpty()) {
                                validationAttempt++
                                return@OkouFormActions
                            }
                        }
                        textEdits.forEach { (key, value) -> model.edit(request, key, value) }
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
                    val invalid =
                        field.key in invalidFields &&
                            field.isInvalidBrowserEdit(input?.currentEdit(edit) ?: edit)
                    BrowserInputField(
                        field = field,
                        edit = edit,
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
        R.string.browser_input_uploading,
        R.string.browser_input_applying,
        R.string.browser_input_checking_files,
        R.string.browser_input_checking_website,
        R.string.browser_input_invalid,
        R.string.browser_input_preflight_failed,
        R.string.browser_input_files_failed,
        R.string.chat_remote_check_failed,
        R.string.browser_input_fields_changed,
    )
