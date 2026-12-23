package ai.okou.android.chat

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.selectionandinput.OkouValuePicker
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/**
 * iOS "Allow for" (`okouValuePicker()`): the grant's duration as a value picker. A single choice
 * that is already selected reads as a plain value with no chevron and no menu.
 */
@Composable
fun <T : Any> AccessDurationRow(
    options: List<T>,
    value: T,
    enabled: Boolean,
    label: (T) -> Int,
    contentPadding: PaddingValues = ListItemDefaults.ContentPadding,
    onSelect: (T) -> Unit,
) {
    val selected = value.takeIf { it in options }
    val hasChoices = options.size > 1 || selected == null
    OkouValuePicker(
        label = stringResource(R.string.access_duration),
        options = options,
        selected = selected,
        optionLabel = { stringResource(label(it)) },
        onSelect = onSelect,
        enabled = enabled && hasChoices,
        showIndicator = hasChoices,
        contentPadding = contentPadding,
    )
}
