package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSheet
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun RemoteDeviceApprovalCard(
    request: RemoteDeviceRequest,
    model: RemoteDeviceActionModel?,
    modifier: Modifier = Modifier,
) {
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }

    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val cardState =
        remember(model, request) { model.observe(request) }
            .collectAsStateWithLifecycle(
                initialValue = remember(model, request) { model.currentState(request) },
            )
            .value
    var duration by remember(request) { mutableStateOf("1h") }
    var review by remember(request) { mutableStateOf(false) }
    val status = cardState.status
    if (status == Status.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val note =
        followupStatusCopy(
            cardState.followup,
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
    val directoryFailureNote =
        if (cardState.directoryFailed) ActionStatusNote(UiR.string.conversation_action_check_failed)
        else null

    val initialLoad =
        cardState.deviceName == null &&
            (cardState.directoryStatus == DirectoryStatus.Initial ||
                cardState.directoryStatus == DirectoryStatus.Loading)

    ConversationActionCard(
        RemoteDevicesR.string.chat_remote_access,
        modifier,
        testTag = "remote_device_approval_card",
    ) {
        val batch = request.batch
        if (batch != null) {
            ConversationActionText(
                stringResource(
                    RemoteDevicesR.string.chat_remote_batch,
                    batch.items.distinctBy { it.deviceId }.size,
                    batch.items.size,
                ),
            )
            note?.let { ConversationActionNote(it) }
            directoryFailureNote?.let { ConversationActionNote(it) }
            OutlinedButton(onClick = { review = true }) {
                Text(stringResource(RemoteDevicesR.string.chat_remote_review))
            }
            if (review) {
                SettingsSheet(
                    title = stringResource(RemoteDevicesR.string.chat_remote_access),
                    onDismiss = { review = false },
                    pinActions = true,
                    dismissible = status != Status.Approving,
                    actions = {
                        if (status.canRequestGrant || status == Status.Approving) {
                            OkouActionButton(
                                label = stringResource(RemoteDevicesR.string.chat_remote_allow),
                                onClick = { model.allow(request, duration) },
                                enabled = cardState.canAllow && duration in cardState.durations,
                            )
                        } else if (cardState.canContinue) {
                            OkouActionButton(
                                label = stringResource(UiR.string.conversation_action_continue),
                                onClick = { model.continueAccess(request) },
                                enabled = true,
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
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                                ConversationActionText(item.reason)
                                if (item in cardState.granted)
                                    ConversationActionText(
                                        stringResource(RemoteDevicesR.string.chat_remote_allowed),
                                    )
                            }
                        }
                    note?.let { ConversationActionNote(it) }
                    if (status.canRequestGrant)
                        RemoteDuration(cardState, duration) { duration = it }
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
                if (
                    showAllowActions &&
                        (cardState.durations.size > 1 || duration !in cardState.durations)
                )
                    RemoteDuration(cardState, duration) { duration = it }
                val allowLabel =
                    stringResource(
                        if (duration == "1h") RemoteDevicesR.string.conversation_action_allow_hour
                        else RemoteDevicesR.string.chat_remote_allow,
                    )
                val approvingLabel = stringResource(RemoteDevicesR.string.chat_remote_approving)
                val continueLabel = stringResource(UiR.string.conversation_action_continue)
                val sendingLabel = stringResource(UiR.string.composer_sending)
                val approving = status == Status.Approving
                val sending = cardState.followup == FollowupState.Sending
                val primaryLabel =
                    when {
                        showContinueAction -> if (sending) sendingLabel else continueLabel
                        approving -> approvingLabel
                        else -> allowLabel
                    }
                val layoutLabels =
                    if (showContinueAction) listOf(continueLabel, sendingLabel)
                    else listOf(allowLabel, approvingLabel)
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
                        retainDisabledFocus = approving || sending,
                    )
                    if (showAllowActions) {
                        OutlinedButton(
                            onClick = { model.cancel(request) },
                            enabled = cardState.canCancel,
                        ) {
                            Text(stringResource(UiR.string.settings_cancel))
                        }
                    }
                }
            }
        }
    }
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
private fun durationLabel(value: String): Int =
    when (value) {
        "1h" -> RemoteDevicesR.string.chat_remote_hour
        "24h" -> RemoteDevicesR.string.chat_remote_day
        "7d" -> RemoteDevicesR.string.chat_remote_week
        "14d" -> RemoteDevicesR.string.chat_remote_fortnight
        "30d" -> RemoteDevicesR.string.chat_remote_month
        "always" -> RemoteDevicesR.string.chat_remote_always
        else -> error("Unsupported access duration")
    }

@Composable
private fun RemoteDuration(
    state: RemoteDeviceActionModel.CardState,
    duration: String,
    choose: (String) -> Unit,
) {
    if (state.durations.isEmpty()) return
    if (state.durations.singleOrNull() == duration) {
        Text(
            stringResource(RemoteDevicesR.string.chat_remote_duration) +
                " · " +
                stringResource(durationLabel(duration)),
        )
        return
    }
    Box {
        SettingsMenuTrigger(
            enabled = state.canAllow,
            menu = { expanded, close ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        state.durations.map { option ->
                            WorkspaceMenuItem(
                                stringResource(durationLabel(option)),
                                selected = option == duration,
                                key = option,
                            ) {
                                close()
                                choose(option)
                            }
                        },
                    close = close,
                    showSelectedOnOpen = true,
                )
            },
        ) { trigger, open ->
            OutlinedButton(modifier = trigger, onClick = open, enabled = state.canAllow) {
                val label = stringResource(RemoteDevicesR.string.chat_remote_duration)
                Text(
                    if (duration in state.durations)
                        label + " · " + stringResource(durationLabel(duration))
                    else label,
                )
            }
        }
    }
}
