package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.openWebLink
import ai.okou.android.web.LocalAuthenticatedWebOpener
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun ConversationHandoffCard(request: ConversationHandoff, modifier: Modifier) {
    val model = LocalConversationActionCards.current?.apkFinancialCards?.conversationHandoffs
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
    val status = entry.result?.status
    val settledFollowup = entry.followup.takeIf { it.isReceipt }
    val showFollowupFailed =
        !entry.busy && entry.followup == FollowupState.Failed && status == HandoffStatus.Authorized
    val canOpenProviderWithoutStatus =
        settledFollowup == null &&
            when (status) {
                null ->
                    entry.failed &&
                        (request is ConversationHandoff.Consent ||
                            request is ConversationHandoff.Spend)
                HandoffStatus.Unavailable -> request is ConversationHandoff.Spend
                else -> false
            }
    val context = LocalContext.current
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current
    val onBrowserUnavailable = LocalConversationBrowserUnavailable.current
    val callback = stringResource(R.string.handoff_wallet_callback)
    val title =
        when (request) {
            is ConversationHandoff.Plan -> R.string.handoff_plan_title
            is ConversationHandoff.Consent -> R.string.handoff_wallet_connect_title
            is ConversationHandoff.Spend -> R.string.handoff_wallet_spend_title
            is ConversationHandoff.Hosted -> R.string.handoff_wallet_hosted_title
        }
    val cardTitle = stringResource(title)
    val notice =
        when {
            entry.busy && entry.followup != FollowupState.Sending ->
                ActionStatusNote(CardsR.string.conversation_action_checking)
            entry.failed && request is ConversationHandoff.Plan ->
                ActionStatusNote(R.string.handoff_plan_check_failed)
            (entry.failed && status == null && !entry.isSettled) || canOpenProviderWithoutStatus ->
                ActionStatusNote(R.string.handoff_wallet_check_failed)
            settledFollowup != null -> followupStatusCopy(settledFollowup)
            showFollowupFailed ->
                ActionStatusNote(CardsR.string.chat_connector_followup_failed, error = true)
            status == HandoffStatus.Pending && request is ConversationHandoff.Spend ->
                ActionStatusNote(R.string.handoff_wallet_spend_pending)
            status == HandoffStatus.Pending ->
                ActionStatusNote(R.string.handoff_wallet_connect_pending)
            status == HandoffStatus.Authorized ->
                ActionStatusNote(R.string.handoff_wallet_authorized)
            status == HandoffStatus.Approved -> ActionStatusNote(R.string.handoff_wallet_approved)
            status == HandoffStatus.Continued ->
                ActionStatusNote(R.string.handoff_wallet_spend_continued)
            status == HandoffStatus.Expired -> ActionStatusNote(R.string.handoff_wallet_expired)
            status == HandoffStatus.Failed ->
                ActionStatusNote(R.string.handoff_wallet_failed, error = true)
            status == HandoffStatus.Stopped -> ActionStatusNote(R.string.handoff_wallet_stopped)
            status == HandoffStatus.Unavailable ->
                ActionStatusNote(CardsR.string.conversation_action_unavailable_title)
            else -> null
        }
    val planLabel =
        when (entry.result?.tier) {
            "free",
            "limited-free-1" -> R.string.handoff_plan_free
            "pro" -> R.string.handoff_plan_pro
            "team" -> R.string.handoff_plan_team
            else -> null
        }
    val plan = planLabel?.let { stringResource(R.string.handoff_plan_current, stringResource(it)) }
    val buttonLabel =
        when {
            settledFollowup != null -> null
            status == HandoffStatus.Authorized -> CardsR.string.conversation_action_continue
            canOpenProviderWithoutStatus -> R.string.handoff_wallet_open_link
            status != HandoffStatus.Open && status != HandoffStatus.Pending -> null
            request is ConversationHandoff.Plan -> R.string.handoff_plan_compare
            request is ConversationHandoff.Consent -> R.string.handoff_wallet_authorize
            request is ConversationHandoff.Spend -> R.string.handoff_wallet_review
            else -> R.string.handoff_wallet_open_link
        }
    val loading = entry.busy && entry.result == null && !entry.failed
    val sending = entry.followup == FollowupState.Sending
    ConversationApprovalCard(
        title = cardTitle,
        icon = UiR.drawable.okou_ic_coins,
        subtitle = plan,
        status =
            stringResource(
                when {
                    loading -> CardsR.string.conversation_approval_loading
                    sending -> UiR.string.composer_sending
                    notice != null -> notice.labelRes
                    else -> buttonLabel ?: CardsR.string.conversation_approval_waiting
                },
            ),
        testTag = "conversation_handoff",
        modifier = modifier,
        enabled = !loading,
    ) { close ->
        ConversationApprovalSheet(
            title = cardTitle,
            onDismiss = close,
            footer = {
                if (buttonLabel == null) {
                    ConversationApprovalDone(close)
                    return@ConversationApprovalSheet
                }
                val isContinueAction = buttonLabel == CardsR.string.conversation_action_continue
                val idleLabel = stringResource(buttonLabel)
                val sendingLabel = stringResource(UiR.string.composer_sending)
                ConversationApprovalActions {
                    OkouActionButton(
                        label = if (isContinueAction && sending) sendingLabel else idleLabel,
                        onClick = {
                            if (
                                status == HandoffStatus.Authorized &&
                                    request is ConversationHandoff.Consent
                            ) {
                                model.continueConsent(request, callback)
                            } else if (
                                !openWebLink(
                                    context,
                                    request.url,
                                    authenticatedWebOpener,
                                    cardTitle,
                                )
                            ) {
                                // The conversation reports it, which the open sheet would cover.
                                close()
                                onBrowserUnavailable?.invoke()
                            }
                        },
                        enabled = !entry.busy,
                        layoutLabels =
                            if (isContinueAction) listOf(idleLabel, sendingLabel) else emptyList(),
                        pending = isContinueAction && sending,
                    )
                }
            },
        ) {
            notice?.let { ConversationApprovalStatus(it) }
            val service = request.url.toHttpUrlOrNull()?.host
            if (plan != null || service != null)
                OkouApprovalSection {
                    plan?.let { ConversationApprovalText(it) }
                    service?.let {
                        OkouApprovalDetailRow(
                            stringResource(CardsR.string.approval_service),
                            it,
                        )
                    }
                }
        }
    }
}
