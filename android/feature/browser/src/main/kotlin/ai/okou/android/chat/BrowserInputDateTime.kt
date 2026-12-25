package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.chat.BrowserUserActionField as Field
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.selectionandinput.OkouTimePickerDialog
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerColors
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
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
    val (currentDate, currentTime) =
        if (combined) splitBrowserDateTime(current) else current to current
    fun update(value: String) {
        text.setTextAndPlaceCursorAtEnd(value)
        change(value)
    }
    ConversationDateTimeActions(
        date = currentDate.takeIf { type == InputType.DATE || combined },
        time = currentTime.takeIf { type == InputType.TIME || combined },
        enabled = enabled,
        secure = secure,
        clear = if (!field.isRequired && current.isNotEmpty()) ({ update("") }) else null,
        pickDate = { date ->
            val time = currentTime.takeIf { browserLocalTime(it) != null }.orEmpty()
            update(if (combined) date + "T" + time else date)
        },
        pickTime = { time ->
            val date = currentDate.takeIf { browserDateMillis(it) != null }.orEmpty()
            update(if (combined) date + "T" + time else time)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationDateTimeActions(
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
    // Neutral outline controls (the web's outline button), not amber text: choosing a value is
    // not a commit.
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        if (date != null) {
            OkouActionButton(
                label = stringResource(BrowserR.string.browser_input_choose_date),
                onClick = { picker = BrowserPicker.Date },
                enabled = enabled,
                treatment = OkouActionTreatment.Outline,
            )
        }
        if (time != null) {
            OkouActionButton(
                label = stringResource(BrowserR.string.browser_input_choose_time),
                onClick = { picker = BrowserPicker.Time },
                enabled = enabled,
                treatment = OkouActionTreatment.Outline,
            )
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
            val dateColors = browserDatePickerColors()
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
                colors = dateColors,
            ) {
                DatePicker(
                    state = dateState,
                    title = null,
                    headline = null,
                    showModeToggle = false,
                    colors = dateColors,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            }
        }
        BrowserPicker.Time -> {
            val initialTime = browserLocalTime(time.orEmpty())
            OkouTimePickerDialog(
                title = stringResource(BrowserR.string.browser_input_choose_time),
                hour = initialTime?.hour ?: 0,
                minute = initialTime?.minute ?: 0,
                onDismiss = { picker = null },
                onPick = { hour, minute ->
                    pickTime(BrowserClockTime(hour, minute, 0, 0).canonical())
                    picker = null
                },
                secure = secure,
            )
        }
        null -> Unit
    }
}

/**
 * The picker's selection in ink, as iOS tints system pickers with its neutral accent: amber is kept
 * for a primary commit, and Material's tonal (amber or blue) containers become neutral fills.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun browserDatePickerColors(): DatePickerColors {
    val colors = MaterialTheme.colorScheme
    return DatePickerDefaults.colors(
        selectedDayContainerColor = colors.onSurface,
        selectedDayContentColor = colors.surface,
        todayDateBorderColor = colors.onSurface,
        todayContentColor = colors.onSurface,
        selectedYearContainerColor = colors.onSurface,
        selectedYearContentColor = colors.surface,
        currentYearContentColor = colors.onSurface,
    )
}

@Composable
private fun BrowserPickerConfirm(enabled: Boolean, confirm: () -> Unit) {
    // The same dialog actions as the shared time picker.
    OkouActionButton(
        label = stringResource(BrowserR.string.browser_input_picker_confirm),
        onClick = confirm,
        modifier = Modifier.heightIn(min = OkouControl.minimumTarget),
        enabled = enabled,
        treatment = OkouActionTreatment.Text,
    )
}

@Composable
private fun BrowserPickerCancel(cancel: () -> Unit) {
    OkouActionButton(
        label = stringResource(UiR.string.settings_cancel),
        onClick = cancel,
        modifier = Modifier.heightIn(min = OkouControl.minimumTarget),
        treatment = OkouActionTreatment.Text,
    )
}
