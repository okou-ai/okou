package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.ChatCameraCapture
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.rememberChatAttachmentPicker
import ai.okou.android.chat.rememberChatCameraCapture
import ai.okou.android.chat.rememberConversationFullCode
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.push.WorkspaceNotificationTap
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.TimeZone

@Composable
internal fun OkouApp(
    chats: ChatListModel?,
    composer: ChatComposerModel?,
    controls: RunControlsModel?,
    projectExpansion: ProjectExpansionModel?,
    settingsContent:
        @Composable
        (
            SettingsDestination,
            viewportHeight: Dp,
            open: (SettingsDestination) -> Unit,
            close: () -> Unit,
        ) -> Unit,
    recovery: AssistantRecoveryModel? = null,
    artifacts: ArtifactCatalogModel? = null,
    chatArtifacts: ArtifactCatalogModel? = null,
    workspaceAvatar: @Composable (() -> Unit)? = null,
    workspaceSearch: WorkspaceSearchModel? = null,
    updateToolbarAction: UpdateToolbarAction? = null,
    startupRecovery: @Composable (() -> Unit)? = null,
    workspaceReady: Boolean = composer != null,
    connectors: ConnectorModel? = null,
    workflows: WorkflowModel? = null,
    workflowDirectoryReadAnnouncements: PaneReadAnnouncements? = null,
    workflowDetailReadAnnouncements: PaneReadAnnouncements? = null,
    workflowTimezone: String = TimeZone.getDefault().id,
    defaultModel: DefaultModelSettings? = null,
    memberPreferences: MemberPreferencesModel? = null,
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    feedbackInOverlay: Boolean = false,
    namePresentation: WorkspaceNamePresentation? = null,
    settingsProgress: @Composable (SettingsDestination) -> Unit = {},
    settingsActions: @Composable (SettingsDestination) -> Unit = {},
    settingsVisibility: @Composable (SettingsDestination?) -> Unit = {},
    debugRunLinksEnabled: Boolean = false,
    htmlPreviewEnabled: Boolean = false,
    conversationDebugVisibility: @Composable (Boolean) -> Unit = {},
    cachedStartupChats: ChatListModel? = null,
    forYou: ForYouModel? = null,
    incomingShare: IncomingShare? = null,
    consumeIncomingShare: (String) -> IncomingShare? = { null },
    actionOrgId: String? = null,
    actionUserId: String? = null,
    workspaceName: String? = null,
    pendingNotification: WorkspaceNotificationTap? = null,
    dismissHostOverlays: () -> Unit = {},
    cameraCapture: ChatCameraCapture? = null,
    onWorkspaceApplied: (() -> Unit)? = null,
) {
    val startupPhase = if (startupRecovery == null) ChatReadPhase.Loading else ChatReadPhase.Idle
    val listOwner = chats ?: cachedStartupChats
    val listState =
        listOwner?.uiState?.collectAsStateWithLifecycle()
            ?: rememberUpdatedState(
                remember(startupPhase) { ChatListUiState(listPhase = startupPhase) },
            )
    val threadsState =
        remember(listState) {
            derivedStateOf(structuralEqualityPolicy()) { listState.value.threads }
        }
    val projectsState =
        remember(listState) {
            derivedStateOf(structuralEqualityPolicy()) { listState.value.projects }
        }
    val forYouState = forYou?.state?.collectAsStateWithLifecycle()
    if (forYou != null) {
        LifecycleResumeEffect(forYou) {
            forYou.foreground(true)
            onPauseOrDispose { forYou.foreground(false) }
        }
    }
    val resolvedCameraCapture =
        cameraCapture
            ?: rememberChatCameraCapture(
                activeWorkspaceKey = composer?.workspaceStorageKey,
                composer = composer,
                clearPending = false,
            )
    val attachmentPicker =
        composer
            ?.takeIf { it.acceptsAttachments }
            ?.let {
                key(it.attachmentPickerKey) {
                    rememberChatAttachmentPicker(it, resolvedCameraCapture)
                }
            }
    val composerInput = composer?.uiState?.collectAsStateWithLifecycle()
    val renderContext = LocalContext.current.applicationContext
    val mermaidRenderer = remember(renderContext) { ConversationMermaidRenderer(renderContext) }
    val latestPendingNotification by rememberUpdatedState(pendingNotification)
    val cancelNotificationRouting: () -> Unit = { latestPendingNotification?.cancel() }

    val models =
        WorkspaceModels(
            chats = chats,
            cachedStartupChats = cachedStartupChats,
            listOwner = listOwner,
            listState = listState,
            threadsState = threadsState,
            projectsState = projectsState,
            composer = composer,
            composerInput = composerInput,
            controls = controls,
            projectExpansion = projectExpansion,
            recovery = recovery,
            artifacts = artifacts,
            chatArtifacts = chatArtifacts,
            workspaceSearch = workspaceSearch,
            connectors = connectors,
            workflows = workflows,
            defaultModel = defaultModel,
            memberPreferences = memberPreferences,
            forYou = forYou,
            forYouState = forYouState,
            namePresentation = namePresentation,
            snackbar = snackbar,
            feedbackInOverlay = feedbackInOverlay,
            workflowTimezone = workflowTimezone,
            debugRunLinksEnabled = debugRunLinksEnabled,
            htmlPreviewEnabled = htmlPreviewEnabled,
            actionOrgId = actionOrgId,
            actionUserId = actionUserId,
            workspaceName = workspaceName,
            renderContext = renderContext,
            mermaidRenderer = mermaidRenderer,
        )
    val state =
        rememberWorkspaceState(
            models = models,
            attachmentPicker = attachmentPicker,
            updateToolbarAction = updateToolbarAction,
            initialTarget =
                if (incomingShare != null) WorkspaceTarget.NewChat(null) else WorkspaceTarget.List,
            workspaceReady = workspaceReady,
            hasPendingNotification = pendingNotification != null,
            workflowDirectoryReadAnnouncements = workflowDirectoryReadAnnouncements,
            workflowDetailReadAnnouncements = workflowDetailReadAnnouncements,
            dismissHostOverlays = dismissHostOverlays,
            cancelNotificationRouting = cancelNotificationRouting,
        )
    WorkspaceDerivedStateHost(state) {
        WorkspaceContentHost(
            state = state,
            settingsContent = settingsContent,
            workspaceAvatar = workspaceAvatar,
            startupRecovery = startupRecovery,
            settingsProgress = settingsProgress,
            settingsActions = settingsActions,
            settingsVisibility = settingsVisibility,
            conversationDebugVisibility = conversationDebugVisibility,
            incomingShare = incomingShare,
            consumeIncomingShare = consumeIncomingShare,
            pendingNotification = pendingNotification,
            onWorkspaceApplied = onWorkspaceApplied,
        )
    }
}

