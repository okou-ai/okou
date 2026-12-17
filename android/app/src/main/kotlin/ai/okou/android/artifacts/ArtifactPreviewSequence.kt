package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.chat.MermaidDiagramVisit
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberReducedMotion
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.ArtifactPreviewPageHistory
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.state.rememberImageViewerExpanded
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File

internal data class ArtifactPreviewEntry(
    val source: String,
    val description: String,
    val localFile: File? = null,
    val item: ArtifactItem? = null,
    val diagram: MermaidDiagramVisit? = null,
) {
    private val knownKind: ArtifactKind?
        get() = item?.kind ?: parsePreviewTarget(source).directKind

    val isVideo: Boolean
        get() = knownKind?.isVideoKind == true

    val isPdf: Boolean
        get() = knownKind == ArtifactKind.Pdf

    val isHostedPresentation: Boolean
        get() = knownKind == ArtifactKind.Presentation

    val isImage: Boolean
        get() = knownKind == ArtifactKind.Image || (item == null && knownKind == null)

    val previewMode: ArtifactPreviewMode
        get() =
            when {
                isVideo -> ArtifactPreviewMode.Video
                isPdf -> ArtifactPreviewMode.Pdf
                isHostedPresentation -> ArtifactPreviewMode.Presentation
                isImage -> ArtifactPreviewMode.Image
                else -> ArtifactPreviewMode.Standard
            }
}

internal enum class ArtifactPreviewEdge {
    Idle,
    Loading,
    Failed,
    Denied,
}

internal class ArtifactPreviewMediaState(
    val opened: MutableState<Boolean> = mutableStateOf(false),
    val position: MutableLongState = mutableLongStateOf(0L),
)

internal class ArtifactPreviewVisit(
    val threadId: String?,
    entries: List<ArtifactPreviewEntry>,
    start: Int,
    val query: ArtifactQuery? = null,
    cursor: String? = null,
    autoPlayInitial: Boolean = false,
    @param:StringRes val scopeTitleRes: Int? = null,
) {
    private val initialIndex = start
    private var pendingAutoPlay = autoPlayInitial
    private val mediaStates = mutableMapOf<String, ArtifactPreviewMediaState>()
    private val webScrollStates = mutableMapOf<String, MutableIntState>()
    val initialLink = entries[start].source
    val opensImage = entries[start].isImage
    val readingHistory = ArtifactPreviewPageHistory()
    var selectedIndex = start
    var entries by mutableStateOf(entries)
        private set

    var nextCursor by mutableStateOf(cursor)
        private set

    var edge by mutableStateOf(ArtifactPreviewEdge.Idle)
        private set

    var receivedPage by mutableStateOf<ArtifactPage?>(null)
        private set

    val imagesOnly: Boolean =
        (cursor == null || query?.filter == ArtifactFilter.Images) && entries.all { it.isImage }
    val canHostDocumentOverlay: Boolean =
        cursor != null || entries.any { !it.isImage && !it.isVideo }
    val hasPaging = entries.size > 1 || cursor != null

    fun mediaState(source: String): ArtifactPreviewMediaState =
        mediaStates.getOrPut(source) { ArtifactPreviewMediaState() }

    fun webScrollState(source: String): MutableIntState =
        webScrollStates.getOrPut(source) { mutableIntStateOf(0) }

    fun consumeInitialAutoPlay(index: Int): Boolean {
        if (!pendingAutoPlay || index != initialIndex) return false
        pendingAutoPlay = false
        return true
    }

    fun beginAppend(): Boolean {
        if (edge != ArtifactPreviewEdge.Idle || receivedPage != null) return false
        edge = ArtifactPreviewEdge.Loading
        return true
    }

    fun receive(page: ArtifactPage) {
        receivedPage = page
    }

    fun applyAppend() {
        val page = receivedPage ?: return
        val ids = entries.mapTo(mutableSetOf()) { it.source }
        entries = entries + page.items.filter { ids.add(it.id) }.map(ArtifactItem::previewEntry)
        nextCursor = page.nextCursor
        receivedPage = null
        edge = ArtifactPreviewEdge.Idle
    }

    fun failAppend() {
        edge = ArtifactPreviewEdge.Failed
    }

    fun denyAccess() {
        receivedPage = null
        edge = ArtifactPreviewEdge.Denied
    }

    fun cancelAppend() {
        if (edge == ArtifactPreviewEdge.Loading && receivedPage == null)
            edge = ArtifactPreviewEdge.Idle
    }

    fun clearEdgeFailure() {
        if (edge == ArtifactPreviewEdge.Failed) edge = ArtifactPreviewEdge.Idle
    }
}

