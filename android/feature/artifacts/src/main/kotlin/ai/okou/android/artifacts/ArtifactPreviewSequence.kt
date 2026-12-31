package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPagerSettlement
import ai.okou.android.rememberReducedMotion
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.state.rememberSavedFloat
import ai.okou.android.state.rememberSavedLong
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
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

data class StandalonePreviewOptions(
    val fallbackMode: ArtifactPreviewMode,
    val startupLoading: Boolean? = null,
    val startupBackFocus: ArtifactPreviewBackFocus? = null,
)

/**
 * Renders the settled visit and its neighbors. Selection callbacks receive null when quoting is
 * inactive.
 */
@Composable
internal fun ArtifactPreviewPages(
    model: ArtifactCatalogModel,
    visit: ArtifactPreviewVisit,
    wide: Boolean,
    onBack: () -> Unit,
    @StringRes backLabel: Int,
    page: ArtifactPageState,
    saveLauncher: ActivityResultLauncher<Intent>,
    resolveSourceChat: (String) -> ArtifactSourceChat?,
    onSource: ((ArtifactChatSourceRequest) -> Unit)?,
    @StringRes unavailableChatLabel: Int,
    scopeTitle: String?,
    overlay: ArtifactDocumentOverlay.Visit?,
    chatReturn: ArtifactChatReturnChannel?,
    standalone: StandalonePreviewOptions?,
    findStore: PreviewFindStore,
    allowQuote: Boolean,
    textSelectionModifier:
        @Composable
        (ArtifactPreviewState?, () -> Unit) -> (@Composable (SelectionState) -> Modifier)?,
    pdfSelectionQuote: @Composable (ArtifactPreviewState?, () -> Unit) -> PdfSelectionQuoteAction?,
    onRetry: (() -> Unit)? = null,
) {
    val isStandalone = standalone != null
    // The preview slot can host another visit. Resume only this visit's settled page.
    val pager =
        remember(visit, visit.removals) { PagerState(visit.selectedIndex) { visit.entries.size } }
    val settlement = rememberPagerSettlement(pager)
    val currentSettlement by rememberUpdatedState(settlement)
    val expanded = rememberSavedBoolean(overlay?.initiallyExpanded == true)
    val settledPage = settlement.settledPage
    val paging = !settlement.isSettled
    // Read the same live entries as pageCount, including appends before recomposition.
    val pageKey = visit::pageKey
    val selectedEntry = visit.entries[settledPage]
    val selected = selectedEntry.source
    if (isStandalone && model.previewStore.removedSelection == selected) {
        LaunchedWhenInteractive(model, selected) { onBack() }
        return
    }
    val activeKey = visit to pageKey(settledPage)
    val find = rememberPreviewFindController(pageKey = activeKey, store = findStore)
    // A chat file's address carries its name, so the bar has it before the file is read.
    val selectedName =
        remember(selected) {
            (parsePreviewTarget(selected) as? PreviewTarget.ChatAttachment)?.attachment?.filename
        }
    val restoreSourceFocus = page.restoreSourceArtifactId == selected
    var pendingSourceReturn by remember(activeKey) { mutableStateOf(restoreSourceFocus) }
    val current by rememberPreviewState(model, selected)
    val currentMarkdown = (current?.content as? ArtifactContent.Text)?.markdown
    val mode =
        resolveArtifactPreviewMode(
            current,
            standalone?.fallbackMode ?: selectedEntry.previewMode,
            selected,
        )
    val image = mode == ArtifactPreviewMode.Image
    val pdf = mode == ArtifactPreviewMode.Pdf
    val hostedWeb = mode == ArtifactPreviewMode.HostedWeb
    val fullViewport = mode.isFullViewport
    val context = LocalContext.current
    var pdfPagingLocked by remember(activeKey) { mutableStateOf(false) }
    val currentUnavailable = current?.problem.isImageUnavailable
    val original = current?.access?.save.takeUnless { currentUnavailable }
    val allowOpenWith =
        !hostedWeb && current?.content.allowsExternalOpen(archive = current?.isZip == true)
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
        selected,
        currentMarkdown?.revision,
        currentHasContent,
        currentUnavailableForReturn,
    ) {
        chatReturn?.reconcile(
            selected,
            currentMarkdown?.revision,
            currentHasContent,
            currentUnavailableForReturn,
        )
    }
    val unavailableChat =
        chatReturn?.pending?.takeIf {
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
            export.onLinkCopyFeedback(CopyFeedbackNotice(unavailableChatLabel, isError = true))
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
    LaunchedWhenInteractive(chatReturn, selected) {
        chatReturn?.onArtifactSelected(selected)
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
                overlay = overlay != null,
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
    fun authorizedSourceChat(preview: ArtifactPreviewState?): ArtifactSourceChat? =
        if (onSource == null) null else preview?.info?.sourceChatId?.let(resolveSourceChat)
    fun openSource(source: ArtifactSourceChat) {
        val handler = onSource ?: return
        export.leavePreview()
        page.restoreSourceArtifactId = selected
        pendingSourceReturn = true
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
    val finishViewportReturn: () -> Unit = {
        pendingSourceReturn = false
        finishSourceReturn()
    }
    val toolbarSource = authorizedSourceChat(current)
    val browserUrl = current?.info?.browserUrl.takeUnless { currentUnavailable }
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current.takeUnless { fullViewport }
    val browserFocus =
        rememberBrowserReturnFocus(
            enabled = true,
            hasBrowserUrl = browserUrl != null,
            resetKey = selected,
        )
    val onOpenInBrowser = browserUrl?.let { url ->
        {
            pendingSourceReturn = false
            browserFocus.launch(
                context,
                url,
                export.onBrowserLaunchFailure,
                authenticatedWebOpener,
                current?.item?.title.orEmpty(),
            )
        }
    }
    val toolbarSave = if (hostedWeb) null else original?.let { { export.save(it) } }
    val toolbarShare = if (hostedWeb) null else export.share
    val toolbarOpenWith = export.openWith
    val linkSource = current?.linkSource.takeUnless { currentUnavailable }
    val actionItem =
        current
            ?.takeIf { it.access != null || it.content != null }
            ?.info
            ?.item
            ?.takeUnless {
                currentUnavailable || selectedEntry.localFile != null || it.id != selected
            }
    val target = remember(model, selected) { parsePreviewTarget(selected, model::parseArtifact) }
    val artifactActions =
        if (
            actionItem != null &&
                (target is PreviewTarget.Artifact || target is PreviewTarget.MessageLink)
        ) {
            artifactMenuActions(
                model,
                actionItem,
                link = (target as? PreviewTarget.MessageLink)?.artifact?.canonicalLink,
            ) {
                export.onLinkCopyFeedback(
                    CopyFeedbackNotice(R.string.artifact_favorite_failed, isError = true),
                )
            }
        } else ViewerOverflowActions.None
    val hasMediaActions =
        toolbarSource != null ||
            toolbarOpenWith != null ||
            toolbarShare != null ||
            toolbarSave != null ||
            linkSource != null ||
            onOpenInBrowser != null
    // When the source disappears, the viewport still owns the return even if the page can
    // contribute a details item to the menu.
    val returnSourceToToolbar =
        restoreSourceFocus && (toolbarSource != null || (fullViewport && hasMediaActions))
    val titleFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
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
                activeKey = activeKey,
                itemKey = pageKey,
                expandedState = expanded,
                countMode =
                    if (visit.nextCursor == null) visit.countMode else ViewerCountMode.Unknown,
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
                            resetKey = activeKey,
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
                                saveEnabled = !hostedWeb && export.enabled,
                                onSave = toolbarSave,
                                onShare = toolbarShare,
                                onSource = toolbarSource?.let { { openSource(it) } },
                                links = links,
                                artifactActions = artifactActions,
                                restoreSourceFocus =
                                    returnSourceToToolbar || find.pendingRestoreTriggerFocus,
                                restoreBrowserFocus = browserFocus.shouldRestore(hasMediaActions),
                                onSourceFocusRestored = {
                                    if (returnSourceToToolbar) finishSourceReturn()
                                    if (browserFocus.returned) browserFocus.consume()
                                    if (find.pendingRestoreTriggerFocus) {
                                        find.consumeRestoreTriggerFocus()
                                    }
                                },
                                title =
                                    current?.item?.title
                                        ?: current?.access?.name?.takeIf { it.isNotBlank() }
                                        ?: selectedEntry.item?.title
                                        ?: selectedName
                                        ?: scopeTitle,
                                titleFocus =
                                    titleFocus.takeIf { !fullViewport && currentMarkdown != null },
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
                val preview by rememberPreviewState(model, entry.source)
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
                        recovery =
                            ViewerRecovery(
                                retry =
                                    onRetry ?: { model.previewStore.retryPreview(entry.source) },
                                openWith = toolbarOpenWith.takeIf { active },
                                openWithEnabled = export.enabled,
                            ),
                        onRetryImage =
                            if (
                                active &&
                                    target is PreviewTarget.ChatAttachment &&
                                    target.kind == ArtifactKind.Image &&
                                    !paging &&
                                    LocalDestinationInteractive.current
                            ) {
                                onRetry ?: { model.previewStore.retryImage(entry.source) }
                            } else null,
                    )
                renderPage(index) {
                    val quotePreview = preview.takeIf {
                        allowQuote && active && LocalDestinationInteractive.current
                    }
                    val leaveForQuote = {
                        export.leavePreview()
                        page.restoreSourceArtifactId = null
                        pendingSourceReturn = false
                        model.previewStore.clearDocumentReturn()
                    }
                    // Pictures have a fuller sheet of their own.
                    if (active && entryMode != ArtifactPreviewMode.Image) {
                        ArtifactDetailsAction(preview, authorizedSourceChat(preview))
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
                                    remember(visit, pageKey(index)) {
                                        visit.consumeInitialAutoPlay(index)
                                    }
                                } else false
                            val mediaState =
                                if (!isStandalone && entryMode == ArtifactPreviewMode.Video) {
                                    remember(visit, id) { visit.mediaState(id) }
                                } else null
                            val scrollPosition =
                                if (!isStandalone && entryMode == ArtifactPreviewMode.HostedWeb) {
                                    remember(visit, id) { visit.webScrollState(id) }
                                } else null
                            val restoreSourceViewport =
                                active &&
                                    !hasMediaActions &&
                                    preview?.hasReadResult == true &&
                                    (restoreSourceFocus ||
                                        (pendingSourceReturn &&
                                            preview?.problem.isImageUnavailable &&
                                            !browserFocus.returned &&
                                            !browserFocus.restorePending))
                            val effectiveLocalFile =
                                when (entryMode) {
                                    ArtifactPreviewMode.Pdf ->
                                        entry.localFile.takeIf {
                                            model.previewStore.canUseLocalPdf(id)
                                        }
                                    ArtifactPreviewMode.Image ->
                                        entry.localFile?.takeIf {
                                            model.inlineImages.canUseUploadedVisual(id)
                                        }
                                    ArtifactPreviewMode.Video -> entry.localFile
                                    ArtifactPreviewMode.HostedWeb,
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
                                                    (entryMode == ArtifactPreviewMode.HostedWeb &&
                                                        (browserFocus.returned ||
                                                            browserFocus.restorePending)) ||
                                                    standalone?.startupBackFocus?.isFocused == true)
                                        },
                                        onViewportFocusRestored =
                                            finishViewportReturn.takeIf { restoreSourceViewport },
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
                                        pdfSelectionQuote(quotePreview, leaveForQuote)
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
                                            resolveSourceChat = resolveSourceChat,
                                            unavailableChatLabel = unavailableChatLabel,
                                            onSource = onSource,
                                            active = active,
                                            overlay = overlay,
                                            chatReturn = chatReturn,
                                        )
                                        .withReplyFallback {
                                            titleFocus.restoreFocusIfKeyboard(inputMode)
                                        }
                                else null
                            val pagingModifier =
                                if (active && visit.hasPaging) {
                                    val activated = rememberDestinationActivated()
                                    val pageUnavailable =
                                        preview?.content == null && preview?.problem != null
                                    val restoringDocument =
                                        actions?.restoring == true ||
                                            model.previewStore.overlays.returnFocusFor(
                                                entry.source,
                                            ) != null ||
                                            (overlay == null &&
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
                                    val mediaOpened = rememberSavedBoolean()
                                    val mediaPosition = rememberSavedLong()
                                    val mediaSpeed = rememberSavedFloat(1f)
                                    val mediaMuted = rememberSavedBoolean()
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
                            val pendingReturn =
                                if (active) model.previewStore.overlays.returnFocusFor(entry.source)
                                else null
                            ArtifactPreview(
                                source = previewSource,
                                position = position,
                                wide = wide && !expanded.value,
                                chrome = pageChrome,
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
                                onOpenSqliteObject = { schemaObject ->
                                    if (
                                        model.previewStore.openRootSqliteTableOverlay(
                                            artifactId = entry.source,
                                            schemaObject = schemaObject,
                                            initiallyExpanded = expanded.value,
                                        )
                                    ) {
                                        export.leavePreview()
                                    }
                                },
                                returnFocusKey = pendingReturn?.key,
                                onReturnFocusConsumed = {
                                    if (pendingReturn != null)
                                        model.previewStore.overlays.consumeReturnFocus(
                                            pendingReturn,
                                        )
                                },
                                onOpenWith = toolbarOpenWith.takeIf { active },
                                openWithEnabled = export.enabled,
                                onOpenInBrowser = onOpenInBrowser.takeIf { active },
                                find = find.takeIf { active },
                                textSelectionModifier =
                                    textSelectionModifier(quotePreview, leaveForQuote),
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
                savedPages.SaveableStateProvider(pageKey(index), pageContent)
            }
        }
    }
}

