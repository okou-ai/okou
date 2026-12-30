package ai.okou.android

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.artifacts.ArtifactCatalogBody
import ai.okou.android.artifacts.ArtifactCatalogFailure
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactCatalogState
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactTypeFilterButton
import ai.okou.android.artifacts.rememberArtifactRefreshFeedback
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatRunningWave
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.SearchComputerHit
import ai.okou.android.chat.SearchConnectorHit
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.SearchWorkflowHit
import ai.okou.android.chat.WorkspaceSearchInputFocus
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.rememberRunningWaveFrame
import ai.okou.android.chat.searchCatalog
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorCatalogBody
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorFilterButton
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorReadFailure
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.connectorCatalog
import ai.okou.android.connectors.rememberConnectorCatalog
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.remotedevices.ActiveCloudChat
import ai.okou.android.remotedevices.ComputersCatalogBody
import ai.okou.android.remotedevices.ComputersFilterButton
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.remotedevices.activeCloudChatRowKey
import ai.okou.android.remotedevices.computersCatalogSections
import ai.okou.android.remotedevices.rememberComputersCatalogState
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowScope
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.workflows.WorkflowCatalogBody
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowScopeFilterButton
import ai.okou.android.workflows.WorkflowState
import ai.okou.android.workflows.matches
import ai.okou.android.workflows.rememberWorkflowCatalogState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class HubDetailKind {
    Artifact,
    Workflow,
    Connector,
    Computer,
}

