package ai.okou.android.chat

import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsRow
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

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
    val selectable = enabled && hasChoices
    val title = stringResource(R.string.access_duration)
    val current = selected?.let { stringResource(label(it)) }
    Box {
        SettingsMenuTrigger(
            enabled = selectable,
            menu = { expanded, close ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        if (!expanded) emptyList()
                        else
                            options.map { option ->
                                WorkspaceMenuItem(
                                    stringResource(label(option)),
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
            SettingsRow(
                title = title,
                leading = {},
                value = current,
                modifier = trigger,
                enabled = selectable,
                showChevron = hasChoices,
                trailingIcon = R.drawable.okou_ic_expand_more,
                contentPadding = contentPadding,
                onClick = open,
            )
        }
    }
}
