package ai.okou.android.artifacts

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadProgress
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouNavDisplay
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PreserveReturnRowPosition
import ai.okou.android.R
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceToolDirectoryRow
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
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.rememberArtifactPageState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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
                    else -> R.string.artifact_title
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
    val query = remember(threadId) { ArtifactQuery(chatThreadId = threadId) }
    val state by
        remember(model, query) { model.observeCatalog(query) }.collectAsStateWithLifecycle()
    val page = rememberArtifactPageState { id ->
        model.observePreview(id).value?.info?.item?.kind
    }
    val focusReturn = remember(model, threadId) { DirectoryReturnFocus() }
    val inputMode = LocalInputModeManager.current
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    val position = rememberLazyListState()
    val matchesQuery = state.query == query
    val failure = state.failedRead.takeIf { matchesQuery }
    val unavailable =
        when {
            history.phase == HistoryPhase.Missing -> ArtifactCatalogFailure.ChatUnavailable
            failure == ArtifactCatalogFailure.Denied ||
                failure == ArtifactCatalogFailure.ChatUnavailable ||
                failure == ArtifactCatalogFailure.Missing -> failure
            else -> null
        }
    val interactive = LocalDestinationInteractive.current
    val selected = page.selectedId.takeIf { unavailable == null }
    val gallery =
        (if (interactive) model.previewVisit else retainedPreviewVisit ?: model.previewVisit)
            ?.takeIf { it.initialLink == selected }
    val refreshAnnouncements = remember(model, query) { PaneReadAnnouncements() }
    val references = history.transcript?.resources.takeIf { unavailable == null }
    val workflowIds = references?.workflowIds.orEmpty().takeIf { onOpenWorkflow != null }.orEmpty()
    LaunchedWhenInteractive(unavailable) {
        if (unavailable != null) {
            page.selectedId = null
            page.openingRow = null
            page.catalogOpening = null
            page.restoreSourceArtifactId = null
            chatReturn?.onArtifactSelected(null)
            model.showArtifactVisit(null)
        }
    }
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(model, threadId) {
            model.setActive(true, query)
            onPauseOrDispose { model.setActive(false) }
        }
    }
    LaunchedWhenInteractive(model, selected, gallery, threadId) {
        if (gallery == null) model.select(selected, sourceChatId = threadId)
    }
    LaunchedWhenInteractive(model, threadId, workflowIds) {
        model.relatedWorkflowIds(threadId, workflowIds)
    }
    LaunchedWhenInteractive(focusReturn, resourceFocusKey, selected) {
        if (selected == null && resourceFocusKey != null) {
            focusReturn.returningFrom(
                resourceFocusKey,
                inputMode.inputMode,
                keyboardOnly = false,
                previousIndex = page.openingRow?.index,
                rowOffset = page.openingRow?.offset,
            )
            page.openingRow = null
            onResourceFocusTaken()
        }
    }

    fun back() {
        if (selected == null) onClose()
        else {
            focusReturn.returningFrom(
                selected,
                inputMode.inputMode,
                keyboardOnly = false,
                previousIndex = page.openingRow?.index,
                rowOffset = page.openingRow?.offset,
            )
            page.selectedId = null
            page.openingRow = null
            page.catalogOpening = null
            page.restoreSourceArtifactId = null
            chatReturn?.onArtifactSelected(null)
            model.showArtifactVisit(null)
            model.select(null)
        }
    }

    val opening = page.catalogOpening
    val destination =
        when {
            unavailable != null -> ResourcesPage.Unavailable(unavailable)
            selected != null ->
                ResourcesPage.Preview(
                    selected,
                    openingMode =
                        opening?.mode
                            ?: if (gallery?.opensImage == true) ArtifactPreviewMode.Image
                            else ArtifactPreviewMode.Standard,
                )
            else -> ResourcesPage.List
        }
    val backStack =
        if (destination is ResourcesPage.Preview) listOf(ResourcesPage.List, destination)
        else listOf(destination)
    val showingPreview = destination is ResourcesPage.Preview
    LiveDestinationBackHandler(enabled = handleRootBack && !showingPreview, onBack = ::back)
    OkouNavDisplay<ResourcesPage>(
        backStack = backStack,
        modifier = Modifier.fillMaxSize(),
        // Opening-kind metadata chooses motion without changing the preview's state identity.
        contentKey = { if (it is ResourcesPage.Preview) it.id else it },
        onBack = if (showingPreview) ::back else null,
        pauseOnDrag = showingPreview,
        transition = { from, to, stackDirection ->
            stackDirection?.let { direction ->
                val preview =
                    (if (direction == WorkspacePageDirection.Push) to else from)
                        as? ResourcesPage.Preview
                artifactPreviewTransition(
                    direction,
                    preview?.openingMode == ArtifactPreviewMode.Image,
                )
            }
        },
    ) { entry ->
        when (entry) {
            is ResourcesPage.Unavailable ->
                UnavailableResources(
                    entry.failure,
                    focusReturn,
                    position,
                    wide,
                    ::back,
                )
            is ResourcesPage.Preview ->
                ArtifactSelectionPreview(
                    model,
                    page = page,
                    selectedId = entry.id,
                    wide = wide,
                    saveLauncher = saveLauncher,
                    onBack = ::back,
                    backLabel = R.string.chat_resources_back,
                    threads = threads,
                    onSource = onSource,
                    scopeTitle = stringResource(R.string.chat_resources),
                    openingMode = entry.openingMode,
                    chatReturn = chatReturn,
                    retainedPreviewVisit = retainedPreviewVisit,
                    quoteHandler = quoteHandler,
                    forwardQuoteToDocumentOverlay = quoteHandler != null,
                )
            ResourcesPage.List ->
                ChatResourcesList(
                    model,
                    state,
                    page,
                    threadId,
                    query,
                    history,
                    focusReturn,
                    position,
                    wide,
                    refreshAnnouncements,
                    availableRelatedChats,
                    onOpenLink,
                    onOpenWorkflow,
                    ::back,
                )
        }
    }
}

