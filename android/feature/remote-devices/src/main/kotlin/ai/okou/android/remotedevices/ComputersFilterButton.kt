package ai.okou.android.remotedevices

import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceToolFilterButton
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.state.ComputersDirectoryScope
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource

@StringRes
internal fun ComputersDirectoryScope.labelRes(): Int =
    when (this) {
        ComputersDirectoryScope.All -> UiR.string.chat_search_all
        ComputersDirectoryScope.Mine -> R.string.computers_scope_mine
        ComputersDirectoryScope.SharedWithMe -> R.string.computers_scope_shared
    }

@Composable
fun ComputersFilterButton(
    scope: ComputersDirectoryScope,
    onScope: (ComputersDirectoryScope) -> Unit,
    onMenuOpened: () -> Unit,
    focusRequester: FocusRequester = remember { FocusRequester() },
    enabled: Boolean = true,
) {
    WorkspaceToolFilterButton(
        active = scope != ComputersDirectoryScope.All,
        stateDescription = stringResource(scope.labelRes()),
        contentDescription = R.string.computers_filter,
        testTag = "computers_scope_filter",
        onMenuOpened = onMenuOpened,
        focusRequester = focusRequester,
        enabled = enabled,
    ) { close ->
        ComputersDirectoryScope.entries.map { option ->
            WorkspaceMenuItem(
                stringResource(option.labelRes()),
                selected = scope == option,
            ) {
                onScope(option)
                close()
            }
        }
    }
}
