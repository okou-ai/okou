package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.chat.ConversationCardOverlay.Browser
import ai.okou.android.chat.ConversationCardOverlay.ExternalReview
import ai.okou.android.chat.ConversationCardOverlay.Permissions
import ai.okou.android.chat.ConversationCardOverlay.RemoteBatch
import ai.okou.android.chat.RemoteDeviceActionModel.Status as RemoteStatus
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.ConnectorVisual
import ai.okou.android.connectors.ConnectorVisualMark
import ai.okou.android.connectors.PermissionDuration
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.identity.OkouLogoTile
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle

// The first visit can open the signed-in directory by ID without loading it here.
// A denied directory also has a null list, but must leave the reference inert.
// Unconfirmed or stale directory snapshots must not reject newly linked or shared devices.
internal fun RemoteDeviceDirectoryUiState.allowsComputerLink(deviceId: String): Boolean =
    directoryFailure != RemoteDeviceReadFailure.Unavailable &&
        (!directoryConfirmedAt.isFreshMemorySnapshot() ||
            devices?.any { it.id.equals(deviceId, ignoreCase = true) } != false)

/** App-supplied external action URL scanner and card renderer wired into conversation rendering. */
@Stable
internal data class WorkspaceExternalActions(
    val gmailAttachmentsEnabled: Boolean = false,
    val gmailTriggersEnabled: Boolean = false,
) : ConversationExternalActions {
    override val cacheKey: Any
        get() = this

    override fun prepareReply(
        blocks: List<HistoryBlock>,
        context: ConversationActionContext,
        messageId: String,
        isOutputReply: Boolean,
        hasSourceSeqId: Boolean,
    ): ConversationReplyExternalAction? {
        if (!context.confirmedThread) return null
        val triggersEnabled = gmailTriggersEnabled && isOutputReply && hasSourceSeqId
        if (!gmailAttachmentsEnabled && !triggersEnabled) return null
        return gmailActionMatcher(
            blocks = blocks,
            threadId = context.threadId,
            messageId = messageId,
            gmailAttachmentsEnabled = gmailAttachmentsEnabled,
            gmailTriggersEnabled = triggersEnabled,
        )
    }

    override fun classifyUrl(
        destination: PlatformUrlCandidate,
        context: ConversationActionContext,
    ): ConversationActionBlock? = classifyExternalConversationActionUrl(destination, context)

    override fun classifyStandaloneUrl(value: String): ConversationActionBlock.External? =
        classifyStandaloneConversationAction(value)

    override val resolveRootQuery: ((String) -> String?)? = resolvePlanQuery

    @Composable
    override fun Card(
        action: ConversationActionBlock.External,
        messageBlock: String,
        focusPrefix: String,
        links: ConversationLinkActions?,
        modifier: Modifier,
        inlineText: @Composable () -> Unit,
    ) {
        ExternalConversationCard(
            action = action,
            messageBlock = messageBlock,
            cardFocusKey = focusPrefix,
            links = links,
            modifier = modifier,
            inlineText = inlineText,
        )
    }
}

@Composable
internal fun rememberWorkspaceExternalActions(
    remoteAccessVerified: Boolean,
    allowTriggers: Boolean,
): WorkspaceExternalActions {
    val cards = LocalConversationActionCards.current
    val gmailAttachmentsEnabled =
        cards
            ?.gmailAttachments
            ?.switches
            ?.collectAsStateWithLifecycle()
            ?.value
            ?.get(GmailReviewSwitch) == true
    val gmailTriggersEnabled =
        remoteAccessVerified &&
            allowTriggers &&
            cards
                ?.gmailTriggers
                ?.switches
                ?.collectAsStateWithLifecycle()
                ?.value
                ?.get(GmailReviewSwitch) == true
    return remember(gmailAttachmentsEnabled, gmailTriggersEnabled) {
        WorkspaceExternalActions(
            gmailAttachmentsEnabled = gmailAttachmentsEnabled,
            gmailTriggersEnabled = gmailTriggersEnabled,
        )
    }
}

