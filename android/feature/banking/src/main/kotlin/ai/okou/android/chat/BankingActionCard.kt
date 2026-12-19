package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.banking.R as BankingR
import ai.okou.android.openWebLink
import android.text.format.DateUtils
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun BankingActionCard(
    key: BankingCardKey,
    request: BankingAccessRequest,
    model: BankingActionModel?,
    modifier: Modifier = Modifier,
    reviewFocusRequester: FocusRequester? = null,
    onReview: (() -> Unit)? = null,
) {
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    BankingActionCard(
        key = key,
        request = request,
        card = model.activeCard(key, request),
        model = model,
        modifier = modifier,
        reviewFocusRequester = reviewFocusRequester,
        onReview = onReview,
    )
}

@Composable
fun BankingActionCard(
    key: BankingCardKey,
    request: BankingAccessRequest,
    card: BankingCardState,
    model: BankingActionModel,
    modifier: Modifier = Modifier,
    reviewFocusRequester: FocusRequester? = null,
    onReview: (() -> Unit)? = null,
) {
    val state = card.workspace
    val followup = card.followup
    val matchesRequest = state.matches(request)
    val focus = reviewFocusRequester ?: remember(model, key) { FocusRequester() }
    val review: () -> Unit = onReview ?: { model.openEditor(key, request) }
    if (state.disabled) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    ConversationActionCard(
        BankingR.string.banking_title,
        modifier,
        testTag = "banking-action-card",
    ) {
        ConversationActionText(request.reason)
        ConversationActionText(stringResource(BankingR.string.banking_scope))
        if (state.status == null && state.reading) {
            ConversationActionSkeleton(key, "banking-skeleton")
        } else {
            val ready = !state.busy
            val settled = followup.isReceipt
            val showsConnectButton =
                state.status != null &&
                    !(matchesRequest && !settled) &&
                    !state.hasManageableAccounts
            val connectingThisCard =
                state.activeWrite == BankingWrite.Connect &&
                    state.activeConnectInstitutionId == null &&
                    (state.activeWriteCardId == null ||
                        state.activeWriteCardId == key.clientEventId)
            BankingStatusNote(
                state,
                followup,
                request,
                showConnectProgress = !(showsConnectButton && connectingThisCard),
            )
            if (state.status != null) {
                ConversationActionButtons {
                    when {
                        matchesRequest && !settled -> {
                            val continueLabel =
                                stringResource(UiR.string.conversation_action_continue)
                            val sendingLabel = stringResource(UiR.string.composer_sending)
                            val sending = followup == FollowupState.Sending
                            OkouActionButton(
                                label = if (sending) sendingLabel else continueLabel,
                                onClick = { model.continueRequest(key, request) },
                                enabled = ready,
                                layoutLabels = listOf(continueLabel, sendingLabel),
                                retainDisabledFocus = sending,
                            )
                        }
                        !state.hasManageableAccounts -> {
                            val connectLabel = stringResource(BankingR.string.banking_connect)
                            val connectingLabel = stringResource(BankingR.string.banking_connecting)
                            OkouActionButton(
                                label = if (connectingThisCard) connectingLabel else connectLabel,
                                onClick = { model.startConnect(key) },
                                enabled = ready,
                                layoutLabels = listOf(connectLabel, connectingLabel),
                                retainDisabledFocus = connectingThisCard,
                            )
                        }
                        !matchesRequest ->
                            Button(
                                onClick = review,
                                modifier = Modifier.focusRequester(focus),
                                enabled = ready,
                            ) {
                                Text(stringResource(BankingR.string.banking_review))
                            }
                    }
                    if (matchesRequest) {
                        OutlinedButton(
                            onClick = review,
                            modifier = Modifier.focusRequester(focus),
                            enabled = ready,
                        ) {
                            Text(stringResource(BankingR.string.banking_manage))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun BankingActionModel.activeCard(
    key: BankingCardKey,
    request: BankingAccessRequest,
): BankingCardState {
    val card by
        remember(this, key, request) { observe(key, request) }
            .collectAsStateWithLifecycle(remember(this, key, request) { currentCard(key, request) })
    LifecycleResumeEffect(this, key) {
        activate(key)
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
    showConnectProgress: Boolean = true,
    showRevokeProgress: Boolean = true,
    showRepairNotice: Boolean = true,
) {
    val writeErrorRes =
        when (state.failedWrite) {
            BankingWrite.Save -> BankingR.string.banking_write_failed
            BankingWrite.Connect -> BankingR.string.banking_connect_start_failed
            BankingWrite.Revoke -> BankingR.string.banking_revoke_failed
            BankingWrite.Continue,
            null -> null
        }
    val note =
        when {
            state.activeWrite == BankingWrite.Connect ->
                if (showConnectProgress) ActionStatusNote(BankingR.string.banking_connecting)
                else null
            state.activeWrite == BankingWrite.Revoke ->
                if (showRevokeProgress) ActionStatusNote(BankingR.string.banking_revoking) else null
            writeErrorRes != null -> ActionStatusNote(writeErrorRes, error = true)
            followup == FollowupState.Failed && state.matches(request) ->
                followupStatusCopy(followup, failedRes = UiR.string.chat_connector_followup_failed)
            else ->
                followupStatusCopy(followup)
                    ?: when {
                        state.failed -> ActionStatusNote(BankingR.string.banking_read_failed)
                        state.pendingConnection -> ActionStatusNote(BankingR.string.banking_pending)
                        state.status?.session?.status == BankingSessionStatus.FAILED ->
                            ActionStatusNote(BankingR.string.banking_connect_failed, error = true)
                        state.grantExpired -> ActionStatusNote(UiR.string.access_expired)
                        showRepairNotice &&
                            state.status?.connection?.repairInstitutions?.isNotEmpty() == true ->
                            ActionStatusNote(BankingR.string.banking_repair_needed, error = true)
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
        stringResource(BankingR.string.banking_active, state.activeGrantAccountIds.size),
        announced = true,
    )
    state.activeDeadline?.let { instant ->
        val formatted =
            DateUtils.formatDateTime(
                LocalContext.current,
                instant.toEpochMilliseconds(),
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
            )
        ConversationActionNote(
            stringResource(BankingR.string.banking_expires, formatted),
            announced = true,
        )
    }
}
