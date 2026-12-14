package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.InteractiveLifecycleStartEffect
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LivePageHost
import ai.okou.android.LivePredictiveBackSpec
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationCodeSource
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.FullCodePage
import ai.okou.android.chat.LocalConversationMermaidRenderer
import ai.okou.android.chat.MermaidDiagramVisit
import ai.okou.android.chat.rememberFullCodePageState
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.state.rememberImageViewerExpanded
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.atomic.AtomicLong
import okio.ByteString

private val nextDocumentOverlayNumber = AtomicLong(1L)

internal data class ArtifactDocumentActions(
    val media: ChatArtifactActions,
    val links: ConversationLinkActions,
    val code: ConversationCodeActions,
) {
    val restoring: Boolean
        get() = media.restoreKey != null || code.returning != null
}

internal sealed interface ArtifactDocumentOverlay {
    val overlayId: Long
    val openerArtifactId: String
    val openerRevision: ByteString
    val openingFocus: String
    val initiallyExpanded: Boolean

    data class Visit(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val visit: ArtifactPreviewVisit,
        override val initiallyExpanded: Boolean,
        override val overlayId: Long = nextDocumentOverlayNumber.getAndIncrement(),
    ) : ArtifactDocumentOverlay

    data class Diagram(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val diagram: MermaidDiagramVisit,
        val description: String,
        override val initiallyExpanded: Boolean,
        override val overlayId: Long = nextDocumentOverlayNumber.getAndIncrement(),
    ) : ArtifactDocumentOverlay

    data class FullCode(
        override val openerArtifactId: String,
        override val openerRevision: ByteString,
        override val openingFocus: String,
        val target: ConversationCodeTarget,
        val previewOffsetPx: Int,
        override val initiallyExpanded: Boolean,
        override val overlayId: Long = nextDocumentOverlayNumber.getAndIncrement(),
    ) : ArtifactDocumentOverlay
}

internal data class ArtifactDocumentReturn(
    val artifactId: String,
    val revision: ByteString? = null,
    val openingFocus: String? = null,
    val codeVisit: ConversationCodeVisit? = null,
    val fromSourceButton: Boolean = false,
    val inOverlay: Boolean = false,
    val chatUnavailable: Boolean = false,
)

internal fun artifactDocumentImageScope(id: String): String = "document:$id"

private data object RootDocumentPage

private fun ArtifactDocumentOverlay?.usesImageTransition(): Boolean =
    when (this) {
        is ArtifactDocumentOverlay.Diagram -> !initiallyExpanded
        is ArtifactDocumentOverlay.Visit -> visit.opensImage && !initiallyExpanded
        is ArtifactDocumentOverlay.FullCode,
        null -> false
    }

/**
 * Single-level overlay host for readers, viewers and linked artifacts above one document preview.
 */
