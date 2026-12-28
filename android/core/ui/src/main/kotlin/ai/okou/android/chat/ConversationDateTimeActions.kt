package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.selectionandinput.OkouTimePickerDialog
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerColors
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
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
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

private val isoDatePattern = Regex("([0-9]{4,9})-([0-9]{2})-([0-9]{2})")
private val isoTimePattern = Regex("([0-9]{2}):([0-9]{2})(?::([0-9]{2})(?:\\.([0-9]{1,3}))?)?")
const val IsoMillisPerDay = 86_400_000L
// Chromium caps HTML temporal inputs at ECMAScript's Date ceiling: 275760-09-13T00:00:00.000Z.
const val MaxIsoYear = 275_760
const val MaxIsoEpochMillis = 100_000_000L * IsoMillisPerDay

private enum class DateTimePickerKind {
    Date,
    Time,
}

fun isoCalendar(): GregorianCalendar =
    GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
        gregorianChange = Date(Long.MIN_VALUE)
        firstDayOfWeek = Calendar.MONDAY
        minimalDaysInFirstWeek = 4
        isLenient = false
        clear()
    }

fun isoDateMillis(value: String): Long? {
    val parts = isoDatePattern.matchEntire(value)?.groupValues ?: return null
    val year = parts[1].toInt().takeIf { it in 1..MaxIsoYear } ?: return null
    return try {
        val calendar = isoCalendar()
        calendar.set(year, parts[2].toInt() - 1, parts[3].toInt())
        calendar.timeInMillis.takeIf { it <= MaxIsoEpochMillis }
    } catch (_: IllegalArgumentException) {
        null
    }
}

fun isoDateFromMillis(millis: Long): String =
    isoCalendar()
        .apply { timeInMillis = millis }
        .run {
            String.format(
                Locale.ROOT,
                "%04d-%02d-%02d",
                get(Calendar.YEAR),
                get(Calendar.MONTH) + 1,
                get(Calendar.DAY_OF_MONTH),
            )
        }

data class IsoClockTime(
    val hour: Int,
    val minute: Int,
    val second: Int,
    val millis: Int,
) {
    val millisOfDay: Int
        get() = ((hour * 60 + minute) * 60 + second) * 1000 + millis

    fun canonical(): String = buildString {
        append(String.format(Locale.ROOT, "%02d:%02d", hour, minute))
        if (second != 0 || millis != 0) append(String.format(Locale.ROOT, ":%02d", second))
        if (millis != 0) append(String.format(Locale.ROOT, ".%03d", millis).trimEnd('0'))
    }
}

fun isoLocalTime(value: String): IsoClockTime? {
    val parts = isoTimePattern.matchEntire(value)?.groupValues ?: return null
    val hour = parts[1].toInt()
    val minute = parts[2].toInt()
    val second = parts[3].toIntOrNull() ?: 0
    if (hour > 23 || minute > 59 || second > 59) return null
    return IsoClockTime(hour, minute, second, parts[4].padEnd(3, '0').toInt())
}

@Composable
fun ConversationClearButton(enabled: Boolean, clear: () -> Unit) {
    OkouActionButton(
        label = stringResource(UiR.string.browser_input_clear),
        onClick = clear,
        enabled = enabled,
        treatment = OkouActionTreatment.Text,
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
    var picker by remember { mutableStateOf<DateTimePickerKind?>(null) }
    LaunchedEffect(enabled) { if (!enabled) picker = null }
    // Neutral outline controls (the web's outline button), not amber text: choosing a value is
    // not a commit.
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        if (date != null) {
            OkouActionButton(
                label = stringResource(UiR.string.browser_input_choose_date),
                onClick = { picker = DateTimePickerKind.Date },
                enabled = enabled,
                treatment = OkouActionTreatment.Outline,
            )
        }
        if (time != null) {
            OkouActionButton(
                label = stringResource(UiR.string.browser_input_choose_time),
                onClick = { picker = DateTimePickerKind.Time },
                enabled = enabled,
                treatment = OkouActionTreatment.Outline,
            )
        }
        if (clear != null) ConversationClearButton(enabled, clear)
    }
    val activated = LocalDestinationInteractive.current && rememberDestinationActivated()
    val resumed = rememberDestinationResumed()
    val properties =
        DialogProperties(
            dismissOnBackPress = resumed,
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        )
    when (picker.takeIf { enabled && activated }) {
        DateTimePickerKind.Date -> {
            val initialDate = date.orEmpty()
            val locale = LocalLocale.current.platformLocale
            val dateState =
                remember(locale) {
                    DatePickerState(
                        locale = locale,
                        initialSelectedDateMillis =
                            isoDateMillis(initialDate).takeIf {
                                initialDate.substringBefore('-').toIntOrNull() in
                                    DatePickerDefaults.YearRange
                            },
                    )
                }
            val dateColors = conversationDatePickerColors()
            DatePickerDialog(
                onDismissRequest = { picker = null },
                confirmButton = {
                    ConversationPickerConfirm(dateState.selectedDateMillis != null) {
                        dateState.selectedDateMillis?.let {
                            pickDate(isoDateFromMillis(it))
                            picker = null
                        }
                    }
                },
                dismissButton = { ConversationPickerCancel { picker = null } },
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
        DateTimePickerKind.Time -> {
            val initialTime = isoLocalTime(time.orEmpty())
            OkouTimePickerDialog(
                title = stringResource(UiR.string.browser_input_choose_time),
                hour = initialTime?.hour ?: 0,
                minute = initialTime?.minute ?: 0,
                onDismiss = { picker = null },
                onPick = { hour, minute ->
                    pickTime(IsoClockTime(hour, minute, 0, 0).canonical())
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
private fun conversationDatePickerColors(): DatePickerColors {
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
private fun ConversationPickerConfirm(enabled: Boolean, confirm: () -> Unit) {
    // The same dialog actions as the shared time picker.
    OkouActionButton(
        label = stringResource(UiR.string.browser_input_picker_confirm),
        onClick = confirm,
        modifier = Modifier.heightIn(min = OkouControl.minimumTarget),
        enabled = enabled,
        treatment = OkouActionTreatment.Text,
    )
}

@Composable
private fun ConversationPickerCancel(cancel: () -> Unit) {
    OkouActionButton(
        label = stringResource(UiR.string.settings_cancel),
        onClick = cancel,
        modifier = Modifier.heightIn(min = OkouControl.minimumTarget),
        treatment = OkouActionTreatment.Text,
    )
}
