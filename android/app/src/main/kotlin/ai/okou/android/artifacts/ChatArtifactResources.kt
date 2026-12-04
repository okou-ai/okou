package ai.okou.android.artifacts

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadProgress
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.R
import ai.okou.android.chat.ChatResourceOrigin
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.MessageLinkAnchor
import ai.okou.android.chat.displayName
import ai.okou.android.chat.sourceLink
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.state.ArtifactOpeningRow
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.updates.updateFocusOutline
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ChatArtifactLinkPreview(
    model: ArtifactCatalogModel,
    link: String,
    wide: Boolean,
    onClose: () -> Unit,
    threads: List<ConfirmedChat> = emptyList(),
    onSource: ((ConfirmedChat) -> Unit)? = null,
) {
    val state by model.state.collectAsStateWithLifecycle()
    val page = rememberArtifactPageState()
    val saveLauncher = rememberArtifactSaveLauncher(model, page)
    LifecycleStartEffect(model, link) {
        model.select(link)
        model.setActive(true, showCatalog = false)
        onStopOrDispose { model.setActive(false) }
    }
    BackHandler(onBack = onClose)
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
) {
    val state by model.state.collectAsStateWithLifecycle()
    val query = remember(threadId) { ArtifactQuery(chatThreadId = threadId) }
    val page = rememberArtifactPageState()
    val focusReturn = remember(model, threadId) { DirectoryReturnFocus() }
    val inputMode = LocalInputModeManager.current
    val rowFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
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
    LaunchedEffect(unavailable) {
        if (unavailable != null) {
            page.selectedId = null
            page.openingRow = null
            page.restoreSourceArtifactId = null
            model.showArtifactVisit(null)
        }
    }
    val references = history.transcript?.resources.takeIf { unavailable == null }
    val workflowIds = references?.workflowIds.orEmpty().takeIf { onOpenWorkflow != null }.orEmpty()
    LifecycleStartEffect(model, threadId) {
        model.setActive(true, query)
        onStopOrDispose { model.setActive(false) }
    }
    LaunchedEffect(model, selected, gallery) {
        if (gallery == null) model.select(selected)
    }
    LaunchedEffect(model, threadId, workflowIds) { model.relatedWorkflowIds(threadId, workflowIds) }
    LaunchedEffect(focusReturn, resourceFocusKey, selected) {
        if (selected == null && resourceFocusKey != null) {
            focusReturn.returningFrom(resourceFocusKey, inputMode.inputMode, keyboardOnly = false)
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
            page.restoreSourceArtifactId = null
            model.showArtifactVisit(null)
            model.select(null)
        }
    }

    BackHandler(onBack = ::back)
    val toolbarPadding = if (wide) 28.dp else 12.dp
    if (unavailable != null) {
        Column(
            Modifier.fillMaxSize()
                .restoreDirectoryFocus(focusReturn, true, position, rowFocus, backFocus, false)
                .testTag("chat_artifact_resources"),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ArtifactToolbar(
                R.string.chat_resources,
                R.string.back,
                ::back,
                toolbarPadding,
                backFocus = backFocus,
            )
            ArtifactInitialReadFailure(unavailable, Modifier.widthIn(max = 768.dp).weight(1f))
        }
        return
    }
    if (selected != null) {
        Column(Modifier.fillMaxSize()) {
            ArtifactSelectionPreview(
                model,
                state,
                page,
                selected,
                wide,
                saveLauncher,
                ::back,
                R.string.chat_resources_back,
                threads = threads,
                onSource = onSource,
                scopeTitle = stringResource(R.string.chat_resources),
            )
        }
        return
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
    val dates = rememberArtifactDates()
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
    val returnRequest = focusReturn.pending
    val restoreRow = returnRequest?.rowKey
    val artifactReturnRow = restoreRow?.let { key ->
        val index = artifacts.indexOfFirst { it.id == key }
        // A section heading precedes the confirmed artifact rows.
        if (index < 0) null else RowPosition(key, index + 1)
    }
    fun returnFocus(key: String): Modifier =
        if (key == restoreRow) Modifier.focusRequester(rowFocus) else Modifier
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
    val targetAvailable =
        when {
            restoreRow == null -> false
            restoreRow.startsWith("workflow:") ->
                workflowRows.any { "workflow:${it.id}" == restoreRow }
            restoreRow.startsWith("related:") ->
                forwarded?.threadId == restoreRow.substringAfter(':') ||
                    relatedRows.any { "related:${it.threadId}" == restoreRow }
            restoreRow == "origin-external" ->
                externalTitle != null && external.sourceLink() != null
            else -> artifactReturnRow != null
        }
    val canChooseAlternative = returnRequest?.previousIndex != null && !targetAvailable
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
                revealRow = artifactReturnRow,
                refreshInProgress =
                    artifactReturnRow != null &&
                        (reading == ArtifactCatalogRead.Refreshing ||
                            reading == ArtifactCatalogRead.SyncingStale),
            )
            .testTag("chat_artifact_resources"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ArtifactToolbar(
            R.string.chat_resources,
            R.string.back,
            ::back,
            toolbarPadding,
            backFocus = backFocus,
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
            val viewport = (maxHeight - 36.dp).coerceAtLeast(0.dp)
            LazyColumn(
                state = position,
                modifier =
                    Modifier.widthIn(max = 768.dp).fillMaxSize().testTag("chat_resources_list"),
                contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp),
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
                if (result != null || failure == null)
                    item(key = "resource-heading") {
                        ResourceHeading(R.string.artifact_title)
                    }
                if (showSkeleton) {
                    items(3) { ArtifactRowPlaceholder(chatResources = true) }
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
                items(artifacts, key = { it.id }) { item ->
                    val focusModifier =
                        when {
                            returnRequest != null && item.id == artifactReturnRow?.key ->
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
                                    PreserveCatalogRowPosition.alternativeRow(item.id)
                                }
                            else -> Modifier
                        }
                    ChatResourceRow(
                        item.title,
                        stringResource(
                            R.string.artifact_metadata,
                            stringResource(item.kind.label()),
                            dates.timestamp(checkNotNull(item.createdAt), showDay = true),
                        ),
                        item.kind.icon(),
                        focusModifier,
                    ) {
                        focusReturn.cancel()
                        val row =
                            position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == item.id }
                        page.openingRow = row?.let { ArtifactOpeningRow(it.index, it.offset) }
                        val visit = artifacts.artifactVisit(item.id, query, result?.nextCursor)
                        model.showArtifactVisit(visit)
                        page.selectedId = item.id
                        page.restoreSourceArtifactId = null
                        model.select(item.id, item)
                    }
                }
                if (failure == ArtifactCatalogFailure.More || reading == ArtifactCatalogRead.More) {
                    item(key = "resource-page-feedback") {
                        ArtifactRowPlaceholder(
                            chatResources = true,
                            pageFailed = failure == ArtifactCatalogFailure.More,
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
                            returnFocus("origin-external"),
                            trailingIcon = R.drawable.ic_open_in_new,
                            onClick = link?.let { { onOpenLink(it, "origin-external") } },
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
                    items(workflowRows, key = { "workflow:${it.id}" }) { workflow ->
                        val key = "workflow:${workflow.id}"
                        ChatResourceRow(
                            workflow.title.ifBlank { stringResource(R.string.workspace_workflows) },
                            stringResource(R.string.workflow_automations),
                            R.drawable.ic_account_tree,
                            returnFocus(key),
                        ) {
                            onOpenWorkflow?.invoke(workflow.id, key)
                        }
                    }
                    if (showWorkflowSkeleton)
                        item(key = "workflows-loading") {
                            ArtifactRowPlaceholder(chatResources = true)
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
                    if (forwarded != null) {
                        val key = "related:${forwarded.threadId}"
                        item(key = key) {
                            ChatResourceRow(
                                availableRelatedChats[forwarded.threadId]?.takeIf {
                                    it.isNotBlank()
                                } ?: stringResource(R.string.chat_untitled),
                                stringResource(R.string.chat_resources_origin),
                                R.drawable.ic_chat,
                                returnFocus(key),
                            ) {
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
                    items(relatedRows, key = { "related:${it.threadId}" }) { peer ->
                        val key = "related:${peer.threadId}"
                        ChatResourceRow(
                            peer.title?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.chat_untitled),
                            null,
                            R.drawable.ic_chat,
                            returnFocus(key),
                        ) {
                            onOpenLink(ConversationLink.Chat(peer.threadId, null), key)
                        }
                    }
                    if (showRelatedSkeleton)
                        item(key = "related-loading") {
                            ArtifactRowPlaceholder(chatResources = true, hasSubtitle = false)
                        }
                    if (relatedError != null)
                        item(key = "related-read-failure") {
                            ArtifactReadNotice(
                                relatedError,
                                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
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

@Composable
private fun ResourceHeading(@androidx.annotation.StringRes label: Int) {
    val layoutDirection = LocalLayoutDirection.current
    Text(
        stringResource(label),
        Modifier.padding(
                start = ListItemDefaults.ContentPadding.calculateStartPadding(layoutDirection),
                end = ListItemDefaults.ContentPadding.calculateEndPadding(layoutDirection),
            )
            .semantics { heading() },
        style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, lineHeight = 20.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ChatResourceRow(
    title: String,
    subtitle: String?,
    @androidx.annotation.DrawableRes icon: Int,
    modifier: Modifier,
    @androidx.annotation.DrawableRes trailingIcon: Int = R.drawable.ic_chevron_right,
    onClick: (() -> Unit)?,
) {
    val leading: @Composable () -> Unit = {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(20.dp))
        }
    }
    val supporting: @Composable (() -> Unit)? = subtitle?.let { { Text(it) } }
    if (onClick == null) {
        ListItem(
            modifier = modifier.fillMaxWidth(),
            leadingContent = leading,
            supportingContent = supporting,
        ) {
            Text(title)
        }
    } else {
        val shapes = ListItemDefaults.shapes()
        ListItem(
            selected = false,
            onClick = onClick,
            modifier =
                modifier
                    .fillMaxWidth()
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
            shapes = shapes,
        ) {
            Text(title)
        }
    }
}
