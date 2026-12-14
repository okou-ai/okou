package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalElicitationActions = staticCompositionLocalOf<ElicitationActionModel?> { null }

@Composable
internal fun ElicitationActionCard(
    request: ElicitationActionRequest,
    source: String,
    modifier: Modifier = Modifier,
) {
    val model = LocalElicitationActions.current
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val activity = LocalActivity.current
    DisposableEffect(model, request, source, activity) {
        model.mount(request)
        onDispose {
            model.unmount(request, source, recreating = activity?.isChangingConfigurations == true)
        }
    }
    LifecycleResumeEffect(model, request) {
        model.resume(request)
        onPauseOrDispose { model.pause(request) }
    }
    val state by
        remember(model, request) { model.observe(request) }
            .collectAsStateWithLifecycle(ElicitationCardState(ElicitationEntry(), null))
    val entry = state.entry
    val editor = state.editor?.takeIf { it.source == source }
    val focus = remember(model, request, source) { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    var returnFocus by
        remember(model, request, source, LocalConversationOverlayEpoch.current) {
            mutableStateOf(false)
        }
    val canRestore =
        state.editor == null &&
            (entry.canRespond ||
                entry.receipt == ElicitationReceipt.Unconfirmed && entry.operation == null)
    val terminal =
        entry.receipt == ElicitationReceipt.Answered ||
            entry.receipt == ElicitationReceipt.Unavailable
    LaunchedWhenInteractive(editor != null, canRestore, terminal, returnFocus) {
        if (editor == null && returnFocus) {
            if (canRestore) {
                if (inputMode.inputMode == InputMode.Keyboard) {
                    try {
                        focus.requestFocus()
                    } catch (_: IllegalStateException) {}
                }
                returnFocus = false
            } else if (terminal) {
                returnFocus = false
            }
        }
    }
    if (entry.receipt == ElicitationReceipt.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }

    val schema = request.payload.schema
    val form = schema.fields.isNotEmpty()
    val choice = schema.inlineChoice
    val opensSheet = form && choice == null
    var answer by
        remember(request, source) {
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
        if (entry.receipt == ElicitationReceipt.Loading && entry.problem == null) {
            ConversationActionSkeleton(request.receiptKey, "elicitation-action-skeleton")
        } else {
            ElicitationStatus(entry)
        }
        if (state.editor == null) {
            when (entry.receipt) {
                ElicitationReceipt.Pending -> {
                    if (choice != null) {
                        ElicitationActionField(
                            key = choice.key,
                            field = choice.value,
                            value = answer[choice.key],
                            text = null,
                            required = true,
                            enabled = entry.canRespond,
                            issue = null,
                            change = { value ->
                                answer =
                                    if (value == null) emptyMap() else mapOf(choice.key to value)
                            },
                            toggleOption = { _, _ -> },
                        )
                    }
                    ConversationActionButtons {
                        Button(
                            onClick = {
                                if (!opensSheet) model.submit(request, source, answer)
                                else if (model.open(request, source)) {
                                    returnFocus = inputMode.inputMode == InputMode.Keyboard
                                }
                            },
                            modifier = Modifier.focusRequester(focus),
                            enabled = entry.canRespond && (choice == null || answer.isNotEmpty()),
                        ) {
                            Text(
                                stringResource(
                                    if (opensSheet) R.string.elicitation_answer
                                    else R.string.elicitation_submit,
                                ),
                            )
                        }
                        OutlinedButton({ model.decline(request) }, enabled = entry.canRespond) {
                            Text(
                                stringResource(
                                    if (form) R.string.elicitation_decline_answer
                                    else R.string.elicitation_decline,
                                ),
                            )
                        }
                        TextButton({ model.cancelRequest(request) }, enabled = entry.canRespond) {
                            Text(stringResource(R.string.elicitation_cancel_request))
                        }
                    }
                }
                ElicitationReceipt.Unconfirmed ->
                    ConversationActionButtons {
                        Button(
                            { model.check(request) },
                            Modifier.focusRequester(focus),
                            enabled = entry.operation == null,
                        ) {
                            Text(stringResource(R.string.conversation_action_check_status))
                        }
                    }
                else -> Unit
            }
        }
    }
    if (editor != null) ElicitationActionSheet(entry, editor, model)
}

@Composable
internal fun ElicitationStatus(entry: ElicitationEntry) {
    val status =
        when {
            entry.receipt == ElicitationReceipt.Answered ->
                ActionStatusNote(R.string.elicitation_submitted)
            entry.operation == ElicitationOperation.Responding &&
                entry.receipt != ElicitationReceipt.Unconfirmed ->
                ActionStatusNote(R.string.elicitation_submitting)
            entry.receipt == ElicitationReceipt.Unconfirmed ->
                ActionStatusNote(R.string.elicitation_unconfirmed)
            entry.problem == ElicitationProblem.ReadFailed ->
                ActionStatusNote(R.string.conversation_action_check_failed)
            entry.problem == ElicitationProblem.WriteFailed ->
                ActionStatusNote(R.string.elicitation_write_failed, error = true)
            else -> null
        }
    status?.let { ConversationActionNote(it) }
}