@Composable
private fun ArtifactDetailsAction(preview: ArtifactPreviewState?, source: ArtifactSourceChat?) {
    val item = preview?.item ?: return
    // Nothing is said about a file that is still being read, or that was refused.
    if (preview.content == null || preview.problem != null) return
    val dates = rememberLocalActivityDates()
    PreviewDetailsAction(
        item.title,
        buildList {
            add(PreviewDetail(R.string.artifact_details_kind, stringResource(item.kind.label())))
            item.createdAt?.let {
                add(PreviewDetail(R.string.artifact_details_created, dates.timestamp(it)))
            }
            if (preview.access?.previewOnly == true) {
                add(
                    PreviewDetail(
                        MediaR.string.artifact_details_access,
                        stringResource(MediaR.string.artifact_preview_only),
                    ),
                )
            }
            if (source != null) {
                add(
                    PreviewDetail(
                        R.string.artifact_details_source,
                        source.title?.takeIf { it.isNotBlank() }
                            ?: stringResource(UiR.string.composer_new),
                    ),
                )
            }
        },
    )
}

@Composable
private fun rememberPreviewState(model: ArtifactCatalogModel, source: String) =
    key(model, source) {
        remember { model.observePreview(source) }.collectAsStateWithLifecycle()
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
        key(model, threadId, thumbnailSource) {
            remember { model.inlineImages.observeThumbnail(threadId, thumbnailSource) }
                .collectAsStateWithLifecycle(
                    model.inlineImages.thumbnail(threadId, thumbnailSource),
                )
                .value
        }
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

/**
 * The edge loader floats over the page as iOS draws its loading page (`OkouLoadingRow` in
 * `OkouFloatingPanelStyle`): the floating controls' surface and edge at the 14dp control corner,
 * flat, a 36dp line with 16dp side padding holding a small muted Material spinner, and the failure
 * as one muted Subheadline line in the same panel.
 */
@Composable
private fun PreviewEdgeFeedback(edge: ArtifactPreviewEdge, modifier: Modifier) {
    val interactive = LocalDestinationInteractive.current
    val colors = MaterialTheme.colorScheme
    val panel: @Composable (Modifier, @Composable () -> Unit) -> Unit = { panelModifier, content ->
        Surface(
            panelModifier,
            shape = RoundedCornerShape(OkouRadius.control),
            color = OkouFloatingControlDefaults.containerColor,
            contentColor = colors.onSurfaceVariant,
            content = content,
        )
    }
    when (edge) {
        ArtifactPreviewEdge.Loading -> {
            val label = stringResource(R.string.artifact_preview_loading_more)
            panel(
                modifier
                    .clearAndSetSemantics {
                        contentDescription = label
                        if (interactive) liveRegion = LiveRegionMode.Polite
                    }
                    .testTag("artifact_preview_edge_loading"),
            ) {
                Box(
                    Modifier.heightIn(min = OkouControl.inlineActionHeight)
                        .padding(horizontal = OkouSpace.lg),
                    contentAlignment = Alignment.Center,
                ) {
                    OkouCircularProgressIndicator(
                        modifier = Modifier.size(OkouIconSize.inline),
                        color = colors.onSurfaceVariant,
                        strokeWidth = 2.dp,
                        reducedMotion = rememberReducedMotion(),
                    )
                }
            }
        }
        ArtifactPreviewEdge.Failed -> {
            panel(modifier) {
                Box(
                    Modifier.heightIn(min = OkouControl.inlineActionHeight)
                        .padding(horizontal = OkouSpace.lg),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        stringResource(UiR.string.okou_load_more_failed),
                        if (interactive) {
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        } else Modifier,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        else -> Unit
    }
}
