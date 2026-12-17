package ai.okou.android

import ai.okou.android.chat.WorkspaceHubSearchField
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.state.WorkspaceTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@Composable
internal fun WorkspaceToolbarActionsHost(state: WorkspaceState) {
    val models = state.models
    val chrome = state.chrome
    val namePresentation = models.namePresentation
    val updateToolbarAction = models.updateToolbarAction
    key(chrome.shareEpoch) {
        WorkspaceToolbarActions(
            showFilter = true,
            listState = models.listState,
            selectFilter = models.listOwner?.let { it::selectFilter },
            markAllRead = models.chats?.let { it::markAllRead },
            update = updateToolbarAction,
            filterFocus = chrome.chatFilterFocus,
            settingsFocus = chrome.settingsFocus,
            openSettings = state.actions::openSettings,
            openProjectCreation =
                namePresentation?.let { names ->
                    { restoreFocus -> names.openProjectCreation(restoreFocus) }
                },
        )
    }
    if (namePresentation?.restoreCreationFocus == true) {
        LaunchedWhenInteractive(namePresentation) {
            val anchor =
                if (updateToolbarAction == null) chrome.chatFilterFocus else chrome.settingsFocus
            anchor.requestFocus()
            namePresentation.finishCreationFocus()
        }
    }
    LaunchedWhenInteractive(chrome.restoreSettingsFocus) {
        if (chrome.restoreSettingsFocus) {
            chrome.restoreSettingsFocus = false
            chrome.settingsFocus.requestFocus()
        }
    }
}

@Composable
internal fun WorkspaceListSearchFieldHost(
    state: WorkspaceState,
    search: Boolean,
    listSearch: Boolean,
    workflowGuards: WorkspaceWorkflowGuards?,
    modifier: Modifier = Modifier,
) {
    val chrome = state.chrome
    if (search) {
        val connectorNavigation = state.connectorNavigation
        val selectedHubDetail = state.hub.selectedHubDetail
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
            retainLivePageContent(listSearch, state.activeHubSearch),
            chrome.searchInputFocus,
            enabled =
                !savingPermissions && workflowGuards?.let { !it.editing && !it.writing } != false,
            focusOnEntry = chrome.focusSearch,
            onFocused = { chrome.focusSearch = false },
            onInputFocusGained = {
                // A late Find result must yield to focus in this pane.
                state.findVisit?.returnFocus?.cancel()
            },
        )
    } else {
        WorkspaceSearchEntry(
            modifier,
            chrome.searchEntryFocus,
            onSearchFocusChanged = { chrome.searchEntryFocused = it },
            openSearch = state.actions::openSearch,
        )
        LaunchedWhenInteractive(state.chatFromWorkflows, chrome.restoreSearchFocus) {
            if (chrome.restoreSearchFocus) {
                chrome.restoreSearchFocus = false
                chrome.searchEntryFocus.requestFocus()
            }
        }
    }
}

