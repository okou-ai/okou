package ai.okou.android.chat

import ai.okou.android.chat.ConversationCardOverlay.Banking
import ai.okou.android.chat.ConversationCardOverlay.Browser
import ai.okou.android.chat.ConversationCardOverlay.ExternalReview
import ai.okou.android.chat.ConversationCardOverlay.Permissions
import ai.okou.android.chat.ConversationCardOverlay.RemoteBatch
import ai.okou.android.chat.RemoteDeviceActionModel.Status as RemoteStatus
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

/** The displayed block identifies the request. Link focus identifies the individual control. */
@Composable
internal fun ExternalConversationCard(
    action: ConversationActionBlock.External,
    messageBlock: String,
    cardFocusKey: String,
    links: ConversationLinkActions?,
    modifier: Modifier,
    inlineText: @Composable () -> Unit,
) {
    when (action) {
        is ConversationActionBlock.RemoteDevice ->
            RemoteDeviceConversationCard(action.request, modifier)
        is ConversationActionBlock.Connector ->
            ConnectorConversationCard(action, messageBlock, modifier)
        is ConversationActionBlock.BrowserAuthorization ->
            BrowserAuthorizationCard(
                action.request,
                LocalConversationActionCards.current?.browserAuthorizations,
                modifier,
            )
        is ConversationActionBlock.Handoff -> ConversationHandoffCard(action.request, modifier)
        is ConversationActionBlock.BrowserSession ->
            BrowserSessionCard(
                action.originalUrl,
                action.threadId,
                LocalConversationActionCards.current?.browserSessions,
                modifier,
            )
        is ConversationActionBlock.GmailAttachment ->
            if (action.request == null) GmailAttachmentCard(modifier)
            else GmailRunAttachmentCard(action.request, modifier)
        is ConversationActionBlock.GmailTrigger -> GmailTriggerCard(action.request, modifier)
        is ConversationActionBlock.BrowserUserAction ->
            BrowserUserActionConversationCard(action.request, modifier)
        is ConversationActionBlock.Banking ->
            BankingConversationCard(action, messageBlock, modifier)
        is ConversationActionBlock.Mail -> {
            val link = conversationLink(action.originalUrl)
            MailReviewCard(
                review = action.review,
                model = LocalConversationActionCards.current?.mailDrafts,
                canOpen = link != null && links?.canOpen(link) == true,
                onOpen = { if (link != null) links?.open(link, cardFocusKey) },
                focusKey = cardFocusKey,
                restoreFocusKey = links?.restoreKey,
                onFocusRestored = { links?.restored() },
                modifier = modifier,
                renderProviderMark = { mark, size ->
                    val providerMark =
                        checkNotNull(mark as? ConnectorMailProviderMark) {
                            "Unexpected MailProviderMark: ${mark::class.qualifiedName}"
                        }
                    ConnectorMark(providerMark.icon, size) {
                        Icon(painterResource(UiR.drawable.okou_ic_mail), null, Modifier.size(size))
                    }
                },
                unavailable = inlineText,
            )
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
internal fun WorkspaceCardAuthorizations(cards: ConversationActionCards) {
    // Hidden verification still needs the authorization hosts' resume/stop callbacks.
    cards.connectors?.let {
        ConnectorConversationAuthorizationHost(it.authorization)
        GmailAuthorizationHost(it.overlayAuthorization)
    }
    cards.mailDrafts?.let { model ->
        cards.mailReconnectAuthorization?.let { MailReconnectAuthorizationHost(model, it) }
    }
}

@Composable
internal fun ExternalCardReview(
    cards: ConversationActionCards,
    target: ExternalReview,
    onBrowserUnavailable: ((String) -> Unit)?,
) {
    when (target) {
        is Browser -> {
            val model = checkNotNull(cards.browserUserActions)
            val entry = model.activeEntry(target.request)
            val editor = entry?.editor ?: return
            BrowserUserActionSheet(entry, editor, model) {
                if (model.dismiss(target.request)) cards.closeOverlay(target)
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
    }
}
