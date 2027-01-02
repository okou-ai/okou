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
import ai.okou.android.PaneReadNotice
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceToolDirectoryRow
import ai.okou.android.chat.ConversationLink
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.directoryReturnRowFocus
import ai.okou.android.feature.artifacts.R
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.workflowLabel
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

data class ChatResourceHistory(
    val status: Status,
    // A retained transcript may have references even if the refresh failed.
    val references: References?,
) {
    enum class Status {
        Pending,
        Available,
        SyncingStale,
        Failed,
        Missing,
    }

    data class References(
        val external: External?,
        val forwarded: ConversationLink.Chat?,
        val workflows: Workflows?,
    )

    data class External(
        val title: String,
        @DrawableRes val icon: Int,
        val link: ConversationLink.Web?,
    )

    data class Workflows(
        val ids: Set<String>,
        @StringRes val fallbackTitle: Int,
        @StringRes val subtitle: Int,
        val open: (String, String) -> Unit,
    )
}

@Composable
fun ChatResourcesScreen(
    model: ArtifactCatalogModel,
    threadId: String,
    wide: Boolean,
    onClose: () -> Unit,
    history: ChatResourceHistory,
    resourceFocusKey: String?,
    // A present key with a null title still identifies an accessible chat.
    resolveRelatedChats: (Set<String>) -> Map<String, String?>,
    onResourceFocusTaken: () -> Unit,
    onOpenLink: (ConversationLink, String) -> Unit,
    actions: ArtifactPreviewActions,
    handleRootBack: Boolean = true,
    retainedPreviewVisit: ArtifactPreviewVisit? = null,
) {
    val page = rememberArtifactPageState { id ->
        model.observePreview(id).value?.info?.item?.kind
    }
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    val query = remember(threadId) { ArtifactQuery(chatThreadId = threadId) }
    val state by
        remember(model, query) { model.observeCatalog(query) }.collectAsStateWithLifecycle()
    val focusReturn = remember(model, threadId) { DirectoryReturnFocus() }
    val position = rememberLazyListState()
    val matchesQuery = state.query == query
    val failure = state.failedRead.takeIf { matchesQuery }
    val unavailable =
        when {
            history.status == ChatResourceHistory.Status.Missing ->
                ArtifactCatalogFailure.ChatUnavailable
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
    val workflowIds = history.references?.workflows?.ids.takeIf { unavailable == null }.orEmpty()
    LaunchedWhenInteractive(unavailable) {
        if (unavailable != null) {
            page.selectedId = null
            page.openingRow = null
            page.catalogOpening = null
            page.restoreSourceArtifactId = null
            actions.chatReturn?.onArtifactSelected(null)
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
                previousIndex = page.openingRow?.index,
                rowOffset = page.openingRow?.offset,
            )
            page.selectedId = null
            page.openingRow = null
            page.catalogOpening = null
            page.restoreSourceArtifactId = null
            actions.chatReturn?.onArtifactSelected(null)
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
        // The opening kind chooses the first placeholder without changing the preview's identity.
        contentKey = { if (it is ResourcesPage.Preview) it.id else it },
        onBack = if (showingPreview) ::back else null,
        pauseOnDrag = showingPreview,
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
                    model = model,
                    page = page,
                    selectedId = entry.id,
                    wide = wide,
                    saveLauncher = saveLauncher,
                    onBack = ::back,
                    backLabel = R.string.chat_resources_back,
                    actions = actions,
                    scopeTitle = stringResource(R.string.chat_resources),
                    openingMode = entry.openingMode,
                    retainedPreviewVisit = retainedPreviewVisit,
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
                    resolveRelatedChats,
                    onOpenLink,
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
            .pageGround(MaterialTheme.colorScheme.background)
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
        ArtifactInitialReadFailure(
            unavailable,
            Modifier.widthIn(max = 768.dp).weight(1f).pageBottomInset(),
        )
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
    history: ChatResourceHistory,
    focusReturn: DirectoryReturnFocus,
    position: LazyListState,
    wide: Boolean,
    refreshAnnouncements: PaneReadAnnouncements,
    resolveRelatedChats: (Set<String>) -> Map<String, String?>,
    onOpenLink: (ConversationLink, String) -> Unit,
    back: () -> Unit,
) {
    val rowFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    val matchesQuery = state.query == query
    val failure = state.failedRead.takeIf { matchesQuery }
    val sectionFailure = failure?.takeIf {
        it == ArtifactCatalogFailure.Initial || it == ArtifactCatalogFailure.DirectoryDenied
    }
    val references = history.references
    val workflowActions = references?.workflows
    val workflowIds = workflowActions?.ids.orEmpty()
    fun recordOpeningRow(key: String) {
        focusReturn.cancel()
        val row = position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
        page.openingRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
    }
    val result = state.page.takeIf { matchesQuery }
    val artifacts = result?.items.orEmpty()
    var favoriteFailure by remember(model, query) { mutableStateOf<PaneReadNotice?>(null) }
    val reading = state.reading.takeIf { matchesQuery }
    val related = state.relatedChats.takeIf { matchesQuery }
    val confirmedRelated = related?.confirmed
    val workflows = state.workflows.takeIf { matchesQuery && workflowIds.isNotEmpty() }
    val workflowRows = workflows?.confirmed?.items.orEmpty().filter { it.id in workflowIds }
    val showWorkflowSkeleton =
        rememberContentReadSkeleton(
            workflows?.readStart.takeIf { workflows?.confirmed == null },
        )
    val external = references?.external
    val forwardingSource =
        references?.forwarded?.takeIf {
            it.threadId != threadId &&
                related?.failure != RelatedChatReadFailure.AccessLost &&
                related?.unavailable(it.threadId) != true
        }
    val peers = remember(confirmedRelated, related?.unavailableIds) { related?.rows().orEmpty() }
    val relatedIds =
        remember(forwardingSource?.threadId, peers) {
            buildSet(peers.size + 1) {
                forwardingSource?.let { add(it.threadId) }
                peers.mapTo(this) { it.threadId }
            }
        }
    val availableRelatedChats =
        remember(relatedIds, resolveRelatedChats) { resolveRelatedChats(relatedIds) }
    val forwarded = forwardingSource?.takeIf { it.threadId in availableRelatedChats }
    val relatedRows =
        remember(peers, availableRelatedChats, forwarded) {
            peers.filter {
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
                confirmedRelated == null && (result != null || failure != null)
            },
        )
    val showSkeleton = rememberArtifactCatalogSkeleton(state.takeIf { matchesQuery })
    val historyStale =
        references != null && history.status == ChatResourceHistory.Status.SyncingStale
    val dates = rememberLocalActivityDates()
    val historySettled =
        history.status != ChatResourceHistory.Status.Pending &&
            history.status != ChatResourceHistory.Status.Missing
    val allResourcesEmpty =
        result?.items?.isEmpty() == true &&
            result.nextCursor == null &&
            references != null &&
            external == null &&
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
            initialFailure = sectionFailure != null,
            emptyArtifacts = result?.items?.isEmpty() == true,
            artifacts = artifacts,
            hasPageFeedback =
                failure == ArtifactCatalogFailure.More || reading == ArtifactCatalogRead.More,
            hasOrigin = external != null,
            originClickable = external?.link != null,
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
                    confirmedRelated != null ||
                    related?.failure != null ||
                    history.status == ChatResourceHistory.Status.Failed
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
        if (!clickable) {
            Modifier
        } else {
            Modifier.directoryReturnRowFocus(
                returnFocus = focusReturn,
                rowKey = key,
                returnRowKey = returnRow?.key,
                requester = rowFocus,
                canChooseAlternative = canChooseAlternative,
                request = returnRequest,
                rowStillPresent = {
                    when {
                        key.startsWith("workflow:") ->
                            model.observeCatalog(query).value.workflows.confirmed?.items?.any { item
                                ->
                                item.id in workflowIds && "workflow:${item.id}" == key
                            } == true
                        key.startsWith("related:") -> {
                            val relatedId = key.substringAfter(':')
                            val latestRelated = model.observeCatalog(query).value.relatedChats
                            val forwardedStillPresent =
                                forwarded?.threadId == relatedId &&
                                    relatedId in availableRelatedChats &&
                                    latestRelated.failure != RelatedChatReadFailure.AccessLost &&
                                    !latestRelated.unavailable(relatedId)
                            forwardedStillPresent ||
                                latestRelated.rows().any { peer ->
                                    peer.threadId in availableRelatedChats &&
                                        peer.threadId == relatedId
                                }
                        }
                        else -> true
                    }
                },
            )
        }
    LoadNextArtifactPage(
        position,
        result.takeIf { reading == null && failure == null },
        model::loadNext,
    )
    Column(
        Modifier.fillMaxSize()
            .pageGround(MaterialTheme.colorScheme.background)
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
                external == null &&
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
                Modifier.widthIn(max = 768.dp).weight(1f).pageBottomInset(),
            )
            return@Column
        }
        val bottomInset = rememberPageBottomInset()
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f).then(bottomInset.modifier),
            contentAlignment = Alignment.TopCenter,
        ) {
            val topPadding = if (hasResourceHeading) 8.dp else 12.dp
            val bottomPadding = 24.dp
            val viewport =
                (maxHeight - topPadding - bottomPadding - bottomInset.height).coerceAtLeast(0.dp)
            LazyColumn(
                state = position,
                modifier =
                    Modifier.widthIn(max = 768.dp).fillMaxSize().testTag("chat_resources_list"),
                contentPadding = bottomInset.contentPadding(topPadding, bottomPadding),
            ) {
                if (allResourcesEmpty) {
                    item(key = "chat_resources_empty") {
                        ContentEmpty(
                            R.string.chat_resources_empty,
                            viewport,
                            modifier = Modifier.padding(horizontal = 16.dp),
                            icon = UiR.drawable.okou_ic_layers,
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
                if (sectionFailure != null) {
                    item(key = "resource-read-failure") {
                        ArtifactReadNotice(
                            sectionFailure.label(chatResources = true),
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
                        Modifier.directoryReturnRowFocus(
                            returnFocus = focusReturn,
                            rowKey = item.id,
                            returnRowKey = returnRow?.key,
                            requester = rowFocus,
                            canChooseAlternative = canChooseAlternative,
                            request = returnRequest,
                            rowStillPresent = {
                                model.observeCatalog(query).value.page?.items?.any {
                                    it.id == item.id
                                } == true
                            },
                        )
                    ArtifactRow(
                        item = item,
                        date = dates.timestamp(item.listedAt),
                        selected = false,
                        model = model,
                        segmented = SegmentedRowPosition(index, artifactSegmentCount),
                        modifier = focusModifier,
                        onFavoriteFailure = {
                            favoriteFailure =
                                PaneReadNotice(
                                    nextPaneFeedbackOrder(),
                                    R.string.artifact_favorite_failed,
                                )
                        },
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
                if (external != null) {
                    item(key = "origin-heading") {
                        WorkspaceSearchGroupHeading(
                            stringResource(R.string.chat_resources_origin),
                            Modifier.padding(horizontal = 16.dp),
                            topPadding = 12.dp,
                        )
                    }
                    item(key = "origin-external") {
                        val link = external.link
                        ChatResourceRow(
                            external.title,
                            null,
                            external.icon,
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
                    workflowActions != null &&
                        (workflowRows.isNotEmpty() ||
                            showWorkflowSkeleton ||
                            workflows?.failed == true)
                ) {
                    item(key = "workflows-heading") {
                        WorkspaceSearchGroupHeading(
                            stringResource(
                                workflowLabel(
                                    R.string.chat_resources_workflows,
                                    R.string.chat_resources_skills,
                                ),
                            ),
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
                                stringResource(workflowActions.fallbackTitle)
                            },
                            stringResource(workflowActions.subtitle),
                            UiR.drawable.okou_ic_account_tree,
                            SegmentedRowPosition(index, workflowRows.size),
                            resourceRowFocus(key),
                        ) {
                            recordOpeningRow(key)
                            workflowActions.open(workflow.id, key)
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
                                workflowLabel(
                                    R.string.chat_resources_workflows_load_failed,
                                    R.string.chat_resources_skills_load_failed,
                                ),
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
                                onOpenLink(forwarded, key)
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
                favoriteFailure = favoriteFailure,
                artifactFailure = state.refreshFailure.takeIf { matchesQuery },
                workflowFailure = workflows?.refreshFailure,
                relatedFailure = related?.refreshFailure,
                announcements = refreshAnnouncements,
                modifier = Modifier.align(Alignment.BottomCenter).pageBottomInset(),
            )
        }
    }
}

private fun resourceReturnRow(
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
    forwarded: ConversationLink.Chat?,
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
    @DrawableRes icon: Int,
    position: SegmentedRowPosition,
    modifier: Modifier,
    @DrawableRes trailingIcon: Int = UiR.drawable.okou_ic_chevron_right,
    onClick: (() -> Unit)?,
) {
    WorkspaceToolDirectoryRow(
        title = title,
        selected = false,
        onClick = onClick,
        modifier = modifier,
        segmented = position,
        trailingIcon = trailingIcon,
        leading = { Icon(painterResource(icon), null, Modifier.size(OkouIconSize.standard)) },
        supportingContent = subtitle?.let { { Text(it) } },
    )
}
