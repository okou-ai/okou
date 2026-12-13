package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.api.generated.BrowserUserActionResponseState as ActionState
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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

internal val LocalBrowserUserActions = staticCompositionLocalOf<BrowserUserActionModel?> { null }

@Composable
internal fun BrowserUserActionCard(
    request: BrowserUserActionRequest,
    source: String,
    modifier: Modifier = Modifier,
) {
    val model = LocalBrowserUserActions.current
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
    val entry by
        remember(model, request) { model.observe(request) }.collectAsStateWithLifecycle(null)
    val current = entry?.withRecordedFollowup()
    val editor = current?.editor?.takeIf { it.source == source }
    val focus = remember(model, request) { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    var returnFocus by
        remember(model, request, LocalConversationOverlayEpoch.current) { mutableStateOf(false) }
    LaunchedWhenInteractive(editor != null, current?.operation, returnFocus) {
        if (editor == null && current?.operation == null && returnFocus) {
            if (
                inputMode.inputMode == InputMode.Keyboard &&
                    current != null &&
                    !current.terminalProblem &&
                    (current.showsCheck ||
                        current.pending && current.editor == null ||
                        current.canContinue)
            ) {
                try {
                    focus.requestFocus()
                } catch (_: IllegalStateException) {}
            }
            returnFocus = false
        }
    }
    if (current?.problem == BrowserActionProblem.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }

    val action = current?.action
    FailureFeedbackCard(
        R.string.browser_input_title,
        modifier,
        testTag = "browser-user-action-card",
        titleText = action?.title,
    ) {
        action?.reason?.let { ConversationActionText(it) }
        action?.siteOrigin?.let { ConversationActionText(it) }
        if (action == null && current?.problem == null) {
            ConversationActionSkeleton(request, "browser-input-skeleton")
        } else {
            BrowserActionStatus(current)
            if (editor == null)
                BrowserActionButtons(current, model, focus) {
                    returnFocus = inputMode.inputMode == InputMode.Keyboard
                    model.open(request, source)
                }
        }
    }
    if (current != null && editor != null) BrowserUserActionSheet(current, editor, model)
}

@Composable
private fun BrowserActionEntry.withRecordedFollowup(): BrowserActionEntry {
    if (terminalProblem || followupEventId == null) return this
    val recorded =
        followup.withRecordedFollowup(
            followupEventId,
            BrowserFollowup.Sent,
            BrowserFollowup.Rejected,
            BrowserFollowup.Revoked,
        )
    if (recorded == followup) return this
    return copy(
        followup = recorded,
        problem = problem?.takeUnless { it == BrowserActionProblem.ReadFailed },
    )
}

@Composable
private fun BrowserActionStatus(entry: BrowserActionEntry) {
    val status =
        when {
            entry.problem == BrowserActionProblem.Expired -> R.string.browser_input_expired
            entry.operation == BrowserActionOperation.Applying -> R.string.browser_input_applying
            entry.operation == BrowserActionOperation.Cancelling ->
                R.string.browser_input_cancelling
            entry.operation == BrowserActionOperation.FollowingUp &&
                (entry.followup == BrowserFollowup.Ready ||
                    entry.followup == BrowserFollowup.NeedsProof) -> R.string.composer_sending
            entry.problem == BrowserActionProblem.ReadFailed -> R.string.chat_remote_check_failed
            entry.problem == BrowserActionProblem.WriteFailed -> R.string.browser_input_write_failed
            entry.action?.state == ActionState.APPLYING -> R.string.browser_input_applying
            entry.pendingWrite != null -> R.string.browser_input_write_unconfirmed
            entry.followup == BrowserFollowup.NeedsProof ->
                R.string.browser_input_followup_unconfirmed
            entry.followup == BrowserFollowup.Refused ||
                entry.followup == BrowserFollowup.Rejected -> R.string.chat_followup_rejected
            entry.followup == BrowserFollowup.Revoked -> R.string.chat_followup_revoked
            entry.followup == BrowserFollowup.Sent -> R.string.chat_remote_followup_sent
            else ->
                when (entry.action?.state) {
                    ActionState.SUCCEEDED -> R.string.browser_input_succeeded
                    ActionState.CANCELLED -> R.string.chat_remote_cancelled
                    ActionState.STALE -> R.string.browser_input_stale
                    ActionState.UNCERTAIN -> R.string.browser_input_uncertain
                    else -> null
                }
        }
    if (status != null) {
        RecoveryNote(
            stringResource(status),
            error =
                status == R.string.browser_input_write_failed ||
                    status == R.string.chat_followup_rejected ||
                    status == R.string.chat_followup_revoked,
            announced = true,
        )
    }
}

@Composable
private fun BrowserActionButtons(
    entry: BrowserActionEntry,
    model: BrowserUserActionModel,
    focus: FocusRequester,
    open: () -> Unit,
) {
    if (entry.terminalProblem) return
    val request = entry.request
    when {
        entry.showsCheck ->
            ConversationActionButtons {
                Button(
                    { model.check(request) },
                    Modifier.focusRequester(focus),
                    enabled = entry.operation == null,
                ) {
                    Text(stringResource(R.string.banking_check))
                }
            }
        entry.pending && entry.editor == null ->
            ConversationActionButtons {
                Button(open, Modifier.focusRequester(focus), enabled = entry.canStart) {
                    Text(stringResource(R.string.browser_input_enter))
                }
                OutlinedButton({ model.cancel(request) }, enabled = entry.canStart) {
                    Text(stringResource(R.string.settings_cancel))
                }
            }
        entry.canContinue ->
            ConversationActionButtons {
                Button(
                    { model.continueRequest(request) },
                    Modifier.focusRequester(focus),
                    enabled = entry.operation == null,
                ) {
                    Text(stringResource(R.string.banking_continue))
                }
            }
    }
}
