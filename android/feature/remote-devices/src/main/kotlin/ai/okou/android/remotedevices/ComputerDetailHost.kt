package ai.okou.android.remotedevices

import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.GeistFontFamily
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalListPaneFocus
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFieldCheckbox
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouStatusBadge
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadNotice
import ai.okou.android.PaneReadSnackbarHost
import ai.okou.android.RenameFieldError
import ai.okou.android.RenameTextField
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.WorkspaceDetailEmptyPlaceholder
import ai.okou.android.WorkspaceDetailMaxContentWidth
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.OkouValueRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningSpinner
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.designsystem.foundations.okouTitle3
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPaneReadFeedback
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.workspaceDetailHorizontalInset
import ai.okou.android.workspaceDetailTopPadding
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import kotlin.time.TimeMark
import kotlinx.coroutines.launch

private enum class DetailFocusTarget {
    Update,
    Access,
    Sharing,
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
    val inputMode = LocalInputModeManager.current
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

    val scroll = key(selectedId) { rememberScrollState() }
    var filesOpen by key(selectedId) { rememberSavedBoolean() }
    var accessOpen by remember(selectedId) { mutableStateOf(false) }
    val displayedState =
        key(selectedId) {
            retainLivePageContent(interactive || state.deviceById(selectedId) != null, state)
        }
    val local = model?.phone?.uiState()
    val link = local?.link
    val phone = local?.takeIf { it.available && selectedId == ThisPhoneId }
    val device =
        if (phone == null) displayedState.deviceById(selectedId)
        else
            phone.link.deviceIn(displayedState)
                ?: phoneEntry(defaultPhoneDisplayName(stringResource(R.string.phone_title)))
    val expiries = remember(device) { device?.timedExpiries().orEmpty() }
    val now = rememberExpiryClock(expiries)
    val folders = phone?.phone?.folders
    if (filesOpen && phone != null && folders != null) {
        PhoneFilesPage(
            files = folders,
            modifier = modifier,
            enabled = actionsEnabled,
            status = phone.status,
            policy = device?.controlPolicy(now),
            onBack = { filesOpen = false },
            onAccess = {
                filesOpen = false
                accessOpen = true
            },
        )
        return
    }

