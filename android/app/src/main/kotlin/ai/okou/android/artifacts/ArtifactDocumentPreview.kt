package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouNavDisplay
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
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.rememberDestinationResumed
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
    val initiallyExpanded: Boolean
    val openingFocus: String?
        get() = null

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
)

internal data class ArtifactDocumentChatOrigin(
    val artifactId: String,
    val revision: ByteString? = null,
    val openingFocus: String? = null,
)

internal data class ArtifactChatSourceRequest(
    val chat: ConversationLink.Chat,
    val origin: ArtifactDocumentChatOrigin,
)

internal data class ArtifactChatReturn(
    val artifactId: String,
    val revision: ByteString? = null,
    val openingFocus: String? = null,
    val chatUnavailable: Boolean = false,
) {
    fun isStale(
        markdownRevision: ByteString?,
        hasContent: Boolean,
        unavailable: Boolean,
    ): Boolean = unavailable || (revision != null && hasContent && revision != markdownRevision)

    fun hasPendingFocus(
        id: String,
        markdownRevision: ByteString?,
        hasContent: Boolean,
        unavailable: Boolean,
    ): Boolean =
        artifactId == id &&
            openingFocus != null &&
            !isStale(markdownRevision, hasContent, unavailable)
}

internal interface ArtifactChatReturnChannel {
    val pending: ArtifactChatReturn?

    fun consumeFocus(returning: ArtifactChatReturn?)

    fun consumeUnavailable(artifactId: String)

    fun clearSourceChat(artifactId: String)

    fun clearOnOverlayOpen()

    fun onArtifactSelected(artifactId: String?)

    fun reconcile(
        artifactId: String,
        markdownRevision: ByteString?,
        hasContent: Boolean,
        unavailable: Boolean,
    )
}

internal fun artifactDocumentImageScope(id: String): String = "document:$id"

private data object RootDocumentPage

private fun ArtifactDocumentOverlay?.usesImageTransition(): Boolean =
    when (this) {
        is ArtifactDocumentOverlay.Diagram -> !initiallyExpanded
        is ArtifactDocumentOverlay.Visit -> visit.opensImage && !initiallyExpanded
        is ArtifactDocumentOverlay.FullCode,
        null -> false
    }

private fun ZipEntryOverlay.usesImageTransition(settled: Boolean): Boolean {
    if (initiallyExpanded) return false
    val indexInList = if (settled) settledEntryIndex else initialEntryIndex
    val entry = index.entries.getOrNull(indexInList) ?: return false
    return !entry.isEncrypted && entry.kind == ZipEntryKind.Image
}

private fun documentHostDepth(page: Any): Int =
    when (page) {
        RootDocumentPage -> 0
        is ArtifactDocumentOverlay -> 1
        is ZipEntryOverlay -> 2 + page.depth
        else -> 0
    }

/**
 * Overlay host for single-level document readers/viewers and recursive ZIP entry stacks above one
 * artifact preview.
 */
