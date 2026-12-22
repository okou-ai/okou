package ai.okou.android.artifacts

import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.MermaidDiagramVisit
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.visibleChat
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect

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
    val diagram = entry?.diagram as? MermaidDiagramVisit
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
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(model, visit) {
            model.setActive(true, showCatalog = false)
            onPauseOrDispose { model.setActive(false) }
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
    initiallyExpanded: Boolean = false,
    allowDocumentOverlay: Boolean = true,
    onReplaceDocumentVisit: ((ArtifactPreviewVisit, Boolean) -> Boolean)? = null,
    chatReturn: ArtifactChatReturnChannel? = null,
    standalone: StandalonePreviewOptions? = null,
    quoteHandler: ArtifactQuoteHandler? = null,
    forwardQuoteToDocumentOverlay: Boolean = false,
) {
    val findStore = remember(visit) { PreviewFindStore() }
    val sourceAction = onSource.takeIf { allowDocumentOverlay }
    val content: @Composable () -> Unit = {
        ArtifactPreviewPages(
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
            onSource =
                sourceAction?.let { open ->
                    { id, origin ->
                        open(ArtifactChatSourceRequest(ConversationLink.Chat(id, null), origin))
                    }
                },
            unavailableChatLabel = R.string.conversation_link_unavailable,
            scopeTitle = scopeTitle ?: visit.scopeTitleRes?.let { stringResource(it) },
            initiallyExpanded = initiallyExpanded,
            allowDocumentOverlay = allowDocumentOverlay,
            chatReturn = chatReturn,
            standalone = standalone,
            findStore = findStore,
            documentActions = { id, revision, expanded, export, active ->
                rememberDocumentActions(
                    model = model,
                    id = id,
                    revision = revision,
                    expanded = expanded,
                    export = export,
                    threads = threads,
                    onSource = sourceAction,
                    active = active,
                    allowDocumentOverlay = allowDocumentOverlay,
                    onReplaceDocumentVisit = onReplaceDocumentVisit,
                    chatReturn = chatReturn.takeIf { allowDocumentOverlay },
                )
            },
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
    if (allowDocumentOverlay && (standalone != null || visit.canHostDocumentOverlay)) {
        ArtifactDocumentHost(
            model = model,
            wide = wide,
            quoteHandler = quoteHandler.takeIf { forwardQuoteToDocumentOverlay },
            root = content,
        )
    } else {
        content()
    }
}
