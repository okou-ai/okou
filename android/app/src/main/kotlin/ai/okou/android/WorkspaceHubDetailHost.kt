package ai.okou.android

import ai.okou.android.artifacts.ArtifactDetailPane
import ai.okou.android.artifacts.rememberArtifactPreviewActions
import ai.okou.android.artifacts.rememberHubArtifactQuoteHandler
import ai.okou.android.auth.SessionStage
import ai.okou.android.chat.ConversationLink
import ai.okou.android.connectors.ConnectorDetailHost
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorReadFailure
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.DirectConnectorDetailScreen
import ai.okou.android.remotedevices.ComputerDetailHost
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.workflows.WorkflowDetailHost
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun WorkspaceDirectConnectorHost(
    page: WorkspaceScreen.DirectConnector,
    state: WorkspaceState,
) {
    val models = state.models
    val startupFailed = state.sessionStage == SessionStage.Unavailable && models.chats == null
    val connectors = models.connectors.takeUnless { startupFailed }
    val target = ConnectorTarget.Builtin(page.slug)
    DirectConnectorDetailScreen(
        model = connectors,
        slug = page.slug,
        actionsEnabled = state.workspaceReady,
        ownsVisibility = false,
        handleSystemBack = false,
        state =
            connectors?.uiState?.collectAsStateWithLifecycle()?.value
                ?: remember(startupFailed, target) {
                    startupConnectorDetailState(startupFailed, target)
                },
        close = state.actions::leaveDirectConnector,
    )
}

private fun WorkspaceChromeState.disableWorkflowLink(id: String) {
    unavailableTriggerLinks += ConversationLink.Workflow(id)
}

@Composable
internal fun WorkspaceDirectWorkflowHost(route: WorkflowsRoute, state: WorkspaceState) {
    val inputs = state.inputs
    val models = inputs.models
    val chrome = state.chrome
    val actions = state.actions
    val startupFailed = state.sessionStage == SessionStage.Unavailable && models.chats == null
    val workflows = models.workflows.takeUnless { startupFailed }
    val input = workflows?.state?.collectAsStateWithLifecycle()?.value
    val linkedWorkflowId = route.id.takeIf { route.triggerSource != null }
    if (linkedWorkflowId != null) {
        val workflowState = input ?: WorkflowState()
        val failure = workflowState.detailFailure.takeIf { !workflowState.hasDetail }
        LaunchedWhenInteractive(linkedWorkflowId, failure) {
            if (failure != null) {
                if (failure == WorkflowReadFailure.Unavailable) {
                    chrome.disableWorkflowLink(linkedWorkflowId)
                }
                val origin = state.workflowOrigin
                val threadId =
                    origin.artifacts?.sourceId ?: (origin.target as? WorkspaceTarget.Chat)?.id
                actions.closeWorkflows()
                if (threadId != null) {
                    state.conversationActions.showConversationNavigationError(
                        threadId,
                        state.platform.strings.linkUnavailable,
                    )
                }
            }
        }
    }
    val resolvedWorkflowState =
        input ?: remember(startupFailed) { startupWorkflowDetailState(startupFailed) }
    val id = checkNotNull(route.id)
    chrome.workflowPageState.Content("workflow:$id", retain = { actions.retainWorkflowPage(id) }) {
        Box(Modifier.fillMaxSize()) {
            WorkflowDetailHost(
                model = workflows,
                state = resolvedWorkflowState,
                initialRuleId =
                    route.sourceReturnRow?.substringAfter("automation:", "")?.ifEmpty { null },
                actionsEnabled = state.workspaceReady,
                workflowId = route.id,
                tab = route.tab,
                draftReturn = route.draftReturn,
                onTab = { actions.changeWorkflowDetailTab(route, it) },
                positions = chrome.workflowPositions,
                wide = false,
                timezone = inputs.workflowTimezone,
                handoffPending = state.handoffPending,
                useError = state.workflowDraftError?.takeIf { it.workflowId == id }?.message,
                detailReadAnnouncements = chrome.detailReadAnnouncements,
                detailPaneFeedback = { readErrors, detailSnackbar ->
                    WorkspaceWorkflowFeedback(
                        models.chats,
                        inputs.listState,
                        id,
                        readErrors,
                        detailSnackbar,
                    )
                },
                onBack = { actions.closeWorkflows() },
                onDeleted = chrome::disableWorkflowLink,
                onUse = { detail ->
                    actions.workflowDraft(
                        "/${detail.name} ",
                        detail.id,
                        draftReturn = WorkflowDraftAction.Use,
                    )
                },
                onDraftFocusRestored = actions::clearWorkflowDraftFocus,
                onViewConnection =
                    if (state.canOpenConnectors) actions::openWorkflowConnection else null,
                connectionReturn = state.workflowConnectionReturn,
                onConnectionFocusRestored = { state.workflowConnectionReturn = null },
                handleRootBack = false,
            )
        }
    }
}

