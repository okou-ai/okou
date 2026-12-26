package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.scopeHash
import ai.okou.android.artifacts.LocalFilePreviewItem
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.localFilePreviewKind
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class ConnectorMailProviderMark(val icon: ConnectorBrandIcon) : MailProviderMark

@Composable
internal fun rememberConversationLinkHost(
    threadId: String,
    historyAvailable: Boolean,
    overlayDismissEpoch: Int,
    onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)? = null,
): ConversationLinkHost {
    val cards = LocalConversationActionCards.current
    val mail = cards?.mailDrafts.takeIf { historyAvailable }
    val currentOnQuoteSelection by rememberUpdatedState(onQuoteSelection)
    return remember(threadId, cards, mail, overlayDismissEpoch) {
        ConversationLinkHost(threadId, cards, mail) { currentOnQuoteSelection }
    }
}

internal class ConversationLinkHost(
    private val threadId: String,
    private val cards: ConversationActionCards?,
    private val mail: MailDraftModel?,
    private val quoteSelectionProvider: () -> ((ComposerFeedbackSelection) -> Boolean)? = { null },
) : ConversationExternalLinkHost {
    override val hasNativeLinks: Boolean
        get() = mail != null

    override var restoreKey by mutableStateOf<String?>(null)
        private set

    override fun restored() {
        restoreKey = null
    }

    private fun nativeMail(link: ConversationLink): MailReviewLink? {
        val url = (link as? ConversationLink.Web)?.url ?: return null
        // Recheck the current model when tapped, even before the next composition.
        return mail?.reviewLink(url.toString(), BuildConfig.WEB_ORIGIN, BuildConfig.API_ORIGIN)
    }

    @Composable
    override fun rememberActions(
        onLink: ((ConversationLink, ConversationLinkSource) -> Unit)?,
        readingAnchor: () -> ConversationAnchor?,
        restoreKey: String?,
        restored: () -> Unit,
        canOpenTrigger: (ConversationLink) -> Boolean,
    ): ConversationLinkActions {
        val currentOnLink by rememberUpdatedState(onLink)
        val currentReadingAnchor by rememberUpdatedState(readingAnchor)
        val currentRestored by rememberUpdatedState(restored)
        val currentCanOpenTrigger by rememberUpdatedState(canOpenTrigger)
        val canOpenNonMail = onLink != null
        return remember(this, restoreKey, canOpenNonMail) {
            ConversationLinkActions(
                open = { link, key ->
                    val source = ConversationLinkSource(key, currentReadingAnchor())
                    val review = nativeMail(link)
                    if (review != null && cards != null) {
                        cards.showMailReview(
                            ConversationCardOverlay.MailReview(review, link, source, threadId),
                        )
                    } else currentOnLink?.invoke(link, source)
                },
                restoreKey = restoreKey,
                restored = { currentRestored() },
                canOpenTrigger = { currentCanOpenTrigger(it) },
                isNativeMail = { nativeMail(it) != null },
                canOpenNonMail = canOpenNonMail,
            )
        }
    }

    fun actions(
        onLink: ((ConversationLink, ConversationLinkSource) -> Unit)?,
        readingAnchor: () -> ConversationAnchor?,
        restoreKey: String?,
        restored: () -> Unit,
        canOpenTrigger: (ConversationLink) -> Boolean,
    ) =
        ConversationLinkActions(
            open = { link, key ->
                val source = ConversationLinkSource(key, readingAnchor())
                val review = nativeMail(link)
                if (review != null && cards != null) {
                    cards.showMailReview(
                        ConversationCardOverlay.MailReview(review, link, source, threadId),
                    )
                } else onLink?.invoke(link, source)
            },
            restoreKey = restoreKey,
            restored = restored,
            canOpenTrigger = canOpenTrigger,
            isNativeMail = { nativeMail(it) != null },
            canOpenNonMail = onLink != null,
        )

    @Composable
    override fun Overlay(
        missing: Boolean,
        onLink: ((ConversationLink, ConversationLinkSource) -> Unit)?,
    ) {
        Overlay(missing = missing, onLink = onLink, onQuoteSelection = quoteSelectionProvider())
    }

    @Composable
    fun Overlay(
        missing: Boolean,
        onLink: ((ConversationLink, ConversationLinkSource) -> Unit)?,
        onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)?,
    ) {
        if (cards == null) return
        val state by cards.overlayState.collectAsStateWithLifecycle()
        val active = state.activeMailReview?.takeIf { it.threadId == threadId } ?: return
        if (missing) {
            LaunchedEffect(cards, active) { cards.closeMailReview(active) }
            return
        }
        if (mail == null) return
        val link = active.link
        val source = active.source
        val dismiss: () -> Unit = {
            cards.closeMailReview(active, returnFocus = true)
            source?.key?.let { restoreKey = it }
        }
        MailReviewPanel(
            model = mail,
            review = active.review,
            attachmentHost = AppMailAttachmentHost,
            onUnavailable = {
                if (onLink == null || link == null || source == null) dismiss()
                else {
                    cards.closeMailReview(active)
                    onLink(link, source)
                }
            },
            selectionModifier =
                mailSelectionQuoteModifier(
                    onQuoteSelection?.let { quote ->
                        { selection ->
                            quote(selection).also { accepted ->
                                if (accepted) cards.closeMailReview(active)
                            }
                        }
                    },
                ),
            dismiss = dismiss,
        )
    }
}

