package ai.okou.android

import ai.okou.android.updates.play.PlayUpdateHost
import ai.okou.android.updates.play.PlayUpdateState
import ai.okou.android.updates.play.PlayUpdates
import androidx.compose.runtime.Composable
import androidx.lifecycle.Lifecycle

internal fun OkouApplication.createAppUpdates() =
    PlayUpdates(installedVersion.name, localPreferences("play-updates"), applicationScope)

// Google Play owns discovery even while app windows are visible.
internal fun OkouApplication.observeUpdateChecks(lifecycle: Lifecycle) = Unit

internal class AppUpdateHost(private val activity: MainActivity) {
    private val updates
        get() = (activity.application as OkouApplication).updates

    @Composable
    fun Content(
        updateState: PlayUpdateState,
        updateRequired: Boolean,
        content: @Composable (AppUpdateControls) -> Unit,
    ) {
        PlayUpdateHost(
            activity.packageName,
            updateState.installedVersion,
            updateRequired,
            updates,
        ) { settings, available, dismiss ->
            content(AppUpdateControls(settings, available, dismiss))
        }
    }
}
