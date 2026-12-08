package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.openWebLink
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ConversationHandoffCard(request: ConversationHandoff, modifier: Modifier) {
    val model = LocalWorkspaceConversationActions.current?.handoffs
    if (model == null) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val entries by model.state.collectAsStateWithLifecycle()
    val entry = entries[request] ?: ConversationHandoffModel.Entry(busy = true)
    val status = entry.result?.status
    val canOpenProviderWithoutStatus =
        when (status) {
            null ->
                entry.failed &&
                    (request is ConversationHandoff.Consent || request is ConversationHandoff.Spend)
            HandoffStatus.Unavailable -> request is ConversationHandoff.Spend
            else -> false
        }
    val context = LocalContext.current
    var browserFailed by remember(request) { mutableStateOf(false) }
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
            entry.failed && request is ConversationHandoff.Plan -> R.string.recovery_read_failed
            entry.failed || canOpenProviderWithoutStatus -> R.string.handoff_wallet_check_failed
            entry.followupUnconfirmed -> R.string.chat_remote_followup_unconfirmed
            status == HandoffStatus.Pending && request is ConversationHandoff.Spend ->
                R.string.handoff_wallet_spend_pending
            status == HandoffStatus.Pending -> R.string.handoff_wallet_connect_pending
            status == HandoffStatus.Authorized -> R.string.handoff_wallet_authorized
            status == HandoffStatus.Approved -> R.string.handoff_wallet_approved
            status == HandoffStatus.Continued && request is ConversationHandoff.Spend ->
                R.string.handoff_wallet_spend_continued
            status == HandoffStatus.Continued -> R.string.chat_remote_followup_sent
            status == HandoffStatus.Expired -> R.string.handoff_wallet_expired
            status == HandoffStatus.Failed -> R.string.handoff_wallet_failed
            status == HandoffStatus.Stopped -> R.string.handoff_wallet_stopped
            status == HandoffStatus.Unavailable -> R.string.conversation_action_unavailable_title
            entry.busy -> R.string.chat_remote_checking
            else -> null
        }
    FailureFeedbackCard(title, modifier, testTag = "conversation_handoff") {
        entry.result?.tier?.let {
            RecoveryNote(
                stringResource(R.string.handoff_plan_current, it.replaceFirstChar(Char::titlecase)),
            )
        }
        notice?.let { RecoveryNote(stringResource(it), error = entry.failed, announced = true) }
        if (browserFailed)
            RecoveryNote(stringResource(R.string.auth_browser_unavailable), error = true)
        val buttonLabel =
            when {
                entry.followupUnconfirmed -> R.string.chat_remote_retry_followup
                status == HandoffStatus.Authorized -> R.string.recovery_continue
                canOpenProviderWithoutStatus -> R.string.artifact_open_website
                status != HandoffStatus.Open && status != HandoffStatus.Pending -> null
                request is ConversationHandoff.Plan -> R.string.handoff_plan_compare
                request is ConversationHandoff.Consent -> R.string.handoff_wallet_authorize
                request is ConversationHandoff.Spend -> R.string.handoff_wallet_review
                else -> R.string.artifact_open_website
            }
        if (buttonLabel != null) {
            Button(
                onClick = {
                    when {
                        status == HandoffStatus.Authorized &&
                            request is ConversationHandoff.Consent ->
                            model.continueConsent(request, callback)
                        else -> browserFailed = !openWebLink(context, request.url)
                    }
                },
                modifier = Modifier.padding(top = 8.dp),
                enabled = !entry.busy,
            ) {
                Text(stringResource(buttonLabel))
            }
        }
    }
}
