package ai.okou.android.artifacts

import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.chat.ChatResourceOrigin
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.displayName
import ai.okou.android.chat.sourceLink
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.state.rememberArtifactPageState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
internal fun ChatArtifactLinkPreview(
    model: ArtifactCatalogModel,
    link: String,
    wide: Boolean,
    onClose: () -> Unit,
    threadId: String? = null,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ArtifactChatSourceRequest) -> Unit)? = null,
    scopeTitle: String? = null,
    handleSystemBack: Boolean = true,
    chatReturn: ArtifactChatReturnChannel? = null,
    quoteHandler: ArtifactQuoteHandler? = null,
) {
    val resolvedScopeTitle =
        scopeTitle
            ?: stringResource(
                when {
                    parsePreviewTarget(link) is PreviewTarget.ChatAttachment ->
                        R.string.chat_attachments
                    threadId != null -> R.string.artifact_scope_reply_content
                    else -> ArtifactsR.string.artifact_title
                },
            )
    val initialMode =
        remember(model, link, threadId) {
            model.knownArtifactKind(link, threadId)?.previewMode() ?: ArtifactPreviewMode.Standard
        }
    val page = rememberArtifactPageState { id ->
        model.observePreview(id).value?.info?.item?.kind
    }
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(model, link, threadId) {
            model.select(link, sourceChatId = threadId)
            model.setActive(true, showCatalog = false)
            onPauseOrDispose { model.setActive(false) }
        }
    }
    LiveDestinationBackHandler(enabled = handleSystemBack, onBack = onClose)
    Column(Modifier.fillMaxSize()) {
        ArtifactSelectionPreview(
            model,
            page = page,
            selectedId = link,
            wide = wide,
            saveLauncher = saveLauncher,
            onBack = onClose,
            backLabel = UiR.string.okou_back,
            threads = threads,
            onSource = onSource,
            scopeTitle = resolvedScopeTitle,
            openingMode = initialMode,
            chatReturn = chatReturn,
            quoteHandler = quoteHandler,
            forwardQuoteToDocumentOverlay = quoteHandler != null,
        )
    }
}

@Composable
internal fun ChatArtifactResources(
    model: ArtifactCatalogModel,
    threadId: String,
    wide: Boolean,
    onClose: () -> Unit,
    history: ConversationUiState,
    resourceFocusKey: String?,
    availableRelatedChats: Map<String, String?>,
    threads: List<ConfirmedChat>,
    onSource: (ArtifactChatSourceRequest) -> Unit,
    onResourceFocusTaken: () -> Unit,
    onOpenLink: (ConversationLink, String) -> Unit,
    onOpenWorkflow: ((String, String) -> Unit)?,
    handleRootBack: Boolean = true,
    chatReturn: ArtifactChatReturnChannel? = null,
    retainedPreviewVisit: ArtifactPreviewVisit? = null,
    quoteHandler: ArtifactQuoteHandler? = null,
) {
    val page = rememberArtifactPageState { id ->
        model.observePreview(id).value?.info?.item?.kind
    }
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    ChatResourcesScreen(
        model = model,
        page = page,
        threadId = threadId,
        wide = wide,
        onClose = onClose,
        history = history.resourceHistory(onOpenWorkflow),
        resourceFocusKey = resourceFocusKey,
        availableRelatedChats = availableRelatedChats,
        onResourceFocusTaken = onResourceFocusTaken,
        onOpenLink = onOpenLink,
        handleRootBack = handleRootBack,
        chatReturn = chatReturn,
        retainedPreviewVisit = retainedPreviewVisit,
    ) { id, openingMode, back ->
        ArtifactSelectionPreview(
            model,
            page = page,
            selectedId = id,
            wide = wide,
            saveLauncher = saveLauncher,
            onBack = back,
            backLabel = ArtifactsR.string.chat_resources_back,
            threads = threads,
            onSource = onSource,
            scopeTitle = stringResource(ArtifactsR.string.chat_resources),
            openingMode = openingMode,
            chatReturn = chatReturn,
            retainedPreviewVisit = retainedPreviewVisit,
            quoteHandler = quoteHandler,
            forwardQuoteToDocumentOverlay = quoteHandler != null,
        )
    }
}

@Composable
private fun ConversationUiState.resourceHistory(
    onOpenWorkflow: ((String, String) -> Unit)?,
): ChatResourceHistory {
    val status =
        when {
            phase == HistoryPhase.Missing -> ChatResourceHistory.Status.Missing
            phase == HistoryPhase.Failed -> ChatResourceHistory.Status.Failed
            transcript == null -> ChatResourceHistory.Status.Pending
            phase == HistoryPhase.Loading && refreshStartedStale ->
                ChatResourceHistory.Status.SyncingStale
            else -> ChatResourceHistory.Status.Available
        }
    val references = transcript?.resources ?: return ChatResourceHistory(status, null)
    val origin = references.origin
    val external = origin as? ChatResourceOrigin.External
    val title = external?.displayName()
    val resources =
        ChatResourceHistory.References(
            external =
                if (external != null && title != null) {
                    ChatResourceHistory.External(
                        title = title,
                        icon =
                            if (external.kind == "mcp") R.drawable.ic_extension
                            else UiR.drawable.okou_ic_chat_bubble,
                        link = remember(external) { external.sourceLink() },
                    )
                } else null,
            forwarded = (origin as? ChatResourceOrigin.Forwarded)?.link(),
            workflows =
                onOpenWorkflow?.let { open ->
                    ChatResourceHistory.Workflows(
                        ids = references.workflowIds,
                        fallbackTitle = WorkflowsR.string.workspace_workflows,
                        subtitle = WorkflowsR.string.workflow_automations,
                        open = open,
                    )
                },
        )
    return ChatResourceHistory(status, resources)
}
