package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.chat.BrowserAuthorizationModel.ApprovalState
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalBrowserAuthorizations =
    staticCompositionLocalOf<BrowserAuthorizationModel?> { null }

@Composable
internal fun BrowserAuthorizationCard(
    request: ConversationWorkspaceRequest.Browser,
    modifier: Modifier = Modifier,
) {
    val model = LocalBrowserAuthorizations.current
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
    val readyToAllow = entry.approval == ApprovalState.Ready
    val readyToContinue =
        entry.approval == ApprovalState.Authorized && entry.followup == FollowupState.Ready
    val checkingApproval = entry.approval == ApprovalState.CheckingApproval
    val status =
        when (entry.approval) {
            ApprovalState.Authorized ->
                followupStatusCopy(
                    entry.followup,
                    sendingRes = R.string.conversation_action_access_sending_followup,
                    unconfirmedRes = R.string.conversation_action_access_followup_unconfirmed,
                )
                    ?: when (entry.followup) {
                        FollowupState.Idle,
                        FollowupState.Ready ->
                            ActionStatusNote(R.string.conversation_browser_allowed)
                        else -> null
                    }
            ApprovalState.ReadFailed -> ActionStatusNote(R.string.conversation_browser_read_failed)
            ApprovalState.Applying,
            ApprovalState.CheckingApproval ->
                ActionStatusNote(R.string.conversation_browser_approving)
            ApprovalState.RetryApply ->
                ActionStatusNote(R.string.conversation_browser_unconfirmed, error = true)
            ApprovalState.ApprovalUnconfirmed ->
                ActionStatusNote(R.string.conversation_browser_unconfirmed)
            ApprovalState.Canceled -> ActionStatusNote(R.string.conversation_action_cancelled)
            else -> null
        }
    ConversationActionCard(
        R.string.conversation_browser_title,
        modifier,
        R.string.conversation_browser_description.takeIf { readyToAllow },
        testTag = "conversation_browser_authorization",
    ) {
        if (entry.approval == ApprovalState.Reading) {
            ConversationActionSkeleton(request, "conversation_browser_skeleton")
        }
        status?.let { ConversationActionNote(it) }
        if (checkingApproval || entry.approval == ApprovalState.ApprovalUnconfirmed) {
            ConversationActionButtons {
                Button(onClick = { model.checkApproval(request) }, enabled = !checkingApproval) {
                    Text(stringResource(R.string.conversation_browser_check_status))
                }
            }
        } else if (readyToAllow || readyToContinue || entry.approval == ApprovalState.RetryApply) {
            ConversationActionButtons {
                Button(onClick = { model.allow(request) }) {
                    val label =
                        if (readyToContinue) R.string.conversation_action_continue
                        else R.string.conversation_browser_allow
                    Text(stringResource(label))
                }
                if (readyToAllow) {
                    OutlinedButton(onClick = { model.cancel(request) }) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                }
            }
        }
    }
}
