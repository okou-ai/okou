package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.chat.BrowserUserActionState as ActionState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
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

    val action = entry?.action
    val loading = action == null && entry?.problem == null
    val note = entry?.let(::browserActionNote)
    val status =
        when {
            loading -> UiR.string.conversation_approval_loading
            entry.followup == FollowupState.Sending -> UiR.string.composer_sending
            note != null -> note.labelRes
            else -> UiR.string.conversation_approval_waiting
        }
    // The values are entered in the form's own sheet, which also cancels the request. Every other
    // state has a detail sheet with what is left to do.
    ConversationApprovalCard(
        title = action?.title ?: stringResource(BrowserR.string.browser_input_title),
        icon = UiR.drawable.okou_ic_language,
        subtitle = action?.siteOrigin,
        status = stringResource(status),
        testTag = "browser-user-action-card",
        modifier = modifier,
        focusRequester = openFocusRequester,
        enabled = !loading,
        onOpen =
            if (entry?.canStart != true) null
            else {
                { if (onOpen != null) onOpen() else model.open(request) }
            },
    ) { close ->
        val loaded = entry ?: return@ConversationApprovalCard
        ConversationApprovalSheet(
            title = loaded.action?.title ?: stringResource(BrowserR.string.browser_input_title),
            onDismiss = close,
            footer = { BrowserActionButtons(loaded, model, close) },
        ) {
            note?.let { ConversationApprovalStatus(it) }
            loaded.action?.let { BrowserActionFacts(it) }
        }
    }
}

/** The website that asked and why, over the note on where the values go. */
@Composable
internal fun BrowserActionFacts(action: BrowserUserAction) {
    OkouApprovalSection(footer = stringResource(BrowserR.string.browser_input_private_note)) {
        OkouApprovalDetailRow(
            stringResource(BrowserR.string.browser_input_website),
            action.siteOrigin,
        )
        action.reason?.let { ConversationApprovalText(it) }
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

private fun browserActionNote(entry: BrowserActionEntry): ActionStatusNote? =
    when {
        entry.problem == BrowserActionProblem.Expired ->
            ActionStatusNote(BrowserR.string.browser_input_expired)
        entry.operation == BrowserActionOperation.Applying ->
            ActionStatusNote(BrowserR.string.browser_input_applying)
        entry.operation == BrowserActionOperation.Cancelling ->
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
                        ActionStatusNote(
                            BrowserR.string.browser_input_succeeded,
                            tone = ConversationNoteTone.Success,
                        )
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

@Composable
internal fun BrowserActionButtons(
    entry: BrowserActionEntry,
    model: BrowserUserActionModel,
    close: () -> Unit,
) {
    val request = entry.request
    val interactive = entry.editor == null
    val showContinue =
        !entry.terminalProblem &&
            !entry.showsCheck &&
            !entry.pending &&
            (entry.canContinue ||
                (entry.followup == FollowupState.Sending &&
                    (entry.action?.state == ActionState.SUCCEEDED ||
                        entry.action?.state == ActionState.CANCELLED)))
    val showCheck = entry.showsCheck && !entry.terminalProblem
    if (!showCheck && !showContinue) {
        ConversationApprovalDone(close)
        return
    }
    val idleLabel =
        stringResource(
            if (showCheck) UiR.string.conversation_action_check_status
            else UiR.string.conversation_action_continue,
        )
    val pendingLabel =
        stringResource(
            if (showCheck) UiR.string.chat_project_checking else UiR.string.composer_sending,
        )
    val pending =
        if (showCheck) entry.operation == BrowserActionOperation.Reading
        else entry.followup == FollowupState.Sending
    val enabled = interactive && entry.operation == null && (showCheck || entry.canContinue)
    val input = LocalInputModeManager.current
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var checkRequested by remember(request) { mutableStateOf(false) }
    // A tapped check can finish in keyboard mode. A passive refresh only follows existing focus.
    val keepFocus = remember(showCheck) { focused || checkRequested }
    if (checkRequested && entry.operation == null) SideEffect { checkRequested = false }
    LaunchedWhenInteractive(showCheck, enabled = enabled) {
        if (keepFocus) focus.restoreFocusIfKeyboard(input)
    }
    ConversationApprovalActions {
        // Keep focus while checking, but give Continue its own focus target.
        key(showCheck) {
            OkouActionButton(
                label = if (pending) pendingLabel else idleLabel,
                onClick = {
                    if (showCheck) {
                        checkRequested = true
                        model.check(request)
                    } else model.continueRequest(request)
                },
                modifier =
                    Modifier.focusRequester(focus).onFocusChanged {
                        // Touch clears button focus even if the user has not navigated away.
                        if (focused && !it.isFocused && input.inputMode == InputMode.Keyboard) {
                            checkRequested = false
                        }
                        focused = it.isFocused
                    },
                enabled = enabled,
                treatment =
                    if (showCheck) OkouActionTreatment.Outline else OkouActionTreatment.Primary,
                layoutLabels = listOf(idleLabel, pendingLabel),
                pending = pending,
            )
        }
    }
}
