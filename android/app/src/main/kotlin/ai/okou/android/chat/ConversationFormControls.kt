package ai.okou.android.chat

import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.updateFocusOutline
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun ConversationFieldCheckbox(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    onChange: (Boolean) -> Unit,
) {
    ConversationFieldChoiceRow(
        label,
        checked,
        enabled,
        modifier = modifier,
        supportingText = supportingText,
        onChange = onChange,
    )
}

@Composable
internal fun ConversationFieldRadio(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    select: () -> Unit,
) {
    ConversationFieldChoiceRow(
        label,
        selected,
        enabled,
        modifier = modifier,
        onChange = null,
        select = select,
    )
}

@Composable
private fun ConversationFieldChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    onChange: ((Boolean) -> Unit)?,
    select: () -> Unit = {},
) {
    val shape = RoundedCornerShape(12.dp)
    val shapes =
        ListItemDefaults.shapes(
            shape = shape,
            selectedShape = shape,
            focusedShape = shape,
            pressedShape = shape,
            hoveredShape = shape,
            draggedShape = shape,
        )
    val colors = MaterialTheme.colorScheme
    val rowColors =
        ListItemDefaults.colors(
            containerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
            selectedContainerColor = Color.Transparent,
            selectedContentColor = colors.onSurface,
            selectedSupportingContentColor = colors.onSurfaceVariant,
        )
    val rowModifier =
        modifier.fillMaxWidth().updateFocusOutline(shape, colors.onSurface, keyboardOnly = true)
    if (onChange != null) {
        ListItem(
            checked = selected,
            onCheckedChange = onChange,
            modifier = rowModifier,
            enabled = enabled,
            shapes = shapes,
            colors = rowColors,
            leadingContent = { Checkbox(selected, onCheckedChange = null, enabled = enabled) },
            supportingContent = supportingText?.let { { Text(it) } },
        ) {
            Text(label)
        }
    } else {
        ListItem(
            selected = selected,
            onClick = select,
            modifier = rowModifier,
            enabled = enabled,
            shapes = shapes,
            colors = rowColors,
            leadingContent = { RadioButton(selected, onClick = null, enabled = enabled) },
        ) {
            Text(label)
        }
    }
}

@Composable
internal fun ConversationFormSelect(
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

@Composable internal fun conversationFormFooterAllowance() = okouFormFooterAllowance()

@Composable
internal fun ConversationFormFooter(
    statusLabels: List<Int>,
    status: @Composable () -> Unit,
    actions: (@Composable () -> Unit)? = null,
) {
    OkouFormFooter(statusLabels = statusLabels, status = status, actions = actions)
}
