package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.InteractiveLifecycleStartEffect
import ai.okou.android.LivePageHost
import ai.okou.android.LivePredictiveBackSpec
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationCodeReading
import ai.okou.android.chat.ConversationCodeSource
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.FullCodePage
import ai.okou.android.chat.rememberFullCodePageState
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.state.rememberArtifactDocumentLinkFocus
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.state.rememberImageViewerExpanded
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import okio.ByteString

internal data class ArtifactDocumentActions(
    val media: ChatArtifactActions,
    val links: ConversationLinkActions,
    val code: ConversationCodeActions,
) {
    val restoring: Boolean
        get() = media.restoreKey != null || code.returning != null
}

internal data class ArtifactDocumentPreview(
    val artifactId: String,
    val revision: ByteString,
    val openingFocus: String,
    val visit: ArtifactPreviewVisit?,
)

/** A chat detour can dispose the viewer at any depth. The visit owns its next step. */
internal class ArtifactDocumentNavigation {
    var preview by mutableStateOf<ArtifactDocumentPreview?>(null)
        private set

    fun open(step: ArtifactDocumentPreview) {
        preview = step
    }

    fun close(opened: ArtifactDocumentPreview) {
        if (preview === opened) preview = opened.copy(visit = null)
    }

    fun restored(returning: ArtifactDocumentPreview?) {
        if (preview === returning) clear()
    }

    fun clear() {
        preview = null
    }
}

internal fun artifactDocumentImageScope(id: String): String = "document:$id"

private data object DocumentPage

/** Keep the document's reading position while a reader or viewer owns the pane. */
@Composable
internal fun ArtifactDocumentLayers(
    model: ArtifactCatalogModel,
    preview: ArtifactPreviewState?,
    wide: Boolean,
    expanded: Boolean,
    export: ArtifactExportControls,
    threads: List<ConfirmedChat>,
    onSource: ((ConversationLink.Chat) -> Unit)?,
    content: @Composable (ArtifactDocumentActions?) -> Unit,
) {
    val text = preview?.content as? ArtifactContent.Text
    val document = text?.markdown
    val documentId = preview?.id?.takeIf { document != null }
    val interactive = LocalDestinationInteractive.current
    if (interactive && documentId != null && document?.hasInlineMedia == true) {
        key(model, documentId) {
            LifecycleEventEffect(Lifecycle.Event.ON_START) {
                model.inlineImages.revisit(artifactDocumentImageScope(documentId))
            }
        }
    }
    val context = LocalContext.current
    val code =
        if (document != null)
            remember(documentId, text.text) {
                ConversationCodeReading(
                    mutableStateOf(null),
                    ConversationMermaidRenderer(context.applicationContext),
                )
            }
        else null
    val navigation = model.documentNavigation
    val open =
        navigation.preview?.takeIf {
            it.artifactId == documentId && it.revision == document?.revision
        }
    val visit = open?.visit
    val target = code?.visit?.target
    val destination = visit ?: target ?: DocumentPage
    val back = {
        if (target != null) code.close() else if (open != null) navigation.close(open)
    }
    val reading = rememberArtifactPageHolder()
    LivePageHost(
        destination,
        currentWindowSizeDp(),
        Modifier.fillMaxSize(),
        pauseOnDrag = true,
        predictiveBack =
            if (destination != DocumentPage) LivePredictiveBackSpec<Any>(DocumentPage, back)
            else null,
        transition = { from, to ->
            when {
                from == DocumentPage ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Push,
                        to is ArtifactPreviewVisit && to.opensImage && !expanded,
                    )
                to == DocumentPage ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Pop,
                        from is ArtifactPreviewVisit && from.opensImage && !expanded,
                    )
                else -> null
            }
        },
    ) { page ->
        if (page != DocumentPage && document == null) return@LivePageHost
        val entry = (page as? ArtifactPreviewVisit)?.entries?.singleOrNull()
        if (page is ConversationCodeTarget) {
            DocumentCodePage(document?.codeAt(page), wide, expanded, back)
        } else if (entry?.diagram != null) {
            ChatDiagramViewer(
                entry.diagram,
                entry.description,
                wide,
                back,
                current = { navigation.preview?.visit === page },
                initiallyExpanded = expanded,
            )
        } else if (page is ArtifactPreviewVisit) {
            val owner = rememberViewModelStoreOwner()
            val viewer =
                viewModel<ArtifactCatalogModel>(viewModelStoreOwner = owner) {
                    model.documentViewerModel(page)
                }
            InteractiveLifecycleStartEffect(viewer) {
                viewer.setActive(true, showCatalog = false)
                onStopOrDispose { viewer.setActive(false) }
            }
            val state = rememberArtifactPageState()
            ArtifactPreviewSequence(
                viewer,
                page,
                wide,
                back,
                R.string.artifact_return_preview,
                state,
                rememberArtifactSaveLauncher(viewer, state),
                threads,
                onSource,
                initiallyExpanded = expanded,
            )
        } else {
            reading.SaveableStateProvider("artifact") {
                val actions =
                    if (documentId != null && code != null)
                        rememberDocumentActions(
                            model,
                            documentId,
                            code,
                            export,
                            threads,
                            onSource,
                            open,
                        )
                    else null
                content(actions)
            }
        }
    }
}

