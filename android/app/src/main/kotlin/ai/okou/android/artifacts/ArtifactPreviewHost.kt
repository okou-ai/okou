package ai.okou.android.artifacts

import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.rememberReadOnlyPreviewMarkdown
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.visibleChat
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.lifecycle.compose.LifecycleStartEffect

@Composable
internal fun ChatArtifactSequence(
    model: ArtifactCatalogModel,
    visit: ArtifactPreviewVisit,
    wide: Boolean,
    onBack: () -> Unit,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ArtifactChatSourceRequest) -> Unit)? = null,
    handleSystemBack: Boolean = true,
    chatReturn: ArtifactChatReturnChannel? = null,
    quoteHandler: ArtifactQuoteHandler? = null,
) {
    LiveDestinationBackHandler(enabled = handleSystemBack, onBack = onBack)
    val entry = visit.entries.singleOrNull()
    val diagram = entry?.diagram
    if (entry != null && diagram != null) {
        key(diagram) {
            ChatDiagramViewer(
                diagram,
                entry.description,
                wide,
                onBack,
                current = {
                    model.previewVisit === visit && visit.edge != ArtifactPreviewEdge.Denied
                },
            )
        }
        return
    }
    val page = rememberArtifactPageState()
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    if (LocalDestinationInteractive.current && rememberDestinationActivated(model, visit)) {
        // A page under the finger is only paused. Letting its file go there would drop a picture to
        // its fallback in mid-pull and read it again afterwards.
        LifecycleStartEffect(model, visit) {
            model.setActive(true, showCatalog = false)
            onStopOrDispose { model.setActive(false) }
        }
    }
    ArtifactPreviewSequence(
        model,
        visit,
        wide,
        onBack,
        UiR.string.okou_back,
        page,
        saveLauncher,
        threads,
        onSource,
        chatReturn = chatReturn,
        quoteHandler = quoteHandler,
        forwardQuoteToDocumentOverlay = quoteHandler != null,
    )
}

@Composable
internal fun ArtifactPreviewSequence(
    model: ArtifactCatalogModel,
    visit: ArtifactPreviewVisit,
    wide: Boolean,
    onBack: () -> Unit,
    @StringRes backLabel: Int,
    page: ArtifactPageState,
    saveLauncher: ActivityResultLauncher<Intent>,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ArtifactChatSourceRequest) -> Unit)? = null,
    scopeTitle: String? = null,
    chatReturn: ArtifactChatReturnChannel? = null,
    standalone: StandalonePreviewOptions? = null,
    quoteHandler: ArtifactQuoteHandler? = null,
    forwardQuoteToDocumentOverlay: Boolean = false,
) {
    ArtifactDocumentHost(
        model = model,
        visit = visit,
        wide = wide,
        onBack = onBack,
        backLabel = backLabel,
        page = page,
        saveLauncher = saveLauncher,
        resolveSourceChat = { id ->
            threads.visibleChat(id)?.let { ArtifactSourceChat(it.id, it.title) }
        },
        onSource = onSource,
        unavailableChatLabel = R.string.conversation_link_unavailable,
        returnPreviewLabel = R.string.artifact_return_preview,
        scopeTitle = scopeTitle,
        chatReturn = chatReturn,
        standalone = standalone,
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
    )
}
