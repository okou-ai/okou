package ai.okou.android.connectors

import ai.okou.android.ContentEmpty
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
import ai.okou.android.WorkspaceDetailEmptyPlaceholder
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspacePageDirection
import ai.okou.android.WorkspacePageTransition
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceToolDirectoryRow
import ai.okou.android.WorkspaceToolDirectoryRowSkeleton
import ai.okou.android.WorkspaceToolDirectorySkeletonLine
import ai.okou.android.WorkspaceToolFilterButton
import ai.okou.android.chat.ChatSkeletonBlock
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.retainLivePageContent
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.state.rememberConnectorPermissionsOpen
import ai.okou.android.updateFocusOutline
import ai.okou.android.workspaceHubListBottomPadding
import ai.okou.android.workspaceSearchEmptyBottomPadding
import ai.okou.android.workspaceSegmentedListItemColors
import ai.okou.android.workspaceToolListItemShapes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlin.time.Instant

internal data class ConnectorCatalogSections(
    val connected: List<ConnectorEntry>,
    val discover: List<ConnectorEntry>,
    @param:StringRes val discoverHeading: Int? = null,
) {
    val isEmpty: Boolean
        get() = connected.isEmpty() && discover.isEmpty()

    fun containsSlug(slug: String): Boolean =
        connected.any { it.slug == slug } || discover.any { it.slug == slug }
}

internal fun connectorReturnRowPosition(
    sections: ConnectorCatalogSections?,
    key: String,
): RowPosition? {
    if (sections == null) return null
    var offset = 0
    if (sections.connected.isNotEmpty()) {
        offset++ // section-connected heading
        val connectedIndex = sections.connected.indexOfFirst { "connector-${it.slug}" == key }
        if (connectedIndex >= 0) return RowPosition(key, offset + connectedIndex)
        offset += sections.connected.size
    }
    if (sections.discover.isNotEmpty()) {
        if (sections.discoverHeading != null) offset++ // section-discover heading
        val discoverIndex = sections.discover.indexOfFirst { "connector-${it.slug}" == key }
        if (discoverIndex >= 0) return RowPosition(key, offset + discoverIndex)
    }
    return null
}

@Composable
internal fun ConnectorVisibilityLifecycle(model: ConnectorModel?, open: Boolean) {
    if (!open || model == null || !LocalDestinationInteractive.current) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.pause()
        onDispose {}
    }
    LifecycleResumeEffect(model) {
        if (!model.isForeground) model.resume()
        onPauseOrDispose { model.pause() }
    }
}

