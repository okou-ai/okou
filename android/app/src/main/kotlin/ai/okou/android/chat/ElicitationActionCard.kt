package ai.okou.android.chat

import ai.okou.android.R
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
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
    var answer by
        remember(request) {
            mutableStateOf(if (choice == null) emptyMap() else initialElicitationDraft(schema))
        }
    ConversationActionCard(
        R.string.elicitation_title,
        modifier,
        testTag = "elicitation-action-card",
        titleText = request.payload.title,
    ) {
        request.payload.source?.let { ConversationActionText(it) }
        ConversationActionText(request.payload.message)
        ElicitationStatus(entry)
        if (state.editor == null && !entry.isReceipt) {
            if (choice != null) {
                ElicitationActionField(
                    key = choice.key,
                    field = choice.value,
                    value = answer[choice.key],
                    text = null,
                    required = true,
                    enabled = entry.canSend,
                    issue = null,
                    change = { value ->
                        answer = if (value == null) emptyMap() else mapOf(choice.key to value)
                    },
                    toggleOption = { _, _ -> },
                )
            }
            ConversationActionButtons {
                Button(
                    onClick = {
                        if (opensSheet) focus.open(ConversationCardOverlay.Form(request))
                        else model.submit(request, answer)
                    },
                    modifier = Modifier.focusRequester(focus.requester),
                    enabled = entry.canSend && (choice == null || answer.isNotEmpty()),
                ) {
                    Text(
                        stringResource(
                            if (opensSheet) R.string.elicitation_answer
                            else R.string.elicitation_submit,
                        ),
                    )
                }
                OutlinedButton({ model.decline(request) }, enabled = entry.canSend) {
                    Text(
                        stringResource(
                            if (form) R.string.elicitation_decline_answer
                            else R.string.elicitation_decline,
                        ),
                    )
                }
                TextButton({ model.cancelRequest(request) }, enabled = entry.canSend) {
                    Text(stringResource(R.string.elicitation_cancel_request))
                }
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
                ActionStatusNote(R.string.chat_followup_rejected, error = true)
            FollowupState.Revoked -> ActionStatusNote(R.string.chat_followup_revoked, error = true)
            FollowupState.Sending -> ActionStatusNote(R.string.elicitation_submitting)
            FollowupState.Failed ->
                ActionStatusNote(R.string.elicitation_write_failed, error = true)
            FollowupState.Idle -> null
        }
    status?.let { ConversationActionNote(it) }
}
