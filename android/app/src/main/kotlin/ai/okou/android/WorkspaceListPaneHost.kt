package ai.okou.android

import ai.okou.android.auth.AccountAvatar
import ai.okou.android.auth.LocalWorkspaceAccount
import ai.okou.android.chat.SidebarPageEdge
import ai.okou.android.chat.WorkspaceHubSearchField
import ai.okou.android.chat.financialActions
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.components.statusandfeedback.OkouUnreadBadge
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.state.WorkspaceTarget
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkspaceToolbarActionsHost(state: WorkspaceState, frame: WorkspaceFrameSnapshot) {
    val models = frame.models
    val chrome = state.chrome
    val namePresentation = models.namePresentation
    key(chrome.shareEpoch) {
        WorkspaceToolbarActions(
            showFilter = true,
            listState = models.listState,
            selectFilter = models.listOwner?.let { it::selectFilter },
            markAllRead = models.chats?.let { it::markAllRead },
            filterFocus = chrome.chatFilterFocus,
            openProjectCreation =
                namePresentation?.let { names ->
                    { restoreFocus -> names.openProjectCreation(restoreFocus) }
                },
            // Beside its list, the chat is already in view.
            returnToChat = state.actions::returnToChat.takeIf { frame.listWidth == null },
        )
    }
    if (namePresentation?.restoreCreationFocus == true) {
        LaunchedWhenInteractive(namePresentation) {
            chrome.chatFilterFocus.restoreFocusIfKeyboard(state.platform.returnInputMode)
            namePresentation.finishCreationFocus()
        }
    }
}

/**
 * The bottom bar's account avatar: it opens Settings, as on iOS, where the avatar stands on its own
 * without a glass control behind it, inside the edge the bar's floating controls share. A
 * transparent Material surface gives it the ripple.
 */
@Composable
internal fun WorkspaceProfileButtonHost(state: WorkspaceState, updateAvailable: Boolean) {
    val chrome = state.chrome
    var focused by remember { mutableStateOf(false) }
    val label = stringResource(R.string.settings)
    val version = stringResource(UiR.string.updates_needed)
    OkouUnreadBadge(visible = updateAvailable) {
        Surface(
            onClick = { state.actions.openSettings(focused) },
            modifier =
                Modifier.size(OkouControl.minimumTarget)
                    .focusRequester(chrome.settingsFocus)
                    .onFocusChanged { focused = it.isFocused }
                    .testTag("workspace_settings")
                    .semantics {
                        contentDescription = label
                        if (updateAvailable) stateDescription = version
                    },
            shape = OkouFloatingControlDefaults.shape,
            color = Color.Transparent,
        ) {
            AccountAvatar(LocalWorkspaceAccount.current, OkouControl.minimumTarget)
        }
    }
    LaunchedWhenInteractive(chrome.restoreSettingsFocus) {
        if (chrome.restoreSettingsFocus) {
            chrome.restoreSettingsFocus = false
            chrome.settingsFocus.restoreFocusIfKeyboard(state.platform.returnInputMode)
        }
    }
}

/** The bottom bar's search circle; it opens search in place over the inbox header. */
@Composable
internal fun WorkspaceSearchButtonHost(state: WorkspaceState, frame: WorkspaceFrameSnapshot) {
    val chrome = state.chrome
    OkouFloatingIconButton(
        icon = UiR.drawable.okou_ic_search,
        contentDescription = stringResource(R.string.chat_search_short),
        onClick = state.actions::openSearch,
        modifier =
            Modifier.focusRequester(chrome.searchEntryFocus)
                .onFocusChanged { chrome.searchEntryFocused = it.isFocused }
                .testTag("workspace_search_entry"),
    )
    LaunchedWhenInteractive(frame.chatFromWorkflows, chrome.restoreSearchFocus) {
        if (chrome.restoreSearchFocus) {
            chrome.restoreSearchFocus = false
            chrome.searchEntryFocus.restoreFocusIfKeyboard(state.platform.returnInputMode)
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
    val transition =
        if (listSearch || detailBarMetrics.showHomeToolbar || !interactive) {
            rememberWorkspaceSearchTransition(
                listSearch,
                ownsBack = backNavigation.searchPredictiveBackEnabled,
                animateNavigation = frame.animateNavigation,
                closeSearch = actions::closeSearch,
            )
        } else null
    // The inbox stands on the sidebar's ground, as on iOS; search keeps the page's own. Only the
    // step between the two animates, so a light or dark switch changes the ground with its text.
    val sidebarColor = LocalOkouColors.current.tokens.sidebar
    val searchColor = MaterialTheme.colorScheme.background
    val reducedMotion = rememberReducedMotion()
    val animateNavigation = frame.animateNavigation
    val searchGround =
        transition?.animateFloat(
            transitionSpec = { tween(WorkspaceSearchMotionMillis, easing = OkouMotion.standard) },
            label = "Inbox ground",
        ) { search ->
            if (search) 1f else 0f
        }
    val ground: () -> Color = {
        val progress =
            if (searchGround == null || reducedMotion || !animateNavigation) {
                if (listSearch) 1f else 0f
            } else {
                searchGround.value
            }
        when (progress) {
            0f -> sidebarColor
            1f -> searchColor
            else -> lerp(sidebarColor, searchColor, progress)
        }
    }
    // Paint the ground before pageInsets() so it runs behind the system bars without recomposing.
    val paneModifier = modifier.drawBehind { drawRect(ground()) }.pageInsets()
    WorkspaceSearchPane(
        transition = transition,
        liveSearch = listSearch,
        modifier =
            if (listSearch) {
                paneModifier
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
            } else paneModifier,
        toolbar = { searchTransition ->
            // As on iOS, the header's controls stand on the inbox's page edge, where its rows'
            // content and bottom bar start, inside the toolbar's own inset.
            val headerEdge =
                (SidebarPageEdge - workspaceToolbarInset(frame.windowWidthDp, listWidth))
                    .coerceAtLeast(0.dp)
            WorkspaceListSearchToolbar(
                widthDp = frame.windowWidthDp,
                listWidth = listWidth,
                transition = searchTransition,
                liveSearch = listSearch,
                avatar =
                    workspaceAvatar?.let { avatar ->
                        { Box(Modifier.padding(start = headerEdge)) { avatar() } }
                    },
                searchBack = { WorkspaceSearchBackButton(actions::searchBack) },
                field = { fieldModifier, search ->
                    WorkspaceListSearchFieldHost(
                        state = state,
                        frame = frame,
                        search = search,
                        listSearch = listSearch,
                        modifier = fieldModifier,
                    )
                },
                actions = {
                    WorkspaceToolbarActionsHost(state, frame)
                    Spacer(Modifier.width((headerEdge - OkouSpace.sm).coerceAtLeast(0.dp)))
                },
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
                onManageCloudLimit = financialActions?.manageCloudLimit(state.platform),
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
                ground = ground,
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
                barLeading = { WorkspaceProfileButtonHost(state, frame.updateAvailable) },
                barTrailing = { WorkspaceSearchButtonHost(state, frame) },
            )
        }
    }
}
