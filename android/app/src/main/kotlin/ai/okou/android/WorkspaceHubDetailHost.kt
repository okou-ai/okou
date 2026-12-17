package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactDetailPane
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLink
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorDetailHost
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.DirectConnectorDetailScreen
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.HubArtifactNavigation
import ai.okou.android.state.HubArtifactVisit
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowDraftReturn
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspacePageState
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.workflows.WorkflowDetailHost
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.time.Instant

@Composable
internal fun WorkspaceDirectConnectorHost(
    page: WorkspaceScreen.DirectConnector,
    connectors: ConnectorModel?,
    workspaceReady: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
    chats: ChatListModel?,
    directPermissionTime: Instant?,
    onClose: () -> Unit,
) {
    DirectConnectorDetailScreen(
        model = connectors,
        slug = page.slug,
        actionsEnabled = workspaceReady,
        startupRecovery = startupRecovery.takeIf { chats == null },
        initialAccountId = page.accountId,
        ownsVisibility = false,
        initialPermissions = page.openPermissions,
        permissionTime = directPermissionTime,
        handleSystemBack = false,
        close = onClose,
    )
}

@Composable
internal fun WorkspaceDirectWorkflowHost(
    route: WorkflowsRoute,
    workflows: WorkflowModel?,
    chats: ChatListModel?,
    listState: State<ChatListUiState>,
    workspaceReady: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
    workflowPageState: WorkspacePageState,
    workflowPositions: List<LazyListState>,
    workflowTimezone: String,
    handoffPending: Boolean,
    workflowDraftError: WorkflowDraftError?,
    detailReadAnnouncements: PaneReadAnnouncements,
    canOpenConnectors: Boolean,
    workflowOrigin: WorkspaceNavigation,
    linkUnavailable: String,
    workflowConnectionReturn: WorkflowConnectorVisit?,
    onConnectionFocusRestored: () -> Unit,
    onMarkUnavailableTriggerLink: (ConversationLink) -> Unit,
    actions: WorkspaceNavigationActions,
) {
    val input = workflows?.state?.collectAsStateWithLifecycle()?.value
    val linkedWorkflowId = route.id.takeIf { route.triggerSource != null }
    if (linkedWorkflowId != null) {
        val state = input ?: WorkflowState()
        val failure = state.detailFailure.takeIf { state.detail == null }
        LaunchedWhenInteractive(linkedWorkflowId, failure) {
            if (failure != null) {
                if (failure == WorkflowReadFailure.Unavailable) {
                    onMarkUnavailableTriggerLink(ConversationLink.Workflow(linkedWorkflowId))
                }
                val threadId =
                    workflowOrigin.artifacts?.sourceId
                        ?: (workflowOrigin.target as? WorkspaceTarget.Chat)?.id
                actions.closeWorkflows()
                if (threadId != null) {
                    actions.showConversationNavigationError(threadId, linkUnavailable)
                }
            }
        }
    }
    val id = checkNotNull(route.id)
    workflowPageState.Content("workflow:$id", retain = { actions.retainWorkflowPage(id) }) {
        Box(Modifier.fillMaxSize().imePadding()) {
            WorkflowDetailHost(
                model = workflows,
                state = input,
                actionsEnabled = workspaceReady,
                startupRecovery = startupRecovery.takeIf { chats == null },
                route = route,
                changeRoute = actions::changeWorkflowDetailRoute,
                positions = workflowPositions,
                wide = false,
                timezone = workflowTimezone,
                handoffPending = handoffPending,
                useError = workflowDraftError?.takeIf { it.workflowId == id }?.message,
                detailReadAnnouncements = detailReadAnnouncements,
                detailPaneFeedback = { readErrors, detailSnackbar ->
                    WorkspaceWorkflowFeedback(
                        chats,
                        listState,
                        id,
                        readErrors,
                        detailSnackbar,
                    )
                },
                onBack = { actions.closeWorkflows() },
                onUse = { detail, focused ->
                    actions.workflowDraft(
                        "/${detail.name} ",
                        detail.id,
                        draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Use, focused),
                    )
                },
                onDraftFocusRestored = actions::clearWorkflowDraftFocus,
                onViewConnection = if (canOpenConnectors) actions::openWorkflowConnection else null,
                connectionReturn = workflowConnectionReturn,
                onConnectionFocusRestored = onConnectionFocusRestored,
                handleRootBack = false,
            )
        }
    }
}

