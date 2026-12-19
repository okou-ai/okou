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
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberPagerSettlement
import ai.okou.android.rememberReducedMotion
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberArtifactMediaMuted
import ai.okou.android.state.rememberArtifactMediaOpened
import ai.okou.android.state.rememberArtifactMediaPosition
import ai.okou.android.state.rememberArtifactMediaSpeed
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
        UiR.string.back,
        page,
        saveLauncher,
        threads,
        onSource,
        chatReturn = chatReturn,
        quoteHandler = quoteHandler,
        forwardQuoteToDocumentOverlay = quoteHandler != null,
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
    quoteHandler: ArtifactQuoteHandler? = null,
    forwardQuoteToDocumentOverlay: Boolean = false,
) {
    val findStore = remember(visit) { PreviewFindStore() }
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
            findStore = findStore,
            quoteHandler = quoteHandler,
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
    findStore: PreviewFindStore,
    quoteHandler: ArtifactQuoteHandler?,
) {
    val isStandalone = standalone != null
    // The preview slot can host another visit. Resume only this visit's settled page.
    val pager = remember(visit) { PagerState(visit.selectedIndex) { visit.entries.size } }
    val settlement = rememberPagerSettlement(pager)
    val currentSettlement by rememberUpdatedState(settlement)
    val expanded = rememberImageViewerExpanded(initiallyExpanded)
    val settledPage = settlement.settledPage
    val paging = !settlement.isSettled
    val selectedEntry = visit.entries[settledPage]
    val selected = selectedEntry.source
    val findPageKey = Triple(visit, settledPage, selected)
    val find = rememberPreviewFindController(pageKey = findPageKey, store = findStore)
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
    val allowOpenWith = !presentation && current?.content !is ArtifactContent.ZipUnsafe
    val export =
        rememberArtifactExportControls(
            model,
            page,
            selected,
            saveLauncher,
            original,
            allowOpenWith = allowOpenWith,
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
                val pagerState = currentSettlement
                EdgePosition(
                    model.active,
                    !pagerState.isSettled || pager.isScrollInProgress,
                    pagerState.settledPage,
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
    val toolbarOpenWith = export.openWith
    val linkSource = current?.linkSource.takeUnless { currentUnavailable }
    val hasMediaActions =
        toolbarSource != null ||
            toolbarOpenWith != null ||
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
                settlement = settlement,
                expandedState = expanded,
                toolbar = { expanded, toggle ->
                    ArtifactLinkControls(
                        selected,
                        linkSource,
                        current?.item?.title.orEmpty(),
                        model,
                        export.onLinkCopyFeedback,
                    ) { links ->
                        PreviewFindToolbarHost(
                            find = find,
                            wide = wide,
                            expanded = expanded,
                            wideDetailInset = !fullViewport,
                            resetKey = findPageKey,
                        ) { onFind ->
                            ImageViewerToolbar(
                                backLabel,
                                onBack = {
                                    export.leavePreview()
                                    onBack()
                                },
                                wide,
                                expanded,
                                toggle,
                                saveEnabled = !presentation && export.enabled,
                                onSave = toolbarSave,
                                onShare = toolbarShare,
                                onSource = toolbarSource?.let { { openSource(it) } },
                                links = links,
                                restoreSourceFocus =
                                    restoreToolbarFocus || find.pendingRestoreTriggerFocus,
                                onSourceFocusRestored = {
                                    if (restoreSourceFocus && fullViewport) finishSourceReturn()
                                    if (browserFocus.returned) browserFocus.consume()
                                    if (find.pendingRestoreTriggerFocus) {
                                        find.consumeRestoreTriggerFocus()
                                    }
                                },
                                scopeTitle = scopeTitle,
                                imageActions = image,
                                wideDetailInset = !fullViewport,
                                startupBackFocus = standalone?.startupBackFocus,
                                onOpenInBrowser = onOpenInBrowser,
                                onOpenWith = toolbarOpenWith,
                                onFind = onFind,
                            )
                        }
                    }
                },
            ) { index, zoom, viewer, pagingActions, modifier, animationScale ->
                val entry = visit.entries[index]
                val active = index == settledPage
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
                        opening = active && export.opening,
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
                    val quoteTarget =
                        if (active && LocalDestinationInteractive.current) {
                            quoteHandler?.rememberTarget(preview)
                        } else null
                    val leaveForQuote = {
                        export.leavePreview()
                        page.restoreSourceArtifactId = null
                        model.previewStore.clearDocumentReturn()
                    }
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
                                paging = paging,
                                autoPlay = initialAutoPlay,
                                mediaState = mediaState,
                                webScrollPosition = scrollPosition,
                                onPdfLockPagingChanged = { locked ->
                                    if (active) pdfPagingLocked = locked
                                },
                                find = find.takeIf { active },
                                pdfSelectionQuote =
                                    if (entryMode == ArtifactPreviewMode.Pdf) {
                                        rememberArtifactPdfSelectionQuoteAction(
                                            quoteTarget,
                                            leaveForQuote,
                                        )
                                    } else null,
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
                            val pagingModifier =
                                if (active && visit.hasPaging) {
                                    val activated = rememberDestinationActivated()
                                    val pageUnavailable =
                                        preview?.content == null && preview?.problem != null
                                    val restoringDocument =
                                        actions?.restoring == true ||
                                            model.previewStore.hasPendingZipReturn(entry.source) ||
                                            model.previewStore.hasPendingSqliteReturn(
                                                entry.source,
                                            ) ||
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
                                    val mediaSpeed = rememberArtifactMediaSpeed()
                                    val mediaMuted = rememberArtifactMediaMuted()
                                    remember(mediaOpened, mediaPosition, mediaSpeed, mediaMuted) {
                                        ArtifactPreviewMediaState(
                                            mediaOpened,
                                            mediaPosition,
                                            mediaSpeed,
                                            mediaMuted,
                                        )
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
                            val pendingSqliteReturn =
                                model.previewStore.sqliteReturnFocus?.takeIf {
                                    active &&
                                        it.targetArtifactId == entry.source &&
                                        it.targetOverlayId == null
                                }
                            ArtifactPreview(
                                source = previewSource,
                                position = position,
                                wide = wide && !expanded.value,
                                sourceChat = source?.let { ArtifactSourceChat(it.id, it.title) },
                                restoreSourceFocus = active && restoreSourceFocus,
                                onSourceFocusRestored = finishSourceReturn,
                                onSource = {
                                    if (index == settledPage && source != null) {
                                        openSource(source)
                                    }
                                },
                                chrome = pageChrome,
                                onBrowserLaunchFailure =
                                    export.onBrowserLaunchFailure.takeIf { active },
                                modifier = pagingModifier,
                                active = active,
                                paging = paging,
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
                                onOpenSqliteObject = { databaseName, schemaObject ->
                                    if (
                                        model.previewStore.openRootSqliteTableOverlay(
                                            artifactId = entry.source,
                                            databaseName = databaseName,
                                            schemaObject = schemaObject,
                                            initiallyExpanded = expanded.value,
                                        )
                                    ) {
                                        export.leavePreview()
                                    }
                                },
                                sqliteReturnFocusKey = pendingSqliteReturn?.objectKey,
                                onConsumeSqliteReturnFocus = {
                                    if (pendingSqliteReturn != null) {
                                        model.previewStore.consumeSqliteReturnFocus(
                                            pendingSqliteReturn,
                                        )
                                    }
                                },
                                onOpenWith = toolbarOpenWith.takeIf { active },
                                openWithEnabled = export.enabled,
                                find = find.takeIf { active },
                                textSelectionModifier =
                                    rememberArtifactTextSelectionModifier(
                                        quoteTarget,
                                        leaveForQuote,
                                    ),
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
    val item = entry.item
    return if (
        threadId != null &&
            (item == null ||
                parsePreviewTarget(id).isVisualChatAttachment ||
                item.thumbnail == null)
    ) {
        val thumbnailSource = remember(id) { inlineImageSource(id) ?: id }
        remember(model, threadId, thumbnailSource) {
                model.inlineImages.observeThumbnail(threadId, thumbnailSource)
            }
            .collectAsStateWithLifecycle(model.inlineImages.thumbnail(threadId, thumbnailSource))
            .value
    } else {
        item?.thumbnail?.let { model.rememberThumbnail(it, item, cacheOnly = true) }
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
                stringResource(ArtifactsR.string.artifact_catalog_page_failed),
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
