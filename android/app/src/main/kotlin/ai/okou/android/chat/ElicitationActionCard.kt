package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.connectors.MemberToolGrant
import ai.okou.android.connectors.PermissionDuration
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
import kotlinx.serialization.json.JsonPrimitive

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
    if (state.isUnavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val memberState = state.memberConfirmation
    val payload =
        when (memberState) {
            null -> request.payload
            is MemberConfirmationState.Pending -> memberState.payload
            is MemberConfirmationState.Answered -> memberState.payload
            else -> {
                if (memberState == MemberConfirmationState.Unavailable && !entry.isReceipt) {
                    ConversationUnavailableActionCard(modifier)
                } else {
                    MemberConfirmationStatus(request, model, state, modifier)
                }
                return
            }
        }
    val focus =
        rememberCardOverlayFocus(
            cards,
            request,
            busy = entry == FollowupState.Sending || state.editor != null,
            enabled = state.editor == null && entry.canSend && !state.isCheckingStatus,
        )

    val grant = payload.grant
    val schema = payload.schema
    val form = schema.fields.isNotEmpty()
    val choice = schema.inlineChoice
    val opensSheet = form && choice == null
    val answer = state.inlineDraft
    val sending = entry == FollowupState.Sending
    val savedDecision =
        (memberState as? MemberConfirmationState.Answered)?.takeUnless {
            sending && state.pendingAction != ElicitationPendingAction.Notify
        }
    val showSavedDecision = savedDecision != null
    ConversationActionCard(
        null,
        modifier,
        testTag = "elicitation-action-card",
        titleText = grant?.let { grantTitle(it) } ?: payload.title,
    ) {
        if (grant == null) {
            payload.source?.let { ConversationActionText(it) }
            payload.toolContext?.let { ConversationActionText(it) }
            ConversationActionText(payload.message)
        } else {
            ConversationActionText(stringResource(R.string.elicitation_grant_scope))
        }
        val actionsEnabled = state.editor == null && entry.canSend && !state.isCheckingStatus
        val questionLabels =
            ChatQuestionAnswerLabels(
                yes = stringResource(R.string.elicitation_yes),
                no = stringResource(R.string.elicitation_no),
                skipped = stringResource(R.string.elicitation_skipped),
            )
        if (grant != null && !entry.isReceipt && !showSavedDecision) {
            GrantDuration(request, model, state, actionsEnabled)
        } else if (
            !entry.isReceipt && !state.isCheckingStatus && !showSavedDecision && choice != null
        ) {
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
        val submitPending =
            !opensSheet && sending && state.pendingAction == ElicitationPendingAction.Submit
        val declinePending = sending && state.pendingAction == ElicitationPendingAction.Decline
        val cancelPending = sending && state.pendingAction == ElicitationPendingAction.Cancel
        val notifyPending = sending && state.pendingAction == ElicitationPendingAction.Notify
        val inlinePendingButtonShown =
            !entry.isReceipt &&
                if (showSavedDecision) notifyPending
                else submitPending || declinePending || cancelPending
        if (state.isCheckingStatus) {
            ConversationActionSkeleton(
                readScope = request.receiptKey,
                testTag = "elicitation-action-loading",
                topPadding = 8.dp,
            )
        } else {
            if (!inlinePendingButtonShown) {
                if (
                    entry == FollowupState.Idle &&
                        state.readStatus == ElicitationReadStatus.LoadFailed
                ) {
                    ConversationActionNote(ActionStatusNote(R.string.options_action_read_failed))
                } else {
                    ElicitationStatus(entry, savedDecision = showSavedDecision)
                }
            }
            if (!entry.isReceipt) {
                val submittingLabel = stringResource(UiR.string.okou_action_submitting)
                if (savedDecision != null) {
                    val sendingLabel = stringResource(UiR.string.composer_sending)
                    val notifyLabel =
                        stringResource(
                            if (savedDecision.callback.refused) R.string.elicitation_notify_refusal
                            else R.string.elicitation_notify_approval,
                        )
                    ConversationActionButtons {
                        OkouActionButton(
                            label = if (notifyPending) sendingLabel else notifyLabel,
                            onClick = { model.notifySavedDecision(request) },
                            modifier = Modifier.focusRequester(focus.requester),
                            enabled = actionsEnabled,
                            layoutLabels = listOf(notifyLabel, sendingLabel),
                            pending = notifyPending,
                        )
                    }
                } else {
                    val primaryLabel =
                        stringResource(
                            when {
                                grant != null -> R.string.elicitation_allow
                                opensSheet -> R.string.elicitation_answer
                                else -> R.string.elicitation_submit
                            },
                        )
                    val declineLabel =
                        stringResource(
                            if (form && grant == null) R.string.elicitation_decline_answer
                            else R.string.elicitation_decline,
                        )
                    val cancelLabel = stringResource(R.string.elicitation_cancel_request)
                    ConversationActionButtons {
                        OkouActionButton(
                            label = if (submitPending) submittingLabel else primaryLabel,
                            onClick = {
                                if (opensSheet) focus.open(ConversationCardOverlay.Form(request))
                                else model.submit(request, labels = questionLabels)
                            },
                            modifier = Modifier.focusRequester(focus.requester),
                            enabled =
                                actionsEnabled &&
                                    (grant != null || choice == null || answer.isNotEmpty()),
                            layoutLabels =
                                if (opensSheet) emptyList()
                                else listOf(primaryLabel, submittingLabel),
                            pending = submitPending,
                        )
                        OkouActionButton(
                            label = if (declinePending) submittingLabel else declineLabel,
                            onClick = { model.decline(request, labels = questionLabels) },
                            enabled = actionsEnabled,
                            treatment = OkouActionTreatment.Outline,
                            layoutLabels = listOf(declineLabel, submittingLabel),
                            pending = declinePending,
                        )
                        if (grant == null)
                            OkouActionButton(
                                label = if (cancelPending) submittingLabel else cancelLabel,
                                onClick = { model.cancelRequest(request) },
                                enabled = actionsEnabled,
                                treatment = OkouActionTreatment.Text,
                                layoutLabels = listOf(cancelLabel, submittingLabel),
                                pending = cancelPending,
                            )
                    }
                }
            }
        }
    }
}

@Composable
private fun grantTitle(grant: MemberToolGrant) =
    stringResource(R.string.elicitation_grant_title, grant.slug, grant.toolName)

@Composable
private fun GrantDuration(
    request: ElicitationActionRequest,
    model: ElicitationActionModel,
    state: ElicitationCardState,
    enabled: Boolean,
) {
    val chosen = state.inlineDraft["duration"]
    ConnectorPermissionDurationRow(
        PermissionDuration.entries.firstOrNull { JsonPrimitive(it.wireValue) == chosen }
            ?: PermissionDuration.Hour,
        enabled = enabled,
        inline = true,
    ) {
        model.selectInlineChoice(request, JsonPrimitive(it.wireValue))
    }
}

@Composable
private fun MemberConfirmationStatus(
    request: ElicitationActionRequest,
    model: ElicitationActionModel,
    state: ElicitationCardState,
    modifier: Modifier,
) {
    val grant = request.payload.grant
    ConversationActionCard(
        null,
        modifier,
        testTag = "elicitation-action-card",
        titleText = grant?.let { grantTitle(it) },
    ) {
        if (state.entry.isReceipt) {
            ElicitationStatus(state.entry)
        } else {
            if (grant != null) {
                ConversationActionText(stringResource(R.string.elicitation_grant_scope))
                GrantDuration(request, model, state, enabled = true)
            }
            if (state.memberConfirmation == MemberConfirmationState.LoadFailed) {
                ConversationActionNote(ActionStatusNote(R.string.elicitation_load_failed))
                ConversationActionButtons {
                    OkouActionButton(
                        label = stringResource(UiR.string.okou_retry),
                        onClick = { model.loadMemberConfirmation(request) },
                    )
                }
            } else {
                ConversationActionSkeleton(
                    readScope = request.receiptKey,
                    testTag = "elicitation-action-loading",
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
internal fun ElicitationStatus(
    entry: FollowupState,
    savedDecision: Boolean = false,
) {
    val status =
        when (entry) {
            FollowupState.Sent -> ActionStatusNote(R.string.elicitation_submitted)
            FollowupState.Rejected ->
                ActionStatusNote(UiR.string.chat_followup_rejected, error = true)
            FollowupState.Revoked ->
                ActionStatusNote(UiR.string.chat_followup_revoked, error = true)
            FollowupState.Sending ->
                ActionStatusNote(
                    if (savedDecision) UiR.string.composer_sending
                    else UiR.string.okou_action_submitting,
                )
            FollowupState.Failed ->
                ActionStatusNote(
                    if (savedDecision) UiR.string.chat_connector_followup_failed
                    else R.string.elicitation_write_failed,
                    error = true,
                )
            FollowupState.Idle -> null
        }
    status?.let { ConversationActionNote(it) }
}
