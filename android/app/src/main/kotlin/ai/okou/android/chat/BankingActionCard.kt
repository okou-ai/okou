package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.api.generated.BankingWorkspaceStatusSessionStatus
import ai.okou.android.openWebLink
import android.text.format.DateUtils
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalBankingActions = staticCompositionLocalOf<BankingActionModel?> { null }

@Composable
internal fun BankingActionCard(
    block: ConversationActionBlock.Banking,
    messageKey: String,
    modifier: Modifier = Modifier,
) {
    val model = LocalBankingActions.current
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val key =
        remember(block, messageKey) {
            BankingCardKey.forCard(block.request, messageKey, block.originalUrl)
        }
    val state by model.state.collectAsStateWithLifecycle()
    val overlayEpoch = LocalConversationOverlayEpoch.current
    var reviewing by remember(model, key, overlayEpoch) { mutableStateOf(false) }
    val reviewFocus = remember(model, key) { FocusRequester() }
    val manageFocus = remember(model, key) { FocusRequester() }
    var reviewFocused by remember(model, key) { mutableStateOf(false) }
    var manageFocused by remember(model, key) { mutableStateOf(false) }
    var returnFocusTarget by
        remember(model, key, overlayEpoch) { mutableStateOf<FocusRequester?>(null) }
    val inputMode = LocalInputModeManager.current
    LaunchedWhenInteractive(reviewing, returnFocusTarget) {
        val target = returnFocusTarget
        if (!reviewing && target != null) {
            returnFocusTarget = null
            if (inputMode.inputMode != InputMode.Keyboard) return@LaunchedWhenInteractive
            val fallback = if (target === reviewFocus) manageFocus else reviewFocus
            try {
                target.requestFocus()
            } catch (_: IllegalStateException) {
                try {
                    fallback.requestFocus()
                } catch (_: IllegalStateException) {}
            }
        }
    }
    // A paused split-screen window can still display the card and its sheet.
    LifecycleStartEffect(model) {
        model.startObservingExpiry()
        onStopOrDispose { model.stopObservingExpiry() }
    }
    LifecycleResumeEffect(model, key) {
        model.activate(key, block.request)
        onPauseOrDispose { model.deactivate(key) }
    }
    val launch = state.connectLaunch?.takeIf { it.cardId == key.clientEventId }
    val context = LocalContext.current
    val unavailable = LocalConversationBrowserUnavailable.current
    LaunchedWhenInteractive(model, launch?.sessionId) {
        launch?.let {
            val consumed = model.consumeConnectLaunch(it.sessionId)
            if (consumed != null && (consumed.url == null || !openWebLink(context, consumed.url)))
                unavailable?.invoke()
        }
    }
    LaunchedEffect(state.disabled) {
        if (state.disabled) reviewing = false
    }
    if (state.disabled) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    FailureFeedbackCard(R.string.banking_title, modifier, testTag = "banking-action-card") {
        ConversationActionText(block.request.reason)
        ConversationActionText(stringResource(R.string.banking_scope))
        if (state.status == null && state.reading)
            ConversationActionSkeleton(key, "banking-skeleton")
        else {
            BankingStatusNote(state, key, block.request)
            val ready = !state.busy && state.unconfirmed == null
            val continuation = state.followup(key)
            val needsCheck =
                state.unconfirmed != null || continuation == BankingContinuation.Unconfirmed
            val settled = continuation?.settled == true
            val hasPrimary = needsCheck || state.status != null
            val matchesRequest = state.matches(block.request)
            val showManage =
                state.hasManageableAccounts && (matchesRequest || state.unconfirmed != null)
            if (hasPrimary || showManage) {
                ConversationActionButtons {
                    when {
                        needsCheck ->
                            Button(
                                onClick = model::refresh,
                                enabled = !state.reading && !state.busy,
                            ) {
                                Text(stringResource(R.string.banking_check))
                            }
                        state.status == null -> Unit
                        matchesRequest && !settled ->
                            Button(
                                onClick = { model.continueRequest(key, block.request) },
                                enabled = ready,
                            ) {
                                Text(
                                    stringResource(
                                        if (continuation == BankingContinuation.Sending)
                                            R.string.composer_sending
                                        else R.string.banking_continue,
                                    ),
                                )
                            }
                        !state.hasManageableAccounts ->
                            Button(
                                onClick = { model.startConnect(key) },
                                enabled = ready,
                            ) {
                                Text(stringResource(R.string.banking_connect))
                            }
                        !matchesRequest ->
                            Button(
                                onClick = {
                                    returnFocusTarget =
                                        if (
                                            reviewFocused &&
                                                inputMode.inputMode == InputMode.Keyboard
                                        )
                                            reviewFocus
                                        else null
                                    reviewing = true
                                },
                                modifier =
                                    Modifier.focusRequester(reviewFocus).onFocusChanged {
                                        reviewFocused = it.isFocused
                                    },
                                enabled = ready,
                            ) {
                                Text(stringResource(R.string.banking_review))
                            }
                    }
                    if (showManage) {
                        OutlinedButton(
                            onClick = {
                                returnFocusTarget =
                                    if (manageFocused && inputMode.inputMode == InputMode.Keyboard)
                                        manageFocus
                                    else null
                                reviewing = true
                            },
                            modifier =
                                Modifier.focusRequester(manageFocus).onFocusChanged {
                                    manageFocused = it.isFocused
                                },
                            enabled = !state.busy,
                        ) {
                            Text(stringResource(R.string.banking_manage))
                        }
                    }
                }
            }
        }
    }
    if (reviewing) BankingAccessSheet(model, key, block.request, state) { reviewing = false }
}

