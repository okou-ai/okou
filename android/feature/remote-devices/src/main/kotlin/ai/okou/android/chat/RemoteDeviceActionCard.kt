package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.content.OkouApprovalStatusRow
import ai.okou.android.designsystem.components.content.OkouApprovalTone
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.remotedevices.RemoteDeviceDuration
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
    val note =
        remoteDeviceStatusNote(status, cardState.followup)
            ?: ActionStatusNote(CardsR.string.conversation_action_check_failed).takeIf {
                cardState.directoryFailed
            }
    val initialLoad =
        status.canRequestGrant &&
            !cardState.hasLoadedDirectory &&
            cardState.directoryStatus != DirectoryStatus.Failed
    val summary =
        when {
            status == Status.Approving ->
                stringResource(RemoteDevicesR.string.chat_remote_approving)
            cardState.followup == FollowupState.Sending ->
                stringResource(UiR.string.composer_sending)
            note != null -> stringResource(note.labelRes)
            initialLoad -> stringResource(CardsR.string.conversation_approval_loading)
            else -> stringResource(CardsR.string.conversation_approval_waiting)
        }
    val batch = request.batch
    val subtitle =
        if (batch == null) cardState.deviceName
        else {
            val devices = batch.items.distinctBy { it.deviceId }.size
            val permissions = batch.items.size
            pluralStringResource(RemoteDevicesR.plurals.chat_remote_devices, devices, devices) +
                " · " +
                pluralStringResource(
                    RemoteDevicesR.plurals.chat_remote_permissions,
                    permissions,
                    permissions,
                )
        }
    // A batch is reviewed in the conversation's own sheet, which forgets the chosen duration when
    // it closes; once there is nothing left to review, its card opens the same facts here.
    val reviews = onReviewBatch?.takeIf {
        cardState.batchCardAction != null && cardState.batchCardActionEnabled
    }
    ConversationApprovalCard(
        title = stringResource(RemoteDevicesR.string.chat_remote_access),
        icon = UiR.drawable.okou_ic_computer,
        subtitle = subtitle,
        status = summary,
        testTag = "remote_device_approval_card",
        modifier = modifier,
        wrapsDetails = batch != null,
        focusRequester = reviewFocusRequester,
        enabled = !initialLoad,
        onOpen = reviews,
    ) { close ->
        RemoteDeviceSheet(request, cardState, model, note, close)
    }
}

/** The review of a request for several devices, in the conversation's one review sheet. */
@Composable
fun RemoteDeviceBatchSheet(
    request: RemoteDeviceRequest,
    cardState: RemoteDeviceActionModel.CardState,
    model: RemoteDeviceActionModel,
    onDismiss: () -> Unit,
) {
    if (request.batch == null) return
    val note =
        remoteDeviceStatusNote(cardState.status, cardState.followup)
            ?: ActionStatusNote(CardsR.string.conversation_action_check_failed).takeIf {
                cardState.directoryFailed
            }
    RemoteDeviceSheet(request, cardState, model, note, onDismiss)
}

