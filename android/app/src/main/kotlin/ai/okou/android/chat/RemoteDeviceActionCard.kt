package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Phase
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalRemoteDeviceActions = staticCompositionLocalOf<RemoteDeviceActionModel?> { null }

@Composable
internal fun RemoteDeviceApprovalCard(request: RemoteDeviceRequest, modifier: Modifier = Modifier) {
    val model = LocalRemoteDeviceActions.current
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }

    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val snapshot by model.state.collectAsStateWithLifecycle()
    val current = snapshot.phase(request)
    val phase =
        if (current == Phase.Unavailable || request.callbackPrompt == null) current
        else
            current.withRecordedFollowup(
                request.actionId,
                Phase.Continued,
                Phase.FollowupRejected,
                Phase.FollowupRevoked,
            )
    val deviceName = snapshot.devices[request.deviceId]?.displayName
    if (
        phase == Phase.Unavailable ||
            (phase.canRequestGrant || phase == Phase.CheckFailed) &&
                deviceName == null &&
                snapshot.directoryStatus == DirectoryStatus.Ready
    ) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val directoryFailed =
        (phase.canRequestGrant || phase == Phase.Allowed) &&
            snapshot.directoryStatus == DirectoryStatus.Failed
    val checking = phase == Phase.Initial || phase == Phase.Checking
    val loading = checking || phase.canRequestGrant && deviceName == null && !directoryFailed
    val status =
        when (phase) {
            Phase.CheckFailed -> R.string.chat_remote_check_failed
            Phase.ApprovalFailed -> R.string.chat_remote_approval_failed
            Phase.CheckingBeforeApproval,
            Phase.Approving -> R.string.chat_remote_approving
            Phase.ApprovalUnconfirmed -> R.string.chat_remote_approval_unconfirmed
            Phase.Allowed ->
                if (directoryFailed) R.string.chat_remote_check_failed
                else R.string.chat_remote_allowed
            Phase.Continuing -> R.string.chat_remote_sending_followup
            Phase.FollowupUnconfirmed -> R.string.chat_remote_followup_unconfirmed
            Phase.Continued -> R.string.chat_remote_followup_sent
            Phase.FollowupRefused,
            Phase.FollowupRejected -> R.string.chat_followup_rejected
            Phase.FollowupRevoked -> R.string.chat_followup_revoked
            Phase.Cancelled -> R.string.chat_remote_cancelled
            else -> if (directoryFailed) R.string.chat_remote_check_failed else null
        }

    FailureFeedbackCard(
        R.string.chat_remote_access,
        modifier,
        testTag = "remote_device_approval_card",
    ) {
        if (deviceName != null) {
            Text(
                deviceName,
                Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        } else if (loading) {
            ConversationActionSkeleton(request.key, "remote_device_name_skeleton")
        }
        ConversationActionText(request.reason)
        status?.let { id ->
            RecoveryNote(
                stringResource(id),
                error =
                    phase == Phase.ApprovalFailed ||
                        id == R.string.chat_followup_rejected ||
                        id == R.string.chat_followup_revoked,
                announced = true,
            )
        }

        val approvalControls =
            checking ||
                phase.canRequestGrant ||
                phase.isSubmittingApproval ||
                phase == Phase.CheckFailed
        val canAllow =
            deviceName != null &&
                phase.canRequestGrant &&
                snapshot.directoryStatus == DirectoryStatus.Ready
        if (approvalControls) {
            ConversationActionButtons {
                Button(onClick = { model.allow(request) }, enabled = canAllow) {
                    Text(stringResource(R.string.chat_remote_allow))
                }
                OutlinedButton(
                    onClick = { model.cancel(request) },
                    enabled = phase == Phase.CheckFailed || phase.canRequestGrant,
                ) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        } else if (phase == Phase.Allowed && request.callbackPrompt != null) {
            ConversationActionButtons {
                Button(
                    onClick = { model.continueAccess(request) },
                    enabled = snapshot.directoryStatus == DirectoryStatus.Ready,
                ) {
                    Text(stringResource(R.string.recovery_continue))
                }
            }
        }
    }
}

@Composable
internal fun RemoteAuthorizationCard(
    action: ConversationActionBlock.RemoteAuthorization,
    links: ConversationLinkActions?,
    focusKey: String,
    modifier: Modifier = Modifier,
) {
    val product =
        when (action.kind) {
            RemoteAuthorizationKind.ComputerUse -> "Computer Use"
            RemoteAuthorizationKind.Ssh -> "SSH"
            RemoteAuthorizationKind.Vnc -> "VNC"
        }
    val link = conversationLink(action.originalUrl) as? ConversationLink.Web
    FailureFeedbackCard(
        R.string.chat_remote_access,
        modifier,
        testTag = "remote_authorization_card",
    ) {
        ConversationActionText(stringResource(R.string.chat_remote_browser_handoff, product))
        if (link != null && links?.canOpen(link) == true) {
            ConversationActionButtons {
                Button(onClick = { links.open(link, focusKey) }) {
                    Text(stringResource(R.string.chat_continue_authorization))
                }
            }
        }
    }
}
