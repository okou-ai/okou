package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.openWebLink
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
        ConversationUnavailableActionCard(modifier)
        return
    }
    val key =
        remember(block, messageKey) {
            BankingCardKey.forCard(block.request, messageKey, block.originalUrl)
        }
    val state by model.state.collectAsStateWithLifecycle()
    var reviewing by remember(model, key) { mutableStateOf(false) }
    val reviewFocus = remember(model, key) { FocusRequester() }
    val manageFocus = remember(model, key) { FocusRequester() }
    var reviewFocused by remember(model, key) { mutableStateOf(false) }
    var manageFocused by remember(model, key) { mutableStateOf(false) }
    var returnFocusTarget by remember(model, key) { mutableStateOf<FocusRequester?>(null) }
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(reviewing) {
        val target = returnFocusTarget
        if (!reviewing && target != null) {
            returnFocusTarget = null
            if (inputMode.inputMode != InputMode.Keyboard) return@LaunchedEffect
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
    LifecycleResumeEffect(model, key) {
        model.activate(key, block.request)
        onPauseOrDispose { model.deactivate(key) }
    }
    val launch = state.connectLaunch?.takeIf { it.cardId == key.clientEventId }
    val context = LocalContext.current
    val unavailable = LocalConversationBrowserUnavailable.current
    LaunchedEffect(model, launch?.sessionId) {
        launch?.let {
            val consumed = model.consumeConnectLaunch(it.sessionId)
            if (consumed != null && (consumed.url == null || !openWebLink(context, consumed.url)))
                unavailable?.invoke()
        }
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
            BankingStatusNote(state, key)
            val ready = !state.busy && state.unconfirmed == null
            val sent = state.continuations[key.clientEventId] == BankingContinuation.Sent
            val hasPrimary = state.unconfirmed != null || state.status != null
            val showManage =
                state.status?.connection != null &&
                    (state.matches(block.request) || state.unconfirmed != null)
            if (hasPrimary || showManage) {
                ConversationActionButtons {
                    when {
                        state.unconfirmed != null ->
                            Button(
                                onClick = model::refresh,
                                enabled = !state.reading && !state.busy,
                            ) {
                                Text(stringResource(R.string.banking_check))
                            }
                        state.status == null -> Unit
                        state.continuations[key.clientEventId] == BankingContinuation.Unconfirmed ->
                            Button(
                                onClick = model::refresh,
                                enabled = !state.reading && !state.busy,
                            ) {
                                Text(stringResource(R.string.banking_check))
                            }
                        state.matches(block.request) && !sent ->
                            Button(
                                onClick = { model.continueRequest(key, block.request) },
                                enabled = ready,
                            ) {
                                Text(
                                    stringResource(
                                        if (state.busy) R.string.composer_sending
                                        else R.string.banking_continue,
                                    ),
                                )
                            }
                        state.status?.connection == null ->
                            Button(
                                onClick = { model.startConnect(key) },
                                enabled = ready,
                            ) {
                                Text(stringResource(R.string.banking_connect))
                            }
                        !state.matches(block.request) ->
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
internal fun BankingStatusNote(state: BankingState, key: BankingCardKey) {
    val label =
        when {
            state.unconfirmed != null -> R.string.banking_unconfirmed
            state.continuations[key.clientEventId] == BankingContinuation.Sent ->
                R.string.chat_remote_followup_sent
            state.continuations[key.clientEventId] == BankingContinuation.Unconfirmed ->
                R.string.banking_followup_unconfirmed
            state.writeFailed -> R.string.banking_write_failed
            state.failed -> R.string.banking_read_failed
            state.status?.grant?.status ==
                ai.okou.android.api.generated.BankingWorkspaceStatusGrantStatus.EXPIRED ->
                R.string.connector_access_expired
            state.pendingConnection -> R.string.banking_pending
            state.status?.session?.status ==
                ai.okou.android.api.generated.BankingWorkspaceStatusSessionStatus.FAILED ->
                R.string.banking_connect_failed
            state.status?.connection?.repairInstitutions?.isNotEmpty() == true ->
                R.string.banking_repair_needed
            else -> null
        }
    if (label != null)
        RecoveryNote(
            stringResource(label),
            error =
                state.unconfirmed != null ||
                    state.failed ||
                    state.writeFailed ||
                    state.continuations[key.clientEventId] == BankingContinuation.Unconfirmed,
        )
    val grant = state.activeGrant
    if (grant != null) {
        RecoveryNote(stringResource(R.string.banking_active, grant.accountIds.size))
        grant.expiresAt?.let { expiry ->
            val instant = kotlin.time.Instant.parse(expiry)
            val formatted =
                android.text.format.DateUtils.formatDateTime(
                    LocalContext.current,
                    instant.toEpochMilliseconds(),
                    android.text.format.DateUtils.FORMAT_SHOW_DATE or
                        android.text.format.DateUtils.FORMAT_SHOW_TIME,
                )
            RecoveryNote(stringResource(R.string.banking_expires, formatted))
        }
    }
}
