package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.settings.CodexResetModel
import ai.okou.android.settings.CodexResetModel.Phase
import ai.okou.android.settings.CodexResetRequest
import ai.okou.android.settings.ModelAccountQuotaRow
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.SubscriptionResetOutcome
import ai.okou.android.settings.isCodex
import ai.okou.android.settings.quotas
import ai.okou.android.settings.rememberModelAccountResetClock
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat

@Composable
internal fun CodexResetCard(
    request: CodexResetRequest,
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
    val eligibleAccount = entry.eligibleAccount
    val canReset = entry.phase == Phase.Ready && eligibleAccount != null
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
            Phase.ReadFailed -> CardsR.string.conversation_action_check_failed
            Phase.Applying -> null
            Phase.RetryApply -> R.string.recovery_reset_unknown
            Phase.ResetDone ->
                when (entry.outcome) {
                    SubscriptionResetOutcome.RESET -> R.string.conversation_reset_done
                    SubscriptionResetOutcome.ALREADYREDEEMED ->
                        R.string.conversation_reset_already_redeemed
                    SubscriptionResetOutcome.NOTHINGTORESET -> R.string.conversation_reset_nothing
                    SubscriptionResetOutcome.NOCREDIT -> R.string.recovery_no_credit
                    null -> null
                }
            Phase.Unavailable -> null
        }
    val note = status?.let {
        ActionStatusNote(
            it,
            tone =
                when (it) {
                    R.string.conversation_reset_reconnect,
                    R.string.recovery_no_credit -> ConversationNoteTone.Error
                    R.string.conversation_reset_done -> ConversationNoteTone.Success
                    else -> ConversationNoteTone.Muted
                },
        )
    }
    val action =
        when {
            entry.phase == Phase.Applying ->
                if (entry.retryingApply) R.string.recovery_reset_retry
                else R.string.recovery_reset_title
            canReset ||
                (refreshing || entry.phase == Phase.ReadFailed) && eligibleAccount != null ->
                R.string.recovery_reset_title
            entry.phase == Phase.RetryApply -> R.string.recovery_reset_retry
            else -> null
        }
    val applying = entry.phase == Phase.Applying
    val pendingLabel =
        stringResource(
            if (action == R.string.recovery_reset_retry) R.string.recovery_checking_reset
            else R.string.conversation_reset_applying,
        )
    val loading = account == null && refreshing
    val title = stringResource(R.string.conversation_reset_title)
    ConversationApprovalCard(
        title = title,
        icon = UiR.drawable.okou_ic_update,
        subtitle = account?.visibleName,
        status =
            when {
                applying -> pendingLabel
                note != null -> stringResource(note.labelRes)
                loading -> stringResource(CardsR.string.conversation_approval_loading)
                else -> stringResource(CardsR.string.conversation_approval_waiting)
            },
        testTag = "conversation_codex_reset",
        modifier = modifier.then(focus.focusTracker),
        focusRequester = focus.requester,
        enabled = !loading,
    ) { close ->
        ConversationApprovalSheet(
            title = title,
            onDismiss = close,
            footer = {
                if (action == null) {
                    ConversationApprovalDone(close)
                    return@ConversationApprovalSheet
                }
                val idleLabel = stringResource(action)
                ConversationApprovalActions {
                    OkouActionButton(
                        label = if (applying) pendingLabel else idleLabel,
                        onClick = {
                            if (entry.phase == Phase.RetryApply) model.retryReset(request)
                            else if (canReset) {
                                // Spending a credit is confirmed in the conversation's dialog.
                                close()
                                focus.open(ConversationCardOverlay.Reset(request, eligibleAccount))
                            }
                        },
                        enabled = canReset || entry.phase == Phase.RetryApply,
                        layoutLabels = listOf(idleLabel, pendingLabel),
                        pending = applying,
                    )
                }
            },
        ) {
            note?.let { ConversationApprovalStatus(it) }
            if (account?.isCodex == true) {
                CodexResetDetails(account)
            }
        }
    }
}

@Composable
private fun CodexResetDetails(account: ModelAccountSubscription) {
    val locale = LocalLocale.current.platformLocale
    val integer = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val quotas = remember(account) { account.quotas() }
    val quotaDeadlines = remember(quotas) { quotas.mapNotNull { it.resetAt } }
    val currentTime = rememberModelAccountResetClock(account, quotaDeadlines)
    val accountLabel = account.visibleName
    val summaryReset =
        if (quotas.none { it.resetAt != null }) recoveryDate(account.subscriptionNextResetAt)
        else null
    val resetCredits = account.subscriptionResetCredits
    if (accountLabel == null && quotas.isEmpty() && summaryReset == null && resetCredits == null) {
        return
    }
    val quotaModifier =
        Modifier.fillMaxWidth().padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md)
    OkouApprovalSection {
        accountLabel?.let { OkouApprovalDetailRow(stringResource(R.string.recovery_account), it) }
        for (quota in quotas) {
            ModelAccountQuotaRow(quota, currentTime, quotaModifier)
        }
        summaryReset?.let {
            OkouApprovalDetailRow(stringResource(R.string.recovery_reset_time), it)
        }
        resetCredits?.let {
            OkouApprovalDetailRow(
                stringResource(SettingsR.string.settings_account_reset_available),
                integer.format(it),
            )
        }
    }
}

@Composable
internal fun CodexResetModel.activeEntry(
    request: CodexResetRequest,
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