@Composable
private fun WorkspaceContentHost(
    state: WorkspaceState,
    settingsContent:
        @Composable
        (
            SettingsDestination,
            viewportHeight: Dp,
            open: (SettingsDestination) -> Unit,
            close: () -> Unit,
        ) -> Unit,
    workspaceAvatar: @Composable (() -> Unit)?,
    startupRecovery: @Composable (() -> Unit)?,
    settingsProgress: @Composable (SettingsDestination) -> Unit,
    settingsActions: @Composable (SettingsDestination) -> Unit,
    settingsVisibility: @Composable (SettingsDestination?) -> Unit,
    conversationDebugVisibility: @Composable (Boolean) -> Unit,
    incomingShare: IncomingShare?,
    consumeIncomingShare: (String) -> IncomingShare?,
    pendingNotification: WorkspaceNotificationTap?,
    onWorkspaceApplied: (() -> Unit)?,
) {
    if (BuildConfig.DEBUG && onWorkspaceApplied != null) SideEffect(onWorkspaceApplied)
    if (!state.animateNavigation) {
        val currentEpoch = state.deepLinkEpoch
        SideEffect { state.renderedDeepLinkEpoch = currentEpoch }
    }
    settingsVisibility(
        state.navigation.settings.takeUnless {
            state.showingDirectConnector || state.hub.showingDirectWorkflow
        },
    )

    val session = rememberWorkspaceConversationSession(state)
    state.platform.activeShare = session.activeShare
    conversationDebugVisibility(session.visibleConversationId != null)

    WorkspaceHubVisibilityEffects(state)
    WorkspaceNavigationEffects(
        state = state,
        session = session,
        incomingShare = incomingShare,
        consumeIncomingShare = consumeIncomingShare,
        pendingNotification = pendingNotification,
    )
    WorkspaceOverlayHost(state, session)

    val detailBarMetrics = rememberWorkspaceDetailBarMetrics(state, session)
    val queue = rememberWorkspaceQueueState(state, session)
    val backNavigation = rememberWorkspaceBackNavigation(state, session)
    WorkspaceBackHandlers(state, session, backNavigation)

    val fullCodeReader =
        rememberConversationFullCode(
            state.codeReading.visit,
            state.actions::closeCodeReader,
            state.codeReading::toggleExpanded,
        )

    val toolbarActions: @Composable () -> Unit = { WorkspaceToolbarActionsHost(state) }
    val detailActions: @Composable () -> Unit = {
        WorkspaceDetailActionsHost(state, session, queue)
    }
    val workspaceDetailBar: @Composable (Any) -> Unit = { transitionKey ->
        WorkspaceDetailBarHost(transitionKey, state, session, detailBarMetrics, detailActions)
    }
    val listPane: @Composable (Modifier) -> Unit = { listModifier ->
        WorkspaceListPaneHost(
            state = state,
            session = session,
            detailBarMetrics = detailBarMetrics,
            backNavigation = backNavigation,
            toolbarActions = toolbarActions,
            workspaceAvatar = workspaceAvatar,
            startupRecovery = startupRecovery,
            modifier = listModifier,
        )
    }
    val hubDetail: @Composable (HubDetailKind, Boolean) -> Unit = { kind, interactive ->
        WorkspaceHubDetailHost(kind, interactive, state, backNavigation, startupRecovery)
    }
    val subpageDetail: @Composable (WorkspaceDetailPage, Boolean) -> Unit = { page, interactive ->
        WorkspaceConversationSubpageHost(
            page = page,
            interactive = interactive,
            state = state,
            session = session,
            backNavigation = backNavigation,
            fullCodeReader = fullCodeReader,
        )
    }
    val mainDetail: @Composable ColumnScope.(WorkspaceDetailPage.Main) -> Unit = { page ->
        WorkspaceMainDetailHost(page, state, session, detailBarMetrics, queue, workspaceDetailBar)
    }
    val workspace: @Composable () -> Unit = {
        WorkspaceTwoPaneHost(
            state = state,
            session = session,
            backNavigation = backNavigation,
            startupRecovery = startupRecovery,
            fullCodeReader = fullCodeReader,
            listPane = listPane,
            hubDetail = hubDetail,
            subpageDetail = subpageDetail,
            mainDetail = mainDetail,
        )
    }
    val pageContent: @Composable (WorkspaceScreen) -> Unit = { page ->
        when (page) {
            is WorkspaceScreen.Workspace -> {
                val content =
                    retainLivePageContent(
                        backNavigation.screen is WorkspaceScreen.Workspace,
                        workspace,
                    )
                content()
            }
            is WorkspaceScreen.DirectConnector ->
                WorkspaceDirectConnectorHost(page, state, startupRecovery)
            is WorkspaceScreen.DirectWorkflow ->
                WorkspaceDirectWorkflowHost(page.route, state, startupRecovery)
            is WorkspaceScreen.Settings ->
                WorkspaceSettingsScreenHost(
                    destination = page.page,
                    state = state,
                    settingsProgress = settingsProgress,
                    settingsActions = settingsActions,
                    settingsContent = settingsContent,
                )
        }
    }

    // Keep Scaffold's composite key independent of conditional effects above it so nested
    // saveable state (including SaveableStateProvider("workflow")) restores across recreation
    // and direct-connector detours.
    key("workspace_scaffold") {
        WorkspaceScaffoldHost(state, session, backNavigation, pageContent)
    }
}