@Composable
internal fun DirectConnectorDetailScreen(
    model: ConnectorModel?,
    slug: String,
    actionsEnabled: Boolean = true,
    startupRecovery: (@Composable () -> Unit)? = null,
    initialAccountId: String? = null,
    ownsVisibility: Boolean = true,
    initialPermissions: Boolean = false,
    handleSystemBack: Boolean = true,
    state: ConnectorUiState =
        model?.uiState?.collectAsStateWithLifecycle()?.value ?: remember { ConnectorUiState() },
    permissionTime: Instant? = null,
    close: () -> Unit,
) {
    val detailAnnouncements = remember(model) { PaneReadAnnouncements() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val activated = rememberDestinationActivated(model, enabled = ownsVisibility)

    if (ownsVisibility && LocalDestinationInteractive.current && activated) {
        ConnectorVisibilityLifecycle(model, open = true)
        DisposableEffect(model) {
            model?.setFilter(null)
            model?.setOpen(true, loadBrowse = false)
            onDispose { model?.setOpen(false) }
        }
        LaunchedWhenInteractive(model, slug) { model?.select(slug) }
    }

    fun closeDetail() {
        focus.clearFocus()
        keyboard?.hide()
        model?.select(null)
        close()
    }

    LiveDestinationBackHandler(enabled = handleSystemBack, onBack = ::closeDetail)
    ConnectorDetailHost(
        model = model,
        state = state,
        selected = slug,
        filter = null,
        connectedOnly = false,
        wide = false,
        detailAnnouncements = detailAnnouncements,
        actionsEnabled = actionsEnabled,
        startupRecovery = startupRecovery,
        initialAccountId = initialAccountId,
        initialPermissions = initialPermissions,
        permissionTime = permissionTime,
        onBack = ::closeDetail,
        onCloseInitialAccount = ::closeDetail,
        modifier =
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .safeDrawingPadding()
                .imePadding(),
    )
}

@Composable
internal fun ConnectorDetailHost(
    model: ConnectorModel?,
    state: ConnectorUiState,
    selected: String?,
    filter: ConnectorBrowseFilter?,
    connectedOnly: Boolean,
    wide: Boolean,
    detailAnnouncements: PaneReadAnnouncements,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actionsEnabled: Boolean = true,
    startupRecovery: (@Composable () -> Unit)? = null,
    initialAccountId: String? = null,
    onCloseInitialAccount: () -> Unit = onBack,
    initialPermissions: Boolean = false,
    pendingPermissionExit: (() -> Unit)? = null,
    dismissPermissionExit: () -> Unit = {},
    viewport: IntSize = currentWindowSizeDp(),
    permissionTime: Instant? = null,
) {
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            detailAnnouncements.retain(
                listOfNotNull(
                    state.detail.failureRound,
                    state.accounts.failureRound,
                ),
            )
        }
    }
    if (selected != null) {
        key(selected) {
            val matchingState =
                retainLivePageContent(interactive || state.slug == selected, state).takeIf {
                    it.slug == selected
                }
            val entry =
                remember(
                    state.browse.data,
                    state.matches,
                    state.connected.data,
                    connectedOnly,
                    filter,
                    selected,
                ) {
                    val catalog =
                        state.matches
                            ?.takeIf { it.filter == filter }
                            ?.entries
                            ?.data
                            ?.entries
                            ?.find { it.slug == selected }
                            ?: state.browse.data?.entries?.find { it.slug == selected }
                    val connected = state.connected.data?.get(selected)?.entry
                    if (connectedOnly && connected != null) {
                        catalog?.copy(icon = connected.icon) ?: connected
                    } else catalog ?: connected
                }
            var permissionsOpen by rememberConnectorPermissionsOpen(selected)
            val showPermissions = permissionsOpen || initialPermissions
            val current = matchingState ?: ConnectorUiState()
            val now =
                if (showPermissions) {
                    permissionTime ?: rememberConnectorPermissionTime(current.permissionGrants.data)
                } else null
            val canApply = now?.let(current::permissionSavePlan) != null
            val guardedBack = canApply || current.permissionSave == ConnectorPermissionSave.Saving
            val permissionsFocus = remember { FocusRequester() }
            val detailScroll = rememberScrollState()
            var restorePermissionsFocus by remember { mutableStateOf(false) }
            fun closePermissions() {
                model?.hidePermissions(selected)
                if (initialPermissions) onBack()
                else {
                    permissionsOpen = false
                    restorePermissionsFocus = true
                }
            }
            val permissionsActive =
                rememberDestinationActivated(model, selected, enabled = showPermissions)
            if (
                interactive &&
                    permissionsActive &&
                    showPermissions &&
                    model != null &&
                    matchingState != null
            ) {
                DisposableEffect(model, selected) {
                    model.showPermissions()
                    onDispose { model.hidePermissions(selected, discardDraft = false) }
                }
            }
            val detailResolved =
                matchingState?.detail?.data != null || matchingState?.detail?.failure != null
            val showsEntry = matchingState?.detail?.data?.hasPermissions == true
            LaunchedWhenInteractive(
                model,
                selected,
                showPermissions,
                matchingState?.permissionSave,
            ) {
                if (
                    !showPermissions &&
                        matchingState != null &&
                        matchingState.permissionSave != ConnectorPermissionSave.Saving
                ) {
                    model?.hidePermissions(selected)
                }
            }
            LaunchedWhenInteractive(
                showPermissions,
                showsEntry,
                detailResolved,
                restorePermissionsFocus,
            ) {
                if (!showPermissions && restorePermissionsFocus && detailResolved) {
                    if (showsEntry) {
                        withFrameNanos {}
                        permissionsFocus.requestFocus()
                    }
                    restorePermissionsFocus = false
                }
            }
            val backStack =
                when {
                    initialPermissions -> listOf(true)
                    showPermissions -> listOf(false, true)
                    else -> listOf(false)
                }
            OkouNavDisplay(
                backStack = backStack,
                modifier =
                    modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                viewport = viewport,
                enabled = !initialPermissions,
                onBack =
                    if (showPermissions && !initialPermissions && !guardedBack) ::closePermissions
                    else null,
                transition = { _, opening ->
                    WorkspacePageTransition(
                        if (opening) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                    )
                },
            ) { permissions ->
                if (permissions) {
                    val displayedTime = retainLivePageContent(showPermissions, now)
                    ConnectorPermissionsScreen(
                        model,
                        current,
                        actionsEnabled,
                        now = checkNotNull(displayedTime),
                        canApply = canApply,
                        onClose = ::closePermissions,
                        pendingExit = pendingPermissionExit,
                        onDismissPendingExit = dismissPermissionExit,
                    )
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (!wide)
                            WorkspaceDetailTopBar(
                                title = stringResource(R.string.connector_title),
                                onBack = onBack,
                            )
                        ConnectorDetails(
                            model,
                            current,
                            entry ?: current.selectedPreview,
                            wide,
                            detailAnnouncements,
                            actionsEnabled = actionsEnabled,
                            startupRecovery = startupRecovery,
                            initialAccountId = initialAccountId,
                            onCloseInitialAccount = onCloseInitialAccount,
                            scroll = detailScroll,
                            permissionsFocus = permissionsFocus,
                            onOpenPermissions = { permissionsOpen = true },
                        )
                    }
                }
            }
        }
    } else if (wide) {
        WorkspaceDetailEmptyPlaceholder(R.string.connector_choose, modifier)
    }
}

