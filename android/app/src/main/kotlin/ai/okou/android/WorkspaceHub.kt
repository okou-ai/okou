package ai.okou.android

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.artifacts.ArtifactCatalogBody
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
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.connectorDirectorySections
import ai.okou.android.connectors.rememberConnectorCatalogSections
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.remotedevices.ActiveCloudChat
import ai.okou.android.remotedevices.ComputersCatalogBody
import ai.okou.android.remotedevices.ComputersFilterButton
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.activeCloudChatRowKey
import ai.okou.android.remotedevices.computersCatalogSections
import ai.okou.android.remotedevices.rememberComputersCatalogState
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.state.ComputersDirectoryState
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowScope
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.workflows.WorkflowCatalogBody
import ai.okou.android.workflows.WorkflowModel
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
    workflowPosition: LazyListState,
    workflowReturnFocus: DirectoryReturnFocus,
    workflowDirectoryAnnouncements: PaneReadAnnouncements,
    connectors: ConnectorModel?,
    connectorDirectory: ConnectorDirectoryState,
    connectorFilter: ConnectorBrowseFilter?,
    connectorPosition: LazyListState,
    connectorReturnFocus: DirectoryReturnFocus,
    connectorAnnouncements: PaneReadAnnouncements,
    connectorSelectedTarget: ConnectorTarget?,
    computers: RemoteDeviceDirectoryModel? = null,
    computersDirectory: ComputersDirectoryState = remember { ComputersDirectoryState() },
    computersPosition: LazyListState = rememberLazyListState(),
    computersReturnFocus: DirectoryReturnFocus = remember { DirectoryReturnFocus() },
    computersAnnouncements: PaneReadAnnouncements = remember { PaneReadAnnouncements() },
    computerSelectedId: String? = null,
    currentUserId: String? = null,
    computerLimit: Int? = null,
    isWorkspaceAdmin: Boolean = false,
    searchInputFocus: WorkspaceSearchInputFocus,
    wide: Boolean,
    workspaceReady: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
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
    onCreateWorkflow: (Boolean) -> Unit,
    onWorkflowDraftFocusRestored: () -> Unit,
    onSelectConnectorScope: (ConnectorDirectoryScope) -> Unit,
    onSelectConnectorCategory: (String?) -> Unit,
    onSelectConnectorItem: (ConnectorEntry) -> Unit,
    restoreCreateCustomConnectorFocus: Boolean = false,
    onCreateCustomConnector: (() -> Unit)? = null,
    onCreateCustomConnectorFocusRestored: () -> Unit = {},
    onSelectComputersScope: (ComputersDirectoryScope) -> Unit = {},
    onSelectComputerItem: (RemoteDeviceItem) -> Unit = {},
    onOpenCloudActiveChat: (ConfirmedChat) -> Unit = onOpenChat,
    onManageCloudLimit: () -> Boolean = { false },
) {
    val remote = workspaceSearch?.results?.collectAsStateWithLifecycle()?.value
    val keyword = searchState.keyword
    val type = searchState.type
    val all = type == WorkspaceSearchType.All
    val searchingAll = all && keyword.isNotEmpty()
    val workflowScope = if (all) WorkflowScope.All else workflowRoute.scope
    val connectorScope = if (all) ConnectorDirectoryScope.All else connectorDirectory.scope
    val computerScope = if (all) ComputersDirectoryScope.All else computersDirectory.scope
    val currentWorkflows = workflows?.state?.collectAsStateWithLifecycle()?.value
    val connectorState =
        connectors?.uiState?.collectAsStateWithLifecycle()?.value ?: remember { ConnectorUiState() }
    // The directory, preview and total must see the same access changes even during composition.
    val workflowState =
        if (currentWorkflows != null && (searchingAll || type == WorkspaceSearchType.Workflows)) {
            rememberWorkflowCatalogState(
                currentWorkflows,
                workflowScope,
                keyword,
                searchState.hasPendingInput,
            )
        } else currentWorkflows
    val connectorSections =
        if (searchingAll || type == WorkspaceSearchType.Connectors) {
            rememberConnectorCatalogSections(
                connectorState,
                connectorScope,
                connectorFilter,
                keyword,
                searchState.hasPendingInput,
                includePartial = all,
            )
        } else null
    val currentComputers =
        computers?.uiState?.collectAsStateWithLifecycle()?.value
            ?: remember { RemoteDeviceDirectoryUiState() }
    val computersState =
        if (searchingAll || type == WorkspaceSearchType.Computers) {
            rememberComputersCatalogState(
                currentComputers,
                computerScope,
                keyword,
                searchState.hasPendingInput,
            )
        } else currentComputers
    val workflowRead =
        if (keyword.isNotEmpty() && type.includes(WorkspaceSearchType.Workflows)) {
            remember(
                workflowState?.catalog,
                workflowState?.catalogRefreshing,
                workflowState?.catalogFailure,
                keyword,
                workflowScope,
            ) {
                workflowState?.searchCatalog(keyword, workflowScope)
            }
        } else null
    val connectorRead =
        if (keyword.isNotEmpty() && type.includes(WorkspaceSearchType.Connectors)) {
            remember(
                connectorSections,
                connectorState.connected,
                connectorState.customConnectors,
                connectorState.matches,
                connectorState.target,
                connectorState.accounts,
                connectorState.cachedAccounts,
                keyword,
                connectorScope,
                connectorFilter,
            ) {
                connectorState.searchCatalog(
                    keyword,
                    connectorScope,
                    connectorFilter,
                    connectorSections,
                )
            }
        } else null
    val computerRead =
        if (keyword.isNotEmpty() && type.includes(WorkspaceSearchType.Computers)) {
            remember(
                computersState.devices,
                computersState.directoryRefreshing,
                computersState.directoryFailure,
                computersState.presenceByHostId,
                keyword,
                computerScope,
            ) {
                computersState.searchCatalog(keyword, computerScope)
            }
        } else null
    val connectorReadStartedAt =
        remember(
            connectorState.connected.startedAt,
            connectorState.customConnectors.startedAt,
            connectorState.matches,
            connectorFilter,
            all,
        ) {
            if (!all || connectorFilter == null) return@remember null
            val matchStart =
                connectorState.matches?.takeIf { it.filter == connectorFilter }?.entries?.startedAt
            listOfNotNull(
                    connectorState.connected.startedAt,
                    connectorState.customConnectors.startedAt,
                    matchStart,
                )
                .maxByOrNull { it.elapsedNow() }
        }
    val recents = workspaceSearch?.recentlyOpened?.collectAsStateWithLifecycle()?.value
    val resolvedWorkflowState = workflowState ?: remember { WorkflowState() }
    val workflowEditing = resolvedWorkflowState.isEditing
    val workflowWriting = resolvedWorkflowState.writing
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
    val toolStartupRecovery = startupRecovery.takeIf { chats == null }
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
                        scope = connectorDirectory.scope,
                        category = connectorDirectory.category,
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
                        scope = computersDirectory.scope,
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
        connectorReadStartedAt = connectorReadStartedAt,
        computerReadStartedAt = computersState.directoryStartedAt,
        workspacePreparation =
            when {
                workspaceReady -> null
                startupRecovery != null && chats == null -> SearchRead.Failed
                else -> SearchRead.Loading
            },
        recentlyOpened = recents.orEmpty(),
        onOpenMessage = onOpenMessage,
        restoreResultFocus =
            LocalDestinationInteractive.current &&
                artifactSelectedId == null &&
                workflowRoute.id == null &&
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
        startupRecovery = startupRecovery,
        includeToolbar = false,
        artifactsTab = { clearQuery, fallbackFocus ->
            val artifactState =
                if (artifacts != null) {
                    remember(artifacts, artifactQuery) { artifacts.observeCatalog(artifactQuery) }
                        .collectAsStateWithLifecycle()
                        .value
                } else {
                    remember { ArtifactCatalogState() }
                }
            val refreshSnackbar =
                rememberArtifactRefreshFeedback(
                    artifactQuery,
                    artifactState,
                    artifactRefreshAnnouncements,
                )
            ArtifactCatalogBody(
                model = artifacts,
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
                startupRecovery = toolStartupRecovery.takeIf { artifactSelectedId == null || wide },
            )
        },
        workflowsTab = { clearQuery, fallbackFocus ->
            val canNavigate = !workflowEditing && !workflowWriting && !handoffPending
            val draftFocusAction = workflowRoute.draftReturn?.action
            WorkflowCatalogBody(
                model = workflows,
                state = resolvedWorkflowState,
                scope = workflowRoute.scope,
                selectedId = workflowRoute.id.takeIf { wide },
                keyword = searchState.keyword,
                position = workflowPosition,
                announced = workflowDirectoryAnnouncements,
                canNavigate = canNavigate,
                canCreate = workspaceReady && workflows != null,
                waitingForWorkspace = workflows == null,
                startupRecovery = toolStartupRecovery.takeIf { workflowRoute.id == null || wide },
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
                    workflows?.state?.value?.catalog?.any {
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
                scope = connectorDirectory.scope,
                category = connectorDirectory.category,
                query = searchState.keyword,
                directory = connectorState,
                sections = connectorSections,
                filter = connectorFilter,
                position = connectorPosition,
                announcements = connectorAnnouncements,
                selected = connectorSelectedTarget.takeIf { wide },
                returnFocus = connectorReturnFocus,
                fallbackFocus = fallbackFocus,
                filterFocus = connectorFilterFocus,
                rowStillPresent = { target ->
                    val latest = connectors?.uiState?.value
                    latest == null ||
                        connectorDirectorySections(
                                state = latest,
                                scope = connectorDirectory.scope,
                                category = connectorDirectory.category,
                                filter = connectorFilter,
                                query = searchState.keyword,
                            )
                            ?.containsTarget(target) == true
                },
                waitingForWorkspace = connectors == null,
                startupRecovery =
                    toolStartupRecovery.takeIf { connectorSelectedTarget == null || wide },
                onClearQuery = clearQuery,
                setScope = onSelectConnectorScope,
                setCategory = onSelectConnectorCategory,
                open = onSelectConnectorItem,
                canCreateCustom =
                    workspaceReady &&
                        connectors != null &&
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
                model = computers,
                directory = computersState,
                scope = computersDirectory.scope,
                query = searchState.keyword,
                currentUserId = currentUserId,
                computerLimit = computerLimit,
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
                    val latest = computers?.uiState?.value
                    latest == null ||
                        computersCatalogSections(
                                state = latest,
                                scope = computersDirectory.scope,
                                query = searchState.keyword,
                            )
                            ?.containsId(id) == true
                },
                workspaceReady = workspaceReady,
                startupRecovery = toolStartupRecovery.takeIf { computerSelectedId == null || wide },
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
