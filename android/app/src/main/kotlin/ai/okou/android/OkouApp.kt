package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.ChatCameraCapture
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.LocalVoicePlayback
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.VoicePlayback
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.rememberChatAttachmentPicker
import ai.okou.android.chat.rememberChatCameraCapture
import ai.okou.android.chat.rememberConversationFullCode
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.entry.WorkspaceAppEntry
import ai.okou.android.entry.targetsNewChat
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.push.WorkspaceNotificationTap
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.web.AuthenticatedWebOpener
import ai.okou.android.web.AuthenticatedWebPolicy
import ai.okou.android.web.AuthenticatedWebProfileStore
import ai.okou.android.web.AuthenticatedWebScreen
import ai.okou.android.web.AuthenticatedWebSessionScope
import ai.okou.android.web.AuthenticatedWebSessionTransfer
import ai.okou.android.web.ClerkAuthenticatedWebSessionTransfer
import ai.okou.android.web.LocalAuthenticatedWebOpener
import ai.okou.android.web.canOpenInAppAuthWeb
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.TimeZone
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Stable
internal data class OkouAppModels(
    val chats: ChatListModel? = null,
    val cachedStartupChats: ChatListModel? = null,
    val composer: ChatComposerModel? = null,
    val controls: RunControlsModel? = null,
    val projectExpansion: ProjectExpansionModel? = null,
    val recovery: AssistantRecoveryModel? = null,
    val artifacts: ArtifactCatalogModel? = null,
    val chatArtifacts: ArtifactCatalogModel? = null,
    val workspaceSearch: WorkspaceSearchModel? = null,
    val connectors: ConnectorModel? = null,
    val computers: RemoteDeviceDirectoryModel? = null,
    val workflows: WorkflowModel? = null,
    val defaultModel: DefaultModelSettings? = null,
    val memberPreferences: MemberPreferencesModel? = null,
    val forYou: ForYouModel? = null,
    val namePresentation: WorkspaceNamePresentation? = null,
)

@Stable
internal data class OkouAppConfig(
    val workspaceReady: Boolean = false,
    val workflowDirectoryReadAnnouncements: PaneReadAnnouncements? = null,
    val workflowDetailReadAnnouncements: PaneReadAnnouncements? = null,
    val workflowTimezone: String = TimeZone.getDefault().id,
    val feedbackInOverlay: Boolean = false,
    val debugRunLinksEnabled: Boolean = false,
    val htmlPreviewEnabled: Boolean = false,
    val actionOrgId: String? = null,
    val actionUserId: String? = null,
    val workspaceName: String? = null,
    val computerLimit: Int? = null,
    val isWorkspaceAdmin: Boolean = false,
    val updateToolbarAction: UpdateToolbarAction? = null,
    val incomingShare: IncomingShare? = null,
    val pendingNotification: WorkspaceNotificationTap? = null,
    val pendingAppEntry: WorkspaceAppEntry? = null,
    val cameraCapture: ChatCameraCapture? = null,
    val authenticatedWebProfileStore: AuthenticatedWebProfileStore? = null,
    val authenticatedWebSessionTransfer: AuthenticatedWebSessionTransfer =
        ClerkAuthenticatedWebSessionTransfer,
    val authenticatedWebSessionScope: AuthenticatedWebSessionScope? = null,
    val authenticatedWebPolicy: AuthenticatedWebPolicy =
        AuthenticatedWebPolicy.forApp(BuildConfig.WEB_ORIGIN, BuildConfig.CLERK_PUBLISHABLE_KEY),
    val authenticatedWebSupported: Boolean? = null,
)

@Stable
internal data class OkouAppHost(
    val settingsContent:
        @Composable
        (
            SettingsDestination,
            viewportHeight: Dp,
            open: (SettingsDestination) -> Unit,
            close: () -> Unit,
        ) -> Unit,
    val workspaceAvatar: @Composable (() -> Unit)? = null,
    val startupRecovery: @Composable (() -> Unit)? = null,
    val settingsProgress: @Composable (SettingsDestination) -> Unit = {},
    val settingsActions: @Composable (SettingsDestination) -> Unit = {},
    val settingsVisibility: @Composable (SettingsDestination?) -> Unit = {},
    val conversationDebugVisibility: @Composable (Boolean) -> Unit = {},
    val consumeIncomingShare: (String) -> IncomingShare? = { null },
    val onWorkspaceApplied: (() -> Unit)? = null,
)