    key(selectedId) {
        val canManagePhone = phone == null || phone.link.canUnlink
        // A phone's cards stand 16 dp from the screen's edges, as every grouped page's do.
        val inset = if (wide) workspaceDetailHorizontalInset(true) else OkouSpace.lg
        val topPadding = workspaceDetailTopPadding(wide)
        val dates = rememberLocalActivityDates()

        val editor = model?.editor?.takeIf { it.availableFor(device) }
        var deleteDialogOpen by remember(device?.id, phone?.link) { mutableStateOf(false) }
        var deleteError by remember { mutableStateOf<RemoteDeviceFeedbackKind?>(null) }
        var updateDialogOpen by remember { mutableStateOf(false) }
        var restoreFocus by remember { mutableStateOf<DetailFocusTarget?>(null) }
        val updateFocus = remember { FocusRequester() }
        val sharingFocus = remember { FocusRequester() }
        val accessFocus = remember { FocusRequester() }
        var usageOpen by remember { mutableStateOf(false) }
        var openingChat by remember { mutableStateOf(false) }
        var chatFailed by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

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
        val deleteVisible = deleteDialogOpen && device != null && device.canManage && canManagePhone
        val accessVisible = accessOpen && device?.controlPolicy(now) != null
        val usageVisible =
            usageOpen && device != null && displayedState.resourceHost(device) != null
        val modalVisible =
            updateVisible || accessVisible || editor != null || deleteVisible || usageVisible
        LaunchedEffect(
            updateDialogOpen,
            updateVisible,
            deleteDialogOpen,
            deleteVisible,
            accessOpen,
            accessVisible,
            usageOpen,
            usageVisible,
        ) {
            if (accessOpen && !accessVisible) accessOpen = false
            if (usageOpen && !usageVisible) usageOpen = false
            if (updateDialogOpen && !updateVisible) updateDialogOpen = false
            if (deleteDialogOpen && !deleteVisible) {
                deleteDialogOpen = false
                deleteError = null
            }
        }
        fun closeEditor(current: ComputerEditor) {
            model?.closeEditor(current)
            if (current is ComputerEditor.Sharing) restoreFocus = DetailFocusTarget.Sharing
        }
        if (editor != null && editor.result == RemoteDeviceMutationResult.Succeeded) {
            LaunchedWhenInteractive(editor) { closeEditor(editor) }
        }
        val canFocusUpdate =
            device != null &&
                device.canManage &&
                device.software != null &&
                latestRelease != null &&
                hasUpdate &&
                !updating
        val canFocusSharing = device != null && device.canShare && device.sharing != null
        val canFocusAccess =
            restoreFocus == DetailFocusTarget.Access &&
                device?.controlPolicy(now) != null &&
                LocalListPaneFocus.current?.value != true
        val policyPending = device != null && device.id in displayedState.pendingPolicyDeviceIds
        val waitingForAccess = canFocusAccess && policyPending
        LaunchedWhenInteractive(
            restoreFocus,
            canFocusUpdate,
            canFocusSharing,
            canFocusAccess,
            enabled =
                restoreFocus != null &&
                    !modalVisible &&
                    !waitingForAccess &&
                    LocalWindowInfo.current.isWindowFocused,
        ) {
            val target = restoreFocus ?: return@LaunchedWhenInteractive
            val requester =
                when (target) {
                    DetailFocusTarget.Update -> updateFocus.takeIf { canFocusUpdate }
                    DetailFocusTarget.Sharing -> sharingFocus.takeIf { canFocusSharing }
                    DetailFocusTarget.Access -> accessFocus.takeIf { canFocusAccess }
                }
            requester?.restoreFocusIfKeyboard(inputMode)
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
                    displayedState.detailFeedback.firstOrNull { it.value.deviceId == device?.id }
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

        val changing =
            device != null &&
                (policyPending ||
                    device.id in displayedState.pendingSharingDeviceIds ||
                    device.id in displayedState.pendingRenameDeviceIds ||
                    device.id in displayedState.pendingDeleteDeviceIds)

        // iOS `ComputerDetails`: white cards on the grouped ground, with the computer's management
        // in the bar's menu.
        val ground = LocalOkouColors.current.groupedBackground
        Column(
            modifier.fillMaxSize().pageGround(ground).onFocusChanged {
                // A keyboard user may move on while the policy write disables the access row.
                if (waitingForAccess && it.hasFocus) restoreFocus = null
            },
        ) {
            WorkspaceDetailTopBar(
                title =
                    stringResource(
                        if (phone == null) R.string.computers_details else R.string.phone_title,
                    ),
                onBack = onBack.takeUnless { wide },
                noBackTitleStartInset = inset,
                containerColor = ground,
                actions = {
                    if (device != null && model != null && canManagePhone) {
                        ComputerManageMenu(
                            device = device,
                            local = phone != null,
                            enabled =
                                actionsEnabled &&
                                    !changing &&
                                    (phone != null || link.canManageRemotely(device)) &&
                                    phone?.status != AndroidNodeHostStatus.Stopping,
                            busy = openingChat,
                            holdFocusReturn = modalVisible,
                            onNewChat =
                                onNewChat
                                    ?.takeIf { device.isLinkedComputer }
                                    ?.let { open ->
                                        {
                                            openingChat = true
                                            chatFailed = false
                                            scope.launch {
                                                try {
                                                    chatFailed =
                                                        !open(device.id, device.displayName)
                                                } finally {
                                                    openingChat = false
                                                }
                                            }
                                        }
                                    },
                            onUsage =
                                { usageOpen = true }.takeIf {
                                    displayedState.resourceHost(device) != null
                                },
                            onRename = {
                                restoreFocus = null
                                model.openEditor(
                                    ComputerEditor.Rename(device.id, device.displayName),
                                )
                            },
                            onDelete = {
                                restoreFocus = null
                                deleteError = null
                                deleteDialogOpen = true
                            },
                        )
                    }
                },
            )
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
                    val sharingPending = device.id in displayedState.pendingSharingDeviceIds
                    val renamePending = device.id in displayedState.pendingRenameDeviceIds
                    val deletePending = device.id in displayedState.pendingDeleteDeviceIds
                    val mutating = policyPending || sharingPending || renamePending || deletePending
                    val controlPolicy = device.controlPolicy(now)

                    Column(
                        Modifier.widthIn(max = WorkspaceDetailMaxContentWidth)
                            .fillMaxWidth()
                            .verticalScroll(scroll)
                            .pageBottomInset()
                            .padding(horizontal = inset)
                            .padding(top = OkouSpace.sm, bottom = OkouSpace.xxl)
                            .testTag("computer-detail"),
                        verticalArrangement = Arrangement.spacedBy(OkouSpace.xxl),
                    ) {
                        SettingsGroup {
                            Column(
                                Modifier.fillMaxWidth().padding(OkouListDefaults.RowEdge),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
                            ) {
                                ComputerIdentityHeader(device, presence, dates, phone)
                                if (phone != null) {
                                    PhoneActions(
                                        phone,
                                        model,
                                        actionsEnabled && !mutating,
                                    )
                                } else
                                    ComputerSessionActions(
                                        device = device,
                                        state = displayedState,
                                        onOpen = { mode ->
                                            model?.openSession(
                                                device.id,
                                                mode,
                                                ComputerSessionOrigin.Detail,
                                            )
                                        },
                                        enabled =
                                            model != null &&
                                                actionsEnabled &&
                                                !mutating &&
                                                !openingChat,
                                    )
                                if (chatFailed) {
                                    Text(
                                        stringResource(R.string.computer_chat_failed),
                                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }

                        if (phone != null) {
                            PhoneConnection(
                                phone,
                                actionsEnabled && !mutating,
                                onUnlink = { deleteDialogOpen = true },
                                onRetryUnlink = {
                                    model.unlinkPhone(phone.link) { onDeleted(selectedId) }
                                },
                                unlinkOpen = deleteVisible,
                            )
                        }
                        val help = computerConnectionHelp(device, presence)
                        if (help != null && !device.isAndroidHost) {
                            ComputerHelpCard(
                                help = help,
                                macPermissions =
                                    device.canManage &&
                                        device.software?.product ==
                                            RemoteDeviceSoftwareProduct.DESKTOP &&
                                        presence?.state == RemoteDeviceHostLiveState.Offline,
                                checking = displayedState.directoryRefreshing || presenceChecking,
                                enabled = actionsEnabled,
                                onCheck = { model?.checkConnection(device.id) },
                            )
                        }

                        if (
                            device.canManage && device.software != null && (updating || hasUpdate)
                        ) {
                            ComputerUpdateCard(
                                software = device.software,
                                latestRelease = latestRelease,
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

                        val networkOn = device.isForwardAccessAllowed(now)
                        if (controlPolicy != null || networkOn) {
                            val canChange = actionsEnabled && !policyPending && !deletePending
                            ComputerAgentAccessSection(
                                local = phone != null,
                                files = folders,
                                onFiles = { filesOpen = true },
                                value =
                                    remoteDeviceControlPolicyLabel(
                                        controlPolicy ?: RemoteDeviceControlPolicy.Ask,
                                        now,
                                        dates,
                                    ),
                                networkOn = networkOn,
                                pending = policyPending,
                                accessEnabled = canChange && controlPolicy != null,
                                networkEnabled = canChange,
                                accessFocus = accessFocus,
                                onOpenAccess = {
                                    restoreFocus = null
                                    accessOpen = true
                                },
                                onStopNetwork = {
                                    model?.changePolicy(
                                        device.id,
                                        RemoteDevicePolicyChoice.StopNetwork,
                                    )
                                },
                            )
                        } else if (folders != null) {
                            SettingsSection(
                                stringResource(R.string.phone_permissions),
                                footer = stringResource(R.string.phone_handlers),
                            ) {
                                SettingsGroup {
                                    PhoneFilesRow(folders, actionsEnabled && !mutating) {
                                        filesOpen = true
                                    }
                                }
                            }
                        }

                        if (phone == null)
                            ComputerConnectionDetails(
                                device = device,
                                presence = presence,
                                dates = dates,
                                sharingEnabled =
                                    actionsEnabled && !sharingPending && !deletePending,
                                sharingFocus = sharingFocus,
                                onOpenSharing = {
                                    restoreFocus = null
                                    model?.openEditor(
                                        ComputerEditor.Sharing(device.id, currentUserId),
                                    )
                                },
                            )
                    }

                    if (usageVisible && model != null) {
                        ComputerUsageMonitor(device, model) { usageOpen = false }
                    }

                    if (accessVisible && controlPolicy != null) {
                        ComputerAccessSheet(
                            device = device,
                            allowGrants = link.allowsGrants(device),
                            active =
                                controlPolicy is RemoteDeviceControlPolicy.Allow ||
                                    controlPolicy is RemoteDeviceControlPolicy.Partial,
                            enabled = actionsEnabled && !policyPending && !deletePending,
                            onChoose = { choice ->
                                accessOpen = false
                                restoreFocus = DetailFocusTarget.Access
                                model?.changePolicy(device.id, choice)
                            },
                            onDismiss = {
                                accessOpen = false
                                restoreFocus = DetailFocusTarget.Access
                            },
                        )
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

                    if (editor is ComputerEditor.Sharing && device.sharing != null) {
                        ComputerSharingSheet(
                            editor = editor,
                            currentAudience = device.sharing,
                            currentUserId = currentUserId,
                            members = displayedState.orgMembers,
                            loadingMembers = displayedState.orgMembersLoading,
                            orgMembersStartedAt = displayedState.orgMembersStartedAt,
                            membersFailed = displayedState.orgMembersFailed,
                            saving = sharingPending,
                            actionsEnabled = actionsEnabled,
                            feedback = detailSnackbar,
                            onDismiss = { if (!sharingPending) closeEditor(editor) },
                            onSave = { audience ->
                                model.saveSharing(device.id, audience) { editor.result = it }
                            },
                        )
                    }

                    if (editor is ComputerEditor.Rename) {
                        ComputerRenameDialog(
                            editor = editor,
                            local = phone != null,
                            confirmedName = device.displayName,
                            saving = renamePending,
                            actionsEnabled = actionsEnabled,
                            onDismiss = { if (!renamePending) closeEditor(editor) },
                            onSave = { nextName ->
                                model.renameDevice(device.id, nextName) {
                                    editor.finish(nextName, it)
                                }
                            },
                        )
                    }

                    if (deleteVisible && phone != null) {
                        OkouConfirmationDialog(
                            title = stringResource(R.string.phone_unlink_title, device.displayName),
                            confirm = stringResource(R.string.phone_unlink),
                            destructive = true,
                            confirmEnabled =
                                actionsEnabled &&
                                    !mutating &&
                                    phone.status != AndroidNodeHostStatus.Stopping,
                            onDismiss = { deleteDialogOpen = false },
                            onConfirm = {
                                deleteDialogOpen = false
                                model.unlinkPhone(phone.link) { onDeleted(selectedId) }
                            },
                        ) {
                            Text(
                                stringResource(
                                    if (phone.link == PhoneLink.Corrupt) R.string.phone_corrupt
                                    else R.string.phone_unlink_body,
                                ),
                            )
                        }
                    } else if (deleteVisible) {
                        OkouConfirmationDialog(
                            title =
                                stringResource(R.string.computers_delete_title, device.displayName),
                            confirm = stringResource(UiR.string.okou_action_delete),
                            onDismiss = {
                                if (!deletePending) {
                                    deleteDialogOpen = false
                                    deleteError = null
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
                            pendingConfirmLabel = stringResource(UiR.string.okou_action_deleting),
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
                            Text(stringResource(R.string.computers_delete_body))
                        }
                    }
                }

                if (!modalVisible) {
                    PaneReadSnackbarHost(
                        snackbar = detailSnackbar,
                        modifier =
                            Modifier.align(Alignment.BottomCenter)
                                .pageBottomInset()
                                .padding(bottom = 8.dp),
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
    local: PhoneUiState?,
) {
    val colors = MaterialTheme.colorScheme
    val statusText =
        if (local != null) stringResource(local.status.phoneLabel())
        else remoteDeviceStatusLine(device, presence, dates)
    val dotColor = local?.dotColor() ?: remoteDeviceStatusDotColor(device, presence)
    // iOS `ComputerDetails`: the computer's mark, its name in Title 3 and its status, centred
    // above the session actions.
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
    ) {
        ComputerPicture(device, ComputerDetailPictureWidth)
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        ) {
            Text(
                device.displayName,
                style = okouTitle3(GeistFontFamily).copy(textAlign = TextAlign.Center),
                modifier = Modifier.semantics { heading() },
            )
            if (statusText != null) {
                OkouStatusBadge(
                    text = statusText,
                    dotColor = dotColor,
                    style = MaterialTheme.typography.bodySmall.copy(textAlign = TextAlign.Center),
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The bar's menu for one computer (iOS "Manage computer"): what else it can do, then its name and
 * its removal for the person it belongs to.
 */
@Composable
private fun ComputerManageMenu(
    device: RemoteDeviceItem,
    local: Boolean,
    enabled: Boolean,
    busy: Boolean,
    holdFocusReturn: Boolean,
    onNewChat: (() -> Unit)?,
    onUsage: (() -> Unit)?,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    if (onNewChat == null && onUsage == null && !device.canManage) return
    val newChat = stringResource(R.string.computer_new_chat)
    val usage = stringResource(R.string.computer_usage)
    val rename = stringResource(if (local) R.string.phone_rename else R.string.computers_rename)
    val delete = stringResource(if (local) R.string.phone_unlink else R.string.computers_delete)
    SettingsMenuTrigger(
        enabled = enabled && !busy,
        holdFocusReturn = holdFocusReturn || !LocalWindowInfo.current.isWindowFocused,
        menu = { expanded, close ->
            fun item(label: String, destructive: Boolean = false, action: () -> Unit) =
                WorkspaceMenuItem(label, destructive = destructive) {
                    close()
                    action()
                }
            val uses =
                listOfNotNull(
                    onNewChat?.let { item(newChat, action = it) },
                    onUsage?.let { item(usage, action = it) },
                )
            val manages =
                if (device.canManage)
                    listOfNotNull(
                        if (device.id == ThisPhoneId) null else item(rename, action = onRename),
                        item(delete, destructive = true, action = onDelete),
                    )
                else emptyList()
            WorkspaceMenu(
                expanded = expanded,
                items = if (expanded) uses + manages else emptyList(),
                close = close,
                separatorBefore = uses.size.takeIf { it > 0 && manages.isNotEmpty() },
            )
        },
    ) { trigger, open ->
        IconButton(
            onClick = open,
            enabled = enabled && !busy,
            modifier = trigger.testTag("computer-manage"),
            colors =
                IconButtonDefaults.iconButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
        ) {
            if (busy) {
                OkouCircularProgressIndicator(
                    Modifier.size(OkouIconSize.standard),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    strokeWidth = OkouSpace.two,
                )
            } else {
                Icon(
                    painterResource(UiR.drawable.okou_ic_more_vert),
                    stringResource(
                        if (local) UiR.string.chat_more_actions else R.string.computers_manage,
                    ),
                    Modifier.size(OkouIconSize.standard),
                )
            }
        }
    }
}

/** iOS `ComputerDetails.help`: why no session can open now, or null when one can. */
@StringRes
private fun computerConnectionHelp(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
): Int? {
    // Nothing is known to be wrong before the first check answers.
    if (presence?.state == RemoteDeviceHostLiveState.Checking) return null
    val reachable = device.sharedWithMe || presence?.state == RemoteDeviceHostLiveState.Online
    return when {
        !device.supportsTunnelV3 || !device.serviceSessions -> R.string.computers_help_update
        !reachable -> R.string.computers_help_offline
        ComputerMode.entries.none { it.supportedBy(device) } -> R.string.computers_help_no_sessions
        else -> null
    }
}

@Composable
private fun ComputerHelpCard(
    @StringRes help: Int,
    macPermissions: Boolean,
    checking: Boolean,
    enabled: Boolean,
    onCheck: () -> Unit,
) {
    SettingsGroup {
        Column(
            Modifier.fillMaxWidth().padding(OkouListDefaults.RowContentPadding),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
        ) {
            Text(stringResource(help), style = MaterialTheme.typography.bodyMedium)
            if (macPermissions) MacPermissionHelp()
        }
        SettingsDivider(startInset = OkouListDefaults.DividerInset)
        OkouValueRow(
            stringResource(R.string.computers_setup_check),
            value = null,
            onClick = onCheck,
            enabled = enabled && !checking,
            showChevron = false,
        )
    }
}

@Composable
private fun ComputerUpdateCard(
    software: RemoteDeviceSoftwareInfo,
    latestRelease: String?,
    updating: Boolean,
    canTriggerUpdate: Boolean,
    updateFocus: FocusRequester,
    onRequestUpdate: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    if (!updating && latestRelease == null) return
    SettingsGroup {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = OkouControl.listRow)
                .padding(OkouListDefaults.RowContentPadding),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (updating) {
                // The computer is working on its update: the running mark, not a loading spinner.
                Row(
                    Modifier.testTag("computer-updating-indicator"),
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OkouRunningSpinner()
                    Text(
                        stringResource(R.string.computers_updating),
                        style = typography.bodyLarge,
                        color = colors.onSurfaceVariant,
                    )
                }
            } else if (latestRelease != null) {
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
                ) {
                    Text(
                        stringResource(R.string.computers_update_available),
                        style = typography.bodyLarge,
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
    local: Boolean,
    files: PhoneFolders?,
    onFiles: () -> Unit,
    value: String,
    networkOn: Boolean,
    pending: Boolean,
    accessEnabled: Boolean,
    networkEnabled: Boolean,
    accessFocus: FocusRequester,
    onOpenAccess: () -> Unit,
    onStopNetwork: () -> Unit,
) {
    SettingsSection(
        stringResource(if (local) R.string.phone_permissions else R.string.computers_agent_access),
        footer =
            stringResource(if (local) R.string.phone_handlers else R.string.computers_access_note),
    ) {
        SettingsGroup {
            SettingsRow(
                title =
                    stringResource(
                        if (local) R.string.computers_agent_access
                        else R.string.computers_computer_access,
                    ),
                leading = { SettingsIcon(UiR.drawable.okou_ic_shield_check) },
                value = value,
                onClick = onOpenAccess,
                enabled = accessEnabled,
                valueLeading =
                    if (!pending) null
                    else {
                        {
                            OkouCircularProgressIndicator(
                                Modifier.size(OkouIconSize.inline),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                strokeWidth = OkouSpace.two,
                            )
                        }
                    },
                modifier =
                    Modifier.focusRequester(accessFocus).testTag("computer-agent-access-row"),
            )
            if (files != null) {
                SettingsDivider()
                PhoneFilesRow(files, networkEnabled, onFiles)
            }
            if (networkOn) {
                SettingsDivider()
                SettingsRow(
                    title = stringResource(R.string.computers_policy_stop_network),
                    leading = { Spacer(Modifier.size(OkouListDefaults.LeadingSlot)) },
                    onClick = onStopNetwork,
                    enabled = networkEnabled,
                    showChevron = false,
                    modifier = Modifier.testTag("computer-stop-network"),
                )
            }
        }
    }
}

@Composable
private fun ComputerConnectionDetails(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
    dates: LocalActivityDates,
    sharingEnabled: Boolean,
    sharingFocus: FocusRequester,
    onOpenSharing: () -> Unit,
) {
    val system = device.platform(presence)
    val client =
        device.software?.let {
            stringResource(
                R.string.computers_software_version,
                stringResource(
                    when (it.product) {
                        RemoteDeviceSoftwareProduct.DESKTOP -> R.string.computers_product_desktop
                        RemoteDeviceSoftwareProduct.NODE -> R.string.computers_product_node
                    },
                ),
                it.version,
            )
        }
    val lastSeen =
        formatRemoteDeviceLastSeen(presence?.lastSeenAt ?: device.latestConnectionSeenAt, dates)
            .takeUnless {
                device.sharedWithMe || presence?.state == RemoteDeviceHostLiveState.Online
            }
    SettingsSection(stringResource(R.string.computers_connection_details)) {
        SettingsGroup {
            if (system != null) {
                OkouValueRow(stringResource(R.string.computers_system), system)
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
            }
            if (client != null) {
                OkouValueRow(stringResource(R.string.computers_client), client)
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
            }
            val editable = device.canShare && device.sharing != null
            OkouValueRow(
                stringResource(R.string.computers_sharing),
                when {
                    device.sharedWithMe -> stringResource(R.string.computers_status_shared)
                    device.sharing != null -> sharingSummary(device.sharing)
                    else -> stringResource(UiR.string.okou_access_only_me)
                },
                onClick = onOpenSharing.takeIf { editable },
                enabled = !editable || sharingEnabled,
                modifier =
                    if (editable)
                        Modifier.focusRequester(sharingFocus).testTag("computer-sharing-row")
                    else Modifier,
            )
            if (lastSeen != null) {
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                OkouValueRow(stringResource(R.string.computers_last_seen_label), lastSeen)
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
    editor: ComputerEditor.Sharing,
    currentAudience: RemoteDeviceSharingAudience,
    currentUserId: String?,
    members: List<WorkspaceMemberSummary>?,
    loadingMembers: Boolean,
    orgMembersStartedAt: TimeMark?,
    membersFailed: Boolean,
    saving: Boolean,
    actionsEnabled: Boolean,
    feedback: androidx.compose.material3.SnackbarHostState,
    onDismiss: () -> Unit,
    onSave: (RemoteDeviceSharingAudience) -> Unit,
) {
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val otherMembers =
        remember(members, currentUserId) { visibleSharingMembers(members, currentUserId) }
    val visibleMemberIds =
        remember(members, otherMembers) {
            if (members == null) null else otherMembers.mapTo(mutableSetOf()) { it.userId }
        }
    val form = editor.form(currentAudience, visibleMemberIds, actionsEnabled && !saving)
    val showMembersSkeleton =
        form.mode == SharingAudienceMode.Members &&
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
                    editor.saveError?.let { kind ->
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
                        editor.result = null
                        onSave(form.audience)
                    },
                    confirmEnabled = form.canSave,
                    cancelEnabled = !saving,
                    confirmLayoutLabels = listOf(saveLabel, savingLabel),
                    confirmPending = saving,
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SettingsGroup {
                Column(Modifier.selectableGroup()) {
                    SharingAudienceMode.entries.forEachIndexed { index, audience ->
                        if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                        OkouCheckRow(
                            title =
                                stringResource(
                                    when (audience) {
                                        SharingAudienceMode.Private ->
                                            UiR.string.okou_access_only_me
                                        SharingAudienceMode.Organization ->
                                            R.string.computers_sharing_organization
                                        SharingAudienceMode.Members ->
                                            R.string.computers_sharing_specific_members
                                    },
                                ),
                            selected = form.mode == audience,
                            enabled = actionsEnabled && !saving,
                            onClick = {
                                editor.selectMode(audience, currentAudience, visibleMemberIds)
                            },
                        )
                    }
                }
            }
            if (form.mode == SharingAudienceMode.Members) {
                OkouSectionHeader(
                    stringResource(R.string.computers_sharing_choose_members),
                    Modifier.padding(top = OkouSpace.lg, bottom = OkouSpace.xs),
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
                            Modifier.padding(
                                vertical = OkouSpace.sm,
                                horizontal = OkouListDefaults.RowEdge,
                            ),
                        )
                    }
                    otherMembers.isEmpty() -> {
                        Text(
                            stringResource(R.string.computers_sharing_no_members),
                            Modifier.padding(
                                vertical = OkouSpace.sm,
                                horizontal = OkouListDefaults.RowEdge,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    else -> {
                        SettingsGroup {
                            Column(Modifier.padding(horizontal = OkouSpace.xs)) {
                                for (member in otherMembers) {
                                    val checked = member.userId in form.selectedIds
                                    val rowEnabled =
                                        actionsEnabled &&
                                            !saving &&
                                            (checked ||
                                                form.selectedIds.size <
                                                    RemoteDeviceSharingMaxMembers)
                                    OkouFieldCheckbox(
                                        label = member.displayName,
                                        checked = checked,
                                        enabled = rowEnabled,
                                        supportingText =
                                            member.email.takeIf { it != member.displayName },
                                    ) { isChecked ->
                                        editor.toggleMember(
                                            member.userId,
                                            isChecked,
                                            currentAudience,
                                            visibleMemberIds,
                                        )
                                    }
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
private fun ComputerRenameDialog(
    editor: ComputerEditor.Rename,
    local: Boolean,
    confirmedName: String,
    saving: Boolean,
    actionsEnabled: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val draft = editor.draft
    LaunchedEffect(draft, confirmedName, saving) {
        draft.receive(confirmedName, readOnly = saving)
    }
    LaunchedEffect(draft) {
        var lastText = draft.input.text.toString()
        snapshotFlow { draft.input.text.toString() }
            .collect { currentText ->
                if (currentText != lastText) {
                    lastText = currentText
                    if (editor.saveError != null) editor.result = null
                }
            }
    }
    val form = draft.form(confirmedName, actionsEnabled && !saving, RemoteDeviceNameMaxLength)
    val requiredMessage = stringResource(UiR.string.okou_name_required)
    val tooLongMessage = stringResource(R.string.computers_rename_too_long)
    val saveFailedMessage = stringResource(UiR.string.chat_rename_save_failed)
    val errorMessage =
        when (form.error) {
            RenameFieldError.Required -> requiredMessage
            RenameFieldError.TooLong -> tooLongMessage
            null -> editor.saveError?.let { stringResource(remoteDeviceFeedbackMessageRes(it)) }
        }
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val submit: () -> Unit = {
        editor.result = null
        onSave(form.name)
    }

    // iOS renames in an alert with one field.
    OkouConfirmationDialog(
        title = stringResource(if (local) R.string.phone_rename else R.string.computers_rename),
        confirm = saveLabel,
        onDismiss = onDismiss,
        onConfirm = submit,
        confirmEnabled = form.canSave,
        dismissEnabled = !saving,
        pendingConfirmLabel = savingLabel,
        confirmPending = saving,
    ) {
        RenameTextField(
            input = draft.input,
            label =
                stringResource(if (local) R.string.phone_name else R.string.computers_rename_label),
            retainedSelection = { editor.selection },
            retainSelection = { editor.selection = it },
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
private fun ComputerDetailSkeleton(modifier: Modifier = Modifier) {
    val label = stringResource(R.string.computers_loading)
    // The outline of the centred identity header that replaces it.
    Column(
        modifier.fillMaxWidth().semantics { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
    ) {
        OkouSkeletonBlock(
            Modifier.width(ComputerDetailPictureWidth).aspectRatio(COMPUTER_PICTURE_RATIO),
        )
        OkouSkeletonBlock(Modifier.widthIn(max = 220.dp).fillMaxWidth(0.6f).height(24.dp))
        OkouSkeletonBlock(Modifier.widthIn(max = 160.dp).fillMaxWidth(0.4f).height(14.dp))
    }
}

@Composable
private fun sharingSummary(audience: RemoteDeviceSharingAudience): String =
    when (audience) {
        RemoteDeviceSharingAudience.Private -> stringResource(UiR.string.okou_access_only_me)
        RemoteDeviceSharingAudience.Organization ->
            stringResource(R.string.computers_sharing_organization)
        is RemoteDeviceSharingAudience.Members ->
            pluralStringResource(
                R.plurals.computers_sharing_members_count,
                audience.userIds.size,
                audience.userIds.size,
            )
    }
