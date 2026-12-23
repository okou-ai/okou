package ai.okou.android

import ai.okou.android.feature.updates.R as UpdatesR
import ai.okou.android.state.rememberUpdateDetailsOpen
import ai.okou.android.updates.AndroidUpdateClient
import ai.okou.android.updates.AppUpdateSettings
import ai.okou.android.updates.AppUpdates
import ai.okou.android.updates.FileUpdateStore
import ai.okou.android.updates.InstallAttempt
import ai.okou.android.updates.UpdateHost
import ai.okou.android.updates.UpdateInstaller
import ai.okou.android.updates.UpdateRelease
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.updates.UpdateToolbarButton
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.updates.updateToolbarAction
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl

internal fun OkouApplication.createAppUpdates() =
    AppUpdates(
        AndroidUpdateClient(
            this,
            BuildConfig.API_ORIGIN.toHttpUrl(),
            installedVersion.name,
            File(cacheDir, "updates"),
            allowLoopbackCleartext = BuildConfig.DEBUG,
        ),
        FileUpdateStore(
            File(noBackupFilesDir, "updates"),
            legacyDirectory = File(filesDir, "updates"),
        ),
        installedVersion.name,
        Build.VERSION.SDK_INT,
        clock = MemorySnapshotClock,
    )

// A paused window can remain visible in split-screen or desktop mode.
internal fun OkouApplication.observeUpdateChecks(lifecycle: Lifecycle) {
    lifecycle.addObserver(
        object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = updates.windowStarted()

            override fun onStop(owner: LifecycleOwner) = updates.windowStopped()
        },
    )
}

@Composable
internal fun UpdateToolbarAction.toolbarContent(): UpdateToolbarContent = { height ->
    UpdateToolbarButton(this, height)
}

internal class AppUpdateHost(private val activity: MainActivity) {
    private val updates
        get() = (activity.application as OkouApplication).updates

    private val installer by lazy { UpdateInstaller(activity.application) }
    private val updateInstall
        get() = updates.installation

    private val sourceSettings =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            updateInstall.authorizationReturned(canInstallPackages())
        }

    @Composable
    fun Content(
        updateState: UpdateUiState,
        updateRequired: Boolean,
        content: @Composable (AppUpdateControls) -> Unit,
    ) {
        val lifecycle = activity.lifecycle
        val lifecycleState by lifecycle.currentStateAsState()
        val updateDetails = rememberUpdateDetailsOpen()
        val attempt = updateInstall.attempt
        val installProgress = updateInstall.progressLabel(updateState)
        LaunchedEffect(
            attempt,
            updateState.selectedRelease,
            updateState.canInstall,
            lifecycleState,
        ) {
            if (attempt != null && lifecycle.currentState == Lifecycle.State.RESUMED) {
                updateInstall.resume(attempt, installer, ::canInstallPackages)?.let {
                    confirmInstallation(attempt.release, it)
                }
            }
        }

        UpdateHost(
            updateState.copy(required = updateRequired),
            { updates.check() },
            { updateInstall.download(it, advanceRetry = true) },
            updateInstall::install,
            installProgress,
            detailsOpen = updateDetails,
        ) { openUpdates ->
            content(
                AppUpdateControls(
                    settings = {
                        AppUpdateSettings(updateState, openUpdates, updateDetails.value)
                    },
                    toolbar =
                        updateToolbarAction(
                                updateState,
                                { updateInstall.download(it) },
                                updateInstall::install,
                                installProgress,
                                openUpdates,
                            )
                            ?.copy(detailsOpen = updateDetails.value)
                            ?.toolbarContent(),
                    dismiss = {
                        updateDetails.value = false
                        if (attempt is InstallAttempt.Explain)
                            updateInstall.dismissExplanation(attempt)
                    },
                ),
            )
        }
        if (
            attempt is InstallAttempt.Explain &&
                updateState.canInstall &&
                updateState.selectedRelease == attempt.release
        ) {
            OkouConfirmationDialog(
                title = stringResource(UpdatesR.string.updates_allow_install),
                confirm = stringResource(R.string.updates_open_settings),
                onDismiss = { updateInstall.dismissExplanation(attempt) },
                onConfirm = { authorizeUpdate(attempt) },
                dismissLabel = stringResource(UpdatesR.string.updates_later),
            ) {
                Text(stringResource(UpdatesR.string.updates_permission))
            }
        }
    }

    private fun canInstallPackages() = activity.packageManager.canRequestPackageInstalls()

    private fun authorizeUpdate(explanation: InstallAttempt.Explain) {
        if (!updateInstall.beginAuthorization(explanation, canInstallPackages())) return
        try {
            sourceSettings.launch(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${activity.packageName}".toUri(),
                ),
            )
        } catch (_: ActivityNotFoundException) {
            updateInstall.launchFailed(explanation.release)
        } catch (_: SecurityException) {
            updateInstall.launchFailed(explanation.release)
        }
    }

    private fun confirmInstallation(release: UpdateRelease, intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            updateInstall.launchFailed(release)
        } catch (_: SecurityException) {
            updateInstall.launchFailed(release)
        }
    }
}