@Composable
internal fun ConnectorCatalogBody(
    connectedOnly: Boolean,
    category: String?,
    query: String,
    hasPendingInput: Boolean,
    state: ConnectorUiState,
    filter: ConnectorBrowseFilter?,
    position: LazyListState,
    announcements: PaneReadAnnouncements,
    selected: String?,
    returnFocus: DirectoryReturnFocus,
    fallbackFocus: FocusRequester,
    rowStillPresent: (String) -> Boolean,
    waitingForWorkspace: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
    onClearQuery: () -> Unit,
    setConnectedOnly: (Boolean) -> Unit,
    setCategory: (String?) -> Unit,
    open: (ConnectorEntry) -> Unit,
    filterFocus: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            announcements.retain(
                listOfNotNull(
                    state.browse.failureRound,
                    state.connected.failureRound,
                    state.matches?.entries?.failureRound,
                ),
            )
        }
    }
    val restoreRow = returnFocus.pending?.rowKey
    val directory =
        key(
            connectedOnly,
            filter,
            query,
            state.browse.failure == ConnectorReadFailure.Unavailable,
            state.connected.failure == ConnectorReadFailure.Unavailable,
            state.matches?.entries?.failure == ConnectorReadFailure.Unavailable,
            state.accounts.failure == ConnectorReadFailure.Unavailable,
        ) {
            retainSearchResultsWhileComposing(state, hasPendingInput)
        }
    val recommended = !connectedOnly && filter == null
    val connected = directory.connected.data
    val filtered =
        filter
            ?.takeUnless { connectedOnly && connected?.isEmpty() == true }
            ?.let { current ->
                directory.matches?.takeIf { it.filter == current }?.entries ?: ConnectorRead()
            }
    val catalogRead = filtered ?: directory.browse
    val serviceEntries = catalogRead.data?.entries
    val sections =
        remember(
            connectedOnly,
            category,
            filter,
            query,
            serviceEntries,
            connected,
            directory.browse.failure,
            directory.connected.failure,
            filtered?.failure,
            directory.slug,
            directory.accounts.data,
        ) {
            connectorDirectorySections(directory, connectedOnly, category, filter, query)
        }
    val failure =
        if (connectedOnly) {
            listOfNotNull(directory.connected.failure, filtered?.failure).maxOrNull()
        } else {
            listOfNotNull(catalogRead.failure, directory.connected.failure).maxOrNull()
        }

    val startedAt =
        when {
            sections != null ||
                (failure != null &&
                    catalogRead.startedAt == null &&
                    directory.connected.startedAt == null) -> null
            connectedOnly ->
                when {
                    connected == null && filtered != null && serviceEntries == null ->
                        listOfNotNull(directory.connected.startedAt, filtered.startedAt)
                            .takeIf { it.size == 2 }
                            ?.minByOrNull { it.elapsedNow() }
                    connected != null -> filtered?.startedAt
                    else -> directory.connected.startedAt
                }
            else ->
                when {
                    serviceEntries == null && connected == null ->
                        listOfNotNull(catalogRead.startedAt, directory.connected.startedAt)
                            .minByOrNull { it.elapsedNow() }
                    serviceEntries == null -> catalogRead.startedAt
                    else -> directory.connected.startedAt
                }
        }
    val showSkeleton =
        sections == null &&
            (failure == null || startedAt != null) &&
            startupRecovery == null &&
            key(connectedOnly, filter) {
                val readScope: Any? =
                    if (startedAt != null && (connectedOnly && filtered != null || !connectedOnly))
                        Unit
                    else startedAt
                rememberContentPresentationSkeleton(
                    startedAt,
                    preparing = waitingForWorkspace,
                    readScope = readScope,
                )
            }
    val notices =
        when {
            sections == null ||
                (catalogRead.failure == ConnectorReadFailure.Unavailable &&
                    directory.connected.failure == ConnectorReadFailure.Unavailable) -> emptyList()
            connectedOnly -> listOfNotNull(directory.connected.notice(), filtered?.notice())
            else -> listOfNotNull(directory.connected.notice(), catalogRead.notice())
        }
    val restoreFocus = remember { FocusRequester() }
    val returnRequest = returnFocus.pending
    val returnRow = restoreRow?.let { key -> connectorReturnRowPosition(sections, key) }
    val canChooseAlternative =
        returnRequest != null && returnRow == null && sections != null && !sections.isEmpty
    val refreshInProgress =
        directory.connected.startedAt != null ||
            (if (connectedOnly) filtered?.startedAt != null else catalogRead.startedAt != null)
    Column(
        modifier
            .fillMaxSize()
            .restoreDirectoryFocus(
                returnFocus,
                sections != null || failure != null,
                position,
                restoreFocus,
                fallbackFocus,
                rowEnabled = returnRow != null,
                requestMissingRowAlternative = { request ->
                    canChooseAlternative &&
                        returnFocus.requestNearestVisibleRow(position, request.previousIndex)
                },
                revealRow = returnRow,
                refreshInProgress = refreshInProgress,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) directoryContent@{
        if (sections == null && failure != null && startedAt == null) {
            val viewport =
                if (failure == ConnectorReadFailure.Unavailable) Modifier else Modifier.weight(1f)
            ConnectorReadFailureContent(
                failure,
                R.string.connector_load_failed,
                viewport.fillMaxWidth().padding(horizontal = 16.dp).testTag("connector-directory"),
                failureTitle = R.string.connector_load_failed_title,
            )
            return@directoryContent
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val bottomPadding =
                if (sections?.isEmpty == true) workspaceSearchEmptyBottomPadding
                else workspaceHubListBottomPadding
            val bodyHeight = (maxHeight - bottomPadding).coerceAtLeast(0.dp)
            @Composable
            fun rowModifier(slug: String): Modifier {
                val rowKey = "connector-$slug"
                return when {
                    returnRow?.key == rowKey ->
                        Modifier.then(PreserveReturnRowPosition)
                            .focusRequester(restoreFocus)
                            .onFocusChanged {
                                if (
                                    !it.hasFocus &&
                                        returnRequest?.refreshRow?.key == rowKey &&
                                        rowStillPresent(slug)
                                ) {
                                    returnFocus.finish(returnRequest)
                                }
                            }
                    canChooseAlternative ->
                        with(returnFocus) {
                            PreserveReturnRowPosition.alternativeRow(rowKey)
                        }
                    else -> Modifier
                }.testTag(rowKey)
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("connector-directory"),
                state = position,
                contentPadding = PaddingValues(bottom = bottomPadding),
            ) {
                if (sections == null || sections.isEmpty) {
                    item {
                        when {
                            sections == null && startupRecovery != null ->
                                Box(Modifier.padding(horizontal = 16.dp)) { startupRecovery() }
                            sections == null ->
                                if (showSkeleton) ConnectorDirectorySkeleton(recommended)
                            query.isNotEmpty() ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_no_match,
                                    bodyHeight,
                                    action = R.string.connector_clear,
                                    onAction = onClearQuery,
                                )
                            category != null ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_empty_category,
                                    bodyHeight,
                                    action = R.string.connector_clear_category,
                                ) {
                                    setCategory(null)
                                    filterFocus.requestFocus()
                                }
                            connectedOnly ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_empty_connected,
                                    bodyHeight,
                                    action = R.string.connector_discover_action,
                                ) {
                                    setConnectedOnly(false)
                                    filterFocus.requestFocus()
                                }
                            else ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_no_recommendations,
                                    bodyHeight,
                                )
                        }
                    }
                } else {
                    if (sections.connected.isNotEmpty()) {
                        item(key = "section-connected") {
                            WorkspaceSearchGroupHeading(
                                stringResource(R.string.connector_connected),
                                Modifier.padding(horizontal = 16.dp),
                                topPadding = 8.dp,
                            )
                        }
                        itemsIndexed(
                            sections.connected,
                            key = { _, it -> "connector-${it.slug}" },
                        ) { index, entry ->
                            ConnectorDirectoryRow(
                                entry,
                                directory.accountsFor(entry.slug),
                                showDescription = false,
                                selected == entry.slug,
                                rowModifier(entry.slug),
                                segmented = SegmentedRowPosition(index, sections.connected.size),
                                topOffset = 0.dp,
                            ) {
                                open(entry)
                            }
                        }
                    }
                    if (sections.discover.isNotEmpty()) {
                        if (sections.discoverHeading != null) {
                            item(key = "section-discover") {
                                WorkspaceSearchGroupHeading(
                                    stringResource(sections.discoverHeading),
                                    Modifier.padding(horizontal = 16.dp),
                                    topPadding = if (sections.connected.isEmpty()) 8.dp else 12.dp,
                                )
                            }
                        }
                        itemsIndexed(
                            sections.discover,
                            key = { _, it -> "connector-${it.slug}" },
                        ) { index, entry ->
                            ConnectorDirectoryRow(
                                entry,
                                directory.accountsFor(entry.slug),
                                showDescription = true,
                                selected == entry.slug,
                                rowModifier(entry.slug),
                                segmented = SegmentedRowPosition(index, sections.discover.size),
                                topOffset = if (sections.discoverHeading == null) 8.dp else 0.dp,
                            ) {
                                open(entry)
                            }
                        }
                    }
                }
            }
            key(connectedOnly, filter, query) {
                ConnectorReadFeedbackHost(
                    notices,
                    announcements,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                )
            }
        }
    }
}

