package ai.okou.android.artifacts

import ai.okou.android.R
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.rememberReadOnlyPreviewMarkdown
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.visibleChat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
internal fun rememberArtifactPreviewActions(
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ArtifactChatSourceRequest) -> Unit)? = null,
    chatReturn: ArtifactChatReturnChannel? = null,
    quoteHandler: ArtifactQuoteHandler? = null,
    forwardQuoteToDocumentOverlay: Boolean = false,
    onRetry: (() -> Unit)? = null,
): ArtifactPreviewActions =
    remember(threads, onSource, chatReturn, quoteHandler, forwardQuoteToDocumentOverlay, onRetry) {
        ArtifactPreviewActions(
            attachmentsLabel = MediaR.string.chat_attachments,
            replyContentLabel = R.string.artifact_scope_reply_content,
            unavailableChatLabel = ConversationR.string.conversation_link_unavailable,
            returnPreviewLabel = R.string.artifact_return_preview,
            resolveSourceChat = { id ->
                threads.visibleChat(id)?.let { ArtifactSourceChat(it.id, it.title) }
            },
            onSource = onSource,
            chatReturn = chatReturn,
            markdown = { rememberReadOnlyPreviewMarkdown() },
            forwardQuoteToDocumentOverlay = forwardQuoteToDocumentOverlay,
            textSelectionModifier = { preview, onAccepted ->
                rememberArtifactTextSelectionModifier(
                    preview?.let { quoteHandler?.rememberTarget(it) },
                    onAccepted,
                )
            },
            pdfSelectionQuote = { preview, onAccepted ->
                rememberArtifactPdfSelectionQuoteAction(
                    preview?.let { quoteHandler?.rememberTarget(it) },
                    onAccepted,
                )
            },
            onRetry = onRetry,
        )
    }
