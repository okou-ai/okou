package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.chat.BrowserAuthorizationModel.ApprovalState
import ai.okou.android.core.ui.R as UiR
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun BrowserAuthorizationCard(
    request: ConversationWorkspaceRequest.Browser,
    modifier: Modifier = Modifier,
) {
    val model = LocalConversationActionCards.current?.browserAuthorizations
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val entry by
        remember(model, request) { model.observe(request) }
            .collectAsStateWithLifecycle(remember(model, request) { model.currentEntry(request) })
    if (entry.approval == ApprovalState.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val readyToAllow =
        !entry.reading &&
            (entry.approval == ApprovalState.Ready || entry.approval == ApprovalState.ApplyFailed)
    val readyToContinue =
        !entry.reading &&
            entry.approval == ApprovalState.Authorized &&
            request.prompt != null &&
            entry.followup.canSend
    val showAllowActions =
        entry.approval == ApprovalState.Ready ||
            entry.approval == ApprovalState.ApplyFailed ||
            entry.approval == ApprovalState.Applying
    val showContinueAction =
        entry.approval == ApprovalState.Authorized &&
            request.prompt != null &&
            (entry.followup.canSend || entry.followup == FollowupState.Sending)
    val status =
        when (entry.approval) {
            ApprovalState.Authorized ->
                followupStatusCopy(
                    entry.followup,
                    sendingRes = R.string.conversation_action_access_sending_followup,
                    failedRes = R.string.conversation_action_access_followup_failed,
                ) ?: ActionStatusNote(R.string.conversation_browser_allowed)
            ApprovalState.ReadFailed -> ActionStatusNote(R.string.conversation_browser_read_failed)
            ApprovalState.Applying -> ActionStatusNote(R.string.conversation_browser_approving)
            ApprovalState.ApplyFailed ->
                ActionStatusNote(R.string.conversation_browser_allow_failed, error = true)
            ApprovalState.Canceled -> ActionStatusNote(R.string.conversation_action_cancelled)
            else -> null
        }
    ConversationActionCard(
        R.string.conversation_browser_title,
        modifier,
        R.string.conversation_browser_description,
        testTag = "conversation_browser_authorization",
    ) {
        if (entry.approval == ApprovalState.Reading) {
            ConversationActionSkeleton(request, "conversation_browser_skeleton")
        }
        status?.let { ConversationActionNote(it) }
        if (showAllowActions || showContinueAction) {
            ConversationActionButtons {
                val label =
                    if (showContinueAction) R.string.conversation_action_continue
                    else R.string.conversation_browser_allow
                OkouActionButton(
                    label = stringResource(label),
                    onClick = { model.allow(request) },
                    enabled = readyToAllow || readyToContinue,
                    retainDisabledFocus =
                        entry.approval == ApprovalState.Applying ||
                            entry.followup == FollowupState.Sending,
                )
                if (showAllowActions) {
                    OutlinedButton(
                        onClick = { model.cancel(request) },
                        enabled = readyToAllow,
                    ) {
                        Text(stringResource(UiR.string.settings_cancel))
                    }
                }
            }
        }
    }
}
