package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.NewProjectChild
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.WorkspaceHubSearchField
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceSearchInputFocus
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.foryou.ForYouState
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag

@Composable
internal fun WorkspaceToolbarActionsHost(
    shareEpoch: Int,
    listState: State<ChatListUiState>,
    listOwner: ChatListModel?,
    chats: ChatListModel?,
    updateToolbarAction: UpdateToolbarAction?,
    chatFilterFocus: FocusRequester,
    settingsFocus: FocusRequester,
    namePresentation: WorkspaceNamePresentation?,
    restoreSettingsFocus: Boolean,
    onSettingsFocusRestored: () -> Unit,
    onOpenSettings: (Boolean) -> Unit,
) {
    key(shareEpoch) {
        WorkspaceToolbarActions(
            showFilter = true,
            listState = listState,
            selectFilter = listOwner?.let { it::selectFilter },
            markAllRead = chats?.let { it::markAllRead },
            update = updateToolbarAction,
            filterFocus = chatFilterFocus,
            settingsFocus = settingsFocus,
            openSettings = onOpenSettings,
            openProjectCreation =
                namePresentation?.let { names ->
                    { restoreFocus -> names.openProjectCreation(restoreFocus) }
                },
        )
    }
    if (namePresentation?.restoreCreationFocus == true) {
        LaunchedWhenInteractive(namePresentation) {
            val anchor = if (updateToolbarAction == null) chatFilterFocus else settingsFocus
            anchor.requestFocus()
            namePresentation.finishCreationFocus()
        }
    }
    LaunchedWhenInteractive(restoreSettingsFocus) {
        if (restoreSettingsFocus) {
            onSettingsFocusRestored()
            settingsFocus.requestFocus()
        }
    }
}

@Composable
internal fun WorkspaceListSearchFieldHost(
    modifier: Modifier,
    search: Boolean,
    listSearch: Boolean,
    activeHubSearch: ChatSearchState,
    searchInputFocus: WorkspaceSearchInputFocus,
    searchEntryFocus: FocusRequester,
    connectorNavigation: State<ConnectorUiState>?,
    selectedHubDetail: HubDetailKind?,
    workflowGuards: WorkspaceWorkflowGuards?,
    focusSearch: Boolean,
    onFocusedSearch: () -> Unit,
    findVisit: ConversationFindVisit?,
    chatFromWorkflows: Boolean,
    restoreSearchFocus: Boolean,
    onSearchFocusRestored: () -> Unit,
    onSearchEntryFocusChanged: (Boolean) -> Unit,
    onOpenSearch: () -> Unit,
) {
    if (search) {
        val savingPermissions by
            remember(connectorNavigation, selectedHubDetail) {
                derivedStateOf(structuralEqualityPolicy()) {
                    selectedHubDetail == HubDetailKind.Connector &&
                        connectorNavigation?.value?.let {
                            it.permissionsOpen &&
                                it.permissionSave == ConnectorPermissionSave.Saving
                        } == true
                }
            }
        WorkspaceHubSearchField(
            modifier,
            retainLivePageContent(listSearch, activeHubSearch),
            searchInputFocus,
            enabled =
                !savingPermissions && workflowGuards?.let { !it.editing && !it.writing } != false,
            focusOnEntry = focusSearch,
            onFocused = onFocusedSearch,
            onInputFocusGained = {
                // A late Find result must yield to focus in this pane.
                findVisit?.returnFocus?.cancel()
            },
        )
    } else {
        WorkspaceSearchEntry(
            modifier,
            searchEntryFocus,
            onSearchFocusChanged = onSearchEntryFocusChanged,
            openSearch = onOpenSearch,
        )
        LaunchedWhenInteractive(chatFromWorkflows, restoreSearchFocus) {
            if (restoreSearchFocus) {
                onSearchFocusRestored()
                searchEntryFocus.requestFocus()
            }
        }
    }
}

