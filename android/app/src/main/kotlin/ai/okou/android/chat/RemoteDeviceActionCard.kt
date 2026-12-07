package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Phase
import ai.okou.android.rememberPreparationSkeleton
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
        model.prepare(request)
        onPauseOrDispose {}
    }
    val snapshot by model.state.collectAsStateWithLifecycle()
    val phase = snapshot.phase(request)
    val deviceName = snapshot.devices[request.deviceId]
    val awaitingDirectory = deviceName == null && snapshot.directoryStatus != DirectoryStatus.Ready
    val awaitingApproval = phase in setOf(Phase.Initial, Phase.Checking, Phase.Ready)
    if (
        phase == Phase.Unavailable ||
            phase == Phase.Ready &&
                deviceName == null &&
                snapshot.directoryStatus == DirectoryStatus.Ready
    ) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val directoryFailed =
        phase == Phase.Ready &&
            awaitingDirectory &&
            snapshot.directoryStatus == DirectoryStatus.Failed
    val checking = phase == Phase.Initial || phase == Phase.Checking
    val loading = (awaitingApproval && awaitingDirectory && !directoryFailed) || checking
    val status =
        when (phase) {
            Phase.CheckFailed -> R.string.chat_remote_check_failed
            Phase.ApprovalFailed -> R.string.chat_remote_approval_failed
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
            RemoteDeviceNameSkeleton(request.key)
        }
        RemoteActionText(request.reason)
        status?.let { id ->
            RemoteActionText(
                stringResource(id),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        val showCheckRetry = phase == Phase.CheckFailed || directoryFailed
        val approvalControls =
            awaitingApproval || phase in setOf(Phase.ApprovalFailed, Phase.Approving)
        val canAllow = deviceName != null && phase in setOf(Phase.Ready, Phase.ApprovalFailed)
        val showFollowupRetry = phase == Phase.ContinuationFailed
        if (showCheckRetry || approvalControls || showFollowupRetry) {
            RemoteActionButtons {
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
                        enabled =
                            showCheckRetry || phase in setOf(Phase.Ready, Phase.ApprovalFailed),
                    ) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteDeviceNameSkeleton(readScope: Any) {
    val lineHeight =
        with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() }
    val visible = rememberPreparationSkeleton(preparing = true, preparationScope = readScope)
    Box(
        Modifier.padding(top = 4.dp).heightIn(min = lineHeight),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (visible) {
            val label = stringResource(R.string.chat_remote_checking)
            val transition = rememberInfiniteTransition(label = "device name skeleton")
            val alpha by
                transition.animateFloat(
                    initialValue = 1f,
                    targetValue = 0.65f,
                    animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
                    label = "device name visibility",
                )
            ChatSkeletonBlock(
                Modifier.fillMaxWidth(0.48f)
                    .height(14.dp)
                    .graphicsLayer { this.alpha = alpha }
                    .semantics { contentDescription = label }
                    .testTag("remote_device_name_skeleton"),
            )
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
        RemoteActionText(stringResource(R.string.chat_remote_browser_handoff, product))
        if (links != null && link != null) {
            RemoteActionButtons {
                OutlinedButton(onClick = { links.open(link, focusKey) }) {
                    Text(stringResource(R.string.chat_remote_open_in_browser))
                }
            }
        }
    }
}

@Composable
private fun RemoteActionText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RemoteActionButtons(content: @Composable () -> Unit) {
    FlowRow(
        Modifier.padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        content()
    }
}
