package ai.okou.android.chat

import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.keyboardReadingScroll
import ai.okou.android.updateFocusOutline
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun ConversationFieldCheckbox(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    supportingText: String? = null,
    onChange: (Boolean) -> Unit,
) {
    ConversationFieldChoiceRow(label, checked, enabled, supportingText, onChange = onChange)
}

@Composable
internal fun ConversationFieldRadio(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    select: () -> Unit,
) {
    ConversationFieldChoiceRow(label, selected, enabled, onChange = null, select = select)
}

@Composable
private fun ConversationFieldChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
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
    val modifier =
        Modifier.fillMaxWidth().updateFocusOutline(shape, colors.onSurface, keyboardOnly = true)
    if (onChange != null) {
        ListItem(
            checked = selected,
            onCheckedChange = onChange,
            modifier = modifier,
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
            modifier = modifier,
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
    items: @Composable (close: () -> Unit) -> List<WorkspaceMenuItem>,
) {
    var expanded by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    val input = LocalInputModeManager.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(expanded, enabled) {
        if (!enabled) expanded = false
        if (!expanded && restoreFocus) {
            if (enabled && input.inputMode == InputMode.Keyboard) focus.requestFocus()
            restoreFocus = false
        }
    }
    Box {
        OkouOutlinedSelectionField(
            label = label,
            value = value,
            enabled = enabled,
            isError = issue != null,
            modifier = Modifier.focusRequester(focus).semantics { issue?.let { error(it) } },
            onClick = {
                restoreFocus = input.inputMode == InputMode.Keyboard
                expanded = true
            },
        )
        if (expanded && enabled) {
            val close = { expanded = false }
            WorkspaceMenu(items = items(close), close = close, showSelectedOnOpen = true)
        }
    }
    OkouFormFieldSupport(
        issue,
        MaterialTheme.colorScheme.error,
        Modifier.padding(horizontal = 16.dp),
    )
}

@Composable
private fun conversationFormStatusHeight() =
    with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() * 2 } + 8.dp

@Composable
internal fun conversationFormFooterAllowance() =
    conversationFormStatusHeight() + OkouFormLayout.ActionGap

@Composable
internal fun ConversationFormFooter(
    statusLabels: List<Int>,
    status: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    val statusHeight = conversationFormStatusHeight()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val pinned = constraints.hasBoundedHeight
        Column(verticalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap)) {
            Box(
                if (pinned) Modifier.fillMaxWidth().heightIn(max = statusHeight)
                else Modifier.fillMaxWidth(),
                contentAlignment = Alignment.BottomStart,
            ) {
                if (pinned) {
                    for (label in statusLabels) {
                        Text(
                            stringResource(label),
                            Modifier.padding(top = 8.dp).clearAndSetSemantics {}.alpha(0f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                Column(
                    if (pinned) Modifier.keyboardReadingScroll(rememberScrollState()) else Modifier,
                ) {
                    status()
                }
            }
            actions()
        }
    }
}
