package ai.okou.android.updates.play

import ai.okou.android.RequiredUpdateLayout
import ai.okou.android.UpdateControl
import ai.okou.android.UpdateCopy
import ai.okou.android.UpdateFeedback
import ai.okou.android.UpdateLabels
import ai.okou.android.UpdatePanel
import ai.okou.android.UpdateSettingsRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.playupdates.R
import ai.okou.android.openAppLink
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.requiredUpdateActionHeight
import ai.okou.android.sizeLabel
import ai.okou.android.state.rememberSettingsFlag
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.android.play.core.appupdate.AppUpdateManager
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
    content:
        @Composable
        (
            settings: @Composable (SnackbarHostState) -> Unit,
            available: Boolean,
            dismiss: () -> Unit,
        ) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    PlayUpdateSession(required, { AppUpdateManagerFactory.create(context) }) { status, request ->
        PlayUpdateContent(packageName, installedVersion, required, status, request, content)
    }
}

@Composable
internal fun PlayUpdateSession(
    required: Boolean,
    createManager: () -> AppUpdateManager,
    content: @Composable (PlayUpdateStatus, (PlayRequest) -> Unit) -> Unit,
) {
    // A configuration change must not lose a submitted restart or its result.
    // Only the flow survives. The launcher and listener registration belong to this activity.
    val flow = retain { PlayUpdateFlow(createManager()) }
    val launcher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult(),
            flow::confirmationResult,
        )
    DisposableEffect(flow) {
        flow.observe()
        onDispose { flow.stopObserving() }
    }
    // Cancel pending consent launches if this window leaves the foreground.
    val request: (PlayRequest) -> Unit =
        if (rememberDestinationResumed()) {
            val scope = rememberCoroutineScope()
            LaunchedEffect(flow, required) { flow.refresh(required, launcher) }
            val send: (PlayRequest) -> Unit = { requested ->
                scope.launch { flow.refresh(required, launcher, requested) }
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
            settings: @Composable (SnackbarHostState) -> Unit,
            available: Boolean,
            dismiss: () -> Unit,
        ) -> Unit,
) {
    val context = LocalContext.current
    var details by rememberSettingsFlag()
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
        Box(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .safeDrawingPadding(),
        ) {
            content(
                {
                    UpdateSettingsRow(
                        installedVersion,
                        percent?.let { updatePercent(it) } ?: ui.row?.let { stringResource(it) },
                        status.hasUpdate,
                        details,
                        open,
                    )
                    val install = ui.onClick.takeIf { status.delivery == PlayDelivery.Downloaded }
                    val feedback =
                        if (install != null || status.deliveryFailed)
                            ui.message?.let { stringResource(it) }
                        else null
                    UpdateFeedback(
                        it,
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
            required = required,
            percent = percent,
            muted =
                status.step == PlayCheck.Checking ||
                    (required && status.delivery == PlayDelivery.Installing),
        )
    }
    val message = openError ?: ui.message
    val feedback: @Composable () -> Unit = {
        status.progress?.sizeLabel()?.let { UpdateCopy(it, muted = true) }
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
                textAlign = if (required) TextAlign.Center else TextAlign.Unspecified,
            )
        }
    }
    if (required) {
        RequiredUpdateLayout(
            title = { short ->
                stringResource(
                    if (short) UiR.string.updates_required_short else UiR.string.updates_required,
                )
            },
            details = { short ->
                Text(
                    stringResource(UiR.string.updates_required_description),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
                UpdateCopy(
                    stringResource(UiR.string.updates_installed, installedVersion),
                    Modifier.padding(vertical = if (short) 12.dp else 16.dp),
                    muted = true,
                )
                feedback()
            },
        ) { width ->
            action(
                Modifier.fillMaxWidth().heightIn(min = requiredUpdateActionHeight(labels, width)),
            )
        }
    } else {
        UpdatePanel(installedVersion, labels, { details = false }, action) { feedback() }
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
    UpdateLabels(
        actions =
            listOf(
                stringResource(UiR.string.updates_toolbar),
                stringResource(UiR.string.updates_check),
                stringResource(UiR.string.updates_retry_check),
                stringResource(UiR.string.updates_retry_download),
                stringResource(R.string.play_update_restart),
                stringResource(R.string.play_update_store),
                stringResource(R.string.play_update_manage_storage),
            ),
        progress =
            listOf(
                updateDownloadLabel(null),
                updateDownloadLabel(100),
                stringResource(UiR.string.chat_project_checking),
                stringResource(UiR.string.updates_installing),
                stringResource(R.string.play_update_waiting),
            ),
    )