internal class ConversationMailReconnectHost(
    internal val overlayAuthorization: ConversationConnectorAuthorization,
) : MailReconnectHost {
    override val occupiedByOtherOwner: Flow<Boolean> =
        overlayAuthorization.owner
            .map { it != null && it != ConversationAuthorizationOwner.MailDraft }
            .distinctUntilChanged()

    override val events: Flow<MailReconnectHost.Event> =
        overlayAuthorization.connector.uiState.map { state ->
            val action = state.action
            if (action?.result == ConnectorResult.Authorized) {
                MailReconnectHost.Event(
                    authorizedSlug = action.target.slug,
                    authorizedConnectionId = action.target.connectionId,
                )
            } else {
                MailReconnectHost.Event(authorizedSlug = null, authorizedConnectionId = null)
            }
        }

    override val isOccupiedByOtherOwner: Boolean
        get() = !overlayAuthorization.isAvailableFor(ConversationAuthorizationOwner.MailDraft)

    override val isOwnedByMail: Boolean
        get() = overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.MailDraft)

    override val canDismiss: Boolean
        get() = overlayAuthorization.canDismiss

    override fun tryAcquire(slug: String): Boolean =
        overlayAuthorization.tryAcquire(ConversationAuthorizationOwner.MailDraft, slug)

    override fun showOverlay(): Boolean =
        overlayAuthorization.overlays.showAuthorization(ConversationAuthorizationOwner.MailDraft)

    override fun hideOverlay() {
        overlayAuthorization.overlays.closeAuthorization(ConversationAuthorizationOwner.MailDraft)
    }

    override fun release() {
        overlayAuthorization.release(ConversationAuthorizationOwner.MailDraft)
    }
}

@Composable
internal fun MailReconnectAuthorizationHost(
    model: MailDraftModel,
    authorization: ConnectorModel,
) {
    val reconnect by model.reconnect.collectAsStateWithLifecycle()
    val request = reconnect ?: return
    ConnectorAccountAuthorizationHost(
        authorization,
        request.slug,
        request.connectionId,
        close = {
            if (model.closeReconnect(request.draftId)) model.refresh(request.draftId)
        },
        presented = request.presented,
    )
}

internal object AppMailAttachmentHost : MailAttachmentHost {
    override fun icon(contentType: String, filename: String): Int =
        attachmentIcon(resolveAttachmentContentType(contentType, filename), filename)

    @Composable
    override fun summary(contentType: String, size: Long?, filename: String): String =
        attachmentSummary(resolveAttachmentContentType(contentType, filename), size, filename)

    @Composable
    override fun Preview(
        draftId: String,
        part: MailDraftAttachment,
        file: LocalFileState,
        tooLarge: Boolean,
        revision: String?,
        close: () -> Unit,
    ) {
        val resolvedType = resolveAttachmentContentType(part.contentType, part.filename)
        val size = part.size.takeIf { it >= 0L }
        val accessKey =
            remember(draftId, part.partId, revision) {
                scopeHash(listOf(draftId, part.partId.orEmpty(), revision.orEmpty()))
            }
        val previewKind =
            if (tooLarge || part.partId == null) null
            else localFilePreviewKind(resolvedType, part.filename)
        if (previewKind != null) {
            ModalLocalFileViewerDialog(onBack = close) {
                LocalFileViewer(
                    item =
                        LocalFilePreviewItem(
                            accessKey = accessKey,
                            kind = previewKind,
                            filename = part.filename,
                            contentType = resolvedType,
                            size = size,
                            file = file,
                        ),
                    wide = false,
                    handleSystemBack = false,
                    onBack = close,
                    scopeTitle = stringResource(MediaR.string.chat_attachments),
                )
            }
        } else {
            ChatAttachmentFilePreview(
                filename = part.filename,
                contentType = resolvedType,
                size = size,
                file = file,
                tooLarge = tooLarge,
                saveKey = accessKey,
                loadingKey = part.partId ?: draftId,
                close = close,
            )
        }
    }
}

internal fun mailSelectionQuoteModifier(
    onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)?,
): (@Composable (SelectionState, String, MailDraftStatus?, String?) -> Modifier)? =
    onQuoteSelection?.let { onQuote ->
        { selectionState, draftId, effectiveStatus, gmailMessageId ->
            val context = LocalContext.current
            val inputModeManager = LocalInputModeManager.current
            val selectAllLabel = stringResource(android.R.string.selectAll)
            val quoteLabel = stringResource(ConversationR.string.conversation_selection_quote)
            val mailSource =
                remember(draftId, effectiveStatus, gmailMessageId) {
                    val status =
                        if (effectiveStatus == MailDraftStatus.SENT) ComposerFeedbackMailStatus.SENT
                        else ComposerFeedbackMailStatus.DRAFT
                    ComposerFeedbackSource.Mail(
                        id = draftId,
                        status = status,
                        sentId =
                            gmailMessageId?.takeIf {
                                status == ComposerFeedbackMailStatus.SENT && it.isNotEmpty()
                            },
                    )
                }
            Modifier.conversationSelectionContextMenu(
                selectionState = selectionState,
                context = context,
                selectAllLabel = selectAllLabel,
                inputModeManager = inputModeManager,
                quoteLabel = quoteLabel,
                onQuote = { selection ->
                    onQuote(ComposerFeedbackSelection(quote = selection.quote, source = mailSource))
                },
            )
        }
    }