internal fun connectorDirectorySections(
    state: ConnectorUiState,
    connectedOnly: Boolean,
    category: String?,
    filter: ConnectorBrowseFilter?,
    query: String,
): ConnectorCatalogSections? {
    val recommended = !connectedOnly && filter == null
    val connected = state.connected.data
    val filtered =
        filter
            ?.takeUnless { connectedOnly && connected?.isEmpty() == true }
            ?.let { current ->
                state.matches?.takeIf { it.filter == current }?.entries ?: ConnectorRead()
            }
    val catalogRead = filtered ?: state.browse
    val serviceEntries = catalogRead.data?.entries
    if (connectedOnly) {
        if (connected == null) return null
        if (filtered != null && connected.isNotEmpty() && serviceEntries == null) return null
        val bySlug = serviceEntries.orEmpty().associateBy { it.slug }
        val connectedRows =
            connected
                .mapNotNull { (slug, service) ->
                    val entry =
                        bySlug[slug]?.copy(icon = service.entry.icon)
                            ?: if (filtered != null) return@mapNotNull null else service.entry
                    if (matchesConnectedConnector(state, slug, entry, query)) entry else null
                }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
        return ConnectorCatalogSections(connected = connectedRows, discover = emptyList())
    }
    val catalogWaiting = serviceEntries == null && catalogRead.failure == null
    val connectedWaiting = connected == null && state.connected.failure == null
    if (catalogWaiting || connectedWaiting) return null
    if (serviceEntries == null && connected == null) return null

    val bySlug = serviceEntries.orEmpty().associateBy { it.slug }
    val serverKeywordMatch = filter?.keyword != null
    val connectedRows =
        connected
            ?.mapNotNull { (slug, service) ->
                val entry =
                    bySlug[slug]?.copy(icon = service.entry.icon)
                        ?: if (category != null) return@mapNotNull null else service.entry
                if (
                    (serverKeywordMatch && slug in bySlug) ||
                        matchesConnectedConnector(state, slug, entry, query)
                ) {
                    entry
                } else {
                    null
                }
            }
            ?.sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
            .orEmpty()
    val connectedSlugs = connectedRows.mapTo(mutableSetOf()) { it.slug }
    val discoverRows =
        when {
            serviceEntries == null -> emptyList()
            recommended ->
                recommendedConnectors(serviceEntries).filterNot { it.slug in connectedSlugs }
            else ->
                serviceEntries.filter {
                    (category == null || it.matches(query)) && it.slug !in connectedSlugs
                }
        }
    val discoverHeading =
        when {
            recommended -> R.string.connector_recommended
            connectedRows.isNotEmpty() -> R.string.connector_discover
            else -> null
        }
    return ConnectorCatalogSections(
        connected = connectedRows,
        discover = discoverRows,
        discoverHeading = discoverHeading,
    )
}

