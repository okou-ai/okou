package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceEntryModels
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.ChatCameraCapture
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatUpdatesModel
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.ConversationSharingModel
import ai.okou.android.chat.ConversationVisualizationFormatter
import ai.okou.android.chat.LocalComposerVoiceOnly
import ai.okou.android.chat.LocalComposerVoicePlayback
import ai.okou.android.chat.LocalConversationFinancialAdvice
import ai.okou.android.chat.LocalConversationVisualizationSummary
import ai.okou.android.chat.LocalConversationVoicePlayback
import ai.okou.android.chat.LocalVoicePlayback
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.UnboundComposerVoicePlayback
import ai.okou.android.chat.UnboundConversationVoicePlayback
import ai.okou.android.chat.VoicePlayback
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.financialActions
import ai.okou.android.chat.rememberChatAttachmentPicker
import ai.okou.android.chat.rememberChatCameraCapture
import ai.okou.android.chat.rememberConversationFullCode
import ai.okou.android.chat.summary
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
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.TimeZone

private val AppConversationVisualizationFormatter = ConversationVisualizationFormatter {
    it.summary()
}

@Stable
internal data class OkouAppModels(
    val identity: WorkspaceIdentity,
    val chats: ChatListModel? = null,
    val cachedStartupChats: ChatListModel? = null,
    val authorizedHistory: ConversationHistoryModel? = null,
    // Cached history can render before the session allows live operations.
    val history: ConversationHistoryModel? = authorizedHistory,
    val composer: ChatComposerModel? = null,
    val actionCards: ConversationActionCards? = null,
    val cardModelsPending: Boolean = false,
    val updates: ChatUpdatesModel? = null,
    val controls: RunControlsModel? = null,
    val projectExpansion: ProjectExpansionModel? = null,
    val recovery: AssistantRecoveryModel? = null,
    val sharing: ConversationSharingModel? = null,
    val entries: WorkspaceEntryModels? = null,
    val artifacts: ArtifactCatalogModel? = entries?.artifacts,
    val chatArtifacts: ArtifactCatalogModel? = entries?.chatArtifacts,
    val workspaceSearch: WorkspaceSearchModel? = entries?.search,
    val connectors: ConnectorModel? = entries?.connectors,
    val computers: RemoteDeviceDirectoryModel? = entries?.computers,
    val workflows: WorkflowModel? = entries?.workflows,
    val defaultModel: DefaultModelSettings? = null,
    val memberPreferences: MemberPreferencesModel? = null,
    val forYou: ForYouModel? = null,
    val namePresentation: WorkspaceNamePresentation? = null,
)

@Stable
internal data class OkouAppConfig(
    val sessionStage: SessionStage = SessionStage.LoadingWorkspace,
    val workflowDirectoryReadAnnouncements: PaneReadAnnouncements? = null,
    val workflowDetailReadAnnouncements: PaneReadAnnouncements? = null,
    val workflowTimezone: String? = null,
    val feedbackInOverlay: Boolean = false,
    val debugRunLinksEnabled: Boolean = false,
    val chatFormsEnabled: Boolean = false,
    val composerVoiceOnly: Boolean = false,
    val mediaGalleryEnabled: Boolean = false,
    val showReplyAvatars: Boolean = true,
    val actionOrgId: String? = null,
    val actionUserId: String? = null,
    val workspaceName: String? = null,
    val computerLimit: Int? = null,
    val isWorkspaceAdmin: Boolean = false,
    val updateAvailable: Boolean = false,
    val incomingShare: IncomingShare? = null,
    val pendingNotification: WorkspaceNotificationTap? = null,
    val pendingAppEntry: WorkspaceAppEntry? = null,
    val cameraCapture: ChatCameraCapture? = null,
)