@Composable
private fun RemoteDeviceSheet(
    request: RemoteDeviceRequest,
    cardState: RemoteDeviceActionModel.CardState,
    model: RemoteDeviceActionModel,
    note: ActionStatusNote?,
    close: () -> Unit,
) {
    val status = cardState.status
    val batch = request.batch
    val duration = cardState.choice.duration
    val approving = status == Status.Approving
    val sending = cardState.followup == FollowupState.Sending
    val showAllow =
        (status.canRequestGrant && (batch != null || cardState.hasLoadedDirectory)) || approving
    val showContinue =
        status == Status.Allowed && !cardState.followup.isReceipt && request.callbackPrompt != null
    val showDuration =
        showAllow &&
            (cardState.durations != listOf(RemoteDeviceDuration.HOUR_1) ||
                duration != RemoteDeviceDuration.HOUR_1)
    ConversationApprovalSheet(
        title = stringResource(RemoteDevicesR.string.chat_remote_access),
        onDismiss = close,
        modifier = if (batch != null) Modifier.testTag("remote_device_batch_sheet") else Modifier,
        dismissible = !approving && !sending,
        footer = {
            if (!showAllow && !showContinue) {
                ConversationApprovalDone(close)
                return@ConversationApprovalSheet
            }
            val allowLabel =
                stringResource(
                    if (!showDuration && duration == RemoteDeviceDuration.HOUR_1)
                        UiR.string.okou_access_allow_hour
                    else UiR.string.access_allow,
                )
            val approvingLabel = stringResource(RemoteDevicesR.string.chat_remote_approving)
            val continueLabel = stringResource(CardsR.string.conversation_action_continue)
            val sendingLabel = stringResource(UiR.string.composer_sending)
            val offlineLabel = stringResource(RemoteDevicesR.string.computers_status_offline)
            ConversationApprovalActions {
                if (showAllow && batch == null) {
                    OkouActionButton(
                        label = stringResource(CardsR.string.conversation_action_cancel_request),
                        onClick = { model.cancel(request) },
                        enabled = cardState.canCancel,
                        treatment = OkouActionTreatment.Outline,
                    )
                }
                OkouActionButton(
                    label =
                        when {
                            batch == null && request.deviceId in cardState.offlineDeviceIds ->
                                offlineLabel
                            showContinue -> if (sending) sendingLabel else continueLabel
                            approving -> approvingLabel
                            else -> allowLabel
                        },
                    onClick = {
                        if (showContinue) model.continueAccess(request)
                        else model.allow(cardState.choice)
                    },
                    enabled = if (showContinue) cardState.canContinue else cardState.canAllow,
                    layoutLabels =
                        if (showContinue) listOf(continueLabel, sendingLabel)
                        else listOf(allowLabel, approvingLabel, offlineLabel),
                    pending = approving || sending,
                )
            }
        },
    ) {
        note?.let { ConversationApprovalStatus(it) }
        // An earlier outcome keeps its line, but it does not explain why the button is disabled.
        val checkFailed = ActionStatusNote(CardsR.string.conversation_action_check_failed)
        if (cardState.directoryFailed && note != checkFailed) {
            ConversationApprovalStatus(checkFailed)
        }
        if (batch == null) RemoteDeviceFacts(request, cardState)
        else {
            val devices = batch.items.groupBy { it.deviceId }
            for ((id, items) in devices) RemoteDeviceBatchFacts(id, items, cardState)
        }
        if (showDuration && cardState.durations.isNotEmpty()) {
            OkouApprovalSection(
                footer = stringResource(RemoteDevicesR.string.chat_remote_all_chats),
            ) {
                AccessDurationRow(
                    options = cardState.durations,
                    value = duration,
                    enabled = cardState.canSelectDuration,
                    label = ::durationLabel,
                    onSelect = { model.selectDuration(request, it) },
                )
            }
        }
    }
}

@Composable
private fun RemoteDeviceFacts(
    request: RemoteDeviceRequest,
    cardState: RemoteDeviceActionModel.CardState,
) {
    OkouApprovalSection {
        cardState.deviceName?.let {
            OkouApprovalDetailRow(stringResource(RemoteDevicesR.string.chat_remote_device), it)
        }
        if (cardState.unifiedAccess) {
            ConversationApprovalText(
                stringResource(RemoteDevicesR.string.chat_remote_mac_access_scope),
            )
        } else {
            val service =
                if (cardState.choice.target == RemoteDeviceAccessTarget.CONTROL)
                    RemoteDeviceService.CONTROL
                else request.service
            if (service != null) {
                OkouApprovalDetailRow(
                    stringResource(RemoteDevicesR.string.chat_remote_scope),
                    stringResource(service.labelRes()),
                )
            }
        }
        ConversationApprovalText(request.reason)
    }
}

/** One device of a batch: its name over a section with every operation and its reason. */
@Composable
private fun RemoteDeviceBatchFacts(
    id: String,
    items: List<RemoteBatchItem>,
    cardState: RemoteDeviceActionModel.CardState,
) {
    Column {
        OkouSectionHeader(cardState.names[id] ?: id)
        OkouApprovalSection {
            for (item in items) {
                val labels = item.operations.map { stringResource(it.labelRes()) }
                OkouApprovalDetailRow(
                    stringResource(RemoteDevicesR.string.chat_remote_scope),
                    labels.joinToString(" · "),
                )
                ConversationApprovalText(item.reason)
                if (id in cardState.offlineDeviceIds) {
                    OkouApprovalStatusRow(
                        stringResource(RemoteDevicesR.string.computers_status_offline),
                        UiR.drawable.okou_ic_circle_alert,
                    )
                } else if (item in cardState.granted) {
                    OkouApprovalStatusRow(
                        stringResource(RemoteDevicesR.string.chat_remote_allowed),
                        UiR.drawable.okou_ic_circle_check,
                        tone = OkouApprovalTone.Success,
                    )
                }
            }
        }
    }
}

private fun remoteDeviceStatusNote(status: Status, followup: FollowupState): ActionStatusNote? =
    followupStatusCopy(
        followup,
        failedRes = CardsR.string.conversation_action_access_followup_failed,
    )
        ?: when (status) {
            Status.ApprovalFailed ->
                ActionStatusNote(
                    RemoteDevicesR.string.chat_remote_approval_failed,
                    error = true,
                )
            Status.Allowed ->
                ActionStatusNote(
                    RemoteDevicesR.string.chat_remote_allowed,
                    tone = ConversationNoteTone.Success,
                )
            Status.Cancelled -> ActionStatusNote(CardsR.string.conversation_action_cancelled)
            else -> null
        }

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
