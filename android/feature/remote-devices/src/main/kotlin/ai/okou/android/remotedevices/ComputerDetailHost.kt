package ai.okou.android.remotedevices

import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFieldCheckbox
import ai.okou.android.OkouFieldRadio
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadNotice
import ai.okou.android.PaneReadSnackbarHost
import ai.okou.android.RenameDraft
import ai.okou.android.RenameFieldError
import ai.okou.android.RenameTextField
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.WorkspaceDetailEmptyPlaceholder
import ai.okou.android.WorkspaceDetailMaxContentWidth
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.normalizedRenameName
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPaneReadFeedback
import ai.okou.android.retainLivePageContent
import ai.okou.android.workspaceDetailHorizontalInset
import ai.okou.android.workspaceDetailTopPadding
import ai.okou.android.workspaceToolListItemShapes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.time.Instant
import kotlin.time.TimeMark

private enum class SharingAudienceMode {
    Private,
    Organization,
    Members,
}

private enum class DetailFocusTarget {
    Update,
    Sharing,
    Rename,
    Delete,
}

private val sharingFooterStatusLabels =
    listOf(
        R.string.computers_feedback_sharing_failed,
        R.string.computers_feedback_revocation_pending,
    )

@Composable
fun ComputerDetailHost(
    model: RemoteDeviceDirectoryModel?,
    state: RemoteDeviceDirectoryUiState,
    selectedId: String?,
    currentUserId: String?,
    wide: Boolean,
    detailAnnouncements: PaneReadAnnouncements,
    onBack: () -> Unit,
    onDeleted: (String) -> Unit,
    modifier: Modifier = Modifier,
    onNewChat: (suspend (String, String) -> Boolean)? = null,
    actionsEnabled: Boolean = true,
    startupRecovery: (@Composable () -> Unit)? = null,
) {
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            detailAnnouncements.retain(listOfNotNull(state.directoryFailureRound))
        }
    }

    if (selectedId == null) {
        WorkspaceDetailEmptyPlaceholder(R.string.computers_select_placeholder, modifier)
        return
    }

    key(selectedId) {
        val displayedState =
            retainLivePageContent(
                interactive || state.deviceById(selectedId) != null,
                state,
            )
        val device = displayedState.deviceById(selectedId)
        val inset = workspaceDetailHorizontalInset(wide)
        val topPadding = workspaceDetailTopPadding(wide)
        val scroll = rememberScrollState()
        val dates = rememberLocalActivityDates()
        val expiries = remember(device) { device?.timedExpiries().orEmpty() }
        val now = rememberExpiryClock(expiries)

        var sharingOpen by remember { mutableStateOf(false) }
        var renameOpen by remember { mutableStateOf(false) }
        var deleteDialogOpen by remember { mutableStateOf(false) }
        var deleteError by remember { mutableStateOf<RemoteDeviceFeedbackKind?>(null) }
        var updateDialogOpen by remember { mutableStateOf(false) }
        var restoreFocus by remember { mutableStateOf<DetailFocusTarget?>(null) }
        val updateFocus = remember { FocusRequester() }
        val sharingFocus = remember { FocusRequester() }
        val renameFocus = remember { FocusRequester() }
        val deleteFocus = remember { FocusRequester() }

        val latestRelease = device?.let(displayedState::latestReleaseFor)
        val hasUpdate = device != null && displayedState.hasAvailableUpdate(device)
        val updating = device != null && displayedState.isUpdating(device)
        val updateVisible =
            updateDialogOpen &&
                device != null &&
                device.canManage &&
                device.software != null &&
                latestRelease != null &&
                hasUpdate &&
                !updating
        val sharingVisible =
            sharingOpen && device != null && device.canShare && device.sharing != null
        val renameVisible = renameOpen && device != null && device.canManage
        val deleteVisible = deleteDialogOpen && device != null && device.canManage
        val modalVisible = updateVisible || sharingVisible || renameVisible || deleteVisible
        LaunchedEffect(
            updateDialogOpen,
            updateVisible,
            sharingOpen,
            sharingVisible,
            renameOpen,
            renameVisible,
            deleteDialogOpen,
            deleteVisible,
        ) {
            if (updateDialogOpen && !updateVisible) updateDialogOpen = false
            if (sharingOpen && !sharingVisible) sharingOpen = false
            if (renameOpen && !renameVisible) renameOpen = false
            if (deleteDialogOpen && !deleteVisible) {
                deleteDialogOpen = false
                deleteError = null
            }
        }
        val canFocusUpdate =
            device != null &&
                device.canManage &&
                device.software != null &&
                latestRelease != null &&
                hasUpdate &&
                !updating
        val canFocusSharing = device != null && device.canShare && device.sharing != null
        val canFocusManage = device != null && device.canManage
        LaunchedWhenInteractive(
            restoreFocus,
            modalVisible,
            canFocusUpdate,
            canFocusSharing,
            canFocusManage,
        ) {
            val target = restoreFocus ?: return@LaunchedWhenInteractive
            if (modalVisible) return@LaunchedWhenInteractive
            val requester =
                when (target) {
                    DetailFocusTarget.Update -> updateFocus.takeIf { canFocusUpdate }
                    DetailFocusTarget.Sharing -> sharingFocus.takeIf { canFocusSharing }
                    DetailFocusTarget.Rename -> renameFocus.takeIf { canFocusManage }
                    DetailFocusTarget.Delete -> deleteFocus.takeIf { canFocusManage }
                }
            if (requester != null) {
                withFrameNanos {}
                requester.requestFocus()
            }
            restoreFocus = null
        }

        val refreshNotices =
            listOfNotNull(
                displayedState.directoryFailureRound
                    ?.takeIf {
                        device != null &&
                            displayedState.directoryFailure != RemoteDeviceReadFailure.Unavailable
                    }
                    ?.let { PaneReadNotice(it, R.string.computers_refresh_failed) },
            )
        val feedbackErrors:
            @Composable
            (androidx.compose.material3.SnackbarHostState) -> List<PaneFeedbackError?> =
            { snackbar ->
                val receipt =
                    displayedState.detailFeedback.firstOrNull { it.value.deviceId == selectedId }
                if (receipt == null || model == null) {
                    emptyList()
                } else {
                    val message = stringResource(remoteDeviceFeedbackMessageRes(receipt.value.kind))
                    listOf(
                        PaneFeedbackError(receipt.order) {
                            PaneFeedbackFailure(snackbar, receipt, message) {
                                model.dismissFeedback(receipt)
                            }
                        },
                    )
                }
            }
        val detailSnackbar =
            rememberPaneReadFeedback(
                announcements = detailAnnouncements,
                notices = refreshNotices,
                retainOrders = null,
                extraErrors = feedbackErrors,
            )

        Column(modifier.fillMaxSize()) {
            if (!wide) {
                WorkspaceDetailTopBar(
                    title = device?.displayName ?: stringResource(R.string.computers_title),
                    onBack = onBack,
                )
            }
            Box(
                Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                if (device == null) {
                    val showSkeleton =
                        displayedState.directoryFailure == null &&
                            startupRecovery == null &&
                            rememberContentPresentationSkeleton(
                                displayedState.directoryStartedAt,
                                preparing = model == null,
                            )
                    val pane = Modifier.widthIn(max = WorkspaceDetailMaxContentWidth).fillMaxWidth()
                    when {
                        displayedState.directoryFailure == RemoteDeviceReadFailure.Unavailable ->
                            ContentReadFeedback(
                                R.string.computers_load_failed_notice,
                                pane.padding(horizontal = inset, vertical = 24.dp),
                            )
                        displayedState.devices != null && !displayedState.directoryRefreshing ->
                            ContentReadFeedback(
                                R.string.computers_unavailable,
                                pane.padding(horizontal = inset, vertical = 24.dp),
                            )
                        displayedState.directoryFailure != null &&
                            !displayedState.directoryRefreshing ->
                            ContentReadFailure(
                                R.string.computers_load_failed,
                                pane.padding(horizontal = inset),
                            )
                        startupRecovery != null && !wide ->
                            Box(pane.padding(horizontal = inset)) { startupRecovery() }
                        showSkeleton ->
                            ComputerDetailSkeleton(
                                pane.padding(horizontal = inset, vertical = topPadding),
                            )
                    }
                } else {
                    val presence = displayedState.presenceFor(device)
                    val presenceChecking = presence?.state == RemoteDeviceHostLiveState.Checking
                    val canRemoteUpdate =
                        device.software?.supportsRemoteUpdate == true &&
                            presence?.state == RemoteDeviceHostLiveState.Online
                    val policyPending = device.id in displayedState.pendingPolicyDeviceIds
                    val sharingPending = device.id in displayedState.pendingSharingDeviceIds
                    val renamePending = device.id in displayedState.pendingRenameDeviceIds
                    val deletePending = device.id in displayedState.pendingDeleteDeviceIds
                    val mutating = policyPending || sharingPending || renamePending || deletePending

                    Column(
                        Modifier.widthIn(max = WorkspaceDetailMaxContentWidth)
                            .fillMaxWidth()
                            .verticalScroll(scroll)
                            .padding(horizontal = inset)
                            .padding(top = topPadding, bottom = 24.dp)
                            .testTag("computer-detail"),
                    ) {
                        ComputerIdentityHeader(device, presence, dates)

                        if (model != null) {
                            ComputerSessionActions(
                                device = device,
                                state = displayedState,
                                model = model,
                                enabled = actionsEnabled && !mutating,
                                onNewChat = onNewChat,
                            )
                        }

                        if (device.canManage && device.software != null) {
                            ComputerSectionDivider()
                            ComputerSoftwareSection(
                                software = device.software,
                                latestRelease = latestRelease,
                                hasUpdate = hasUpdate,
                                updating = updating,
                                canTriggerUpdate =
                                    actionsEnabled &&
                                        !mutating &&
                                        (!device.software.supportsRemoteUpdate ||
                                            !presenceChecking),
                                updateFocus = updateFocus,
                                onRequestUpdate = {
                                    restoreFocus = null
                                    updateDialogOpen = true
                                },
                            )
                        }

                        val controlPolicy = device.controlPolicy(now)
                        if (device.services != null && controlPolicy != null) {
                            ComputerSectionDivider()
                            ComputerAgentAccessSection(
                                device = device,
                                controlPolicy = controlPolicy,
                                forwardAllowed = device.isForwardAccessAllowed(now),
                                now = now,
                                enabled = actionsEnabled && !policyPending && !deletePending,
                                pending = policyPending,
                                onSelectChoice = { choice ->
                                    model?.changePolicy(device.id, choice)
                                },
                            )
                        }

                        if (device.canShare && device.sharing != null) {
                            ComputerSectionDivider()
                            ComputerDetailRow(
                                title = stringResource(R.string.computers_sharing),
                                supportingText = sharingSummary(device.sharing),
                                enabled = actionsEnabled && !sharingPending && !deletePending,
                                onClick = {
                                    restoreFocus = null
                                    sharingOpen = true
                                },
                                modifier =
                                    Modifier.focusRequester(sharingFocus)
                                        .testTag("computer-sharing-row"),
                            )
                        }

                        ComputerSectionDivider()
                        ComputerConnectionsSection(device.connections, dates)

                        if (device.canManage) {
                            ComputerSectionDivider()
                            ComputerDetailRow(
                                title = stringResource(R.string.computers_rename),
                                enabled = actionsEnabled && !renamePending && !deletePending,
                                showChevron = false,
                                onClick = {
                                    restoreFocus = null
                                    renameOpen = true
                                },
                                modifier =
                                    Modifier.focusRequester(renameFocus)
                                        .testTag("computer-rename-row"),
                            )
                            ComputerDetailRow(
                                title = stringResource(R.string.computers_delete),
                                enabled = actionsEnabled && !deletePending,
                                destructive = true,
                                showChevron = false,
                                onClick = {
                                    restoreFocus = null
                                    deleteError = null
                                    deleteDialogOpen = true
                                },
                                modifier =
                                    Modifier.focusRequester(deleteFocus)
                                        .testTag("computer-delete-row"),
                            )
                        }
                    }

                    if (updateVisible) {
                        ComputerUpdateModal(
                            deviceName = device.displayName,
                            software = device.software,
                            latestVersion = latestRelease,
                            canRemoteUpdate = canRemoteUpdate,
                            confirmEnabled = actionsEnabled && !mutating,
                            onDismiss = {
                                updateDialogOpen = false
                                restoreFocus = DetailFocusTarget.Update
                            },
                            onConfirmRemoteUpdate = {
                                updateDialogOpen = false
                                model?.requestRemoteUpdate(device.id)
                            },
                        )
                    }

                    if (sharingVisible) {
                        ComputerSharingSheet(
                            deviceId = device.id,
                            currentAudience = device.sharing,
                            currentUserId = currentUserId,
                            members = displayedState.orgMembers,
                            loadingMembers = displayedState.orgMembersLoading,
                            orgMembersStartedAt = displayedState.orgMembersStartedAt,
                            membersFailed = displayedState.orgMembersFailed,
                            saving = sharingPending,
                            actionsEnabled = actionsEnabled,
                            feedback = detailSnackbar,
                            onLoadMembers = { model?.loadOrgMembers(force = true) },
                            onDismiss = {
                                if (!sharingPending) {
                                    sharingOpen = false
                                    restoreFocus = DetailFocusTarget.Sharing
                                }
                            },
                            onSaved = {
                                sharingOpen = false
                                restoreFocus = DetailFocusTarget.Sharing
                            },
                            onSave = { audience, onResult ->
                                model?.saveSharing(device.id, audience, onResult)
                                    ?: onResult(RemoteDeviceMutationResult.Cancelled)
                            },
                        )
                    }

                    if (renameVisible) {
                        ComputerRenameSheet(
                            deviceId = device.id,
                            confirmedName = device.displayName,
                            saving = renamePending,
                            actionsEnabled = actionsEnabled,
                            feedback = detailSnackbar,
                            onDismiss = {
                                if (!renamePending) {
                                    renameOpen = false
                                    restoreFocus = DetailFocusTarget.Rename
                                }
                            },
                            onSaved = {
                                renameOpen = false
                                restoreFocus = DetailFocusTarget.Rename
                            },
                            onSave = { nextName, onResult ->
                                model?.renameDevice(device.id, nextName, onResult)
                                    ?: onResult(RemoteDeviceMutationResult.Cancelled)
                            },
                        )
                    }

                    if (deleteVisible) {
                        OkouConfirmationDialog(
                            title = stringResource(R.string.computers_delete_title),
                            confirm = stringResource(R.string.computers_delete_confirm),
                            onDismiss = {
                                if (!deletePending) {
                                    deleteDialogOpen = false
                                    deleteError = null
                                    restoreFocus = DetailFocusTarget.Delete
                                }
                            },
                            onConfirm = {
                                deleteError = null
                                model?.deleteDevice(device.id) { result ->
                                    when (result) {
                                        RemoteDeviceMutationResult.Succeeded -> {
                                            deleteDialogOpen = false
                                            deleteError = null
                                            onDeleted(device.id)
                                        }
                                        is RemoteDeviceMutationResult.Failed -> {
                                            deleteError = result.kind
                                        }
                                        RemoteDeviceMutationResult.Cancelled -> Unit
                                    }
                                }
                            },
                            confirmEnabled = actionsEnabled,
                            dismissEnabled = !deletePending,
                            destructive = true,
                            pendingConfirmLabel = stringResource(R.string.computers_deleting),
                            confirmPending = deletePending,
                            actionStatus =
                                deleteError?.let { kind ->
                                    {
                                        Text(
                                            stringResource(remoteDeviceFeedbackMessageRes(kind)),
                                            modifier =
                                                Modifier.semantics {
                                                    liveRegion = LiveRegionMode.Polite
                                                },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                },
                        ) {
                            Text(
                                stringResource(
                                    R.string.computers_delete_body,
                                    device.displayName,
                                ),
                            )
                        }
                    }
                }

                if (!modalVisible) {
                    PaneReadSnackbarHost(
                        snackbar = detailSnackbar,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ComputerIdentityHeader(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
    dates: LocalActivityDates,
) {
    val colors = MaterialTheme.colorScheme
    val statusText =
        if (device.sharedWithMe) {
            stringResource(R.string.computers_status_shared)
        } else {
            val lastSeen =
                formatRemoteDeviceLastSeen(
                    presence?.lastSeenAt ?: device.latestConnectionSeenAt,
                    dates,
                )
            when (presence?.state) {
                RemoteDeviceHostLiveState.Online -> stringResource(R.string.computers_status_online)
                RemoteDeviceHostLiveState.Offline ->
                    listOfNotNull(
                            stringResource(R.string.computers_status_offline),
                            lastSeen?.let { stringResource(R.string.computers_last_seen, it) },
                        )
                        .joinToString(" · ")
                RemoteDeviceHostLiveState.Checking,
                RemoteDeviceHostLiveState.Unavailable,
                null -> lastSeen?.let { stringResource(R.string.computers_last_seen, it) }
            }
        }
    val dotColor =
        if (device.sharedWithMe) null
        else
            when (presence?.state) {
                RemoteDeviceHostLiveState.Online -> colors.primary
                RemoteDeviceHostLiveState.Offline -> colors.onSurfaceVariant
                else -> null
            }
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(colors.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(
                    if (device.sharedWithMe) UiR.drawable.okou_ic_group
                    else UiR.drawable.okou_ic_computer,
                ),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = colors.onSurfaceVariant,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                device.displayName,
                style =
                    MaterialTheme.typography.headlineSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                    ),
                modifier = Modifier.semantics { heading() },
            )
            if (statusText != null) {
                RemoteDeviceStatusText(
                    text = statusText,
                    dotColor = dotColor,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ComputerSoftwareSection(
    software: RemoteDeviceSoftwareInfo,
    latestRelease: String?,
    hasUpdate: Boolean,
    updating: Boolean,
    canTriggerUpdate: Boolean,
    updateFocus: FocusRequester,
    onRequestUpdate: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val productName =
        stringResource(
            when (software.product) {
                RemoteDeviceSoftwareProduct.DESKTOP -> R.string.computers_product_desktop
                RemoteDeviceSoftwareProduct.NODE -> R.string.computers_product_node
            },
        )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.computers_software_section),
            style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.semantics { heading() },
        )
        Text(
            stringResource(R.string.computers_software_version, productName, software.version),
            style = typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = colors.onSurface,
        )
        if (updating) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.testTag("computer-updating-indicator"),
            ) {
                OkouCircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    stringResource(R.string.computers_updating),
                    style = typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
        } else if (hasUpdate && latestRelease != null) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        stringResource(R.string.computers_update_available),
                        style = typography.bodySmall,
                        color = colors.primary,
                    )
                    Text(
                        stringResource(
                            R.string.computers_version_upgrade,
                            software.version,
                            latestRelease,
                        ),
                        style =
                            typography.bodySmall.copy(
                                fontFeatureSettings = "tnum",
                                textDirection = TextDirection.Ltr,
                            ),
                        color = colors.onSurfaceVariant,
                    )
                }
                OkouActionButton(
                    label = stringResource(R.string.computers_update_action),
                    onClick = onRequestUpdate,
                    enabled = canTriggerUpdate,
                    treatment = OkouActionTreatment.Outline,
                    modifier =
                        Modifier.focusRequester(updateFocus).testTag("computer-update-button"),
                )
            }
        }
    }
}

@Composable
private fun ComputerAgentAccessSection(
    device: RemoteDeviceItem,
    controlPolicy: RemoteDeviceControlPolicy,
    forwardAllowed: Boolean,
    now: Instant,
    enabled: Boolean,
    pending: Boolean,
    onSelectChoice: (RemoteDevicePolicyChoice) -> Unit,
) {
    val summary = remoteDeviceControlPolicyLabel(controlPolicy, now)
    val askLabel =
        stringResource(
            if (
                controlPolicy is RemoteDeviceControlPolicy.Allow ||
                    controlPolicy is RemoteDeviceControlPolicy.Partial
            ) {
                R.string.computers_policy_stop_and_ask
            } else {
                R.string.computers_policy_ask
            },
        )
    val blockLabel = stringResource(R.string.computers_policy_block)
    val stopNetworkLabel = stringResource(R.string.computers_policy_stop_network)
    val durations = device.availableDurations
    val durationLabels = durations.map { stringResource(remoteDeviceDurationLabel(it)) }
    val blockIndex = 1 + durations.size
    val separators = buildSet {
        add(blockIndex)
        if (forwardAllowed) add(blockIndex + 1)
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (device.effectiveUnifiedAccess) {
            Text(
                stringResource(R.string.chat_remote_mac_access_scope),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box {
            SettingsMenuTrigger(
                enabled = enabled,
                menu = { expanded, close ->
                    val items =
                        if (!expanded) emptyList()
                        else
                            buildList {
                                add(
                                    WorkspaceMenuItem(
                                        label = askLabel,
                                        selected = controlPolicy is RemoteDeviceControlPolicy.Ask,
                                        key = "ask",
                                    ) {
                                        close()
                                        onSelectChoice(RemoteDevicePolicyChoice.Ask)
                                    },
                                )
                                durations.forEachIndexed { idx, duration ->
                                    val permanentSelected =
                                        if (duration == RemoteDeviceDuration.ALWAYS) {
                                            controlPolicy == RemoteDeviceControlPolicy.Allow(null)
                                        } else {
                                            null
                                        }
                                    add(
                                        WorkspaceMenuItem(
                                            label = durationLabels[idx],
                                            selected = permanentSelected,
                                            key = "allow-${duration.wireValue}",
                                        ) {
                                            close()
                                            onSelectChoice(RemoteDevicePolicyChoice.Allow(duration))
                                        },
                                    )
                                }
                                add(
                                    WorkspaceMenuItem(
                                        label = blockLabel,
                                        selected = controlPolicy is RemoteDeviceControlPolicy.Deny,
                                        destructive = true,
                                        key = "deny",
                                    ) {
                                        close()
                                        onSelectChoice(RemoteDevicePolicyChoice.Deny)
                                    },
                                )
                                if (forwardAllowed) {
                                    add(
                                        WorkspaceMenuItem(
                                            label = stopNetworkLabel,
                                            key = "stop-network",
                                        ) {
                                            close()
                                            onSelectChoice(RemoteDevicePolicyChoice.StopNetwork)
                                        },
                                    )
                                }
                            }
                    WorkspaceMenu(
                        expanded = expanded,
                        items = items,
                        close = close,
                        separatorsBefore = separators,
                        showSelectedOnOpen = true,
                    )
                },
            ) { trigger, open ->
                ComputerDetailRow(
                    title = stringResource(R.string.computers_agent_access),
                    supportingText = summary,
                    enabled = enabled,
                    trailingContent = {
                        if (pending) {
                            OkouCircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(painterResource(UiR.drawable.okou_ic_expand_more), null)
                        }
                    },
                    onClick = open,
                    modifier = trigger.testTag("computer-agent-access-row"),
                )
            }
        }
    }
}

@Composable
private fun ComputerConnectionsSection(
    connections: List<RemoteDeviceConnectionInfo>,
    dates: LocalActivityDates,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.computers_connections_section),
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.semantics { heading() },
        )
        if (connections.isEmpty()) {
            Text(
                stringResource(R.string.computers_connections_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        } else {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                connections.forEachIndexed { index, connection ->
                    val lastSeen = formatRemoteDeviceLastSeen(connection.lastSeenAt, dates)
                    OkouSegmentedItem(
                        position = SegmentedRowPosition(index, connections.size),
                        modifier = Modifier.testTag("computer-connection-${connection.id}"),
                        applyRowPadding = false,
                        supportingContent =
                            lastSeen?.let {
                                {
                                    Text(stringResource(R.string.computers_last_seen, it))
                                }
                            },
                    ) {
                        Text(
                            connection.displayName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ComputerUpdateModal(
    deviceName: String,
    software: RemoteDeviceSoftwareInfo,
    latestVersion: String,
    canRemoteUpdate: Boolean,
    confirmEnabled: Boolean,
    onDismiss: () -> Unit,
    onConfirmRemoteUpdate: () -> Unit,
) {
    val transition =
        stringResource(R.string.computers_version_upgrade, software.version, latestVersion)
    if (canRemoteUpdate) {
        OkouConfirmationDialog(
            title = stringResource(R.string.computers_update_dialog_title, deviceName),
            confirm = stringResource(R.string.computers_update_action),
            onDismiss = onDismiss,
            onConfirm = onConfirmRemoteUpdate,
            confirmEnabled = confirmEnabled,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    transition,
                    style =
                        MaterialTheme.typography.bodyMedium.copy(
                            fontFeatureSettings = "tnum",
                            textDirection = TextDirection.Ltr,
                        ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(stringResource(R.string.computers_update_dialog_body))
            }
        }
    } else {
        val explanation =
            when {
                software.supportsRemoteUpdate ->
                    stringResource(R.string.computers_update_offline_body)
                software.product == RemoteDeviceSoftwareProduct.DESKTOP ->
                    stringResource(R.string.computers_update_manual_desktop)
                else -> stringResource(R.string.computers_update_manual_node)
            }
        OkouConfirmationDialog(
            title = stringResource(R.string.computers_update_info_title, deviceName),
            confirm = stringResource(UiR.string.updates_close),
            dismissLabel = null,
            onDismiss = onDismiss,
            onConfirm = onDismiss,
        ) {
            Column(
                Modifier.testTag("computer-update-info-dialog"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    transition,
                    style =
                        MaterialTheme.typography.bodyMedium.copy(
                            fontFeatureSettings = "tnum",
                            textDirection = TextDirection.Ltr,
                        ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(explanation)
            }
        }
    }
}

@Composable
private fun ComputerSharingSheet(
    deviceId: String,
    currentAudience: RemoteDeviceSharingAudience,
    currentUserId: String?,
    members: List<WorkspaceMemberSummary>?,
    loadingMembers: Boolean,
    orgMembersStartedAt: TimeMark?,
    membersFailed: Boolean,
    saving: Boolean,
    actionsEnabled: Boolean,
    feedback: androidx.compose.material3.SnackbarHostState,
    onLoadMembers: () -> Unit,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onSave: (RemoteDeviceSharingAudience, (RemoteDeviceMutationResult) -> Unit) -> Unit,
) {
    LaunchedEffect(deviceId) { onLoadMembers() }

    var edited by remember(deviceId) { mutableStateOf(false) }
    var saveError by remember(deviceId) { mutableStateOf<RemoteDeviceFeedbackKind?>(null) }
    var mode by
        remember(deviceId) {
            mutableStateOf(
                when (currentAudience) {
                    RemoteDeviceSharingAudience.Private -> SharingAudienceMode.Private
                    RemoteDeviceSharingAudience.Organization -> SharingAudienceMode.Organization
                    is RemoteDeviceSharingAudience.Members -> SharingAudienceMode.Members
                },
            )
        }
    var selectedIds by
        remember(deviceId) {
            mutableStateOf(
                (currentAudience as? RemoteDeviceSharingAudience.Members)?.userIds?.toSet()
                    ?: emptySet(),
            )
        }
    LaunchedEffect(currentAudience, edited) {
        if (!edited) {
            mode =
                when (currentAudience) {
                    RemoteDeviceSharingAudience.Private -> SharingAudienceMode.Private
                    RemoteDeviceSharingAudience.Organization -> SharingAudienceMode.Organization
                    is RemoteDeviceSharingAudience.Members -> SharingAudienceMode.Members
                }
            selectedIds =
                (currentAudience as? RemoteDeviceSharingAudience.Members)?.userIds?.toSet()
                    ?: emptySet()
        }
    }

    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val otherMembers =
        remember(members, currentUserId) {
            members.orEmpty().filterNot { currentUserId != null && it.userId == currentUserId }
        }
    val visibleMemberIds =
        remember(members, otherMembers) {
            if (members == null) null else otherMembers.mapTo(mutableSetOf()) { it.userId }
        }
    val effectiveSelectedIds =
        if (visibleMemberIds == null) selectedIds
        else selectedIds.filterTo(mutableSetOf()) { it in visibleMemberIds }
    val nextAudience =
        when (mode) {
            SharingAudienceMode.Private -> RemoteDeviceSharingAudience.Private
            SharingAudienceMode.Organization -> RemoteDeviceSharingAudience.Organization
            SharingAudienceMode.Members ->
                RemoteDeviceSharingAudience.Members(effectiveSelectedIds.sorted())
        }
    val changed =
        when {
            currentAudience is RemoteDeviceSharingAudience.Members &&
                nextAudience is RemoteDeviceSharingAudience.Members -> {
                val currentIds =
                    if (visibleMemberIds == null) currentAudience.userIds.toSet()
                    else currentAudience.userIds.filterTo(mutableSetOf()) { it in visibleMemberIds }
                currentIds != effectiveSelectedIds
            }
            else -> currentAudience != nextAudience
        }
    val valid =
        nextAudience !is RemoteDeviceSharingAudience.Members ||
            nextAudience.userIds.size in 1..RemoteDeviceSharingMaxMembers
    val showMembersSkeleton =
        mode == SharingAudienceMode.Members &&
            members == null &&
            (loadingMembers || !membersFailed) &&
            rememberContentPresentationSkeleton(
                orgMembersStartedAt,
                preparing = !loadingMembers,
            )

    SettingsSheet(
        title = stringResource(R.string.computers_sharing),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("computer-sharing-sheet"),
        pinActions = true,
        animateSize = true,
        dismissible = !saving,
        actionStatusHeight = okouFormFooterAllowance(),
        feedback =
            SettingsSheetFeedback(
                feedback,
                SettingsSheetFeedbackPlacement.OutsidePanel,
                manageTimeout = false,
            ),
        actions = {
            OkouFormFooter(
                statusLabels = sharingFooterStatusLabels,
                status = {
                    saveError?.let { kind ->
                        Text(
                            stringResource(remoteDeviceFeedbackMessageRes(kind)),
                            modifier =
                                Modifier.padding(top = 8.dp).semantics {
                                    liveRegion = LiveRegionMode.Polite
                                },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = if (saving) savingLabel else saveLabel,
                    cancel = onDismiss,
                    confirm = {
                        saveError = null
                        onSave(nextAudience) { result ->
                            when (result) {
                                RemoteDeviceMutationResult.Succeeded -> onSaved()
                                is RemoteDeviceMutationResult.Failed -> saveError = result.kind
                                RemoteDeviceMutationResult.Cancelled -> Unit
                            }
                        }
                    },
                    confirmEnabled = actionsEnabled && !saving && changed && valid,
                    cancelEnabled = !saving,
                    confirmLayoutLabels = listOf(saveLabel, savingLabel),
                    confirmPending = saving,
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(
                Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OkouFieldRadio(
                    label = stringResource(R.string.computers_sharing_only_me),
                    selected = mode == SharingAudienceMode.Private,
                    enabled = actionsEnabled && !saving,
                ) {
                    edited = true
                    saveError = null
                    mode = SharingAudienceMode.Private
                }
                OkouFieldRadio(
                    label = stringResource(R.string.computers_sharing_organization),
                    selected = mode == SharingAudienceMode.Organization,
                    enabled = actionsEnabled && !saving,
                ) {
                    edited = true
                    saveError = null
                    mode = SharingAudienceMode.Organization
                }
                OkouFieldRadio(
                    label = stringResource(R.string.computers_sharing_specific_members),
                    selected = mode == SharingAudienceMode.Members,
                    enabled = actionsEnabled && !saving,
                ) {
                    edited = true
                    saveError = null
                    mode = SharingAudienceMode.Members
                }
            }
            if (mode == SharingAudienceMode.Members) {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.computers_sharing_choose_members),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() },
                )
                when {
                    members == null && (loadingMembers || !membersFailed) -> {
                        if (showMembersSkeleton) {
                            SharingMembersSkeleton()
                        }
                    }
                    membersFailed && members == null -> {
                        ContentReadFeedback(
                            R.string.computers_sharing_members_failed,
                            Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                        )
                    }
                    otherMembers.isEmpty() -> {
                        Text(
                            stringResource(R.string.computers_sharing_no_members),
                            Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    else -> {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            for (member in otherMembers) {
                                val checked = member.userId in effectiveSelectedIds
                                val rowEnabled =
                                    actionsEnabled &&
                                        !saving &&
                                        (checked ||
                                            effectiveSelectedIds.size <
                                                RemoteDeviceSharingMaxMembers)
                                OkouFieldCheckbox(
                                    label = member.displayName,
                                    checked = checked,
                                    enabled = rowEnabled,
                                    supportingText =
                                        member.email.takeIf { it != member.displayName },
                                ) { isChecked ->
                                    edited = true
                                    saveError = null
                                    selectedIds =
                                        if (isChecked) selectedIds + member.userId
                                        else selectedIds - member.userId
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SharingMembersSkeleton() {
    val label = stringResource(R.string.computers_sharing_loading_members)
    Column(
        Modifier.fillMaxWidth()
            .padding(vertical = 4.dp)
            .semantics { contentDescription = label }
            .testTag("computer-sharing-members-skeleton"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        repeat(3) { index ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OkouSkeletonBlock(Modifier.size(20.dp), cornerRadius = 4.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OkouSkeletonBlock(
                        Modifier.fillMaxWidth(if (index == 1) 0.55f else 0.7f).height(14.dp),
                    )
                    OkouSkeletonBlock(
                        Modifier.fillMaxWidth(if (index == 2) 0.45f else 0.6f).height(12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ComputerRenameSheet(
    deviceId: String,
    confirmedName: String,
    saving: Boolean,
    actionsEnabled: Boolean,
    feedback: androidx.compose.material3.SnackbarHostState,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onSave: (String, (RemoteDeviceMutationResult) -> Unit) -> Unit,
) {
    val draft = remember(deviceId) { RenameDraft(confirmedName) }
    var retainedSelection by remember(deviceId) { mutableStateOf(TextRange(confirmedName.length)) }
    var saveError by remember(deviceId) { mutableStateOf<RemoteDeviceFeedbackKind?>(null) }
    LaunchedEffect(draft, confirmedName, saving) {
        draft.receive(confirmedName, readOnly = saving)
    }
    LaunchedEffect(draft) {
        var lastText = draft.input.text.toString()
        snapshotFlow { draft.input.text.toString() }
            .collect { currentText ->
                if (currentText != lastText) {
                    lastText = currentText
                    saveError = null
                }
            }
    }
    val form = draft.form(confirmedName, actionsEnabled && !saving, RemoteDeviceNameMaxLength)
    val requiredMessage = stringResource(R.string.computers_rename_required)
    val tooLongMessage = stringResource(R.string.computers_rename_too_long)
    val saveFailedMessage = stringResource(UiR.string.chat_rename_save_failed)
    val errorMessage =
        when (form.error) {
            RenameFieldError.Required -> requiredMessage
            RenameFieldError.TooLong -> tooLongMessage
            null -> saveError?.let { stringResource(remoteDeviceFeedbackMessageRes(it)) }
        }
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val submit: () -> Unit = {
        val targetName = form.name
        saveError = null
        onSave(targetName) { result ->
            when (result) {
                RemoteDeviceMutationResult.Succeeded -> {
                    if (normalizedRenameName(draft.input.text) == targetName) {
                        onSaved()
                    } else {
                        draft.receive(targetName, readOnly = true)
                    }
                }
                is RemoteDeviceMutationResult.Failed -> saveError = result.kind
                RemoteDeviceMutationResult.Cancelled -> Unit
            }
        }
    }

    SettingsSheet(
        title = stringResource(R.string.computers_rename),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("computer-rename-sheet"),
        pinActions = true,
        animateSize = true,
        fullScreenInShortWindow = true,
        dismissible = !saving,
        feedback =
            SettingsSheetFeedback(
                feedback,
                SettingsSheetFeedbackPlacement.OutsidePanel,
                manageTimeout = false,
            ),
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.settings_cancel),
                confirmLabel = if (saving) savingLabel else saveLabel,
                cancel = onDismiss,
                confirm = submit,
                confirmEnabled = form.canSave,
                modifier = Modifier.padding(top = OkouFormLayout.ActionGap),
                cancelEnabled = !saving,
                confirmLayoutLabels = listOf(saveLabel, savingLabel),
                confirmPending = saving,
            )
        },
    ) {
        RenameTextField(
            input = draft.input,
            label = stringResource(R.string.computers_rename_label),
            retainedSelection = { retainedSelection },
            retainSelection = { retainedSelection = it },
            readOnly = !actionsEnabled && !saving,
            message = errorMessage,
            hasError = errorMessage != null,
            supportReferences = listOf(requiredMessage, tooLongMessage, saveFailedMessage),
            submit = if (form.canSave) submit else null,
            modifier = Modifier.testTag("computer-rename-input"),
        )
    }
}

@Composable
private fun ComputerDetailRow(
    title: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    destructive: Boolean = false,
    showChevron: Boolean = true,
    trailingContent: (@Composable () -> Unit)? =
        if (showChevron) ({ Icon(painterResource(UiR.drawable.okou_ic_chevron_right), null) })
        else null,
) {
    val shapes = workspaceToolListItemShapes()
    val colors =
        ListItemDefaults.colors(
            containerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
        )
    ListItem(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().semantics { role = Role.Button },
        enabled = enabled,
        supportingContent = supportingText?.let { { Text(it) } },
        trailingContent = trailingContent,
        shapes = shapes,
        colors = colors,
    ) {
        Text(
            title,
            color =
                if (destructive && enabled) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
    }
}

@Composable
private fun ComputerSectionDivider() {
    Spacer(Modifier.height(16.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Spacer(Modifier.height(16.dp))
}

@Composable
private fun ComputerDetailSkeleton(modifier: Modifier = Modifier) {
    val label = stringResource(R.string.computers_loading)
    Row(
        modifier.fillMaxWidth().semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OkouSkeletonBlock(Modifier.size(48.dp), cornerRadius = 12.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OkouSkeletonBlock(Modifier.widthIn(max = 220.dp).fillMaxWidth().height(24.dp))
            OkouSkeletonBlock(Modifier.widthIn(max = 300.dp).fillMaxWidth().height(14.dp))
        }
    }
}

@Composable
private fun sharingSummary(audience: RemoteDeviceSharingAudience): String =
    when (audience) {
        RemoteDeviceSharingAudience.Private -> stringResource(R.string.computers_sharing_only_me)
        RemoteDeviceSharingAudience.Organization ->
            stringResource(R.string.computers_sharing_organization)
        is RemoteDeviceSharingAudience.Members ->
            pluralStringResource(
                R.plurals.computers_sharing_members_count,
                audience.userIds.size,
                audience.userIds.size,
            )
    }
