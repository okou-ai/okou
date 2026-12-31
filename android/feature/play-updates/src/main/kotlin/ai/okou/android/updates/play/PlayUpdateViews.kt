package ai.okou.android.updates.play

import ai.okou.android.RequiredUpdateLayout
import ai.okou.android.UpdateControl
import ai.okou.android.UpdateDetails
import ai.okou.android.UpdateFeedback
import ai.okou.android.UpdatePanel
import ai.okou.android.UpdateSettings
import ai.okou.android.UpdateSettingsRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.playupdates.R
import ai.okou.android.openAppLink
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.sizeLabel
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.updateDownloadLabel
import ai.okou.android.updatePercent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.retain.RetainedEffect
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import kotlinx.coroutines.launch

private fun openStorage(context: Context): Boolean =
    try {
        context.startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

@Composable
fun PlayUpdateHost(
    packageName: String,
    installedVersion: String,
    required: Boolean,
    updates: PlayUpdates,
    content:
        @Composable
        (
            settings: UpdateSettings,
            available: Boolean,
            dismiss: () -> Unit,
        ) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val flow = remember(updates) { updates.flow { AppUpdateManagerFactory.create(context) } }
    PlayUpdateSession(required, flow) { status, request ->
        PlayUpdateContent(packageName, installedVersion, required, status, request, content)
    }
}

@Composable
internal fun PlayUpdateSession(
    required: Boolean,
    flow: PlayUpdateFlow,
    content: @Composable (PlayUpdateStatus, (PlayRequest) -> Unit) -> Unit,
) {
    // One process-scoped flow shares Play state across windows. Keep observing while
    // any window survives recreation, and attribute consent launches to the active window.
    val window = retain { Any() }
    RetainedEffect(flow, window) {
        flow.observe(window)
        onRetire { flow.stopObserving(window) }
    }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            flow.confirmationResult(it, window)
        }
    // Cancel pending consent launches if this window leaves the foreground.
    val request: (PlayRequest) -> Unit =
        if (rememberDestinationResumed()) {
            val scope = rememberCoroutineScope()
            LaunchedEffect(flow, required, window) {
                flow.refresh(required, launcher, window = window)
            }
            val send: (PlayRequest) -> Unit = { requested ->
                scope.launch { flow.refresh(required, launcher, requested, window) }
            }
            send
        } else {
            {}
        }
    content(flow.status, request)
}

