package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouOutlinedSecureTextField
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.chat.BrowserUserActionField as Field
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionFileOperation as FileOperation
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceIndicator
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.okouAnimateContentSize
import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
internal fun BrowserInputField(
    field: Field,
    edit: BrowserFieldEdit?,
    text: TextFieldState?,
    enabled: Boolean,
    invalid: Boolean,
    secure: Boolean,
    change: (BrowserFieldEdit) -> Unit,
    pickFiles: (List<Uri>) -> Unit,
    pickerUnavailable: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
) {
    val label =
        if (field.isRequired) stringResource(UiR.string.browser_input_required_label, field.label)
        else field.label
    val issue = if (invalid) stringResource(BrowserR.string.browser_input_field_invalid) else null
    val dropdown = field.fieldKind == FieldKind.SELECT && field.control.multiple != true
    val inlineSupport = text == null && !dropdown
    val inlineIssue = issue.takeIf { inlineSupport }
    val focusModifier = focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier
    val hasInnerFocusTarget =
        when (field.fieldKind) {
            FieldKind.SELECT -> {
                val options = field.control.options.orEmpty()
                if (field.control.multiple == true) {
                    val selected =
                        (edit as? BrowserFieldEdit.Select)?.indexes
                            ?: options.filter { it.selected }.mapTo(hashSetOf()) { it.index }
                    options.any {
                        !it.disabled && (!field.isRequired || !it.empty || it.index in selected)
                    }
                } else {
                    options.any { !it.disabled && (!field.isRequired || !it.empty) }
                }
            }
            FieldKind.CHECKBOX -> true
            FieldKind.RADIO -> field.control.radioOptions.orEmpty().any { !it.disabled }
            FieldKind.FILE -> true
            else -> text != null
        }
    val containerFocus =
        if (!hasInnerFocusTarget && focusRequester != null) {
            focusModifier.focusable()
        } else {
            Modifier
        }
    Column(
        modifier.then(containerFocus).okouAnimateContentSize(enabled = inlineSupport).semantics {
            inlineIssue?.let { error(it) }
        },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (field.fieldKind) {
            FieldKind.SELECT ->
                BrowserSelect(
                    field,
                    label,
                    edit as? BrowserFieldEdit.Select,
                    enabled,
                    issue,
                    if (hasInnerFocusTarget) focusModifier else Modifier,
                    change,
                )
            FieldKind.CHECKBOX ->
                ConversationFieldCheckbox(
                    label,
                    (edit as? BrowserFieldEdit.Check)?.checked ?: field.control.checked == true,
                    enabled,
                    modifier = focusModifier,
                    indicator = OkouChoiceIndicator.Switch,
                ) {
                    change(BrowserFieldEdit.Check(it))
                }
            FieldKind.RADIO ->
                BrowserRadio(
                    field,
                    label,
                    edit as? BrowserFieldEdit.Radio,
                    enabled,
                    if (hasInnerFocusTarget) focusModifier else Modifier,
                    change,
                )
            FieldKind.FILE ->
                BrowserFileField(
                    field,
                    label,
                    edit as? BrowserFieldEdit.File,
                    enabled,
                    focusModifier,
                    change,
                    pickFiles,
                    pickerUnavailable,
                )
            else ->
                if (text != null) {
                    val typedValue = text.text.toString()
                    BrowserTextField(field, label, text, enabled, issue, focusModifier)
                    when (field.fieldKind) {
                        FieldKind.DATE_TIME ->
                            BrowserDateTimeActions(field, text, enabled, secure) {
                                change(BrowserFieldEdit.Text(it))
                            }
                        FieldKind.RANGE ->
                            BrowserRangeControls(field, text, enabled, edit == null, change)
                        FieldKind.COLOR ->
                            BrowserColorControls(field, text, enabled, edit == null, change)
                        FieldKind.NUMBER ->
                            if (!field.isRequired && typedValue.isNotEmpty()) {
                                BrowserClearButton(enabled) {
                                    text.setTextAndPlaceCursorAtEnd("")
                                    change(BrowserFieldEdit.Text(""))
                                }
                            }
                        else -> Unit
                    }
                }
        }
        field.description
            ?.takeIf { it.isNotBlank() }
            ?.let {
                // A control's explanation reads as an iOS section note: footnote, muted.
                Text(
                    it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        if (inlineIssue != null) {
            OkouFormFieldSupport(inlineIssue, MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun BrowserTextField(
    field: Field,
    label: String,
    state: TextFieldState,
    enabled: Boolean,
    issue: String?,
    modifier: Modifier,
) {
    val length =
        when (field.fieldKind) {
            FieldKind.RANGE -> 128
            FieldKind.COLOR -> 7
            else -> BrowserInputLengthLimit
        }
    if (field.fieldKind == FieldKind.PASSWORD) {
        var reveal by remember { mutableStateOf(false) }
        LaunchedEffect(enabled) { if (!enabled) reveal = false }
        val shown = enabled && reveal
        OkouOutlinedSecureTextField(
            state = state,
            label = label,
            modifier = modifier,
            enabled = enabled,
            trailingIcon = {
                IconButton(onClick = { reveal = !reveal }, enabled = enabled) {
                    Icon(
                        painterResource(
                            if (shown) UiR.drawable.okou_ic_visibility_off
                            else UiR.drawable.okou_ic_visibility,
                        ),
                        stringResource(
                            if (shown) UiR.string.browser_input_hide_password
                            else UiR.string.browser_input_show_password,
                        ),
                    )
                }
            },
            supportingText = issue,
            isError = issue != null,
            inputTransformation = InputTransformation.maxLengthReject(length),
            textObfuscationMode =
                if (shown) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
            keyboardOptions =
                KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        )
    } else {
        val otp = field.fieldKind == FieldKind.ONE_TIME_CODE
        val input = field.control.inputType
        val keyboard =
            when (input) {
                InputType.EMAIL -> KeyboardType.Email
                InputType.TEL -> KeyboardType.Phone
                InputType.URL -> KeyboardType.Uri
                // Text keyboards let users enter minus signs and scientific notation in HTML
                // numbers.
                else -> KeyboardType.Text
            }
        val format =
            when (input) {
                InputType.DATE -> stringResource(BrowserR.string.browser_input_date_format)
                InputType.TIME -> stringResource(BrowserR.string.browser_input_time_format)
                InputType.DATETIME_LOCAL ->
                    stringResource(BrowserR.string.browser_input_date_format) +
                        "T" +
                        stringResource(BrowserR.string.browser_input_time_format)
                InputType.MONTH -> stringResource(BrowserR.string.browser_input_month_format)
                InputType.WEEK -> stringResource(BrowserR.string.browser_input_week_format)
                else -> null
            }
        OkouOutlinedTextField(
            state = state,
            label = label,
            modifier =
                modifier.then(
                    if (otp) Modifier.semantics { contentType = ContentType.SmsOtpCode }
                    else Modifier,
                ),
            enabled = enabled,
            placeholder = format?.let { { Text(it) } },
            supportingText = issue,
            isError = issue != null,
            inputTransformation = InputTransformation.maxLengthReject(length),
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = keyboard,
                    autoCorrectEnabled =
                        field.fieldKind == FieldKind.TEXT &&
                            (input == InputType.TEXT || input == InputType.TEXTAREA),
                ),
            lineLimits =
                if (input == InputType.TEXTAREA) TextFieldLineLimits.MultiLine(maxHeightInLines = 5)
                else TextFieldLineLimits.SingleLine,
            minInputHeight = if (input == InputType.TEXTAREA) 112.dp else 56.dp,
        )
    }
}

@Composable
private fun BrowserSelect(
    field: Field,
    label: String,
    edit: BrowserFieldEdit.Select?,
    enabled: Boolean,
    issue: String?,
    modifier: Modifier,
    change: (BrowserFieldEdit) -> Unit,
) {
    val options = field.control.options.orEmpty()
    val selected = edit?.indexes ?: options.filter { it.selected }.mapTo(linkedSetOf()) { it.index }
    if (field.control.multiple == true) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        val enabledIndexes = options.filterNot { it.disabled }.mapTo(hashSetOf()) { it.index }
        val focusIndex =
            options
                .firstOrNull {
                    !it.disabled && (!field.isRequired || !it.empty || it.index in selected)
                }
                ?.index
        for (option in options) {
            val checked = option.index in selected
            ConversationFieldCheckbox(
                browserOptionLabel(option.label),
                checked,
                enabled && !option.disabled && (!field.isRequired || !option.empty || checked),
                modifier = if (option.index == focusIndex) modifier else Modifier,
                indicator = OkouChoiceIndicator.Checkmark,
            ) {
                val mutableSelected =
                    selected.filterTo(linkedSetOf()) { idx -> idx in enabledIndexes }
                change(
                    BrowserFieldEdit.Select(
                        if (it) mutableSelected + option.index else mutableSelected - option.index,
                    ),
                )
            }
        }
    } else {
        val visible = options.firstOrNull {
            it.index in selected && (!it.empty || !field.isRequired)
        }
        val hasSelectableOption = options.any { !it.disabled && (!field.isRequired || !it.empty) }
        ConversationFormSelect(
            label = label,
            value =
                visible?.let { browserOptionLabel(it.label) }
                    ?: stringResource(BrowserR.string.browser_input_choose_option),
            enabled = enabled && hasSelectableOption,
            issue = issue,
            modifier = modifier,
        ) { close ->
            options.map { option ->
                WorkspaceMenuItem(
                    label = browserOptionLabel(option.label),
                    selected = option.index in selected,
                    enabled = !option.disabled && (!field.isRequired || !option.empty),
                    key = option.index,
                ) {
                    close()
                    change(BrowserFieldEdit.Select(setOf(option.index)))
                }
            }
        }
        if (!field.isRequired && selected.isNotEmpty()) {
            BrowserClearButton(enabled) { change(BrowserFieldEdit.Select(emptySet())) }
        }
    }
    if (options.isEmpty())
        Text(
            stringResource(BrowserR.string.browser_input_no_options),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
}

@Composable
private fun browserOptionLabel(label: String): String = label.ifBlank {
    stringResource(BrowserR.string.browser_input_no_selection)
}

@Composable
private fun BrowserRadio(
    field: Field,
    label: String,
    edit: BrowserFieldEdit.Radio?,
    enabled: Boolean,
    modifier: Modifier,
    change: (BrowserFieldEdit) -> Unit,
) {
    val options = field.control.radioOptions.orEmpty()
    val current = edit?.index ?: field.selectedRadioIndex
    val focusIndex =
        options.firstOrNull { it.index == current && !it.disabled }?.index
            ?: options.firstOrNull { !it.disabled }?.index
    Text(label, style = MaterialTheme.typography.titleSmall)
    Column(Modifier.selectableGroup()) {
        for (option in options) {
            ConversationFieldRadio(
                browserOptionLabel(option.label),
                selected = current == option.index,
                enabled = enabled && !option.disabled,
                modifier = if (option.index == focusIndex) modifier else Modifier,
                indicator = OkouChoiceIndicator.Checkmark,
            ) {
                change(BrowserFieldEdit.Radio(option.index))
            }
        }
    }
    if (options.isEmpty())
        Text(
            stringResource(BrowserR.string.browser_input_no_options),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    if (!field.isRequired && current != -1L && options.none { it.selected && it.disabled }) {
        BrowserClearButton(enabled) { change(BrowserFieldEdit.Radio(-1)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserRangeControls(
    field: Field,
    state: TextFieldState,
    enabled: Boolean,
    untouched: Boolean,
    change: (BrowserFieldEdit) -> Unit,
) {
    val current = field.control.rangeValue ?: return
    val range = remember(field.control) { BrowserRange(field.control) }
    val fraction = range.fraction(state.text.toString().ifEmpty { current })
    val slider = remember(range) { SliderState(value = fraction) }
    SideEffect { slider.value = fraction }
    Slider(
        state = slider,
        onValueChange = {
            val value = range.at(it)
            state.setTextAndPlaceCursorAtEnd(value)
            change(BrowserFieldEdit.Text(value))
        },
        enabled = enabled,
        modifier = Modifier.semantics { contentDescription = field.label },
    )
    if (field.isRequired && untouched)
        BrowserConfirmCurrent(enabled) { change(BrowserFieldEdit.Text(current)) }
}

private val browserSwatches =
    listOf("#000000", "#ffffff", "#df263f", "#f68b25", "#f5cd28", "#348b4f", "#2367d2", "#8949bd")

@Composable
private fun BrowserColorControls(
    field: Field,
    state: TextFieldState,
    enabled: Boolean,
    untouched: Boolean,
    change: (BrowserFieldEdit) -> Unit,
) {
    val current = field.control.colorValue ?: return
    val value = state.text.toString().lowercase(Locale.ROOT)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (swatch in browserSwatches) {
            val description = stringResource(BrowserR.string.browser_input_color_choice, swatch)
            IconToggleButton(
                checked = value == swatch,
                onCheckedChange = {
                    state.setTextAndPlaceCursorAtEnd(swatch)
                    change(BrowserFieldEdit.Text(swatch))
                },
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = description },
            ) {
                BrowserSwatch(swatch, selected = value == swatch)
            }
        }
    }
    if (browserColor.matches(value)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BrowserSwatch(value)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (field.isRequired && untouched)
        BrowserConfirmCurrent(enabled) { change(BrowserFieldEdit.Text(current)) }
}

@Composable
private fun BrowserSwatch(hex: String, selected: Boolean = false) {
    val fill = Color(0xff000000 or hex.drop(1).toLong(16))
    Box(
        Modifier.size(OkouIconSize.large)
            .background(MaterialTheme.colorScheme.outline, CircleShape)
            .padding(OkouSpace.one)
            .background(fill, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            val luminance = fill.luminance() + 0.05f
            Icon(
                painterResource(UiR.drawable.okou_ic_check),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.toolbarMark),
                tint = if (luminance / 0.05f >= 1.05f / luminance) Color.Black else Color.White,
            )
        }
    }
}

@Composable
private fun BrowserConfirmCurrent(enabled: Boolean, confirm: () -> Unit) {
    OkouActionButton(
        label = stringResource(BrowserR.string.browser_input_confirm_current),
        onClick = confirm,
        enabled = enabled,
        treatment = OkouActionTreatment.Text,
    )
}

@Composable
fun BrowserClearButton(enabled: Boolean, clear: () -> Unit) {
    OkouActionButton(
        label = stringResource(BrowserR.string.browser_input_clear),
        onClick = clear,
        enabled = enabled,
        treatment = OkouActionTreatment.Text,
    )
}

@Composable
private fun BrowserFileField(
    field: Field,
    label: String,
    edit: BrowserFieldEdit.File?,
    enabled: Boolean,
    modifier: Modifier,
    change: (BrowserFieldEdit) -> Unit,
    pickFiles: (List<Uri>) -> Unit,
    pickerUnavailable: () -> Unit,
) {
    val single =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) pickFiles(listOf(uri))
        }
    val multiple =
        rememberLauncherForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments(),
            pickFiles,
        )
    val allowMultiple = field.control.multiple == true
    val observed = field.control.files.orEmpty()
    val shown =
        when (edit?.operation) {
            FileOperation.REPLACE -> edit.files.map { it.name }
            FileOperation.CLEAR -> emptyList()
            else -> observed.map { it.name }
        }
    Text(label, style = MaterialTheme.typography.titleSmall)
    Text(
        stringResource(
            BrowserR.string.browser_input_file_limits,
            if (allowMultiple) BrowserFileCountLimit else 1,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (shown.isEmpty())
        Text(
            stringResource(BrowserR.string.browser_input_no_files),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    else for (name in shown) Text(name, style = MaterialTheme.typography.bodyMedium)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OkouActionButton(
            label =
                stringResource(
                    if (allowMultiple) BrowserR.string.browser_input_choose_files
                    else BrowserR.string.browser_input_choose_file,
                ),
            onClick = {
                val types = browserPickerMimeTypes(field.control.accept)
                try {
                    if (allowMultiple) multiple.launch(types) else single.launch(types)
                } catch (_: ActivityNotFoundException) {
                    pickerUnavailable()
                }
            },
            modifier = modifier,
            enabled = enabled,
            treatment = OkouActionTreatment.Outline,
        )
        if (observed.isNotEmpty() && edit != null && edit.operation != FileOperation.KEEP) {
            OkouActionButton(
                label = stringResource(BrowserR.string.browser_input_keep_files),
                onClick = { change(BrowserFieldEdit.File(FileOperation.KEEP)) },
                enabled = enabled,
                treatment = OkouActionTreatment.Text,
            )
        }
        if (!field.isRequired && shown.isNotEmpty()) {
            BrowserClearButton(enabled) { change(BrowserFieldEdit.File(FileOperation.CLEAR)) }
        }
    }
}
