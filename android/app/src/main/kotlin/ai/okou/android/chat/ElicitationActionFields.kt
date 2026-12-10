package ai.okou.android.chat

import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.R
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.okouFormInputStyle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun ElicitationActionField(
    key: String,
    field: McpElicitationField,
    value: JsonElement?,
    text: TextFieldState?,
    required: Boolean,
    enabled: Boolean,
    issue: ElicitationIssue?,
    change: (JsonElement?) -> Unit,
    toggleOption: (String, Boolean) -> Unit,
) {
    val title = field.title ?: key
    val label =
        if (required) stringResource(R.string.browser_input_required_label, title) else title
    val issueText = issue?.let { elicitationIssueText(it) }
    Column(
        Modifier.semantics { if (text == null) issueText?.let { error(it) } },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (val kind = field.kind) {
            is ElicitationFieldKind.SingleChoice -> {
                ElicitationSingleChoice(
                    label,
                    kind.options,
                    (value as? JsonPrimitive)?.content,
                    enabled,
                ) {
                    change(JsonPrimitive(it))
                }
            }
            is ElicitationFieldKind.MultipleChoice -> {
                ElicitationFieldLabel(label)
                val selected = (value as? JsonArray).orEmpty()
                for (option in kind.options) {
                    val optionValue = JsonPrimitive(option.value)
                    ConversationFieldCheckbox(option.label, optionValue in selected, enabled) {
                        checked ->
                        toggleOption(option.value, checked)
                    }
                }
            }
            ElicitationFieldKind.BooleanValue ->
                ConversationFieldCheckbox(label, value == JsonPrimitive(true), enabled) {
                    change(JsonPrimitive(it))
                }
            is ElicitationFieldKind.Number,
            is ElicitationFieldKind.Text -> {
                val state = checkNotNull(text)
                ElicitationTextField(
                    label,
                    state,
                    (kind as? ElicitationFieldKind.Text)?.format,
                    enabled,
                    issueText,
                )
                if (
                    kind is ElicitationFieldKind.Text &&
                        (kind.format == ElicitationStringFormat.Date ||
                            kind.format == ElicitationStringFormat.DateTime)
                ) {
                    ElicitationDateTimeActions(
                        state,
                        combined = kind.format == ElicitationStringFormat.DateTime,
                        enabled = enabled,
                        clearable = !required,
                    ) {
                        change(JsonPrimitive(it))
                    }
                } else if (!required && state.text.isNotEmpty()) {
                    BrowserClearButton(enabled) {
                        state.setTextAndPlaceCursorAtEnd("")
                        change(JsonPrimitive(""))
                    }
                }
            }
        }
        if (
            !required &&
                value != null &&
                (field.kind is ElicitationFieldKind.SingleChoice ||
                    field.kind == ElicitationFieldKind.BooleanValue)
        ) {
            BrowserClearButton(enabled) { change(null) }
        }
        field.description?.let { ConversationActionText(it) }
        if (issueText != null && text == null) {
            Text(
                issueText,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun ElicitationFieldLabel(label: String) {
    Text(label, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun ElicitationSingleChoice(
    label: String,
    options: List<McpElicitationOption>,
    value: String?,
    enabled: Boolean,
    select: (String) -> Unit,
) {
    if (options.size <= 4) {
        ElicitationFieldLabel(label)
        Column(Modifier.selectableGroup()) {
            for (option in options) {
                ConversationFieldRadio(option.label, option.value == value, enabled) {
                    select(option.value)
                }
            }
        }
        return
    }
    var expanded by remember { mutableStateOf(false) }
    var returnFocus by remember { mutableStateOf(false) }
    val keyboard = LocalInputModeManager.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(expanded, enabled) {
        if (!enabled) expanded = false
        if (!expanded && returnFocus) {
            if (enabled && keyboard.inputMode == InputMode.Keyboard) {
                try {
                    focus.requestFocus()
                } catch (_: IllegalStateException) {}
            }
            returnFocus = false
        }
    }
    Box {
        val selected = options.firstOrNull { it.value == value }
        OkouOutlinedSelectionField(
            label = label,
            value = selected?.label ?: stringResource(R.string.elicitation_select),
            onClick = {
                returnFocus = keyboard.inputMode == InputMode.Keyboard
                expanded = true
            },
            modifier = Modifier.focusRequester(focus),
            enabled = enabled,
        )
        if (expanded && enabled) {
            WorkspaceMenu(
                items =
                    options.map { option ->
                        WorkspaceMenuItem(
                            option.label,
                            selected = option.value == value,
                            key = option.value,
                        ) {
                            select(option.value)
                            expanded = false
                        }
                    },
                close = { expanded = false },
                showSelectedOnOpen = true,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ElicitationTextField(
    label: String,
    state: TextFieldState,
    format: ElicitationStringFormat?,
    enabled: Boolean,
    issue: String?,
) {
    val keyboard =
        when (format) {
            ElicitationStringFormat.Email -> KeyboardType.Email
            ElicitationStringFormat.Uri -> KeyboardType.Uri
            else -> KeyboardType.Text
        }
    val hint =
        when (format) {
            ElicitationStringFormat.Date -> stringResource(R.string.browser_input_date_format)
            ElicitationStringFormat.DateTime ->
                stringResource(R.string.elicitation_date_time_format)
            else -> null
        }
    OutlinedTextField(
        state = state,
        label = { Text(label) },
        labelPosition = TextFieldLabelPosition.Above(),
        modifier = Modifier.fillMaxWidth().semantics { issue?.let { error(it) } },
        enabled = enabled,
        textStyle = okouFormInputStyle(),
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
        // Allow all 2000 Unicode code points, including supplementary characters.
        inputTransformation = InputTransformation.maxLengthReject(ElicitationMaxTextLength * 2),
        placeholder = hint?.let { { Text(it) } },
        isError = issue != null,
        supportingText = { OkouFormFieldSupport(issue, MaterialTheme.colorScheme.error) },
    )
}

@Composable
private fun ElicitationDateTimeActions(
    state: TextFieldState,
    combined: Boolean,
    enabled: Boolean,
    clearable: Boolean,
    change: (String) -> Unit,
) {
    val current = state.text.toString()
    fun update(value: String) {
        state.setTextAndPlaceCursorAtEnd(value)
        change(value)
    }
    fun pick(date: String? = null, time: String? = null) {
        val zone = TimeZone.getDefault()
        val today =
            SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = zone }.format(Date())
        update(composeElicitationDateTime(state.text.toString(), date, time, today, zone))
    }
    ConversationDateTimeActions(
        date = current.substringBefore('T'),
        time = current.substringAfter('T', "").take(5).takeIf { combined },
        enabled = enabled,
        clear = if (clearable && current.isNotEmpty()) ({ update("") }) else null,
        pickDate = { if (combined) pick(date = it) else update(it) },
        pickTime = { pick(time = "$it:00") },
    )
}

@Composable
private fun elicitationIssueText(issue: ElicitationIssue): String {
    val label =
        when (issue.code) {
            ElicitationIssueCode.Required -> R.string.elicitation_required
            ElicitationIssueCode.InvalidInteger -> R.string.elicitation_invalid_integer
            ElicitationIssueCode.InvalidNumber -> R.string.elicitation_invalid_number
            ElicitationIssueCode.NumberTooSmall -> R.string.elicitation_min_number
            ElicitationIssueCode.NumberTooLarge -> R.string.elicitation_max_number
            ElicitationIssueCode.StringTooShort -> R.string.elicitation_min_length
            ElicitationIssueCode.StringTooLong -> R.string.elicitation_max_length
            ElicitationIssueCode.InvalidFormat ->
                when (checkNotNull(issue.format)) {
                    ElicitationStringFormat.Email -> R.string.elicitation_invalid_email
                    ElicitationStringFormat.Uri -> R.string.elicitation_invalid_url
                    ElicitationStringFormat.Date -> R.string.elicitation_invalid_date
                    ElicitationStringFormat.DateTime -> R.string.elicitation_invalid_date_time
                }
            ElicitationIssueCode.InvalidOption ->
                if (issue.required) R.string.elicitation_invalid_option
                else R.string.elicitation_invalid_value
            ElicitationIssueCode.TooFewOptions -> R.string.elicitation_min_items
            ElicitationIssueCode.TooManyOptions -> R.string.elicitation_max_items
            ElicitationIssueCode.SelectAtLeastOne -> R.string.elicitation_select_at_least_one
            ElicitationIssueCode.InvalidBoolean,
            ElicitationIssueCode.InvalidText,
            ElicitationIssueCode.InvalidOptionList,
            ElicitationIssueCode.DuplicateOptions -> R.string.elicitation_invalid_value
        }
    return issue.limit?.let { stringResource(label, it) } ?: stringResource(label)
}