@Composable
internal fun WorkspaceListPaneHost(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
    detailBarMetrics: WorkspaceDetailBarMetrics,
    backNavigation: WorkspaceBackNavigation,
    toolbarActions: @Composable () -> Unit,
    workspaceAvatar: (@Composable () -> Unit)?,
    startupRecovery: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val models = state.models
    val chrome = state.chrome
    val actions = state.actions
    val hub = state.hub
    val activeHubSearch = state.activeHubSearch
    val listWidth = state.listWidth
    val interactive = LocalDestinationInteractive.current
    val listSearch =
        hub.workspaceSearchOpen ||
            !interactive &&
                state.target != WorkspaceTarget.List &&
                hub.artifactSource == null &&
                returnSearchRoute(state.navigation.search, listWidth != null).isOpen
    val transition =
        if (listSearch || detailBarMetrics.showHomeToolbar || !interactive) {
            rememberWorkspaceSearchTransition(
                listSearch,
                ownsBack = backNavigation.searchPredictiveBackEnabled,
                animateNavigation = state.animateNavigation,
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
                                hub.hubSelectedArtifactId == null &&
                                state.workflowRoute.id == null &&
                                hub.hubSelectedConnectorSlug == null,
                    )
                    .testTag("chat_search")
            } else modifier,
        toolbar = { searchTransition ->
            WorkspaceListSearchToolbar(
                widthDp = state.windowWidthDp,
                listWidth = listWidth,
                transition = searchTransition,
                liveSearch = listSearch,
                avatar = workspaceAvatar,
                searchBack = { WorkspaceSearchBackButton(actions::closeSearch) },
                field = { fieldModifier, search ->
                    WorkspaceListSearchFieldHost(
                        state = state,
                        search = search,
                        listSearch = listSearch,
                        workflowGuards = backNavigation.workflowGuards,
                        modifier = fieldModifier,
                    )
                },
                actions = toolbarActions,
            )
        },
    ) { search ->
        if (search) {
            WorkspaceHubPane(
                listState = models.listState,
                listOwner = models.listOwner,
                chats = models.chats,
                searchState = retainLivePageContent(listSearch, activeHubSearch),
                workspaceSearch = models.workspaceSearch,
                artifacts = models.artifacts,
                artifactPage = state.artifactPage,
                artifactPosition = state.artifactPosition,
                artifactReturnFocus = state.artifactReturnFocus,
                artifactRefreshAnnouncements = chrome.artifactRefreshAnnouncements,
                artifactSelectedId = hub.hubSelectedArtifactId,
                workflows = models.workflows,
                workflowRoute = state.displayedWorkflowRoute,
                workflowPosition = chrome.workflowDirectoryPosition,
                workflowReturnFocus = chrome.workflowReturnFocus,
                workflowDirectoryAnnouncements = chrome.directoryReadAnnouncements,
                connectors = models.connectors,
                connectorDirectory = state.connectorDirectory,
                connectorFilter = retainLivePageContent(listSearch, hub.connectorBrowseFilter),
                connectorPosition = chrome.connectorPosition,
                connectorReturnFocus = chrome.connectorReturnFocus,
                connectorAnnouncements = chrome.connectorDirectoryAnnouncements,
                connectorSelectedSlug = state.connectorDirectory.slug,
                searchInputFocus = chrome.searchInputFocus,
                wide = listWidth != null,
                workspaceReady = state.workspaceReady,
                startupRecovery = startupRecovery,
                searchWorkflowsAvailable = hub.searchWorkflowsAvailable,
                searchArtifactsAvailable = hub.searchArtifactsAvailable,
                searchConnectorsAvailable = hub.searchConnectorsAvailable,
                handoffPending = state.handoffPending,
                createError = state.workflowDraftError?.takeIf { it.workflowId == null }?.message,
                onSelectType = actions::selectHubSearchType,
                guardResultNavigation = { actions.guardHubEdit(it) },
                actionErrors = { searchSnackbar ->
                    listOf(
                        state.listNavigationError
                            ?.takeIf { state.searchPaneVisible }
                            ?.let { error ->
                                PaneFeedbackError(error.order) {
                                    PaneFeedbackFailure(searchSnackbar, error, error.value) {
                                        chrome.listNavigationErrors.removeAll {
                                            it.receipt == error
                                        }
                                    }
                                }
                            },
                        models.chats?.let {
                            chatRowFailureError(
                                it,
                                models.listState.value.rowActionFailures.firstOrNull { failure ->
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
                listState = models.listState,
                listOwner = models.listOwner,
                chats = models.chats,
                cachedStartupChats = models.cachedStartupChats,
                composer = models.composer,
                composerInput = models.composerInput,
                projectExpansion = models.projectExpansion,
                namePresentation = models.namePresentation,
                forYouState = models.forYouState,
                awaitingProjectChildren = session.awaitingProjectChildrenState.value,
                listPositions = chrome.listPositions,
                listUndoFocus = chrome.listUndoFocus,
                moveFocus = chrome.moveFocus,
                confirmingProjectDelete = chrome.confirmingProjectDelete,
                selectedChatId = session.detailConversationId.takeIf { listWidth != null },
                wide = listWidth != null,
                forYouVisible = state.forYouVisible,
                shareEpoch = chrome.shareEpoch,
                startupRecovery = startupRecovery,
                snackbar = models.snackbar,
                onOpenChat = actions::openListChat,
                onOpenProvisionalChat = actions::openProvisionalChat,
                onRowAction = { id, action -> actions.rowAction(id, action) },
                onRequestMove = { actions.requestMove(it, fromList = true) },
                onMoveFocusFinished = { request ->
                    if (chrome.moveFocus == request) chrome.moveFocus = null
                },
                onRenameFocusFinished = actions::finishRenameFocus,
                onConfirmProjectDelete = { id -> chrome.confirmingProjectDelete = id },
                onNewChat = { actions.startNewChat(it) },
                onOpenForYou = actions::openForYou,
            )
        }
    }
}
