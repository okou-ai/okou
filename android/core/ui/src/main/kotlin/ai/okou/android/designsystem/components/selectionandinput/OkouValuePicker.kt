package ai.okou.android.designsystem.components.selectionandinput

import ai.okou.android.SettingsMenuFocus
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberSettingsMenuFocus
import ai.okou.android.settingsRowClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * iOS `okouValuePicker()` (Thinking effort, Appearance, Allow for …) on Android: a row whose
 * current value sits at its trailing edge and opens Material's DropdownMenu (`WorkspaceMenu`, the
 * selected option checked); iOS's ⌃⌄ pop-up becomes Android's chevron-down menu. The label stays
 * the text colour; the value and its chevron are `trailingValue`, a step lighter, as the system
 * Settings app draws them; both are Body (`bodyLarge`).
 */
object OkouValuePickerDefaults {
    val MinHeight: Dp = OkouControl.groupedRow
    val IndicatorSize: Dp = OkouIconSize.inline
    val ValueMaxWidth: Dp = 200.dp
    val ContentPadding: PaddingValues
        get() = ListItemDefaults.ContentPadding
}

private const val DisabledAlpha = 0.38f

/** The picker's row alone, for a trigger whose menu or sheet the caller owns. */
@Composable
fun OkouValuePickerRow(
    label: String,
    value: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    showIndicator: Boolean = true,
    contentPadding: PaddingValues = OkouValuePickerDefaults.ContentPadding,
) {
    val labelColor =
        if (enabled) LocalContentColor.current
        else MaterialTheme.colorScheme.onSurface.copy(alpha = DisabledAlpha)
    val valueColor =
        if (enabled) LocalOkouColors.current.trailingValue
        else MaterialTheme.colorScheme.onSurface.copy(alpha = DisabledAlpha)
    val style = MaterialTheme.typography.bodyLarge
    Row(
        modifier
            .fillMaxWidth()
            .settingsRowClickable(enabled, onClick)
            .heightIn(min = OkouValuePickerDefaults.MinHeight)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
    ) {
        Text(label, Modifier.weight(1f), color = labelColor, style = style)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        ) {
            if (value != null) {
                Text(
                    value,
                    Modifier.widthIn(max = OkouValuePickerDefaults.ValueMaxWidth)
                        .then(if (value.isEmpty()) Modifier.clearAndSetSemantics {} else Modifier),
                    color = valueColor,
                    style = style,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showIndicator) {
                Icon(
                    painterResource(R.drawable.okou_ic_expand_more),
                    contentDescription = null,
                    modifier = Modifier.size(OkouValuePickerDefaults.IndicatorSize),
                    tint = valueColor,
                )
            }
        }
    }
}

/**
 * The full value picker: [OkouValuePickerRow] opening a menu of [options] with [selected] checked.
 * Focus returns to the row when the menu closes.
 */
@Composable
fun <T : Any> OkouValuePicker(
    label: String,
    options: List<T>,
    selected: T?,
    optionLabel: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    showIndicator: Boolean = true,
    contentPadding: PaddingValues = OkouValuePickerDefaults.ContentPadding,
    focusState: SettingsMenuFocus = rememberSettingsMenuFocus(),
) {
    val current = selected?.let { optionLabel(it) }
    Box {
        SettingsMenuTrigger(
            enabled = enabled,
            focusState = focusState,
            menu = { expanded, close ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        if (!expanded) emptyList()
                        else
                            options.map { option ->
                                WorkspaceMenuItem(
                                    optionLabel(option),
                                    selected = option == selected,
                                    key = option,
                                ) {
                                    close()
                                    onSelect(option)
                                }
                            },
                    close = close,
                    showSelectedOnOpen = true,
                )
            },
        ) { trigger, open ->
            OkouValuePickerRow(
                label = label,
                value = current,
                onClick = open,
                modifier = trigger.then(modifier),
                enabled = enabled,
                showIndicator = showIndicator,
                contentPadding = contentPadding,
            )
        }
    }
}
