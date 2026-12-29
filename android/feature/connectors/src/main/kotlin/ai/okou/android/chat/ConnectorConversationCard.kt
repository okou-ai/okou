package ai.okou.android.chat

import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Policy
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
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

/** What a connector card says and what its one action may do now. */
internal class ConnectorCardStatus(
    val note: ActionStatusNote?,
    val loading: Boolean,
    /** The action the request waits for, or null when there is nothing to press. */
    @get:StringRes val action: Int?,
    val enabled: Boolean,
    val pending: Boolean,
) {
    /** The card's status line: the note, or what opening the card is for. */
    @Composable
    fun label(): String =
        stringResource(
            when {
                loading -> CardsR.string.conversation_approval_loading
                note != null -> note.labelRes
                pending -> UiR.string.composer_sending
                else -> action ?: CardsR.string.conversation_approval_waiting
            },
        )
}

internal fun connectorCardStatus(
    phase: Phase,
    followup: FollowupState,
    hasDetails: Boolean,
    @StringRes applied: Int,
    @StringRes button: Int?,
    enabled: Boolean = true,
): ConnectorCardStatus {
    val retryFollowup = followup == FollowupState.Failed
    val sendingFollowup = followup == FollowupState.Sending
    val actionLabel =
        if (retryFollowup || sendingFollowup) CardsR.string.conversation_action_continue else button
    val showButton =
        actionLabel != null &&
            (retryFollowup ||
                sendingFollowup ||
                followup == FollowupState.Idle &&
                    (phase == Phase.Ready ||
                        phase == Phase.Applying ||
                        phase == Phase.ApplyFailed ||
                        (phase == Phase.Reading || phase == Phase.ReadFailed) && hasDetails))
    val note =
        followupStatusCopy(
            followup,
            failedRes =
                CardsR.string.chat_connector_followup_failed.takeIf { phase == Phase.Applied },
        )
            ?: when (phase) {
                Phase.Reading -> ActionStatusNote(CardsR.string.conversation_action_checking)
                Phase.ReadFailed -> ActionStatusNote(CardsR.string.conversation_action_check_failed)
                Phase.ApplyFailed ->
                    ActionStatusNote(R.string.chat_connector_apply_failed, error = true)
                Phase.Applied ->
                    ActionStatusNote(applied, tone = ConversationNoteTone.Success).takeUnless {
                        sendingFollowup
                    }
                Phase.Applying -> ActionStatusNote(R.string.chat_connector_saving)
                else -> null
            }
    return ConnectorCardStatus(
        note = note,
        loading =
            followup == FollowupState.Idle &&
                (phase == Phase.Initial || phase == Phase.Reading && !hasDetails),
        action = actionLabel.takeIf { showButton },
        enabled =
            showButton &&
                phase != Phase.Reading &&
                phase != Phase.ReadFailed &&
                phase != Phase.Applying &&
                !sendingFollowup &&
                (retryFollowup || enabled),
        pending = sendingFollowup,
    )
}
