package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Policy
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource

/** Focus belongs to the mounted conversation button, separate from the workspace stores. */
class ConnectorCardFocus(
    val requester: FocusRequester,
    val trackAuthorization: (() -> Boolean) -> Unit,
    val openPermissions: () -> Unit,
)

@Composable
fun ConnectorConversationCard(
    id: String,
    request: ConnectorConversationRequest,
    stores: ConnectorCardStores,
    modifier: Modifier,
    rememberFocus: @Composable (busy: Boolean, enabled: Boolean) -> ConnectorCardFocus,
) {
    when (val action = request.action) {
        is Authorization ->
            ConnectorAuthorizationCard(
                id,
                request,
                action,
                stores.authorization,
                modifier,
                rememberFocus,
            )
        is Policy ->
            ConnectorPolicyApprovalCard(id, request, action, stores.policy, modifier, rememberFocus)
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
    focusRequester: FocusRequester? = null,
    appliesInline: Boolean = false,
    onClick: () -> Unit,
) {
    val retryFollowup = phase == Phase.Applied && followup == FollowupState.Failed
    val sendingFollowup = followup == FollowupState.Sending
    val actionLabel =
        if (retryFollowup || sendingFollowup) UiR.string.conversation_action_continue else button
    val showButton =
        actionLabel != null &&
            (retryFollowup ||
                sendingFollowup ||
                followup == FollowupState.Idle &&
                    (phase == Phase.Ready ||
                        phase == Phase.Applying ||
                        phase == Phase.ApplyFailed ||
                        (phase == Phase.Reading || phase == Phase.ReadFailed) && hasDetails))
    val applyingInline = phase == Phase.Applying && appliesInline
    val applyingWithButton = applyingInline && showButton
    val status =
        followupStatusCopy(
            followup,
            failedRes = UiR.string.chat_connector_followup_failed,
        )
            ?: when (phase) {
                Phase.Reading ->
                    if (hasDetails) ActionStatusNote(UiR.string.conversation_action_checking)
                    else null
                Phase.ReadFailed -> ActionStatusNote(UiR.string.conversation_action_check_failed)
                Phase.ApplyFailed ->
                    ActionStatusNote(R.string.chat_connector_apply_failed, error = true)
                Phase.Applied -> ActionStatusNote(applied)
                Phase.Applying ->
                    if (applyingWithButton) null
                    else ActionStatusNote(R.string.chat_connector_saving)
                else -> null
            }
    status?.let { ConversationActionNote(it) }
    if (
        followup == FollowupState.Idle &&
            (phase == Phase.Initial || phase == Phase.Reading && !hasDetails)
    ) {
        ConversationActionSkeleton(id, "connector-conversation-skeleton")
    }

    if (showButton) {
        val idleLabel = stringResource(actionLabel)
        val savingLabel = stringResource(R.string.chat_connector_saving)
        val continueLabel = stringResource(UiR.string.conversation_action_continue)
        val sendingLabel = stringResource(UiR.string.composer_sending)
        val displayedLabel =
            when {
                sendingFollowup -> sendingLabel
                applyingInline -> savingLabel
                else -> idleLabel
            }
        val layoutLabels =
            when {
                actionLabel == UiR.string.conversation_action_continue ->
                    listOf(continueLabel, sendingLabel)
                appliesInline -> listOf(idleLabel, savingLabel, continueLabel, sendingLabel)
                else -> emptyList()
            }
        ConversationActionButtons {
            OkouActionButton(
                label = displayedLabel,
                onClick = onClick,
                modifier = focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier,
                enabled =
                    retryFollowup ||
                        (phase != Phase.Reading &&
                            phase != Phase.ReadFailed &&
                            phase != Phase.Applying &&
                            !sendingFollowup &&
                            enabled),
                layoutLabels = layoutLabels,
                pending = applyingInline || sendingFollowup,
            )
        }
    }
}