@Composable
internal fun BankingState.followup(key: BankingCardKey): BankingContinuation? =
    continuations[key.clientEventId].withRecordedFollowup(
        key.clientEventId,
        BankingContinuation.Sent,
        BankingContinuation.Rejected,
        BankingContinuation.Revoked,
    )

@Composable
internal fun BankingStatusNote(
    state: BankingState,
    key: BankingCardKey,
    request: BankingAccessRequest,
    includeGrantSummary: Boolean = true,
) {
    val continuation = state.followup(key)
    val note =
        when {
            state.unconfirmed != null -> R.string.banking_unconfirmed to false
            continuation == BankingContinuation.Unconfirmed ->
                R.string.banking_followup_unconfirmed to false
            state.writeFailed -> R.string.banking_write_failed to true
            continuation == BankingContinuation.Rejected ||
                continuation == BankingContinuation.Refused ->
                R.string.chat_followup_rejected to true
            continuation == BankingContinuation.Revoked -> R.string.chat_followup_revoked to true
            continuation == BankingContinuation.Sent -> R.string.chat_remote_followup_sent to false
            state.failed -> R.string.banking_read_failed to false
            state.pendingConnection -> R.string.banking_pending to false
            state.status?.session?.status == BankingWorkspaceStatusSessionStatus.FAILED ->
                R.string.banking_connect_failed to true
            state.grantExpired -> R.string.connector_access_expired to false
            state.status?.connection?.repairInstitutions?.isNotEmpty() == true ->
                R.string.banking_repair_needed to true
            else -> null
        }
    if (note != null) {
        RecoveryNote(
            stringResource(note.first),
            error = note.second,
            announced = true,
        )
    }
    if (includeGrantSummary) BankingGrantSummary(state, request)
}

@Composable
internal fun BankingGrantSummary(state: BankingState, request: BankingAccessRequest) {
    if (!state.matches(request)) return
    RecoveryNote(stringResource(R.string.banking_active, state.activeGrantAccountIds.size))
    state.activeDeadline?.let { instant ->
        val formatted =
            DateUtils.formatDateTime(
                LocalContext.current,
                instant.toEpochMilliseconds(),
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
            )
        RecoveryNote(stringResource(R.string.banking_expires, formatted))
    }
}
