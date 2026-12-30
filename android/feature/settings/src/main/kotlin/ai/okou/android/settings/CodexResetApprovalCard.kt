package ai.okou.android.settings

import ai.okou.android.OkouActionButton
import ai.okou.android.chat.ActionStatusNote
import ai.okou.android.chat.ConversationApprovalActions
import ai.okou.android.chat.ConversationApprovalCard
import ai.okou.android.chat.ConversationApprovalDone
import ai.okou.android.chat.ConversationApprovalSheet
import ai.okou.android.chat.ConversationApprovalStatus
import ai.okou.android.chat.ConversationNoteTone
import ai.okou.android.chat.ConversationUnavailableActionCard
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberShortDateTime
import ai.okou.android.settings.CodexResetModel.Entry
import ai.okou.android.settings.CodexResetModel.Phase
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat

@Composable
fun CodexResetModel.activeEntry(
    request: CodexResetRequest,
): Entry {
    LifecycleResumeEffect(this, request) {
        activate(request)
        onPauseOrDispose { deactivate(request) }
    }
    val entry by
        remember(this, request) { observe(request) }
            .collectAsStateWithLifecycle(remember(this, request) { currentEntry(request) })
    return entry
}

internal enum class ResetCardAction(@StringRes val label: Int, @StringRes val pendingLabel: Int) {
    Reset(R.string.recovery_reset_title, R.string.conversation_reset_applying),
    Retry(R.string.recovery_reset_retry, R.string.recovery_checking_reset),
}

internal val Entry.cardAction: ResetCardAction?
    get() =
        when (phase) {
            Phase.Reading,
            Phase.Ready,
            Phase.ReadFailed ->
                ResetCardAction.Reset.takeIf { eligibility == ResetEligibility.Eligible }
            Phase.Applying -> if (retryingApply) ResetCardAction.Retry else ResetCardAction.Reset
            Phase.RetryApply -> ResetCardAction.Retry
            Phase.ResetDone,
            Phase.Unavailable -> null
        }

internal val Entry.cardNote: ActionStatusNote?
    get() =
        when (phase) {
            Phase.Reading -> account?.let { eligibility.note() }
            Phase.Ready -> eligibility.note()
            Phase.ReadFailed -> ActionStatusNote(CardsR.string.conversation_action_check_failed)
            Phase.RetryApply -> ActionStatusNote(R.string.recovery_reset_unknown)
            Phase.ResetDone ->
                when (outcome) {
                    SubscriptionResetOutcome.RESET ->
                        ActionStatusNote(
                            R.string.conversation_reset_done,
                            tone = ConversationNoteTone.Success,
                        )
                    SubscriptionResetOutcome.ALREADYREDEEMED ->
                        ActionStatusNote(R.string.conversation_reset_already_redeemed)
                    SubscriptionResetOutcome.NOTHINGTORESET ->
                        ActionStatusNote(R.string.conversation_reset_nothing)
                    SubscriptionResetOutcome.NOCREDIT ->
                        ActionStatusNote(R.string.recovery_no_credit, error = true)
                    null -> null
                }
            Phase.Applying,
            Phase.Unavailable -> null
        }

private fun ResetEligibility.note(): ActionStatusNote? =
    when (this) {
        ResetEligibility.Eligible -> null
        ResetEligibility.Reconnect ->
            ActionStatusNote(R.string.conversation_reset_reconnect, error = true)
        ResetEligibility.Unsupported -> ActionStatusNote(R.string.conversation_reset_unsupported)
        ResetEligibility.UnknownCredits ->
            ActionStatusNote(R.string.conversation_reset_credits_unknown)
        ResetEligibility.NoCredit -> ActionStatusNote(R.string.conversation_reset_no_credit)
    }

@Composable
fun CodexResetApprovalCard(
    entry: Entry,
    focusRequester: FocusRequester,
    onReview: (ModelAccountSubscription) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (entry.phase == Phase.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val account = entry.account
    val note = entry.cardNote
    val action = entry.cardAction
    val loading = account == null && entry.phase == Phase.Reading
    val applying = entry.phase == Phase.Applying
    val title = stringResource(R.string.conversation_reset_title)
    ConversationApprovalCard(
        title = title,
        icon = UiR.drawable.okou_ic_update,
        subtitle = account?.visibleName,
        status =
            when {
                applying && action != null -> stringResource(action.pendingLabel)
                note != null -> stringResource(note.labelRes)
                loading -> stringResource(CardsR.string.conversation_approval_loading)
                else -> stringResource(CardsR.string.conversation_approval_waiting)
            },
        testTag = "conversation_codex_reset",
        modifier = modifier,
        focusRequester = focusRequester,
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
                val idleLabel = stringResource(action.label)
                val pendingLabel = stringResource(action.pendingLabel)
                val reviewed = entry.reviewableAccount
                val retry = entry.phase == Phase.RetryApply
                ConversationApprovalActions {
                    OkouActionButton(
                        label = if (applying) pendingLabel else idleLabel,
                        onClick = {
                            if (retry) onRetry()
                            else if (reviewed != null) {
                                close()
                                onReview(reviewed)
                            }
                        },
                        enabled = reviewed != null || retry,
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
fun rememberSubscriptionResetTime(value: String?): String? {
    val time = remember(value) { parseQuotaResetAt(value)?.toEpochMilliseconds() }
    return time?.let { rememberShortDateTime(it) }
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
        if (quotaDeadlines.isEmpty()) rememberSubscriptionResetTime(account.subscriptionNextResetAt)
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
                stringResource(R.string.settings_account_reset_available),
                integer.format(it),
            )
        }
    }
}
