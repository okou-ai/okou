package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.openWebLink
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalConversationBrowserUnavailable = compositionLocalOf<(() -> Unit)?> { null }
internal val LocalConversationHandoffs =
    staticCompositionLocalOf<ConversationHandoffModel?> { null }

@Composable
internal fun ConversationHandoffCard(request: ConversationHandoff, modifier: Modifier) {
    val model = LocalConversationHandoffs.current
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
    val settledFollowup = entry.followup.takeIf { it.isSettled }
    val showUnconfirmed =
        !entry.busy && entry.followupUnconfirmed && status == HandoffStatus.Authorized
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
            entry.busy -> ActionStatusNote(R.string.conversation_action_checking)
            entry.failed && request is ConversationHandoff.Plan ->
                ActionStatusNote(R.string.handoff_plan_check_failed)
            (entry.failed && !entry.isSettled) || canOpenProviderWithoutStatus ->
                ActionStatusNote(R.string.handoff_wallet_check_failed)
            settledFollowup != null -> followupStatusCopy(settledFollowup)
            showUnconfirmed ->
                followupStatusCopy(
                    FollowupState.Unconfirmed,
                    unconfirmedRes = R.string.conversation_action_access_followup_unconfirmed,
                )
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
                ActionStatusNote(R.string.conversation_action_unavailable_title)
            else -> null
        }
    ConversationActionCard(title, modifier, testTag = "conversation_handoff") {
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
            ConversationActionNote(notice)
        }
        val buttonLabel =
            when {
                settledFollowup != null -> null
                status == HandoffStatus.Authorized -> R.string.conversation_action_continue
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
