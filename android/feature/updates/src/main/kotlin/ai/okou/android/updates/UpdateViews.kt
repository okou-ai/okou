package ai.okou.android.updates

import ai.okou.android.RequiredUpdateLayout
import ai.okou.android.UpdateControl
import ai.okou.android.UpdateCopy
import ai.okou.android.UpdateFeedback
import ai.okou.android.UpdateLabels
import ai.okou.android.UpdatePanel
import ai.okou.android.UpdateProgress
import ai.okou.android.UpdateSettingsRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.updates.R
import ai.okou.android.requiredUpdateActionHeight
import ai.okou.android.sizeLabel
import ai.okou.android.state.rememberUpdateWorkspaceState
import ai.okou.android.updateDownloadLabel
import ai.okou.android.updatePercent
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private val UpdateTransfer.progress: UpdateProgress?
    get() =
        (this as? UpdateTransfer.Downloading)?.let { transfer ->
            transfer.downloadedBytes?.let { UpdateProgress(it, transfer.release.size) }
        }

private val UpdateUiState.interrupted
    get() = transfer is UpdateTransfer.Failed || transfer is UpdateTransfer.Interrupted

private val UpdateUiState.checkFailed
    get() = check == UpdateCheck.Failed || check == UpdateCheck.Waiting

private val UpdateUiState.rejectionAndCheckFailure
    get() = problem == UpdateProblem.Identity && checkFailed

private val UpdateUiState.checkingRelease
    get() =
        check == UpdateCheck.Checking &&
            transfer !is UpdateTransfer.Downloading &&
            transfer !is UpdateTransfer.Waiting &&
            !canInstall &&
            !canDownload

private val UpdateUiState.requiresNewerAndroid
    get() = offeredRelease?.let { it.minimumSdk > sdk } == true

@Composable
fun UpdateHost(
    state: UpdateUiState,
    check: () -> Unit,
    download: (UpdateRelease) -> Unit,
    install: (UpdateRelease) -> Unit,
    @StringRes installProgress: Int?,
    detailsOpen: MutableState<Boolean>,
    content: @Composable (openUpdates: () -> Unit) -> Unit,
) {
    var details by detailsOpen
    val savedUi = rememberUpdateWorkspaceState()
    val showDetails = details && !state.required
    if (state.required) {
        LaunchedEffect(Unit) {
            details = false
            savedUi.removeState("update-details")
        }
        RequiredUpdateScreen(state, check, download, install, installProgress)
    } else {
        Box(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .safeDrawingPadding(),
        ) {
            // Retain navigation metadata while the required screen owns the task.
            savedUi.SaveableStateProvider("workspace") {
                content { details = true }
            }
        }
    }
    if (showDetails) {
        savedUi.SaveableStateProvider("update-details") {
            UpdateSheet(
                state,
                check,
                download,
                install,
                installProgress,
                close = {
                    details = false
                    savedUi.removeState("update-details")
                },
            )
        }
    }
}

@Composable
fun AppUpdateSettings(
    state: UpdateUiState,
    open: () -> Unit,
    detailsOpen: Boolean = false,
    snackbar: SnackbarHostState? = null,
    install: (UpdateRelease) -> Unit = { open() },
    @StringRes installProgress: Int? = null,
) {

    val transfer = state.transfer
    val installFailed = state.problem == UpdateProblem.Install
    val status =
        when {
            transfer is UpdateTransfer.Downloading ->
                transfer.progress?.percent?.let { updatePercent(it) }
                    ?: stringResource(UiR.string.updates_preparing)
            installFailed -> stringResource(UiR.string.updates_install_failed)
            state.canInstall -> stringResource(installProgress ?: UiR.string.updates_downloaded)
            transfer is UpdateTransfer.Waiting ||
                (state.interrupted && !state.checkingRelease && !state.rejectionAndCheckFailure) ->
                stringResource(UiR.string.updates_download_failed)
            else ->
                when (state.check) {
                    UpdateCheck.Checking -> UiR.string.chat_project_checking
                    UpdateCheck.Waiting,
                    UpdateCheck.Failed -> UiR.string.updates_status_check_failed
                    UpdateCheck.Unknown -> UiR.string.updates_needed.takeIf { state.available }
                    UpdateCheck.Checked ->
                        if (state.available) UiR.string.updates_needed
                        else UiR.string.updates_not_needed
                }?.let { stringResource(it) }
        }
    UpdateSettingsRow(state.installedVersion, status, state.available, detailsOpen, open)
    if (snackbar != null) {
        val ready = state.canInstall && !installFailed
        val message =
            when {
                installFailed -> stringResource(R.string.updates_error_install)
                ready -> stringResource(UiR.string.updates_downloaded)
                state.interrupted ->
                    state.updateProblemMessage()?.let {
                        stringResource(it)
                    }
                else -> null
            }
        UpdateFeedback(
            snackbar,
            detailsOpen,
            transfer is UpdateTransfer.Downloading || transfer is UpdateTransfer.Waiting,
            message,
            stringResource(
                if (ready) R.string.updates_ready else UiR.string.okou_action_open,
            ),
            ready = ready,
        ) {
            if (ready && transfer is UpdateTransfer.Ready) install(transfer.release) else open()
        }
    }
}

