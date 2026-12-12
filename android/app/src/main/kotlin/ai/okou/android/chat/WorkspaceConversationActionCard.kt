package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.chat.WorkspaceConversationActionModel.Entry
import ai.okou.android.chat.WorkspaceConversationActionModel.Phase
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalWorkspaceConversationActions =
    staticCompositionLocalOf<WorkspaceConversationActionModel?> { null }

@Composable
internal fun WorkspaceConversationActionCard(
    request: ConversationWorkspaceRequest,
    modifier: Modifier = Modifier,
) {
    val model = LocalWorkspaceConversationActions.current
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val state by model.state.collectAsStateWithLifecycle()
    val entry = state[request] ?: Entry(Phase.Reading)
    if (entry.phase == Phase.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    when (request) {
        is ConversationWorkspaceRequest.Browser ->
            BrowserAuthorizationCard(request, model, entry, modifier)
        is ConversationWorkspaceRequest.Reset -> CodexResetCard(request, model, entry, modifier)
    }
}

@Composable
private fun BrowserAuthorizationCard(
    request: ConversationWorkspaceRequest.Browser,
    model: WorkspaceConversationActionModel,
    entry: Entry,
    modifier: Modifier,
) {
    val phase =
        if (!entry.browserCompleted || request.prompt == null) entry.phase
        else
            entry.phase.withRecordedFollowup(
                entry.browserId,
                Phase.Sent,
                Phase.FollowupRejected,
                Phase.FollowupRevoked,
            )
    val ready = phase == Phase.Ready
    val checkingApproval = phase == Phase.CheckingBrowserApproval
    val status =
        when (phase) {
            Phase.Ready ->
                if (entry.browserCompleted) R.string.conversation_browser_allowed else null
            Phase.ReadFailed -> R.string.conversation_browser_read_failed
            Phase.Applying,
            Phase.CheckingBrowserApproval -> R.string.conversation_browser_approving
            Phase.RetryApply,
            Phase.BrowserApprovalUnconfirmed -> R.string.conversation_browser_unconfirmed
            Phase.Sending -> R.string.chat_remote_sending_followup
            Phase.FollowupUnconfirmed -> R.string.chat_remote_followup_unconfirmed
            Phase.Authorized -> R.string.conversation_browser_allowed
            Phase.Sent -> R.string.chat_remote_followup_sent
            Phase.FollowupRefused,
            Phase.FollowupRejected -> R.string.chat_followup_rejected
            Phase.FollowupRevoked -> R.string.chat_followup_revoked
            Phase.Canceled -> R.string.chat_remote_cancelled
            else -> null
        }
    FailureFeedbackCard(
        R.string.conversation_browser_title,
        modifier,
        R.string.conversation_browser_description.takeIf { ready && !entry.browserCompleted },
        testTag = "conversation_browser_authorization",
    ) {
        if (phase == Phase.Reading) {
            ConversationActionSkeleton(request, "conversation_browser_skeleton")
        }
        status?.let {
            RecoveryNote(
                stringResource(it),
                error =
                    phase == Phase.RetryApply ||
                        it == R.string.chat_followup_rejected ||
                        it == R.string.chat_followup_revoked,
                announced = true,
            )
        }
        if (checkingApproval || phase == Phase.BrowserApprovalUnconfirmed) {
            ConversationActionButtons {
                Button(
                    onClick = { model.checkBrowserApproval(request) },
                    enabled = !checkingApproval,
                ) {
                    Text(stringResource(R.string.conversation_browser_check_status))
                }
            }
        } else if (ready || phase == Phase.RetryApply) {
            ConversationActionButtons {
                Button(onClick = { model.allow(request) }) {
                    Text(
                        stringResource(
                            if (entry.browserCompleted) R.string.recovery_continue
                            else R.string.conversation_browser_allow,
                        ),
                    )
                }
                if (ready && !entry.browserCompleted) {
                    OutlinedButton(onClick = { model.cancel(request) }) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun CodexResetCard(
    request: ConversationWorkspaceRequest.Reset,
    model: WorkspaceConversationActionModel,
    entry: Entry,
    modifier: Modifier,
) {
    val account = entry.account
    val refreshing = entry.phase == Phase.Reading
    val canReset = entry.phase == Phase.Ready && account?.canReset() == true
    var reviewed by
        remember(request, model, LocalConversationOverlayEpoch.current) {
            mutableStateOf<RecoverySubscriptionsSubscriptionsItem?>(null)
        }
    reviewed?.let { selection ->
        OkouConfirmationDialog(
            title = stringResource(R.string.recovery_reset_title),
            confirm = stringResource(R.string.recovery_reset_title),
            onDismiss = { reviewed = null },
            onConfirm = {
                reviewed = null
                model.reset(request, selection)
            },
            confirmEnabled = canReset && account.label() == selection.label(),
        ) {
            Text(stringResource(R.string.recovery_reset_confirmation, selection.label()))
        }
    }
    val status =
        when (entry.phase) {
            Phase.Ready ->
                when {
                    account?.isCodex != true -> R.string.conversation_reset_unsupported
                    account.needsReconnect -> R.string.conversation_reset_reconnect
                    account.subscriptionResetSupported != true ->
                        R.string.conversation_reset_unsupported
                    account.subscriptionResetCredits == null ->
                        R.string.conversation_reset_credits_unknown
                    account.subscriptionResetCredits <= 0 -> R.string.conversation_reset_no_credit
                    else -> null
                }
            Phase.ReadFailed -> R.string.recovery_read_failed
            Phase.CheckingReset,
            Phase.Applying -> R.string.recovery_checking_reset
            Phase.RetryApply -> R.string.recovery_reset_unknown
            Phase.ResetDone ->
                when (entry.outcome) {
                    ResetSubscriptionResultOutcome.RESET -> R.string.conversation_reset_done
                    ResetSubscriptionResultOutcome.ALREADYREDEEMED ->
                        R.string.conversation_reset_already_redeemed
                    ResetSubscriptionResultOutcome.NOTHINGTORESET ->
                        R.string.conversation_reset_nothing
                    ResetSubscriptionResultOutcome.NOCREDIT -> R.string.recovery_no_credit
                    null -> null
                }
            else -> null
        }
    FailureFeedbackCard(
        R.string.conversation_reset_title,
        modifier,
        testTag = "conversation_codex_reset",
    ) {
        if (account?.isCodex == true) {
            CodexResetInformation(account)
        } else if (account == null && refreshing) {
            ConversationActionSkeleton(request, "conversation_reset_skeleton")
        }
        status?.let {
            RecoveryNote(
                stringResource(it),
                error =
                    status == R.string.conversation_reset_reconnect ||
                        status == R.string.recovery_no_credit,
                announced = true,
            )
        }
        val action =
            when {
                canReset ||
                    (refreshing || entry.phase == Phase.ReadFailed) &&
                        account?.canReset() == true -> R.string.recovery_reset_title
                entry.phase == Phase.RetryApply -> R.string.recovery_reset_retry
                else -> null
            }
        if (action != null) {
            ConversationActionButtons {
                Button(
                    onClick = {
                        if (entry.phase == Phase.RetryApply) model.retryReset(request)
                        else reviewed = account
                    },
                    enabled = canReset || entry.phase == Phase.RetryApply,
                ) {
                    Text(stringResource(action))
                }
            }
        }
    }
}
