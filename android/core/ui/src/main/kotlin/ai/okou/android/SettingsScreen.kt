package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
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
    content: @Composable ColumnScope.(viewportHeight: Dp) -> Unit,
) {
    val window = currentWindowSizeDp()
    val wide = supportsWorkspacePanes(window.width, window.height)
    val bottomInset = rememberPageBottomInset()
    Column(Modifier.fillMaxSize().imePadding().then(bottomInset.modifier)) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val topPadding = if (wide) 24.dp else 12.dp
            val bottomPadding = 32.dp
            // iOS inset-grouped cards sit 16 dp from a phone's edges; wider windows keep 24 dp.
            val sideInset = if (wide) OkouControl.pageInsetWide else OkouControl.pageInset
            val viewportHeight =
                (maxHeight - topPadding - bottomPadding - bottomInset.height).coerceAtLeast(0.dp)
            SettingsPageColumn(
                Modifier.topScrollEdge(LocalOkouColors.current.groupedBackground) { scroll.value }
                    .verticalScroll(scroll)
                    .pageBottomInset()
                    .padding(
                        start = sideInset,
                        end = sideInset,
                        top = topPadding,
                        bottom = bottomPadding,
                    )
                    .widthIn(max = 720.dp),
            ) {
                content(viewportHeight)
            }
            progress()
        }
    }
}

@Composable
fun SettingsPageColumn(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(24.dp),
        content = content,
    )
}

/**
 * The Settings home page, in iOS's order: the person and their workspace first, how to reach Okou
 * near the end, and the account with Sign out last.
 */
@Composable
fun ColumnScope.SettingsScreen(
    profile: @Composable () -> Unit = {},
    appUpdates: @Composable (() -> Unit)? = null,
    workspacePreferences: @Composable () -> Unit,
    workspace: @Composable () -> Unit = {},
    models: @Composable () -> Unit,
    tools: @Composable (() -> Unit)? = null,
    myOkou: @Composable () -> Unit,
    account: @Composable () -> Unit = {},
    notifications: @Composable (() -> Unit)? = null,
    developerOptions: @Composable (() -> Unit)? = null,
    support: @Composable (() -> Unit)? = null,
    about: @Composable (() -> Unit)? = null,
) {
    profile()
    workspace()
    SettingsSection(stringResource(R.string.settings_models)) { SettingsGroup { models() } }
    if (tools != null) {
        SettingsSection(stringResource(R.string.settings_tools)) { SettingsGroup { tools() } }
    }
    SettingsSection(stringResource(R.string.settings_my_okou)) { SettingsGroup { myOkou() } }
    workspacePreferences()
    val deviceRows = listOfNotNull(notifications, appUpdates, developerOptions)
    if (deviceRows.isNotEmpty()) {
        SettingsSection(stringResource(R.string.on_this_device)) {
            SettingsGroup {
                deviceRows.forEachIndexed { index, row ->
                    if (index > 0) SettingsDivider()
                    row()
                }
            }
        }
    }
    if (support != null) {
        SettingsSection(stringResource(R.string.settings_support)) { SettingsGroup { support() } }
    }
    if (about != null) {
        SettingsSection(stringResource(R.string.settings_about)) { SettingsGroup { about() } }
    }
    account()
}