@Composable
internal fun WorkspaceHubPane(
    listState: State<ChatListUiState>,
    listOwner: ChatListModel?,
    chats: ChatListModel?,
    searchState: ChatSearchState,
    workspaceSearch: WorkspaceSearchModel?,
    artifacts: ArtifactCatalogModel?,
    artifactPage: ArtifactPageState,
    artifactPosition: LazyListState,
    artifactReturnFocus: DirectoryReturnFocus,
    artifactRefreshAnnouncements: PaneReadAnnouncements,
    artifactSelectedId: String?,
    workflows: WorkflowModel?,
    workflowRoute: WorkflowsRoute,
    workflowSelectedId: String? =
        workflowRoute.id.takeIf { workflowRoute.mode == WorkflowsMode.Directory },
    workflowPosition: LazyListState,
    workflowReturnFocus: DirectoryReturnFocus,
    workflowDirectoryAnnouncements: PaneReadAnnouncements,
    connectors: ConnectorModel?,
    connectorScope: ConnectorDirectoryScope,
    connectorCategory: String?,
    connectorFilter: ConnectorBrowseFilter?,
    connectorPosition: LazyListState,
    connectorReturnFocus: DirectoryReturnFocus,
    connectorAnnouncements: PaneReadAnnouncements,
    connectorSelectedTarget: ConnectorTarget?,
    computers: RemoteDeviceDirectoryModel? = null,
    computersScope: ComputersDirectoryScope,
    computersPosition: LazyListState = rememberLazyListState(),
    computersReturnFocus: DirectoryReturnFocus = remember { DirectoryReturnFocus() },
    computersAnnouncements: PaneReadAnnouncements = remember { PaneReadAnnouncements() },
    computerSelectedId: String? = null,
    currentUserId: String? = null,
    isWorkspaceAdmin: Boolean = false,
    searchInputFocus: WorkspaceSearchInputFocus,
    wide: Boolean,
    workspaceReady: Boolean,
    startupFailed: Boolean = false,
    searchWorkflowsAvailable: Boolean,
    searchArtifactsAvailable: Boolean,
    searchConnectorsAvailable: Boolean,
    searchComputersAvailable: Boolean = false,
    handoffPending: Boolean,
    createError: Int?,
    onSelectType: (WorkspaceSearchType) -> Boolean,
    guardResultNavigation: (() -> Unit) -> Unit = { it() },
    actionErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
    onOpenChat: (ConfirmedChat) -> Unit,
    onOpenMessage: (SearchMessageHit) -> Unit,
    onOpenSearchWorkflow: (SearchWorkflowHit) -> Unit,
    onOpenSearchArtifact: (String, ArtifactPreviewVisit?) -> Unit,
    onOpenSearchConnector: (SearchConnectorHit) -> Unit,
    onOpenSearchComputer: (SearchComputerHit) -> Unit = {},
    onSelectArtifactFilter: (ArtifactFilter) -> Unit,
    onSelectArtifactItem: (ArtifactItem, ArtifactPreviewVisit?) -> Unit,
    onSelectWorkflowScope: (WorkflowScope) -> Unit,
    onSelectWorkflowItem: (String) -> Unit,
    onCreateWorkflow: () -> Unit,
    onWorkflowDraftFocusRestored: () -> Unit,
    onSelectConnectorScope: (ConnectorDirectoryScope) -> Unit,
    onSelectConnectorCategory: (String?) -> Unit,
    onSelectConnectorItem: (ConnectorEntry) -> Unit,
    restoreCreateCustomConnectorFocus: Boolean = false,
    onCreateCustomConnector: (() -> Unit)? = null,
    onCreateCustomConnectorFocusRestored: () -> Unit = {},
    onSelectComputersScope: (ComputersDirectoryScope) -> Unit = {},
    onSelectComputerItem: (String) -> Unit = {},
    onOpenCloudActiveChat: (ConfirmedChat) -> Unit = onOpenChat,
    onManageCloudLimit: (() -> Boolean)? = null,
) {
    val keyword = searchState.keyword
    val searchingAll = searchState.type == WorkspaceSearchType.All && keyword.isNotEmpty()
    val toolStartupFailed = startupFailed && chats == null
    val activeWorkflows = workflows.takeUnless { toolStartupFailed }
    val activeConnectors = connectors.takeUnless { toolStartupFailed }
    val activeComputers = computers.takeUnless { toolStartupFailed }
    val activeArtifacts = artifacts.takeUnless { toolStartupFailed }
    val activeSearch = workspaceSearch.takeUnless { toolStartupFailed }
    val remote = activeSearch?.results?.collectAsStateWithLifecycle()?.value
    val workflowState = activeWorkflows?.state?.collectAsStateWithLifecycle()?.value
    val connectorState =
        activeConnectors?.uiState?.collectAsStateWithLifecycle()?.value
            ?: remember(toolStartupFailed) { startupConnectorCatalogState(toolStartupFailed) }
    val computersState =
        activeComputers?.uiState?.collectAsStateWithLifecycle()?.value
            ?: remember(toolStartupFailed) {
                if (toolStartupFailed) {
                    RemoteDeviceDirectoryUiState(
                        directoryFailure = RemoteDeviceReadFailure.Transient,
                        cloudFailed = true,
                    )
                } else RemoteDeviceDirectoryUiState()
            }
    // Only All has tool result headings. Use each directory's committed rows for its preview and
    // total.
    val workflowRead =
        if (searchingAll && workflowState != null) {
            val displayed =
                rememberWorkflowCatalogState(
                    workflowState,
                    WorkflowScope.All,
                    keyword,
                    searchState.hasPendingInput,
                )
            remember(
                displayed.catalog,
                displayed.catalogRefreshing,
                displayed.catalogFailure,
                keyword,
            ) {
                displayed.searchCatalog(keyword)
            }
        } else null
    val connectorCatalog =
        if (searchingAll) {
            rememberConnectorCatalog(
                connectorState,
                ConnectorDirectoryScope.All,
                connectorFilter,
                keyword,
                searchState.hasPendingInput,
                includePartial = true,
            )
        } else null
    val connectorRead =
        if (connectorCatalog != null) {
            remember(
                connectorCatalog,
                connectorState.connected,
                connectorState.target,
                connectorState.accounts,
                connectorState.cachedAccounts,
            ) {
                connectorState.searchCatalog(connectorCatalog)
            }
        } else null
    val computerRead =
        if (searchingAll) {
            val displayed =
                rememberComputersCatalogState(
                    computersState,
                    ComputersDirectoryScope.All,
                    keyword,
                    searchState.hasPendingInput,
                )
            remember(
                displayed.devices,
                displayed.directoryRefreshing,
                displayed.directoryFailure,
                displayed.presenceByHostId,
                keyword,
            ) {
                displayed.searchCatalog(keyword)
            }
        } else null
    val recents = workspaceSearch?.recentlyOpened?.collectAsStateWithLifecycle()?.value
    val resolvedWorkflowState =
        workflowState
            ?: remember(toolStartupFailed) {
                if (toolStartupFailed) {
                    WorkflowState(catalogFailure = WorkflowReadFailure.Failed(0L))
                } else WorkflowState()
            }
    val workflowEditing = workflowSelectedId != null && resolvedWorkflowState.isEditing
    val workflowWriting = workflowSelectedId != null && resolvedWorkflowState.writing
    val hubWriting =
        workflowWriting ||
            connectorState.customEditor?.saving == true ||
            (connectorSelectedTarget != null &&
                connectorState.permissionsOpen &&
                connectorState.permissionSave == ConnectorPermissionSave.Saving)
    val artifactQuery = ArtifactQuery(artifactPage.filter, searchState.keyword)
    val artifactFilterFocus = remember { FocusRequester() }
    val workflowFilterFocus = remember { FocusRequester() }
    val connectorFilterFocus = remember { FocusRequester() }
    val computersFilterFocus = remember { FocusRequester() }
    val connectorCategories =
        connectorState.browse.data?.categories
            ?: connectorState.matches
                ?.takeIf { it.filter == connectorFilter }
                ?.entries
                ?.data
                ?.categories
                .orEmpty()
    val trailingFilter: (@Composable (onMenuOpened: () -> Unit) -> Unit)? =
        when (searchState.type) {
            WorkspaceSearchType.Artifacts -> {
                { onMenuOpened ->
                    ArtifactTypeFilterButton(
                        filter = artifactPage.filter,
                        onFilter = onSelectArtifactFilter,
                        onMenuOpened = onMenuOpened,
                        focusRequester = artifactFilterFocus,
                        enabled = !hubWriting,
                    )
                }
            }
            WorkspaceSearchType.Workflows -> {
                { onMenuOpened ->
                    WorkflowScopeFilterButton(
                        scope = workflowRoute.scope,
                        onScope = onSelectWorkflowScope,
                        onMenuOpened = onMenuOpened,
                        focusRequester = workflowFilterFocus,
                        enabled = !workflowEditing && !hubWriting,
                    )
                }
            }
            WorkspaceSearchType.Connectors -> {
                { onMenuOpened ->
                    ConnectorFilterButton(
                        scope = connectorScope,
                        category = connectorCategory,
                        categories = connectorCategories,
                        setScope = onSelectConnectorScope,
                        setCategory = onSelectConnectorCategory,
                        onMenuOpened = onMenuOpened,
                        focusRequester = connectorFilterFocus,
                        enabled = !hubWriting,
                    )
                }
            }
            WorkspaceSearchType.Computers -> {
                { onMenuOpened ->
                    ComputersFilterButton(
                        scope = computersScope,
                        onScope = onSelectComputersScope,
                        onMenuOpened = onMenuOpened,
                        focusRequester = computersFilterFocus,
                        enabled = !hubWriting,
                    )
                }
            }
            else -> null
        }

    WorkspaceSearchScreen(
        state = listState.value,
        search = searchState,
        searchInputFocus = searchInputFocus,
        resolveMessageChats = { ids -> listOwner?.resolveSearchChats(ids) ?: emptySet() },
        onOpen = onOpenChat,
        remote = remote,
        workflowResults = workflowRead,
        connectorResults = connectorRead,
        computerResults = computerRead,
        workflowReadStartedAt = workflowState?.catalogStartedAt,
        connectorReadStartedAt = connectorCatalog?.startedAt,
        computerReadStartedAt = computersState.directoryStartedAt,
        workspacePreparation =
            when {
                workspaceReady -> null
                startupFailed && chats == null -> SearchRead.Failed
                else -> SearchRead.Loading
            },
        recentlyOpened = recents.orEmpty(),
        onOpenMessage = onOpenMessage,
        restoreResultFocus =
            LocalDestinationInteractive.current &&
                artifactSelectedId == null &&
                workflowSelectedId == null &&
                connectorSelectedTarget == null &&
                connectorState.customEditor?.session?.isCreate != true &&
                computerSelectedId == null,
        onOpenWorkflow = if (!searchWorkflowsAvailable) null else onOpenSearchWorkflow,
        onOpenArtifact = if (!searchArtifactsAvailable) null else onOpenSearchArtifact,
        onOpenConnector = if (!searchConnectorsAvailable) null else onOpenSearchConnector,
        onOpenComputer = if (!searchComputersAvailable) null else onOpenSearchComputer,
        typesEnabled = !hubWriting,
        onSelectType = onSelectType,
        guardResultNavigation = guardResultNavigation,
        actionErrors = actionErrors,
        trailingFilter = trailingFilter,
        includeToolbar = false,
        artifactsTab = { clearQuery, fallbackFocus ->
            val artifactState =
                if (activeArtifacts != null) {
                    val catalog =
                        remember(activeArtifacts, artifactQuery) {
                            activeArtifacts.observeCatalog(artifactQuery)
                        }
                    catalog.collectAsStateWithLifecycle().value
                } else {
                    remember(toolStartupFailed) {
                        if (toolStartupFailed) {
                            ArtifactCatalogState(failedRead = ArtifactCatalogFailure.Initial)
                        } else ArtifactCatalogState()
                    }
                }
            val refreshSnackbar =
                rememberArtifactRefreshFeedback(
                    artifactQuery,
                    artifactState,
                    artifactRefreshAnnouncements,
                )
            ArtifactCatalogBody(
                model = activeArtifacts,
                state = artifactState,
                refreshSnackbar = refreshSnackbar,
                query = artifactQuery,
                hasPendingInput = searchState.hasPendingInput,
                onFilter = onSelectArtifactFilter,
                onClearQuery = clearQuery,
                position = artifactPosition,
                selectedId = artifactSelectedId.takeIf { wide },
                returnFocus = artifactReturnFocus,
                fallbackFocus = fallbackFocus,
                filterFocus = artifactFilterFocus,
                onSelect = onSelectArtifactItem,
            )
        },
        workflowsTab = { clearQuery, fallbackFocus ->
            val canNavigate = !workflowEditing && !workflowWriting && !handoffPending
            val draftFocusAction =
                workflowRoute.takeIf { it.mode == WorkflowsMode.Directory }?.draftReturn
            WorkflowCatalogBody(
                model = activeWorkflows,
                state = resolvedWorkflowState,
                scope = workflowRoute.scope,
                selectedId = workflowSelectedId.takeIf { wide },
                keyword = searchState.keyword,
                hasPendingInput = searchState.hasPendingInput,
                position = workflowPosition,
                announced = workflowDirectoryAnnouncements,
                canNavigate = canNavigate,
                canCreate = workspaceReady && activeWorkflows != null,
                waitingForWorkspace = activeWorkflows == null && !toolStartupFailed,
                keepCreateFocus =
                    !workflowEditing &&
                        !workflowWriting &&
                        handoffPending &&
                        draftFocusAction == WorkflowDraftAction.Create,
                createError = createError,
                onCreate = onCreateWorkflow,
                restoreCreateFocus =
                    !handoffPending && draftFocusAction == WorkflowDraftAction.Create,
                onCreateFocusRestored = onWorkflowDraftFocusRestored,
                onScope = onSelectWorkflowScope,
                onClearQuery = clearQuery,
                onSelect = onSelectWorkflowItem,
                rowStillPresent = { id ->
                    activeWorkflows?.state?.value?.catalog?.any {
                        it.id == id && it.matches(workflowRoute.scope, searchState.keyword)
                    } != false
                },
                returnFocus = workflowReturnFocus,
                fallbackFocus = fallbackFocus,
                filterFocus = workflowFilterFocus,
            )
        },
        connectorsTab = { clearQuery, fallbackFocus ->
            ConnectorCatalogBody(
                scope = connectorScope,
                category = connectorCategory,
                query = searchState.keyword,
                directory = connectorState,
                hasPendingInput = searchState.hasPendingInput,
                filter = connectorFilter,
                position = connectorPosition,
                announcements = connectorAnnouncements,
                selected = connectorSelectedTarget.takeIf { wide },
                returnFocus = connectorReturnFocus,
                fallbackFocus = fallbackFocus,
                filterFocus = connectorFilterFocus,
                rowStillPresent = { target ->
                    val latest = activeConnectors?.uiState?.value
                    latest == null ||
                        latest
                            .connectorCatalog(
                                scope = connectorScope,
                                filter = connectorFilter,
                                query = searchState.keyword,
                            )
                            .sections
                            ?.containsTarget(target) == true
                },
                waitingForWorkspace = activeConnectors == null && !toolStartupFailed,
                onClearQuery = clearQuery,
                setScope = onSelectConnectorScope,
                setCategory = onSelectConnectorCategory,
                open = onSelectConnectorItem,
                canCreateCustom =
                    workspaceReady &&
                        activeConnectors != null &&
                        !hubWriting &&
                        connectorState.canChangeDefinition &&
                        connectorState.customEditor?.session?.isCreate != true,
                onCreateCustom = onCreateCustomConnector,
                restoreCreateCustomFocus = restoreCreateCustomConnectorFocus,
                onCreateCustomFocusRestored = onCreateCustomConnectorFocusRestored,
            )
        },
        computersTab = { clearQuery, fallbackFocus ->
            val untitledChat = stringResource(UiR.string.composer_new)
            val listSnapshot = listState.value
            val activeCloudChats =
                remember(listSnapshot.threadsByRecency, listSnapshot.indicators, untitledChat) {
                    val indicators = listSnapshot.indicators?.threads.orEmpty()
                    listSnapshot.threadsByRecency
                        .asSequence()
                        .filter {
                            it.hidden != true &&
                                !it.archived &&
                                indicators[it.id] == IndicatorsThreadsValue.ACTIVE
                        }
                        .map { chat ->
                            ActiveCloudChat(
                                id = chat.id,
                                title = chat.title?.takeIf(String::isNotBlank) ?: untitledChat,
                            )
                        }
                        .toList()
                }
            val cloudRunningKeys =
                remember(activeCloudChats) {
                    activeCloudChats.mapTo(mutableSetOf()) { activeCloudChatRowKey(it.id) }
                }
            val runningFrame = rememberRunningWaveFrame(computersPosition, cloudRunningKeys)
            ComputersCatalogBody(
                model = activeComputers,
                state = computersState,
                scope = computersScope,
                query = searchState.keyword,
                hasPendingInput = searchState.hasPendingInput,
                currentUserId = currentUserId,
                isWorkspaceAdmin = isWorkspaceAdmin,
                activeChats = activeCloudChats,
                runningIndicator = { row -> ChatRunningWave(runningFrame, row) },
                position = computersPosition,
                announcements = computersAnnouncements,
                selectedId = computerSelectedId.takeIf { wide },
                returnFocus = computersReturnFocus,
                fallbackFocus = fallbackFocus,
                filterFocus = computersFilterFocus,
                rowStillPresent = { id ->
                    val latest = activeComputers?.uiState?.value
                    latest == null ||
                        computersCatalogSections(
                                state = latest,
                                scope = computersScope,
                                query = searchState.keyword,
                            )
                            ?.containsId(id) == true
                },
                workspaceReady = workspaceReady,
                onClearQuery = clearQuery,
                onScope = onSelectComputersScope,
                onSelectDevice = onSelectComputerItem,
                onOpenChat = { chatId ->
                    listState.value.threadsByRecency
                        .firstOrNull { it.id == chatId && it.hidden != true && !it.archived }
                        ?.let(onOpenCloudActiveChat)
                },
                onManageLimit = onManageCloudLimit,
            )
        },
    )
}

private fun startupConnectorCatalogState(startupFailed: Boolean): ConnectorUiState =
    if (startupFailed) {
        ConnectorUiState(
            browse = ConnectorRead(failure = ConnectorReadFailure.Sustained),
            connected = ConnectorRead(failure = ConnectorReadFailure.Sustained),
            customConnectors = ConnectorRead(failure = ConnectorReadFailure.Sustained),
        )
    } else ConnectorUiState()
