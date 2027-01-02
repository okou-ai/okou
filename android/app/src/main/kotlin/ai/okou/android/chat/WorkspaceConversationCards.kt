package ai.okou.android.chat

import ai.okou.android.chat.ConversationCardOverlay.Browser
import ai.okou.android.chat.ConversationCardOverlay.ExternalReview
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

// The first visit can open the signed-in directory by ID without loading it here.
// A denied directory also has a null list, but must leave the reference inert.
// Unconfirmed or stale directory snapshots must not reject newly linked or shared devices.
internal fun RemoteDeviceDirectoryUiState.allowsComputerLink(deviceId: String): Boolean =
    directoryFailure != RemoteDeviceReadFailure.Unavailable &&
        (!directoryConfirmedAt.isFreshMemorySnapshot() ||
            devices?.any { it.id.equals(deviceId, ignoreCase = true) } != false)

/** App-supplied external action URL scanner and card renderer wired into conversation rendering. */
@Stable
internal object WorkspaceExternalActions : ConversationExternalActions {
    override val cacheKey: Any
        get() = this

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
        is ExternalConversationActionBlock.Approval -> {
            val approvals = LocalConversationActionCards.current?.approvals
            if (approvals != null)
                ApprovalCard(action, approvals, modifier, links, cardFocusKey, inlineText)
            else ConversationActionWithoutModel(modifier.conversationRequestSize())
        }
        is FinancialAction -> action.Content(messageBlock, modifier)
        is ExternalConversationActionBlock.BrowserSession ->
            BrowserSessionCard(
                action.originalUrl,
                action.threadId,
                LocalConversationActionCards.current?.browserSessions,
                modifier,
            )
        is ExternalConversationActionBlock.BrowserUserAction ->
            BrowserUserActionConversationCard(action.request, modifier)
        else -> inlineText()
    }
}

@Composable
internal fun VerifiedMailCard(
    action: ExternalConversationActionBlock.Approval,
    review: MailReviewLink,
    links: ConversationLinkActions?,
    cardFocusKey: String,
    modifier: Modifier,
    inlineText: @Composable () -> Unit,
) {
    val cards = LocalConversationActionCards.current
    val link = conversationLink(action.originalUrl)
    MailReviewCard(
        review = review,
        model = cards?.mailDrafts,
        canOpen = cards?.mailDrafts != null && link != null,
        onOpen = {
            if (link != null) {
                cards?.showMailReview(
                    ConversationCardOverlay.MailReview(
                        review,
                        link,
                        ConversationLinkSource(cardFocusKey, null),
                        action.threadId,
                    ),
                )
            }
        },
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
    }
}