@Composable
internal fun WorkspaceHubDetailHost(
    kind: HubDetailKind,
    interactive: Boolean,
    state: WorkspaceState,
    frame: WorkspaceHubDetailSnapshot,
) {
    val directory = frame.directory
    val inputs = frame.inputs
    val models = inputs.models
    val chrome = state.chrome
    val actions = state.actions
    val hubActions = state.hubActions
    val conversationActions = state.conversationActions
    val startupFailed = state.sessionStage == SessionStage.Unavailable && models.chats == null
    when (kind) {
        HubDetailKind.Workflow -> {
            // Retain hub route across the phone Pop exit after selection clears.
            val selectedRoute =
                directory.workflowRoute.takeIf { directory.selectedWorkflowId != null }
                    ?: WorkflowsRoute(scope = directory.workflowRoute.scope)
            val route = retainLivePageContent(interactive, selectedRoute)
            val workflowId = route.id
            val workflows = models.workflows.takeUnless { startupFailed }
            val workflowContent: @Composable () -> Unit = {
                WorkflowDetailHost(
                    model = workflows,
                    state =
                        workflows?.state?.collectAsStateWithLifecycle()?.value
                            ?: remember(startupFailed) {
                                startupWorkflowDetailState(startupFailed)
                            },
                    actionsEnabled = frame.workspaceReady,
                    workflowId = route.id,
                    tab = route.tab,
                    draftReturn = route.draftReturn,
                    onTab = { actions.changeWorkflowDetailTab(route, it) },
                    positions = frame.workflowPositions,
                    wide = frame.wide,
                    timezone = inputs.workflowTimezone,
                    handoffPending = directory.handoffPending,
                    useError =
                        directory.workflowDraftError
                            ?.takeIf { it.workflowId == workflowId }
                            ?.message,
                    detailReadAnnouncements = chrome.detailReadAnnouncements,
                    detailPaneFeedback = { readErrors, detailSnackbar ->
                        WorkspaceWorkflowFeedback(
                            models.chats,
                            inputs.listState,
                            workflowId,
                            readErrors,
                            detailSnackbar,
                        )
                    },
                    onBack = hubActions::closeWorkflowDetail,
                    onDeleted = chrome::disableWorkflowLink,
                    onUse = { detail ->
                        actions.workflowDraft(
                            "/${detail.name} ",
                            detail.id,
                            draftReturn = WorkflowDraftAction.Use,
                        )
                    },
                    onDraftFocusRestored = actions::clearWorkflowDraftFocus,
                    onViewConnection =
                        if (models.connectors != null) actions::openWorkflowConnection else null,
                    connectionReturn = frame.workflowConnectionReturn,
                    onConnectionFocusRestored = { state.workflowConnectionReturn = null },
                    pendingDiscardAction = frame.pendingHubDiscard,
                    onClearPendingDiscard = { state.pendingHubDiscard = null },
                    handleSystemBack = frame.workflowHandlesBack,
                    handleRootBack = frame.wide,
                )
            }
            if (workflowId != null) {
                chrome.workflowPageState.Content(
                    "workflow:$workflowId",
                    retain = { actions.retainWorkflowPage(workflowId) },
                    content = workflowContent,
                )
            } else {
                workflowContent()
            }
        }
        HubDetailKind.Connector -> {
            // Retain selected connector target across the phone Pop exit.
            val selectedConnector = retainLivePageContent(interactive, frame.selectedConnector)
            val connectors = models.connectors.takeUnless { startupFailed }
            ConnectorDetailHost(
                model = connectors,
                state =
                    connectors?.uiState?.collectAsStateWithLifecycle()?.value
                        ?: remember(startupFailed, selectedConnector) {
                            startupConnectorDetailState(startupFailed, selectedConnector)
                        },
                selected = selectedConnector,
                filter = directory.connectorBrowseFilter,
                scope = directory.connectorScope,
                wide = frame.wide,
                detailAnnouncements = chrome.connectorDetailAnnouncements,
                actionsEnabled = frame.workspaceReady,
                onBack = hubActions::closeConnectorDetail,
                pendingPermissionExit = chrome.pendingPermissionExit,
                dismissPermissionExit = { chrome.pendingPermissionExit = null },
                pendingEditorExit = chrome.pendingCustomEditorExit,
                dismissEditorExit = { chrome.pendingCustomEditorExit = null },
                webOrigin = BuildConfig.WEB_ORIGIN,
                handleCleanCreateBack = false,
            )
        }
        HubDetailKind.Computer -> {
            // Retain selected computer id across the phone Pop exit.
            val selectedComputerId =
                retainLivePageContent(interactive, directory.selectedComputerId)
            val computers = models.computers.takeUnless { startupFailed }
            ComputerDetailHost(
                model = computers,
                state =
                    computers?.uiState?.collectAsStateWithLifecycle()?.value
                        ?: remember(startupFailed) {
                            if (startupFailed) {
                                RemoteDeviceDirectoryUiState(
                                    directoryFailure = RemoteDeviceReadFailure.Transient,
                                )
                            } else RemoteDeviceDirectoryUiState()
                        },
                selectedId = selectedComputerId,
                currentUserId = inputs.actionUserId,
                wide = frame.wide,
                detailAnnouncements = chrome.computersDetailAnnouncements,
                actionsEnabled = frame.workspaceReady,
                onBack = hubActions::closeComputerDetail,
                onDeleted = hubActions::handleDeletedComputer,
                onNewChat = conversationActions::startComputerChat,
            )
        }
        HubDetailKind.Artifact -> {
            // Retain opening state across the phone Pop exit after clearing selection because
            // Compose updates this lambda's captures live.
            val previewVisit = retainLivePageContent(interactive, directory.artifactVisit)
            val retainedArtifactId = retainLivePageContent(interactive, frame.detailHubArtifactId)
            val retainedFromAllSearch =
                retainLivePageContent(interactive, frame.detailArtifactFromAllSearch)
            val retainedOpeningMode = retainLivePageContent(interactive, frame.openingHubMode)
            val artifacts = models.artifacts.takeUnless { startupFailed }
            val artifactContent: @Composable () -> Unit = {
                val hubQuoteHandler =
                    artifacts?.let { artifactsModel ->
                        rememberHubArtifactQuoteHandler(
                            composer = models.composer,
                            composerInput = inputs.composerInput,
                            threadsState = inputs.threadsState,
                            parseArtifact = artifactsModel::parseArtifact,
                            onQuoteAccepted = { request ->
                                state.platform.cancelNotificationRouting()
                                conversationActions.openArtifactSourceFromHub(request)
                            },
                        )
                    }
                ArtifactDetailPane(
                    model = artifacts,
                    page = previewVisit.page,
                    selectedId = retainedArtifactId,
                    fromAllSearch = retainedFromAllSearch,
                    openingMode = retainedOpeningMode,
                    wide = frame.wide,
                    saveLauncher = frame.artifactSaveLauncher,
                    actions =
                        rememberArtifactPreviewActions(
                            threads = inputs.threadsState.value,
                            onSource = conversationActions::openArtifactSourceFromHub,
                            chatReturn = chrome.hubChatReturn,
                            quoteHandler = hubQuoteHandler,
                        ),
                    onBack = hubActions::closeArtifactDetail,
                    startupFailed = startupFailed,
                )
            }
            if (retainedArtifactId != null) {
                previewVisit.previews.Content(
                    retainedArtifactId,
                    retain = { hubActions.retainArtifactPreview(previewVisit, retainedArtifactId) },
                    content = artifactContent,
                )
            } else {
                artifactContent()
            }
        }
    }
}

private fun startupConnectorDetailState(
    startupFailed: Boolean,
    target: ConnectorTarget?,
): ConnectorUiState =
    if (startupFailed) {
        ConnectorUiState(
            target = target,
            detail = ConnectorRead(failure = ConnectorReadFailure.Sustained),
        )
    } else ConnectorUiState()

private fun startupWorkflowDetailState(startupFailed: Boolean): WorkflowState? =
    if (startupFailed) WorkflowState(detailFailure = WorkflowReadFailure.Failed(0L)) else null
