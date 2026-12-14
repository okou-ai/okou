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
    val current by
        remember(model, request) { model.observe(request) }
            .collectAsStateWithLifecycle(remember(model, request) { model.currentEntry(request) })
    val entry = current
    val editor = entry?.editor?.takeIf { it.source == source }
    val focus = remember(model, request) { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    var returnFocus by
        remember(model, request, LocalConversationOverlayEpoch.current) { mutableStateOf(false) }
    LaunchedWhenInteractive(editor != null, entry?.operation, returnFocus) {
        if (editor == null && entry?.operation == null && returnFocus) {
            if (
                inputMode.inputMode == InputMode.Keyboard &&
                    entry != null &&
                    !entry.terminalProblem &&
                    (entry.showsCheck || entry.pending && entry.editor == null || entry.canContinue)
            ) {
                try {
                    focus.requestFocus()
                } catch (_: IllegalStateException) {}
            }
            returnFocus = false
        }
    }
    if (entry?.problem == BrowserActionProblem.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }

    val action = entry?.action
    FailureFeedbackCard(
        R.string.browser_input_title,
        modifier,
        testTag = "browser-user-action-card",
        titleText = action?.title,
    ) {
        action?.reason?.let { ConversationActionText(it) }
        action?.siteOrigin?.let { ConversationActionText(it) }
        if (action == null && entry?.problem == null) {
            ConversationActionSkeleton(request, "browser-input-skeleton")
        } else {
            val loaded = checkNotNull(entry)
            BrowserActionStatus(loaded)
            if (editor == null)
                BrowserActionButtons(loaded, model, focus) {
                    returnFocus = inputMode.inputMode == InputMode.Keyboard
                    model.open(request, source)
                }
        }
    }
    if (entry != null && editor != null) BrowserUserActionSheet(entry, editor, model)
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
                (entry.followup == FollowupState.Ready ||
                    entry.followup == FollowupState.Unconfirmed) -> R.string.composer_sending
            entry.problem == BrowserActionProblem.ReadFailed -> R.string.chat_remote_check_failed
            entry.problem == BrowserActionProblem.WriteFailed -> R.string.browser_input_write_failed
            entry.action?.state == ActionState.APPLYING -> R.string.browser_input_applying
            entry.pendingWrite != null -> R.string.browser_input_write_unconfirmed
            entry.followup == FollowupState.Unconfirmed ->
                R.string.browser_input_followup_unconfirmed
            entry.followup == FollowupState.Refused || entry.followup == FollowupState.Rejected ->
                R.string.chat_followup_rejected
            entry.followup == FollowupState.Revoked -> R.string.chat_followup_revoked
            entry.followup == FollowupState.Sent -> R.string.chat_remote_followup_sent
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