@Composable
private fun rememberDocumentActions(
    model: ArtifactCatalogModel,
    id: String,
    code: ConversationCodeReading,
    export: ArtifactExportControls,
    threads: List<ConfirmedChat>,
    onSource: ((ConversationLink.Chat) -> Unit)?,
    returning: ArtifactDocumentPreview?,
): ArtifactDocumentActions {
    val context = LocalContext.current
    var chatFocus by rememberArtifactDocumentLinkFocus()
    val restore =
        (returning?.openingFocus ?: chatFocus).takeIf { LocalDestinationInteractive.current }
    val restored = {
        model.documentNavigation.restored(returning)
        chatFocus = null
    }
    fun open(visit: ArtifactPreviewVisit, focus: String) {
        if (model.openDocumentPreview(id, focus, visit)) export.leavePreview()
    }
    fun failure(message: Int) {
        export.onLinkCopyFeedback(CopyFeedbackNotice(message, isError = true))
    }
    fun artifact(link: String, focus: String) {
        val item = parseMessageArtifact(link)
        if (item == null || link == id) {
            failure(R.string.artifact_link_unavailable)
            return
        }
        val entry = ArtifactItem(link, item.defaultTitle, item.kind, null).previewEntry()
        open(ArtifactPreviewVisit(null, listOf(entry), 0), focus)
    }
    return ArtifactDocumentActions(
        ChatArtifactActions(
            open = ::artifact,
            openPreview = ::open,
            openInlineImage = { _, focus ->
                if (model.openDocumentImages(id, focus)) export.leavePreview()
            },
            openInlineVideo = { _, focus ->
                if (model.openDocumentImages(id, focus, autoPlay = true)) export.leavePreview()
            },
            restoreKey = restore,
            restored = restored,
            images = model.inlineImages,
            threadId = artifactDocumentImageScope(id),
        ),
        ConversationLinkActions(
            open = { link, focus ->
                when (link) {
                    is ConversationLink.Web -> {
                        val destination = model.parseArtifactLink(link)
                        if (destination != null) artifact(destination, focus)
                        else if (!openWebLink(context, link.url)) export.onBrowserLaunchFailure()
                    }
                    is ConversationLink.Chat -> {
                        if (
                            onSource != null &&
                                threads.any { it.id == link.threadId && it.hidden != true }
                        ) {
                            export.leavePreview()
                            chatFocus = focus
                            onSource(link)
                        } else failure(R.string.conversation_link_unavailable)
                    }
                    is ConversationLink.Mail ->
                        if (!openMailLink(context, link.uri)) failure(R.string.mail_app_unavailable)
                    is ConversationLink.Workflow -> failure(R.string.conversation_link_unavailable)
                }
            },
            restoreKey = restore,
            restored = restored,
        ),
        ConversationCodeActions(
            open = { target, offset ->
                export.leavePreview()
                code.open(id, target, null, offset)
            },
            returning = code.returning,
            restored = code::restored,
            feedback = export.onLinkCopyFeedback,
            mermaid = code.mermaid,
        ),
    )
}

@Composable
private fun DocumentCodePage(
    source: ConversationCodeSource?,
    wide: Boolean,
    initiallyExpanded: Boolean,
    back: () -> Unit,
) {
    var expanded by rememberImageViewerExpanded(initiallyExpanded)
    // The expanded viewer has its own Dialog composition. Keep the reader above both windows.
    val state = rememberFullCodePageState()
    ImageViewerSurface(
        wide,
        expanded,
        {
            state.beforeMove()
            expanded = it
        },
        back,
        toolbar = { _, _ -> },
    ) { modifier ->
        Box(modifier) {
            FullCodePage(source, wide, wide && expanded, back, { expanded = !expanded }, state)
        }
    }
}
