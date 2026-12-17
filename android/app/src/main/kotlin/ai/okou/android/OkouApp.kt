package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.artifacts.rememberArtifactSaveLauncher
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatCameraCapture
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.ConversationCodeReading
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.MermaidChatImageSource
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceSearchInputFocus
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.rememberChatAttachmentPicker
import ai.okou.android.chat.rememberChatCameraCapture
import ai.okou.android.chat.rememberConversationFullCode
import ai.okou.android.chat.rememberConversationQueueCount
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.rememberConnectorPermissionTime
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.push.WorkspaceNotificationTap
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.rememberOpenSourceLicensesVisit
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.RetainedExternalImagePreview
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.rememberChatConnectorVisit
import ai.okou.android.state.rememberChatSearchHost
import ai.okou.android.state.rememberConnectorDirectory
import ai.okou.android.state.rememberConversationCodeVisit
import ai.okou.android.state.rememberConversationFindHost
import ai.okou.android.state.rememberConversationLinkPosition
import ai.okou.android.state.rememberConversationLinkReturns
import ai.okou.android.state.rememberConversationQueueFlag
import ai.okou.android.state.rememberConversationShareFocus
import ai.okou.android.state.rememberConversationUiState
import ai.okou.android.state.rememberDirectoryOpeningRow
import ai.okou.android.state.rememberDirectoryReturnFocus
import ai.okou.android.state.rememberDismissedComposerOptions
import ai.okou.android.state.rememberForYouCardPositions
import ai.okou.android.state.rememberForYouEditorState
import ai.okou.android.state.rememberForYouEntryReturn
import ai.okou.android.state.rememberHubArtifactNavigation
import ai.okou.android.state.rememberRecoveryNewChatOrigin
import ai.okou.android.state.rememberWorkflowChatReturns
import ai.okou.android.state.rememberWorkflowConnectorVisit
import ai.okou.android.state.rememberWorkflowsRoute
import ai.okou.android.state.rememberWorkspaceNavigation
import ai.okou.android.state.rememberWorkspacePageState
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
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
    if (BuildConfig.DEBUG && onWorkspaceApplied != null) SideEffect(onWorkspaceApplied)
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
    val navigationState =
        rememberWorkspaceNavigation(
            initialTarget =
                if (incomingShare != null) WorkspaceTarget.NewChat(null) else WorkspaceTarget.List,
        )
    var navigation by navigationState
    val forYouState = forYou?.state?.collectAsStateWithLifecycle()
    val selectedForYouCard by
        remember(forYouState) { derivedStateOf { forYouState?.value?.selectedId } }
    val forYouChat by remember(forYouState) { derivedStateOf { forYouState?.value?.openChat } }
    val forYouPositions = rememberForYouCardPositions()
    val forYouEditorState = rememberForYouEditorState()
    val restoreForYouEntryState = rememberForYouEntryReturn()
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
    val linkReturnsState = rememberConversationLinkReturns()
    val linkReturns by linkReturnsState
    val linkDepthState = remember { mutableIntStateOf(linkReturns.size) }
    val linkGenerationState = remember { mutableIntStateOf(0) }
    val deepLinkEpochState = remember { mutableIntStateOf(0) }
    val deepLinkEpoch by deepLinkEpochState
    var renderedDeepLinkEpoch by remember { mutableIntStateOf(0) }
    val animateNavigation = deepLinkEpoch == renderedDeepLinkEpoch
    if (!animateNavigation) SideEffect { renderedDeepLinkEpoch = deepLinkEpoch }
    val recoveryNewChatOriginState = rememberRecoveryNewChatOrigin()
    val recoveryNewChatOrigin by recoveryNewChatOriginState
    val linkPositionState = rememberConversationLinkPosition()
    var linkPosition by linkPositionState
    val linkFocusKeyState = remember(chats) { mutableStateOf<String?>(null) }
    var linkFocusKey by linkFocusKeyState
    val chatConnectorVisitState = rememberChatConnectorVisit()
    val chatConnectorVisit by chatConnectorVisitState
    val connectorPermissionsReturnKeyState = remember { mutableStateOf<String?>(null) }
    var connectorPermissionsReturnKey by connectorPermissionsReturnKeyState
    val dismissedComposerOptionsState = rememberDismissedComposerOptions()
    var dismissedComposerOptions by dismissedComposerOptionsState
    val workflowConnectorVisitState = rememberWorkflowConnectorVisit()
    val workflowConnectorVisit by workflowConnectorVisitState
    val workflowConnectionReturnState = remember { mutableStateOf<WorkflowConnectorVisit?>(null) }
    var workflowConnectionReturn by workflowConnectionReturnState
    val connectorDirectory = rememberConnectorDirectory()
    val connectorPosition = rememberLazyListState()
    val connectorDirectoryAnnouncements = remember(connectors) { PaneReadAnnouncements() }
    val connectorDetailAnnouncements = remember(connectors) { PaneReadAnnouncements() }
    val workflowPageState = rememberWorkspacePageState()
    val canOpenConnectors = connectors != null
    val composerConnectorOptions = connectors?.chatOptions.takeIf { workspaceReady }
    val managingChatConnectors = chatConnectorVisit != null && chatConnectorVisit?.slug == null
    val directConnectorSlug = workflowConnectorVisit?.slug ?: chatConnectorVisit?.slug
    val showingDirectConnector = directConnectorSlug != null
    val workflowOriginState = rememberWorkspaceNavigation()
    val workflowOrigin by workflowOriginState
    val workflowRouteState = rememberWorkflowsRoute()
    val workflowRoute by workflowRouteState
    val workflowChatReturnsState = rememberWorkflowChatReturns()
    val workflowReturnDepthState = remember {
        mutableIntStateOf(workflowChatReturnsState.value.size)
    }
    val returnInputMode = LocalInputModeManager.current
    val workflowDirectoryPosition = rememberLazyListState()
    val workflowPositions =
        key(workflowRoute.id) {
            WorkflowTab.entries.map { tab -> key(tab) { rememberLazyListState() } }
        }
    val directoryReadAnnouncements =
        workflowDirectoryReadAnnouncements ?: remember(workflows) { PaneReadAnnouncements() }
    val detailReadAnnouncements =
        workflowDetailReadAnnouncements ?: remember(workflows) { PaneReadAnnouncements() }
    val chatFromWorkflows = workflows != null && workflowRoute.mode == WorkflowsMode.Chat
    val hubArtifacts = rememberHubArtifactNavigation { id ->
        artifacts?.observePreview(id)?.value?.info?.item?.kind
    }
    val artifactVisit = hubArtifacts.active
    val artifactPage = artifactVisit.page
    val artifactPosition = artifactVisit.position
    val artifactReturnFocus = artifactVisit.returnFocus
    val artifactSaveLauncher = artifacts?.let { rememberArtifactSaveLauncher(it, artifactPage) }
    val artifactRefreshAnnouncements = remember(artifacts) { PaneReadAnnouncements() }
    val resourcesPageState = rememberWorkspacePageState()
    val inlineArtifactPageState = rememberWorkspacePageState()
    val resourcesFocus = remember { FocusRequester() }
    val restoreConversationActionsFocusState = remember { mutableStateOf(false) }
    var restoreConversationActionsFocus by restoreConversationActionsFocusState
    val hubChatReturn = remember(chats, artifacts) { ArtifactChatReturnState() }
    val chatDocumentReturn = remember(chats, chatArtifacts) { ArtifactChatReturnState() }
    val composerInput = composer?.uiState?.collectAsStateWithLifecycle()
    val settings = navigation.settings
    val licensesVisit =
        if (
            settings == SettingsDestination.OpenSourceLicenses ||
                settings == SettingsDestination.OpenSourceLicenseDetail
        ) {
            rememberOpenSourceLicensesVisit()
        } else null
    val target =
        resolveWorkspaceTarget(
            requested = navigationTarget(navigation),
            hasListOwner = listOwner != null,
            hasComposer = composer != null,
            hasForYou = forYou != null,
        )
    val findHost = rememberConversationFindHost()
    val activeChatId = (target as? WorkspaceTarget.Chat)?.id
    val findVisit = findHost.visit?.takeIf { listOwner != null && it.threadId == activeChatId }
    // Window configuration changes on resize. IME insets only change the space inside the panes.
    val window = currentWindowSizeDp()
    val listWidth = workspaceListPaneWidth(window.width, window.height)
    val selection = rememberWorkspaceChatNavigation(listState, activeChatId).value
    val thread = selection.thread
    val manageConnectorsSearch =
        rememberChatSearchHost(initialType = WorkspaceSearchType.Connectors)
    val searchInputFocus = remember { WorkspaceSearchInputFocus() }
    val focusSearchState = remember { mutableStateOf(false) }
    var focusSearch by focusSearchState
    val searchHost = if (managingChatConnectors) manageConnectorsSearch else artifactVisit.search
    val activeHubSearch = searchHost.visit
    val hub =
        computeWorkspaceHubVisibility(
            navigation = navigation,
            workflowRoute = workflowRoute,
            artifactSelectedId = artifactPage.selectedId,
            connectorDirectory = connectorDirectory,
            activeHubSearchType = activeHubSearch.type,
            activeHubSearchKeyword = activeHubSearch.keyword,
            managingChatConnectors = managingChatConnectors,
            showingDirectConnector = showingDirectConnector,
            directConnectorSlug = directConnectorSlug,
            wide = listWidth != null,
            hasWorkflows = workflows != null,
            hasArtifacts = artifacts != null,
            hasConnectors = connectors != null,
            hasListOwner = listOwner != null,
        )
    val workflowReturnFocus =
        rememberDirectoryReturnFocus(activeHubSearch.keyword, workflowRoute.scope)
    val workflowOpeningRowState =
        rememberDirectoryOpeningRow(activeHubSearch.keyword, workflowRoute.scope)
    val connectorReturnFocus =
        rememberDirectoryReturnFocus(
            connectorDirectory.connected,
            hub.connectorBrowseFilter?.keyword,
            hub.connectorBrowseFilter?.category,
            activeHubSearch.keyword,
        )
    val connectorOpeningRowState =
        rememberDirectoryOpeningRow(
            connectorDirectory.connected,
            hub.connectorBrowseFilter?.keyword,
            hub.connectorBrowseFilter?.category,
            activeHubSearch.keyword,
        )
    val previousArtifactQueryState =
        remember(artifactVisit) {
            mutableStateOf(ArtifactQuery(artifactPage.filter, activeHubSearch.keyword))
        }
    val connectorNavigation =
        if (hub.connectorsOpen) connectors?.uiState?.collectAsStateWithLifecycle() else null
    val connectorPermissionsOpen by
        remember(connectorNavigation, hub.selectedConnector) {
            derivedStateOf(structuralEqualityPolicy()) {
                connectorNavigation?.value?.let {
                    it.slug == hub.selectedConnector && it.permissionsOpen
                } == true
            }
        }
    val initialConnectorPermissions =
        workflowConnectorVisit == null && chatConnectorVisit?.openPermissions == true
    val directPermissionTime =
        if (initialConnectorPermissions) {
            val permissionState by
                remember(connectorNavigation, directConnectorSlug) {
                    derivedStateOf(structuralEqualityPolicy()) {
                        connectorNavigation
                            ?.value
                            ?.takeIf { it.slug == directConnectorSlug }
                            ?.let { it.slug to it.permissionGrants.data }
                    }
                }
            permissionState?.let { rememberConnectorPermissionTime(it.second) }
        } else null
    val enteredConnectorDirectoryState = remember(connectors) { mutableStateOf(false) }
    val enteredConnectorConnectedState =
        remember(connectors) { mutableStateOf(connectorDirectory.connected) }
    // These destinations still belong to the workspace while Settings or a direct tool covers it.
    val resourcesId =
        thread?.id?.takeIf {
            chatArtifacts != null &&
                !hub.hubShowingDirectoryDetail &&
                !managingChatConnectors &&
                navigation.chatResourcesId == it
        }
    val showingFind =
        !hub.hubShowingDirectoryDetail &&
            !managingChatConnectors &&
            resourcesId == null &&
            findVisit?.let { it.target == null } == true
    val findVisible = hub.workspaceActive && showingFind
    val inlineArtifactLink =
        when (val link = navigation.chatArtifactLink) {
            RetainedExternalImagePreview -> chatArtifacts?.previewStore?.retainedExternalImageId()
            MermaidChatImageSource ->
                chatArtifacts?.previewVisit?.initialLink?.takeIf { it == link }
            else -> link
        }.takeIf {
            val composerPreview =
                it != null &&
                    parsePreviewTarget(it) is PreviewTarget.ChatAttachment &&
                    (target is WorkspaceTarget.NewChat ||
                        target == WorkspaceTarget.ForYou ||
                        listWidth != null && target == WorkspaceTarget.List)
            (thread != null || composerPreview) &&
                chatArtifacts != null &&
                !hub.hubShowingDirectoryDetail &&
                !managingChatConnectors &&
                resourcesId == null &&
                (listWidth != null || !hub.workspaceSearchOpen)
        }
    val lostInMemoryArtifactPreview =
        chatArtifacts != null &&
            when (navigation.chatArtifactLink) {
                RetainedExternalImagePreview ->
                    chatArtifacts.previewStore.retainedExternalImageId() == null
                MermaidChatImageSource ->
                    chatArtifacts.previewVisit?.initialLink != MermaidChatImageSource
                else -> false
            }
    val draftPreviewVisit =
        activeWorkspaceDraftPreview(
            composer = composer,
            target = target,
            hasChat = thread != null || selection.awaitingCreatedChat,
            wide = listWidth != null,
            forYou = forYou,
            blocked =
                hub.hubShowingDirectoryDetail ||
                    managingChatConnectors ||
                    resourcesId != null ||
                    inlineArtifactLink != null ||
                    showingFind ||
                    (listWidth == null && hub.workspaceSearchOpen),
        )
    var conversationFeedbackInOptions by remember(chats, target) { mutableStateOf(false) }
    var connectorSheetVisible by remember(chats, target) { mutableStateOf(false) }
    val savedCodeVisit = rememberConversationCodeVisit()
    val renderContext = LocalContext.current.applicationContext
    val mermaidRenderer = remember(renderContext) { ConversationMermaidRenderer(renderContext) }
    val codeReading =
        remember(listOwner, savedCodeVisit, mermaidRenderer) {
            ConversationCodeReading(savedCodeVisit, mermaidRenderer)
        }
    // A Back gesture from Settings or a direct tool can reveal the workspace's reader.
    val codeVisit =
        codeReading.visit?.takeIf {
            it.threadId == activeChatId &&
                thread != null &&
                !hub.hubShowingDirectoryDetail &&
                !managingChatConnectors &&
                resourcesId == null &&
                !showingFind &&
                inlineArtifactLink == null &&
                draftPreviewVisit == null
        }
    val codeVisible = hub.workspaceActive && codeVisit != null
    val expandedCode = listWidth != null && codeVisit?.expanded == true
    val paneCodeVisit = codeVisit.takeUnless { expandedCode }
    val showList =
        resolveShowList(
            codeVisit,
            hub.phoneHubDetailVisible,
            listWidth != null,
            hub.workspaceSearchOpen,
            target,
        )
    val showChatList = hub.workspaceActive && showList && !hub.workspaceSearchOpen
    val linkedFrom = linkReturns.lastOrNull()
    val showWorkspaceBack =
        resolveShowWorkspaceBack(
            hasLinkedFrom = linkedFrom != null,
            hasRecoveryNewChatOrigin = recoveryNewChatOrigin != null,
            artifactSource = hub.artifactSource,
            chatFromWorkflows = chatFromWorkflows,
            target = target,
            forYouReturnThread = navigation.forYouReturnThread,
            wide = listWidth != null,
            workspaceSearchOpen = hub.workspaceSearchOpen,
        )
    val forYouVisible =
        target == WorkspaceTarget.ForYou &&
            settings == null &&
            inlineArtifactLink == null &&
            draftPreviewVisit == null &&
            (!hub.searchActive ||
                (listWidth != null && !hub.hubShowingDirectoryDetail && !managingChatConnectors)) &&
            !hub.showingDirectWorkflow &&
            !showingDirectConnector &&
            hub.artifactSource == null
    val listPositions =
        ChatListFilter.entries.map { filter -> key(filter) { rememberLazyListState() } }
    val listUndoFocus = remember(listOwner, showChatList) { DirectoryReturnFocus() }
    val settingsPosition = rememberScrollState()
    val developerOptionsPosition = rememberScrollState()
    settingsVisibility(settings.takeUnless { showingDirectConnector || hub.showingDirectWorkflow })
    val conversations = rememberConversationUiState()
    val copyFeedback = remember(chats) { ConversationCopyFeedback() }
    val conversationNavigationErrors =
        remember(chats) { mutableStateListOf<ConversationNavigationError>() }
    val unavailableTriggerLinksState =
        remember(chats, workflows) { mutableStateOf(emptySet<ConversationLink>()) }
    var unavailableTriggerLinks by unavailableTriggerLinksState
    val searchPaneVisible =
        hub.searchActive &&
            showList &&
            when (activeHubSearch.type) {
                WorkspaceSearchType.All,
                WorkspaceSearchType.Chats,
                WorkspaceSearchType.Messages -> true
                else -> false
            }
    val listNavigationErrors = remember(chats) { mutableStateListOf<ListNavigationError>() }
    val listNavigationError =
        listNavigationErrors
            .firstOrNull { if (it.inSearch) searchPaneVisible else showChatList }
            ?.receipt
    val hasPendingNotification = pendingNotification != null
    val latestPendingNotification by rememberUpdatedState(pendingNotification)
    val cancelNotificationRouting: () -> Unit = { latestPendingNotification?.cancel() }
    val context = LocalContext.current
    val linkUnavailable = stringResource(R.string.conversation_link_unavailable)
    val browserUnavailable = stringResource(UiR.string.browser_unavailable)
    val mailAppUnavailable = stringResource(R.string.mail_app_unavailable)
    val missingChat = stringResource(R.string.history_missing)
    val historyFailed = stringResource(R.string.history_failed)
    val missingMessage = stringResource(R.string.chat_search_message_unavailable)
    val workflowCreationPrompt = stringResource(R.string.workflow_creation_prompt)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val chatFilterFocus = remember { FocusRequester() }
    val settingsFocus = remember { FocusRequester() }
    val searchEntryFocus = remember { FocusRequester() }
    val draftHandoff = workflows?.draftHandoff?.collectAsStateWithLifecycle()?.value
    val handoffPending = draftHandoff != null
    val workflowDraftErrorState = remember { mutableStateOf<WorkflowDraftError?>(null) }
    val workflowDraftError by workflowDraftErrorState
    val searchEntryFocusedState = remember { mutableStateOf(false) }
    val restoreSearchFocusState = remember { mutableStateOf(false) }
    var restoreSearchFocus by restoreSearchFocusState
    val restoreSettingsFocusState = remember { mutableStateOf(false) }
    var restoreSettingsFocus by restoreSettingsFocusState
    val restoreModelAccountsFailureIdState =
        remember(chats, target) { mutableStateOf<String?>(null) }
    var restoreModelAccountsFailureId by restoreModelAccountsFailureIdState
    val pendingHubDiscardState = remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingHubDiscard by pendingHubDiscardState
    val pendingPermissionExitState = remember(connectors) { mutableStateOf<(() -> Unit)?>(null) }
    var pendingPermissionExit by pendingPermissionExitState
    val visibleThread = thread?.takeIf {
        settings == null &&
            !hub.showingDirectWorkflow &&
            !showingDirectConnector &&
            !hub.hubShowingDirectoryDetail &&
            !managingChatConnectors &&
            (!hub.searchActive || listWidth != null)
    }
    val confirmingProjectDeleteState = remember(chats) { mutableStateOf<String?>(null) }
    var confirmingProjectDelete by confirmingProjectDeleteState
    val renameEditor = namePresentation?.editor
    val renameFocus = namePresentation?.focusReturn
    val composerOverlayDismissState = remember { mutableIntStateOf(0) }
    val composerOverlayDismiss by composerOverlayDismissState
    val moveTargetState = remember(chats) { mutableStateOf<ChatMoveTarget?>(null) }
    val shareEpochState = remember { mutableIntStateOf(0) }
    val shareEpoch by shareEpochState
    val restoreShareFocusState =
        rememberConversationShareFocus((target as? WorkspaceTarget.Chat)?.id)
    val restoreShareFocus by restoreShareFocusState
    val shareCloseFocus = remember { FocusRequester() }
    val moveFocusState = remember(chats) { mutableStateOf<ProjectMoveFocus?>(null) }
    var moveFocus by moveFocusState

    val session =
        rememberWorkspaceConversationSession(
            chats = chats,
            listOwner = listOwner,
            threadsState = threadsState,
            composer = composer,
            composerInput = composerInput,
            controls = controls,
            chatArtifacts = chatArtifacts,
            navigation = navigation,
            target = target,
            activeChatId = activeChatId,
            selection = selection,
            hub = hub,
            managingChatConnectors = managingChatConnectors,
            listWidth = listWidth,
            resourcesId = resourcesId,
            inlineArtifactLink = inlineArtifactLink,
            draftPreviewVisit = draftPreviewVisit,
            codeVisit = codeVisit,
            codeVisible = codeVisible,
            showingFind = showingFind,
            findVisit = findVisit,
            findVisible = findVisible,
            showList = showList,
            workspaceReady = workspaceReady,
            actionOrgId = actionOrgId,
            actionUserId = actionUserId,
        )
    var openModelDirectly by remember(chats, session.activeComposerKey) { mutableStateOf(false) }
    conversationDebugVisibility(session.visibleConversationId != null)

    val actionContext =
        WorkspaceActionContext(
            chats = chats,
            listOwner = listOwner,
            composer = composer,
            artifacts = artifacts,
            chatArtifacts = chatArtifacts,
            connectors = connectors,
            workflows = workflows,
            hasForYou = forYou != null,
            namePresentation = namePresentation,
            listState = listState,
            listWidth = listWidth,
            workspaceReady = workspaceReady,
            codeReading = codeReading,
            focus = focus,
            keyboard = keyboard,
            returnInputMode = returnInputMode,
            context = context,
            strings =
                WorkspaceActionStrings(
                    linkUnavailable = linkUnavailable,
                    browserUnavailable = browserUnavailable,
                    mailAppUnavailable = mailAppUnavailable,
                    workflowCreationPrompt = workflowCreationPrompt,
                ),
            dismissHostOverlays = dismissHostOverlays,
            cancelNotificationRouting = cancelNotificationRouting,
            activeShare = session.activeShare,
            handoffPending = handoffPending,
            showChatList = showChatList,
            navigationState = navigationState,
            workflowOriginState = workflowOriginState,
            workflowRouteState = workflowRouteState,
            workflowChatReturnsState = workflowChatReturnsState,
            workflowReturnDepthState = workflowReturnDepthState,
            linkReturnsState = linkReturnsState,
            linkDepthState = linkDepthState,
            linkGenerationState = linkGenerationState,
            deepLinkEpochState = deepLinkEpochState,
            recoveryNewChatOriginState = recoveryNewChatOriginState,
            linkPositionState = linkPositionState,
            linkFocusKeyState = linkFocusKeyState,
            chatConnectorVisitState = chatConnectorVisitState,
            connectorPermissionsReturnKeyState = connectorPermissionsReturnKeyState,
            dismissedComposerOptionsState = dismissedComposerOptionsState,
            workflowConnectorVisitState = workflowConnectorVisitState,
            workflowConnectionReturnState = workflowConnectionReturnState,
            connectorDirectory = connectorDirectory,
            connectorPosition = connectorPosition,
            connectorReturnFocus = connectorReturnFocus,
            connectorOpeningRowState = connectorOpeningRowState,
            enteredConnectorDirectoryState = enteredConnectorDirectoryState,
            enteredConnectorConnectedState = enteredConnectorConnectedState,
            workflowPageState = workflowPageState,
            workflowDirectoryPosition = workflowDirectoryPosition,
            workflowReturnFocus = workflowReturnFocus,
            workflowOpeningRowState = workflowOpeningRowState,
            hubArtifacts = hubArtifacts,
            artifactRefreshAnnouncements = artifactRefreshAnnouncements,
            previousArtifactQueryState = previousArtifactQueryState,
            resourcesPageState = resourcesPageState,
            inlineArtifactPageState = inlineArtifactPageState,
            findHost = findHost,
            manageConnectorsSearch = manageConnectorsSearch,
            focusSearchState = focusSearchState,
            searchEntryFocusedState = searchEntryFocusedState,
            restoreSearchFocusState = restoreSearchFocusState,
            restoreSettingsFocusState = restoreSettingsFocusState,
            restoreForYouEntryState = restoreForYouEntryState,
            restoreConversationActionsFocusState = restoreConversationActionsFocusState,
            restoreShareFocusState = restoreShareFocusState,
            restoreModelAccountsFailureIdState = restoreModelAccountsFailureIdState,
            workflowDraftErrorState = workflowDraftErrorState,
            pendingHubDiscardState = pendingHubDiscardState,
            pendingPermissionExitState = pendingPermissionExitState,
            confirmingProjectDeleteState = confirmingProjectDeleteState,
            moveTargetState = moveTargetState,
            moveFocusState = moveFocusState,
            shareEpochState = shareEpochState,
            composerOverlayDismissState = composerOverlayDismissState,
            conversations = conversations,
            hubChatReturn = hubChatReturn,
            chatDocumentReturn = chatDocumentReturn,
            conversationNavigationErrors = conversationNavigationErrors,
            unavailableTriggerLinksState = unavailableTriggerLinksState,
        )
    val actionContextState = rememberUpdatedState(actionContext)
    val actions = remember { WorkspaceNavigationActions(actionContextState) }
    val openComposerAttachment: ((ChatAttachmentReference) -> Unit)? =
        if (chatArtifacts == null) null
        else { attachment -> actions.openChatArtifact(attachment.attachmentPreviewId(), null) }

    WorkspaceHubVisibilityEffects(
        actionContext = actionContext,
        hub = hub,
        activeHubSearch = activeHubSearch,
        artifactVisit = artifactVisit,
        workspaceSearch = workspaceSearch,
        actions = actions,
    )
    WorkspaceNavigationEffects(
        actionContext = actionContext,
        hub = hub,
        session = session,
        forYou = forYou,
        forYouChat = forYouChat,
        selectedForYouCard = selectedForYouCard,
        forYouVisible = forYouVisible,
        forYouPositions = forYouPositions,
        forYouEditorState = forYouEditorState,
        threadsState = threadsState,
        target = target,
        activeChatId = activeChatId,
        selection = selection,
        linkedFrom = linkedFrom,
        chatFromWorkflows = chatFromWorkflows,
        hasPendingNotification = hasPendingNotification,
        pendingNotification = pendingNotification,
        incomingShare = incomingShare,
        consumeIncomingShare = consumeIncomingShare,
        findVisit = findVisit,
        findVisible = findVisible,
        draftHandoff = draftHandoff,
        composerConnectorOptions = composerConnectorOptions,
        inlineArtifactLink = inlineArtifactLink,
        resourcesId = resourcesId,
        lostInMemoryArtifactPreview = lostInMemoryArtifactPreview,
        draftPreviewVisit = draftPreviewVisit,
        licensesVisit = licensesVisit,
        defaultModel = defaultModel,
        memberPreferences = memberPreferences,
        recovery = recovery,
        controls = controls,
        copyFeedback = copyFeedback,
        listNavigationErrors = listNavigationErrors,
        searchPaneVisible = searchPaneVisible,
        workspaceSearch = workspaceSearch,
        visibleThread = visibleThread,
        renameFocus = renameFocus,
        listUndoFocus = listUndoFocus,
        missingChat = missingChat,
        historyFailed = historyFailed,
        actions = actions,
    )
    WorkspaceOverlayHost(
        activeChatId = activeChatId,
        provisionalId = session.provisionalId,
        detailPaneVisible = session.detailPaneVisible,
        conversationMissing = session.conversationMissing,
        composer = composer,
        forkSource = session.forkSource,
        visibleConversationId = session.visibleConversationId,
        projectsState = projectsState,
        defaultModel = defaultModel,
        attachmentPicker = attachmentPicker,
        chatArtifacts = chatArtifacts,
        conversationSnackbar = session.conversationSnackbar,
        listState = listState,
        chats = chats,
        listOwner = listOwner,
        namePresentation = namePresentation,
        projectExpansion = projectExpansion,
        workspaceReady = workspaceReady,
        newTarget = session.newTarget,
        hasPendingNotification = hasPendingNotification,
        navigation = navigation,
        wideWelcome = session.wideWelcome,
        snackbar = snackbar,
        showChatList = showChatList,
        listNavigationError = listNavigationError,
        listNavigationErrors = listNavigationErrors,
        listUndoFocus = listUndoFocus,
        resourcesFocus = resourcesFocus,
        firstSendFeedbackTarget = session.firstSendFeedbackTarget,
        firstSendFailure = session.firstSendFailure,
        composerConnectorOptions = composerConnectorOptions,
        connectorSheetVisible = connectorSheetVisible,
        conversationNavigationErrors = conversationNavigationErrors,
        runControlModel = session.runControlModel,
        controlThreadId = session.controlThreadId,
        copyFeedback = copyFeedback,
        copyFeedbackThreadId = session.copyFeedbackThreadId,
        workflowRoute = workflowRoute,
        showingDirectWorkflow = hub.showingDirectWorkflow,
        searchActive = hub.searchActive,
        hubSelectedWorkflowId = hub.hubSelectedWorkflowId,
        confirmingProjectDeleteState = confirmingProjectDeleteState,
        renameEditor = renameEditor,
        moveTargetState = moveTargetState,
        actions = actions,
    )

    val detailBarMetrics =
        rememberWorkspaceDetailBarMetrics(
            createdId = session.createdId,
            provisionalChat = session.provisionalChat,
            selectedDestination = session.selectedDestination,
            newChat = session.newChat,
            thread = thread,
            listState = listState,
            composerInput = composerInput,
            projectsState = projectsState,
            awaitingProjectChildrenState = session.awaitingProjectChildrenState,
            chats = chats,
            actionableThread = session.actionableThread,
            defaultModel = defaultModel,
            newTarget = session.newTarget,
            target = target,
            workspaceReady = workspaceReady,
            pendingNewChat = session.pendingNewChat,
            shareVisit = session.shareVisit,
            forYouVisible = forYouVisible,
            forYouState = forYouState,
            windowHeightDp = window.height,
            listWidth = listWidth,
            showingFind = showingFind,
            codeVisit = codeVisit,
        )
    val workflowOverlay = remember { ComposerWorkflowOverlay() }
    // A resource visit owns its list position while its workflow is open.
    val canOpenQueue = session.controlThreadId != null && navigation.chatResourcesId == null
    val queueOpenState =
        if (canOpenQueue) rememberConversationQueueFlag(session.controlThreadId) else null
    val queueOpen = queueOpenState?.value == true
    // The queue can move a notice between windows without restarting its accessible timeout.
    WorkspaceFeedbackTimeout(session.conversationSnackbar)
    val queuePosition =
        if (queueOpen) key(session.controlThreadId) { rememberLazyListState() } else null
    val queueTrigger = remember(session.controlThreadId) { FocusRequester() }
    var queueTriggerFocused by remember(session.controlThreadId) { mutableStateOf(false) }
    val restoreQueueTrigger =
        if (canOpenQueue) rememberConversationQueueFlag(session.controlThreadId) else null
    val queueOpenedFromKeyboard = restoreQueueTrigger?.value == true
    val queueCountState =
        if (
            session.runControlModel != null &&
                session.runHistory != null &&
                session.controlThreadId != null &&
                canOpenQueue &&
                !session.conversationMissing
        ) {
            rememberConversationQueueCount(
                session.runControlModel,
                session.runHistory,
                session.controlThreadId,
            )
        } else null
    LaunchedEffect(session.conversationMissing) {
        if (session.conversationMissing) queueOpenState?.value = false
    }
    LaunchedEffect(composerOverlayDismiss) {
        if (composerOverlayDismiss > 0) {
            queueOpenState?.value = false
            restoreQueueTrigger?.value = false
        }
    }
    if (!queueOpen && queueOpenedFromKeyboard && (queueCountState?.value ?: 0) == 0) {
        LaunchedEffect(restoreQueueTrigger) { restoreQueueTrigger.value = false }
    }

    val backNavigation =
        rememberWorkspaceBackNavigation(
            actionContext = actionContext,
            hub = hub,
            session = session,
            chatFromWorkflows = chatFromWorkflows,
            directConnectorSlug = directConnectorSlug,
            showingDirectConnector = showingDirectConnector,
            initialConnectorPermissions = initialConnectorPermissions,
            managingChatConnectors = managingChatConnectors,
            codeVisit = codeVisit,
            paneCodeVisit = paneCodeVisit,
            codeVisible = codeVisible,
            expandedCode = expandedCode,
            inlineArtifactLink = inlineArtifactLink,
            thread = thread,
            draftPreviewVisit = draftPreviewVisit,
            resourcesId = resourcesId,
            findVisit = findVisit,
            showingFind = showingFind,
            target = target,
            activeChatId = activeChatId,
            threadsState = threadsState,
            linkedFrom = linkedFrom,
            showList = showList,
            showWorkspaceBack = showWorkspaceBack,
            connectorPermissionsOpen = connectorPermissionsOpen,
            connectorNavigation = connectorNavigation,
            directPermissionTime = directPermissionTime,
            actions = actions,
        )
    WorkspaceBackHandlers(
        backNavigation = backNavigation,
        codeVisible = codeVisible,
        searchActive = hub.searchActive,
        selectedHubDetail = hub.selectedHubDetail,
        shareVisitActive = session.shareVisit != null,
        actions = actions,
    )

    val displayedWorkflowRoute = workflowRoute
    val detailArtifactFromAllSearch = navigation.artifacts?.searchResultId != null
    val detailHubArtifactId = navigation.artifacts?.searchResultId ?: artifactPage.selectedId
    val openingHubMode =
        if (detailArtifactFromAllSearch) {
            navigation.artifacts?.searchResultMode ?: ArtifactPreviewMode.Standard
        } else {
            artifactPage.catalogOpening?.mode ?: ArtifactPreviewMode.Standard
        }
    val searchMessageAnchor =
        navigation.searchMessageAnchor.takeIf {
            hub.artifactSource == null && navigation.target == target
        }
    val expandedCodeVisit = codeVisit?.takeIf { expandedCode }
    val lastExpandedCodeVisit = retainLivePageContent(expandedCodeVisit != null, expandedCodeVisit)
    val retainedCodeVisit = expandedCodeVisit ?: lastExpandedCodeVisit
    val latestExpandedCode = rememberUpdatedState(expandedCode)
    val latestPaneCodeVisit = rememberUpdatedState(paneCodeVisit)
    val fullCodeReader =
        rememberConversationFullCode(
            codeReading.visit,
            actions::closeCodeReader,
            codeReading::toggleExpanded,
        )

    val toolbarActions: @Composable () -> Unit = {
        WorkspaceToolbarActionsHost(
            shareEpoch = shareEpoch,
            listState = listState,
            listOwner = listOwner,
            chats = chats,
            updateToolbarAction = updateToolbarAction,
            chatFilterFocus = chatFilterFocus,
            settingsFocus = settingsFocus,
            namePresentation = namePresentation,
            restoreSettingsFocus = restoreSettingsFocus,
            onSettingsFocusRestored = { restoreSettingsFocus = false },
            onOpenSettings = actions::openSettings,
        )
    }
    val detailActions: @Composable () -> Unit = {
        WorkspaceDetailActionsHost(
            queueCountState = queueCountState,
            controlThreadId = session.controlThreadId,
            queueOpen = queueOpen,
            queueOpenState = queueOpenState,
            restoreQueueTrigger = restoreQueueTrigger,
            returnInputMode = returnInputMode,
            queueTrigger = queueTrigger,
            queueTriggerFocused = queueTriggerFocused,
            onQueueTriggerFocusChanged = { queueTriggerFocused = it },
            listState = listState,
            chats = chats,
            actionableThread = session.actionableThread,
            namePresentation = namePresentation,
            renameFocus = renameFocus,
            visibleConversationId = session.visibleConversationId,
            chatArtifacts = chatArtifacts,
            resourcesFocus = resourcesFocus,
            actionOrgId = actionOrgId,
            actionUserId = actionUserId,
            workspaceReady = workspaceReady,
            composerOverlayDismiss = composerOverlayDismiss,
            restoreConversationActionsFocus = restoreConversationActionsFocus,
            onConversationActionsFocusRestored = { restoreConversationActionsFocus = false },
            actions = actions,
        )
    }
    val workspaceDetailBar: @Composable (Any) -> Unit = { transitionKey ->
        WorkspaceDetailBarHost(
            transitionKey = transitionKey,
            shareChromeConversation = session.shareChromeConversation,
            shareVisit = session.shareVisit,
            target = target,
            thread = thread,
            wideWelcome = session.wideWelcome,
            barModel = detailBarMetrics.barModel,
            projectSubtitle = detailBarMetrics.projectSubtitle,
            conversationTitleStyle = detailBarMetrics.conversationTitleStyle,
            onOpenModelDirectly = { openModelDirectly = true },
            showWorkspaceBack = showWorkspaceBack,
            findVisit = findVisit,
            artifactSource = hub.artifactSource,
            linkedFrom = linkedFrom,
            focus = focus,
            keyboard = keyboard,
            shareCloseFocus = shareCloseFocus,
            restoreShareFocus = restoreShareFocus,
            windowWidthDp = window.width,
            listWidth = listWidth,
            detailActions = detailActions,
            actions = actions,
        )
    }
    val listPane: @Composable (Modifier) -> Unit = { listModifier ->
        WorkspaceListPaneHost(
            modifier = listModifier,
            windowWidthDp = window.width,
            listWidth = listWidth,
            workspaceSearchOpen = hub.workspaceSearchOpen,
            target = target,
            artifactSource = hub.artifactSource,
            navigationSearch = navigation.search,
            showHomeToolbar = detailBarMetrics.showHomeToolbar,
            searchPredictiveBackEnabled = backNavigation.searchPredictiveBackEnabled,
            animateNavigation = animateNavigation,
            activeHubSearch = activeHubSearch,
            hubSelectedArtifactId = hub.hubSelectedArtifactId,
            workflowRoute = workflowRoute,
            hubSelectedConnectorSlug = hub.hubSelectedConnectorSlug,
            workspaceAvatar = workspaceAvatar,
            connectorNavigation = connectorNavigation,
            selectedHubDetail = hub.selectedHubDetail,
            workflowGuards = backNavigation.workflowGuards,
            searchInputFocus = searchInputFocus,
            searchEntryFocus = searchEntryFocus,
            focusSearch = focusSearch,
            onFocusedSearch = { focusSearch = false },
            findVisit = findVisit,
            chatFromWorkflows = chatFromWorkflows,
            restoreSearchFocus = restoreSearchFocus,
            onSearchFocusRestored = { restoreSearchFocus = false },
            onSearchEntryFocusChanged = { searchEntryFocusedState.value = it },
            toolbarActions = toolbarActions,
            listState = listState,
            listOwner = listOwner,
            chats = chats,
            cachedStartupChats = cachedStartupChats,
            composer = composer,
            composerInput = composerInput,
            projectExpansion = projectExpansion,
            namePresentation = namePresentation,
            forYouState = forYouState,
            awaitingProjectChildrenState = session.awaitingProjectChildrenState,
            listPositions = listPositions,
            listUndoFocus = listUndoFocus,
            moveFocus = moveFocus,
            onMoveFocusFinished = { request -> if (moveFocus == request) moveFocus = null },
            confirmingProjectDelete = confirmingProjectDelete,
            onConfirmProjectDelete = { id -> confirmingProjectDelete = id },
            detailConversationId = session.detailConversationId,
            forYouVisible = forYouVisible,
            shareEpoch = shareEpoch,
            startupRecovery = startupRecovery,
            snackbar = snackbar,
            workspaceSearch = workspaceSearch,
            artifacts = artifacts,
            artifactPage = artifactPage,
            artifactPosition = artifactPosition,
            artifactReturnFocus = artifactReturnFocus,
            artifactRefreshAnnouncements = artifactRefreshAnnouncements,
            workflows = workflows,
            displayedWorkflowRoute = displayedWorkflowRoute,
            workflowDirectoryPosition = workflowDirectoryPosition,
            workflowReturnFocus = workflowReturnFocus,
            directoryReadAnnouncements = directoryReadAnnouncements,
            connectors = connectors,
            connectorDirectory = connectorDirectory,
            connectorBrowseFilter = hub.connectorBrowseFilter,
            connectorPosition = connectorPosition,
            connectorReturnFocus = connectorReturnFocus,
            connectorDirectoryAnnouncements = connectorDirectoryAnnouncements,
            workspaceReady = workspaceReady,
            searchWorkflowsAvailable = hub.searchWorkflowsAvailable,
            searchArtifactsAvailable = hub.searchArtifactsAvailable,
            searchConnectorsAvailable = hub.searchConnectorsAvailable,
            handoffPending = handoffPending,
            workflowDraftError = workflowDraftError,
            searchPaneVisible = searchPaneVisible,
            listNavigationError = listNavigationError,
            listNavigationErrors = listNavigationErrors,
            actions = actions,
        )
    }
    val hubDetail: @Composable (HubDetailKind, Boolean) -> Unit = { kind, interactive ->
        WorkspaceHubDetailHost(
            kind = kind,
            interactive = interactive,
            displayedWorkflowRoute = displayedWorkflowRoute,
            workflows = workflows,
            chats = chats,
            listState = listState,
            workspaceReady = workspaceReady,
            startupRecovery = startupRecovery,
            workflowPageState = workflowPageState,
            workflowPositions = workflowPositions,
            listWidth = listWidth,
            workflowTimezone = workflowTimezone,
            handoffPending = handoffPending,
            workflowDraftError = workflowDraftError,
            detailReadAnnouncements = detailReadAnnouncements,
            canOpenConnectors = canOpenConnectors,
            workflowConnectionReturn = workflowConnectionReturn,
            onConnectionFocusRestored = { workflowConnectionReturn = null },
            pendingHubDiscard = pendingHubDiscard,
            onClearPendingDiscard = { pendingHubDiscard = null },
            hubWorkflowHandlesBack = backNavigation.hubWorkflowHandlesBack,
            managingChatConnectors = managingChatConnectors,
            hubSelectedConnectorSlug = hub.hubSelectedConnectorSlug,
            connectors = connectors,
            connectorBrowseFilter = hub.connectorBrowseFilter,
            connectorDirectory = connectorDirectory,
            connectorDetailAnnouncements = connectorDetailAnnouncements,
            pendingPermissionExit = pendingPermissionExit,
            onDismissPermissionExit = { pendingPermissionExit = null },
            artifactVisit = artifactVisit,
            detailHubArtifactId = detailHubArtifactId,
            detailArtifactFromAllSearch = detailArtifactFromAllSearch,
            openingHubMode = openingHubMode,
            artifacts = artifacts,
            artifactSaveLauncher = artifactSaveLauncher,
            threadsState = threadsState,
            hubChatReturn = hubChatReturn,
            hubArtifacts = hubArtifacts,
            searchResultArtifactId = navigation.artifacts?.searchResultId,
            actions = actions,
        )
    }
    val subpageDetail: @Composable (WorkspaceDetailPage, Boolean) -> Unit = { page, interactive ->
        WorkspaceConversationSubpageHost(
            page = page,
            interactive = interactive,
            latestExpandedCode = latestExpandedCode,
            fullCodeReader = fullCodeReader,
            listOwner = listOwner,
            runPresentation = session.runPresentation,
            listWidth = listWidth,
            chatArtifacts = chatArtifacts,
            inlineArtifactPageState = inlineArtifactPageState,
            navigation = navigation,
            linkReturns = linkReturns,
            thread = thread,
            threadsState = threadsState,
            detailBackAction = backNavigation.detailBackAction,
            chatDocumentReturn = chatDocumentReturn,
            composer = composer,
            chats = chats,
            resourcesPageState = resourcesPageState,
            linkFocusKey = linkFocusKey,
            onLinkFocusTaken = { linkFocusKey = null },
            workflows = workflows,
            findHistory = session.findHistory,
            actions = actions,
        )
    }
    val mainDetail: @Composable ColumnScope.(WorkspaceDetailPage.Main) -> Unit = { page ->
        WorkspaceMainDetailHost(
            page = page,
            target = target,
            thread = thread,
            actionableThread = session.actionableThread,
            threadsState = threadsState,
            projectsState = projectsState,
            awaitingProjectChildrenState = session.awaitingProjectChildrenState,
            listState = listState,
            listOwner = listOwner,
            chats = chats,
            composer = composer,
            composerInput = composerInput,
            defaultModel = defaultModel,
            runControlModel = session.runControlModel,
            runHistory = session.runHistory,
            runPresentation = session.runPresentation,
            workflows = workflows,
            forYou = forYou,
            forYouState = forYouState,
            forYouPositions = forYouPositions,
            forYouEditorState = forYouEditorState,
            compactForYouEditor = detailBarMetrics.compactForYouEditor,
            workflowOverlay = workflowOverlay,
            appBarHeight = detailBarMetrics.appBarHeight,
            openComposerAttachment = openComposerAttachment,
            chatArtifacts = chatArtifacts,
            attachmentPicker = attachmentPicker,
            shareVisit = session.shareVisit,
            replyShare = session.replyShare,
            shareChromeConversation = session.shareChromeConversation,
            recoveryNewChatOrigin = recoveryNewChatOrigin,
            linkedFrom = linkedFrom,
            linkReturns = linkReturns,
            chatFromWorkflows = chatFromWorkflows,
            showWorkspaceBack = showWorkspaceBack,
            findVisit = findVisit,
            artifactSource = hub.artifactSource,
            listWidth = listWidth,
            windowWidthDp = window.width,
            wideWelcome = session.wideWelcome,
            barModel = detailBarMetrics.barModel,
            projectSubtitle = detailBarMetrics.projectSubtitle,
            queueCountState = queueCountState,
            forkSource = session.forkSource,
            workspaceReady = workspaceReady,
            draftsLoaded = session.draftsLoaded,
            pendingNewChat = session.pendingNewChat,
            conversationTitleStyle = detailBarMetrics.conversationTitleStyle,
            workspaceDetailBar = workspaceDetailBar,
            awaitingCreatedChat = session.awaitingCreatedChat,
            conversationMissing = session.conversationMissing,
            provisionalId = session.provisionalId,
            provisionalChat = session.provisionalChat,
            conversations = conversations,
            conversationSnackbar = session.conversationSnackbar,
            firstSendFeedbackTarget = session.firstSendFeedbackTarget,
            conversationFeedbackInOptions = conversationFeedbackInOptions,
            onOptionsFeedbackInOverlay = { conversationFeedbackInOptions = it },
            onConnectorFeedbackInSheet = { connectorSheetVisible = it },
            visibleConversationId = session.visibleConversationId,
            resourcesFocus = resourcesFocus,
            queueOpen = queueOpen,
            queueOpenedFromKeyboard = queueOpenedFromKeyboard,
            queuePosition = queuePosition,
            onDismissQueue = { queueOpenState?.value = false },
            deepLinkEpoch = deepLinkEpoch,
            codeReading = codeReading,
            conversationReadVisit = session.conversationReadVisit,
            actionOrgId = actionOrgId,
            actionUserId = actionUserId,
            debugRunLinksEnabled = debugRunLinksEnabled,
            htmlPreviewEnabled = htmlPreviewEnabled,
            linkPosition = linkPosition,
            onClearLinkPosition = { linkPosition = null },
            unavailableTriggerLinks = unavailableTriggerLinks,
            linkFocusKey = linkFocusKey,
            onLinkFocusRestored = { linkFocusKey = null },
            searchMessageAnchor = searchMessageAnchor,
            navigation = navigation,
            onClearSearchMessageAnchor = {
                navigation = navigation.copy(searchMessageAnchor = null)
            },
            missingMessage = missingMessage,
            recovery = recovery,
            restoreModelAccountsFailureId = restoreModelAccountsFailureId,
            onRestoreModelAccountsFailureIdCleared = { restoreModelAccountsFailureId = null },
            onOpenModelDirectly = { openModelDirectly = true },
            copyFeedback = copyFeedback,
            workspaceName = workspaceName,
            composerConnectorOptions = composerConnectorOptions,
            connectorPermissionsReturnKey = connectorPermissionsReturnKey,
            onClearConnectorPermissionsReturnKey = { connectorPermissionsReturnKey = null },
            modelPicker = detailBarMetrics.modelPicker,
            openModelDirectly = openModelDirectly,
            onDirectModelOpened = { openModelDirectly = false },
            composerOverlayDismiss = composerOverlayDismiss,
            dismissedComposerOptions = dismissedComposerOptions,
            onChatOptionsDismissed = { key -> dismissedComposerOptions -= key },
            cancelNotificationRouting = cancelNotificationRouting,
            actions = actions,
        )
    }

    val workspace: @Composable () -> Unit = {
        WorkspaceTwoPaneHost(
            showList = showList,
            workspaceSearchOpen = hub.workspaceSearchOpen,
            phoneHubDetailVisible = hub.phoneHubDetailVisible,
            startupRecovery = startupRecovery,
            listWidth = listWidth,
            hubShowingDirectoryDetail = hub.hubShowingDirectoryDetail,
            wideWelcome = session.wideWelcome,
            codeVisit = codeVisit,
            target = target,
            chats = chats,
            managingChatConnectors = managingChatConnectors,
            activeHubDetailKind = hub.activeHubDetailKind,
            openingHubMode = openingHubMode,
            composerKey =
                if (managingChatConnectors) chatConnectorVisit?.composerKey
                else session.activeComposerKey,
            animateNavigation = animateNavigation,
            panePredictiveBack = backNavigation.panePredictiveBack,
            retainedCodeVisit = retainedCodeVisit,
            latestPaneCodeVisit = latestPaneCodeVisit,
            listOwner = listOwner,
            runPresentation = session.runPresentation,
            fullCodeReader = fullCodeReader,
            detailBackStack = backNavigation.detailBackStack,
            animateDetail =
                animateNavigation &&
                    !expandedCode &&
                    !session.conversationMissing &&
                    !lostInMemoryArtifactPreview,
            detailBackAction = backNavigation.detailBackAction,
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
                WorkspaceDirectConnectorHost(
                    page = page,
                    connectors = connectors,
                    workspaceReady = workspaceReady,
                    startupRecovery = startupRecovery,
                    chats = chats,
                    directPermissionTime = directPermissionTime,
                    onClose = actions::leaveDirectConnector,
                )
            is WorkspaceScreen.DirectWorkflow ->
                WorkspaceDirectWorkflowHost(
                    route = page.route,
                    workflows = workflows,
                    chats = chats,
                    listState = listState,
                    workspaceReady = workspaceReady,
                    startupRecovery = startupRecovery,
                    workflowPageState = workflowPageState,
                    workflowPositions = workflowPositions,
                    workflowTimezone = workflowTimezone,
                    handoffPending = handoffPending,
                    workflowDraftError = workflowDraftError,
                    detailReadAnnouncements = detailReadAnnouncements,
                    canOpenConnectors = canOpenConnectors,
                    workflowOrigin = workflowOrigin,
                    linkUnavailable = linkUnavailable,
                    workflowConnectionReturn = workflowConnectionReturn,
                    onConnectionFocusRestored = { workflowConnectionReturn = null },
                    onMarkUnavailableTriggerLink = { unavailableTriggerLinks += it },
                    actions = actions,
                )
            is WorkspaceScreen.Settings ->
                WorkspaceSettingsScreenHost(
                    destination = page.page,
                    licensesVisit = licensesVisit,
                    settingsPosition = settingsPosition,
                    developerOptionsPosition = developerOptionsPosition,
                    listWidth = listWidth,
                    focus = focus,
                    keyboard = keyboard,
                    snackbar = snackbar,
                    settingsProgress = settingsProgress,
                    settingsActions = settingsActions,
                    settingsContent = settingsContent,
                    onOpenSettingsPage = actions::openSettingsPage,
                    onBack = actions::back,
                )
        }
    }

    // Keep Scaffold's composite key independent of conditional effects above it so nested
    // saveable state (including SaveableStateProvider("workflow")) restores across recreation
    // and direct-connector detours.
    key("workspace_scaffold") {
        WorkspaceScaffoldHost(
            htmlPreviewEnabled = htmlPreviewEnabled,
            renderContext = renderContext,
            actionOrgId = actionOrgId,
            actionUserId = actionUserId,
            composer = composer,
            workspaceReady = workspaceReady,
            mermaidRenderer = mermaidRenderer,
            workflowOverlay = workflowOverlay,
            screen = backNavigation.screen,
            showChatList = showChatList,
            searchPaneVisible = searchPaneVisible,
            visibleConversationId = session.visibleConversationId,
            snackbar = snackbar,
            feedbackInOverlay = feedbackInOverlay,
            outerBackStack = backNavigation.outerBackStack,
            animateNavigation = animateNavigation,
            outerBackAction = backNavigation.outerBackAction,
            pageContent = pageContent,
        )
    }
}
