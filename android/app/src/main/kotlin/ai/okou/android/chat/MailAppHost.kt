package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.artifacts.LocalFilePreviewItem
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.artifacts.localFilePreviewKind
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorResult
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class ConnectorMailProviderMark(val icon: ConnectorBrandIcon) : MailProviderMark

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
        val previewKind =
            if (tooLarge || part.partId == null) null
            else localFilePreviewKind(resolvedType, part.filename)
        if (previewKind != null) {
            ModalLocalFileViewerDialog(onBack = close) {
                LocalFileViewer(
                    item =
                        LocalFilePreviewItem(
                            accessKey =
                                "$draftId:${part.partId ?: part.filename}:${revision.orEmpty()}",
                            kind = previewKind,
                            filename = part.filename,
                            contentType = resolvedType,
                            size = size,
                            file = file,
                        ),
                    wide = false,
                    handleSystemBack = false,
                    onBack = close,
                    scopeTitle = stringResource(R.string.chat_attachments),
                )
            }
        } else {
            ChatAttachmentFilePreview(
                filename = part.filename,
                contentType = resolvedType,
                size = size,
                file = file,
                tooLarge = tooLarge,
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
            val quoteLabel = stringResource(R.string.conversation_selection_quote)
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
                source = mailSource,
                onQuote = onQuote,
            )
        }
    }
