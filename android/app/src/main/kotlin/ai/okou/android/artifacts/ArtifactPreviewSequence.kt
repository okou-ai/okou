package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.InteractiveLifecycleStartEffect
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.chat.ChatDiagramViewer
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.MermaidDiagramVisit
import ai.okou.android.openInSystemBrowser
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.ArtifactPreviewPageHistory
import ai.okou.android.state.rememberArtifactBrowserFocusReturn
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.state.rememberImageViewerExpanded
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File

internal data class ArtifactPreviewEntry(
    val source: String,
    val description: String,
    val localFile: File? = null,
    val item: ArtifactItem? = null,
    val diagram: MermaidDiagramVisit? = null,
) {
    val isVideo: Boolean
        get() = item?.kind?.isVideoKind == true || isExternalVideoSource(source)

    val isPdf: Boolean
        get() = item?.kind == ArtifactKind.Pdf || isChatAttachmentPdf(source)

    val isHostedPresentation: Boolean
        get() =
            !isNonHostedArtifactSource(source) &&
                item?.fileBacked != true &&
                item?.kind == ArtifactKind.Presentation

    val isImage: Boolean
        get() =
            !isVideo &&
                !isPdf &&
                !isHostedPresentation &&
                (item == null || item.kind == ArtifactKind.Image)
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
    onSource: ((ConversationLink.Chat) -> Unit)? = null,
    handleSystemBack: Boolean = true,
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
    InteractiveLifecycleStartEffect(model, visit) {
        model.setActive(true, showCatalog = false)
        onStopOrDispose { model.setActive(false) }
    }
    ArtifactPreviewSequence(
        model,
        visit,
        wide,
        onBack,
        R.string.back,
        page,
        saveLauncher,
        threads,
        onSource,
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
    onSource: ((ConversationLink.Chat) -> Unit)? = null,
    scopeTitle: String? = null,
    initiallyExpanded: Boolean = false,
    allowDocumentOverlay: Boolean = true,
    onReplaceDocumentVisit: ((ArtifactPreviewVisit, Boolean) -> Boolean)? = null,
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
        )
    }
    if (allowDocumentOverlay && visit.canHostDocumentOverlay) {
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
    onSource: ((ConversationLink.Chat) -> Unit)?,
    scopeTitle: String?,
    initiallyExpanded: Boolean,
    allowDocumentOverlay: Boolean,
    onReplaceDocumentVisit: ((ArtifactPreviewVisit, Boolean) -> Boolean)?,
) {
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
    val revoked = model.previewVisitProblem(selected)
    val image = current?.item?.kind?.let { it == ArtifactKind.Image } ?: selectedEntry.isImage
    val video = current?.item?.kind?.let { it.isVideoKind } ?: selectedEntry.isVideo
    val pdf = current?.item?.kind?.let { it == ArtifactKind.Pdf } ?: selectedEntry.isPdf
    val presentation =
        current?.takeIf { it.item != null }?.isHosted ?: selectedEntry.isHostedPresentation
    val fullScreenMedia = image || video || pdf
    val fullViewport = fullScreenMedia || presentation
    val context = LocalContext.current
    var restoreBrowserFocus by rememberArtifactBrowserFocusReturn()
    var browserReturned by remember { mutableStateOf(false) }
    var actionsFocused by remember { mutableStateOf(false) }
    var lastSelected by remember { mutableStateOf(selected) }
    if (lastSelected != selected) {
        lastSelected = selected
        browserReturned = false
        restoreBrowserFocus = false
        actionsFocused = false
    }
    var pdfPagingLocked by remember(visit, settledPage, selected) { mutableStateOf(false) }
    val original = current?.access?.save.takeIf { revoked == null }
    val export =
        rememberArtifactExportControls(
            model,
            page,
            selected,
            saveLauncher,
            original,
        )
    val unavailableChat =
        model.documentReturn?.takeIf {
            allowDocumentOverlay && it.chatUnavailable && it.artifactId == selected
        }
    LaunchedWhenInteractive(unavailableChat) {
        if (unavailableChat != null) {
            export.onLinkCopyFeedback(
                CopyFeedbackNotice(R.string.conversation_link_unavailable, isError = true),
            )
            model.consumeDocumentChatUnavailable(selected)
        }
    }
    if (LocalDestinationInteractive.current && currentMarkdown?.hasInlineMedia == true) {
        key(model, selected) {
            LifecycleEventEffect(Lifecycle.Event.ON_START) {
                model.inlineImages.revisit(artifactDocumentImageScope(selected))
            }
        }
    }
    val currentStarted = current?.hasReadResult == true || revoked != null
    LaunchedWhenInteractive(model, visit, selectedEntry, settledPage) {
        if (page.restoreSourceArtifactId != selected) page.restoreSourceArtifactId = null
        visit.selectedIndex = settledPage
        model.select(
            selected,
            selectedEntry.item,
            sourceChatId = visit.threadId ?: visit.query?.chatThreadId,
        )
    }
    LaunchedWhenInteractive(model, visit, settledPage, visit.entries.size, currentStarted) {
        model.prepareNeighbors(visit, settledPage, currentStarted)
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
                            model.loadPreviewEdge(visit)
                    }
                }
            }
    }
    if (visit.edge == ArtifactPreviewEdge.Denied) return
    fun sourceChat(preview: ArtifactPreviewState?): ConfirmedChat? =
        preview?.info?.sourceChatId?.let { id ->
            threads.firstOrNull { it.id == id && it.hidden != true }
        }
    fun openSource(source: ConfirmedChat) {
        val handler = effectiveSource ?: return
        export.leavePreview()
        page.restoreSourceArtifactId = selected
        model.openDocumentSourceChat(selected)
        handler(ConversationLink.Chat(source.id, null))
    }
    val finishSourceReturn: () -> Unit = {
        if (page.restoreSourceArtifactId == selected) page.restoreSourceArtifactId = null
        model.clearDocumentSourceChat(selected)
    }
    val mediaSource =
        sourceChat(current).takeIf { fullScreenMedia && revoked == null && effectiveSource != null }
    val presentationSource = sourceChat(current).takeIf { presentation && effectiveSource != null }
    val toolbarSource = mediaSource ?: presentationSource
    val presentationBrowserUrl =
        current?.info?.browserUrl.takeIf {
            presentation && revoked == null && !current?.problem.isImageUnavailable
        }
    val focusActive = LocalDestinationInteractive.current
    if (focusActive && (presentationBrowserUrl != null || restoreBrowserFocus)) {
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { browserReturned = restoreBrowserFocus }
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { browserReturned = false }
    }
    val onOpenInBrowser = presentationBrowserUrl?.let { url ->
        {
            browserReturned = false
            restoreBrowserFocus = true
            if (!openInSystemBrowser(context, url)) {
                restoreBrowserFocus = false
                export.onBrowserLaunchFailure()
            }
        }
    }
    val linkSource = current?.linkSource.takeIf { revoked == null }
    val hasMediaActions =
        toolbarSource != null || original != null || linkSource != null || onOpenInBrowser != null
    val actionsAvailable by rememberUpdatedState(hasMediaActions)
    LaunchedEffect(presentation, browserReturned, restoreBrowserFocus) {
        if (!presentation && (browserReturned || restoreBrowserFocus)) {
            browserReturned = false
            restoreBrowserFocus = false
            actionsFocused = false
        }
    }
    val restoreToolbarFocus =
        (restoreSourceFocus && fullViewport) || (browserReturned && hasMediaActions)
    val currentUnavailable = revoked != null || current?.problem.isImageUnavailable
    val restorePresentationViewportForBrowser =
        presentation &&
            !hasMediaActions &&
            ((browserReturned && currentStarted) || (actionsFocused && currentUnavailable))
    visit.readingHistory.Content { savedPages ->
        ImageViewerGroup(
            pager,
            wide,
            onBack,
            activeUnavailable = !image || revoked != null || current?.problem.isImageUnavailable,
            mixedTypes = !visit.imagesOnly,
            keepNeighbors = true,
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
                        export.enabled,
                        original?.let { { export.save(it) } },
                        export.share,
                        onSource = toolbarSource?.let { { openSource(it) } },
                        links = links,
                        restoreSourceFocus = restoreToolbarFocus,
                        onSourceFocusRestored = {
                            if (restoreSourceFocus && fullViewport) finishSourceReturn()
                            if (browserReturned) {
                                browserReturned = false
                                restoreBrowserFocus = false
                            }
                        },
                        scopeTitle = scopeTitle,
                        imageActions = image,
                        wideDetailInset = !fullViewport,
                        onOpenInBrowser = onOpenInBrowser,
                        onActionsFocusChanged = { focused ->
                            // Losing the menu on access loss still requires a focus handoff.
                            if (focused || actionsAvailable) actionsFocused = focused
                        },
                    )
                }
            },
        ) { index, zoom, viewer, pagingActions, modifier, animationScale ->
            val entry = visit.entries[index]
            val active = index == pager.settledPage
            val read by
                remember(model, entry.source) { model.observePreview(entry.source) }
                    .collectAsStateWithLifecycle()
            val problem = model.previewVisitProblem(entry.source)
            val preview =
                if (problem == null || read?.problem != null) read
                else
                    read?.copy(content = null, access = null, problem = problem)
                        ?: ArtifactPreviewState(entry.source, entry.item, problem = problem)
            val entryIsImage =
                preview?.item?.kind?.let { it == ArtifactKind.Image } ?: entry.isImage
            val entryIsVideo = preview?.item?.kind?.let { it.isVideoKind } ?: entry.isVideo
            val entryIsPdf = preview?.item?.kind?.let { it == ArtifactKind.Pdf } ?: entry.isPdf
            val entryIsPresentation =
                preview?.takeIf { it.item != null }?.isHosted ?: entry.isHostedPresentation
            savedPages.SaveableStateProvider(index) {
                Box(modifier) {
                    if (entryIsImage) {
                        val id = entry.source
                        val thumbnail = rememberEntryOpeningThumbnail(model, visit.threadId, entry)
                        ImageViewerPage(
                            preview,
                            model,
                            entry.description.ifBlank {
                                preview?.item?.title?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.artifact_image)
                            },
                            zoom,
                            viewer,
                            Modifier.fillMaxSize(),
                            animationScale,
                            localFile = entry.localFile,
                            thumbnail = thumbnail.takeIf { model.canUseOpeningThumbnail(id) },
                            pagingActions = pagingActions,
                            focusForPaging = active && visit.hasPaging,
                            preserveEntryFocus = { active && restoreSourceFocus },
                            onViewportFocusRestored =
                                finishSourceReturn.takeIf {
                                    active &&
                                        restoreSourceFocus &&
                                        !hasMediaActions &&
                                        preview?.hasReadResult == true
                                },
                            saveResult = export.result.takeIf { active },
                            shareSnackbar = export.snackbar.takeIf { active },
                            sharing = active && export.sharing,
                        )
                    } else if (entryIsVideo) {
                        val id = entry.source
                        val thumbnail = rememberEntryOpeningThumbnail(model, visit.threadId, entry)
                        val initialAutoPlay =
                            remember(visit, index) { visit.consumeInitialAutoPlay(index) }
                        val mediaState = remember(visit, id) { visit.mediaState(id) }
                        VideoViewerPage(
                            preview = preview,
                            model = model,
                            description =
                                entry.description.ifBlank {
                                    preview?.item?.title?.takeIf { it.isNotBlank() }
                                        ?: stringResource(
                                            if (
                                                preview?.item?.kind == ArtifactKind.Avatar ||
                                                    entry.item?.kind == ArtifactKind.Avatar
                                            ) {
                                                R.string.artifact_avatar
                                            } else {
                                                R.string.artifact_video
                                            },
                                        )
                                },
                            modifier = Modifier.fillMaxSize(),
                            active = active,
                            paging = pager.isScrollInProgress,
                            autoPlay = initialAutoPlay,
                            animationScale = animationScale,
                            localFile = entry.localFile,
                            thumbnail = thumbnail.takeIf { model.canUseOpeningThumbnail(id) },
                            pagingActions = pagingActions,
                            focusForPaging = active && visit.hasPaging,
                            preserveEntryFocus = { active && restoreSourceFocus },
                            onViewportFocusRestored =
                                finishSourceReturn.takeIf {
                                    active &&
                                        restoreSourceFocus &&
                                        !hasMediaActions &&
                                        preview?.hasReadResult == true
                                },
                            saveResult = export.result.takeIf { active },
                            shareSnackbar = export.snackbar.takeIf { active },
                            sharing = active && export.sharing,
                            playerOpened = mediaState.opened,
                            playbackPosition = mediaState.position,
                            onRenewMediaAccess = { model.renewMediaAccess(id) },
                        )
                    } else if (entryIsPdf) {
                        val id = entry.source
                        PdfViewerPage(
                            preview = preview,
                            model = model,
                            description =
                                entry.description.ifBlank {
                                    preview?.item?.title?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.artifact_pdf)
                                },
                            modifier = Modifier.fillMaxSize(),
                            active = active,
                            animationScale = animationScale,
                            localFile = entry.localFile.takeIf { model.canUseLocalPdf(id) },
                            pagingActions = pagingActions,
                            focusForPaging = active && visit.hasPaging,
                            preserveEntryFocus = { active && restoreSourceFocus },
                            onViewportFocusRestored =
                                finishSourceReturn.takeIf {
                                    active &&
                                        restoreSourceFocus &&
                                        !hasMediaActions &&
                                        preview?.hasReadResult == true
                                },
                            saveResult = export.result.takeIf { active },
                            shareSnackbar = export.snackbar.takeIf { active },
                            sharing = active && export.sharing,
                            onLocalFileFailed = { model.fallbackFromLocalPdf(id) },
                            onLockPagingChanged = { locked ->
                                if (active) pdfPagingLocked = locked
                            },
                        )
                    } else if (entryIsPresentation) {
                        val restoreSourceViewport =
                            active &&
                                restoreSourceFocus &&
                                !hasMediaActions &&
                                preview?.hasReadResult == true
                        val restoreBrowserViewport = active && restorePresentationViewportForBrowser
                        val scrollPosition =
                            remember(visit, entry.source) { visit.webScrollState(entry.source) }
                        PresentationViewerPage(
                            preview = preview,
                            description =
                                entry.description.ifBlank {
                                    preview?.item?.title?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.artifact_presentation)
                                },
                            modifier = Modifier.fillMaxSize(),
                            active = active,
                            animationScale = animationScale,
                            pagingActions = pagingActions,
                            focusForPaging = active && visit.hasPaging,
                            preserveEntryFocus = {
                                active && (restoreSourceFocus || restoreBrowserFocus)
                            },
                            onViewportFocusRestored =
                                if (!restoreSourceViewport && !restoreBrowserViewport) null
                                else {
                                    {
                                        if (restoreSourceViewport) finishSourceReturn()
                                        if (restoreBrowserViewport) {
                                            browserReturned = false
                                            restoreBrowserFocus = false
                                            actionsFocused = false
                                        }
                                    }
                                },
                            shareSnackbar = export.snackbar.takeIf { active },
                            scrollPosition = scrollPosition,
                        )
                    } else {
                        val label = preview?.item?.title ?: entry.description
                        val source = sourceChat(preview).takeIf { effectiveSource != null }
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
                                )
                            else null
                        val paging =
                            if (active && visit.hasPaging) {
                                val viewportFocus = remember { FocusRequester() }
                                val activated = rememberDestinationActivated()
                                val restoringDocument =
                                    actions?.restoring == true ||
                                        (allowDocumentOverlay &&
                                            model.hasPendingDocumentReturn(entry.source))
                                val focusOnEntry =
                                    remember(activated) {
                                        activated && !restoreSourceFocus && !restoringDocument
                                    }
                                val focusForMissingSource =
                                    source == null &&
                                        (((!focusOnEntry || restoreSourceFocus) &&
                                            preview?.problem.isImageUnavailable) ||
                                            (restoreSourceFocus && preview?.info != null))
                                if (focusOnEntry) {
                                    LaunchedWhenInteractive(viewportFocus) {
                                        viewportFocus.requestFocus()
                                    }
                                }
                                if (focusForMissingSource) {
                                    LaunchedWhenInteractive(viewportFocus) {
                                        if (viewportFocus.requestFocus()) finishSourceReturn()
                                    }
                                }
                                Modifier.focusRequester(viewportFocus).focusable().semantics {
                                    contentDescription = label
                                    customActions = pagingActions
                                }
                            } else Modifier
                        val audioMediaState =
                            remember(visit, entry.source) { visit.mediaState(entry.source) }
                        val position = rememberScrollState()
                        ArtifactPreview(
                            preview ?: ArtifactPreviewState(entry.source, entry.item),
                            position,
                            wide && !expanded.value,
                            source,
                            restoreSourceFocus = active && restoreSourceFocus,
                            onSourceFocusRestored = finishSourceReturn,
                            onSource = { if (index == pager.settledPage) openSource(it) },
                            saveResult = export.result.takeIf { active },
                            sharing = active && export.sharing,
                            shareSnackbar = export.snackbar.takeIf { active },
                            onBrowserLaunchFailure =
                                export.onBrowserLaunchFailure.takeIf { active },
                            active = active,
                            paging = pager.isScrollInProgress,
                            localFile = entry.localFile,
                            modifier = paging,
                            documentActions = actions,
                            mediaState = audioMediaState,
                            onRenewMediaAccess = { model.renewMediaAccess(entry.source) },
                        )
                    }
                    if (active && index == visit.entries.lastIndex) {
                        PreviewEdgeFeedback(
                            visit.edge,
                            Modifier.align(Alignment.BottomEnd).padding(16.dp),
                        )
                    }
                }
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
            (entry.item == null || isChatAttachmentVisual(id) || entry.item.thumbnail == null)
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
    val label =
        when (edge) {
            ArtifactPreviewEdge.Loading -> R.string.artifact_preview_loading_more
            ArtifactPreviewEdge.Failed -> R.string.artifact_catalog_page_failed
            else -> return
        }
    Text(
        stringResource(label),
        modifier
            .semantics { liveRegion = LiveRegionMode.Polite }
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(4.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