private fun matchesConnectedConnector(
    state: ConnectorUiState,
    slug: String,
    entry: ConnectorEntry,
    query: String,
): Boolean = entry.matches(query) || state.accountsFor(slug).any { it.matches(query) }

@Composable
internal fun ConnectorFilterButton(
    connectedOnly: Boolean,
    category: String?,
    categories: Set<String>,
    setConnectedOnly: (Boolean) -> Unit,
    setCategory: (String?) -> Unit,
    onMenuOpened: () -> Unit,
    focusRequester: FocusRequester = remember { FocusRequester() },
    enabled: Boolean = true,
) {
    val allLabel = stringResource(R.string.chat_search_all)
    val connectedOnlyLabel = stringResource(R.string.connector_connected_only)
    val categoryLabel = category?.let { connectorCategory(it) }
    val filterStateLabel =
        when {
            connectedOnly && categoryLabel != null ->
                stringResource(R.string.connector_filter_state, connectedOnlyLabel, categoryLabel)
            connectedOnly -> connectedOnlyLabel
            categoryLabel != null -> categoryLabel
            else -> allLabel
        }
    WorkspaceToolFilterButton(
        active = connectedOnly || category != null,
        stateDescription = filterStateLabel,
        contentDescription = R.string.connector_filter,
        testTag = "connector_filter",
        onMenuOpened = onMenuOpened,
        focusRequester = focusRequester,
        enabled = enabled,
        separatorBefore = 2,
    ) { close ->
        val entries = categories.map { it to connectorCategory(it) }.sortedBy { it.second }
        listOf(
            WorkspaceMenuItem(allLabel, selected = !connectedOnly) {
                setConnectedOnly(false)
                close()
            },
            WorkspaceMenuItem(connectedOnlyLabel, selected = connectedOnly) {
                setConnectedOnly(true)
                close()
            },
            WorkspaceMenuItem(
                stringResource(R.string.connector_any_category),
                selected = category == null,
            ) {
                setCategory(null)
                close()
            },
        ) +
            entries.map { (value, title) ->
                WorkspaceMenuItem(title, selected = category == value) {
                    setCategory(value)
                    close()
                }
            }
    }
}

