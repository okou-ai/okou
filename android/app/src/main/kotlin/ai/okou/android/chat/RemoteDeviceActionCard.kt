package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun RemoteDeviceApprovalCard(request: RemoteDeviceRequest, modifier: Modifier = Modifier) {
    val model = LocalConversationActionCards.current?.remoteDeviceActions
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
    val status = cardState.status
    if (status == Status.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val note =
        if (cardState.directoryFailed) {
            ActionStatusNote(R.string.conversation_action_check_failed)
        } else {
            status.followupState()?.let {
                followupStatusCopy(
                    it,
                    sendingRes = R.string.conversation_action_access_sending_followup,
                    failedRes = R.string.conversation_action_access_followup_failed,
                )
            }
                ?: when (status) {
                    Status.ApprovalFailed ->
                        ActionStatusNote(R.string.chat_remote_approval_failed, error = true)
                    Status.Approving -> ActionStatusNote(R.string.chat_remote_approving)
                    Status.Allowed -> ActionStatusNote(R.string.chat_remote_allowed)
                    Status.Cancelled -> ActionStatusNote(R.string.conversation_action_cancelled)
                    else -> null
                }
        }

    val initialLoad =
        cardState.deviceName == null &&
            (cardState.directoryStatus == DirectoryStatus.Initial ||
                cardState.directoryStatus == DirectoryStatus.Loading)

    ConversationActionCard(
        R.string.chat_remote_access,
        modifier,
        testTag = "remote_device_approval_card",
    ) {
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
            ConversationActionText(stringResource(R.string.chat_remote_mac_access_scope))
        } else {
            request.service?.let { service ->
                ConversationActionText(stringResource(service.labelRes()))
            }
        }
        ConversationActionText(request.reason)
        note?.let { ConversationActionNote(it) }

        if ((status.canRequestGrant && !initialLoad) || status == Status.Approving) {
            ConversationActionButtons {
                Button(onClick = { model.allow(request) }, enabled = cardState.canAllow) {
                    Text(stringResource(R.string.conversation_action_allow_hour))
                }
                OutlinedButton(
                    onClick = { model.cancel(request) },
                    enabled = cardState.canCancel,
                ) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        } else if (
            (status == Status.Allowed ||
                status == Status.FollowupFailed ||
                status == Status.Continuing) && request.callbackPrompt != null
        ) {
            ConversationActionButtons {
                Button(
                    onClick = { model.continueAccess(request) },
                    enabled = cardState.canContinue,
                ) {
                    Text(stringResource(R.string.conversation_action_continue))
                }
            }
        }
    }
}

private fun Status.followupState(): FollowupState? =
    when (this) {
        Status.Continuing -> FollowupState.Sending
        Status.FollowupFailed -> FollowupState.Failed
        Status.Continued -> FollowupState.Sent
        Status.FollowupRejected -> FollowupState.Rejected
        Status.FollowupRevoked -> FollowupState.Revoked
        else -> null
    }

@StringRes
private fun RemoteDeviceService.labelRes(): Int =
    when (this) {
        RemoteDeviceService.CONTROL -> R.string.chat_remote_service_control
        RemoteDeviceService.NETWORK -> R.string.chat_remote_service_forward
        RemoteDeviceService.EXEC -> R.string.chat_remote_service_exec
        RemoteDeviceService.FS -> R.string.chat_remote_service_fs
        RemoteDeviceService.FORWARD -> R.string.chat_remote_service_forward
        RemoteDeviceService.DESKTOP -> R.string.chat_remote_service_desktop
        RemoteDeviceService.RESOURCES -> R.string.chat_remote_service_resources
    }
