package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.chat.BrowserUserActionState as ActionState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.browser.R as BrowserR
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun BrowserUserActionCard(
    request: BrowserUserActionRequest,
    model: BrowserUserActionModel?,
    modifier: Modifier = Modifier,
    openFocusRequester: FocusRequester? = null,
    onOpen: (() -> Unit)? = null,
) {
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    BrowserUserActionCard(
        request = request,
        entry = model.activeEntry(request),
        model = model,
        modifier = modifier,
        openFocusRequester = openFocusRequester,
        onOpen = onOpen,
    )
}

@Composable
fun BrowserUserActionCard(
    request: BrowserUserActionRequest,
    entry: BrowserActionEntry?,
    model: BrowserUserActionModel,
    modifier: Modifier = Modifier,
    openFocusRequester: FocusRequester? = null,
    onOpen: (() -> Unit)? = null,
) {
    if (entry?.problem == BrowserActionProblem.Unavailable) {
        ConversationUnavailableActionCard(modifier)
        return
    }

    val focus = openFocusRequester ?: remember(model, request) { FocusRequester() }
    val action = entry?.action
    ConversationActionCard(
        BrowserR.string.browser_input_title,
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
            BrowserActionButtons(loaded, model, focus) {
                if (onOpen != null) onOpen() else model.open(request)
            }
        }
    }
}

@Composable
fun BrowserUserActionModel.activeEntry(request: BrowserUserActionRequest): BrowserActionEntry? {
    LifecycleResumeEffect(this, request) {
        activate(request)
        onPauseOrDispose { deactivate(request) }
    }
    val entry by
        remember(this, request) { observe(request) }
            .collectAsStateWithLifecycle(remember(this, request) { currentEntry(request) })
    return entry
}

@Composable
private fun BrowserActionStatus(entry: BrowserActionEntry) {
    val status =
        when {
            entry.problem == BrowserActionProblem.Expired ->
                ActionStatusNote(BrowserR.string.browser_input_expired)
            entry.operation == BrowserActionOperation.Applying ->
                ActionStatusNote(BrowserR.string.browser_input_applying)
            entry.operation == BrowserActionOperation.Cancelling &&
                !(entry.pending && !entry.terminalProblem && !entry.showsCheck) ->
                ActionStatusNote(BrowserR.string.browser_input_cancelling)
            entry.problem == BrowserActionProblem.WriteFailed ->
                ActionStatusNote(BrowserR.string.browser_input_write_failed, error = true)
            else ->
                followupStatusCopy(
                    entry.followup,
                    failedRes = UiR.string.chat_connector_followup_failed,
                )
                    ?: when (entry.action?.state) {
                        ActionState.SUCCEEDED ->
                            ActionStatusNote(BrowserR.string.browser_input_succeeded)
                        ActionState.CANCELLED ->
                            ActionStatusNote(UiR.string.conversation_action_cancelled)
                        ActionState.STALE -> ActionStatusNote(BrowserR.string.browser_input_stale)
                        ActionState.UNCERTAIN ->
                            ActionStatusNote(BrowserR.string.browser_input_uncertain)
                        else ->
                            when {
                                entry.problem == BrowserActionProblem.ReadFailed ->
                                    ActionStatusNote(UiR.string.conversation_action_check_failed)
                                entry.action?.state == ActionState.APPLYING ->
                                    ActionStatusNote(BrowserR.string.browser_input_applying)
                                else -> null
                            }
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
    val interactive = entry.editor == null
    val canStart = interactive && entry.canStart
    val showContinue =
        !entry.showsCheck &&
            !entry.pending &&
            (entry.canContinue ||
                (entry.followup == FollowupState.Sending &&
                    (entry.action?.state == ActionState.SUCCEEDED ||
                        entry.action?.state == ActionState.CANCELLED)))
    var inlineActionFocused by remember { mutableStateOf(false) }
    // Check status, Cancel (OutlinedButton), and Continue/Sending use separate focus nodes.
    val keepActionFocus = remember(showContinue) { showContinue && inlineActionFocused }
    LaunchedWhenInteractive(showContinue) { if (keepActionFocus) focus.requestFocus() }
    when {
        entry.showsCheck -> {
            val checkLabel = stringResource(UiR.string.conversation_action_check_status)
            val checkingLabel = stringResource(UiR.string.chat_project_checking)
            val checking = entry.operation == BrowserActionOperation.Reading
            ConversationActionButtons {
                OkouActionButton(
                    label = if (checking) checkingLabel else checkLabel,
                    onClick = { model.check(request) },
                    modifier =
                        Modifier.focusRequester(focus).onFocusChanged {
                            inlineActionFocused = it.isFocused
                        },
                    enabled = interactive && entry.operation == null,
                    layoutLabels = listOf(checkLabel, checkingLabel),
                    retainDisabledFocus = checking,
                )
            }
        }
        entry.pending -> {
            val cancelLabel = stringResource(UiR.string.settings_cancel)
            val cancellingLabel = stringResource(BrowserR.string.browser_input_cancelling)
            val cancelling = entry.operation == BrowserActionOperation.Cancelling
            ConversationActionButtons {
                OkouActionButton(
                    label = stringResource(BrowserR.string.browser_input_enter),
                    onClick = open,
                    modifier = Modifier.focusRequester(focus),
                    enabled = canStart,
                )
                OkouActionButton(
                    label = if (cancelling) cancellingLabel else cancelLabel,
                    onClick = { model.cancel(request) },
                    modifier = Modifier.onFocusChanged { inlineActionFocused = it.isFocused },
                    enabled = canStart,
                    treatment = OkouActionTreatment.Outline,
                    layoutLabels = listOf(cancelLabel, cancellingLabel),
                    retainDisabledFocus = cancelling,
                )
            }
        }
        showContinue -> {
            val continueLabel = stringResource(UiR.string.conversation_action_continue)
            val sendingLabel = stringResource(UiR.string.composer_sending)
            val sending = entry.followup == FollowupState.Sending
            ConversationActionButtons {
                OkouActionButton(
                    label = if (sending) sendingLabel else continueLabel,
                    onClick = { model.continueRequest(request) },
                    modifier = Modifier.focusRequester(focus),
                    enabled = interactive && entry.canContinue && entry.operation == null,
                    layoutLabels = listOf(continueLabel, sendingLabel),
                    retainDisabledFocus = sending,
                )
            }
        }
    }
}