private sealed interface ResourcesPage {
    data object List : ResourcesPage

    data class Preview(
        val id: String,
        val openingMode: ArtifactPreviewMode = ArtifactPreviewMode.Standard,
    ) : ResourcesPage

    data class Unavailable(val failure: ArtifactCatalogFailure) : ResourcesPage
}

@Composable
private fun UnavailableResources(
    unavailable: ArtifactCatalogFailure,
    focusReturn: DirectoryReturnFocus,
    position: LazyListState,
    wide: Boolean,
    back: () -> Unit,
) {
    val rowFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    Column(
        Modifier.fillMaxSize()
            .restoreDirectoryFocus(focusReturn, true, position, rowFocus, backFocus, false)
            .testTag("chat_artifact_resources"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        WorkspaceDetailTopBar(
            title = stringResource(R.string.chat_resources),
            onBack = back,
            backLabel = stringResource(UiR.string.okou_back),
            horizontalInset = resourcesToolbarInset(wide),
            backModifier = Modifier.focusRequester(backFocus),
        )
        ArtifactInitialReadFailure(unavailable, Modifier.widthIn(max = 768.dp).weight(1f))
    }
}

private fun resourcesToolbarInset(wide: Boolean): Dp = if (wide) 28.dp else 12.dp

@Composable
private fun ChatResourcesList(
    model: ArtifactCatalogModel,
    state: ArtifactCatalogState,
    page: ArtifactPageState,
    threadId: String,
    query: ArtifactQuery,
    history: ConversationUiState,
    focusReturn: DirectoryReturnFocus,
    position: LazyListState,
    wide: Boolean,
    refreshAnnouncements: PaneReadAnnouncements,
    availableRelatedChats: Map<String, String?>,
    onOpenLink: (ConversationLink, String) -> Unit,
    onOpenWorkflow: ((String, String) -> Unit)?,
    back: () -> Unit,
) {
    val rowFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    val matchesQuery = state.query == query
    val failure = state.failedRead.takeIf { matchesQuery }
    val references = history.transcript?.resources
    val workflowIds = references?.workflowIds.orEmpty().takeIf { onOpenWorkflow != null }.orEmpty()
    fun recordOpeningRow(key: String) {
        focusReturn.cancel()
        val row = position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
        page.openingRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
    }
    val result = state.page.takeIf { matchesQuery }
    val artifacts = result?.items.orEmpty()
    val reading = state.reading.takeIf { matchesQuery }
    val related = state.relatedChats.takeIf { matchesQuery }
    val workflows = state.workflows.takeIf { matchesQuery && workflowIds.isNotEmpty() }
    val workflowRows = workflows?.confirmed?.items.orEmpty().filter { it.id in workflowIds }
    val showWorkflowSkeleton =
        rememberContentReadSkeleton(
            workflows?.readStart.takeIf { workflows?.confirmed == null },
        )
    val external = references?.origin as? ChatResourceOrigin.External
    val externalTitle = external?.displayName()
    val forwarded =
        (references?.origin as? ChatResourceOrigin.Forwarded)?.takeIf {
            it.threadId != threadId &&
                it.threadId in availableRelatedChats &&
                related?.failure != RelatedChatReadFailure.AccessLost &&
                related?.confirmed?.unavailable(it.threadId) != true
        }
    val relatedRows =
        remember(related?.confirmed, availableRelatedChats, forwarded) {
            related?.confirmed?.rows().orEmpty().filter {
                it.threadId in availableRelatedChats && it.threadId != forwarded?.threadId
            }
        }
    val relatedError =
        when (related?.failure) {
            RelatedChatReadFailure.Temporary -> ArtifactsR.string.chat_resources_related_load_failed
            RelatedChatReadFailure.AccessLost -> R.string.chat_resources_related_access_lost
            null -> null
        }
    val showRelatedSkeleton =
        rememberContentReadSkeleton(
            related?.readStart.takeIf {
                related?.confirmed == null && (result != null || failure != null)
            },
        )
    val showSkeleton = rememberArtifactCatalogSkeleton(state.takeIf { matchesQuery })
    val historyStale =
        references != null && history.phase == HistoryPhase.Loading && history.refreshStartedStale
    val dates = rememberLocalActivityDates()
    val historySettled = history.transcript != null || history.phase == HistoryPhase.Failed
    val confirmedRelated = related?.confirmed
    val allResourcesEmpty =
        result?.items?.isEmpty() == true &&
            result.nextCursor == null &&
            references != null &&
            externalTitle == null &&
            forwarded == null &&
            confirmedRelated?.created != null &&
            confirmedRelated.communicating != null &&
            relatedRows.isEmpty() &&
            relatedError == null &&
            (workflowIds.isEmpty() ||
                workflows?.confirmedIds == workflowIds && workflowRows.isEmpty())
    val hasResourceHeading = !allResourcesEmpty && (result != null || failure == null)
    val returnRequest = focusReturn.pending
    val restoreRow = returnRequest?.rowKey
    val returnRow = restoreRow?.let { key ->
        resourceReturnRow(
            key = key,
            allResourcesEmpty = allResourcesEmpty,
            hasResourceHeading = hasResourceHeading,
            showSkeleton = showSkeleton,
            initialFailure = failure == ArtifactCatalogFailure.Initial,
            emptyArtifacts = result?.items?.isEmpty() == true,
            artifacts = artifacts,
            hasPageFeedback =
                failure == ArtifactCatalogFailure.More || reading == ArtifactCatalogRead.More,
            hasOrigin = external != null && externalTitle != null,
            originClickable = external?.sourceLink() != null,
            workflowRows = workflowRows,
            showWorkflowSkeleton = showWorkflowSkeleton,
            workflowsFailed = workflows?.failed == true,
            forwarded = forwarded,
            relatedRows = relatedRows,
            showRelatedSkeleton = showRelatedSkeleton,
            relatedError = relatedError != null,
        )
    }
    val targetReady =
        when {
            restoreRow == null -> false
            restoreRow.startsWith("workflow:") ->
                historySettled &&
                    (workflowIds.isEmpty() ||
                        workflows?.confirmed != null ||
                        workflows?.failed == true ||
                        workflows?.denied == true)
            restoreRow.startsWith("related:") ->
                forwarded?.threadId == restoreRow.substringAfter(':') ||
                    related?.confirmed != null ||
                    related?.failure != null ||
                    history.phase == HistoryPhase.Failed
            restoreRow == "origin-external" -> historySettled
            else -> result != null || failure != null
        }
    val targetAvailable = returnRow != null
    val canChooseAlternative = returnRequest != null && !targetAvailable
    val artifactsRefreshing =
        reading == ArtifactCatalogRead.Refreshing || reading == ArtifactCatalogRead.SyncingStale
    val workflowsRefreshing = workflows?.checking == true || workflows?.syncingStale == true
    val relatedRefreshing = related?.checking == true || related?.syncingStale == true
    val returnRefreshing =
        when (val key = returnRow?.key) {
            null -> false
            else ->
                when {
                    key.startsWith("workflow:") -> artifactsRefreshing || workflowsRefreshing
                    key.startsWith("related:") ->
                        artifactsRefreshing || workflowsRefreshing || relatedRefreshing
                    else -> artifactsRefreshing
                }
        }
    @Composable
    fun resourceRowFocus(key: String, clickable: Boolean = true): Modifier =
        when {
            !clickable -> Modifier
            returnRequest != null && key == returnRow?.key ->
                Modifier.then(PreserveReturnRowPosition).focusRequester(rowFocus).onFocusChanged {
                    if (!it.hasFocus && returnRequest.refreshRow?.key == key) {
                        val stillPresent =
                            when {
                                key.startsWith("workflow:") ->
                                    model
                                        .observeCatalog(query)
                                        .value
                                        .workflows
                                        .confirmed
                                        ?.items
                                        ?.any { item ->
                                            item.id in workflowIds && "workflow:${item.id}" == key
                                        } == true
                                key.startsWith("related:") -> {
                                    val relatedId = key.substringAfter(':')
                                    val latestRelated =
                                        model.observeCatalog(query).value.relatedChats
                                    val forwardedStillPresent =
                                        forwarded?.threadId == relatedId &&
                                            relatedId in availableRelatedChats &&
                                            latestRelated.failure !=
                                                RelatedChatReadFailure.AccessLost &&
                                            latestRelated.confirmed?.unavailable(relatedId) != true
                                    forwardedStillPresent ||
                                        latestRelated.confirmed?.rows()?.any { peer ->
                                            peer.threadId in availableRelatedChats &&
                                                peer.threadId == relatedId
                                        } == true
                                }
                                else -> true
                            }
                        if (stillPresent) focusReturn.finish(returnRequest)
                    }
                }
            canChooseAlternative ->
                with(focusReturn) { PreserveReturnRowPosition.alternativeRow(key) }
            else -> Modifier
        }
    LoadNextArtifactPage(
        position,
        result.takeIf { reading == null && failure == null },
        model::loadNext,
    )
    Column(
        Modifier.fillMaxSize()
            .restoreDirectoryFocus(
                focusReturn,
                targetReady,
                position,
                rowFocus,
                backFocus,
                targetAvailable,
                requestMissingRowAlternative = { request ->
                    canChooseAlternative &&
                        focusReturn.requestNearestVisibleRow(position, request.previousIndex)
                },
                revealRow = returnRow,
                refreshInProgress = returnRefreshing,
            )
            .testTag("chat_artifact_resources"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        WorkspaceDetailTopBar(
            title = stringResource(R.string.chat_resources),
            onBack = back,
            backLabel = stringResource(UiR.string.okou_back),
            horizontalInset = resourcesToolbarInset(wide),
            backModifier = Modifier.focusRequester(backFocus),
        )
        if (
            result == null &&
                failure != null &&
                externalTitle == null &&
                workflowRows.isEmpty() &&
                workflows?.failed != true &&
                !showWorkflowSkeleton &&
                forwarded == null &&
                relatedRows.isEmpty() &&
                relatedError == null &&
                !showRelatedSkeleton
        ) {
            ArtifactInitialReadFailure(
                failure,
                Modifier.widthIn(max = 768.dp).weight(1f),
            )
            return@Column
        }
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.TopCenter,
        ) {
            val topPadding = if (hasResourceHeading) 8.dp else 12.dp
            val bottomPadding = 24.dp
            val viewport = (maxHeight - topPadding - bottomPadding).coerceAtLeast(0.dp)
            LazyColumn(
                state = position,
                modifier =
                    Modifier.widthIn(max = 768.dp).fillMaxSize().testTag("chat_resources_list"),
                contentPadding = PaddingValues(top = topPadding, bottom = bottomPadding),
            ) {
                if (allResourcesEmpty) {
                    item(key = "chat_resources_empty") {
                        ContentEmpty(
                            R.string.chat_resources_empty,
                            viewport,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                    return@LazyColumn
                }
                if (hasResourceHeading)
                    item(key = "resource-heading") {
                        WorkspaceSearchGroupHeading(
                            stringResource(R.string.artifact_title),
                            Modifier.padding(horizontal = 16.dp),
                            topPadding = 0.dp,
                        )
                    }
                if (showSkeleton) {
                    val count = 3
                    items(count) { index ->
                        ArtifactRowPlaceholder(
                            chatResources = true,
                            segmented = SegmentedRowPosition(index, count),
                        )
                    }
                }
                if (failure == ArtifactCatalogFailure.Initial) {
                    item(key = "resource-read-failure") {
                        ArtifactReadNotice(
                            failure.label(chatResources = true),
                            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        )
                    }
                }
                if (result?.items?.isEmpty() == true) {
                    item {
                        ArtifactReadNotice(
                            ArtifactsR.string.artifact_empty,
                            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
                val loadingMoreArtifacts =
                    reading == ArtifactCatalogRead.More &&
                        failure != ArtifactCatalogFailure.More &&
                        artifacts.isNotEmpty()
                val artifactSegmentCount = artifacts.size + if (loadingMoreArtifacts) 1 else 0
                itemsIndexed(artifacts, key = { _, it -> it.id }) { index, item ->
                    val focusModifier =
                        when {
                            returnRequest != null && item.id == returnRow?.key ->
                                Modifier.artifactReturnRowFocus(
                                    focusReturn,
                                    returnRequest,
                                    rowFocus,
                                    item.id,
                                    model,
                                    query,
                                )
                            canChooseAlternative ->
                                with(focusReturn) {
                                    PreserveReturnRowPosition.alternativeRow(item.id)
                                }
                            else -> Modifier
                        }
                    ChatResourceRow(
                        item.title,
                        stringResource(
                            UiR.string.artifact_metadata,
                            stringResource(item.kind.label()),
                            dates.timestamp(checkNotNull(item.createdAt)),
                        ),
                        item.kind.icon(),
                        SegmentedRowPosition(index, artifactSegmentCount),
                        focusModifier,
                    ) {
                        recordOpeningRow(item.id)
                        val visit = artifacts.artifactVisit(item.id, query, result?.nextCursor)
                        model.showArtifactVisit(visit)
                        page.catalogOpening = ArtifactCatalogOpening(query, item.kind.previewMode())
                        page.selectedId = item.id
                        page.restoreSourceArtifactId = null
                        model.select(item.id, item, sourceChatId = threadId)
                    }
                }
                if (failure == ArtifactCatalogFailure.More || reading == ArtifactCatalogRead.More) {
                    item(key = "resource-page-feedback") {
                        ArtifactRowPlaceholder(
                            segmented =
                                if (loadingMoreArtifacts) {
                                    SegmentedRowPosition(artifacts.size, artifactSegmentCount)
                                } else {
                                    SegmentedRowPosition(0, 1)
                                },
                            chatResources = true,
                            pageFailed = failure == ArtifactCatalogFailure.More,
                            topOffset =
                                if (loadingMoreArtifacts || artifacts.isEmpty()) 0.dp
                                else ListItemDefaults.SegmentedGap,
                        )
                    }
                }
                if (external != null && externalTitle != null) {
                    item(key = "origin-heading") {
                        WorkspaceSearchGroupHeading(
                            stringResource(R.string.chat_resources_origin),
                            Modifier.padding(horizontal = 16.dp),
                            topPadding = 12.dp,
                        )
                    }
                    item(key = "origin-external") {
                        val link = remember(external) { external.sourceLink() }
                        ChatResourceRow(
                            externalTitle,
                            null,
                            if (external.kind == "mcp") R.drawable.ic_extension
                            else UiR.drawable.okou_ic_chat_bubble,
                            SegmentedRowPosition(0, 1),
                            resourceRowFocus("origin-external", clickable = link != null),
                            trailingIcon = UiR.drawable.okou_ic_open_in_new,
                            onClick =
                                link?.let {
                                    {
                                        recordOpeningRow("origin-external")
                                        onOpenLink(it, "origin-external")
                                    }
                                },
                        )
                    }
                }
                if (
                    workflowRows.isNotEmpty() || showWorkflowSkeleton || workflows?.failed == true
                ) {
                    item(key = "workflows-heading") {
                        WorkspaceSearchGroupHeading(
                            stringResource(R.string.chat_resources_workflows),
                            Modifier.padding(horizontal = 16.dp),
                            topPadding = 12.dp,
                        )
                    }
                    itemsIndexed(workflowRows, key = { _, it -> "workflow:${it.id}" }) {
                        index,
                        workflow ->
                        val key = "workflow:${workflow.id}"
                        ChatResourceRow(
                            workflow.title.ifBlank {
                                stringResource(WorkflowsR.string.workspace_workflows)
                            },
                            stringResource(WorkflowsR.string.workflow_automations),
                            UiR.drawable.okou_ic_account_tree,
                            SegmentedRowPosition(index, workflowRows.size),
                            resourceRowFocus(key),
                        ) {
                            recordOpeningRow(key)
                            onOpenWorkflow?.invoke(workflow.id, key)
                        }
                    }
                    if (showWorkflowSkeleton)
                        item(key = "workflows-loading") {
                            ArtifactRowPlaceholder(
                                chatResources = true,
                                segmented = SegmentedRowPosition(0, 1),
                            )
                        }
                    if (workflows?.failed == true)
                        item(key = "workflows-read-failure") {
                            ArtifactReadNotice(
                                ArtifactsR.string.chat_resources_workflows_load_failed,
                                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                            )
                        }
                }
                if (
                    forwarded != null ||
                        relatedRows.isNotEmpty() ||
                        relatedError != null ||
                        showRelatedSkeleton
                ) {
                    item(key = "related-heading") {
                        WorkspaceSearchGroupHeading(
                            stringResource(R.string.chat_resources_related),
                            Modifier.padding(horizontal = 16.dp),
                            topPadding = 12.dp,
                        )
                    }
                    val relatedOffset = if (forwarded != null) 1 else 0
                    val relatedCount =
                        relatedOffset + relatedRows.size + if (showRelatedSkeleton) 1 else 0
                    if (forwarded != null) {
                        val key = "related:${forwarded.threadId}"
                        item(key = key) {
                            ChatResourceRow(
                                availableRelatedChats[forwarded.threadId]?.takeIf {
                                    it.isNotBlank()
                                } ?: stringResource(UiR.string.composer_new),
                                stringResource(R.string.chat_resources_origin),
                                UiR.drawable.okou_ic_chat,
                                SegmentedRowPosition(0, relatedCount),
                                resourceRowFocus(key),
                            ) {
                                recordOpeningRow(key)
                                onOpenLink(
                                    forwarded.link(),
                                    key,
                                )
                            }
                        }
                    }
                    itemsIndexed(relatedRows, key = { _, it -> "related:${it.threadId}" }) {
                        index,
                        peer ->
                        val key = "related:${peer.threadId}"
                        ChatResourceRow(
                            peer.title?.takeIf { it.isNotBlank() }
                                ?: stringResource(UiR.string.composer_new),
                            null,
                            UiR.drawable.okou_ic_chat,
                            SegmentedRowPosition(index + relatedOffset, relatedCount),
                            resourceRowFocus(key),
                        ) {
                            recordOpeningRow(key)
                            onOpenLink(ConversationLink.Chat(peer.threadId, null), key)
                        }
                    }
                    if (showRelatedSkeleton)
                        item(key = "related-loading") {
                            ArtifactRowPlaceholder(
                                segmented =
                                    SegmentedRowPosition(
                                        relatedOffset + relatedRows.size,
                                        relatedCount,
                                    ),
                                chatResources = true,
                                hasSubtitle = false,
                            )
                        }
                    if (relatedError != null)
                        item(key = "related-read-failure") {
                            ArtifactReadNotice(
                                relatedError,
                                Modifier.padding(
                                    start = 16.dp,
                                    top = if (relatedCount > 0) 12.dp else 0.dp,
                                    end = 16.dp,
                                    bottom = 12.dp,
                                ),
                            )
                        }
                }
            }
            key(model, threadId) {
                ContentReadProgress(
                    R.string.chat_resources_syncing,
                    visible =
                        reading == ArtifactCatalogRead.SyncingStale ||
                            related?.syncingStale == true ||
                            workflows?.syncingStale == true ||
                            historyStale,
                )
            }
            ResourcesRefreshFeedbackHost(
                artifactFailure = state.refreshFailure.takeIf { matchesQuery },
                workflowFailure = workflows?.refreshFailure,
                relatedFailure = related?.refreshFailure,
                announcements = refreshAnnouncements,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

internal fun resourceReturnRow(
    key: String,
    allResourcesEmpty: Boolean,
    hasResourceHeading: Boolean,
    showSkeleton: Boolean,
    initialFailure: Boolean,
    emptyArtifacts: Boolean,
    artifacts: List<ArtifactItem>,
    hasPageFeedback: Boolean,
    hasOrigin: Boolean,
    originClickable: Boolean,
    workflowRows: List<WorkflowResource>,
    showWorkflowSkeleton: Boolean,
    workflowsFailed: Boolean,
    forwarded: ChatResourceOrigin.Forwarded?,
    relatedRows: List<RelatedChatResource>,
    showRelatedSkeleton: Boolean,
    relatedError: Boolean,
): RowPosition? {
    if (allResourcesEmpty) return null
    var index = 0
    if (hasResourceHeading) index++
    if (showSkeleton) index += 3
    if (initialFailure) index++
    if (emptyArtifacts) index++
    val artifactIndex = artifacts.indexOfFirst { it.id == key }
    if (artifactIndex >= 0) return RowPosition(key, index + artifactIndex)
    index += artifacts.size
    if (hasPageFeedback) index++
    if (hasOrigin) {
        index++
        if (key == "origin-external" && originClickable) return RowPosition(key, index)
        index++
    }
    if (workflowRows.isNotEmpty() || showWorkflowSkeleton || workflowsFailed) {
        index++
        val workflowIndex = workflowRows.indexOfFirst { "workflow:${it.id}" == key }
        if (workflowIndex >= 0) return RowPosition(key, index + workflowIndex)
        index += workflowRows.size
        if (showWorkflowSkeleton) index++
        if (workflowsFailed) index++
    }
    if (forwarded != null || relatedRows.isNotEmpty() || relatedError || showRelatedSkeleton) {
        index++
        if (forwarded != null) {
            if (key == "related:${forwarded.threadId}") return RowPosition(key, index)
            index++
        }
        val relatedIndex = relatedRows.indexOfFirst { "related:${it.threadId}" == key }
        if (relatedIndex >= 0) return RowPosition(key, index + relatedIndex)
    }
    return null
}

@Composable
private fun ChatResourceRow(
    title: String,
    subtitle: String?,
    @androidx.annotation.DrawableRes icon: Int,
    position: SegmentedRowPosition,
    modifier: Modifier,
    @androidx.annotation.DrawableRes trailingIcon: Int = UiR.drawable.okou_ic_chevron_right,
    onClick: (() -> Unit)?,
) {
    WorkspaceToolDirectoryRow(
        title = title,
        selected = false,
        onClick = onClick,
        modifier = modifier,
        segmented = position,
        trailingIcon = trailingIcon,
        leading = { Icon(painterResource(icon), null, Modifier.size(20.dp)) },
        supportingContent = subtitle?.let { { Text(it) } },
    )
}