@Composable
internal fun WorkspaceHubDetailHost(
    kind: HubDetailKind,
    interactive: Boolean,
    displayedWorkflowRoute: WorkflowsRoute,
    workflows: WorkflowModel?,
    chats: ChatListModel?,
    listState: State<ChatListUiState>,
    workspaceReady: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
    workflowPageState: WorkspacePageState,
    workflowPositions: List<LazyListState>,
    listWidth: Int?,
    workflowTimezone: String,
    handoffPending: Boolean,
    workflowDraftError: WorkflowDraftError?,
    detailReadAnnouncements: PaneReadAnnouncements,
    canOpenConnectors: Boolean,
    workflowConnectionReturn: WorkflowConnectorVisit?,
    onConnectionFocusRestored: () -> Unit,
    pendingHubDiscard: (() -> Unit)?,
    onClearPendingDiscard: () -> Unit,
    hubWorkflowHandlesBack: Boolean,
    managingChatConnectors: Boolean,
    hubSelectedConnectorSlug: String?,
    connectors: ConnectorModel?,
    connectorBrowseFilter: ConnectorBrowseFilter?,
    connectorDirectory: ConnectorDirectoryState,
    connectorDetailAnnouncements: PaneReadAnnouncements,
    pendingPermissionExit: (() -> Unit)?,
    onDismissPermissionExit: () -> Unit,
    artifactVisit: HubArtifactVisit,
    detailHubArtifactId: String?,
    detailArtifactFromAllSearch: Boolean,
    openingHubMode: ArtifactPreviewMode,
    artifacts: ArtifactCatalogModel?,
    artifactSaveLauncher: ActivityResultLauncher<Intent>?,
    threadsState: State<List<ConfirmedChat>>,
    hubChatReturn: ArtifactChatReturnState,
    hubArtifacts: HubArtifactNavigation,
    searchResultArtifactId: String?,
    actions: WorkspaceNavigationActions,
) {
    when (kind) {
        HubDetailKind.Workflow -> {
            // Retain hub route across the phone Pop exit after selection clears.
            val route = retainLivePageContent(interactive, displayedWorkflowRoute)
            val workflowId = route.id
            val workflowContent: @Composable () -> Unit = {
                WorkflowDetailHost(
                    model = workflows,
                    state = workflows?.state?.collectAsStateWithLifecycle()?.value,
                    actionsEnabled = workspaceReady,
                    startupRecovery = startupRecovery.takeIf { chats == null },
                    route = route,
                    changeRoute = actions::changeWorkflowDetailRoute,
                    positions = workflowPositions,
                    wide = listWidth != null,
                    timezone = workflowTimezone,
                    handoffPending = handoffPending,
                    useError = workflowDraftError?.takeIf { it.workflowId == workflowId }?.message,
                    detailReadAnnouncements = detailReadAnnouncements,
                    detailPaneFeedback = { readErrors, detailSnackbar ->
                        WorkspaceWorkflowFeedback(
                            chats,
                            listState,
                            workflowId,
                            readErrors,
                            detailSnackbar,
                        )
                    },
                    onBack = actions::closeHubWorkflowDetail,
                    onUse = { detail, focused ->
                        actions.workflowDraft(
                            "/${detail.name} ",
                            detail.id,
                            draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Use, focused),
                        )
                    },
                    onDraftFocusRestored = actions::clearWorkflowDraftFocus,
                    onViewConnection =
                        if (canOpenConnectors) actions::openWorkflowConnection else null,
                    connectionReturn = workflowConnectionReturn,
                    onConnectionFocusRestored = onConnectionFocusRestored,
                    pendingDiscardAction = pendingHubDiscard,
                    onClearPendingDiscard = onClearPendingDiscard,
                    handleSystemBack = hubWorkflowHandlesBack,
                    handleRootBack = listWidth != null || managingChatConnectors,
                )
            }
            if (workflowId != null) {
                workflowPageState.Content(
                    "workflow:$workflowId",
                    retain = { actions.retainWorkflowPage(workflowId) },
                    content = workflowContent,
                )
            } else {
                workflowContent()
            }
        }
        HubDetailKind.Connector -> {
            // Retain selected connector slug across the phone Pop exit.
            val selectedConnector = retainLivePageContent(interactive, hubSelectedConnectorSlug)
            ConnectorDetailHost(
                model = connectors,
                state =
                    connectors?.uiState?.collectAsStateWithLifecycle()?.value
                        ?: remember { ConnectorUiState() },
                selected = selectedConnector,
                filter = connectorBrowseFilter,
                connectedOnly = connectorDirectory.connected,
                wide = listWidth != null,
                detailAnnouncements = connectorDetailAnnouncements,
                actionsEnabled = workspaceReady,
                startupRecovery = startupRecovery.takeIf { chats == null },
                onBack = actions::closeHubConnectorDetail,
                pendingPermissionExit = pendingPermissionExit,
                dismissPermissionExit = onDismissPermissionExit,
            )
        }
        HubDetailKind.Artifact -> {
            // Retain opening state across the phone Pop exit after clearing selection because
            // Compose updates this lambda's captures live.
            val previewVisit = retainLivePageContent(interactive, artifactVisit)
            val retainedArtifactId = retainLivePageContent(interactive, detailHubArtifactId)
            val retainedFromAllSearch =
                retainLivePageContent(interactive, detailArtifactFromAllSearch)
            val retainedOpeningMode = retainLivePageContent(interactive, openingHubMode)
            val artifactContent: @Composable () -> Unit = {
                ArtifactDetailPane(
                    model = artifacts,
                    page = previewVisit.page,
                    selectedId = retainedArtifactId,
                    fromAllSearch = retainedFromAllSearch,
                    openingMode = retainedOpeningMode,
                    wide = listWidth != null,
                    saveLauncher = artifactSaveLauncher,
                    threads = threadsState.value,
                    onBack = actions::closeHubArtifactDetail,
                    onSource = actions::openArtifactSourceFromHub,
                    startupRecovery = startupRecovery.takeIf { chats == null },
                    chatReturn = hubChatReturn,
                )
            }
            if (retainedArtifactId != null) {
                previewVisit.previews.Content(
                    retainedArtifactId,
                    retain = {
                        hubArtifacts.retainsPreview(
                            previewVisit,
                            retainedArtifactId,
                            searchResultArtifactId,
                        )
                    },
                    content = artifactContent,
                )
            } else {
                artifactContent()
            }
        }
    }
}
