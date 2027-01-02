package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.chat.BrowserUserActionState as ActionState
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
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
            loading -> CardsR.string.conversation_approval_loading
            entry.followup == FollowupState.Sending -> UiR.string.composer_sending
            note != null -> note.labelRes
            else -> CardsR.string.conversation_approval_waiting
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
        val focus = remember(request) { BrowserSheetFocus() }
        // Detaching a focused Check can make Android assign default focus to Close. Block
        // that re-entry only during detachment, leaving navigation open during the refresh.
        val detachingCheck =
            focus.checkFocused &&
                loaded.canContinue &&
                loaded.operation == BrowserActionOperation.Reading
        ConversationApprovalSheet(
            title = loaded.action?.title ?: stringResource(BrowserR.string.browser_input_title),
            onDismiss = close,
            modifier =
                Modifier.onFocusChanged { focus.sheetFocused = it.hasFocus }
                    .focusProperties {
                        if (detachingCheck) onEnter = { cancelFocusChange() }
                    }
                    .focusGroup(),
            footer = { BrowserActionButtons(loaded, model, focus, close) },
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
    DisposableEffect(this, request) {
        mount(request)
        onDispose { unmount(request) }
    }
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
                failedRes = CardsR.string.chat_connector_followup_failed,
            )
                ?: when (entry.action?.state) {
                    ActionState.SUCCEEDED ->
                        ActionStatusNote(
                            BrowserR.string.browser_input_succeeded,
                            tone = ConversationNoteTone.Success,
                        )
                    ActionState.CANCELLED ->
                        ActionStatusNote(CardsR.string.conversation_action_cancelled)
                    ActionState.STALE -> ActionStatusNote(BrowserR.string.browser_input_stale)
                    ActionState.UNCERTAIN ->
                        ActionStatusNote(BrowserR.string.browser_input_uncertain)
                    else ->
                        when {
                            entry.problem == BrowserActionProblem.ReadFailed ->
                                ActionStatusNote(CardsR.string.conversation_action_check_failed)
                            entry.action?.state == ActionState.APPLYING ->
                                ActionStatusNote(BrowserR.string.browser_input_applying)
                            else -> null
                        }
                }
    }

private class BrowserSheetFocus {
    var sheetFocused by mutableStateOf(false)
    var checkFocused by mutableStateOf(false)
}

@Composable
private fun BrowserActionButtons(
    entry: BrowserActionEntry,
    model: BrowserUserActionModel,
    sheet: BrowserSheetFocus,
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
            if (showCheck) CardsR.string.conversation_action_check_status
            else CardsR.string.conversation_action_continue,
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
    var checkRequested by remember(request) { mutableStateOf(false) }
    // Capture the handoff before Check detaches. A queued refresh can keep Continue disabled.
    val returnRequested = remember(showCheck) { sheet.checkFocused || checkRequested }
    val focusElsewhere = sheet.sheetFocused && !sheet.checkFocused
    if (checkRequested && entry.operation == null) SideEffect { checkRequested = false }
    LaunchedWhenInteractive(showCheck, enabled = enabled) {
        if (returnRequested && !focusElsewhere) focus.restoreFocusIfKeyboard(input)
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
                        sheet.checkFocused = showCheck && it.isFocused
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