@Composable
fun UpdateSheet(
    state: UpdateUiState,
    check: () -> Unit,
    download: (UpdateRelease) -> Unit,
    install: (UpdateRelease) -> Unit,
    @StringRes installProgress: Int?,
    close: () -> Unit,
) {

    val release = state.offeredRelease
    UpdatePanel(
        state.installedVersion,
        updateLabels(),
        close,
        action = { UpdateAction(state, check, download, install, installProgress, it) },
    ) { compactHeight ->
        if (release != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(if (compactHeight) 12.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                UpdateMetadata(release, state.transfer.progress, compact = compactHeight)
            }
        } else if (state.check == UpdateCheck.Checked) {
            UpdateStatusText(UiR.string.updates_current)
        }
        val requiresNewerAndroid = state.requiresNewerAndroid
        if (requiresNewerAndroid) {
            UpdateStatusText(R.string.updates_android_unsupported)
        }
        UpdateProblems(state)
    }
}

@Composable
private fun RequiredUpdateScreen(
    state: UpdateUiState,
    check: () -> Unit,
    download: (UpdateRelease) -> Unit,
    install: (UpdateRelease) -> Unit,
    @StringRes installProgress: Int?,
) {
    val requiresNewerAndroid = state.requiresNewerAndroid
    RequiredUpdateLayout(
        title = { short ->
            stringResource(
                when {
                    requiresNewerAndroid && short -> R.string.updates_required_incompatible_short
                    requiresNewerAndroid -> R.string.updates_required_incompatible
                    short -> UiR.string.updates_required_short
                    else -> UiR.string.updates_required
                },
            )
        },
        details = { shortTitle ->
            if (requiresNewerAndroid) {
                UpdateStatusText(
                    R.string.updates_newer_android_required,
                    Modifier.padding(bottom = 8.dp),
                    textAlign = TextAlign.Center,
                )
            }
            Text(
                stringResource(
                    if (requiresNewerAndroid) R.string.updates_required_incompatible_description
                    else UiR.string.updates_required_description,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(if (shortTitle) 12.dp else 16.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                UpdateCopy(
                    stringResource(UiR.string.updates_installed, state.installedVersion),
                    muted = true,
                )
                state.offeredRelease?.let { UpdateMetadata(it, state.transfer.progress) }
            }
            // New feedback follows the existing content so it cannot shift what is being read.
            UpdateProblems(state, Modifier.padding(top = 8.dp), TextAlign.Center)
        },
    ) { width ->
        val actionHeight = requiredUpdateActionHeight(updateLabels(), width)
        UpdateAction(
            state,
            check,
            download,
            install,
            installProgress,
            Modifier.fillMaxWidth().heightIn(min = actionHeight),
        )
    }
}

@Composable
private fun UpdateMetadata(
    release: UpdateRelease,
    progress: UpdateProgress?,
    compact: Boolean = false,
) {
    UpdateCopy(stringResource(R.string.updates_version, release.version), muted = true)
    val size =
        progress?.sizeLabel() ?: Formatter.formatShortFileSize(LocalContext.current, release.size)
    val packageSize = stringResource(R.string.updates_package_size, size)
    UpdateCopy(
        if (compact) size else packageSize,
        muted = true,
        modifier =
            if (compact) Modifier.clearAndSetSemantics { contentDescription = packageSize }
            else Modifier,
    )
}

@StringRes
private fun UpdateUiState.updateProblemMessage(): Int? {
    val latestProblem =
        when (problem) {
            UpdateProblem.Check -> UiR.string.updates_error_check
            UpdateProblem.Download -> UiR.string.updates_error_download
            UpdateProblem.Integrity -> R.string.updates_error_integrity
            UpdateProblem.Identity -> R.string.updates_error_identity
            UpdateProblem.Storage -> R.string.updates_error_storage
            UpdateProblem.Interrupted -> R.string.updates_error_interrupted
            UpdateProblem.Install -> R.string.updates_error_install
            null -> null
        }
    return when {
        latestProblem != null -> latestProblem
        checkFailed && transfer !is UpdateTransfer.Downloading -> UiR.string.updates_error_check
        !requiresNewerAndroid &&
            check != UpdateCheck.Checking &&
            (required || available) &&
            displayedRelease?.let(::isEligible) != true -> UiR.string.updates_unavailable
        else -> null
    }
}

@Composable
private fun UpdateProblems(
    state: UpdateUiState,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Unspecified,
) {
    state.updateProblemMessage()?.let { UpdateStatusText(it, modifier, textAlign) }
    // The last known package can fail verification before or after a failed release check.
    if (state.rejectionAndCheckFailure) {
        UpdateStatusText(UiR.string.updates_error_check, modifier, textAlign)
    }
}

@Composable
private fun UpdateStatusText(
    @StringRes message: Int,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Unspecified,
) {
    val colors = MaterialTheme.colorScheme
    Text(
        stringResource(message),
        color =
            when (message) {
                R.string.updates_android_unsupported,
                R.string.updates_newer_android_required,
                R.string.updates_error_integrity,
                R.string.updates_error_identity,
                R.string.updates_error_storage,
                R.string.updates_error_install -> colors.error
                UiR.string.updates_current -> colors.onSurface
                else -> colors.onSurfaceVariant
            },
        style = MaterialTheme.typography.bodyMedium,
        textAlign = textAlign,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun UpdateAction(
    state: UpdateUiState,
    check: () -> Unit,
    download: (UpdateRelease) -> Unit,
    install: (UpdateRelease) -> Unit,
    @StringRes installProgress: Int?,
    modifier: Modifier,
) {
    val transfer = state.transfer

    val checking = state.checkingRelease
    val downloadPercent = transfer.progress?.percent
    val progress =
        when {
            transfer is UpdateTransfer.Downloading -> updateDownloadLabel(downloadPercent)
            transfer is UpdateTransfer.Recovering && transfer.release != null ->
                stringResource(UiR.string.updates_preparing)
            state.canInstall && installProgress != null -> stringResource(installProgress)
            checking -> stringResource(UiR.string.chat_project_checking)
            else -> null
        }

    val (label, action) =
        when {
            transfer is UpdateTransfer.Ready && state.canInstall ->
                R.string.updates_ready to { install(transfer.release) }
            transfer is UpdateTransfer.Waiting ->
                UiR.string.updates_retry_download to { download(transfer.release) }
            state.problem == UpdateProblem.Identity -> UiR.string.updates_retry_check to check
            state.canDownload -> {
                val label =
                    if (state.interrupted) UiR.string.updates_retry_download
                    else R.string.updates_download
                label to { download(checkNotNull(state.candidate)) }
            }
            state.checkFailed -> UiR.string.updates_retry_check to check
            state.required || state.requiresNewerAndroid ->
                R.string.updates_check_compatible to check
            else -> UiR.string.updates_check to check
        }

    // Keep a single composition slot so the focus requester survives progress changes.
    UpdateControl(
        modifier,
        progress ?: stringResource(label),
        onClick = action.takeIf { progress == null },
        required = state.required,
        percent = downloadPercent,
        muted = checking || (state.required && state.canInstall && installProgress != null),
        waitingToInstall =
            state.canInstall && installProgress == R.string.updates_waiting_to_install,
    )
}

@Composable
private fun updateLabels(): UpdateLabels {
    val mainLabels =
        listOf(
            stringResource(R.string.updates_download),
            stringResource(UiR.string.updates_check),
            stringResource(R.string.updates_check_compatible),
            stringResource(UiR.string.updates_retry_check),
            stringResource(UiR.string.updates_retry_download),
            stringResource(R.string.updates_ready),
        )
    val progressLabels =
        listOf(
            updateDownloadLabel(null),
            updateDownloadLabel(100),
            stringResource(UiR.string.chat_project_checking),
            stringResource(UiR.string.updates_installing),
            stringResource(R.string.updates_waiting_to_install),
        )

    return UpdateLabels(mainLabels, progressLabels)
}