@Composable
internal fun OkouApp(
    models: OkouAppModels,
    host: OkouAppHost,
    config: OkouAppConfig = OkouAppConfig(),
    dismissHostOverlays: () -> Unit = {},
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
) {
    val startupPhase =
        if (host.startupRecovery == null) ChatReadPhase.Loading else ChatReadPhase.Idle
    val listOwner = models.chats ?: models.cachedStartupChats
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
    val forYouState = models.forYou?.state?.collectAsStateWithLifecycle()
    if (models.forYou != null) {
        LifecycleResumeEffect(models.forYou) {
            models.forYou.foreground(true)
            onPauseOrDispose { models.forYou.foreground(false) }
        }
    }
    val resolvedCameraCapture =
        config.cameraCapture
            ?: rememberChatCameraCapture(
                activeWorkspaceKey = models.composer?.workspaceStorageKey,
                composer = models.composer,
                clearPending = false,
            )
    val attachmentPicker =
        models.composer
            ?.takeIf { it.acceptsAttachments }
            ?.let {
                key(it.attachmentPickerKey) {
                    rememberChatAttachmentPicker(it, resolvedCameraCapture)
                }
            }
    val composerInput = models.composer?.uiState?.collectAsStateWithLifecycle()
    val renderContext = LocalContext.current.applicationContext
    val mermaidRenderer = remember(renderContext) { ConversationMermaidRenderer(renderContext) }
    val latestPendingNotification by rememberUpdatedState(config.pendingNotification)
    val latestPendingAppEntry by rememberUpdatedState(config.pendingAppEntry)
    val cancelNotificationRouting: () -> Unit = {
        latestPendingNotification?.cancel()
        latestPendingAppEntry?.cancel()
    }

    val workspaceModels =
        WorkspaceModels(
            dependencies = models,
            listOwner = listOwner,
            listState = listState,
            threadsState = threadsState,
            projectsState = projectsState,
            composerInput = composerInput,
            forYouState = forYouState,
            snackbar = snackbar,
            feedbackInOverlay = config.feedbackInOverlay,
            workflowTimezone = config.workflowTimezone,
            debugRunLinksEnabled = config.debugRunLinksEnabled,
            htmlPreviewEnabled = config.htmlPreviewEnabled,
            actionOrgId = config.actionOrgId,
            actionUserId = config.actionUserId,
            workspaceName = config.workspaceName,
            computerLimit = config.computerLimit,
            isWorkspaceAdmin = config.isWorkspaceAdmin,
            renderContext = renderContext,
            mermaidRenderer = mermaidRenderer,
        )
    val state =
        rememberWorkspaceState(
            models = workspaceModels,
            attachmentPicker = attachmentPicker,
            updateToolbarAction = config.updateToolbarAction,
            initialTarget =
                if (
                    config.incomingShare != null ||
                        config.pendingAppEntry?.request?.action?.targetsNewChat == true
                )
                    WorkspaceTarget.NewChat(null)
                else WorkspaceTarget.List,
            workspaceReady = config.workspaceReady,
            hasPendingNotification =
                config.pendingNotification != null || config.pendingAppEntry != null,
            workflowDirectoryReadAnnouncements = config.workflowDirectoryReadAnnouncements,
            workflowDetailReadAnnouncements = config.workflowDetailReadAnnouncements,
            dismissHostOverlays = dismissHostOverlays,
            cancelNotificationRouting = cancelNotificationRouting,
            authenticatedWebPolicy = config.authenticatedWebPolicy,
        )
    val deviceSupportsAuthenticatedWeb =
        remember(renderContext) { canOpenInAppAuthWeb(renderContext) }
    val authenticatedWebEnabled =
        config.authenticatedWebProfileStore != null &&
            config.authenticatedWebSessionScope != null &&
            (config.authenticatedWebSupported ?: deviceSupportsAuthenticatedWeb)
    val authenticatedWebOpener =
        remember(
            authenticatedWebEnabled,
            config.authenticatedWebPolicy,
            state.actions,
        ) {
            if (authenticatedWebEnabled) {
                AuthenticatedWebOpener(
                    canOpen = config.authenticatedWebPolicy::isAllowedDestination,
                    open = state.actions::openAuthenticatedWeb,
                )
            } else {
                null
            }
        }
    LaunchedEffect(authenticatedWebEnabled, state.authenticatedWebVisit) {
        if (!authenticatedWebEnabled && state.authenticatedWebVisit != null) {
            state.actions.closeAuthenticatedWeb()
        }
    }
    val voicePlayback =
        remember(models.composer, config.workspaceReady) {
            if (config.workspaceReady)
                models.composer?.voiceService?.let {
                    VoicePlayback(
                        it,
                        models.composer.workspaceStorageKey,
                        authorized = models.composer::isVoiceAuthorized,
                        onSessionFailure = models.composer::reportVoiceFailure,
                    )
                }
            else null
        }
    CompositionLocalProvider(
        LocalVoicePlayback provides voicePlayback,
        LocalAuthenticatedWebOpener provides authenticatedWebOpener,
    ) {
        WorkspaceDerivedStateHost(state) {
            WorkspaceContentHost(
                state = state,
                host = host,
                config = config,
                authenticatedWebEnabled = authenticatedWebEnabled,
                incomingShare = config.incomingShare,
                pendingNotification = config.pendingNotification,
                pendingAppEntry = config.pendingAppEntry,
            )
        }
    }
}