@Composable
internal fun ConnectorDirectoryRow(
    entry: ConnectorEntry,
    accounts: List<ConnectorSavedAccount>,
    showDescription: Boolean,
    selected: Boolean,
    modifier: Modifier,
    accountCount: Int = accounts.size,
    enabled: Boolean = true,
    containerColor: Color = Color.Unspecified,
    segmented: SegmentedRowPosition? = null,
    topOffset: Dp = 0.dp,
    open: () -> Unit,
) {
    val hasDescription = (showDescription || accountCount == 0) && entry.description.isNotBlank()
    WorkspaceToolDirectoryRow(
        title = entry.name,
        selected = selected,
        onClick = open,
        modifier = modifier,
        enabled = enabled,
        containerColor = containerColor,
        segmented = segmented,
        topOffset = topOffset,
        leading = { ConnectorMark(entry.icon, 20.dp) },
        supportingContent =
            if (hasDescription || accountCount > 0) {
                {
                    Column {
                        if (hasDescription)
                            Text(entry.description, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (accountCount > 0) ConnectorDirectoryStatus(accounts, accountCount)
                    }
                }
            } else null,
    )
}

@Composable
internal fun ConnectorDirectoryStatus(accounts: List<ConnectorSavedAccount>, accountCount: Int) {
    val available = accounts.count { it.status == ConnectorAccountStatus.Connected }
    val attention = accounts.any { it.status.needsAttention }
    val message =
        when {
            attention && accountCount == 1 -> connectorAccountStatus(accounts.single())
            attention && available > 0 ->
                stringResource(
                    R.string.connector_ready_attention,
                    pluralStringResource(R.plurals.connector_ready_count, available, available),
                )
            attention -> stringResource(R.string.connector_needs_attention)
            available == accountCount ->
                pluralStringResource(R.plurals.connector_connected_count, available, available)
            else ->
                pluralStringResource(
                    R.plurals.connector_accounts_count,
                    accountCount,
                    accountCount,
                )
        }
    val colors = MaterialTheme.colorScheme
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (attention || available > 0) {
            Box(
                Modifier.size(7.dp)
                    .background(
                        if (attention) colors.error else MaterialTheme.colorScheme.primary,
                        CircleShape,
                    ),
            )
        }
        Text(message)
    }
}

