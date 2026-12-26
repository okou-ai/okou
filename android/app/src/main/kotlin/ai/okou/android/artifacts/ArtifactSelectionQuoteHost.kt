package ai.okou.android.artifacts

import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerFeedbackSelection
import ai.okou.android.chat.ComposerFeedbackSource
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.conversationSelectionContextMenu
import ai.okou.android.chat.trimWebWhitespace
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.visibleChat
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource

internal data class ArtifactQuoteTarget(
    val source: ComposerFeedbackSource.Artifact,
    val onQuote: (selection: ComposerFeedbackSelection, onAccepted: () -> Unit) -> Boolean,
)

internal interface ArtifactQuoteHandler {
    @Composable fun rememberTarget(preview: ArtifactPreviewState?): ArtifactQuoteTarget?
}

internal fun ArtifactQuoteMetadata.toFeedbackSource(): ComposerFeedbackSource.Artifact =
    ComposerFeedbackSource.Artifact(
        fileId = fileId,
        filenameSnapshot = filenameSnapshot,
        artifactId = artifactId,
    )

internal fun canQuoteIntoChat(composerState: ComposerState, chatId: String): Boolean =
    composerState.pendingNewChat(chatId) == null &&
        composerState.canAddFeedback(ComposerTarget(threadId = chatId))

internal fun isComposerDraftAttachmentPreview(
    link: String,
    visit: ArtifactPreviewVisit?,
    focusKey: String?,
    parseArtifact: (String) -> MessageArtifact? = ::parseMessageArtifact,
): Boolean =
    visit == null &&
        focusKey == null &&
        parsePreviewTarget(link, parseArtifact) is PreviewTarget.ChatAttachment

