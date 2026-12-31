package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatActionCard
import ai.okou.android.designsystem.components.content.ChatCardActions
import ai.okou.android.designsystem.components.content.ChatCardHeader
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun ElicitationActionCard(
    request: ElicitationActionRequest,
    modifier: Modifier = Modifier,
) {
    val builtIn = LocalConversationBuiltInCards.current
    val model = builtIn?.elicitationActions
    if (builtIn == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val state = model.activeCard(request)
    val entry = state.entry
    if (state.isUnavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val questionLabels = chatAnswerLabels()
    val sending = entry == FollowupState.Sending
    val payload = request.payload
    val title = payload.title ?: stringResource(R.string.elicitation_answer)
    val showInput = !entry.isReceipt && !state.isCheckingStatus
    val actionsEnabled = state.editor == null && entry.canSend && !state.isCheckingStatus
    val note =
        if (entry == FollowupState.Idle && state.readStatus == ElicitationReadStatus.LoadFailed)
            ActionStatusNote(R.string.options_action_read_failed)
        else elicitationNote(entry)
    val formPayload = payload.takeIf {
        it.schema.fields.isNotEmpty() && it.schema.inlineChoice == null
    }
    val focus =
        rememberCardOverlayFocus(
            builtIn.overlays,
            request,
            busy = sending || state.editor != null,
            enabled = actionsEnabled,
        )
    if (formPayload != null) {
        ElicitationFormCard(
            request,
            formPayload,
            model,
            focus,
            state,
            title,
            note,
            actionsEnabled,
            modifier,
        )
        return
    }
    val actions: @Composable () -> Unit = {
        when {
            state.isCheckingStatus || entry.isReceipt -> Unit
            else ->
                InlineElicitationActions(
                    request,
                    payload,
                    model,
                    state,
                    questionLabels,
                    actionsEnabled,
                )
        }
    }
    ChatActionCard(
        modifier.conversationFrame().testTag("elicitation-action-card"),
        information = {
            Column {
                ChatCardHeader(title, UiR.drawable.okou_ic_description) {
                    payload.source?.let { Text(it) }
                    Text(payload.message)
                }
                val choice = payload.schema.inlineChoice
                if (showInput && choice != null) {
                    ElicitationActionField(
                        key = choice.key,
                        field = choice.value,
                        value = state.inlineDraft[choice.key],
                        text = null,
                        writeIn = state.inlineWriteIn,
                        required = true,
                        enabled = actionsEnabled,
                        issue = null,
                        change = { value -> model.selectInlineChoice(request, value) },
                        toggleOption = { _, _ -> },
                        modifier = Modifier.padding(top = OkouSpace.sm),
                    )
                }
                if (state.isCheckingStatus) {
                    ConversationActionSkeleton(
                        readScope = request.receiptKey,
                        testTag = "elicitation-action-loading",
                        topPadding = OkouSpace.sm,
                    )
                } else if (!sending || !pendingActionShown(state)) {
                    note?.let { ConversationActionNote(it) }
                }
            }
        },
        actions = actions,
    )
}

/** A form is one line in the transcript; its questions and every answer to it are in its sheet. */
@Composable
private fun ElicitationFormCard(
    request: ElicitationActionRequest,
    payload: McpElicitationPayload,
    model: ElicitationActionModel,
    focus: CardOverlayFocus,
    state: ElicitationCardState,
    title: String,
    note: ActionStatusNote?,
    actionsEnabled: Boolean,
    modifier: Modifier,
) {
    ConversationApprovalCard(
        title = title,
        icon = UiR.drawable.okou_ic_description,
        subtitle = payload.source,
        status =
            when {
                state.isCheckingStatus -> stringResource(CardsR.string.conversation_action_checking)
                note != null -> stringResource(note.labelRes)
                else -> payload.message
            },
        testTag = "elicitation-action-card",
        modifier = modifier.then(focus.focusTracker),
        focusRequester = focus.requester,
        enabled = !state.isCheckingStatus,
        onOpen =
            if (actionsEnabled) {
                { focus.open(ConversationFormOverlay(request, model)) }
            } else null,
    ) { close ->
        ConversationApprovalSheet(
            title = title,
            onDismiss = close,
            footer = { ConversationApprovalDone(close) },
        ) {
            note?.let { ConversationApprovalStatus(it) }
            ElicitationQuestion(payload)
        }
    }
}

/** Who asks, for what, and the question itself. */
@Composable
internal fun ElicitationQuestion(payload: McpElicitationPayload) {
    OkouApprovalSection {
        listOfNotNull(payload.source)
            .joinToString(" · ")
            .takeIf { it.isNotEmpty() }
            ?.let { OkouApprovalDetailRow(stringResource(CardsR.string.approval_service), it) }
        ConversationApprovalText(payload.message)
    }
}

/** Whether the button that was pressed shows the progress, so a note under it would repeat it. */
private fun pendingActionShown(state: ElicitationCardState): Boolean =
    state.pendingAction == ElicitationPendingAction.Submit ||
        state.pendingAction == ElicitationPendingAction.Decline ||
        state.pendingAction == ElicitationPendingAction.Cancel

@Composable
private fun InlineElicitationActions(
    request: ElicitationActionRequest,
    payload: McpElicitationPayload,
    model: ElicitationActionModel,
    state: ElicitationCardState,
    labels: ChatQuestionAnswerLabels,
    enabled: Boolean,
) {
    val sending = state.entry == FollowupState.Sending
    val submitPending = sending && state.pendingAction == ElicitationPendingAction.Submit
    val declinePending = sending && state.pendingAction == ElicitationPendingAction.Decline
    val cancelPending = sending && state.pendingAction == ElicitationPendingAction.Cancel
    val submittingLabel = stringResource(UiR.string.okou_action_submitting)
    val primaryLabel =
        stringResource(
            R.string.elicitation_submit,
        )
    val declineLabel =
        stringResource(
            when {
                payload.schema.fields.isNotEmpty() -> R.string.elicitation_decline_answer
                else -> R.string.elicitation_decline
            },
        )
    val cancelLabel = stringResource(CardsR.string.conversation_action_cancel_request)
    ChatCardActions(Modifier.fillMaxWidth()) {
        OkouActionButton(
            label = if (submitPending) submittingLabel else primaryLabel,
            onClick = { model.submit(request, labels = labels) },
            enabled =
                enabled &&
                    (payload.schema.inlineChoice == null ||
                        state.inlineDraft.isNotEmpty() ||
                        state.inlineWriteIn?.hasAnswer == true),
            layoutLabels = listOf(primaryLabel, submittingLabel),
            pending = submitPending,
        )
        OkouActionButton(
            label = if (declinePending) submittingLabel else declineLabel,
            onClick = { model.decline(request, labels = labels) },
            enabled = enabled,
            treatment = OkouActionTreatment.Outline,
            layoutLabels = listOf(declineLabel, submittingLabel),
            pending = declinePending,
        )
        OkouActionButton(
            label = if (cancelPending) submittingLabel else cancelLabel,
            onClick = { model.cancelRequest(request, labels) },
            enabled = enabled,
            treatment = OkouActionTreatment.Text,
            layoutLabels = listOf(cancelLabel, submittingLabel),
            pending = cancelPending,
        )
    }
}

@Composable
internal fun chatAnswerLabels() =
    ChatQuestionAnswerLabels(
        yes = stringResource(R.string.elicitation_yes),
        no = stringResource(R.string.elicitation_no),
        skipped = stringResource(R.string.elicitation_skipped),
    )

@Composable
fun ElicitationActionModel.activeCard(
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

internal fun elicitationNote(
    entry: FollowupState,
): ActionStatusNote? =
    when (entry) {
        FollowupState.Sent -> ActionStatusNote(R.string.elicitation_submitted)
        FollowupState.Sending ->
            ActionStatusNote(
                UiR.string.okou_action_submitting,
            )
        else ->
            followupStatusCopy(
                entry,
                R.string.elicitation_write_failed,
            )
    }
