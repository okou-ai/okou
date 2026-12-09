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
        ConversationUnavailableActionCard(modifier)
        return
    }

    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val snapshot by model.state.collectAsStateWithLifecycle()
    val phase = snapshot.phase(request)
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
        phase.canRequestGrant &&
            deviceName == null &&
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
            Phase.Allowed -> R.string.chat_remote_allowed
            Phase.Continuing -> R.string.chat_remote_sending_followup
            Phase.CheckingFollowup -> R.string.chat_remote_allowed
            Phase.ContinuationFailed -> R.string.chat_remote_followup_unconfirmed
            Phase.Continued -> R.string.chat_remote_followup_sent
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
                    directoryFailed ||
                        phase == Phase.CheckFailed ||
                        phase == Phase.ApprovalFailed ||
                        phase == Phase.ApprovalUnconfirmed ||
                        phase == Phase.ContinuationFailed,
                announced = true,
            )
        }

        val showCheckRetry = phase == Phase.CheckFailed || directoryFailed
        val approvalControls = checking || phase.canRequestGrant || phase.isSubmittingApproval
        val canAllow =
            deviceName != null &&
                phase.canRequestGrant &&
                snapshot.directoryStatus != DirectoryStatus.Loading
        val showFollowupRetry = phase == Phase.ContinuationFailed
        if (showCheckRetry || approvalControls || showFollowupRetry) {
            ConversationActionButtons {
                when {
                    showCheckRetry ->
                        Button(
                            onClick = {
                                if (directoryFailed || deviceName == null) model.refreshDirectory()
                                model.prepare(request)
                            },
                        ) {
                            Text(stringResource(R.string.retry))
                        }
                    approvalControls ->
                        Button(onClick = { model.allow(request) }, enabled = canAllow) {
                            Text(stringResource(R.string.chat_remote_allow))
                        }
                    showFollowupRetry ->
                        Button(onClick = { model.retryFollowup(request) }) {
                            Text(stringResource(R.string.chat_remote_retry_followup))
                        }
                }
                if (!showFollowupRetry) {
                    OutlinedButton(
                        onClick = { model.cancel(request) },
                        enabled = showCheckRetry || phase.canRequestGrant,
                    ) {
                        Text(stringResource(R.string.settings_cancel))
                    }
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
            RemoteAuthorizationKind.DesktopShell -> "Desktop Shell"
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
        if (links != null && link != null) {
            ConversationActionButtons {
                Button(onClick = { links.open(link, focusKey) }) {
                    Text(stringResource(R.string.chat_continue_authorization))
                }
            }
        }
    }
}