@Composable
internal fun PlayUpdateContent(
    packageName: String,
    installedVersion: String,
    required: Boolean,
    status: PlayUpdateStatus,
    request: (PlayRequest) -> Unit,
    content:
        @Composable
        (
            settings: UpdateSettings,
            available: Boolean,
            dismiss: () -> Unit,
        ) -> Unit,
) {
    val context = LocalContext.current
    var details by rememberSavedBoolean()
    var openError by remember(status.step, details, required) { mutableStateOf<Int?>(null) }
    val ui =
        status.presentation(
            required,
            request,
            store = {
                openError =
                    UiR.string.browser_unavailable.takeUnless {
                        openAppLink(
                            context,
                            "https://play.google.com/store/apps/details?id=$packageName",
                            "com.android.vending",
                        )
                    }
            },
            storage = {
                openError =
                    R.string.play_update_storage_unavailable.takeUnless { openStorage(context) }
            },
        )
    val percent = status.progress?.percent
    if (!required) {
        val open = {
            details = true
            if (status.checkOnOpen) request(PlayRequest.Check)
        }
        // Each page insets its own content, so its ground reaches the window's edges.
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            content(
                UpdateSettings(
                    row = {
                        UpdateSettingsRow(
                            installedVersion,
                            percent?.let { updatePercent(it) }
                                ?: ui.row?.let { stringResource(it) },
                            status.hasUpdate,
                            details,
                            open,
                        )
                    },
                    feedback = { snackbar ->
                        val install =
                            ui.onClick.takeIf { status.delivery == PlayDelivery.Downloaded }
                        val feedback =
                            if (install != null || status.deliveryFailed)
                                ui.message?.let { stringResource(it) }
                            else null
                        UpdateFeedback(
                            snackbar,
                            details,
                            status.delivery == PlayDelivery.Waiting ||
                                status.delivery == PlayDelivery.Downloading,
                            feedback,
                            stringResource(
                                if (install != null) ui.label else UiR.string.okou_action_open,
                            ),
                            ready = install != null,
                        ) {
                            // Show the recovery action before another check can replace it.
                            if (install != null) install() else details = true
                        }
                    },
                ),
                status.hasUpdate,
                { details = false },
            )
        }
        if (!details) return
    }

    val labels = playLabels()
    val action: @Composable (Modifier) -> Unit = { modifier ->
        UpdateControl(
            modifier,
            if (percent != null) updateDownloadLabel(percent) else stringResource(ui.label),
            onClick = ui.onClick,
            labels = labels,
            primary =
                ui.label != UiR.string.updates_check && ui.label != UiR.string.updates_retry_check,
            percent = percent,
        )
    }
    val message = openError ?: ui.message
    val body: @Composable () -> Unit = {
        UpdateDetails(installedVersion, required) {
            status.progress?.sizeLabel()?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                )
            }
            if (message != null) {
                Text(
                    stringResource(message),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color =
                        if (
                            openError != null ||
                                status.step == PlayCheck.Storage ||
                                status.delivery == PlayDelivery.InstallFailed
                        )
                            MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
    if (required) {
        RequiredUpdateLayout(
            title = stringResource(UiR.string.updates_required),
            description = stringResource(UiR.string.updates_required_description),
            action = { action(Modifier.fillMaxWidth().heightIn(min = OkouControl.largeHeight)) },
        ) {
            body()
        }
    } else {
        UpdatePanel(labels, { details = false }, { action(Modifier) }, body)
    }
}

private data class PlayPresentation(
    @StringRes val row: Int?,
    @StringRes val label: Int,
    @StringRes val message: Int? = null,
    val onClick: (() -> Unit)? = null,
)

private fun PlayUpdateStatus.presentation(
    required: Boolean,
    request: (PlayRequest) -> Unit,
    store: () -> Unit,
    storage: () -> Unit,
): PlayPresentation =
    when (step) {
        PlayCheck.Checking ->
            PlayPresentation(UiR.string.chat_project_checking, UiR.string.chat_project_checking)
        PlayCheck.Current ->
            PlayPresentation(
                UiR.string.updates_not_needed,
                UiR.string.updates_check,
                if (required) UiR.string.updates_unavailable else UiR.string.updates_current,
            ) {
                request(PlayRequest.Check)
            }
        PlayCheck.Failed ->
            PlayPresentation(
                UiR.string.updates_status_check_failed,
                UiR.string.updates_retry_check,
                UiR.string.updates_error_check,
            ) {
                request(PlayRequest.Check)
            }
        PlayCheck.Available ->
            PlayPresentation(
                UiR.string.updates_needed,
                UiR.string.updates_toolbar,
                R.string.play_update_available,
            ) {
                request(PlayRequest.Download)
            }
        PlayCheck.Store,
        PlayDelivery.StoreRequired ->
            PlayPresentation(
                UiR.string.updates_needed.takeIf { hasUpdate },
                R.string.play_update_store,
                R.string.play_update_store_required,
                store,
            )
        PlayCheck.Storage ->
            PlayPresentation(
                UiR.string.updates_needed,
                R.string.play_update_manage_storage,
                R.string.play_update_storage,
                storage,
            )
        PlayDelivery.Confirming,
        PlayDelivery.Waiting ->
            PlayPresentation(UiR.string.updates_preparing, R.string.play_update_waiting)
        PlayDelivery.Downloading ->
            PlayPresentation(UiR.string.updates_preparing, UiR.string.updates_preparing)
        PlayDelivery.DownloadFailed ->
            PlayPresentation(
                UiR.string.updates_download_failed,
                UiR.string.updates_retry_download,
                UiR.string.updates_error_download,
            ) {
                request(PlayRequest.Download)
            }
        PlayDelivery.Downloaded ->
            PlayPresentation(
                UiR.string.updates_downloaded,
                R.string.play_update_restart,
                UiR.string.updates_downloaded,
            ) {
                request(PlayRequest.Install)
            }
        PlayDelivery.Installing ->
            PlayPresentation(UiR.string.updates_installing, UiR.string.updates_installing)
        PlayDelivery.InstallFailed ->
            PlayPresentation(
                UiR.string.updates_install_failed,
                UiR.string.updates_retry_check,
                R.string.play_update_install_failed,
            ) {
                request(PlayRequest.Check)
            }
    }

@Composable
private fun playLabels() =
    listOf(
        stringResource(UiR.string.updates_toolbar),
        stringResource(UiR.string.updates_check),
        stringResource(UiR.string.updates_retry_check),
        stringResource(UiR.string.updates_retry_download),
        stringResource(R.string.play_update_restart),
        stringResource(R.string.play_update_store),
        stringResource(R.string.play_update_manage_storage),
        updateDownloadLabel(null),
        updateDownloadLabel(100),
        stringResource(UiR.string.chat_project_checking),
        stringResource(UiR.string.updates_installing),
        stringResource(R.string.play_update_waiting),
    )
