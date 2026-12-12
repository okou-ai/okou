package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.openWebLink
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalConversationBrowserUnavailable = compositionLocalOf<(() -> Unit)?> { null }

@Composable
internal fun ConversationHandoffCard(request: ConversationHandoff, modifier: Modifier) {
    val model = LocalWorkspaceConversationActions.current?.handoffs
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val entries by model.state.collectAsStateWithLifecycle()
    val entry = entries[request] ?: ConversationHandoffModel.Entry(busy = true)
    val status =
        entry.result
            ?.status
            .withRecordedFollowup(
                entry.consentId.takeIf { request is ConversationHandoff.Consent },
                HandoffStatus.Continued,
                HandoffStatus.FollowupRejected,
                HandoffStatus.FollowupRevoked,
            )
    val showUnconfirmed =
        !entry.busy && entry.followupUnconfirmed && status == HandoffStatus.Authorized
    val canOpenProviderWithoutStatus =
        when (status) {
            null ->
                entry.failed &&
                    (request is ConversationHandoff.Consent || request is ConversationHandoff.Spend)
            HandoffStatus.Unavailable -> request is ConversationHandoff.Spend
            else -> false
        }
    val context = LocalContext.current
    val onBrowserUnavailable = LocalConversationBrowserUnavailable.current
    val callback = stringResource(R.string.handoff_wallet_callback)
    val title =
        when (request) {
            is ConversationHandoff.Plan -> R.string.handoff_plan_title
            is ConversationHandoff.Consent -> R.string.handoff_wallet_connect_title
            is ConversationHandoff.Spend -> R.string.handoff_wallet_spend_title
            is ConversationHandoff.Hosted -> R.string.handoff_wallet_hosted_title
        }
    val notice =
        when {
            entry.busy -> R.string.chat_remote_checking
            entry.failed && request is ConversationHandoff.Plan ->
                R.string.handoff_plan_check_failed
            (entry.failed && status?.settled != true) || canOpenProviderWithoutStatus ->
                R.string.handoff_wallet_check_failed
            showUnconfirmed -> R.string.chat_remote_followup_unconfirmed
            status == HandoffStatus.Pending && request is ConversationHandoff.Spend ->
                R.string.handoff_wallet_spend_pending
            status == HandoffStatus.Pending -> R.string.handoff_wallet_connect_pending
            status == HandoffStatus.Authorized -> R.string.handoff_wallet_authorized
            status == HandoffStatus.Approved -> R.string.handoff_wallet_approved
            status == HandoffStatus.Continued && request is ConversationHandoff.Spend ->
                R.string.handoff_wallet_spend_continued
            status == HandoffStatus.Continued -> R.string.chat_remote_followup_sent
            status == HandoffStatus.FollowupRefused || status == HandoffStatus.FollowupRejected ->
                R.string.chat_followup_rejected
            status == HandoffStatus.FollowupRevoked -> R.string.chat_followup_revoked
            status == HandoffStatus.Expired -> R.string.handoff_wallet_expired
            status == HandoffStatus.Failed -> R.string.handoff_wallet_failed
            status == HandoffStatus.Stopped -> R.string.handoff_wallet_stopped
            status == HandoffStatus.Unavailable -> R.string.conversation_action_unavailable_title
            else -> null
        }
    FailureFeedbackCard(title, modifier, testTag = "conversation_handoff") {
        val planLabel =
            when (entry.result?.tier) {
                "free",
                "limited-free-1" -> R.string.handoff_plan_free
                "pro" -> R.string.handoff_plan_pro
                "team" -> R.string.handoff_plan_team
                else -> null
            }
        if (planLabel != null) {
            ConversationActionText(
                stringResource(R.string.handoff_plan_current, stringResource(planLabel)),
            )
        }
        if (entry.busy && entry.result == null) {
            ConversationActionSkeleton(request, "conversation_handoff_skeleton")
        } else if (notice != null) {
            RecoveryNote(
                stringResource(notice),
                error =
                    notice == R.string.handoff_wallet_failed ||
                        notice == R.string.chat_followup_rejected ||
                        notice == R.string.chat_followup_revoked,
                announced = true,
            )
        }
        val buttonLabel =
            when {
                status == HandoffStatus.Authorized -> R.string.recovery_continue
                canOpenProviderWithoutStatus -> R.string.handoff_wallet_open_link
                status != HandoffStatus.Open && status != HandoffStatus.Pending -> null
                request is ConversationHandoff.Plan -> R.string.handoff_plan_compare
                request is ConversationHandoff.Consent -> R.string.handoff_wallet_authorize
                request is ConversationHandoff.Spend -> R.string.handoff_wallet_review
                else -> R.string.handoff_wallet_open_link
            }
        if (buttonLabel != null) {
            ConversationActionButtons {
                Button(
                    onClick = {
                        if (
                            status == HandoffStatus.Authorized &&
                                request is ConversationHandoff.Consent
                        ) {
                            model.continueConsent(request, callback)
                        } else if (!openWebLink(context, request.url)) {
                            onBrowserUnavailable?.invoke()
                        }
                    },
                    enabled = !entry.busy,
                ) {
                    Text(stringResource(buttonLabel))
                }
            }
        }
    }
}
