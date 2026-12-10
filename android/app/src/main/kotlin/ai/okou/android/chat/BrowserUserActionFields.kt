package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant7Operation as FileOperation
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItem as Field
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.updateFocusOutline
import ai.okou.android.workspaceToolListItemShapes
import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldLabelPosition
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.role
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
) {
    val label =
        if (field.isRequired) stringResource(R.string.browser_input_required_label, field.label)
        else field.label
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (field.fieldKind) {
            FieldKind.SELECT ->
                BrowserSelect(field, label, edit as? BrowserFieldEdit.Select, enabled, change)
            FieldKind.CHECKBOX ->
                ConversationFieldCheckbox(
                    label,
                    (edit as? BrowserFieldEdit.Check)?.checked ?: field.control.checked == true,
                    enabled,
                ) {
                    change(BrowserFieldEdit.Check(it))
                }
            FieldKind.RADIO ->
                BrowserRadio(field, label, edit as? BrowserFieldEdit.Radio, enabled, change)
            FieldKind.FILE ->
                BrowserFileField(
                    field,
                    label,
                    edit as? BrowserFieldEdit.File,
                    enabled,
                    change,
                    pickFiles,
                    pickerUnavailable,
                )
            else ->
                if (text != null) {
                    val typedValue = text.text.toString()
                    val observedValue =
                        field.control.rangeValue ?: field.control.colorValue.orEmpty()
                    BrowserTextField(
                        field,
                        label,
                        text,
                        enabled,
                        invalid = invalid && (edit != null || typedValue != observedValue),
                    )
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
                Text(
                    it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserTextField(
    field: Field,
    label: String,
    state: TextFieldState,
    enabled: Boolean,
    invalid: Boolean,
) {
    val length =
        when (field.fieldKind) {
            FieldKind.RANGE -> 128
            FieldKind.COLOR -> 7
            else -> BrowserInputLengthLimit
        }
    val supporting: (@Composable () -> Unit)? =
        if (invalid) {
            { Text(stringResource(R.string.browser_input_field_invalid)) }
        } else null
    if (field.fieldKind == FieldKind.PASSWORD) {
        var reveal by remember { mutableStateOf(false) }
        LaunchedEffect(enabled) { if (!enabled) reveal = false }
        val shown = enabled && reveal
        OutlinedSecureTextField(
            state = state,
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            labelPosition = TextFieldLabelPosition.Above(),
            label = { Text(label) },
            inputTransformation = InputTransformation.maxLengthReject(length),
            textObfuscationMode =
                if (shown) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
            keyboardOptions =
                KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            isError = invalid,
            supportingText = supporting,
            trailingIcon = {
                IconButton(onClick = { reveal = !reveal }, enabled = enabled) {
                    Icon(
                        painterResource(
                            if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                        ),
                        stringResource(
                            if (shown) R.string.browser_input_hide_password
                            else R.string.browser_input_show_password,
                        ),
                    )
                }
            },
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
                InputType.DATE -> stringResource(R.string.browser_input_date_format)
                InputType.TIME -> stringResource(R.string.browser_input_time_format)
                InputType.DATETIME_LOCAL ->
                    stringResource(R.string.browser_input_date_format) +
                        "T" +
                        stringResource(R.string.browser_input_time_format)
                InputType.MONTH -> stringResource(R.string.browser_input_month_format)
                InputType.WEEK -> stringResource(R.string.browser_input_week_format)
                else -> null
            }
        OutlinedTextField(
            state = state,
            modifier =
                Modifier.fillMaxWidth()
                    .then(
                        if (otp) Modifier.semantics { contentType = ContentType.SmsOtpCode }
                        else Modifier,
                    ),
            enabled = enabled,
            labelPosition = TextFieldLabelPosition.Above(),
            label = { Text(label) },
            inputTransformation = InputTransformation.maxLengthReject(length),
            lineLimits =
                if (input == InputType.TEXTAREA) TextFieldLineLimits.MultiLine(maxHeightInLines = 5)
                else TextFieldLineLimits.SingleLine,
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = keyboard,
                    autoCorrectEnabled =
                        field.fieldKind == FieldKind.TEXT &&
                            (input == InputType.TEXT || input == InputType.TEXTAREA),
                ),
            isError = invalid,
            supportingText = supporting ?: format?.let { { Text(it) } },
        )
    }
}

@Composable
private fun BrowserSelect(
    field: Field,
    label: String,
    edit: BrowserFieldEdit.Select?,
    enabled: Boolean,
    change: (BrowserFieldEdit) -> Unit,
) {
    val options = field.control.options.orEmpty()
    val selected = edit?.indexes ?: options.filter { it.selected }.mapTo(linkedSetOf()) { it.index }
    Text(label, style = MaterialTheme.typography.titleSmall)
    if (field.control.multiple == true) {
        val enabledIndexes = options.filterNot { it.disabled }.mapTo(hashSetOf()) { it.index }
        for (option in options) {
            val checked = option.index in selected
            ConversationFieldCheckbox(
                browserOptionLabel(option.label),
                checked,
                enabled && !option.disabled && (!field.isRequired || !option.empty || checked),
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
        var expanded by remember { mutableStateOf(false) }
        LaunchedEffect(enabled) { if (!enabled) expanded = false }
        val visible = options.firstOrNull {
            it.index in selected && (!it.empty || !field.isRequired)
        }
        val hasSelectableOption = options.any { !it.disabled && (!field.isRequired || !it.empty) }
        Box {
            OutlinedButton({ expanded = true }, enabled = enabled && hasSelectableOption) {
                Text(
                    visible?.let { browserOptionLabel(it.label) }
                        ?: stringResource(R.string.browser_input_choose_option),
                )
            }
            if (enabled && expanded)
                WorkspaceMenu(
                    items =
                        options.map { option ->
                            WorkspaceMenuItem(
                                label = browserOptionLabel(option.label),
                                selected = option.index in selected,
                                enabled = !option.disabled && (!field.isRequired || !option.empty),
                                key = option.index,
                            ) {
                                expanded = false
                                change(BrowserFieldEdit.Select(setOf(option.index)))
                            }
                        },
                    close = { expanded = false },
                )
        }
        if (!field.isRequired && selected.isNotEmpty()) {
            BrowserClearButton(enabled) { change(BrowserFieldEdit.Select(emptySet())) }
        }
    }
    if (options.isEmpty()) Text(stringResource(R.string.browser_input_no_options))
}

@Composable
private fun browserOptionLabel(label: String): String = label.ifBlank {
    stringResource(R.string.browser_input_no_selection)
}

@Composable
private fun conversationSelectionRowColors() =
    ListItemDefaults.colors(
        containerColor = Color.Transparent,
        disabledContainerColor = Color.Transparent,
        selectedContainerColor = Color.Transparent,
        selectedContentColor = MaterialTheme.colorScheme.onSurface,
        selectedSupportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        selectedTrailingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )

@Composable
internal fun ConversationFieldCheckbox(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val rowShapes = workspaceToolListItemShapes()
    val focusColor = MaterialTheme.colorScheme.onSurface
    ListItem(
        checked = checked,
        onCheckedChange = onChange,
        modifier =
            Modifier.fillMaxWidth()
                .semantics { role = Role.Checkbox }
                .updateFocusOutline(rowShapes.focusedShape, focusColor, keyboardOnly = true),
        enabled = enabled,
        shapes = rowShapes,
        colors = conversationSelectionRowColors(),
        leadingContent = { Checkbox(checked, onCheckedChange = null, enabled = enabled) },
    ) {
        Text(label)
    }
}

@Composable
private fun BrowserRadio(
    field: Field,
    label: String,
    edit: BrowserFieldEdit.Radio?,
    enabled: Boolean,
    change: (BrowserFieldEdit) -> Unit,
) {
    val options = field.control.radioOptions.orEmpty()
    val current = edit?.index ?: field.selectedRadioIndex
    Text(label, style = MaterialTheme.typography.titleSmall)
    Column(Modifier.selectableGroup()) {
        for (option in options) {
            ConversationFieldRadio(
                browserOptionLabel(option.label),
                selected = current == option.index,
                enabled = enabled && !option.disabled,
            ) {
                change(BrowserFieldEdit.Radio(option.index))
            }
        }
    }
    if (options.isEmpty()) Text(stringResource(R.string.browser_input_no_options))
    if (!field.isRequired && current != -1L && options.none { it.selected && it.disabled }) {
        BrowserClearButton(enabled) { change(BrowserFieldEdit.Radio(-1)) }
    }
}

@Composable
internal fun ConversationFieldRadio(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    select: () -> Unit,
) {
    val rowShapes = workspaceToolListItemShapes()
    ListItem(
        selected = selected,
        onClick = select,
        modifier =
            Modifier.fillMaxWidth()
                .semantics { role = Role.RadioButton }
                .updateFocusOutline(
                    rowShapes.focusedShape,
                    MaterialTheme.colorScheme.onSurface,
                    keyboardOnly = true,
                ),
        enabled = enabled,
        shapes = rowShapes,
        colors = conversationSelectionRowColors(),
        leadingContent = { RadioButton(selected, onClick = null, enabled = enabled) },
    ) {
        Text(label)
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
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (swatch in browserSwatches) {
            val description = stringResource(R.string.browser_input_color_choice, swatch)
            IconToggleButton(
                checked = value == swatch,
                onCheckedChange = {
                    state.setTextAndPlaceCursorAtEnd(swatch)
                    change(BrowserFieldEdit.Text(swatch))
                },
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = description },
            ) {
                BrowserSwatch(swatch)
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
private fun BrowserSwatch(hex: String) {
    Box(
        Modifier.size(24.dp)
            .background(MaterialTheme.colorScheme.outline, CircleShape)
            .padding(1.dp)
            .background(Color(0xff000000 or hex.drop(1).toLong(16)), CircleShape),
    )
}

@Composable
private fun BrowserConfirmCurrent(enabled: Boolean, confirm: () -> Unit) {
    TextButton(confirm, enabled = enabled) {
        Text(stringResource(R.string.browser_input_confirm_current))
    }
}

@Composable
internal fun BrowserClearButton(enabled: Boolean, clear: () -> Unit) {
    TextButton(clear, enabled = enabled) { Text(stringResource(R.string.browser_input_clear)) }
}

@Composable
private fun BrowserFileField(
    field: Field,
    label: String,
    edit: BrowserFieldEdit.File?,
    enabled: Boolean,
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
            R.string.browser_input_file_limits,
            if (allowMultiple) BrowserFileCountLimit else 1,
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (shown.isEmpty()) Text(stringResource(R.string.browser_input_no_files))
    else for (name in shown) Text(name, style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = {
                val types = browserPickerMimeTypes(field.control.accept)
                try {
                    if (allowMultiple) multiple.launch(types) else single.launch(types)
                } catch (_: ActivityNotFoundException) {
                    pickerUnavailable()
                }
            },
            enabled = enabled,
        ) {
            Text(
                stringResource(
                    if (allowMultiple) R.string.browser_input_choose_files
                    else R.string.browser_input_choose_file,
                ),
            )
        }
        if (observed.isNotEmpty() && edit != null && edit.operation != FileOperation.KEEP) {
            TextButton({ change(BrowserFieldEdit.File(FileOperation.KEEP)) }, enabled = enabled) {
                Text(stringResource(R.string.browser_input_keep_files))
            }
        }
        if (!field.isRequired && shown.isNotEmpty()) {
            BrowserClearButton(enabled) { change(BrowserFieldEdit.File(FileOperation.CLEAR)) }
        }
    }
}
