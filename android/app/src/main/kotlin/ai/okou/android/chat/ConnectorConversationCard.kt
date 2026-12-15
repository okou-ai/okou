package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Policy
import androidx.annotation.StringRes
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect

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
internal fun rememberConnectorCardRegistration(
    id: String,
    request: ConnectorConversationRequest,
    model: ConnectorCardStore<*>,
): Boolean {
    var accepted by remember(id, model, request) { mutableStateOf(true) }
    LifecycleResumeEffect(id, model, request) {
        accepted = model.activate(id, request)
        onPauseOrDispose { model.deactivate(id) }
    }
    return accepted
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
            unconfirmedRes = R.string.chat_connector_followup_failed,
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

    if (
        button != null &&
            followup == FollowupState.Idle &&
            (phase == Phase.Ready ||
                phase == Phase.ApplyFailed ||
                phase == Phase.Reading && hasDetails)
    ) {
        ConversationActionButtons {
            Button(onClick = onClick, enabled = phase != Phase.Reading && enabled) {
                Text(stringResource(button))
            }
        }
    }
}
