package ai.okou.android.designsystem.components.selectionandinput

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.core.ui.R
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberSystemTimeFormatRevision
import android.text.format.DateFormat
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimeInputColors
import androidx.compose.material3.TimeInputDefaults
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerColors
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.TimePickerState
import androidx.compose.material3.isInputValid
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * A time of day: Material 3's time picker in the app's own dialog, following the system's 12 or
 * 24-hour clock. The dial gives way to typed fields where it does not fit: a narrow or short
 * window, and large text.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OkouTimePickerDialog(
    title: String,
    hour: Int,
    minute: Int,
    onDismiss: () -> Unit,
    onPick: (hour: Int, minute: Int) -> Unit,
    secure: Boolean = false,
) {
    val context = LocalContext.current
    val timeFormatRevision = rememberSystemTimeFormatRevision()
    val is24Hour = remember(context, timeFormatRevision) { DateFormat.is24HourFormat(context) }
    val window = currentWindowSizeDp()
    val fontScale = LocalDensity.current.fontScale
    val state = remember(is24Hour) { TimePickerState(hour, minute, is24Hour) }
    OkouConfirmationDialog(
        title = title,
        confirm = stringResource(R.string.okou_action_select),
        onDismiss = onDismiss,
        onConfirm = { onPick(state.hour, state.minute) },
        confirmEnabled = state.isInputValid,
        secure = secure,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val compact =
                maxWidth < 280.dp || isShortWindowHeight(window.height) || fontScale >= 1.5f
            if (compact) TimeInput(state, colors = okouTimeInputColors())
            else TimePicker(state, colors = okouTimePickerColors())
        }
    }
}

/**
 * The selection in ink, as iOS tints system pickers with its neutral accent: amber is kept for a
 * primary commit, and Material's tonal containers become neutral fills.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun okouTimePickerColors(): TimePickerColors {
    val colors = MaterialTheme.colorScheme
    return TimePickerDefaults.colors(
        selectorColor = colors.onSurface,
        clockDialSelectedContentColor = colors.surface,
        periodSelectorBorderColor = colors.outline,
        periodSelectorSelectedContainerColor = colors.secondaryContainer,
        periodSelectorSelectedContentColor = colors.onSurface,
        timeSelectorSelectedContainerColor = colors.secondaryContainer,
        timeSelectorSelectedContentColor = colors.onSurface,
        // Only the part being set carries the selected fill. Material gives the other a
        // neighbouring grey, which is the same colour in Okou's palette.
        timeSelectorContainerColor = Color.Transparent,
        periodSelectorContainerColor = Color.Transparent,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun okouTimeInputColors(): TimeInputColors {
    val colors = MaterialTheme.colorScheme
    return TimeInputDefaults.colors(
        periodSelectorBorderColor = colors.outline,
        periodSelectorSelectedContainerColor = colors.secondaryContainer,
        periodSelectorSelectedContentColor = colors.onSurface,
        periodSelectorContainerColor = Color.Transparent,
    )
}
