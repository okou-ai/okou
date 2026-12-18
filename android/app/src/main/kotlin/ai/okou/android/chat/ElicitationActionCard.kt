package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ElicitationActionCard(
    request: ElicitationActionRequest,
    modifier: Modifier = Modifier,
) {
    val cards = LocalConversationActionCards.current
    val model = cards?.elicitationActions
    if (cards == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val state = model.activeCard(request)
    val entry = state.entry
    val focus =
        rememberCardOverlayFocus(
            cards,
            request,
            busy = entry == FollowupState.Sending || state.editor != null,
            enabled = state.editor == null && entry.canSend,
        )

    val schema = request.payload.schema
    val form = schema.fields.isNotEmpty()
    val choice = schema.inlineChoice
    val opensSheet = form && choice == null
    val answer = state.inlineDraft
    ConversationActionCard(
        R.string.elicitation_title,
        modifier,
        testTag = "elicitation-action-card",
        titleText = request.payload.title,
    ) {
        request.payload.source?.let { ConversationActionText(it) }
        ConversationActionText(request.payload.message)
        val actionsEnabled = state.editor == null && entry.canSend
        if (!entry.isReceipt && choice != null) {
            ElicitationActionField(
                key = choice.key,
                field = choice.value,
                value = answer[choice.key],
                text = null,
                required = true,
                enabled = actionsEnabled,
                issue = null,
                change = { value -> model.selectInlineChoice(request, value) },
                toggleOption = { _, _ -> },
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        val sending = entry == FollowupState.Sending
        val submitPending =
            !opensSheet && sending && state.pendingAction == ElicitationPendingAction.Submit
        val declinePending = sending && state.pendingAction == ElicitationPendingAction.Decline
        val cancelPending = sending && state.pendingAction == ElicitationPendingAction.Cancel
        val inlinePendingButtonShown =
            !entry.isReceipt && (submitPending || declinePending || cancelPending)
        if (!inlinePendingButtonShown) ElicitationStatus(entry)
        if (!entry.isReceipt) {
            val submittingLabel = stringResource(R.string.elicitation_submitting)
            val primaryLabel =
                stringResource(
                    if (opensSheet) R.string.elicitation_answer else R.string.elicitation_submit,
                )
            val declineLabel =
                stringResource(
                    if (form) R.string.elicitation_decline_answer else R.string.elicitation_decline,
                )
            val cancelLabel = stringResource(R.string.elicitation_cancel_request)
            ConversationActionButtons {
                OkouActionButton(
                    label = if (submitPending) submittingLabel else primaryLabel,
                    onClick = {
                        if (opensSheet) focus.open(ConversationCardOverlay.Form(request))
                        else model.submit(request)
                    },
                    modifier = Modifier.focusRequester(focus.requester),
                    enabled = actionsEnabled && (choice == null || answer.isNotEmpty()),
                    layoutLabels =
                        if (opensSheet) emptyList() else listOf(primaryLabel, submittingLabel),
                    retainDisabledFocus = submitPending,
                )
                OkouActionButton(
                    label = if (declinePending) submittingLabel else declineLabel,
                    onClick = { model.decline(request) },
                    enabled = actionsEnabled,
                    treatment = OkouActionTreatment.Outline,
                    layoutLabels = listOf(declineLabel, submittingLabel),
                    retainDisabledFocus = declinePending,
                )
                OkouActionButton(
                    label = if (cancelPending) submittingLabel else cancelLabel,
                    onClick = { model.cancelRequest(request) },
                    enabled = actionsEnabled,
                    treatment = OkouActionTreatment.Text,
                    layoutLabels = listOf(cancelLabel, submittingLabel),
                    retainDisabledFocus = cancelPending,
                )
            }
        }
    }
}

@Composable
internal fun ElicitationActionModel.activeCard(
    request: ElicitationActionRequest,
): ElicitationCardState {
    LifecycleResumeEffect(this, request) {
        activate(request)
        onPauseOrDispose { deactivate(request) }
    }
    val card by
        remember(this, request) { observe(request) }
            .collectAsStateWithLifecycle(remember(this, request) { currentCard(request) })
    return card
}

@Composable
internal fun ElicitationStatus(entry: FollowupState) {
    val status =
        when (entry) {
            FollowupState.Sent -> ActionStatusNote(R.string.elicitation_submitted)
            FollowupState.Rejected ->
                ActionStatusNote(UiR.string.chat_followup_rejected, error = true)
            FollowupState.Revoked ->
                ActionStatusNote(UiR.string.chat_followup_revoked, error = true)
            FollowupState.Sending -> ActionStatusNote(R.string.elicitation_submitting)
            FollowupState.Failed ->
                ActionStatusNote(R.string.elicitation_write_failed, error = true)
            FollowupState.Idle -> null
        }
    status?.let { ConversationActionNote(it) }
}
