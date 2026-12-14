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
    ConversationActionCard(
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
            entry.problem == BrowserActionProblem.Expired ->
                ActionStatusNote(R.string.browser_input_expired)
            entry.operation == BrowserActionOperation.Applying ->
                ActionStatusNote(R.string.browser_input_applying)
            entry.operation == BrowserActionOperation.Cancelling ->
                ActionStatusNote(R.string.browser_input_cancelling)
            entry.operation == BrowserActionOperation.FollowingUp &&
                (entry.followup == FollowupState.Ready ||
                    entry.followup == FollowupState.Unconfirmed) ->
                ActionStatusNote(R.string.composer_sending)
            entry.problem == BrowserActionProblem.ReadFailed ->
                ActionStatusNote(R.string.conversation_action_check_failed)
            entry.problem == BrowserActionProblem.WriteFailed ->
                ActionStatusNote(R.string.browser_input_write_failed, error = true)
            entry.action?.state == ActionState.APPLYING ->
                ActionStatusNote(R.string.browser_input_applying)
            entry.pendingWrite != null ->
                ActionStatusNote(R.string.browser_input_write_unconfirmed)
            else ->
                followupStatusCopy(
                    entry.followup,
                    unconfirmedRes = R.string.browser_input_followup_unconfirmed,
                )
                    ?: when (entry.action?.state) {
                        ActionState.SUCCEEDED -> ActionStatusNote(R.string.browser_input_succeeded)
                        ActionState.CANCELLED ->
                            ActionStatusNote(R.string.conversation_action_cancelled)
                        ActionState.STALE -> ActionStatusNote(R.string.browser_input_stale)
                        ActionState.UNCERTAIN -> ActionStatusNote(R.string.browser_input_uncertain)
                        else -> null
                    }
        }
    status?.let { ConversationActionNote(it) }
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
                    Text(stringResource(R.string.conversation_action_check_status))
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
                    Text(stringResource(R.string.conversation_action_continue))
                }
            }
    }
}
