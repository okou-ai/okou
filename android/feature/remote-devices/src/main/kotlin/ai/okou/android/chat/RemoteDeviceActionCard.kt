package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.SettingsSheet
import ai.okou.android.chat.RemoteDeviceActionModel.BatchCardAction
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.remotedevices.RemoteDeviceDuration
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun rememberRemoteDeviceCardState(
    model: RemoteDeviceActionModel,
    request: RemoteDeviceRequest,
): RemoteDeviceActionModel.CardState {
    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    return remember(model, request) { model.observe(request) }
        .collectAsStateWithLifecycle(
            initialValue = remember(model, request) { model.currentState(request) },
        )
        .value
}

@Composable
fun RemoteDeviceApprovalCard(
    request: RemoteDeviceRequest,
    model: RemoteDeviceActionModel?,
    modifier: Modifier = Modifier,
    reviewFocusRequester: FocusRequester? = null,
    onReviewBatch: (() -> Unit)? = null,
) {
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    RemoteDeviceApprovalCard(
        request = request,
        cardState = rememberRemoteDeviceCardState(model, request),
        model = model,
        modifier = modifier,
        reviewFocusRequester = reviewFocusRequester,
        onReviewBatch = onReviewBatch,
    )
}

@Composable
fun RemoteDeviceApprovalCard(
    request: RemoteDeviceRequest,
    cardState: RemoteDeviceActionModel.CardState,
    model: RemoteDeviceActionModel,
    modifier: Modifier = Modifier,
    reviewFocusRequester: FocusRequester? = null,
    onReviewBatch: (() -> Unit)? = null,
) {
    val status = cardState.status
    if (status == Status.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val note = remoteDeviceStatusNote(status, cardState.followup)
    val directoryFailureNote =
        if (cardState.directoryFailed) ActionStatusNote(UiR.string.conversation_action_check_failed)
        else null

    val initialLoad =
        !cardState.hasLoadedDirectory && cardState.directoryStatus != DirectoryStatus.Failed

    ConversationActionCard(
        RemoteDevicesR.string.chat_remote_access,
        modifier,
        testTag = "remote_device_approval_card",
    ) {
        val batch = request.batch
        if (batch != null) {
            val devices = batch.items.distinctBy { it.deviceId }.size
            val permissions = batch.items.size
            ConversationActionText(
                pluralStringResource(RemoteDevicesR.plurals.chat_remote_devices, devices, devices) +
                    " · " +
                    pluralStringResource(
                        RemoteDevicesR.plurals.chat_remote_permissions,
                        permissions,
                        permissions,
                    ),
            )
            if (status.canRequestGrant && initialLoad) {
                ConversationActionSkeleton(request.key, "remote_device_name_skeleton")
            }
            note?.let { ConversationActionNote(it) }
            directoryFailureNote?.let { ConversationActionNote(it) }
            cardState.batchCardAction?.let { action ->
                val reviewLabel = stringResource(RemoteDevicesR.string.chat_remote_review)
                val approvingLabel = stringResource(RemoteDevicesR.string.chat_remote_approving)
                val continueLabel = stringResource(UiR.string.conversation_action_continue)
                val sendingLabel = stringResource(UiR.string.composer_sending)
                val focusModifier =
                    reviewFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier
                val isContinue =
                    action == BatchCardAction.Continue || action == BatchCardAction.Sending
                ConversationActionButtons {
                    OkouActionButton(
                        label =
                            when (action) {
                                BatchCardAction.Review -> reviewLabel
                                BatchCardAction.Approving -> approvingLabel
                                BatchCardAction.Continue -> continueLabel
                                BatchCardAction.Sending -> sendingLabel
                            },
                        onClick = {
                            if (isContinue) model.continueAccess(request)
                            else onReviewBatch?.invoke()
                        },
                        modifier = focusModifier,
                        enabled =
                            cardState.batchCardActionEnabled &&
                                (isContinue || onReviewBatch != null),
                        layoutLabels =
                            if (isContinue) listOf(continueLabel, sendingLabel)
                            else listOf(reviewLabel, approvingLabel),
                        pending = cardState.batchCardActionBusy,
                    )
                }
            }
        } else {
            if (cardState.deviceName != null) {
                Text(
                    cardState.deviceName,
                    Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            } else if (status.canRequestGrant && initialLoad) {
                ConversationActionSkeleton(request.key, "remote_device_name_skeleton")
            }
            if (cardState.unifiedAccess) {
                ConversationActionText(
                    stringResource(RemoteDevicesR.string.chat_remote_mac_access_scope),
                )
            } else {
                request.service?.let { service ->
                    ConversationActionText(stringResource(service.labelRes()))
                }
            }
            ConversationActionText(request.reason)
            note?.let { ConversationActionNote(it) }
            directoryFailureNote?.let { ConversationActionNote(it) }

            val showAllowActions =
                (status.canRequestGrant && cardState.hasLoadedDirectory) ||
                    status == Status.Approving
            val showContinueAction =
                status == Status.Allowed &&
                    !cardState.followup.isReceipt &&
                    request.callbackPrompt != null
            if (showAllowActions || showContinueAction) {
                val duration = cardState.selectedDuration
                val showDuration =
                    showAllowActions &&
                        (cardState.durations != listOf(RemoteDeviceDuration.HOUR_1) ||
                            duration != RemoteDeviceDuration.HOUR_1)
                if (showDuration) {
                    RemoteDuration(cardState, duration, inline = true) {
                        model.selectDuration(request, it)
                    }
                }
                val allowLabel =
                    stringResource(
                        if (!showDuration && duration == RemoteDeviceDuration.HOUR_1)
                            RemoteDevicesR.string.conversation_action_allow_hour
                        else UiR.string.access_allow,
                    )
                val approvingLabel = stringResource(RemoteDevicesR.string.chat_remote_approving)
                val continueLabel = stringResource(UiR.string.conversation_action_continue)
                val sendingLabel = stringResource(UiR.string.composer_sending)
                val offlineLabel = stringResource(RemoteDevicesR.string.computers_status_offline)
                val approving = status == Status.Approving
                val sending = cardState.followup == FollowupState.Sending
                val primaryLabel =
                    when {
                        request.deviceId in cardState.offlineDeviceIds -> offlineLabel
                        showContinueAction -> if (sending) sendingLabel else continueLabel
                        approving -> approvingLabel
                        else -> allowLabel
                    }
                val layoutLabels =
                    if (showContinueAction) listOf(continueLabel, sendingLabel)
                    else listOf(allowLabel, approvingLabel, offlineLabel)
                ConversationActionButtons {
                    OkouActionButton(
                        label = primaryLabel,
                        onClick = {
                            if (showContinueAction) model.continueAccess(request)
                            else model.allow(request, duration)
                        },
                        enabled =
                            if (showContinueAction) cardState.canContinue
                            else cardState.canAllow && duration in cardState.durations,
                        layoutLabels = layoutLabels,
                        pending = approving || sending,
                    )
                    if (showAllowActions) {
                        OkouActionButton(
                            label = stringResource(UiR.string.settings_cancel),
                            onClick = { model.cancel(request) },
                            enabled = cardState.canCancel,
                            treatment = OkouActionTreatment.Outline,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun RemoteDeviceBatchSheet(
    request: RemoteDeviceRequest,
    cardState: RemoteDeviceActionModel.CardState,
    model: RemoteDeviceActionModel,
    onDismiss: () -> Unit,
) {
    val batch = request.batch ?: return
    val status = cardState.status
    val duration = cardState.selectedDuration
    val approving = status == Status.Approving
    val sending = cardState.followup == FollowupState.Sending
    val busy = approving || sending
    val showAllow = status.canRequestGrant || approving
    val showContinue =
        status == Status.Allowed && !cardState.followup.isReceipt && request.callbackPrompt != null
    val canConfirm = showAllow || showContinue
    val showDuration =
        showAllow &&
            (cardState.durations != listOf(RemoteDeviceDuration.HOUR_1) ||
                duration != RemoteDeviceDuration.HOUR_1)
    val allowLabel =
        stringResource(
            if (!showDuration && duration == RemoteDeviceDuration.HOUR_1)
                RemoteDevicesR.string.conversation_action_allow_hour
            else UiR.string.access_allow,
        )
    val approvingLabel = stringResource(RemoteDevicesR.string.chat_remote_approving)
    val continueLabel = stringResource(UiR.string.conversation_action_continue)
    val sendingLabel = stringResource(UiR.string.composer_sending)
    val footerNote =
        when {
            busy -> null
            cardState.followup == FollowupState.Failed ->
                ActionStatusNote(
                    UiR.string.conversation_action_access_followup_failed,
                    error = true,
                )
            status == Status.ApprovalFailed ->
                ActionStatusNote(RemoteDevicesR.string.chat_remote_approval_failed, error = true)
            cardState.directoryFailed ->
                ActionStatusNote(UiR.string.conversation_action_check_failed)
            else -> null
        }

    SettingsSheet(
        title = stringResource(RemoteDevicesR.string.chat_remote_access),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("remote_device_batch_sheet"),
        fullScreenInShortWindow = true,
        dismissible = !busy,
        pinActions = true,
        animateSize = true,
        actionStatusHeight = okouFormFooterAllowance(),
        actions = {
            OkouFormFooter(
                statusLabels = remoteBatchFooterStatusLabels,
                status = { footerNote?.let { ConversationActionNote(it) } },
            ) {
                OkouFormActions(
                    cancelLabel =
                        stringResource(
                            if (canConfirm) UiR.string.settings_cancel
                            else UiR.string.updates_close,
                        ),
                    confirmLabel =
                        when {
                            showAllow -> if (approving) approvingLabel else allowLabel
                            showContinue -> if (sending) sendingLabel else continueLabel
                            else -> null
                        },
                    cancel = onDismiss,
                    confirm = {
                        if (showContinue) model.continueAccess(request)
                        else model.allow(request, duration)
                    },
                    confirmEnabled =
                        if (showContinue) cardState.canContinue
                        else cardState.canAllow && duration in cardState.durations,
                    cancelEnabled = !busy,
                    confirmLayoutLabels =
                        listOf(allowLabel, approvingLabel, continueLabel, sendingLabel),
                    confirmPending = busy,
                )
            }
        },
    ) {
        batch.items
            .groupBy { it.deviceId }
            .forEach { (id, items) ->
                Text(
                    cardState.names[id] ?: id,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 12.dp),
                )
                items.forEach { item ->
                    val labels = item.operations.map { stringResource(it.labelRes()) }
                    Text(
                        labels.joinToString(" · "),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    ConversationActionText(item.reason)
                    if (id in cardState.offlineDeviceIds) {
                        ConversationActionText(
                            stringResource(RemoteDevicesR.string.computers_status_offline),
                        )
                    } else if (item in cardState.granted) {
                        ConversationActionText(
                            stringResource(RemoteDevicesR.string.chat_remote_allowed),
                        )
                    }
                }
            }
        if (showDuration) {
            RemoteDuration(cardState, duration, inline = false) {
                model.selectDuration(request, it)
            }
        }
    }
}

private fun remoteDeviceStatusNote(status: Status, followup: FollowupState): ActionStatusNote? =
    followupStatusCopy(
        followup,
        failedRes = UiR.string.conversation_action_access_followup_failed,
    )
        ?: when (status) {
            Status.ApprovalFailed ->
                ActionStatusNote(
                    RemoteDevicesR.string.chat_remote_approval_failed,
                    error = true,
                )
            Status.Allowed -> ActionStatusNote(RemoteDevicesR.string.chat_remote_allowed)
            Status.Cancelled -> ActionStatusNote(UiR.string.conversation_action_cancelled)
            else -> null
        }

private val remoteBatchFooterStatusLabels =
    listOf(
        UiR.string.conversation_action_check_failed,
        UiR.string.conversation_action_access_followup_failed,
        RemoteDevicesR.string.chat_remote_approval_failed,
    )

@StringRes
private fun RemoteDeviceService.labelRes(): Int =
    when (this) {
        RemoteDeviceService.CONTROL -> RemoteDevicesR.string.chat_remote_service_control
        RemoteDeviceService.NETWORK -> RemoteDevicesR.string.chat_remote_service_forward
        RemoteDeviceService.EXEC -> RemoteDevicesR.string.chat_remote_service_exec
        RemoteDeviceService.FS -> RemoteDevicesR.string.chat_remote_service_fs
        RemoteDeviceService.FORWARD -> RemoteDevicesR.string.chat_remote_service_forward
        RemoteDeviceService.DESKTOP -> RemoteDevicesR.string.chat_remote_service_desktop
        RemoteDeviceService.RESOURCES -> RemoteDevicesR.string.chat_remote_service_resources
    }

@StringRes
private fun durationLabel(value: RemoteDeviceDuration): Int =
    when (value) {
        RemoteDeviceDuration.HOUR_1 -> UiR.string.access_duration_hour
        RemoteDeviceDuration.HOURS_24 -> UiR.string.access_duration_day
        RemoteDeviceDuration.DAYS_7 -> UiR.string.access_duration_week
        RemoteDeviceDuration.DAYS_14 -> RemoteDevicesR.string.chat_remote_fortnight
        RemoteDeviceDuration.DAYS_30 -> UiR.string.access_duration_month
        RemoteDeviceDuration.ALWAYS -> UiR.string.access_duration_always
    }

@Composable
private fun RemoteDuration(
    state: RemoteDeviceActionModel.CardState,
    duration: RemoteDeviceDuration,
    inline: Boolean,
    choose: (RemoteDeviceDuration) -> Unit,
) {
    if (state.durations.isEmpty()) return
    AccessDurationRow(
        options = state.durations,
        value = duration,
        enabled = state.canAllow,
        label = ::durationLabel,
        contentPadding =
            if (inline) PaddingValues(vertical = 10.dp) else ListItemDefaults.ContentPadding,
        onSelect = choose,
    )
}
