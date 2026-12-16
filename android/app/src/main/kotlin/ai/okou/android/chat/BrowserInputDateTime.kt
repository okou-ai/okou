package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItem as Field
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerState
import androidx.compose.material3.isInputValid
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

private enum class BrowserPicker {
    Date,
    Time,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserDateTimeActions(
    field: Field,
    text: TextFieldState,
    enabled: Boolean,
    secure: Boolean,
    change: (String) -> Unit,
) {
    val type = field.control.inputType
    val combined = type == InputType.DATETIME_LOCAL
    val current = text.text.toString()
    fun update(value: String) {
        text.setTextAndPlaceCursorAtEnd(value)
        change(value)
    }
    ConversationDateTimeActions(
        date = current.substringBefore('T').takeIf { type == InputType.DATE || combined },
        time =
            (if (combined) current.substringAfter('T', "") else current).takeIf {
                type == InputType.TIME || combined
            },
        enabled = enabled,
        secure = secure,
        clear = if (!field.isRequired && current.isNotEmpty()) ({ update("") }) else null,
        pickDate = { date ->
            update(if (combined) date + "T" + current.substringAfter('T', "") else date)
        },
        pickTime = { time ->
            val date =
                current.substringBefore('T').takeIf { browserDateMillis(it) != null }.orEmpty()
            update(if (combined) date + "T" + time else time)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationDateTimeActions(
    date: String?,
    time: String?,
    enabled: Boolean,
    secure: Boolean = false,
    clear: (() -> Unit)?,
    pickDate: (String) -> Unit,
    pickTime: (String) -> Unit,
) {
    var picker by remember { mutableStateOf<BrowserPicker?>(null) }
    LaunchedEffect(enabled) { if (!enabled) picker = null }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (date != null) {
            TextButton({ picker = BrowserPicker.Date }, enabled = enabled) {
                Text(stringResource(R.string.browser_input_choose_date))
            }
        }
        if (time != null) {
            TextButton({ picker = BrowserPicker.Time }, enabled = enabled) {
                Text(stringResource(R.string.browser_input_choose_time))
            }
        }
        if (clear != null) BrowserClearButton(enabled, clear)
    }
    val activated = LocalDestinationInteractive.current && rememberDestinationActivated()
    val resumed = rememberDestinationResumed()
    val properties =
        DialogProperties(
            dismissOnBackPress = resumed,
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        )
    when (picker.takeIf { enabled && activated }) {
        BrowserPicker.Date -> {
            val initialDate = date.orEmpty()
            val locale = LocalLocale.current.platformLocale
            val dateState =
                remember(locale) {
                    DatePickerState(
                        locale = locale,
                        initialSelectedDateMillis =
                            browserDateMillis(initialDate).takeIf {
                                initialDate.substringBefore('-').toIntOrNull() in
                                    DatePickerDefaults.YearRange
                            },
                    )
                }
            DatePickerDialog(
                onDismissRequest = { picker = null },
                confirmButton = {
                    BrowserPickerConfirm(dateState.selectedDateMillis != null) {
                        dateState.selectedDateMillis?.let {
                            pickDate(browserDateFromMillis(it))
                            picker = null
                        }
                    }
                },
                dismissButton = { BrowserPickerCancel { picker = null } },
                properties = properties,
            ) {
                DatePicker(
                    state = dateState,
                    title = null,
                    headline = null,
                    showModeToggle = false,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            }
        }
        BrowserPicker.Time -> {
            val initialTime = browserLocalTime(time.orEmpty())
            val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
            val window = currentWindowSizeDp()
            val compact =
                window.width < 360 ||
                    isShortWindowHeight(window.height) ||
                    LocalDensity.current.fontScale >= 1.5f
            val timeState =
                remember(is24Hour) {
                    TimePickerState(initialTime?.hour ?: 0, initialTime?.minute ?: 0, is24Hour)
                }
            AlertDialog(
                onDismissRequest = { picker = null },
                confirmButton = {
                    BrowserPickerConfirm(timeState.isInputValid) {
                        pickTime(
                            BrowserClockTime(timeState.hour, timeState.minute, 0, 0).canonical(),
                        )
                        picker = null
                    }
                },
                dismissButton = { BrowserPickerCancel { picker = null } },
                title = { Text(stringResource(R.string.browser_input_choose_time)) },
                text = {
                    val scroll = Modifier.verticalScroll(rememberScrollState())
                    if (compact) TimeInput(timeState, scroll) else TimePicker(timeState, scroll)
                },
                properties = properties,
            )
        }
        null -> Unit
    }
}

@Composable
private fun BrowserPickerConfirm(enabled: Boolean, confirm: () -> Unit) {
    TextButton(confirm, enabled = enabled) {
        Text(stringResource(R.string.browser_input_picker_confirm))
    }
}

@Composable
private fun BrowserPickerCancel(cancel: () -> Unit) {
    TextButton(cancel) { Text(stringResource(UiR.string.settings_cancel)) }
}
