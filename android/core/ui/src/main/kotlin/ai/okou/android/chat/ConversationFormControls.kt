package ai.okou.android.chat

import ai.okou.android.OkouFieldCheckbox
import ai.okou.android.OkouFieldRadio
import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
fun ConversationFieldCheckbox(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    onChange: (Boolean) -> Unit,
) {
    OkouFieldCheckbox(
        label = label,
        checked = checked,
        enabled = enabled,
        modifier = modifier,
        supportingText = supportingText,
        onChange = onChange,
    )
}

@Composable
fun ConversationFieldRadio(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    select: () -> Unit,
) {
    OkouFieldRadio(
        label = label,
        selected = selected,
        enabled = enabled,
        modifier = modifier,
        select = select,
    )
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