@Composable
internal fun ArtifactDocumentHost(
    model: ArtifactCatalogModel,
    wide: Boolean,
    root: @Composable () -> Unit,
) {
    val interactive = LocalDestinationInteractive.current
    val overlay = retainLivePageContent(interactive, model.previewStore.documentOverlay)
    val zipStack = retainLivePageContent(interactive, model.previewStore.zipEntryStack)
    val backStack: List<Any> = buildList {
        add(RootDocumentPage)
        if (overlay != null) add(overlay)
        addAll(zipStack)
    }
    val rootReading = rememberArtifactPageHolder()
    val topZip = zipStack.lastOrNull()
    val backHandler: (() -> Unit)? =
        when {
            topZip != null -> ({ model.previewStore.popZipOverlay(topZip) })
            overlay != null -> ({ model.previewStore.closeDocumentOverlay(overlay) })
            else -> null
        }
    OkouNavDisplay(
        backStack = backStack,
        modifier = Modifier.fillMaxSize(),
        contentKey = { page ->
            when (page) {
                is ArtifactDocumentOverlay -> "doc:${page.overlayId}"
                is ZipEntryOverlay -> "zip:${page.overlayId}"
                else -> RootDocumentPage
            }
        },
        onBack = backHandler,
        pauseOnDrag = true,
        transition = { from, to ->
            val fromDepth = documentHostDepth(from)
            val toDepth = documentHostDepth(to)
            when {
                toDepth > fromDepth ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Push,
                        when (to) {
                            is ArtifactDocumentOverlay -> to.usesImageTransition()
                            is ZipEntryOverlay -> to.usesImageTransition(settled = false)
                            else -> false
                        },
                    )
                toDepth < fromDepth ->
                    artifactPreviewTransition(
                        WorkspacePageDirection.Pop,
                        when (from) {
                            is ArtifactDocumentOverlay -> from.usesImageTransition()
                            is ZipEntryOverlay -> from.usesImageTransition(settled = true)
                            else -> false
                        },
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
        if (entry is ZipEntryOverlay) {
            val preview by
                remember(model, entry.openerArtifactId) {
                        model.observePreview(entry.openerArtifactId)
                    }
                    .collectAsStateWithLifecycle()
            val latestPreview by rememberUpdatedState(preview)
            val effectivePreviewOnly = entry.previewOnly || preview?.access?.previewOnly == true
            ZipEntrySequenceScreen(
                overlay = entry,
                wide = wide,
                previewOnly = effectivePreviewOnly,
                onBack = { model.previewStore.popZipOverlay(entry) },
                onOpenNestedZip = { name, file, index, entryIndex, expanded ->
                    model.previewStore.pushNestedZipOverlay(
                        parent = entry,
                        archiveName = name,
                        archiveFile = file,
                        index = index,
                        entryIndex = entryIndex,
                        initiallyExpanded = expanded,
                    )
                },
                returnFocus = model.previewStore.zipReturnFocus,
                onConsumeReturnFocus = model.previewStore::consumeZipReturnFocus,
                canExportArchive = {
                    val live = latestPreview
                    live != null &&
                        !live.problem.isImageUnavailable &&
                        live.access?.previewOnly != true
                },
            )
            return@OkouNavDisplay
        }
        if (entry !is ArtifactDocumentOverlay) {
            rootReading.SaveableStateProvider("root") { root() }
            return@OkouNavDisplay
        }
        val close = { model.previewStore.closeDocumentOverlay(entry) }
        when (entry) {
            is ArtifactDocumentOverlay.FullCode -> {
                val preview by
                    remember(model, entry.openerArtifactId) {
                            model.observePreview(entry.openerArtifactId)
                        }
                        .collectAsStateWithLifecycle()
                val current = preview
                val document = (current?.content as? ArtifactContent.Text)?.markdown
                val code = document?.codeAt(entry.target)
                val source =
                    if (
                        current?.content == null ||
                            current.problem.isImageUnavailable ||
                            document?.revision != entry.openerRevision
                    ) {
                        null
                    } else retainLivePageContent(LocalDestinationInteractive.current, code)
                DocumentCodePage(source, wide, entry.initiallyExpanded, close)
            }
            is ArtifactDocumentOverlay.Diagram -> {
                ChatDiagramViewer(
                    entry.diagram,
                    entry.description,
                    wide,
                    close,
                    current = { model.previewStore.documentOverlay === entry },
                    initiallyExpanded = entry.initiallyExpanded,
                )
            }
            is ArtifactDocumentOverlay.Visit -> {
                val pageState = rememberArtifactPageState()
                ArtifactPreviewSequence(
                    model = model,
                    visit = entry.visit,
                    wide = wide,
                    onBack = close,
                    backLabel = R.string.artifact_return_preview,
                    page = pageState,
                    saveLauncher = rememberArtifactSaveLauncher(model, pageState),
                    initiallyExpanded = entry.initiallyExpanded,
                    allowDocumentOverlay = false,
                    onReplaceDocumentVisit = { nextVisit, expanded ->
                        model.previewStore.replaceDocumentOverlayVisit(entry, nextVisit, expanded)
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
    onSource: ((ArtifactChatSourceRequest) -> Unit)?,
    active: Boolean,
    allowDocumentOverlay: Boolean = true,
    onReplaceDocumentVisit: ((ArtifactPreviewVisit, Boolean) -> Boolean)? = null,
    chatReturn: ArtifactChatReturnChannel? = null,
): ArtifactDocumentActions {
    val context = LocalContext.current
    val sharedMermaid = LocalConversationMermaidRenderer.current
    val mermaid =
        sharedMermaid
            ?: remember(context.applicationContext) {
                ConversationMermaidRenderer(context.applicationContext)
            }
    val interactive = active && LocalDestinationInteractive.current
    val resumed = active && rememberDestinationResumed()
    val latestInteractive by rememberUpdatedState(interactive)
    val latestExpanded by rememberUpdatedState(expanded)
    val returningOverlay =
        model.previewStore.documentReturn?.takeIf {
            resumed &&
                allowDocumentOverlay &&
                it.artifactId == id &&
                it.revision == revision &&
                it.openingFocus != null
        }
    val returningChat =
        if (returningOverlay == null) {
            chatReturn?.pending?.takeIf {
                resumed &&
                    allowDocumentOverlay &&
                    it.artifactId == id &&
                    it.revision == revision &&
                    it.openingFocus != null
            }
        } else null
    val returningCode =
        model.previewStore.documentReturn
            ?.takeIf {
                resumed &&
                    allowDocumentOverlay &&
                    it.artifactId == id &&
                    it.revision == revision &&
                    it.codeVisit != null
            }
            ?.codeVisit
    fun failure(message: Int) {
        export.onLinkCopyFeedback(CopyFeedbackNotice(message, isError = true))
    }
    val restore = returningOverlay?.openingFocus ?: returningChat?.openingFocus
    val restored = {
        if (returningOverlay != null) model.previewStore.finishDocumentReturn(returningOverlay)
        else if (returningChat != null) chatReturn?.consumeFocus(returningChat)
    }
    fun open(visit: ArtifactPreviewVisit, focus: String) {
        if (!latestInteractive) return
        if (model.previewStore.openDocumentVisit(id, focus, visit, latestExpanded)) {
            chatReturn?.clearOnOverlayOpen()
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
        val visit =
            ArtifactPreviewVisit(
                null,
                listOf(entry),
                0,
                scopeTitleRes = R.string.artifact_title,
            )
        val opened =
            if (onReplaceDocumentVisit != null) {
                onReplaceDocumentVisit(visit, latestExpanded)
            } else if (allowDocumentOverlay) {
                model.previewStore.openDocumentVisit(id, focus, visit, latestExpanded)
            } else {
                false
            }
        if (opened) {
            chatReturn?.clearOnOverlayOpen()
            export.leavePreview()
        } else {
            failure(R.string.artifact_link_unavailable)
        }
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
    val sourceAction = onSource.takeIf { allowDocumentOverlay }
    return ArtifactDocumentActions(
        ChatArtifactActions(
            open = ::artifact,
            openPreview = (::open).takeIf { allowDocumentOverlay },
            openInlineImage =
                if (allowDocumentOverlay) {
                    { _, focus ->
                        if (
                            latestInteractive &&
                                model.previewStore.openDocumentImages(id, focus, latestExpanded)
                        ) {
                            chatReturn?.clearOnOverlayOpen()
                            export.leavePreview()
                        }
                    }
                } else null,
            openInlineVideo =
                if (allowDocumentOverlay) {
                    { _, focus ->
                        if (
                            latestInteractive &&
                                model.previewStore.openDocumentImages(
                                    id,
                                    focus,
                                    latestExpanded,
                                    autoPlay = true,
                                )
                        ) {
                            chatReturn?.clearOnOverlayOpen()
                            export.leavePreview()
                        }
                    }
                } else null,
            canOpenInlineMedia = allowDocumentOverlay,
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
                            sourceAction != null &&
                                threads.any { it.id == link.threadId && it.hidden != true }
                        ) {
                            model.previewStore.clearDocumentReturn()
                            export.leavePreview()
                            sourceAction(
                                ArtifactChatSourceRequest(
                                    link,
                                    ArtifactDocumentChatOrigin(id, revision, focus),
                                ),
                            )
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
            open =
                if (allowDocumentOverlay) {
                    { target, offset ->
                        if (
                            latestInteractive &&
                                model.previewStore.openDocumentFullCode(
                                    id,
                                    target,
                                    offset,
                                    latestExpanded,
                                )
                        ) {
                            chatReturn?.clearOnOverlayOpen()
                            export.leavePreview()
                        }
                    }
                } else null,
            returning = returningCode,
            restored = { visit -> model.previewStore.finishDocumentCodeReturn(visit) },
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
    val state = rememberFullCodePageState(source)
    ImageViewerSurface(
        wide,
        expanded,
        { expanded = it },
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
