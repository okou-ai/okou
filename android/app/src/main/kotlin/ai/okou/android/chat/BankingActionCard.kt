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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun BankingActionCard(
    block: ConversationActionBlock.Banking,
    messageKey: String,
    modifier: Modifier = Modifier,
) {
    val cards = LocalConversationActionCards.current
    val model = cards?.bankingActions
    if (cards == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val key =
        remember(block, messageKey) {
            BankingCardKey.forCard(block.request, messageKey, block.originalUrl)
        }
    val card = model.activeCard(key, block.request)
    val state = card.workspace
    val followup = card.followup
    val needsCheck = followup == FollowupState.Unconfirmed
    val matchesRequest = state.matches(block.request)
    val focus =
        rememberCardOverlayFocus(
            cards,
            key,
            busy = state.busy,
            enabled =
                !state.disabled &&
                    state.status != null &&
                    state.hasManageableAccounts &&
                    (!needsCheck || matchesRequest),
        )
    val review = { focus.open(ConversationCardOverlay.Banking(key, block.request)) }
    if (state.disabled) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    ConversationActionCard(R.string.banking_title, modifier, testTag = "banking-action-card") {
        ConversationActionText(block.request.reason)
        ConversationActionText(stringResource(R.string.banking_scope))
        if (state.status == null && state.reading)
            ConversationActionSkeleton(key, "banking-skeleton")
        else {
            BankingStatusNote(state, followup, block.request)
            val ready = !state.busy
            val settled = followup.isSettled
            val hasPrimary = needsCheck || state.status != null
            val showManage = state.hasManageableAccounts && matchesRequest
            if (hasPrimary || showManage) {
                ConversationActionButtons {
                    when {
                        needsCheck ->
                            Button(
                                onClick = model::refresh,
                                enabled = !state.reading && !state.busy,
                            ) {
                                Text(stringResource(R.string.conversation_action_check_status))
                            }
                        state.status == null -> Unit
                        matchesRequest && !settled ->
                            Button(
                                onClick = { model.continueRequest(key, block.request) },
                                enabled = ready,
                            ) {
                                Text(
                                    stringResource(
                                        if (followup == FollowupState.Sending)
                                            R.string.composer_sending
                                        else R.string.conversation_action_continue,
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
                                onClick = review,
                                modifier = Modifier.focusRequester(focus.requester),
                                enabled = ready,
                            ) {
                                Text(stringResource(R.string.banking_review))
                            }
                    }
                    if (showManage) {
                        OutlinedButton(
                            onClick = review,
                            modifier = Modifier.focusRequester(focus.requester),
                            enabled = !state.busy,
                        ) {
                            Text(stringResource(R.string.banking_manage))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BankingActionModel.activeCard(
    key: BankingCardKey,
    request: BankingAccessRequest,
): BankingCardState {
    val card by
        remember(this, key, request) { observe(key, request) }
            .collectAsStateWithLifecycle(remember(this, key, request) { currentCard(key, request) })
    // A paused split-screen window can still display the card and its sheet.
    LifecycleStartEffect(this) {
        startObservingExpiry()
        onStopOrDispose { stopObservingExpiry() }
    }
    LifecycleResumeEffect(this, key, request) {
        activate(key, request)
        onPauseOrDispose { deactivate(key) }
    }
    val launch = card.workspace.connectLaunch
    val context = LocalContext.current
    val unavailable = LocalConversationBrowserUnavailable.current
    LaunchedWhenInteractive(this, launch?.sessionId) {
        launch?.let {
            val consumed = consumeConnectLaunch(it.sessionId)
            if (consumed != null && (consumed.url == null || !openWebLink(context, consumed.url)))
                unavailable?.invoke()
        }
    }
    return card
}

@Composable
internal fun BankingStatusNote(
    state: BankingState,
    followup: FollowupState,
    request: BankingAccessRequest,
    includeGrantSummary: Boolean = true,
) {
    val note =
        when {
            followup == FollowupState.Unconfirmed ->
                followupStatusCopy(
                    followup,
                    unconfirmedRes = R.string.banking_followup_unconfirmed,
                )
            state.writeFailed -> ActionStatusNote(R.string.banking_write_failed, error = true)
            else ->
                followupStatusCopy(followup)
                    ?: when {
                        state.failed -> ActionStatusNote(R.string.banking_read_failed)
                        state.pendingConnection -> ActionStatusNote(R.string.banking_pending)
                        state.status?.session?.status ==
                            BankingWorkspaceStatusSessionStatus.FAILED ->
                            ActionStatusNote(R.string.banking_connect_failed, error = true)
                        state.grantExpired -> ActionStatusNote(R.string.access_expired)
                        state.status?.connection?.repairInstitutions?.isNotEmpty() == true ->
                            ActionStatusNote(R.string.banking_repair_needed, error = true)
                        else -> null
                    }
        }
    note?.let { ConversationActionNote(it) }
    if (includeGrantSummary) BankingGrantSummary(state, request)
}

@Composable
internal fun BankingGrantSummary(state: BankingState, request: BankingAccessRequest) {
    if (!state.matches(request)) return
    ConversationActionNote(
        stringResource(R.string.banking_active, state.activeGrantAccountIds.size),
    )
    state.activeDeadline?.let { instant ->
        val formatted =
            DateUtils.formatDateTime(
                LocalContext.current,
                instant.toEpochMilliseconds(),
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
            )
        ConversationActionNote(stringResource(R.string.banking_expires, formatted))
    }
}
