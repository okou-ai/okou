package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Policy
import androidx.annotation.StringRes
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

internal enum class ConnectorCardPhase {
    Initial,
    Reading,
    Ready,
    CheckingPolicy,
    Applying,
    Applied,
    ReadFailed,
    ApplyFailed,
    Unavailable,
}

@Composable
internal fun ConnectorConversationCard(
    block: ConversationActionBlock.Connector,
    messageKey: String,
    modifier: Modifier,
) {
    val request = block.request
    val cards = LocalConversationActionCards.current
    val id = remember(block, messageKey) { connectorConversationId(block, messageKey) }
    when (val action = request.action) {
        is Authorization ->
            ConnectorAuthorizationCard(
                id,
                request,
                action,
                cards?.connectors?.authorization,
                modifier,
            )
        is Policy ->
            ConnectorPolicyApprovalCard(
                id,
                request,
                action,
                cards,
                modifier,
            )
    }
}

@Composable
internal fun ConnectorCardFooter(
    id: String,
    phase: Phase,
    followup: FollowupState,
    hasDetails: Boolean,
    @StringRes applied: Int,
    @StringRes button: Int?,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val status =
        followupStatusCopy(
            followup,
            sendingRes = R.string.chat_connector_sending,
            failedRes = R.string.chat_connector_followup_failed,
        )
            ?: when (phase) {
                Phase.Reading ->
                    if (hasDetails) ActionStatusNote(R.string.conversation_action_checking)
                    else null
                Phase.ReadFailed -> ActionStatusNote(R.string.conversation_action_check_failed)
                Phase.ApplyFailed ->
                    ActionStatusNote(R.string.chat_connector_apply_failed, error = true)
                Phase.Applied -> ActionStatusNote(applied)
                Phase.CheckingPolicy -> ActionStatusNote(R.string.conversation_action_checking)
                Phase.Applying -> ActionStatusNote(R.string.chat_connector_saving)
                else -> null
            }
    status?.let { ConversationActionNote(it) }
    if (
        followup == FollowupState.Idle &&
            (phase == Phase.Initial || phase == Phase.Reading && !hasDetails)
    ) {
        ConversationActionSkeleton(id, "connector-conversation-skeleton")
    }

    val retryFollowup = phase == Phase.Applied && followup == FollowupState.Failed
    val actionLabel = if (retryFollowup) R.string.conversation_action_continue else button
    val showButton =
        actionLabel != null &&
            (retryFollowup ||
                followup == FollowupState.Idle &&
                    (phase == Phase.Ready ||
                        phase == Phase.ApplyFailed ||
                        phase == Phase.Reading && hasDetails))
    if (showButton) {
        ConversationActionButtons {
            Button(
                onClick = onClick,
                enabled = retryFollowup || phase != Phase.Reading && enabled,
            ) {
                Text(stringResource(actionLabel))
            }
        }
    }
}
