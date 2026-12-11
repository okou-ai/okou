package ai.okou.android.artifacts

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadProgress
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PreserveReturnRowPosition
import ai.okou.android.R
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspacePageHost
import ai.okou.android.WorkspacePredictiveBackSpec
import ai.okou.android.WorkspaceToolDirectoryMedia
import ai.okou.android.chat.ChatResourceOrigin
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.MessageLinkAnchor
import ai.okou.android.chat.displayName
import ai.okou.android.chat.sourceLink
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.updateFocusOutline
import ai.okou.android.workspaceSegmentedListItemColors
import ai.okou.android.workspaceSegmentedRowPadding
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ChatArtifactLinkPreview(
    model: ArtifactCatalogModel,
    link: String,
    wide: Boolean,
    onClose: () -> Unit,
    threadId: String? = null,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ConfirmedChat) -> Unit)? = null,
    handleSystemBack: Boolean = true,
) {
    val state by model.state.collectAsStateWithLifecycle()
    val initialKind = remember(model, link, threadId) { model.knownArtifactKind(link, threadId) }
    val page = rememberArtifactPageState { id ->
        model.state.value.preview(id)?.info?.item?.kind
    }
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    if (LocalDestinationInteractive.current) {
        LifecycleStartEffect(model, link) {
            model.select(link)
            model.setActive(true, showCatalog = false)
            onStopOrDispose { model.setActive(false) }
        }
    }
    LiveDestinationBackHandler(enabled = handleSystemBack, onBack = onClose)
    Column(Modifier.fillMaxSize()) {
        ArtifactSelectionPreview(
            model,
            state,
            page,
            link,
            wide,
            saveLauncher,
            onClose,
            R.string.back,
            threads = threads,
            onSource = onSource,
            openingIsImage = initialKind == ArtifactKind.Image,
            openingIsVideo = initialKind == ArtifactKind.Video,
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
    onSource: (ConfirmedChat) -> Unit,
    onResourceFocusTaken: () -> Unit,
    onOpenLink: (ConversationLink, String) -> Unit,
    onOpenWorkflow: ((String, String) -> Unit)?,
    viewport: IntSize = currentWindowSizeDp(),
    handleRootBack: Boolean = true,
) {
    val state by model.state.collectAsStateWithLifecycle()
    val query = remember(threadId) { ArtifactQuery(chatThreadId = threadId) }
    val page = rememberArtifactPageState { id ->
        model.state.value.preview(id)?.info?.item?.kind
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
    val selected = page.selectedId.takeIf { unavailable == null }
    val gallery = model.previewVisit?.takeIf { it.initialLink == selected }
    val refreshAnnouncements = remember(model, query) { PaneReadAnnouncements() }
    val references = history.transcript?.resources.takeIf { unavailable == null }
    val workflowIds = references?.workflowIds.orEmpty().takeIf { onOpenWorkflow != null }.orEmpty()
    if (LocalDestinationInteractive.current) {
        LaunchedEffect(unavailable) {
            if (unavailable != null) {
                page.selectedId = null
                page.openingRow = null
                page.catalogOpening = null
                page.restoreSourceArtifactId = null
                model.showArtifactVisit(null)
            }
        }
        LifecycleStartEffect(model, threadId) {
            model.setActive(true, query)
            onStopOrDispose { model.setActive(false) }
        }
        LaunchedEffect(model, selected, gallery) {
            if (gallery == null) model.select(selected)
        }
        LaunchedEffect(model, threadId, workflowIds) {
            model.relatedWorkflowIds(threadId, workflowIds)
        }
        LaunchedEffect(focusReturn, resourceFocusKey, selected) {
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
            model.showArtifactVisit(null)
            model.select(null)
        }
    }

    val opening = page.catalogOpening
    val destination =
        when {
            unavailable != null -> ResourcesPage.Unavailable(unavailable)
            selected != null ->
                ResourcesPage.Preview(selected, opening?.isImage ?: (gallery?.opensImage == true))
            else -> ResourcesPage.List
        }
    val showingPreview = destination is ResourcesPage.Preview
    LiveDestinationBackHandler(enabled = handleRootBack && !showingPreview, onBack = ::back)
    WorkspacePageHost(
        destination,
        viewport,
        Modifier.fillMaxSize(),
        // Opening-kind metadata chooses motion without changing the preview's state identity.
        contentKey = { if (it is ResourcesPage.Preview) it.id else it },
        retainBackPreviews = true,
        captureBackPreview = destination == ResourcesPage.List,
        predictiveBack =
            if (showingPreview) WorkspacePredictiveBackSpec(ResourcesPage.List, onBack = ::back)
            else null,
        transition = { from, to ->
            when {
                from == ResourcesPage.List && to is ResourcesPage.Preview ->
                    artifactPreviewTransition(WorkspacePageDirection.Push, to.opensImage)
                from is ResourcesPage.Preview && to == ResourcesPage.List ->
                    artifactPreviewTransition(WorkspacePageDirection.Pop, from.opensImage)
                else -> null
            }
        },
    ) {
        when (destination) {
            is ResourcesPage.Unavailable ->
                UnavailableResources(
                    destination.failure,
                    focusReturn,
                    position,
                    wide,
                    ::back,
                )
            is ResourcesPage.Preview ->
                ArtifactSelectionPreview(
                    model,
                    state,
                    page,
                    destination.id,
                    wide,
                    saveLauncher,
                    ::back,
                    R.string.chat_resources_back,
                    threads = threads,
                    onSource = onSource,
                    scopeTitle = stringResource(R.string.chat_resources),
                    openingIsImage = opening?.isImage == true,
                    openingIsVideo = opening?.isVideo == true,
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

    data class Preview(val id: String, val opensImage: Boolean) : ResourcesPage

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
            backLabel = stringResource(R.string.back),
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
    val refreshSnackbar =
        rememberResourcesRefreshFeedback(
            state.refreshFailure.takeIf { matchesQuery },
            workflows?.refreshFailure,
            related?.refreshFailure,
            refreshAnnouncements,
        )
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
            RelatedChatReadFailure.Temporary -> R.string.chat_resources_related_load_failed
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
    val allResourcesEmpty =
        result?.items?.isEmpty() == true &&
            result.nextCursor == null &&
            references != null &&
            externalTitle == null &&
            forwarded == null &&
            related?.confirmed?.created != null &&
            related.confirmed.communicating != null &&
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
                        workflows?.failed == true)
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
                                    model.state.value.workflows.confirmed?.items?.any { item ->
                                        item.id in workflowIds && "workflow:${item.id}" == key
                                    } == true
                                key.startsWith("related:") -> {
                                    val relatedId = key.substringAfter(':')
                                    val latestRelated = model.state.value.relatedChats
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
            backLabel = stringResource(R.string.back),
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
                        ResourceHeading(R.string.artifact_title)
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
                            R.string.artifact_empty,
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
                            R.string.artifact_metadata,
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
                        page.catalogOpening =
                            ArtifactCatalogOpening(
                                query,
                                item.kind == ArtifactKind.Image,
                                item.kind == ArtifactKind.Video,
                            )
                        page.selectedId = item.id
                        page.restoreSourceArtifactId = null
                        model.select(item.id, item)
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
                        Spacer(Modifier.height(12.dp))
                        ResourceHeading(R.string.chat_resources_origin)
                    }
                    item(key = "origin-external") {
                        val link = remember(external) { external.sourceLink() }
                        ChatResourceRow(
                            externalTitle,
                            null,
                            if (external.kind == "mcp") R.drawable.ic_extension
                            else R.drawable.ic_chat_bubble,
                            SegmentedRowPosition(0, 1),
                            resourceRowFocus("origin-external", clickable = link != null),
                            trailingIcon = R.drawable.ic_open_in_new,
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
                        Spacer(Modifier.height(12.dp))
                        ResourceHeading(R.string.chat_resources_workflows)
                    }
                    itemsIndexed(workflowRows, key = { _, it -> "workflow:${it.id}" }) {
                        index,
                        workflow ->
                        val key = "workflow:${workflow.id}"
                        ChatResourceRow(
                            workflow.title.ifBlank { stringResource(R.string.workspace_workflows) },
                            stringResource(R.string.workflow_automations),
                            R.drawable.ic_account_tree,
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
                                R.string.chat_resources_workflows_load_failed,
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
                        Spacer(Modifier.height(12.dp))
                        ResourceHeading(R.string.chat_resources_related)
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
                                } ?: stringResource(R.string.chat_untitled),
                                stringResource(R.string.chat_resources_origin),
                                R.drawable.ic_chat,
                                SegmentedRowPosition(0, relatedCount),
                                resourceRowFocus(key),
                            ) {
                                recordOpeningRow(key)
                                onOpenLink(
                                    ConversationLink.Chat(
                                        forwarded.threadId,
                                        MessageLinkAnchor(forwarded.runId, isRun = true),
                                    ),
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
                                ?: stringResource(R.string.chat_untitled),
                            null,
                            R.drawable.ic_chat,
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
            ArtifactRefreshFeedback(refreshSnackbar, Modifier.align(Alignment.BottomCenter))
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
private fun ResourceHeading(@androidx.annotation.StringRes label: Int) {
    Text(
        stringResource(label),
        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ChatResourceRow(
    title: String,
    subtitle: String?,
    @androidx.annotation.DrawableRes icon: Int,
    position: SegmentedRowPosition,
    modifier: Modifier,
    @androidx.annotation.DrawableRes trailingIcon: Int = R.drawable.ic_chevron_right,
    onClick: (() -> Unit)?,
) {
    val leading: @Composable () -> Unit = {
        WorkspaceToolDirectoryMedia {
            Icon(painterResource(icon), null, Modifier.size(20.dp))
        }
    }
    val supporting: @Composable (() -> Unit)? = subtitle?.let { { Text(it) } }
    val shapes = ListItemDefaults.segmentedShapes(position.index, position.count)
    val colors = workspaceSegmentedListItemColors()
    if (onClick == null) {
        SegmentedListItem(
            shapes = shapes,
            colors = colors,
            modifier =
                Modifier.fillMaxWidth().workspaceSegmentedRowPadding(position).then(modifier),
            leadingContent = leading,
            supportingContent = supporting,
        ) {
            Text(title)
        }
    } else {
        SegmentedListItem(
            selected = false,
            onClick = onClick,
            shapes = shapes,
            colors = colors,
            modifier =
                Modifier.fillMaxWidth()
                    .workspaceSegmentedRowPadding(position)
                    .then(modifier)
                    .focusProperties { canFocus = true }
                    .semantics { role = Role.Button }
                    .updateFocusOutline(
                        shapes.focusedShape,
                        MaterialTheme.colorScheme.onSurface,
                        keyboardOnly = true,
                    ),
            leadingContent = leading,
            supportingContent = supporting,
            trailingContent = { Icon(painterResource(trailingIcon), null, Modifier.size(24.dp)) },
        ) {
            Text(title)
        }
    }
}