internal fun ArtifactItem.previewEntry() = ArtifactPreviewEntry(id, title, item = this)

internal fun List<ArtifactItem>.artifactVisit(
    selectedId: String,
    query: ArtifactQuery? = null,
    cursor: String? = null,
): ArtifactPreviewVisit? {
    val start = indexOfFirst { it.id == selectedId }
    return if (start < 0) null
    else
        ArtifactPreviewVisit(
            query?.chatThreadId,
            map(ArtifactItem::previewEntry),
            start,
            query,
            cursor,
        )
}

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
) {
    LiveDestinationBackHandler(enabled = handleSystemBack, onBack = onBack)
    val entry = visit.entries.singleOrNull()
    if (entry?.diagram != null) {
        key(entry.diagram) {
            ChatDiagramViewer(
                entry.diagram,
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
        UiR.string.back,
        page,
        saveLauncher,
        threads,
        onSource,
        chatReturn = chatReturn,
    )
}

internal data class StandalonePreviewOptions(
    val fallbackMode: ArtifactPreviewMode,
    val startupLoading: Boolean? = null,
    val startupBackFocus: ArtifactPreviewBackFocus? = null,
)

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
) {
    val content: @Composable () -> Unit = {
        ArtifactPreviewSequenceContent(
            model = model,
            visit = visit,
            wide = wide,
            onBack = onBack,
            backLabel = backLabel,
            page = page,
            saveLauncher = saveLauncher,
            threads = threads,
            onSource = onSource,
            scopeTitle = scopeTitle ?: visit.scopeTitleRes?.let { stringResource(it) },
            initiallyExpanded = initiallyExpanded,
            allowDocumentOverlay = allowDocumentOverlay,
            onReplaceDocumentVisit = onReplaceDocumentVisit,
            chatReturn = chatReturn,
            standalone = standalone,
        )
    }
    if (allowDocumentOverlay && (standalone != null || visit.canHostDocumentOverlay)) {
        ArtifactDocumentHost(model, wide, content)
    } else {
        content()
    }
}

@Composable
private fun ArtifactPreviewSequenceContent(
    model: ArtifactCatalogModel,
    visit: ArtifactPreviewVisit,
    wide: Boolean,
    onBack: () -> Unit,
    @StringRes backLabel: Int,
    page: ArtifactPageState,
    saveLauncher: ActivityResultLauncher<Intent>,
    threads: List<ConfirmedChat>,
    onSource: ((ArtifactChatSourceRequest) -> Unit)?,
    scopeTitle: String?,
    initiallyExpanded: Boolean,
    allowDocumentOverlay: Boolean,
    onReplaceDocumentVisit: ((ArtifactPreviewVisit, Boolean) -> Boolean)?,
    chatReturn: ArtifactChatReturnChannel?,
    standalone: StandalonePreviewOptions?,
) {
    val isStandalone = standalone != null
    // The preview slot can host another visit. Resume only this visit's settled page.
    val pager = remember(visit) { PagerState(visit.selectedIndex) { visit.entries.size } }
    val expanded = rememberImageViewerExpanded(initiallyExpanded)
    val settledPage = pager.settledPage
    val selectedEntry = visit.entries[settledPage]
    val selected = selectedEntry.source
    val effectiveSource = onSource.takeIf { allowDocumentOverlay }
    val restoreSourceFocus = page.restoreSourceArtifactId == selected
    val current by
        remember(model, selected) { model.observePreview(selected) }.collectAsStateWithLifecycle()
    val currentMarkdown = (current?.content as? ArtifactContent.Text)?.markdown
    val mode =
        resolveArtifactPreviewMode(
            current,
            standalone?.fallbackMode ?: selectedEntry.previewMode,
            selected,
        )
    val image = mode == ArtifactPreviewMode.Image
    val pdf = mode == ArtifactPreviewMode.Pdf
    val presentation = mode == ArtifactPreviewMode.Presentation
    val fullScreenMedia = mode.isFullScreenMedia
    val fullViewport = mode.isFullViewport
    val context = LocalContext.current
    var pdfPagingLocked by remember(visit, settledPage, selected) { mutableStateOf(false) }
    val currentUnavailable = current?.problem.isImageUnavailable
    val original = current?.access?.save.takeUnless { currentUnavailable }
    val export =
        rememberArtifactExportControls(
            model,
            page,
            selected,
            saveLauncher,
            original,
        )
    val currentHasContent = current?.content != null
    val currentUnavailableForReturn = current?.content == null && current?.problem != null
    LaunchedWhenInteractive(
        chatReturn,
        allowDocumentOverlay,
        selected,
        currentMarkdown?.revision,
        currentHasContent,
        currentUnavailableForReturn,
    ) {
        if (allowDocumentOverlay) {
            chatReturn?.reconcile(
                selected,
                currentMarkdown?.revision,
                currentHasContent,
                currentUnavailableForReturn,
            )
        }
    }
    val unavailableChat =
        chatReturn?.pending?.takeIf {
            allowDocumentOverlay &&
                it.chatUnavailable &&
                it.artifactId == selected &&
                !it.isStale(
                    currentMarkdown?.revision,
                    currentHasContent,
                    currentUnavailableForReturn,
                )
        }
    LaunchedWhenInteractive(unavailableChat) {
        if (unavailableChat != null) {
            export.onLinkCopyFeedback(
                CopyFeedbackNotice(R.string.conversation_link_unavailable, isError = true),
            )
            chatReturn.consumeUnavailable(selected)
        }
    }
    val htmlPreviewEnabled = LocalMarkdownHtmlPreview.current != null
    if (
        LocalDestinationInteractive.current &&
            (currentMarkdown?.hasInlineMedia == true ||
                (htmlPreviewEnabled && currentMarkdown?.hasHtmlPreviews == true))
    ) {
        LifecycleResumeEffect(model, selected) {
            model.inlineImages.revisit(artifactDocumentImageScope(selected))
            onPauseOrDispose {}
        }
    }
    val currentStarted = current?.hasReadResult == true
    LaunchedWhenInteractive(chatReturn, allowDocumentOverlay, selected) {
        if (allowDocumentOverlay) chatReturn?.onArtifactSelected(selected)
    }
    if (!isStandalone) {
        LaunchedWhenInteractive(model, visit, selectedEntry, settledPage) {
            if (page.restoreSourceArtifactId != selected) page.restoreSourceArtifactId = null
            visit.selectedIndex = settledPage
            model.previewStore.selectForVisit(
                visit,
                selected,
                selectedEntry.item,
                sourceChatId = visit.threadId ?: visit.query?.chatThreadId,
                overlay = !allowDocumentOverlay,
            )
        }
        LaunchedWhenInteractive(model, visit, settledPage, visit.entries.size, currentStarted) {
            model.previewStore.prepareNeighbors(visit, settledPage, currentStarted)
        }
        LaunchedWhileInteractive(model, visit, pager) {
            snapshotFlow {
                EdgePosition(
                    model.active,
                    pager.isScrollInProgress,
                    pager.settledPage,
                    visit.entries.size,
                    visit.edge,
                    visit.nextCursor,
                    visit.receivedPage != null,
                )
            }
                .collect { edge ->
                    if (edge.status == ArtifactPreviewEdge.Denied) {
                        onBack()
                    } else if (edge.active && !edge.moving) {
                        when {
                            edge.received -> visit.applyAppend()
                            !edge.atEnd -> visit.clearEdgeFailure()
                            edge.cursor != null && edge.status == ArtifactPreviewEdge.Idle ->
                                model.previewStore.loadPreviewEdge(visit)
                        }
                    }
                }
        }
        if (visit.edge == ArtifactPreviewEdge.Denied) return
    }
    fun sourceChat(preview: ArtifactPreviewState?): ConfirmedChat? =
        preview?.info?.sourceChatId?.let { id ->
            threads.firstOrNull { it.id == id && it.hidden != true }
        }
    fun openSource(source: ConfirmedChat) {
        val handler = effectiveSource ?: return
        export.leavePreview()
        page.restoreSourceArtifactId = selected
        model.previewStore.clearDocumentReturn()
        handler(
            ArtifactChatSourceRequest(
                ConversationLink.Chat(source.id, null),
                ArtifactDocumentChatOrigin(selected),
            ),
        )
    }
    val finishSourceReturn: () -> Unit = {
        if (page.restoreSourceArtifactId == selected) page.restoreSourceArtifactId = null
        chatReturn?.clearSourceChat(selected)
    }
    fun authorizedSourceChat(preview: ArtifactPreviewState?): ConfirmedChat? =
        if (effectiveSource == null) null else sourceChat(preview)
    val toolbarSource = if (fullViewport) authorizedSourceChat(current) else null
    val presentationBrowserUrl =
        current?.info?.browserUrl.takeIf { presentation && !currentUnavailable }
    val browserFocus =
        rememberBrowserReturnFocus(
            enabled = presentation,
            hasBrowserUrl = presentationBrowserUrl != null,
            resetKey = selected,
        )
    val onOpenInBrowser = presentationBrowserUrl?.let { url ->
        { browserFocus.launch(context, url, export.onBrowserLaunchFailure) }
    }
    val toolbarSave = if (presentation) null else original?.let { { export.save(it) } }
    val toolbarShare = if (presentation) null else export.share
    val linkSource = current?.linkSource.takeUnless { currentUnavailable }
    val hasMediaActions =
        toolbarSource != null ||
            toolbarShare != null ||
            toolbarSave != null ||
            linkSource != null ||
            onOpenInBrowser != null
    val restoreToolbarFocus =
        (restoreSourceFocus && fullViewport) || browserFocus.shouldRestore(hasMediaActions)
    val visitBody: @Composable (@Composable (Int, @Composable () -> Unit) -> Unit) -> Unit =
        { renderPage ->
            ImageViewerGroup(
                pager,
                wide,
                activeUnavailable = !image || currentUnavailable,
                mixedTypes = !visit.imagesOnly,
                keepNeighbors = visit.hasPaging,
                lockPaging = pdf && pdfPagingLocked,
                expandedState = expanded,
                toolbar = { expanded, toggle ->
                    ArtifactLinkControls(
                        selected,
                        linkSource,
                        current?.item?.title.orEmpty(),
                        model,
                        export.onLinkCopyFeedback,
                    ) { links ->
                        ImageViewerToolbar(
                            backLabel,
                            onBack,
                            wide,
                            expanded,
                            toggle,
                            saveEnabled = !presentation && export.enabled,
                            onSave = toolbarSave,
                            onShare = toolbarShare,
                            onSource = toolbarSource?.let { { openSource(it) } },
                            links = links,
                            restoreSourceFocus = restoreToolbarFocus,
                            onSourceFocusRestored = {
                                if (restoreSourceFocus && fullViewport) finishSourceReturn()
                                if (browserFocus.returned) browserFocus.consume()
                            },
                            scopeTitle = scopeTitle,
                            imageActions = image,
                            wideDetailInset = !fullViewport,
                            startupBackFocus = standalone?.startupBackFocus,
                            onOpenInBrowser = onOpenInBrowser,
                        )
                    }
                },
            ) { index, zoom, viewer, pagingActions, modifier, animationScale ->
                val entry = visit.entries[index]
                val active = index == pager.settledPage
                val preview by
                    remember(model, entry.source) { model.observePreview(entry.source) }
                        .collectAsStateWithLifecycle()
                val entryMode =
                    resolveArtifactPreviewMode(
                        preview,
                        standalone?.fallbackMode ?: entry.previewMode,
                        entry.source,
                    )
                val showEdgeFeedback =
                    !isStandalone &&
                        active &&
                        index == visit.entries.lastIndex &&
                        (visit.edge == ArtifactPreviewEdge.Loading ||
                            visit.edge == ArtifactPreviewEdge.Failed)
                val pageChrome =
                    ViewerPageChrome(
                        saveResult = export.result.takeIf { active },
                        sharing = active && export.sharing,
                        shareSnackbar = export.snackbar.takeIf { active },
                        startupLoading = standalone?.startupLoading?.takeIf { active },
                        edgeOverlay =
                            if (showEdgeFeedback && entryMode == ArtifactPreviewMode.Video) {
                                {
                                    PreviewEdgeFeedback(
                                        visit.edge,
                                        Modifier.align(Alignment.BottomEnd).padding(16.dp),
                                    )
                                }
                            } else null,
                        onFeedback = export.onLinkCopyFeedback.takeIf { active },
                    )
                renderPage(index) {
                    Box(modifier) {
                        if (entryMode.isFullViewport) {
                            val id = entry.source
                            val thumbnail =
                                if (
                                    entryMode == ArtifactPreviewMode.Image ||
                                        entryMode == ArtifactPreviewMode.Video
                                ) {
                                    rememberEntryOpeningThumbnail(model, visit.threadId, entry)
                                } else null
                            val initialAutoPlay =
                                if (entryMode == ArtifactPreviewMode.Video) {
                                    remember(visit, index) { visit.consumeInitialAutoPlay(index) }
                                } else false
                            val mediaState =
                                if (!isStandalone && entryMode == ArtifactPreviewMode.Video) {
                                    remember(visit, id) { visit.mediaState(id) }
                                } else null
                            val scrollPosition =
                                if (
                                    !isStandalone && entryMode == ArtifactPreviewMode.Presentation
                                ) {
                                    remember(visit, id) { visit.webScrollState(id) }
                                } else null
                            val restoreSourceViewport =
                                active &&
                                    restoreSourceFocus &&
                                    !hasMediaActions &&
                                    preview?.hasReadResult == true
                            val effectiveLocalFile =
                                when (entryMode) {
                                    ArtifactPreviewMode.Pdf ->
                                        entry.localFile.takeIf {
                                            model.previewStore.canUseLocalPdf(id)
                                        }
                                    ArtifactPreviewMode.Image,
                                    ArtifactPreviewMode.Video -> entry.localFile
                                    ArtifactPreviewMode.Presentation,
                                    ArtifactPreviewMode.Standard -> null
                                }
                            val mediaSource =
                                ViewerMediaSource.Artifact(
                                    preview = preview,
                                    model = model,
                                    localFile = effectiveLocalFile,
                                    thumbnail = thumbnail,
                                    sourceId = id,
                                )
                            ArtifactPreviewViewportBody(
                                mode = entryMode,
                                source = mediaSource,
                                description =
                                    artifactPreviewDescription(
                                        entry.description,
                                        preview,
                                        entryMode,
                                        entry.item?.kind,
                                    ),
                                modifier = Modifier.fillMaxSize(),
                                active = active,
                                animationScale = animationScale,
                                pagingFocus =
                                    ViewerPagingFocus(
                                        actions = pagingActions,
                                        focusForPaging = active && visit.hasPaging,
                                        preserveEntryFocus = {
                                            active &&
                                                (restoreSourceFocus ||
                                                    (entryMode ==
                                                        ArtifactPreviewMode.Presentation &&
                                                        (browserFocus.returned ||
                                                            browserFocus.restorePending)) ||
                                                    standalone?.startupBackFocus?.isFocused == true)
                                        },
                                        onViewportFocusRestored =
                                            if (restoreSourceViewport) finishSourceReturn else null,
                                    ),
                                chrome = pageChrome,
                                zoom = zoom,
                                imageViewer = viewer,
                                paging = pager.isScrollInProgress,
                                autoPlay = initialAutoPlay,
                                mediaState = mediaState,
                                webScrollPosition = scrollPosition,
                                onPdfLockPagingChanged = { locked ->
                                    if (active) pdfPagingLocked = locked
                                },
                            )
                        } else {
                            val label = preview?.item?.title ?: entry.description
                            val source = authorizedSourceChat(preview)
                            val markdown = (preview?.content as? ArtifactContent.Text)?.markdown
                            val actions =
                                if (markdown != null)
                                    rememberDocumentActions(
                                        model = model,
                                        id = entry.source,
                                        revision = markdown.revision,
                                        expanded = expanded.value,
                                        export = export,
                                        threads = threads,
                                        onSource = effectiveSource,
                                        active = active,
                                        allowDocumentOverlay = allowDocumentOverlay,
                                        onReplaceDocumentVisit = onReplaceDocumentVisit,
                                        chatReturn = chatReturn.takeIf { allowDocumentOverlay },
                                    )
                                else null
                            val paging =
                                if (active && visit.hasPaging) {
                                    val activated = rememberDestinationActivated()
                                    val pageUnavailable =
                                        preview?.content == null && preview?.problem != null
                                    val restoringDocument =
                                        actions?.restoring == true ||
                                            model.previewStore.hasPendingZipReturn(entry.source) ||
                                            (allowDocumentOverlay &&
                                                (model.previewStore.hasPendingDocumentReturn(
                                                    entry.source,
                                                ) ||
                                                    chatReturn
                                                        ?.pending
                                                        ?.hasPendingFocus(
                                                            entry.source,
                                                            markdown?.revision,
                                                            preview?.content != null,
                                                            pageUnavailable,
                                                        ) == true))
                                    val focusOnEntry =
                                        remember(activated) {
                                            activated && !restoreSourceFocus && !restoringDocument
                                        }
                                    val focusForMissingSource =
                                        source == null &&
                                            (((!focusOnEntry || restoreSourceFocus) &&
                                                preview?.problem.isImageUnavailable) ||
                                                (restoreSourceFocus && preview?.info != null))
                                    Modifier.viewportPagingFocus(
                                        enabled = true,
                                        contentDescription = label,
                                        pagingActions = pagingActions,
                                        focusOnEntry = if (focusOnEntry) ({ true }) else null,
                                        onFocusRestored =
                                            if (focusForMissingSource) finishSourceReturn else null,
                                    )
                                } else Modifier
                            val audioMediaState =
                                if (isStandalone) {
                                    val mediaOpened = rememberArtifactMediaOpened()
                                    val mediaPosition = rememberArtifactMediaPosition()
                                    remember(mediaOpened, mediaPosition) {
                                        ArtifactPreviewMediaState(mediaOpened, mediaPosition)
                                    }
                                } else {
                                    remember(visit, entry.source) {
                                        visit.mediaState(entry.source)
                                    }
                                }
                            val position = rememberScrollState()
                            val previewState =
                                if (isStandalone) preview
                                else preview ?: ArtifactPreviewState(entry.source, entry.item)
                            val previewSource =
                                ViewerMediaSource.Artifact(
                                    preview = previewState,
                                    model = model,
                                    localFile = entry.localFile,
                                    sourceId = entry.source,
                                )
                            val pendingZipReturn =
                                model.previewStore.zipReturnFocus?.takeIf {
                                    active &&
                                        it.targetArtifactId == entry.source &&
                                        it.targetOverlayId == null
                                }
                            ArtifactPreview(
                                source = previewSource,
                                position = position,
                                wide = wide && !expanded.value,
                                sourceChat = source,
                                restoreSourceFocus = active && restoreSourceFocus,
                                onSourceFocusRestored = finishSourceReturn,
                                onSource = { if (index == pager.settledPage) openSource(it) },
                                chrome = pageChrome,
                                onBrowserLaunchFailure =
                                    export.onBrowserLaunchFailure.takeIf { active },
                                modifier = paging,
                                active = active,
                                paging = pager.isScrollInProgress,
                                documentActions = actions,
                                mediaState = audioMediaState,
                                onOpenZipEntry = { archiveName, zipIndex, entryIndex ->
                                    if (
                                        model.previewStore.openRootZipEntry(
                                            artifactId = entry.source,
                                            archiveName = archiveName,
                                            index = zipIndex,
                                            entryIndex = entryIndex,
                                            initiallyExpanded = expanded.value,
                                        )
                                    ) {
                                        export.leavePreview()
                                    }
                                },
                                zipReturnFocusKey = pendingZipReturn?.entryKey,
                                onConsumeZipReturnFocus = {
                                    if (pendingZipReturn != null) {
                                        model.previewStore.consumeZipReturnFocus(pendingZipReturn)
                                    }
                                },
                            )
                        }
                        if (showEdgeFeedback && entryMode != ArtifactPreviewMode.Video) {
                            PreviewEdgeFeedback(
                                visit.edge,
                                Modifier.align(Alignment.BottomEnd).padding(16.dp),
                            )
                        }
                    }
                }
            }
        }
    if (isStandalone) {
        visitBody { _, pageContent -> pageContent() }
    } else {
        visit.readingHistory.Content { savedPages ->
            visitBody { index, pageContent ->
                savedPages.SaveableStateProvider(index, pageContent)
            }
        }
    }
}

@Composable
private fun rememberEntryOpeningThumbnail(
    model: ArtifactCatalogModel,
    threadId: String?,
    entry: ArtifactPreviewEntry,
): Bitmap? {
    val id = entry.source
    return if (
        threadId != null &&
            (entry.item == null ||
                parsePreviewTarget(id).isVisualChatAttachment ||
                entry.item.thumbnail == null)
    ) {
        val thumbnailSource = remember(id) { inlineImageSource(id) ?: id }
        remember(model, threadId, thumbnailSource) {
                model.inlineImages.observeThumbnail(threadId, thumbnailSource)
            }
            .collectAsStateWithLifecycle(model.inlineImages.thumbnail(threadId, thumbnailSource))
            .value
    } else {
        entry.item?.thumbnail?.let { model.rememberThumbnail(it, entry.item, cacheOnly = true) }
    }
}

private data class EdgePosition(
    val active: Boolean,
    val moving: Boolean,
    val selected: Int,
    val count: Int,
    val status: ArtifactPreviewEdge,
    val cursor: String?,
    val received: Boolean,
) {
    val atEnd: Boolean
        get() = selected == count - 1
}

@Composable
private fun PreviewEdgeFeedback(edge: ArtifactPreviewEdge, modifier: Modifier) {
    val interactive = LocalDestinationInteractive.current
    when (edge) {
        ArtifactPreviewEdge.Loading -> {
            val label = stringResource(R.string.artifact_preview_loading_more)
            Box(
                modifier
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        RoundedCornerShape(8.dp),
                    )
                    .padding(8.dp)
                    .clearAndSetSemantics {
                        contentDescription = label
                        if (interactive) liveRegion = LiveRegionMode.Polite
                    }
                    .testTag("artifact_preview_edge_loading"),
                contentAlignment = Alignment.Center,
            ) {
                OkouCircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    reducedMotion = rememberReducedMotion(),
                )
            }
        }
        ArtifactPreviewEdge.Failed -> {
            Text(
                stringResource(R.string.artifact_catalog_page_failed),
                modifier
                    .then(
                        if (interactive) {
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        } else Modifier,
                    )
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        RoundedCornerShape(4.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        else -> Unit
    }
}
