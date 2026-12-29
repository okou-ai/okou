package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.chat.GmailTriggerState.Unavailable
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.workflows.GmailTriggerRule
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun GmailTriggerCard(card: GmailTriggerRequest, modifier: Modifier) {
    val model = LocalConversationActionCards.current?.gmailTriggers
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val switches by model.switches.collectAsStateWithLifecycle()
    if (switches[GmailReviewSwitch] != true) return
    key(model, card) {
        LifecycleResumeEffect(model, card) {
            model.activate(card)
            onPauseOrDispose { model.deactivate(card) }
        }
        val state by remember {
            model.observe(card)
        }
            .collectAsStateWithLifecycle(initialValue = model.current(card))
        ConversationActionCard(
            title = R.string.gmail_trigger_title,
            modifier = modifier,
            testTag = "gmail-trigger-card",
        ) {
            val prompt = stringResource(R.string.gmail_trigger_followup)
            when (val current = state) {
                GmailTriggerState.Checking ->
                    ConversationActionSkeleton(card, "gmail-trigger-checking")
                GmailTriggerState.Closed ->
                    ConversationActionNote(
                        stringResource(CardsR.string.conversation_action_cancelled),
                    )
                is Unavailable -> GmailTriggerFailure(current) { model.check(card) }
                is GmailTriggerState.RefreshFailed ->
                    GmailTriggerFailure(Unavailable.CheckFailed, current.retrying) {
                        model.check(card)
                    }
                is GmailTriggerState.Review ->
                    GmailTriggerReviewContent(card, model, current, prompt)
                is GmailTriggerState.Created -> {
                    current.proposal?.let { GmailTriggerSummary(it) }
                    ConversationActionNote(
                        stringResource(R.string.gmail_trigger_created),
                        announced = true,
                    )
                    followupStatusCopy(
                            current.followup,
                            CardsR.string.chat_connector_followup_failed,
                        )
                        ?.let {
                            ConversationActionNote(it)
                        }
                    if (!current.followup.isReceipt) {
                        ConversationActionButtons {
                            OkouActionButton(
                                label = stringResource(CardsR.string.conversation_action_continue),
                                onClick = { model.continueChat(card, prompt) },
                                enabled = current.followup.canSend,
                                pending = current.followup == FollowupState.Sending,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GmailTriggerFailure(
    problem: Unavailable,
    retrying: Boolean = false,
    onReview: () -> Unit,
) {
    val message =
        when (problem) {
            Unavailable.CheckFailed -> CardsR.string.conversation_action_check_failed
            Unavailable.WrongMailbox -> R.string.gmail_trigger_wrong_mailbox
            Unavailable.MissingLabel -> R.string.gmail_trigger_missing_label
            Unavailable.ReviewRequired -> R.string.gmail_trigger_review_required
            Unavailable.Unconfirmed -> R.string.gmail_trigger_unconfirmed
        }
    val action =
        when (problem) {
            Unavailable.Unconfirmed -> CardsR.string.conversation_action_check_status
            Unavailable.CheckFailed -> UiR.string.okou_retry
            else -> R.string.gmail_trigger_review_again
        }
    ConversationActionNote(stringResource(message), error = true)
    ConversationActionButtons {
        OkouActionButton(
            label = stringResource(action),
            onClick = onReview,
            enabled = !retrying,
            pending = retrying,
        )
    }
}

@Composable
private fun GmailTriggerSummary(proposal: GmailTriggerProposal) {
    ConversationActionText(proposal.workflowName)
    GmailTriggerRule(proposal)
    proposal.mailbox?.let { ConversationActionText(it) }
}

@Composable
private fun GmailTriggerReviewContent(
    card: GmailTriggerRequest,
    model: GmailTriggerModel,
    review: GmailTriggerState.Review,
    prompt: String,
) {
    val proposal = review.proposal
    GmailTriggerSummary(proposal)
    val mailboxes = proposal.mailboxes
    if (mailboxes.size > 1) {
        ConversationActionText(stringResource(R.string.gmail_trigger_mailbox))
        Column(Modifier.selectableGroup()) {
            for (mailbox in mailboxes) {
                ConversationFieldRadio(
                    label = mailbox.email,
                    selected = review.selected == mailbox,
                    enabled = !review.busy,
                ) {
                    model.select(card, mailbox)
                }
            }
        }
    } else if (proposal.mailbox == null) {
        review.selected?.let { ConversationActionText(it.email) }
    }
    if (review.needsConnection) {
        ConversationActionText(
            stringResource(
                if (review.selected?.reconnectId != null) R.string.gmail_trigger_reconnect
                else R.string.gmail_trigger_connect,
            ),
        )
    }
    if (review.phase == GmailTriggerState.Review.Phase.SignInFailed) {
        ConversationActionNote(stringResource(R.string.gmail_trigger_sign_in_failed), error = true)
    }
    val create = stringResource(R.string.gmail_trigger_create)
    val connect = stringResource(R.string.gmail_trigger_authorize)
    ConversationActionButtons {
        OkouActionButton(
            label = if (review.needsConnection) connect else create,
            layoutLabels = listOf(create, connect),
            onClick = { model.approve(card, review, prompt) },
            enabled = review.canApprove,
            pending = review.busy,
        )
        OkouActionButton(
            label = stringResource(UiR.string.settings_cancel),
            onClick = { model.cancel(card) },
            treatment = OkouActionTreatment.Outline,
            enabled = !review.busy,
        )
    }
}
