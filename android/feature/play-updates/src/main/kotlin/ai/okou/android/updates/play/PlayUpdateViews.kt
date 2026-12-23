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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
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
    val flow = remember(context) { PlayUpdateFlow(AppUpdateManagerFactory.create(context)) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            flow.confirmationResult(it.resultCode)
        }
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
    PlayUpdateContent(
        packageName,
        installedVersion,
        required,
        flow.status,
        request,
        content,
    )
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
    val phase = status.phase
    val percent = status.progress?.percent
    var details by rememberSettingsFlag()
    if (!required) {
        val open = {
            details = true
            if (
                phase == PlayPhase.Available ||
                    phase == PlayPhase.Current ||
                    phase == PlayPhase.CheckFailed ||
                    phase == PlayPhase.Store ||
                    phase == PlayPhase.Storage
            )
                request(PlayRequest.Check)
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
                        phase.status(percent),
                        phase.hasUpdate,
                        details,
                        open,
                    )
                    val feedback =
                        when (phase) {
                            PlayPhase.DownloadFailed ->
                                stringResource(UiR.string.updates_error_download)
                            PlayPhase.Downloaded -> stringResource(UiR.string.updates_downloaded)
                            PlayPhase.InstallFailed ->
                                stringResource(R.string.play_update_install_failed)
                            else -> null
                        }
                    val ready = phase == PlayPhase.Downloaded
                    UpdateFeedback(
                        it,
                        details,
                        phase.transferring,
                        feedback,
                        stringResource(
                            if (ready) R.string.play_update_restart
                            else UiR.string.okou_action_open,
                        ),
                        installFailed = phase == PlayPhase.InstallFailed,
                    ) {
                        if (ready) request(PlayRequest.Install) else open()
                    }
                },
                phase.hasUpdate,
                { details = false },
            )
        }
        if (!details) return
    }

    val context = LocalContext.current
    var openError by remember(phase) { mutableStateOf<Int?>(null) }
    val activate: () -> Unit = {
        openError =
            when (phase) {
                PlayPhase.Store ->
                    UiR.string.browser_unavailable.takeUnless {
                        openAppLink(
                            context,
                            "https://play.google.com/store/apps/details?id=$packageName",
                            "com.android.vending",
                        )
                    }
                PlayPhase.Storage ->
                    R.string.play_update_storage_unavailable.takeUnless { openStorage(context) }
                else -> {
                    request(
                        when (phase) {
                            PlayPhase.Available,
                            PlayPhase.DownloadFailed -> PlayRequest.Download
                            PlayPhase.Downloaded -> PlayRequest.Install
                            else -> PlayRequest.Check
                        },
                    )
                    null
                }
            }
    }
    val labels = playLabels()
    val action: @Composable (Modifier) -> Unit = { modifier ->
        val progress = phase.progress(percent)
        UpdateControl(
            modifier,
            progress ?: stringResource(phase.action()),
            onClick = activate.takeIf { progress == null },
            required = required,
            percent = percent,
            muted = phase == PlayPhase.Checking || (required && phase == PlayPhase.Installing),
        )
    }
    val message = openError ?: phase.message(required)
    val feedback: @Composable () -> Unit = {
        status.progress?.sizeLabel()?.let { UpdateCopy(it, muted = true) }
        if (message != null) {
            Text(
                stringResource(message),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color =
                    if (
                        openError != null ||
                            phase == PlayPhase.Storage ||
                            phase == PlayPhase.InstallFailed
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

@Composable
private fun PlayPhase.status(percent: Int?): String? =
    when (this) {
        PlayPhase.Checking -> stringResource(UiR.string.chat_project_checking)
        PlayPhase.Current -> stringResource(UiR.string.updates_not_needed)
        PlayPhase.CheckFailed -> stringResource(UiR.string.updates_status_check_failed)
        PlayPhase.Downloading ->
            percent?.let { updatePercent(it) } ?: stringResource(UiR.string.updates_preparing)
        PlayPhase.Confirming,
        PlayPhase.Waiting -> stringResource(UiR.string.updates_preparing)
        PlayPhase.DownloadFailed -> stringResource(UiR.string.updates_download_failed)
        PlayPhase.Downloaded -> stringResource(UiR.string.updates_downloaded)
        PlayPhase.InstallFailed -> stringResource(UiR.string.updates_install_failed)
        PlayPhase.Installing -> stringResource(UiR.string.updates_installing)
        PlayPhase.Available,
        PlayPhase.Storage -> stringResource(UiR.string.updates_needed)
        PlayPhase.Store -> null
    }

private fun PlayPhase.message(required: Boolean): Int? =
    when (this) {
        PlayPhase.Current ->
            if (required) UiR.string.updates_unavailable else UiR.string.updates_current
        PlayPhase.Available -> R.string.play_update_available
        PlayPhase.Downloaded -> UiR.string.updates_downloaded
        PlayPhase.InstallFailed -> R.string.play_update_install_failed
        PlayPhase.CheckFailed -> UiR.string.updates_error_check
        PlayPhase.DownloadFailed -> UiR.string.updates_error_download
        PlayPhase.Store -> R.string.play_update_store_required
        PlayPhase.Storage -> R.string.play_update_storage
        else -> null
    }

private fun PlayPhase.action(): Int =
    when (this) {
        PlayPhase.Current -> UiR.string.updates_check
        PlayPhase.Available -> UiR.string.updates_toolbar
        PlayPhase.Downloaded -> R.string.play_update_restart
        PlayPhase.InstallFailed,
        PlayPhase.CheckFailed -> UiR.string.updates_retry_check
        PlayPhase.DownloadFailed -> UiR.string.updates_retry_download
        PlayPhase.Store -> R.string.play_update_store
        PlayPhase.Storage -> R.string.play_update_manage_storage
        else -> error("Progress has no action")
    }

@Composable
private fun PlayPhase.progress(percent: Int?): String? =
    when (this) {
        PlayPhase.Checking -> stringResource(UiR.string.chat_project_checking)
        PlayPhase.Confirming,
        PlayPhase.Waiting -> stringResource(R.string.play_update_waiting)
        PlayPhase.Downloading -> updateDownloadLabel(percent)
        PlayPhase.Installing -> stringResource(UiR.string.updates_installing)
        else -> null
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