@Composable
internal fun WorkspaceListPaneHost(
    modifier: Modifier,
    windowWidthDp: Int,
    listWidth: Int?,
    workspaceSearchOpen: Boolean,
    target: WorkspaceTarget,
    artifactSource: String?,
    navigationSearch: SearchRoute,
    showHomeToolbar: Boolean,
    searchPredictiveBackEnabled: Boolean,
    animateNavigation: Boolean,
    activeHubSearch: ChatSearchState,
    hubSelectedArtifactId: String?,
    workflowRoute: WorkflowsRoute,
    hubSelectedConnectorSlug: String?,
    workspaceAvatar: (@Composable () -> Unit)?,
    connectorNavigation: State<ConnectorUiState>?,
    selectedHubDetail: HubDetailKind?,
    workflowGuards: WorkspaceWorkflowGuards?,
    searchInputFocus: WorkspaceSearchInputFocus,
    searchEntryFocus: FocusRequester,
    focusSearch: Boolean,
    onFocusedSearch: () -> Unit,
    findVisit: ConversationFindVisit?,
    chatFromWorkflows: Boolean,
    restoreSearchFocus: Boolean,
    onSearchFocusRestored: () -> Unit,
    onSearchEntryFocusChanged: (Boolean) -> Unit,
    toolbarActions: @Composable () -> Unit,
    listState: State<ChatListUiState>,
    listOwner: ChatListModel?,
    chats: ChatListModel?,
    cachedStartupChats: ChatListModel?,
    composer: ChatComposerModel?,
    composerInput: State<ComposerState>?,
    projectExpansion: ProjectExpansionModel?,
    namePresentation: WorkspaceNamePresentation?,
    forYouState: State<ForYouState>?,
    awaitingProjectChildrenState: State<Map<String, NewProjectChild>>,
    listPositions: List<LazyListState>,
    listUndoFocus: DirectoryReturnFocus,
    moveFocus: ProjectMoveFocus?,
    onMoveFocusFinished: (ProjectMoveFocus) -> Unit,
    confirmingProjectDelete: String?,
    onConfirmProjectDelete: (String) -> Unit,
    detailConversationId: String?,
    forYouVisible: Boolean,
    shareEpoch: Int,
    startupRecovery: (@Composable () -> Unit)?,
    snackbar: SnackbarHostState,
    workspaceSearch: WorkspaceSearchModel?,
    artifacts: ArtifactCatalogModel?,
    artifactPage: ArtifactPageState,
    artifactPosition: LazyListState,
    artifactReturnFocus: DirectoryReturnFocus,
    artifactRefreshAnnouncements: PaneReadAnnouncements,
    workflows: WorkflowModel?,
    displayedWorkflowRoute: WorkflowsRoute,
    workflowDirectoryPosition: LazyListState,
    workflowReturnFocus: DirectoryReturnFocus,
    directoryReadAnnouncements: PaneReadAnnouncements,
    connectors: ConnectorModel?,
    connectorDirectory: ConnectorDirectoryState,
    connectorBrowseFilter: ConnectorBrowseFilter?,
    connectorPosition: LazyListState,
    connectorReturnFocus: DirectoryReturnFocus,
    connectorDirectoryAnnouncements: PaneReadAnnouncements,
    workspaceReady: Boolean,
    searchWorkflowsAvailable: Boolean,
    searchArtifactsAvailable: Boolean,
    searchConnectorsAvailable: Boolean,
    handoffPending: Boolean,
    workflowDraftError: WorkflowDraftError?,
    searchPaneVisible: Boolean,
    listNavigationError: FeedbackReceipt<String>?,
    listNavigationErrors: SnapshotStateList<ListNavigationError>,
    actions: WorkspaceNavigationActions,
) {
    val interactive = LocalDestinationInteractive.current
    val listSearch =
        workspaceSearchOpen ||
            !interactive &&
                target != WorkspaceTarget.List &&
                artifactSource == null &&
                returnSearchRoute(navigationSearch, listWidth != null).isOpen
    val transition =
        if (listSearch || showHomeToolbar || !interactive) {
            rememberWorkspaceSearchTransition(
                listSearch,
                ownsBack = searchPredictiveBackEnabled,
                animateNavigation = animateNavigation,
                closeSearch = actions::closeSearch,
            )
        } else null
    WorkspaceSearchPane(
        transition = transition,
        liveSearch = listSearch,
        modifier =
            if (listSearch) {
                modifier
                    .observeReturnFocus(
                        activeHubSearch.returnFocus,
                        active =
                            interactive &&
                                hubSelectedArtifactId == null &&
                                workflowRoute.id == null &&
                                hubSelectedConnectorSlug == null,
                    )
                    .testTag("chat_search")
            } else modifier,
        toolbar = { searchTransition ->
            WorkspaceListSearchToolbar(
                widthDp = windowWidthDp,
                listWidth = listWidth,
                transition = searchTransition,
                liveSearch = listSearch,
                avatar = workspaceAvatar,
                searchBack = { WorkspaceSearchBackButton(actions::closeSearch) },
                field = { fieldModifier, search ->
                    WorkspaceListSearchFieldHost(
                        modifier = fieldModifier,
                        search = search,
                        listSearch = listSearch,
                        activeHubSearch = activeHubSearch,
                        searchInputFocus = searchInputFocus,
                        searchEntryFocus = searchEntryFocus,
                        connectorNavigation = connectorNavigation,
                        selectedHubDetail = selectedHubDetail,
                        workflowGuards = workflowGuards,
                        focusSearch = focusSearch,
                        onFocusedSearch = onFocusedSearch,
                        findVisit = findVisit,
                        chatFromWorkflows = chatFromWorkflows,
                        restoreSearchFocus = restoreSearchFocus,
                        onSearchFocusRestored = onSearchFocusRestored,
                        onSearchEntryFocusChanged = onSearchEntryFocusChanged,
                        onOpenSearch = actions::openSearch,
                    )
                },
                actions = toolbarActions,
            )
        },
    ) { search ->
        if (search) {
            WorkspaceHubPane(
                listState = listState,
                listOwner = listOwner,
                chats = chats,
                searchState = retainLivePageContent(listSearch, activeHubSearch),
                workspaceSearch = workspaceSearch,
                artifacts = artifacts,
                artifactPage = artifactPage,
                artifactPosition = artifactPosition,
                artifactReturnFocus = artifactReturnFocus,
                artifactRefreshAnnouncements = artifactRefreshAnnouncements,
                artifactSelectedId = hubSelectedArtifactId,
                workflows = workflows,
                workflowRoute = displayedWorkflowRoute,
                workflowPosition = workflowDirectoryPosition,
                workflowReturnFocus = workflowReturnFocus,
                workflowDirectoryAnnouncements = directoryReadAnnouncements,
                connectors = connectors,
                connectorDirectory = connectorDirectory,
                connectorFilter = retainLivePageContent(listSearch, connectorBrowseFilter),
                connectorPosition = connectorPosition,
                connectorReturnFocus = connectorReturnFocus,
                connectorAnnouncements = connectorDirectoryAnnouncements,
                connectorSelectedSlug = connectorDirectory.slug,
                searchInputFocus = searchInputFocus,
                wide = listWidth != null,
                workspaceReady = workspaceReady,
                startupRecovery = startupRecovery,
                searchWorkflowsAvailable = searchWorkflowsAvailable,
                searchArtifactsAvailable = searchArtifactsAvailable,
                searchConnectorsAvailable = searchConnectorsAvailable,
                handoffPending = handoffPending,
                createError = workflowDraftError?.takeIf { it.workflowId == null }?.message,
                onSelectType = actions::selectHubSearchType,
                guardResultNavigation = { actions.guardHubEdit(it) },
                actionErrors = { searchSnackbar ->
                    listOf(
                        listNavigationError
                            ?.takeIf { searchPaneVisible }
                            ?.let { error ->
                                PaneFeedbackError(error.order) {
                                    PaneFeedbackFailure(searchSnackbar, error, error.value) {
                                        listNavigationErrors.removeAll { it.receipt == error }
                                    }
                                }
                            },
                        chats?.let {
                            chatRowFailureError(
                                it,
                                listState.value.rowActionFailures.firstOrNull { failure ->
                                    failure.feedbackInSearch
                                },
                                searchSnackbar,
                            )
                        },
                    )
                },
                onOpenChat = actions::openHubChat,
                onOpenMessage = actions::openSearchMessage,
                onOpenSearchWorkflow = actions::openSearchWorkflow,
                onOpenSearchArtifact = actions::openSearchArtifact,
                onOpenSearchConnector = actions::openSearchConnector,
                onSelectArtifactFilter = actions::selectArtifactFilter,
                onSelectArtifactItem = actions::selectArtifactItem,
                onSelectWorkflowScope = actions::selectWorkflowScope,
                onSelectWorkflowItem = actions::selectWorkflowItem,
                onCreateWorkflow = actions::createWorkflow,
                onWorkflowDraftFocusRestored = actions::clearWorkflowDraftFocus,
                onSelectConnectorConnectedOnly = actions::selectConnectorConnectedOnly,
                onSelectConnectorCategory = actions::selectConnectorCategory,
                onSelectConnectorItem = actions::selectConnectorItem,
            )
        } else {
            WorkspaceChatListPane(
                listState = listState,
                listOwner = listOwner,
                chats = chats,
                cachedStartupChats = cachedStartupChats,
                composer = composer,
                composerInput = composerInput,
                projectExpansion = projectExpansion,
                namePresentation = namePresentation,
                forYouState = forYouState,
                awaitingProjectChildren = awaitingProjectChildrenState.value,
                listPositions = listPositions,
                listUndoFocus = listUndoFocus,
                moveFocus = moveFocus,
                confirmingProjectDelete = confirmingProjectDelete,
                selectedChatId = detailConversationId.takeIf { listWidth != null },
                wide = listWidth != null,
                forYouVisible = forYouVisible,
                shareEpoch = shareEpoch,
                startupRecovery = startupRecovery,
                snackbar = snackbar,
                onOpenChat = actions::openListChat,
                onOpenProvisionalChat = actions::openProvisionalChat,
                onRowAction = { id, action -> actions.rowAction(id, action) },
                onRequestMove = { actions.requestMove(it, fromList = true) },
                onMoveFocusFinished = onMoveFocusFinished,
                onRenameFocusFinished = actions::finishRenameFocus,
                onConfirmProjectDelete = onConfirmProjectDelete,
                onNewChat = { actions.startNewChat(it) },
                onOpenForYou = actions::openForYou,
            )
        }
    }
}
