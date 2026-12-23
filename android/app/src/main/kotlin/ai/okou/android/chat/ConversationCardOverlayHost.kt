package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.chat.ConversationCardOverlay.Banking
import ai.okou.android.chat.ConversationCardOverlay.Browser
import ai.okou.android.chat.ConversationCardOverlay.Form
import ai.okou.android.chat.ConversationCardOverlay.Options
import ai.okou.android.chat.ConversationCardOverlay.Permissions
import ai.okou.android.chat.ConversationCardOverlay.RecoveryReset
import ai.okou.android.chat.ConversationCardOverlay.RemoteBatch
import ai.okou.android.chat.ConversationCardOverlay.Reset
import ai.okou.android.chat.ConversationCardOverlay.Review
import ai.okou.android.chat.RemoteDeviceActionModel.Status as RemoteStatus
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ConversationCardOverlayHost(
    cards: ConversationActionCards,
    onBrowserUnavailable: ((String) -> Unit)? = null,
) {
    // Hidden verification still needs the authorization hosts' resume/stop callbacks.
    cards.connectors?.authorization?.let { ConnectorConversationAuthorizationHost(it) }
    cards.gmailAttachments?.let { GmailAttachmentAuthorizationHost(it) }
    cards.mailDrafts?.let { model ->
        cards.mailReconnectAuthorization?.let { MailReconnectAuthorizationHost(model, it) }
    }

    val overlayState by cards.overlayState.collectAsStateWithLifecycle()
    val target = overlayState.active as? Review ?: return
    key(target) {
        when (target) {
            is Browser -> {
                val model = checkNotNull(cards.browserUserActions)
                val entry = model.activeEntry(target.request)
                val editor = entry?.editor ?: return
                BrowserUserActionSheet(entry, editor, model) {
                    if (model.dismiss(target.request)) cards.closeOverlay(target)
                }
            }
            is Form -> {
                val model = checkNotNull(cards.elicitationActions)
                val state = model.activeCard(target.request)
                val editor = state.editor ?: return
                ElicitationActionSheet(state.entry, editor, model) {
                    if (model.dismiss(target.request)) cards.closeOverlay(target)
                }
            }
            is Options -> {
                val model = checkNotNull(cards.optionsActions)
                val state = model.activeCard(target.request)
                if (!state.controlsDisabled && target.request.payload.options.size > 1) {
                    OptionsPickerSheet(
                        request = target.request,
                        selectedOptionId = state.selectedOption.id,
                        onSelect = { optionId ->
                            model.selectOption(target.request, optionId)
                            cards.closeOverlay(target)
                        },
                        onDismiss = { cards.closeOverlay(target) },
                    )
                }
            }
            is Banking -> {
                val model = checkNotNull(cards.bankingActions)
                val unavailable =
                    onBrowserUnavailable?.let { report ->
                        { report(target.request.threadId) }
                    } ?: LocalConversationBrowserUnavailable.current
                CompositionLocalProvider(
                    LocalConversationBrowserUnavailable provides unavailable,
                ) {
                    val card = model.activeCard(target.key, target.request)
                    val editor = card.workspace.editor
                    if (!card.workspace.disabled && editor != null) {
                        BankingAccessSheet(
                            model,
                            target.key,
                            target.request,
                            card.workspace,
                            editor,
                            card.followup,
                        ) {
                            if (model.dismissEditor(target.key)) cards.closeOverlay(target)
                        }
                    }
                }
            }
            is Permissions ->
                ConnectorPermissionReview(
                    checkNotNull(cards.connectors).policy,
                    target.id,
                    target.request,
                    isActive = { cards.activeOverlay === target },
                    onDismiss = { cards.closeOverlay(target) },
                )
            is RemoteBatch -> RemoteBatchReview(cards, target)
            is Reset -> ResetConfirmation(cards, target)
            is RecoveryReset -> RecoveryResetConfirmation(cards, target)
        }
    }
}

internal fun connectorConversationId(
    block: ConversationActionBlock.Connector,
    messageKey: String,
): String = block.request.cardId(block.originalUrl, messageKey)

