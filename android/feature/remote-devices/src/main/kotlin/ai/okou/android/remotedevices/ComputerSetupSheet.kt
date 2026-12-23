package ai.okou.android.remotedevices

import ai.okou.android.LatestCopyJob
import ai.okou.android.LocalActivityDates
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.selectionandinput.OkouSegment
import ai.okou.android.designsystem.components.selectionandinput.OkouSegmentControl
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import kotlin.time.Instant

@Composable
internal fun ComputerSetupSheet(
    model: RemoteDeviceDirectoryModel,
    state: RemoteDeviceDirectoryUiState,
    setup: ComputerSetupState,
    computerLimit: Int?,
    now: Instant,
    dates: LocalActivityDates,
    onDismiss: () -> Unit,
    onSelect: (RemoteDeviceItem) -> Unit,
) {
    val linked = state.newComputers
    val ready = setup.initialHostIds != null
    val full =
        ready &&
            linked.isEmpty() &&
            computerLimit != null &&
            state.linkedComputerCount >= computerLimit
    val failed = state.directoryFailure != null && !state.directoryRefreshing
    val feedback = remember { SnackbarHostState() }
    val clipboard = LocalClipboard.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val copy = remember { LatestCopyJob() }
    val onCopy: (String) -> Unit = { value ->
        copy.launch(scope) {
            val notice =
                clipboard.copyPlainTextWithFeedback(
                    value,
                    R.string.computers_setup_copied,
                    R.string.computers_setup_copy_failed,
                )
            if (notice != null) {
                val message = resources.getString(notice.message)
                if (notice.isError) feedback.showFeedbackFailure(message)
                else feedback.showFeedbackResult(message)
            }
        }
    }

    SettingsSheet(
        title = stringResource(R.string.computers_setup_title),
        modifier = Modifier.testTag("computer-setup"),
        onDismiss = onDismiss,
        contentKey = linked.isNotEmpty() to setup.linux,
        pinActions = true,
        animateSize = true,
        feedback = SettingsSheetFeedback(feedback),
        actionStatusHeight = okouFormFooterAllowance(),
        actions = {
            SetupActions(
                checking = state.directoryRefreshing,
                failed = failed,
                full = full,
                noResult = setup.checked && linked.isEmpty(),
                retry = !ready && failed,
                onDismiss = onDismiss,
                onCheck = model::checkComputerConnection,
            )
        },
    ) {
        when {
            !ready -> {
                if (rememberContentPresentationSkeleton(state.directoryStartedAt)) {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        OkouSkeletonBlock(Modifier.fillMaxWidth().height(48.dp))
                        repeat(3) {
                            OkouSkeletonBlock(Modifier.fillMaxWidth(0.6f).height(14.dp))
                            OkouSkeletonBlock(Modifier.fillMaxWidth().height(14.dp))
                        }
                    }
                }
            }
            full -> SetupText(stringResource(R.string.computers_setup_limit))
            else -> {
                if (linked.isNotEmpty()) {
                    OkouSectionHeader(
                        stringResource(R.string.computers_setup_found),
                        Modifier.padding(
                                top = OkouSpace.sm,
                                bottom = OkouListDefaults.HeaderSpacing,
                            )
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    SettingsGroup {
                        linked.forEachIndexed { index, device ->
                            if (index > 0)
                                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                            ComputerDirectoryRow(
                                device = device,
                                presence = state.presenceFor(device),
                                hasUpdate = state.hasAvailableUpdate(device),
                                updating = state.isUpdating(device),
                                now = now,
                                dates = dates,
                                modifier = Modifier.testTag("computer-setup-result-${device.id}"),
                                onClick = { onSelect(device) },
                            )
                        }
                    }
                }
                ComputerSetupInstructions(setup.linux, model::selectSetupSystem, onCopy)
            }
        }
    }
}

