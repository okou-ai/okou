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
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.FullCodePage
import ai.okou.android.chat.LocalConversationMermaidRenderer
import ai.okou.android.chat.MermaidDiagramVisit
import ai.okou.android.chat.rememberFullCodePageState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import okio.ByteString

internal fun ArtifactService.parseArtifact(link: ConversationLink.Web): MessageArtifact? =
    if (link.hasParentTraversal) null else parseArtifact(link.url.toString())

internal fun ArtifactCatalogModel.parseArtifact(link: ConversationLink.Web): MessageArtifact? =
    service.parseArtifact(link)

internal fun ArtifactCatalogModel.parseArtifactLink(link: ConversationLink.Web): String? =
    service.parseArtifact(link)?.previewLink

internal data class ChatArtifactDocumentActions(
    val media: ChatArtifactActions,
    val links: ConversationLinkActions,
    val code: ConversationCodeActions,
) : ArtifactDocumentActions {
    override val restoring: Boolean
        get() = media.restoreKey != null || code.returning != null

    override fun withReplyFallback(
        requestTitleFocus: () -> Boolean,
    ): ArtifactDocumentActions =
        copy(
            media =
                media.copy(
                    restoreReply = {
                        if (requestTitleFocus()) {
                            media.restored()
                            code.returning?.let(code.restored)
                        }
                    },
                ),
        )
}

internal data class ArtifactChatSourceRequest(
    val chat: ConversationLink.Chat,
    val origin: ArtifactDocumentChatOrigin,
)

private data object RootDocumentPage

private fun ArtifactDocumentOverlay?.usesImageTransition(): Boolean =
    when (this) {
        is ArtifactDocumentOverlay.Diagram -> !initiallyExpanded
        is ArtifactDocumentOverlay.Visit -> visit.opensImage && !initiallyExpanded
        is ArtifactDocumentOverlay.FullCode,
        null -> false
    }

/**
 * Overlay host for single-level document readers/viewers and recursive ZIP entry stacks above one
 * artifact preview.
 */
