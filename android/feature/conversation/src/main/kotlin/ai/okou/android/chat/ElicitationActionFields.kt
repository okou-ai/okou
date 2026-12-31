package ai.okou.android.chat

import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.conversation.R
import ai.okou.android.okouAnimateContentSize
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.then
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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

internal val TextFieldState.hasAnswer: Boolean
    get() = text.hasAnswer

private val CharSequence.hasAnswer: Boolean
    get() = any { !it.isWebWhitespace() }

private fun writeInInput(hasPreset: Boolean, clearPreset: () -> Unit): InputTransformation {
    val limit = InputTransformation.maxLengthReject(ElicitationMaxTextLength)
    if (!hasPreset) return limit
    // An edit and its deletion can both precede the next frame. Forward the accepted
    // edit to the choice model without changing the native text or selection.
    return limit.then(
        InputTransformation {
            if (changes.changeCount > 0 && asCharSequence().hasAnswer) clearPreset()
        },
    )
}

@Composable
internal fun ElicitationActionField(
    key: String,
    field: McpElicitationField,
    value: JsonElement?,
    text: TextFieldState?,
    writeIn: TextFieldState?,
    required: Boolean,
    enabled: Boolean,
    issue: ElicitationIssue?,
    change: (JsonElement?) -> Unit,
    toggleOption: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    reserveWriteIn: Boolean = false,
) {
    val title = field.title ?: key
    val label =
        if (required) stringResource(UiR.string.browser_input_required_label, title) else title
    val issueText = issue?.let { elicitationIssueText(it) }
    val kind = field.kind
    val outlinedChoice =
        kind is ElicitationFieldKind.SingleChoice && kind.options.size > ElicitationRadioLimit
    val inlineSupport = text == null && !outlinedChoice && writeIn == null && !reserveWriteIn
    val inlineIssue = issueText.takeIf { inlineSupport }
    val focusModifier = focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier
    val hasInnerFocusTarget =
        when (kind) {
            is ElicitationFieldKind.SingleChoice -> outlinedChoice || kind.options.isNotEmpty()
            is ElicitationFieldKind.MultipleChoice -> kind.options.isNotEmpty()
            ElicitationFieldKind.BooleanValue,
            is ElicitationFieldKind.Number,
            is ElicitationFieldKind.Text -> true
        }
    val containerFocus =
        if (!hasInnerFocusTarget && focusRequester != null) focusModifier.focusable() else Modifier
    Column(
        modifier.then(containerFocus).okouAnimateContentSize(enabled = inlineSupport).semantics {
            inlineIssue?.let { error(it) }
        },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (kind) {
            is ElicitationFieldKind.SingleChoice -> {
                ElicitationSingleChoice(
                    label,
                    kind.options,
                    (value as? JsonPrimitive)?.content,
                    enabled,
                    issueText,
                    if (hasInnerFocusTarget) focusModifier else Modifier,
                ) {
                    change(JsonPrimitive(it))
                }
            }
            is ElicitationFieldKind.MultipleChoice -> {
                ElicitationFieldLabel(label)
                val selected = (value as? JsonArray).orEmpty()
                for ((index, option) in kind.options.withIndex()) {
                    val optionValue = JsonPrimitive(option.value)
                    ConversationFieldCheckbox(
                        option.label,
                        optionValue in selected,
                        enabled,
                        modifier = if (index == 0) focusModifier else Modifier,
                    ) { checked ->
                        toggleOption(option.value, checked)
                    }
                }
            }
            ElicitationFieldKind.BooleanValue ->
                ConversationFieldCheckbox(
                    label,
                    value == JsonPrimitive(true),
                    enabled,
                    modifier = focusModifier,
                ) {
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
                    focusModifier,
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
                    ConversationClearButton(enabled) {
                        state.setTextAndPlaceCursorAtEnd("")
                        change(JsonPrimitive(""))
                    }
                }
            }
        }
        if (writeIn != null || reserveWriteIn) {
            val writeInLabel =
                stringResource(
                    if (kind is ElicitationFieldKind.MultipleChoice) R.string.elicitation_add_answer
                    else R.string.elicitation_write_in,
                )
            OkouOutlinedTextField(
                state = writeIn ?: remember { TextFieldState() },
                modifier = Modifier.measureOnlyIf(writeIn == null),
                label = writeInLabel,
                enabled = enabled && writeIn != null,
                inputTransformation =
                    writeInInput(kind is ElicitationFieldKind.SingleChoice && value != null) {
                        change(null)
                    },
                supportingText = issueText.takeUnless { outlinedChoice },
                isError = issueText != null,
            )
        }
        if (
            !required &&
                (value != null || writeIn?.hasAnswer == true) &&
                (field.kind is ElicitationFieldKind.SingleChoice ||
                    field.kind == ElicitationFieldKind.BooleanValue)
        ) {
            ConversationClearButton(enabled) {
                writeIn?.clearText()
                change(null)
            }
        }
        field.description?.let { ConversationActionText(it) }
        if (inlineIssue != null) {
            OkouFormFieldSupport(inlineIssue, MaterialTheme.colorScheme.error)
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
    issue: String?,
    modifier: Modifier,
    select: (String) -> Unit,
) {
    if (options.size <= ElicitationRadioLimit) {
        val focusValue =
            options.firstOrNull { it.value == value }?.value ?: options.firstOrNull()?.value
        ElicitationFieldLabel(label)
        Column(Modifier.selectableGroup()) {
            for (option in options) {
                ConversationFieldRadio(
                    option.label,
                    option.value == value,
                    enabled,
                    modifier = if (option.value == focusValue) modifier else Modifier,
                ) {
                    select(option.value)
                }
            }
        }
        return
    }
    val selected = options.firstOrNull { it.value == value }
    ConversationFormSelect(
        label = label,
        value = selected?.label ?: stringResource(R.string.elicitation_select),
        enabled = enabled,
        issue = issue,
        modifier = modifier,
    ) { close ->
        options.map { option ->
            WorkspaceMenuItem(
                option.label,
                selected = option.value == value,
                key = option.value,
            ) {
                close()
                select(option.value)
            }
        }
    }
}

@Composable
private fun ElicitationTextField(
    label: String,
    state: TextFieldState,
    format: ElicitationStringFormat?,
    enabled: Boolean,
    issue: String?,
    modifier: Modifier,
) {
    val keyboard =
        when (format) {
            ElicitationStringFormat.Email -> KeyboardType.Email
            ElicitationStringFormat.Uri -> KeyboardType.Uri
            else -> KeyboardType.Text
        }
    val hint =
        when (format) {
            ElicitationStringFormat.Date -> stringResource(UiR.string.browser_input_date_format)
            ElicitationStringFormat.DateTime ->
                stringResource(R.string.elicitation_date_time_format)
            else -> null
        }
    OkouOutlinedTextField(
        state = state,
        label = label,
        modifier = modifier,
        enabled = enabled,
        placeholder = hint?.let { { Text(it) } },
        supportingText = issue,
        isError = issue != null,
        // Allow all 2000 Unicode code points, including supplementary characters.
        inputTransformation = InputTransformation.maxLengthReject(ElicitationMaxTextLength * 2),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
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
            ElicitationIssueCode.Required -> UiR.string.okou_field_required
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
