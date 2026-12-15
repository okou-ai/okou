package ai.okou.android.chat

import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Native text controls own selection and IME state while the editor holds volatile form values. */
private class ElicitationTextEditor(val initial: String, present: Boolean) {
    val state = TextFieldState(initial)
    private val hadValue = present

    fun edit(): JsonPrimitive? {
        val current = state.text.toString()
        return if (hadValue || current != initial) JsonPrimitive(current) else null
    }
}

@Composable
internal fun ElicitationActionSheet(
    entry: ElicitationEntry,
    editor: ElicitationEditor,
    model: ElicitationActionModel,
    onDismiss: () -> Unit = { model.dismiss(editor.request) },
) {
    val request = editor.request
    val schema = request.payload.schema
    val inputs =
        remember(request) {
            buildMap {
                for ((name, field) in schema.fields) {
                    if (
                        field.kind is ElicitationFieldKind.Number ||
                            field.kind is ElicitationFieldKind.Text
                    ) {
                        val value = editor.draft[name] as? JsonPrimitive
                        put(name, ElicitationTextEditor(value?.content.orEmpty(), value != null))
                    }
                }
            }
        }
    fun currentText(): Map<String, JsonElement> = buildMap {
        for ((name, input) in inputs) {
            val value = input.edit()
            if (value != null || name in editor.draft) {
                put(name, value ?: JsonPrimitive(input.state.text.toString()))
            }
        }
    }
    LaunchedEffect(model, request, inputs) {
        var previous = inputs.mapValues { it.value.initial }
        snapshotFlow { inputs.mapValues { it.value.state.text.toString() } }
            .collect { values ->
                for ((name, value) in values) {
                    if (previous[name] != value) model.edit(request, name, JsonPrimitive(value))
                }
                previous = values
            }
    }
    val issues =
        if (editor.showValidation)
            validateElicitationDraft(schema, editor.draft + currentText()).issues
        else emptyMap()
    val locked = entry.operation == ElicitationOperation.Responding
    val submit = stringResource(R.string.elicitation_submit)
    val submitting = stringResource(R.string.elicitation_submitting)
    SettingsSheet(
        title = request.payload.title ?: stringResource(R.string.elicitation_title),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("elicitation-action-sheet"),
        contentKey = request.resourceKey,
        dismissible = !locked,
        pinActions = true,
        actionStatusHeight = conversationFormFooterAllowance(),
        actions = {
            ConversationFormFooter(
                statusLabels = elicitationFormStatusLabels,
                status = { if (!locked) ElicitationStatus(entry) },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(R.string.settings_cancel),
                    confirmLabel = if (locked) submitting else submit,
                    confirm = { model.submit(request, currentText()) },
                    cancel = onDismiss,
                    confirmEnabled = entry.canRespond,
                    cancelEnabled = !locked,
                    confirmLayoutLabels = listOf(submit, submitting),
                    keepConfirmFocusWhilePending = entry.operation != null,
                )
            }
        },
    ) {
        request.payload.source?.let { ConversationActionText(it) }
        ConversationActionText(request.payload.message)
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            for ((name, field) in schema.fields) key(name) {
                ElicitationActionField(
                    key = name,
                    field = field,
                    value = editor.draft[name],
                    text = inputs[name]?.state,
                    required = name in schema.required,
                    enabled = entry.receipt == ElicitationReceipt.Pending && !locked,
                    issue = issues[name],
                    change = { model.edit(request, name, it) },
                    toggleOption = { option, checked ->
                        model.toggleOption(request, name, option, checked)
                    },
                )
            }
        }
    }
}

private val elicitationFormStatusLabels =
    listOf(
        R.string.elicitation_submitted,
        R.string.conversation_action_check_failed,
        R.string.elicitation_write_failed,
    )