@Composable
internal fun ConnectorChevron() {
    Icon(painterResource(R.drawable.ic_chevron_right), null)
}

@Composable
internal fun ConnectorNavigationRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingContent: @Composable (() -> Unit)? = null,
    supportingContent: @Composable (() -> Unit)? = null,
    trailingContent: @Composable () -> Unit = { ConnectorChevron() },
    segmented: SegmentedRowPosition? = null,
    content: @Composable () -> Unit,
) {
    if (segmented != null) {
        val shapes = ListItemDefaults.segmentedShapes(segmented.index, segmented.count)
        val colors = workspaceSegmentedListItemColors()
        SegmentedListItem(
            selected = false,
            onClick = onClick,
            modifier =
                modifier
                    .fillMaxWidth()
                    .semantics { role = Role.Button }
                    .updateFocusOutline(
                        shapes.focusedShape,
                        colors.contentColor,
                        keyboardOnly = true,
                    ),
            enabled = enabled,
            leadingContent = leadingContent,
            supportingContent = supportingContent,
            trailingContent = trailingContent,
            shapes = shapes,
            colors = colors,
            content = content,
        )
        return
    }
    val shapes = workspaceToolListItemShapes()
    val colors =
        ListItemDefaults.colors(
            containerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
        )
    ListItem(
        onClick = onClick,
        modifier =
            modifier
                .fillMaxWidth()
                .semantics { role = Role.Button }
                .updateFocusOutline(shapes.focusedShape, colors.contentColor, keyboardOnly = true),
        enabled = enabled,
        leadingContent = leadingContent,
        supportingContent = supportingContent,
        trailingContent = trailingContent,
        shapes = shapes,
        colors = colors,
        content = content,
    )
}