@Stable
internal data class OkouAppHost(
    val settingsContent: SettingsPageContent,
    val workspaceAvatar: @Composable (() -> Unit)? = null,
    val startupRecovery: @Composable (() -> Unit)? = null,
    val settingsProgress: @Composable (SettingsDestination) -> Unit = {},
    val settingsActions: @Composable (SettingsDestination) -> Unit = {},
    val settingsVisibility: @Composable (SettingsDestination?, () -> Boolean, Boolean) -> Unit =
        { _, _, _ ->
        },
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

    val timeFormatRevision =
        LocalSystemTimeFormatRevision.current ?: rememberSystemTimeFormatRevisionState()
    val workflowTimezone =
        config.workflowTimezone
            ?: remember(timeFormatRevision.intValue) { TimeZone.getDefault().id }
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
            workflowTimezone = workflowTimezone,
            debugRunLinksEnabled = config.debugRunLinksEnabled,
            chatFormsEnabled = config.chatFormsEnabled,
            mediaGalleryEnabled = config.mediaGalleryEnabled,
            showReplyAvatars = config.showReplyAvatars,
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
            updateAvailable = config.updateAvailable,
            initialTarget =
                if (
                    config.incomingShare != null ||
                        config.pendingAppEntry?.request?.action?.targetsNewChat == true
                )
                    WorkspaceTarget.NewChat(null)
                else WorkspaceTarget.List,
            sessionStage = config.sessionStage,
            hasPendingNotification =
                config.pendingNotification != null || config.pendingAppEntry != null,
            workflowDirectoryReadAnnouncements = config.workflowDirectoryReadAnnouncements,
            workflowDetailReadAnnouncements = config.workflowDetailReadAnnouncements,
            dismissHostOverlays = dismissHostOverlays,
            cancelNotificationRouting = cancelNotificationRouting,
        )
    val workspaceReady = config.sessionStage == SessionStage.Ready
    val voicePlayback =
        remember(models.composer, workspaceReady) {
            if (workspaceReady)
                models.composer?.voiceService?.let {
                    VoicePlayback(
                        it,
                        models.composer.workspaceStorageKey,
                        authorized = models.composer::isVoiceAuthorized,
                        onSessionFailure = models.composer::reportVoiceFailure,
                        sentVoiceSeconds = models.composer::sentVoiceSeconds,
                    )
                }
            else null
        }
    CompositionLocalProvider(
        LocalVoicePlayback provides voicePlayback,
        LocalComposerVoiceOnly provides config.composerVoiceOnly,
        LocalComposerVoicePlayback provides (voicePlayback ?: UnboundComposerVoicePlayback),
        LocalConversationVoicePlayback provides (voicePlayback ?: UnboundConversationVoicePlayback),
        LocalConversationVisualizationSummary provides AppConversationVisualizationFormatter,
        LocalConversationFinancialAdvice provides (financialActions != null),
        LocalSystemTimeFormatRevision provides timeFormatRevision,
    ) {
        WorkspaceDerivedStateHost(state) {
            WorkspaceContentHost(
                state = state,
                host = host,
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
    incomingShare: IncomingShare?,
    pendingNotification: WorkspaceNotificationTap?,
    pendingAppEntry: WorkspaceAppEntry?,
) {
    if (BuildConfig.DEBUG && host.onWorkspaceApplied != null) SideEffect(host.onWorkspaceApplied)
    if (!state.animateNavigation) {
        val currentEpoch = state.deepLinkEpoch
        SideEffect { state.renderedDeepLinkEpoch = currentEpoch }
    }
    var mountedSettingsScenes by remember { mutableIntStateOf(0) }
    val settingsMounted = remember { { mountedSettingsScenes > 0 } }
    host.settingsVisibility(
        state.navigation.settings.takeUnless {
            state.showingDirectConnector || state.hub.showingDirectWorkflow
        },
        settingsMounted,
        !state.navigation.settingsReturnDirectly,
    )

    val session = rememberWorkspaceConversationSession(state)
    // The first queued reply can appear before the new chat has a confirmed thread ID.
    host.conversationDebugVisibility(session.modelVisible)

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
    LocalWorkspaceFeedbackRequest.current?.Present(
        conversation = session.conversationSnackbar,
        workspace = state.models.snackbar,
    ) { snackbar ->
        // Both shared hosts can outlive their originating page.
        when (snackbar) {
            session.conversationSnackbar ->
                session.firstSendFeedbackTarget ?: session.visibleConversationId
            state.models.snackbar ->
                if (state.showChatList) WorkspaceTarget.List else backNavigation.screen.key
            else -> snackbar
        }
    }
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
            is WorkspaceScreen.Settings -> {
                DisposableEffect(Unit) {
                    mountedSettingsScenes++
                    onDispose { mountedSettingsScenes-- }
                }
                WorkspaceSettingsScreenHost(
                    destination = page.page,
                    state = state,
                    backStep = backNavigation.backStep,
                    settingsProgress = host.settingsProgress,
                    settingsActions = host.settingsActions,
                    settingsContent = host.settingsContent,
                )
            }
        }
    }

    // Keep the root workspace host's composite key independent of conditional effects above it so
    // nested saveable state (including SaveableStateProvider("workflow")) restores across
    // recreation and direct-connector detours.
    key("workspace_scaffold") {
        WorkspaceScaffoldHost(state, session, backNavigation, pageContent)
    }
}
