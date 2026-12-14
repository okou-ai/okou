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
                when (entry.followup) {
                    FollowupState.Idle,
                    FollowupState.Ready -> R.string.conversation_browser_allowed
                    FollowupState.Sending -> R.string.chat_remote_sending_followup
                    FollowupState.Unconfirmed -> R.string.chat_remote_followup_unconfirmed
                    FollowupState.Sent -> R.string.chat_remote_followup_sent
                    FollowupState.Refused,
                    FollowupState.Rejected -> R.string.chat_followup_rejected
                    FollowupState.Revoked -> R.string.chat_followup_revoked
                    else -> null
                }
            ApprovalState.ReadFailed -> R.string.conversation_browser_read_failed
            ApprovalState.Applying,
            ApprovalState.CheckingApproval -> R.string.conversation_browser_approving
            ApprovalState.RetryApply,
            ApprovalState.ApprovalUnconfirmed -> R.string.conversation_browser_unconfirmed
            ApprovalState.Canceled -> R.string.chat_remote_cancelled
            else -> null
        }
    FailureFeedbackCard(
        R.string.conversation_browser_title,
        modifier,
        R.string.conversation_browser_description.takeIf { readyToAllow },
        testTag = "conversation_browser_authorization",
    ) {
        if (entry.approval == ApprovalState.Reading) {
            ConversationActionSkeleton(request, "conversation_browser_skeleton")
        }
        status?.let {
            RecoveryNote(
                stringResource(it),
                error =
                    entry.approval == ApprovalState.RetryApply ||
                        it == R.string.chat_followup_rejected ||
                        it == R.string.chat_followup_revoked,
                announced = true,
            )
        }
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
                        if (readyToContinue) R.string.recovery_continue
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
