package ai.okou.android

import ai.okou.android.core.ui.R
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun SettingsPage(
    scroll: ScrollState,
    progress: @Composable () -> Unit = {},
    content: @Composable (viewportHeight: Dp) -> Unit,
) {
    val window = currentWindowSizeDp()
    val wide = supportsWorkspacePanes(window.width, window.height)
    Column(Modifier.fillMaxSize().imePadding()) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val topPadding = if (wide) 24.dp else 12.dp
            val bottomPadding = 32.dp
            val viewportHeight = (maxHeight - topPadding - bottomPadding).coerceAtLeast(0.dp)
            Column(
                Modifier.verticalScroll(scroll)
                    .padding(
                        start = 24.dp,
                        end = 24.dp,
                        top = topPadding,
                        bottom = bottomPadding,
                    )
                    .widthIn(max = 720.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                content(viewportHeight)
            }
            progress()
        }
    }
}

@Composable
fun SettingsScreen(
    appUpdates: @Composable (() -> Unit)? = null,
    workspacePreferences: @Composable () -> Unit,
    workspace: @Composable () -> Unit = {},
    models: @Composable () -> Unit,
    tools: @Composable (() -> Unit)? = null,
    myOkou: @Composable () -> Unit,
    account: @Composable () -> Unit = {},
    notifications: @Composable (() -> Unit)? = null,
    developerOptions: @Composable (() -> Unit)? = null,
    about: @Composable (() -> Unit)? = null,
) {
    workspace()
    SettingsSection(stringResource(R.string.settings_models)) { SettingsGroup { models() } }
    if (tools != null) {
        SettingsSection(stringResource(R.string.settings_tools)) { SettingsGroup { tools() } }
    }
    SettingsSection(stringResource(R.string.settings_my_okou)) { SettingsGroup { myOkou() } }
    workspacePreferences()
    account()
    val deviceRows = listOfNotNull(notifications, appUpdates, developerOptions)
    if (deviceRows.isNotEmpty()) {
        SettingsSection(stringResource(R.string.on_this_device)) {
            SettingsGroup {
                deviceRows.forEachIndexed { index, row ->
                    if (index > 0) HorizontalDivider()
                    row()
                }
            }
        }
    }
    if (about != null) {
        SettingsSection(stringResource(R.string.settings_about)) { SettingsGroup { about() } }
    }
}
