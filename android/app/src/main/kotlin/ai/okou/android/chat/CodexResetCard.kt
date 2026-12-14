package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.chat.CodexResetModel.Phase
import androidx.compose.material3.Button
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

internal val LocalCodexResets = staticCompositionLocalOf<CodexResetModel?> { null }

@Composable
internal fun CodexResetCard(
    request: ConversationWorkspaceRequest.Reset,
    modifier: Modifier = Modifier,
) {
    val model = LocalCodexResets.current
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
    if (entry.phase == Phase.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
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
            Phase.Ready -> {
                val resetCredits = account?.subscriptionResetCredits
                when {
                    account?.isCodex != true -> R.string.conversation_reset_unsupported
                    account.needsReconnect -> R.string.conversation_reset_reconnect
                    account.subscriptionResetSupported != true ->
                        R.string.conversation_reset_unsupported
                    resetCredits == null -> R.string.conversation_reset_credits_unknown
                    resetCredits <= 0 -> R.string.conversation_reset_no_credit
                    else -> null
                }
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
    ConversationActionCard(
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
            ConversationActionNote(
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