@Composable
internal fun ConnectorDirectorySkeleton(
    recommended: Boolean,
    containerColor: Color = Color.Unspecified,
    segmented: Boolean = true,
) {
    val label = stringResource(R.string.connector_loading)
    val type = MaterialTheme.typography
    val count = 3
    Column(Modifier.fillMaxWidth().semantics { contentDescription = label }) {
        if (recommended)
            WorkspaceSearchGroupHeading(
                stringResource(R.string.connector_recommended),
                Modifier.padding(horizontal = 16.dp),
                topPadding = 8.dp,
            )
        repeat(count) { index ->
            WorkspaceToolDirectoryRowSkeleton(
                modifier = Modifier.testTag("connector-directory-skeleton-row"),
                containerColor = containerColor,
                segmented = if (segmented) SegmentedRowPosition(index, count) else null,
                topOffset = if (recommended) 0.dp else 8.dp,
                supportingContent = {
                    WorkspaceToolDirectorySkeletonLine(
                        type.bodyMedium.lineHeight,
                        Modifier.width(144.dp),
                    )
                },
            ) {
                WorkspaceToolDirectorySkeletonLine(type.bodyLarge.lineHeight, Modifier.width(96.dp))
            }
        }
    }
}

@Composable
internal fun ConnectorSkeleton(label: String, rows: Int, visible: Boolean) {
    if (!visible) return
    Column(Modifier.fillMaxWidth().semantics { contentDescription = label }) {
        repeat(rows) {
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = 72.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChatSkeletonBlock(Modifier.size(40.dp), cornerRadius = 12.dp)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChatSkeletonBlock(Modifier.widthIn(max = 144.dp).fillMaxWidth().height(14.dp))
                    ChatSkeletonBlock(Modifier.widthIn(max = 220.dp).fillMaxWidth().height(14.dp))
                }
            }
        }
    }
}

@Composable
private fun ConnectorDirectoryEmpty(
    title: Int,
    viewportHeight: Dp,
    action: Int? = null,
    onAction: () -> Unit = {},
) {
    val recovery: (@Composable () -> Unit)? =
        if (action == null) null
        else {
            {
                ConnectorButton(
                    stringResource(action),
                    onAction,
                    treatment = ConnectorButtonTreatment.Text,
                )
            }
        }
    ContentEmpty(
        title,
        viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        action = recovery,
    )
}

@Composable
internal fun ConnectorStatusBanner(message: Int, error: Boolean = false) {
    Text(
        stringResource(message),
        Modifier.padding(bottom = 8.dp, top = 4.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        color =
            if (error) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        style = connectorFeedbackType(),
    )
}

@Composable internal fun connectorBodyType() = MaterialTheme.typography.bodyLarge

@Composable internal fun connectorFeedbackType() = MaterialTheme.typography.bodyMedium

@Composable
internal fun connectorAccountStatus(account: ConnectorSavedAccount): String =
    stringResource(
        when (account.status) {
            ConnectorAccountStatus.Reauthorize -> R.string.connector_needs_auth
            ConnectorAccountStatus.UpdatePermissions -> R.string.connector_needs_permissions
            ConnectorAccountStatus.Connected -> R.string.connector_account_connected
            ConnectorAccountStatus.Unknown -> R.string.connector_account_unknown
        },
    )

internal val ConnectorAccountStatus.needsAttention: Boolean
    get() =
        this == ConnectorAccountStatus.Reauthorize ||
            this == ConnectorAccountStatus.UpdatePermissions

@Composable
private fun connectorCategory(category: String): String {
    val name =
        when (category) {
            "communication-collaboration" -> R.string.connector_category_collaboration
            "docs-files-knowledge" -> R.string.connector_category_docs
            "meetings-scheduling" -> R.string.connector_category_meetings
            "email" -> R.string.connector_category_email
            "productivity" -> R.string.connector_category_productivity
            "engineering-team-execution" -> R.string.connector_category_developer
            "data-automation-infrastructure" -> R.string.connector_category_data
            "marketing-content-growth" -> R.string.connector_category_marketing
            "sales-crm-business-operations" -> R.string.connector_category_sales
            "finance" -> R.string.connector_category_finance
            "ai" -> R.string.connector_category_ai
            "other" -> R.string.connector_category_other
            else -> null
        }
    return name?.let { stringResource(it) }
        ?: category.replace('-', ' ').replaceFirstChar { it.titlecase() }
}
