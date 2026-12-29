package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.content.OkouApprovalStatusRow
import ai.okou.android.designsystem.components.content.OkouApprovalTone
import ai.okou.android.feature.banking.R as BankingR
import ai.okou.android.openWebLink
import ai.okou.android.rememberShortDateTime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
    if (state.disabled) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val loading = state.status == null && state.reading
    // Every card in the workspace waits for a connection; only the one that started it says so.
    val connectsElsewhere =
        state.activeWriteCardId != null && state.activeWriteCardId != key.clientEventId
    val note =
        bankingNote(state, followup, request)?.takeUnless {
            it.labelRes == BankingR.string.banking_connecting && connectsElsewhere
        }
    val status =
        when {
            note != null -> stringResource(note.labelRes)
            loading -> stringResource(CardsR.string.conversation_approval_loading)
            followup == FollowupState.Sending -> stringResource(UiR.string.composer_sending)
            matchesRequest ->
                stringResource(BankingR.string.banking_active, state.activeGrantAccountIds.size)
            state.hasManageableAccounts -> stringResource(BankingR.string.banking_review)
            else -> stringResource(BankingR.string.banking_connect)
        }
    // Accounts are chosen in the workspace's own sheet; a request with none has a detail sheet.
    val review: () -> Unit = onReview ?: { model.openEditor(key, request) }
    ConversationApprovalCard(
        title = stringResource(BankingR.string.banking_title),
        icon = UiR.drawable.okou_ic_building,
        subtitle = request.reason,
        status = status,
        testTag = "banking-action-card",
        modifier = modifier,
        focusRequester = reviewFocusRequester,
        enabled = !loading,
        onOpen =
            if (state.hasManageableAccounts && !state.busy) {
                review
            } else null,
    ) { close ->
        ConversationApprovalSheet(
            title = stringResource(BankingR.string.banking_title),
            onDismiss = close,
            footer = { BankingDetailActions(key, request, card, model, close) },
        ) {
            // The Connect button shows its own progress.
            note
                ?.takeUnless { it.labelRes == BankingR.string.banking_connecting }
                ?.let { ConversationApprovalStatus(it) }
            BankingPurpose(state, request)
        }
    }
}

@Composable
private fun BankingDetailActions(
    key: BankingCardKey,
    request: BankingAccessRequest,
    card: BankingCardState,
    model: BankingActionModel,
    close: () -> Unit,
) {
    val state = card.workspace
    val settled = card.followup.isReceipt
    val continues = state.matches(request) && !settled
    when {
        state.status == null || state.hasManageableAccounts && !continues ->
            ConversationApprovalDone(close)
        continues -> {
            val continueLabel = stringResource(CardsR.string.conversation_action_continue)
            val sendingLabel = stringResource(UiR.string.composer_sending)
            val sending = card.followup == FollowupState.Sending
            ConversationApprovalActions {
                OkouActionButton(
                    label = if (sending) sendingLabel else continueLabel,
                    onClick = { model.continueRequest(key, request) },
                    enabled = !state.busy && !state.grantInvalidated,
                    layoutLabels = listOf(continueLabel, sendingLabel),
                    pending = sending,
                )
            }
        }
        else -> {
            val connecting =
                state.activeWrite == BankingWrite.Connect &&
                    state.activeConnectInstitutionId == null &&
                    (state.activeWriteCardId == null ||
                        state.activeWriteCardId == key.clientEventId)
            BankingConnectButton(connecting, enabled = !state.busy) { model.startConnect(key) }
        }
    }
}

@Composable
internal fun BankingConnectButton(connecting: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val connectLabel = stringResource(BankingR.string.banking_connect)
    val connectingLabel = stringResource(BankingR.string.banking_connecting)
    ConversationApprovalActions {
        OkouActionButton(
            label = if (connecting) connectingLabel else connectLabel,
            onClick = onClick,
            enabled = enabled,
            layoutLabels = listOf(connectLabel, connectingLabel),
            pending = connecting,
        )
    }
}

/** Why the agent asks, what the access covers, and the grant this request already has. */
@Composable
internal fun BankingPurpose(state: BankingState, request: BankingAccessRequest) {
    OkouApprovalSection(footer = stringResource(BankingR.string.banking_scope)) {
        ConversationApprovalText(request.reason)
        if (state.matches(request)) {
            OkouApprovalStatusRow(
                stringResource(BankingR.string.banking_active, state.activeGrantAccountIds.size),
                UiR.drawable.okou_ic_circle_check,
                Modifier.semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Polite
                },
                tone = OkouApprovalTone.Success,
            )
            state.activeDeadline?.let {
                val formatted = rememberShortDateTime(it.toEpochMilliseconds())
                ConversationApprovalText(
                    stringResource(BankingR.string.banking_expires, formatted),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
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

internal fun bankingNote(
    state: BankingState,
    followup: FollowupState,
    request: BankingAccessRequest,
    showRepairNotice: Boolean = true,
): ActionStatusNote? {
    val writeErrorRes =
        when (state.failedWrite) {
            BankingWrite.Save -> BankingR.string.banking_write_failed
            BankingWrite.Connect -> BankingR.string.banking_connect_start_failed
            BankingWrite.Revoke -> BankingR.string.banking_revoke_failed
            BankingWrite.Continue,
            null -> null
        }
    return when {
        state.activeWrite == BankingWrite.Connect ->
            ActionStatusNote(BankingR.string.banking_connecting)
        state.activeWrite == BankingWrite.Revoke ->
            ActionStatusNote(BankingR.string.banking_revoking)
        writeErrorRes != null -> ActionStatusNote(writeErrorRes, error = true)
        followup == FollowupState.Failed && state.matches(request) ->
            followupStatusCopy(followup, failedRes = CardsR.string.chat_connector_followup_failed)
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
}
