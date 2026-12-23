package ai.okou.android.chat

import ai.okou.android.OkouFieldCheckbox
import ai.okou.android.OkouFieldRadio
import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceIndicator
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * A multiple-choice field in a chat card. [indicator] follows the iOS card it mirrors: Material's
 * Checkbox by default, the iOS checkmark row where iOS draws a trailing check (a multi-select, a
 * Banking account), or Material's Switch where iOS draws a `Toggle` (a Browser checkbox field).
 */
@Composable
fun ConversationFieldCheckbox(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    indicator: OkouChoiceIndicator = OkouChoiceIndicator.Control,
    onChange: (Boolean) -> Unit,
) {
    if (indicator == OkouChoiceIndicator.Control) {
        OkouFieldCheckbox(
            label = label,
            checked = checked,
            enabled = enabled,
            modifier = modifier,
            supportingText = supportingText,
            onChange = onChange,
        )
    } else {
        OkouChoiceRow(
            label = label,
            selected = checked,
            enabled = enabled,
            onClick = { onChange(!checked) },
            modifier = modifier,
            supportingText = supportingText,
            multiple = true,
            indicator = indicator,
        )
    }
}

/**
 * A single-choice option in a chat card: Material's RadioButton by default, where iOS leads each
 * option with a circle (an elicitation), or the iOS checkmark row ([OkouChoiceIndicator.Checkmark])
 * where iOS draws a trailing check (a Browser radio group).
 */
@Composable
fun ConversationFieldRadio(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    indicator: OkouChoiceIndicator = OkouChoiceIndicator.Control,
    select: () -> Unit,
) {
    if (indicator == OkouChoiceIndicator.Checkmark) {
        OkouChoiceRow(
            label = label,
            selected = selected,
            enabled = enabled,
            onClick = select,
            modifier = modifier,
            indicator = OkouChoiceIndicator.Checkmark,
        )
    } else {
        OkouFieldRadio(
            label = label,
            selected = selected,
            enabled = enabled,
            modifier = modifier,
            select = select,
        )
    }
}

@Composable
fun ConversationFormSelect(
    label: String,
    value: String,
    enabled: Boolean,
    issue: String?,
    modifier: Modifier = Modifier,
    items: @Composable (close: () -> Unit) -> List<WorkspaceMenuItem>,
) {
    Box {
        SettingsMenuTrigger(
            enabled = enabled,
            menu = { expanded, close ->
                WorkspaceMenu(
                    expanded = expanded,
                    items = if (expanded) items(close) else emptyList(),
                    close = close,
                    showSelectedOnOpen = true,
                )
            },
        ) { trigger, open ->
            OkouOutlinedSelectionField(
                label = label,
                value = value,
                modifier = trigger.then(modifier).semantics { issue?.let { error(it) } },
                enabled = enabled,
                isError = issue != null,
                onClick = open,
            )
        }
    }
    OkouFormFieldSupport(
        issue,
        MaterialTheme.colorScheme.error,
        Modifier.padding(horizontal = 16.dp),
    )
}