@Composable
internal fun ArtifactDocumentHost(
    model: ArtifactCatalogModel,
    wide: Boolean,
    threads: List<ConfirmedChat>,
    onSource: ((ConversationLink.Chat) -> Unit)?,
    returnOwner: ArtifactCatalogModel = model,
    root: @Composable () -> Unit,
) {
    val interactive = LocalDestinationInteractive.current
    val overlay = retainLivePageContent(interactive, model.documentOverlay)
    val destination: Any = overlay ?: RootDocumentPage
    val rootReading = rememberArtifactPageHolder()
    LivePageHost(
        destination,
        currentWindowSizeDp(),
        Modifier.fillMaxSize(),
        contentKey = { page ->
            if (page is ArtifactDocumentOverlay) page.overlayId else RootDocumentPage
        },
        pauseOnDrag = true,
        predictiveBack =
            if (overlay != null) {
                LivePredictiveBackSpec<Any>(RootDocumentPage) {
                    model.closeDocumentOverlay(overlay)
                }
            } else null,
        transition = { from, to ->
            when {
                from == RootDocumentPage && to is ArtifactDocumentOverlay ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Push,
                        to.usesImageTransition(),
                    )
                from is ArtifactDocumentOverlay && to == RootDocumentPage ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Pop,
                        from.usesImageTransition(),
                    )
                from is ArtifactDocumentOverlay && to is ArtifactDocumentOverlay ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Push,
                        to.usesImageTransition(),
                    )
                else -> null
            }
        },
    ) { entry ->
        if (entry !is ArtifactDocumentOverlay) {
            rootReading.SaveableStateProvider("root") { root() }
            return@LivePageHost
        }
        val close = { model.closeDocumentOverlay(entry) }
        when (entry) {
            is ArtifactDocumentOverlay.FullCode -> {
                val state by model.state.collectAsStateWithLifecycle()
                val preview = state.preview(entry.openerArtifactId)
                val document = (preview?.content as? ArtifactContent.Text)?.markdown
                val code = document?.codeAt(entry.target)
                val retire = code == null && preview?.problem != null
                LaunchedWhenInteractive(retire) {
                    if (retire && model.documentOverlay === entry) close()
                }
                val source = retainLivePageContent(LocalDestinationInteractive.current, code)
                DocumentCodePage(source, wide, entry.initiallyExpanded, close)
            }
            is ArtifactDocumentOverlay.Diagram -> {
                ChatDiagramViewer(
                    entry.diagram,
                    entry.description,
                    wide,
                    close,
                    current = { model.documentOverlay === entry },
                    initiallyExpanded = entry.initiallyExpanded,
                )
            }
            is ArtifactDocumentOverlay.Visit -> {
                val owner = rememberViewModelStoreOwner()
                val viewer =
                    viewModel<ArtifactCatalogModel>(
                        viewModelStoreOwner = owner,
                        key = entry.overlayId.toString(),
                    ) {
                        model.documentOverlayModel(entry.visit)
                    }
                InteractiveLifecycleStartEffect(viewer) {
                    viewer.setActive(true, showCatalog = false)
                    onStopOrDispose { viewer.setActive(false) }
                }
                val pageState = rememberArtifactPageState()
                ArtifactPreviewSequence(
                    model = viewer,
                    visit = entry.visit,
                    wide = wide,
                    onBack = close,
                    backLabel = R.string.artifact_return_preview,
                    page = pageState,
                    saveLauncher = rememberArtifactSaveLauncher(viewer, pageState),
                    threads = threads,
                    onSource = onSource,
                    initiallyExpanded = entry.initiallyExpanded,
                    returnOwner = returnOwner,
                    inOverlay = true,
                    onReplaceDocumentVisit = { nextVisit, expanded ->
                        model.replaceDocumentOverlayVisit(entry, nextVisit, expanded)
                    },
                )
            }
        }
    }
}