@Stable
internal class WorkspaceApprovalPresentation(
    private val mailDrafts: MailDraftModel?,
) : ConversationApprovalPresentation {
    @Composable
    override fun GrantDurationPicker(
        selectedWireValue: String,
        enabled: Boolean,
        onSelect: (String) -> Unit,
    ) {
        ConnectorPermissionDurationRow(
            PermissionDuration.entries.firstOrNull { it.wireValue == selectedWireValue }
                ?: PermissionDuration.Hour,
            enabled = enabled,
        ) {
            onSelect(it.wireValue)
        }
    }

    @Composable
    override fun GmailProviderLogo() {
        val mail = mailDrafts
        val mark =
            if (mail != null && LocalDestinationInteractive.current) {
                val provider = remember(mail) { mail.observeProviderMark(MailDraftProvider.GMAIL) }
                provider
                    .collectAsStateWithLifecycle(
                        initialValue = null,
                        minActiveState = Lifecycle.State.RESUMED,
                    )
                    .value
            } else null
        OkouLogoTile(OkouSpace.section) {
            ConnectorMark((mark as? ConnectorMailProviderMark)?.icon, OkouIconSize.partnerLogo)
        }
    }
}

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
        is ExternalConversationActionBlock.RemoteDevice ->
            RemoteDeviceConversationCard(action.request, modifier)
        is ExternalConversationActionBlock.ConnectorConfirmation ->
            ConnectorConfirmationCard(action, cardFocusKey, links, modifier)
        is ExternalConversationActionBlock.Connector ->
            ConnectorConversationCard(action, messageBlock, modifier)
        is ExternalConversationActionBlock.WorkspaceAction ->
            CodexResetCard(action.request, modifier)
        is ExternalConversationActionBlock.BrowserAuthorization ->
            BrowserAuthorizationCard(
                action.request,
                LocalConversationActionCards.current?.browserAuthorizations,
                modifier,
            )
        is FinancialAction -> action.Content(messageBlock, modifier)
        is ExternalConversationActionBlock.BrowserSession ->
            BrowserSessionCard(
                action.originalUrl,
                action.threadId,
                LocalConversationActionCards.current?.browserSessions,
                modifier,
            )
        is ExternalConversationActionBlock.GmailAttachment ->
            if (action.request == null) GmailAttachmentCard(modifier)
            else GmailRunAttachmentCard(action.request, modifier)
        is ExternalConversationActionBlock.GmailTrigger ->
            GmailTriggerCard(action.request, modifier)
        is ExternalConversationActionBlock.BrowserUserAction ->
            BrowserUserActionConversationCard(action.request, modifier)
        is ExternalConversationActionBlock.Mail -> {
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
        else -> inlineText()
    }
}

@Composable
private fun ConnectorConfirmationCard(
    action: ExternalConversationActionBlock.ConnectorConfirmation,
    focusKey: String,
    links: ConversationLinkActions?,
    modifier: Modifier,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val link = action.link
    val stores = LocalConversationActionCards.current?.connectors
    val visual =
        if (stores != null && LocalDestinationInteractive.current) {
            key(stores, action.attemptId) {
                val source = remember { stores.confirmationVisual(action.attemptId) }
                source.collectAsStateWithLifecycle(initialValue = null).value
            }
        } else null
    val enabled = links?.canOpen(link) == true
    LaunchedWhenInteractive(links?.restoreKey, enabled) {
        if (links?.restoreKey == focusKey) {
            if (enabled && keyboard) focus.requestFocus()
            links.restored()
        }
    }
    ConversationApprovalCard(
        title = stringResource(ConnectorsR.string.connector_connect),
        icon = UiR.drawable.okou_ic_link,
        leadingIcon =
            if (visual == null) null
            else {
                { ConnectorConfirmationLogo(visual) }
            },
        status = stringResource(ConnectorsR.string.connector_connect_button),
        testTag = "connector-conversation-card",
        modifier = modifier,
        focusRequester = focus,
        enabled = enabled,
        onOpen = { links?.open(link, focusKey) },
    )
}

@Composable
private fun ConnectorConfirmationLogo(visual: ConnectorVisual) {
    when (visual) {
        is ConnectorVisual.Custom -> ConnectorVisualMark(visual, OkouIconSize.inline)
        is ConnectorVisual.Brand ->
            ConnectorMark(visual.icon, OkouIconSize.inline) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_link),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.inline),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
    }
}

internal fun connectorConversationId(
    block: ExternalConversationActionBlock.Connector,
    messageKey: String,
): String = block.request.cardId(block.originalUrl, messageKey)

@Composable
internal fun ConnectorConversationCard(
    block: ExternalConversationActionBlock.Connector,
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
    var hasFocus by remember(id) { mutableStateOf(false) }
    ConnectorConversationCard(
        id,
        block.request,
        stores,
        modifier.onFocusChanged { hasFocus = it.hasFocus },
    ) { busy, enabled ->
        val focus = rememberCardOverlayFocus(cards, id, busy, enabled, hasFocus = { hasFocus })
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
        modifier = reviewFocus?.let { modifier.then(it.focusTracker) } ?: modifier,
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
        modifier = modifier.then(focus.focusTracker),
        openFocusRequester = focus.requester,
        onOpen = { focus.open(Browser(request)) },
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
        is FinancialReview -> target.Content(onBrowserUnavailable) { cards.closeOverlay(target) }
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
