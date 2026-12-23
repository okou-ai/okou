package ai.okou.android

import ai.okou.android.updates.play.PlayUpdateSettings
import ai.okou.android.updates.play.PlayUpdateState
import ai.okou.android.updates.play.PlayUpdates
import ai.okou.android.updates.play.RequiredPlayUpdate
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle

internal fun OkouApplication.createAppUpdates() =
    PlayUpdates(installedVersion.name, localPreferences("play-updates"), applicationScope)

// Google Play owns discovery even while app windows are visible.
internal fun OkouApplication.observeUpdateChecks(lifecycle: Lifecycle) = Unit

internal class AppUpdateHost(private val activity: MainActivity) {
    @Composable
    fun Content(
        updateState: PlayUpdateState,
        updateRequired: Boolean,
        content: @Composable (AppUpdateControls) -> Unit,
    ) {
        if (updateRequired) {
            RequiredPlayUpdate(activity.packageName, updateState.installedVersion)
        } else {
            Box(
                Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .safeDrawingPadding(),
            ) {
                content(
                    AppUpdateControls(settings = { PlayUpdateSettings(activity.packageName, it) }),
                )
            }
        }
    }
}