@Composable
internal fun ConnectorConversationCard(
    block: ConversationActionBlock.Connector,
    messageKey: String,
    modifier: Modifier,
) {
    val cards = LocalConversationActionCards.current
    val stores = cards?.connectors
    if (cards == null || stores == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val id = remember(block, messageKey) { connectorConversationId(block, messageKey) }
    ConnectorConversationCard(id, block.request, stores, modifier) { busy, enabled ->
        val focus = rememberCardOverlayFocus(cards, id, busy, enabled)
        ConnectorCardFocus(
            requester = focus.requester,
            trackAuthorization = { open ->
                focus.track(ConversationCardOverlay.ConnectorAuthorization, open)
            },
            openPermissions = { focus.open(Permissions(id, block.request)) },
        )
    }
}

@Composable
private fun RemoteBatchReview(cards: ConversationActionCards, target: RemoteBatch) {
    val model = cards.remoteDeviceActions ?: return
    if (target.request.batch == null) return
    val state = rememberRemoteDeviceCardState(model, target.request)
    if (!state.isValidRemoteBatchOverlay(target.request)) return
    RemoteDeviceBatchSheet(
        request = target.request,
        cardState = state,
        model = model,
        onDismiss = {
            if (state.status != RemoteStatus.Approving && state.followup != FollowupState.Sending) {
                cards.closeOverlay(target)
            }
        },
    )
}

internal fun RemoteDeviceActionModel.CardState.isValidRemoteBatchOverlay(
    request: RemoteDeviceRequest,
): Boolean =
    request.batch != null &&
        status != RemoteStatus.Unavailable &&
        status != RemoteStatus.Cancelled &&
        !followup.isReceipt &&
        (status != RemoteStatus.Allowed || request.callbackPrompt != null)

@Composable
internal fun RemoteDeviceConversationCard(
    request: RemoteDeviceRequest,
    modifier: Modifier = Modifier,
) {
    val cards = LocalConversationActionCards.current
    val model = cards?.remoteDeviceActions
    if (cards == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val cardState = rememberRemoteDeviceCardState(model, request)
    val reviewFocus =
        if (request.batch != null) {
            rememberCardOverlayFocus(
                cards,
                request.key,
                busy = cardState.batchCardActionBusy,
                enabled = cardState.batchCardActionEnabled,
            )
        } else {
            null
        }
    RemoteDeviceApprovalCard(
        request = request,
        cardState = cardState,
        model = model,
        modifier = modifier,
        reviewFocusRequester = reviewFocus?.requester,
        onReviewBatch = reviewFocus?.let { focus -> { focus.open(RemoteBatch(request)) } },
    )
}

@Composable
internal fun BrowserUserActionConversationCard(
    request: BrowserUserActionRequest,
    modifier: Modifier = Modifier,
) {
    val cards = LocalConversationActionCards.current
    val model = cards?.browserUserActions
    if (cards == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val entry = model.activeEntry(request)
    val focus =
        rememberCardOverlayFocus(
            cards,
            request,
            busy = entry?.operation != null || entry?.editor != null,
            enabled =
                entry != null &&
                    !entry.terminalProblem &&
                    entry.editor == null &&
                    (entry.showsCheck || entry.canStart || entry.canContinue),
        )
    BrowserUserActionCard(
        request = request,
        entry = entry,
        model = model,
        modifier = modifier,
        openFocusRequester = focus.requester,
        onOpen = { focus.open(Browser(request)) },
    )
}

@Composable
internal fun BankingConversationCard(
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
    val focus =
        rememberCardOverlayFocus(
            cards,
            key,
            busy = state.busy,
            enabled = !state.disabled && state.hasManageableAccounts,
        )
    BankingActionCard(
        key = key,
        request = block.request,
        card = card,
        model = model,
        modifier = modifier,
        reviewFocusRequester = focus.requester,
        onReview = { focus.open(Banking(key, block.request)) },
    )
}

@Composable
private fun ResetConfirmation(cards: ConversationActionCards, target: Reset) {
    val model = checkNotNull(cards.codexResets)
    val entry = model.activeEntry(target.request)
    if (entry.phase == CodexResetModel.Phase.Unavailable) return
    val account = entry.account
    val label = target.account.label()
    val displayLabel = target.account.visibleLabel() ?: stringResource(R.string.recovery_account)
    OkouConfirmationDialog(
        title = stringResource(R.string.recovery_reset_title),
        confirm = stringResource(R.string.recovery_reset_title),
        onDismiss = { cards.closeOverlay(target) },
        onConfirm = {
            if (cards.closeOverlay(target)) model.reset(target.request, target.account)
        },
        confirmEnabled =
            entry.phase == CodexResetModel.Phase.Ready &&
                account?.canReset() == true &&
                account.label() == label,
    ) {
        Text(stringResource(R.string.recovery_reset_confirmation, displayLabel))
    }
}

@Composable
private fun RecoveryResetConfirmation(cards: ConversationActionCards, target: RecoveryReset) {
    val recovery = cards.recovery ?: return
    val composer = cards.composer ?: return
    val composerTarget = target.target ?: return
    val selection = target.selection ?: return
    val failureId = target.failureId ?: return
    val accountId = target.accountId ?: return
    val read by recovery.uiState.collectAsStateWithLifecycle()
    val input by composer.uiState.collectAsStateWithLifecycle()
    if (!recoveryResetEligible(read, input, composerTarget, selection, accountId)) return
    val chatState = cards.chats?.uiState?.collectAsStateWithLifecycle()?.value
    val savingModel =
        composerTarget.threadId?.let { id ->
            chatState?.conversationModelEdits?.get(id)?.pending?.any { it.isModelSwitch }
        } == true
    val entry = input.entry(composerTarget)
    val busy = input.journal == null || composerTarget.key in input.busy
    OkouConfirmationDialog(
        title = stringResource(R.string.recovery_reset_title),
        confirm = stringResource(R.string.recovery_reset),
        onDismiss = { cards.closeOverlay(target) },
        onConfirm = {
            if (cards.closeOverlay(target)) {
                composer.confirmRecoveryReset(composerTarget, failureId, accountId)
            }
        },
        confirmEnabled = !busy && !savingModel && entry.pending == null,
    ) {
        Text(
            stringResource(
                R.string.recovery_reset_confirmation,
                target.accountLabel ?: stringResource(R.string.recovery_account),
            ),
        )
    }
}

internal class CardOverlayFocus(
    val requester: FocusRequester,
    private val openReview: (Review) -> Unit,
    private val trackOverlay: (ConversationCardOverlay, () -> Boolean) -> Unit,
) {
    fun open(target: Review) = openReview(target)

    fun track(target: ConversationCardOverlay, open: () -> Boolean) = trackOverlay(target, open)
}

/** Keep the requester local to the initiating button, never in workspace state. */
@Composable
internal fun rememberCardOverlayFocus(
    cards: ConversationActionCards,
    key: Any,
    busy: Boolean,
    enabled: Boolean,
): CardOverlayFocus {
    val requester = remember(cards, key) { FocusRequester() }
    val input = LocalInputModeManager.current
    val keyboard = input.inputMode == InputMode.Keyboard
    var pending by remember(requester) { mutableStateOf<ConversationCardOverlay?>(null) }
    pending?.let { target ->
        val overlayState by cards.overlayState.collectAsStateWithLifecycle()
        LaunchedWhenInteractive(target, overlayState, busy, enabled, keyboard) {
            if (overlayState.active === target) return@LaunchedWhenInteractive
            if (
                overlayState.active != null ||
                    overlayState.focusReturnTarget !== target ||
                    !keyboard
            ) {
                pending = null
                return@LaunchedWhenInteractive
            }
            if (busy) return@LaunchedWhenInteractive
            pending = null
            if (enabled) {
                requester.requestFocus()
            }
        }
    }
    return CardOverlayFocus(
        requester = requester,
        openReview = { target ->
            if (cards.showOverlay(target) && input.inputMode == InputMode.Keyboard) pending = target
        },
        trackOverlay = { target, open ->
            if (open() && input.inputMode == InputMode.Keyboard) pending = target
        },
    )
}
