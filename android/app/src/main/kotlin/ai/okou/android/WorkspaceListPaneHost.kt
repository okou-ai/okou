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
internal fun WorkspaceToolbarActionsHost(state: WorkspaceState, frame: WorkspaceFrameSnapshot) {
    val models = frame.models
    val chrome = state.chrome
    val namePresentation = models.namePresentation
    val updateToolbarAction = frame.updateToolbarAction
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
            anchor.restoreFocusIfKeyboard(state.platform.returnInputMode)
            namePresentation.finishCreationFocus()
        }
    }
    LaunchedWhenInteractive(chrome.restoreSettingsFocus) {
        if (chrome.restoreSettingsFocus) {
            chrome.restoreSettingsFocus = false
            chrome.settingsFocus.restoreFocusIfKeyboard(state.platform.returnInputMode)
        }
    }
}

@Composable
internal fun WorkspaceListSearchFieldHost(
    state: WorkspaceState,
    frame: WorkspaceFrameSnapshot,
    search: Boolean,
    listSearch: Boolean,
    modifier: Modifier = Modifier,
) {
    val chrome = state.chrome
    val workflowGuards = frame.backNavigation.workflowGuards
    if (search) {
        val connectorNavigation = frame.connectorNavigation
        val selectedHubDetail = frame.hub.selectedHubDetail
        val savingConnector by
            remember(connectorNavigation, selectedHubDetail) {
                derivedStateOf(structuralEqualityPolicy()) {
                    selectedHubDetail == HubDetailKind.Connector &&
                        connectorNavigation?.value?.let {
                            it.customEditor?.saving == true ||
                                (it.permissionsOpen &&
                                    it.permissionSave == ConnectorPermissionSave.Saving)
                        } == true
                }
            }
        WorkspaceHubSearchField(
            modifier,
            retainLivePageContent(listSearch, frame.activeHubSearch),
            chrome.searchInputFocus,
            enabled =
                !savingConnector && workflowGuards?.let { !it.editing && !it.writing } != false,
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
        LaunchedWhenInteractive(frame.chatFromWorkflows, chrome.restoreSearchFocus) {
            if (chrome.restoreSearchFocus) {
                chrome.restoreSearchFocus = false
                chrome.searchEntryFocus.restoreFocusIfKeyboard(state.platform.returnInputMode)
            }
        }
    }
}

@Composable
internal fun WorkspaceListPaneHost(
    state: WorkspaceState,
    frame: WorkspaceFrameSnapshot,
    workspaceAvatar: (@Composable () -> Unit)?,
    startupRecovery: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val models = frame.models
    val session = frame.session
    val detailBarMetrics = frame.detailBarMetrics
    val backNavigation = frame.backNavigation
    val chrome = state.chrome
    val actions = state.actions
    val hub = frame.hub
    val activeHubSearch = frame.activeHubSearch
    val listWidth = frame.listWidth
    val interactive = LocalDestinationInteractive.current
    val listSearch =
        hub.workspaceSearchOpen ||
            !interactive &&
                frame.target != WorkspaceTarget.List &&
                hub.artifactSource == null &&
                returnSearchRoute(frame.navigation.search, listWidth != null).isOpen
    val closeSearch = { actions.closeSearch() }
    val transition =
        if (listSearch || detailBarMetrics.showHomeToolbar || !interactive) {
            rememberWorkspaceSearchTransition(
                listSearch,
                ownsBack = backNavigation.searchPredictiveBackEnabled,
                animateNavigation = frame.animateNavigation,
                closeSearch = closeSearch,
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
                                frame.workflowRoute.id == null &&
                                hub.hubSelectedConnectorTarget == null &&
                                !hub.hubCreatingCustomConnector &&
                                hub.hubSelectedComputerId == null,
                    )
                    .testTag("chat_search")
            } else modifier,
        toolbar = { searchTransition ->
            WorkspaceListSearchToolbar(
                widthDp = frame.windowWidthDp,
                listWidth = listWidth,
                transition = searchTransition,
                liveSearch = listSearch,
                avatar = workspaceAvatar,
                searchBack = { WorkspaceSearchBackButton(closeSearch) },
                field = { fieldModifier, search ->
                    WorkspaceListSearchFieldHost(
                        state = state,
                        frame = frame,
                        search = search,
                        listSearch = listSearch,
                        modifier = fieldModifier,
                    )
                },
                actions = { WorkspaceToolbarActionsHost(state, frame) },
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
                artifactPage = frame.artifactVisit.page,
                artifactPosition = frame.artifactVisit.position,
                artifactReturnFocus = frame.artifactVisit.returnFocus,
                artifactRefreshAnnouncements = chrome.artifactRefreshAnnouncements,
                artifactSelectedId = hub.hubSelectedArtifactId,
                workflows = models.workflows,
                workflowRoute = frame.workflowRoute,
                workflowPosition = chrome.workflowDirectoryPosition,
                workflowReturnFocus = frame.workflowReturnFocus,
                workflowDirectoryAnnouncements = chrome.directoryReadAnnouncements,
                connectors = models.connectors,
                connectorDirectory = state.connectorDirectory,
                connectorFilter = retainLivePageContent(listSearch, hub.connectorBrowseFilter),
                connectorPosition = chrome.connectorPosition,
                connectorReturnFocus = frame.connectorReturnFocus,
                connectorAnnouncements = chrome.connectorDirectoryAnnouncements,
                connectorSelectedTarget = frame.connectorSelectedTarget,
                computers = models.computers,
                computersDirectory = state.computersDirectory,
                computersPosition = chrome.computersPosition,
                computersReturnFocus = frame.computersReturnFocus,
                computersAnnouncements = chrome.computersDirectoryAnnouncements,
                computerSelectedId = hub.hubSelectedComputerId,
                currentUserId = models.actionUserId,
                computerLimit = models.computerLimit,
                isWorkspaceAdmin = models.isWorkspaceAdmin,
                searchInputFocus = chrome.searchInputFocus,
                wide = listWidth != null,
                workspaceReady = frame.workspaceReady,
                startupRecovery = startupRecovery,
                searchWorkflowsAvailable = hub.searchWorkflowsAvailable,
                searchArtifactsAvailable = hub.searchArtifactsAvailable,
                searchConnectorsAvailable = hub.searchConnectorsAvailable,
                searchComputersAvailable = hub.searchComputersAvailable,
                handoffPending = frame.handoffPending,
                createError = frame.workflowDraftError?.takeIf { it.workflowId == null }?.message,
                onSelectType = actions::selectHubSearchType,
                guardResultNavigation = { actions.guardHubEdit(it) },
                actionErrors = { searchSnackbar ->
                    listOf(
                        frame.listNavigationError
                            ?.takeIf { frame.searchPaneVisible }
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
                onOpenSearchComputer = actions::openSearchComputer,
                onSelectArtifactFilter = actions::selectArtifactFilter,
                onSelectArtifactItem = actions::selectArtifactItem,
                onSelectWorkflowScope = actions::selectWorkflowScope,
                onSelectWorkflowItem = actions::selectWorkflowItem,
                onCreateWorkflow = actions::createWorkflow,
                onWorkflowDraftFocusRestored = actions::clearWorkflowDraftFocus,
                onSelectConnectorScope = actions::selectConnectorScope,
                onSelectConnectorCategory = actions::selectConnectorCategory,
                onSelectConnectorItem = actions::selectConnectorItem,
                restoreCreateCustomConnectorFocus = chrome.restoreCreateCustomFocus,
                onCreateCustomConnector = actions::openNewCustomConnector,
                onCreateCustomConnectorFocusRestored = { chrome.restoreCreateCustomFocus = false },
                onSelectComputersScope = actions::selectComputersScope,
                onSelectComputerItem = actions::selectComputerItem,
                onOpenCloudActiveChat = actions::openCloudActiveChat,
                onManageCloudLimit = actions::manageCloudComputersLimit,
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
                listUndoFocus = frame.listUndoFocus,
                moveFocus = chrome.moveFocus,
                confirmingProjectDelete = chrome.confirmingProjectDelete,
                selectedChatId = session.detailConversationId.takeIf { listWidth != null },
                wide = listWidth != null,
                forYouVisible = frame.forYouVisible,
                shareEpoch = chrome.shareEpoch,
                startupRecovery = startupRecovery,
                snackbar = models.snackbar,
                onOpenChat = actions::openListChat,
                onOpenProvisionalChat = actions::openProvisionalChat,
                onRowAction = { id, action -> actions.rowAction(id, action) },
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