@Composable
internal fun rememberChatArtifactQuoteHandler(
    enabled: Boolean,
    chatId: String?,
    composer: ChatComposerModel?,
    composerInput: State<ComposerState>?,
    parseArtifact: (String) -> MessageArtifact?,
    onQuoteAccepted: () -> Unit,
): ArtifactQuoteHandler? {
    val currentEnabled by rememberUpdatedState(enabled)
    val canQuoteDraft by
        remember(enabled, chatId, composer, composerInput) {
            derivedStateOf(structuralEqualityPolicy()) {
                enabled &&
                    chatId != null &&
                    composer != null &&
                    composerInput != null &&
                    canQuoteIntoChat(composerInput.value, chatId)
            }
        }
    if (!canQuoteDraft || chatId == null || composer == null) return null
    val currentParse by rememberUpdatedState(parseArtifact)
    val currentOnAccepted by rememberUpdatedState(onQuoteAccepted)
    return remember(composer, chatId) {
        object : ArtifactQuoteHandler {
            @Composable
            override fun rememberTarget(preview: ArtifactPreviewState?): ArtifactQuoteTarget? {
                val metadata = preview.resolveQuoteMetadata(currentParse) ?: return null
                val source = remember(metadata) { metadata.toFeedbackSource() }
                return remember(source, composer, chatId) {
                    ArtifactQuoteTarget(source = source) { selection, beforeNavigate ->
                        if (!currentEnabled || !canQuoteIntoChat(composer.uiState.value, chatId)) {
                            false
                        } else {
                            composer
                                .addFeedback(ComposerTarget(threadId = chatId), selection)
                                .also { accepted ->
                                    if (accepted) {
                                        beforeNavigate()
                                        currentOnAccepted()
                                    }
                                }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberHubArtifactQuoteHandler(
    composer: ChatComposerModel?,
    composerInput: State<ComposerState>?,
    threadsState: State<List<ConfirmedChat>>,
    parseArtifact: (String) -> MessageArtifact?,
    onQuoteAccepted: (ArtifactChatSourceRequest) -> Unit,
): ArtifactQuoteHandler? {
    if (composer == null || composerInput == null) return null
    val currentParse by rememberUpdatedState(parseArtifact)
    val currentOnAccepted by rememberUpdatedState(onQuoteAccepted)
    return remember(composer, composerInput, threadsState) {
        object : ArtifactQuoteHandler {
            @Composable
            override fun rememberTarget(preview: ArtifactPreviewState?): ArtifactQuoteTarget? {
                val sourceChatId = preview?.info?.sourceChatId ?: return null
                val metadata = preview.resolveQuoteMetadata(currentParse) ?: return null
                val canQuote by
                    remember(composerInput, threadsState, sourceChatId) {
                        derivedStateOf(structuralEqualityPolicy()) {
                            threadsState.value.visibleChat(sourceChatId) != null &&
                                canQuoteIntoChat(composerInput.value, sourceChatId)
                        }
                    }
                if (!canQuote) return null
                val source = remember(metadata) { metadata.toFeedbackSource() }
                val artifactId = preview.id
                return remember(source, composer, sourceChatId, artifactId) {
                    ArtifactQuoteTarget(source = source) { selection, beforeNavigate ->
                        if (
                            threadsState.value.visibleChat(sourceChatId) == null ||
                                !canQuoteIntoChat(composer.uiState.value, sourceChatId)
                        ) {
                            false
                        } else {
                            composer
                                .addFeedback(ComposerTarget(threadId = sourceChatId), selection)
                                .also { accepted ->
                                    if (accepted) {
                                        beforeNavigate()
                                        currentOnAccepted(
                                            ArtifactChatSourceRequest(
                                                ConversationLink.Chat(sourceChatId, null),
                                                ArtifactDocumentChatOrigin(artifactId),
                                            ),
                                        )
                                    }
                                }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberArtifactTextSelectionModifier(
    quoteTarget: ArtifactQuoteTarget?,
    onAccepted: () -> Unit,
): (@Composable (SelectionState) -> Modifier)? {
    val currentTarget by rememberUpdatedState(quoteTarget)
    val currentOnAccepted by rememberUpdatedState(onAccepted)
    if (quoteTarget == null) return null
    return remember {
        { selectionState ->
            val target = currentTarget
            if (target == null) {
                Modifier
            } else {
                val context = LocalContext.current
                val inputModeManager = LocalInputModeManager.current
                val selectAllLabel = stringResource(android.R.string.selectAll)
                val quoteLabel = stringResource(ConversationR.string.conversation_selection_quote)
                Modifier.conversationSelectionContextMenu(
                    selectionState = selectionState,
                    context = context,
                    selectAllLabel = selectAllLabel,
                    inputModeManager = inputModeManager,
                    quoteLabel = quoteLabel,
                    onQuote = { selection ->
                        val live = currentTarget
                        if (live == null) false
                        else
                            live.onQuote(
                                ComposerFeedbackSelection(
                                    quote = selection.quote,
                                    source = live.source,
                                ),
                                currentOnAccepted,
                            )
                    },
                )
            }
        }
    }
}

@Composable
internal fun rememberArtifactPdfSelectionQuoteAction(
    quoteTarget: ArtifactQuoteTarget?,
    onAccepted: () -> Unit,
): PdfSelectionQuoteAction? {
    val currentTarget by rememberUpdatedState(quoteTarget)
    val currentOnAccepted by rememberUpdatedState(onAccepted)
    if (quoteTarget == null) return null
    val quoteLabel = stringResource(ConversationR.string.conversation_selection_quote)
    return remember(quoteLabel) {
        PdfSelectionQuoteAction(
            label = quoteLabel,
            canQuote = { raw -> currentTarget != null && raw.trimWebWhitespace().isNotEmpty() },
            onQuote = { raw ->
                val quote = raw.trimWebWhitespace()
                val live = currentTarget
                if (quote.isEmpty() || live == null) {
                    false
                } else {
                    live.onQuote(
                        ComposerFeedbackSelection(quote = quote, source = live.source),
                        currentOnAccepted,
                    )
                }
            },
        )
    }
}