@Composable
internal fun ArtifactDocumentHost(
    model: ArtifactCatalogModel,
    wide: Boolean,
    quoteHandler: ArtifactQuoteHandler? = null,
    root: @Composable () -> Unit,
) {
    val interactive = LocalDestinationInteractive.current
    val overlay = retainLivePageContent(interactive, model.previewStore.documentOverlay)
    val zipStack = retainLivePageContent(interactive, model.previewStore.zipEntryStack)
    val sqliteOverlay = retainLivePageContent(interactive, model.previewStore.sqliteTableOverlay)
    val backStack: List<Any> = buildList {
        add(RootDocumentPage)
        if (overlay != null) add(overlay)
        addAll(zipStack)
        if (sqliteOverlay != null) add(sqliteOverlay)
    }
    val rootReading = rememberArtifactPageHolder()
    val zipFindStores = remember { mutableMapOf<Long, PreviewFindStore>() }
    LaunchedEffect(zipStack) {
        val activeIds = zipStack.mapTo(mutableSetOf()) { it.overlayId }
        zipFindStores.keys.retainAll(activeIds)
    }
    val topZip = zipStack.lastOrNull()
    val backHandler: (() -> Unit)? =
        when {
            sqliteOverlay != null -> ({ model.previewStore.popSqliteTableOverlay(sqliteOverlay) })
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
                is SqliteTableOverlay -> "sqlite:${page.overlayId}"
                else -> RootDocumentPage
            }
        },
        onBack = backHandler,
        pauseOnDrag = true,
        transition = { from, to, stackDirection ->
            val direction =
                stackDirection
                    ?: WorkspacePageDirection.Push.takeIf {
                        from is ArtifactDocumentOverlay && to is ArtifactDocumentOverlay
                    }
                    ?: return@OkouNavDisplay null
            val image =
                if (direction == WorkspacePageDirection.Push) {
                    when (to) {
                        is ArtifactDocumentOverlay -> to.usesImageTransition()
                        is ZipEntryOverlay -> to.usesImageTransition(settled = false)
                        else -> false
                    }
                } else {
                    when (from) {
                        is ArtifactDocumentOverlay -> from.usesImageTransition()
                        is ZipEntryOverlay -> from.usesImageTransition(settled = true)
                        else -> false
                    }
                }
            artifactPreviewTransition(direction, image)
        },
    ) { entry ->
        if (entry is SqliteTableOverlay) {
            val preview by
                remember(model, entry.openerArtifactId) {
                        model.observePreview(entry.openerArtifactId)
                    }
                    .collectAsStateWithLifecycle()
            val liveCanExport =
                entry.canExport &&
                    preview?.let {
                        !it.problem.isImageUnavailable &&
                            it.access?.previewOnly != true &&
                            it.access?.save != null
                    } != false
            SqliteTableDetailScreen(
                overlay = entry,
                wide = wide,
                onBack = { model.previewStore.popSqliteTableOverlay(entry) },
                canExport = liveCanExport,
            )
            return@OkouNavDisplay
        }
        if (entry is ZipEntryOverlay) {
            val preview by
                remember(model, entry.openerArtifactId) {
                        model.observePreview(entry.openerArtifactId)
                    }
                    .collectAsStateWithLifecycle()
            val latestPreview by rememberUpdatedState(preview)
            val effectivePreviewOnly =
                entry.previewOnly ||
                    preview?.access?.previewOnly == true ||
                    preview?.access?.save == null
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
                onOpenSqliteObject = { name, file, schemaObject, canExport, expanded ->
                    model.previewStore.openZipSqliteTableOverlay(
                        parent = entry,
                        databaseName = name,
                        databaseFile = file,
                        schemaObject = schemaObject,
                        canExport = canExport,
                        initiallyExpanded = expanded,
                    )
                },
                returnFocus = model.previewStore.zipReturnFocus,
                onConsumeReturnFocus = model.previewStore::consumeZipReturnFocus,
                sqliteReturnFocus = model.previewStore.sqliteReturnFocus,
                onConsumeSqliteReturnFocus = model.previewStore::consumeSqliteReturnFocus,
                canExportArchive = {
                    val live = latestPreview
                    live != null &&
                        !live.problem.isImageUnavailable &&
                        live.access?.previewOnly != true &&
                        live.access?.save != null
                },
                isCurrentOverlay = {
                    model.previewStore.zipEntryStack.lastOrNull() === entry &&
                        model.previewStore.sqliteTableOverlay == null
                },
                findStore =
                    if (zipStack.any { it.overlayId == entry.overlayId }) {
                        zipFindStores.getOrPut(entry.overlayId) { PreviewFindStore() }
                    } else null,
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
                val diagram = entry.diagram as? MermaidDiagramVisit
                if (diagram != null) {
                    ChatDiagramViewer(
                        diagram,
                        entry.description,
                        wide,
                        close,
                        current = { model.previewStore.documentOverlay === entry },
                        initiallyExpanded = entry.initiallyExpanded,
                    )
                }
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
                    quoteHandler = quoteHandler,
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
): ChatArtifactDocumentActions {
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
                    it.codeReturn != null
            }
            ?.codeReturn
            ?.let {
                ConversationCodeVisit(
                    it.artifactId,
                    it.target,
                    anchor = null,
                    previewOffsetPx = it.previewOffsetPx,
                )
            }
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
            failure(ArtifactsR.string.artifact_link_unavailable)
        }
    }
    fun openArtifact(item: MessageArtifact, focus: String) {
        if (!latestInteractive) return
        val destination = item.previewLink
        if (destination == id) {
            failure(ArtifactsR.string.artifact_link_unavailable)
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
            failure(ArtifactsR.string.artifact_link_unavailable)
        }
    }
    fun artifact(link: String, focus: String) {
        if (!latestInteractive) return
        val item = model.parseArtifact(link)
        if (item == null) {
            failure(ArtifactsR.string.artifact_link_unavailable)
            return
        }
        openArtifact(item, focus)
    }
    val sourceAction = onSource.takeIf { allowDocumentOverlay }
    return ChatArtifactDocumentActions(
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
                        if (!openMailLink(context, link.uri))
                            failure(UiR.string.mail_app_unavailable)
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
            restored = { visit ->
                model.previewStore.finishDocumentCodeReturn(
                    ArtifactDocumentCodeReturn(visit.threadId, visit.target, visit.previewOffsetPx),
                )
            },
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