@Composable
internal fun rememberDocumentActions(
    model: ArtifactCatalogModel,
    id: String,
    revision: ByteString,
    expanded: Boolean,
    export: ArtifactExportControls,
    threads: List<ConfirmedChat>,
    onSource: ((ConversationLink.Chat) -> Unit)?,
    active: Boolean,
    returnOwner: ArtifactCatalogModel = model,
    inOverlay: Boolean = false,
    onReplaceDocumentVisit: ((ArtifactPreviewVisit, Boolean) -> Boolean)? = null,
): ArtifactDocumentActions {
    val context = LocalContext.current
    val sharedMermaid = LocalConversationMermaidRenderer.current
    val mermaid =
        sharedMermaid
            ?: remember(context.applicationContext) {
                ConversationMermaidRenderer(context.applicationContext)
            }
    val interactive = active && LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val latestExpanded by rememberUpdatedState(expanded)
    val localReturn =
        model.documentReturn?.takeIf {
            interactive &&
                !it.fromSourceButton &&
                !it.inOverlay &&
                it.artifactId == id &&
                it.revision == revision &&
                it.openingFocus != null
        }
    val overlayReturn =
        if (inOverlay && returnOwner !== model) {
            returnOwner.documentReturn?.takeIf {
                interactive &&
                    !it.fromSourceButton &&
                    it.inOverlay &&
                    it.artifactId == id &&
                    it.revision == revision &&
                    it.openingFocus != null
            }
        } else null
    val returning = overlayReturn ?: localReturn
    val returningOwner = if (overlayReturn != null) returnOwner else model
    val returningCode =
        model.documentReturn
            ?.takeIf {
                interactive &&
                    !it.inOverlay &&
                    it.artifactId == id &&
                    it.revision == revision &&
                    it.codeVisit != null
            }
            ?.codeVisit
    fun failure(message: Int) {
        export.onLinkCopyFeedback(CopyFeedbackNotice(message, isError = true))
    }
    val restore = returning?.openingFocus
    val restored = { returningOwner.finishDocumentReturn(returning) }
    fun open(visit: ArtifactPreviewVisit, focus: String) {
        if (!latestInteractive) return
        if (model.openDocumentVisit(id, focus, visit, latestExpanded)) {
            if (inOverlay) returnOwner.clearOverlayReturn()
            export.leavePreview()
        } else {
            failure(R.string.artifact_link_unavailable)
        }
    }
    fun openArtifact(item: MessageArtifact, focus: String) {
        if (!latestInteractive) return
        val destination = item.previewLink
        if (destination == id) {
            failure(R.string.artifact_link_unavailable)
            return
        }
        val entry = ArtifactItem(destination, item.defaultTitle, item.kind, null).previewEntry()
        val visit = ArtifactPreviewVisit(null, listOf(entry), 0)
        val opened =
            if (onReplaceDocumentVisit != null) {
                onReplaceDocumentVisit(visit, latestExpanded)
            } else {
                model.openDocumentVisit(id, focus, visit, latestExpanded)
            }
        if (opened) export.leavePreview() else failure(R.string.artifact_link_unavailable)
    }
    fun artifact(link: String, focus: String) {
        if (!latestInteractive) return
        val item = model.parseArtifact(link)
        if (item == null) {
            failure(R.string.artifact_link_unavailable)
            return
        }
        openArtifact(item, focus)
    }
    return ArtifactDocumentActions(
        ChatArtifactActions(
            open = ::artifact,
            openPreview = ::open,
            openInlineImage = { _, focus ->
                if (latestInteractive && model.openDocumentImages(id, focus, latestExpanded)) {
                    if (inOverlay) returnOwner.clearOverlayReturn()
                    export.leavePreview()
                }
            },
            openInlineVideo = { _, focus ->
                if (
                    latestInteractive &&
                        model.openDocumentImages(id, focus, latestExpanded, autoPlay = true)
                ) {
                    if (inOverlay) returnOwner.clearOverlayReturn()
                    export.leavePreview()
                }
            },
            restoreKey = restore,
            restored = restored,
            images = model.inlineImages,
            threadId = artifactDocumentImageScope(id),
        ),
        ConversationLinkActions(
            open = { link, focus ->
                if (!latestInteractive) return@ConversationLinkActions
                when (link) {
                    is ConversationLink.Web -> {
                        val destination = model.parseArtifact(link)
                        if (destination != null) openArtifact(destination, focus)
                        else if (!openWebLink(context, link.url)) export.onBrowserLaunchFailure()
                    }
                    is ConversationLink.Chat -> {
                        if (
                            onSource != null &&
                                threads.any { it.id == link.threadId && it.hidden != true } &&
                                returnOwner.openDocumentChat(id, revision, focus, inOverlay)
                        ) {
                            export.leavePreview()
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
                if (
                    latestInteractive &&
                        model.openDocumentFullCode(id, target, offset, latestExpanded)
                ) {
                    if (inOverlay) returnOwner.clearOverlayReturn()
                    export.leavePreview()
                }
            },
            returning = returningCode,
            restored = { visit -> model.finishDocumentCodeReturn(visit) },
            feedback = export.onLinkCopyFeedback,
            mermaid = mermaid,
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
        Box(modifier.fillMaxSize()) {
            FullCodePage(
                source,
                wide,
                expanded,
                back,
                expand = { expanded = !expanded },
                state = state,
            )
        }
    }
}
