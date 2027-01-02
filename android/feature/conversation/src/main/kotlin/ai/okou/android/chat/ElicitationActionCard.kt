package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatActionCard
import ai.okou.android.designsystem.components.content.ChatCardActions
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.ChatCardHeader
import ai.okou.android.designsystem.components.content.ChatCardSurface
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import ai.okou.android.rememberPreparationSkeleton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
    val state = model?.activeCard(request)
    val entry = state?.entry ?: FollowupState.Idle
    val replacement =
        when {
            state == null -> preparingAction
            state.isUnavailable -> unavailableAction
            else -> null
        }
    val sending = entry == FollowupState.Sending
    val payload = request.payload
    val title = payload.title ?: stringResource(R.string.elicitation_answer)
    val checking = state?.isCheckingStatus == true
    val actionsEnabled = replacement == null && state?.editor == null && entry.canSend && !checking
    val note =
        if (entry == FollowupState.Idle && state?.readStatus == ElicitationReadStatus.LoadFailed)
            ActionStatusNote(R.string.options_action_read_failed)
        else elicitationNote(entry)
    val formPayload = payload.takeIf {
        it.schema.fields.isNotEmpty() && it.schema.inlineChoice == null
    }
    if (formPayload != null) {
        if (builtIn == null || model == null || state == null) {
            ConversationActionWithoutModel(modifier)
            return
        }
        if (state.isUnavailable) {
            ConversationUnavailableActionCard(modifier)
            return
        }
        val focus =
            rememberCardOverlayFocus(
                builtIn.overlays,
                request,
                busy = sending || state.editor != null,
                enabled = actionsEnabled,
            )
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
    val question: @Composable () -> Unit = {
        ChatCardHeader(title, UiR.drawable.okou_ic_description) {
            payload.source?.let { Text(it) }
            Text(payload.message)
        }
    }
    val receipt: (@Composable () -> Unit)? =
        if (entry.isReceipt && note != null) {
            {
                // Submitted drafts are discarded. Only the recorded outcome belongs here.
                ChatCardSurface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(ChatCardDefaults.contentPadding),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        question()
                        ConversationActionNote(note)
                    }
                }
            }
        } else null
    val feedback: (@Composable () -> Unit)? =
        if (checking) {
            { ConversationActionSkeleton(request.receiptKey, "elicitation-action-loading") }
        } else null
    val frame = if (replacement == null) modifier.testTag("elicitation-action-card") else modifier
    ConversationCardSlot(replacement ?: receipt, frame.conversationFrame()) {
        ChatActionCard(
            information = {
                Column {
                    question()
                    val choice = payload.schema.inlineChoice
                    if (choice != null) {
                        val checkingChoices: (@Composable () -> Unit)? =
                            if (checking) {
                                {
                                    CheckingChoices(
                                        request.receiptKey,
                                        choice.value.kind.choiceOptions.orEmpty().size,
                                    )
                                }
                            } else null
                        ConversationCardSlot(checkingChoices) {
                            ElicitationActionField(
                                key = choice.key,
                                field = choice.value,
                                value = state?.inlineDraft?.get(choice.key),
                                text = null,
                                writeIn = state?.inlineWriteIn,
                                reserveWriteIn = payload.isChatQuestion,
                                required = true,
                                enabled = actionsEnabled,
                                issue = null,
                                change = { value -> model?.selectInlineChoice(request, value) },
                                toggleOption = { _, _ -> },
                                modifier = Modifier.padding(top = OkouSpace.sm),
                            )
                        }
                    }
                    CardFeedback(
                        note?.takeUnless {
                            entry.isReceipt ||
                                (sending && state != null && pendingActionShown(state))
                        },
                    )
                }
            },
            actions = {
                ConversationCardSlot(feedback) {
                    InlineElicitationActions(
                        request,
                        payload,
                        model,
                        state,
                        chatAnswerLabels(),
                        actionsEnabled,
                    )
                }
            },
        )
    }
}

@Composable
private fun CheckingChoices(scope: Any, count: Int) {
    if (!rememberPreparationSkeleton(true, scope)) return
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceEvenly) {
        repeat(count) {
            OkouSkeletonLine(OkouControl.minimumTarget, barModifier = Modifier.fillMaxWidth(.6f))
        }
    }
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
    model: ElicitationActionModel?,
    state: ElicitationCardState?,
    labels: ChatQuestionAnswerLabels,
    enabled: Boolean,
) {
    val pending = state?.pendingAction
    val submitPending = pending == ElicitationPendingAction.Submit
    val declinePending = pending == ElicitationPendingAction.Decline
    val cancelPending = pending == ElicitationPendingAction.Cancel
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
            onClick = { model?.submit(request, labels = labels) },
            enabled =
                enabled &&
                    (payload.schema.inlineChoice == null ||
                        state?.inlineDraft?.isNotEmpty() == true ||
                        state?.inlineWriteIn?.hasAnswer == true),
            layoutLabels = listOf(primaryLabel, submittingLabel),
            pending = submitPending,
        )
        OkouActionButton(
            label = if (declinePending) submittingLabel else declineLabel,
            onClick = { model?.decline(request, labels = labels) },
            enabled = enabled,
            treatment = OkouActionTreatment.Outline,
            layoutLabels = listOf(declineLabel, submittingLabel),
            pending = declinePending,
        )
        OkouActionButton(
            label = if (cancelPending) submittingLabel else cancelLabel,
            onClick = { model?.cancelRequest(request, labels) },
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
    DisposableEffect(this, request) {
        mount(request)
        onDispose { unmount(request) }
    }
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
