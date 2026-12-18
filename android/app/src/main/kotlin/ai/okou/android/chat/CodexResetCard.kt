package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.chat.CodexResetModel.Phase
import ai.okou.android.core.ui.R as UiR
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun CodexResetCard(
    request: ConversationWorkspaceRequest.Reset,
    modifier: Modifier = Modifier,
) {
    val cards = LocalConversationActionCards.current
    val model = cards?.codexResets
    if (cards == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val entry = model.activeEntry(request)
    if (entry.phase == Phase.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val account = entry.account
    val refreshing = entry.phase == Phase.Reading
    val canReset = entry.phase == Phase.Ready && account?.canReset() == true
    val focus =
        rememberCardOverlayFocus(
            cards,
            request,
            busy = refreshing || entry.phase == Phase.Applying,
            enabled = canReset,
        )
    val accountStatus = account?.let { item ->
        val resetCredits = item.subscriptionResetCredits
        when {
            !item.isCodex -> R.string.conversation_reset_unsupported
            item.needsReconnect -> R.string.conversation_reset_reconnect
            item.subscriptionResetSupported != true -> R.string.conversation_reset_unsupported
            resetCredits == null -> R.string.conversation_reset_credits_unknown
            resetCredits <= 0 -> R.string.conversation_reset_no_credit
            else -> null
        }
    }
    val status =
        when (entry.phase) {
            Phase.Ready ->
                accountStatus
                    ?: if (account == null) R.string.conversation_reset_unsupported else null
            Phase.Reading -> accountStatus
            Phase.ReadFailed -> UiR.string.conversation_action_check_failed
            Phase.Applying -> null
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
            Phase.Unavailable -> null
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
                entry.phase == Phase.Applying ->
                    if (entry.retryingApply) R.string.recovery_reset_retry
                    else R.string.recovery_reset_title
                canReset ||
                    (refreshing || entry.phase == Phase.ReadFailed) &&
                        account?.canReset() == true -> R.string.recovery_reset_title
                entry.phase == Phase.RetryApply -> R.string.recovery_reset_retry
                else -> null
            }
        if (action != null) {
            val applying = entry.phase == Phase.Applying
            val idleLabel = stringResource(action)
            val pendingLabel =
                stringResource(
                    if (action == R.string.recovery_reset_retry) R.string.recovery_checking_reset
                    else R.string.conversation_reset_applying,
                )
            ConversationActionButtons {
                OkouActionButton(
                    label = if (applying) pendingLabel else idleLabel,
                    onClick = {
                        if (entry.phase == Phase.RetryApply) model.retryReset(request)
                        else if (canReset)
                            focus.open(ConversationCardOverlay.Reset(request, account))
                    },
                    modifier = Modifier.focusRequester(focus.requester),
                    enabled = canReset || entry.phase == Phase.RetryApply,
                    layoutLabels = listOf(idleLabel, pendingLabel),
                    retainDisabledFocus = applying,
                )
            }
        }
    }
}

@Composable
internal fun CodexResetModel.activeEntry(
    request: ConversationWorkspaceRequest.Reset,
): CodexResetModel.Entry {
    LifecycleResumeEffect(this, request) {
        activate(request)
        onPauseOrDispose { deactivate(request) }
    }
    val entry by
        remember(this, request) { observe(request) }
            .collectAsStateWithLifecycle(remember(this, request) { currentEntry(request) })
    return entry
}