@Composable
private fun SetupActions(
    checking: Boolean,
    failed: Boolean,
    full: Boolean,
    noResult: Boolean,
    retry: Boolean,
    onDismiss: () -> Unit,
    onCheck: () -> Unit,
) {
    val status =
        when {
            failed -> R.string.computers_setup_check_failed
            !checking && !full && noResult -> R.string.computers_setup_no_result
            else -> null
        }
    OkouFormFooter(
        statusLabels =
            if (full) emptyList()
            else
                listOf(
                    R.string.computers_setup_check_failed,
                    R.string.computers_setup_no_result,
                ),
        status = {
            if (status != null) {
                Text(
                    stringResource(status),
                    Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    // As iOS: the result of a check is a quiet note, never red.
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        OkouFormActions(
            cancelLabel = stringResource(UiR.string.updates_close),
            confirmLabel =
                when {
                    full -> null
                    retry -> stringResource(UiR.string.okou_retry)
                    else -> stringResource(R.string.computers_setup_check)
                },
            cancel = onDismiss,
            confirm = onCheck,
            confirmEnabled = !checking,
            confirmPending = checking,
        )
    }
}

@Composable
private fun ComputerSetupInstructions(
    linux: Boolean,
    onSelectLinux: (Boolean) -> Unit,
    onCopy: (String) -> Unit,
) {
    // iOS chooses the system with a segmented picker.
    OkouSegmentControl(
        options =
            listOf(
                OkouSegment(false, stringResource(R.string.computers_setup_mac)),
                OkouSegment(true, stringResource(R.string.computers_setup_linux)),
            ),
        selection = linux,
        onSelect = onSelectLinux,
    )
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = OkouSpace.lg),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
    ) {
        ComputerSetupPicture(linux, Modifier.align(Alignment.CenterHorizontally))
        if (linux) {
            SetupText(stringResource(R.string.computers_setup_install_linux))
            SetupCommand("curl -fsSL https://node.okou.ai | sh", onCopy)
            SetupText(stringResource(R.string.computers_setup_login_linux))
            SetupCommand("~/.local/bin/okou-node login", onCopy)
            SetupText(stringResource(R.string.computers_setup_service))
            SetupCommand("~/.local/bin/okou-node install", onCopy)
            SetupText(stringResource(R.string.computers_setup_foreground))
            SetupCommand("~/.local/bin/okou-node run", onCopy)
            SetupText(stringResource(R.string.computers_setup_headless))
        } else {
            SetupText(
                stringResource(
                    R.string.computers_setup_install_mac,
                    TrustedPlatformUrls.defaultWebOrigin,
                ),
            )
            OkouActionButton(
                label = stringResource(R.string.computers_setup_copy_link),
                treatment = OkouActionTreatment.Text,
                leadingIcon = {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_content_copy),
                        contentDescription = null,
                        modifier = Modifier.size(OkouIconSize.inline),
                    )
                },
                onClick = {
                    onCopy(TrustedPlatformUrls.defaultApiOrigin + ApiHeaders.DESKTOP_DMG_PATH)
                },
            )
            SetupText(stringResource(R.string.computers_setup_sign_in_mac))
            MacPermissionHelp()
        }
    }
}

@Composable
internal fun MacPermissionHelp(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.computers_setup_permissions),
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
        )
        SetupText(stringResource(R.string.computers_setup_permissions_body))
    }
}

@Composable
private fun SetupText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** A command as the iOS code block draws it: the neutral fill, a hairline and the small corner. */
@Composable
private fun SetupCommand(command: String, onCopy: (String) -> Unit) {
    Surface(
        color = LocalOkouColors.current.fillHover,
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(OkouSpace.hairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = OkouSpace.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                command,
                Modifier.weight(1f).padding(vertical = OkouSpace.sm),
                style =
                    MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = OkouMonoFontFamily,
                        textDirection = TextDirection.Ltr,
                    ),
            )
            IconButton(onClick = { onCopy(command) }) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_content_copy),
                    contentDescription =
                        stringResource(R.string.computers_setup_copy_command, command),
                    modifier = Modifier.size(OkouIconSize.inline),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
