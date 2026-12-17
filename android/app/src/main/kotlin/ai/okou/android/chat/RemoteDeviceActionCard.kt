package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.chat.RemoteDeviceActionModel.DirectoryStatus
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.core.ui.R as UiR
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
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
        followupStatusCopy(
            cardState.followup,
            failedRes = R.string.conversation_action_access_followup_failed,
        )
            ?: when (status) {
                Status.ApprovalFailed ->
                    ActionStatusNote(R.string.chat_remote_approval_failed, error = true)
                Status.Allowed -> ActionStatusNote(R.string.chat_remote_allowed)
                Status.Cancelled -> ActionStatusNote(R.string.conversation_action_cancelled)
                else -> null
            }
    val directoryFailureNote =
        if (cardState.directoryFailed) ActionStatusNote(R.string.conversation_action_check_failed)
        else null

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
        directoryFailureNote?.let { ConversationActionNote(it) }

        val showAllowActions =
            (status.canRequestGrant && cardState.hasLoadedDirectory) || status == Status.Approving
        val showContinueAction =
            status == Status.Allowed &&
                !cardState.followup.isReceipt &&
                request.callbackPrompt != null
        if (showAllowActions || showContinueAction) {
            val allowLabel = stringResource(R.string.conversation_action_allow_hour)
            val approvingLabel = stringResource(R.string.chat_remote_approving)
            val continueLabel = stringResource(R.string.conversation_action_continue)
            val sendingLabel = stringResource(R.string.composer_sending)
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
                        else model.allow(request)
                    },
                    enabled = if (showContinueAction) cardState.canContinue else cardState.canAllow,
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