@Composable
private fun WorkspaceContentHost(
    state: WorkspaceState,
    host: OkouAppHost,
    config: OkouAppConfig,
    authenticatedWebEnabled: Boolean,
    incomingShare: IncomingShare?,
    pendingNotification: WorkspaceNotificationTap?,
    pendingAppEntry: WorkspaceAppEntry?,
) {
    if (BuildConfig.DEBUG && host.onWorkspaceApplied != null) SideEffect(host.onWorkspaceApplied)
    if (!state.animateNavigation) {
        val currentEpoch = state.deepLinkEpoch
        SideEffect { state.renderedDeepLinkEpoch = currentEpoch }
    }
    host.settingsVisibility(
        state.navigation.settings.takeUnless {
            state.showingDirectConnector ||
                state.hub.showingDirectWorkflow ||
                state.showingAuthenticatedWeb
        },
    )

    val session = rememberWorkspaceConversationSession(state)
    state.platform.activeShare = session.activeShare
    host.conversationDebugVisibility(session.visibleConversationId != null)

    WorkspaceHubVisibilityEffects(state)
    WorkspaceNavigationEffects(
        state = state,
        session = session,
        incomingShare = incomingShare,
        consumeIncomingShare = host.consumeIncomingShare,
        pendingNotification = pendingNotification,
        pendingAppEntry = pendingAppEntry,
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
    val workspaceFrame =
        snapshotWorkspaceFrame(
            state = state,
            session = session,
            detailBarMetrics = detailBarMetrics,
            queue = queue,
            backNavigation = backNavigation,
        )
    val pageContent: @Composable (WorkspaceScreen) -> Unit = { page ->
        when (page) {
            is WorkspaceScreen.Workspace -> {
                val retainedFrame =
                    retainLivePageContent(
                        backNavigation.screen is WorkspaceScreen.Workspace,
                        workspaceFrame,
                    )
                WorkspaceTwoPaneHost(
                    state = state,
                    frame = retainedFrame,
                    workspaceAvatar = host.workspaceAvatar,
                    startupRecovery = host.startupRecovery,
                    fullCodeReader = fullCodeReader,
                )
            }
            is WorkspaceScreen.DirectConnector ->
                WorkspaceDirectConnectorHost(page, state, host.startupRecovery)
            is WorkspaceScreen.DirectWorkflow ->
                WorkspaceDirectWorkflowHost(page.route, state, host.startupRecovery)
            is WorkspaceScreen.Settings ->
                WorkspaceSettingsScreenHost(
                    destination = page.page,
                    state = state,
                    backStep = backNavigation.backStep,
                    settingsProgress = host.settingsProgress,
                    settingsActions = host.settingsActions,
                    settingsContent = host.settingsContent,
                )
            is WorkspaceScreen.AuthenticatedWeb -> {
                val destination = page.visit.url.toHttpUrlOrNull()
                val profileStore = config.authenticatedWebProfileStore
                val sessionScope = config.authenticatedWebSessionScope
                if (
                    authenticatedWebEnabled &&
                        destination != null &&
                        profileStore != null &&
                        sessionScope != null
                ) {
                    AuthenticatedWebScreen(
                        destinationUrl = destination,
                        initialTitle = page.visit.title,
                        sessionScope = sessionScope,
                        policy = config.authenticatedWebPolicy,
                        profileStore = profileStore,
                        sessionTransfer = config.authenticatedWebSessionTransfer,
                        onClose = state.actions::closeAuthenticatedWeb,
                        onCanGoBackChanged = { state.authenticatedWebCanGoBack = it },
                    )
                }
            }
        }
    }

    // Keep Scaffold's composite key independent of conditional effects above it so nested
    // saveable state (including SaveableStateProvider("workflow")) restores across recreation
    // and direct-connector detours.
    key("workspace_scaffold") {
        WorkspaceScaffoldHost(state, session, backNavigation, pageContent)
    }
}
