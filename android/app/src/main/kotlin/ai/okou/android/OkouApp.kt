package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactChatSourceRequest
import ai.okou.android.artifacts.ArtifactDetailPane
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewEdge
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactVisibilityLifecycle
import ai.okou.android.artifacts.ChatArtifactLinkPreview
import ai.okou.android.artifacts.ChatArtifactResources
import ai.okou.android.artifacts.ChatArtifactSequence
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.artifacts.previewMode
import ai.okou.android.artifacts.rememberArtifactSaveLauncher
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.AssistantRecoveryPanel
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatCameraCapture
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerTopInset
import ai.okou.android.chat.ChatDraftPreviewViewer
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatModelPickerState
import ai.okou.android.chat.ChatModelSubtitle
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCardOverlayHost
import ai.okou.android.chat.ConversationCodeReading
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationContentMaxWidth
import ai.okou.android.chat.ConversationFailureCard
import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationForkHost
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.ConversationModelControls
import ai.okou.android.chat.ConversationQueueButton
import ai.okou.android.chat.ConversationRoute
import ai.okou.android.chat.ConversationRunControlVerification
import ai.okou.android.chat.ConversationRunControls
import ai.okou.android.chat.ConversationShareActions
import ai.okou.android.chat.ConversationShareChrome
import ai.okou.android.chat.ConversationShareSelectAll
import ai.okou.android.chat.ConversationShareSheet
import ai.okou.android.chat.ConversationToolbarActions
import ai.okou.android.chat.ConversationToolbarActionsButton
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.ForYouRowKey
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.LocalConversationMermaidRenderer
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.chat.LocalVoicePlayback
import ai.okou.android.chat.MarkdownHtmlPreviewHost
import ai.okou.android.chat.MermaidChatImageSource
import ai.okou.android.chat.MessageLinkAnchor
import ai.okou.android.chat.NewConversationWelcome
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.ThreadResolution
import ai.okou.android.chat.VoicePlayback
import ai.okou.android.chat.WorkspaceHubSearchField
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.WorkspaceSearchInputFocus
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.attachmentFocusMessage
import ai.okou.android.chat.chatModelSelector
import ai.okou.android.chat.composerDestinationHeadroom
import ai.okou.android.chat.conversationRunControls
import ai.okou.android.chat.deleteWorkspaceProject
import ai.okou.android.chat.rememberChatAttachmentPicker
import ai.okou.android.chat.rememberChatCameraCapture
import ai.okou.android.chat.rememberChatModelPicker
import ai.okou.android.chat.rememberConversationFullCode
import ai.okou.android.chat.rememberConversationQueueCount
import ai.okou.android.chat.rememberConversationReadVisit
import ai.okou.android.chat.rowActions
import ai.okou.android.chat.startChatWebView
import ai.okou.android.chat.triggerFocusMessage
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorDetailHost
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.ConnectorVisibilityLifecycle
import ai.okou.android.connectors.DirectConnectorDetailScreen
import ai.okou.android.connectors.rememberConnectorPermissionTime
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.foryou.ForYouDirectionMinHeight
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouScreen
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.push.WorkspaceNotificationTap
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.OpenSourceLicenseDetail
import ai.okou.android.settings.OpenSourceLicensesList
import ai.okou.android.settings.OpenSourceLicensesReadStatus
import ai.okou.android.settings.rememberOpenSourceLicensesVisit
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ChatConnectorVisit
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.RetainedExternalImagePreview
import ai.okou.android.state.SavedStatePolicy
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowChatReturn
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowDraftReturn
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey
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
import ai.okou.android.workflows.WorkflowDetailHost
import ai.okou.android.workflows.WorkflowDraftOutcome
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.TimeZone
import kotlin.time.Clock
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private data class ChatMoveTarget(val threadId: String, val fromList: Boolean)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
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
    val threads by
        remember(listState) {
            derivedStateOf(structuralEqualityPolicy()) { listState.value.threads }
        }
    val projects by
        remember(listState) {
            derivedStateOf(structuralEqualityPolicy()) { listState.value.projects }
        }
    var navigation by
        rememberWorkspaceNavigation(
            initialTarget =
                if (incomingShare != null) WorkspaceTarget.NewChat(null) else WorkspaceTarget.List,
        )
    val forYouState = forYou?.state?.collectAsStateWithLifecycle()
    val selectedForYouCard by
        remember(forYouState) {
            derivedStateOf { forYouState?.value?.selectedId }
        }
    val forYouChat by
        remember(forYouState) {
            derivedStateOf { forYouState?.value?.openChat }
        }
    val forYouPositions = rememberForYouCardPositions()
    val forYouEditorState = rememberForYouEditorState()
    var restoreForYouEntry by rememberForYouEntryReturn()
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
    var linkReturns by rememberConversationLinkReturns()
    var linkDepth by remember { mutableIntStateOf(linkReturns.size) }
    var linkGeneration by remember { mutableIntStateOf(0) }
    var deepLinkEpoch by remember { mutableIntStateOf(0) }
    var renderedDeepLinkEpoch by remember { mutableIntStateOf(0) }
    val animateNavigation = deepLinkEpoch == renderedDeepLinkEpoch
    if (!animateNavigation) SideEffect { renderedDeepLinkEpoch = deepLinkEpoch }
    var recoveryNewChatOrigin by rememberRecoveryNewChatOrigin()
    var linkPosition by rememberConversationLinkPosition()
    var linkFocusKey by remember(chats) { mutableStateOf<String?>(null) }
    var chatConnectorVisit by rememberChatConnectorVisit()
    var connectorPermissionsReturnKey by remember { mutableStateOf<String?>(null) }
    var dismissedComposerOptions by rememberDismissedComposerOptions()
    fun dismissComposerOptionsFor(composerKey: String?) {
        if (composerKey == null) return
        dismissedComposerOptions =
            ((dismissedComposerOptions - composerKey) + composerKey).takeLast(
                SavedStatePolicy.CONVERSATION_STATES,
            )
    }
    var workflowConnectorVisit by rememberWorkflowConnectorVisit()
    var workflowConnectionReturn by remember { mutableStateOf<WorkflowConnectorVisit?>(null) }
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
    var workflowOrigin by rememberWorkspaceNavigation()
    var workflowRoute by rememberWorkflowsRoute()
    var workflowChatReturns by rememberWorkflowChatReturns()
    var workflowReturnDepth by remember { mutableIntStateOf(workflowChatReturns.size) }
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
    val retainWorkflowVisit = workflowConnectionReturn != null
    fun syncWorkflowDestination(route: WorkflowsRoute, open: Boolean) {
        workflows?.let {
            if (open) it.select(route.id, route.tab)
            it.visibilityChanged(open, retainCurrentVisit = retainWorkflowVisit)
        }
    }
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
    var restoreConversationActionsFocus by remember { mutableStateOf(false) }
    val hubChatReturn = remember(chats, artifacts) { ArtifactChatReturnState() }
    val chatDocumentReturn = remember(chats, chatArtifacts) { ArtifactChatReturnState() }
    val artifactSource = navigation.artifacts?.sourceId
    val composerInput = composer?.uiState?.collectAsStateWithLifecycle()
    val settings = navigation.settings
    val licensesVisit =
        if (
            settings == SettingsDestination.OpenSourceLicenses ||
                settings == SettingsDestination.OpenSourceLicenseDetail
        )
            rememberOpenSourceLicensesVisit()
        else null
    val licenseDetail = licensesVisit?.detail
    if (
        settings == SettingsDestination.OpenSourceLicenseDetail &&
            licensesVisit?.catalog != null &&
            licenseDetail == null
    ) {
        LaunchedEffect(Unit) {
            navigation = navigation.copy(settings = SettingsDestination.OpenSourceLicenses)
        }
    }
    LaunchedEffect(defaultModel, memberPreferences, settings) {
        defaultModel?.showSettings(settings)
        memberPreferences?.showSettings(settings != null)
    }
    fun navigationTarget(route: WorkspaceNavigation) =
        route.artifacts?.sourceId?.let { WorkspaceTarget.Chat(it) } ?: route.target
    val requestedTarget = navigationTarget(navigation)
    val target =
        when (requestedTarget) {
            is WorkspaceTarget.Chat ->
                if (listOwner == null) WorkspaceTarget.List else requestedTarget
            is WorkspaceTarget.NewChat ->
                if (composer == null) WorkspaceTarget.List else requestedTarget
            WorkspaceTarget.ForYou -> if (forYou == null) WorkspaceTarget.List else requestedTarget
            WorkspaceTarget.List -> requestedTarget
        }
    LaunchedEffect(chatArtifacts, target) {
        (target as? WorkspaceTarget.Chat)?.let { chatArtifacts?.inlineImages?.revisit(it.id) }
    }
    val findHost = rememberConversationFindHost()
    val activeChatId = (target as? WorkspaceTarget.Chat)?.id
    val findVisit = findHost.visit?.takeIf { listOwner != null && it.threadId == activeChatId }
    LaunchedEffect(listOwner, activeChatId, findHost.visit) {
        if (
            listOwner != null && findHost.visit != null && findHost.visit?.threadId != activeChatId
        ) {
            findHost.visit = null
        }
    }
    // Window configuration changes on resize. IME insets only change the space inside the panes.
    val window = currentWindowSizeDp()
    val listWidth = workspaceListPaneWidth(window.width, window.height)
    val selection = rememberWorkspaceChatNavigation(listState, activeChatId).value
    val thread = selection.thread
    fun opensWorkflowDirectly(
        route: WorkflowsRoute,
        searchOpen: Boolean = navigation.search.isOpen,
    ): Boolean =
        route.mode == WorkflowsMode.Directory &&
            route.id != null &&
            (route.triggerSource != null ||
                route.sourceReturnRow != null ||
                (!searchOpen && !managingChatConnectors))

    val showingDirectWorkflow = !showingDirectConnector && opensWorkflowDirectly(workflowRoute)
    val workspaceActive = settings == null && !showingDirectConnector && !showingDirectWorkflow
    val workspaceSearchHost = artifactVisit.search
    val manageConnectorsSearch =
        rememberChatSearchHost(initialType = WorkspaceSearchType.Connectors)
    val searchInputFocus = remember { WorkspaceSearchInputFocus() }
    var focusSearch by remember { mutableStateOf(false) }
    val workspaceSearchOpen =
        artifactSource == null && (navigation.search.isOpen || managingChatConnectors)
    val searchActive = workspaceActive && workspaceSearchOpen
    val searchHost = if (managingChatConnectors) manageConnectorsSearch else workspaceSearchHost
    val activeHubSearch = searchHost.visit
    val searchKeyword =
        activeHubSearch.keyword
            .takeIf { workspaceSearchOpen || navigation.search != SearchRoute.Closed }
            .orEmpty()
    val searchWorkflowsAvailable = workflows != null || listOwner == null
    val searchArtifactsAvailable = artifacts != null || listOwner == null
    val searchConnectorsAvailable = connectors != null || listOwner == null
    val hubSelectedArtifactId =
        (navigation.artifacts?.searchResultId ?: artifactPage.selectedId).takeIf {
            workspaceSearchOpen
        }
    val hubSelectedWorkflowId =
        workflowRoute.id.takeIf {
            workspaceSearchOpen &&
                workflowRoute.mode == WorkflowsMode.Directory &&
                !opensWorkflowDirectly(workflowRoute)
        }
    val hubSelectedConnectorSlug = connectorDirectory.slug.takeIf { workspaceSearchOpen }
    val selectedHubDetail: HubDetailKind? =
        when {
            hubSelectedWorkflowId != null -> HubDetailKind.Workflow
            hubSelectedConnectorSlug != null -> HubDetailKind.Connector
            hubSelectedArtifactId != null -> HubDetailKind.Artifact
            else -> null
        }
    val activeHubDetailKind: HubDetailKind? =
        selectedHubDetail
            ?: when {
                !workspaceSearchOpen -> null
                listWidth != null && activeHubSearch.type == WorkspaceSearchType.Workflows ->
                    HubDetailKind.Workflow
                listWidth != null && activeHubSearch.type == WorkspaceSearchType.Connectors ->
                    HubDetailKind.Connector
                listWidth != null && activeHubSearch.type == WorkspaceSearchType.Artifacts ->
                    HubDetailKind.Artifact
                listWidth != null && managingChatConnectors -> HubDetailKind.Connector
                else -> null
            }
    val phoneHubDetailVisible = listWidth == null && selectedHubDetail != null
    val hubShowingDirectoryDetail = activeHubDetailKind != null
    val workflowsDirectoryOpen =
        searchActive && activeHubSearch.type == WorkspaceSearchType.Workflows
    val workflowsFullVisible =
        showingDirectWorkflow ||
            (searchActive && (workflowsDirectoryOpen || hubSelectedWorkflowId != null))
    val workflowsSearchVisible =
        searchActive &&
            activeHubSearch.type == WorkspaceSearchType.All &&
            activeHubSearch.keyword.isNotEmpty()
    fun changeWorkflowRoute(route: WorkflowsRoute) {
        if (route != workflowRoute) workflowConnectionReturn = null
        val routeOpen =
            !showingDirectConnector &&
                (opensWorkflowDirectly(route) ||
                    (searchActive &&
                        (activeHubSearch.type == WorkspaceSearchType.Workflows ||
                            (route.mode == WorkflowsMode.Directory && route.id != null))))
        syncWorkflowDestination(route, routeOpen)
        workflowRoute = route
    }
    LaunchedEffect(workflows, workflowRoute.id, workflowRoute.tab, workflowsFullVisible) {
        syncWorkflowDestination(workflowRoute, workflowsFullVisible)
    }
    if (workflows != null) {
        LifecycleResumeEffect(workflows) {
            workflows.foregroundChanged(true)
            onPauseOrDispose { workflows.foregroundChanged(false) }
        }
        LaunchedEffect(workflows, workflowsSearchVisible) {
            workflows.searchVisibilityChanged(workflowsSearchVisible)
        }
        DisposableEffect(workflows) { onDispose { workflows.searchVisibilityChanged(false) } }
    }
    val workflowReturnFocus =
        rememberDirectoryReturnFocus(activeHubSearch.keyword, workflowRoute.scope)
    var workflowOpeningRow by
        rememberDirectoryOpeningRow(activeHubSearch.keyword, workflowRoute.scope)
    val connectorBrowseFilter =
        when {
            !workspaceSearchOpen -> null
            activeHubSearch.type == WorkspaceSearchType.Connectors ->
                if (connectorDirectory.connected) {
                    ConnectorBrowseFilter.of("", connectorDirectory.category)
                } else {
                    ConnectorBrowseFilter.of(activeHubSearch.keyword, connectorDirectory.category)
                }
            activeHubSearch.type == WorkspaceSearchType.All &&
                activeHubSearch.keyword.isNotEmpty() ->
                ConnectorBrowseFilter.of(activeHubSearch.keyword, null)
            else -> null
        }
    val connectorReturnFocus =
        rememberDirectoryReturnFocus(
            connectorDirectory.connected,
            connectorBrowseFilter?.keyword,
            connectorBrowseFilter?.category,
            activeHubSearch.keyword,
        )
    var connectorOpeningRow by
        rememberDirectoryOpeningRow(
            connectorDirectory.connected,
            connectorBrowseFilter?.keyword,
            connectorBrowseFilter?.category,
            activeHubSearch.keyword,
        )
    val artifactsFromAllSearch = workspaceSearchOpen && navigation.artifacts?.searchResultId != null
    val artifactsCatalogOpen = searchActive && activeHubSearch.type == WorkspaceSearchType.Artifacts
    val artifactsHubActive = artifactsCatalogOpen || (searchActive && hubSelectedArtifactId != null)
    val artifactVisibleQuery = ArtifactQuery(artifactPage.filter, activeHubSearch.keyword)
    val currentArtifactQuery by rememberUpdatedState(artifactVisibleQuery)
    ArtifactVisibilityLifecycle(artifacts)
    if (artifactsHubActive) {
        LaunchedEffect(artifacts, artifactsFromAllSearch) {
            artifacts?.setActive(
                true,
                currentArtifactQuery,
                showCatalog = !artifactsFromAllSearch,
            )
        }
        DisposableEffect(artifacts) { onDispose { artifacts?.setActive(false) } }
    }
    var previousHubKeyword by remember { mutableStateOf(activeHubSearch.keyword) }
    LaunchedEffect(activeHubSearch.keyword) {
        if (activeHubSearch.keyword != previousHubKeyword) {
            previousHubKeyword = activeHubSearch.keyword
            workflowDirectoryPosition.requestScrollToItem(0)
            connectorPosition.requestScrollToItem(0)
        }
    }
    var previousArtifactQuery by remember(artifactVisit) { mutableStateOf(artifactVisibleQuery) }
    LaunchedEffect(artifactsCatalogOpen, artifactsFromAllSearch, artifactVisibleQuery) {
        if (artifactsCatalogOpen && !artifactsFromAllSearch) {
            val changed = artifactVisibleQuery != previousArtifactQuery
            previousArtifactQuery = artifactVisibleQuery
            if (changed) {
                artifactReturnFocus.cancel()
                artifactPosition.requestScrollToItem(0)
                artifacts?.query(
                    artifactVisibleQuery,
                    debounce = artifactVisibleQuery.keyword.isNotEmpty(),
                )
            }
        }
    }
    val connectorsCatalogOpen =
        searchActive && activeHubSearch.type == WorkspaceSearchType.Connectors
    val connectorsAllSearchOpen =
        searchActive &&
            activeHubSearch.type == WorkspaceSearchType.All &&
            activeHubSearch.keyword.isNotEmpty()
    val connectorsHubOpen =
        searchActive &&
            (connectorsCatalogOpen || connectorsAllSearchOpen || hubSelectedConnectorSlug != null)
    val connectorsOpen = connectorsHubOpen || showingDirectConnector
    ConnectorVisibilityLifecycle(connectors, connectorsOpen)
    LaunchedEffect(connectors, connectorsOpen, connectorsCatalogOpen) {
        connectors?.setOpen(connectorsOpen, loadBrowse = connectorsCatalogOpen)
    }
    if (connectorsOpen) {
        DisposableEffect(connectors) { onDispose { connectors?.setOpen(false) } }
    }
    val selectedConnector = directConnectorSlug ?: hubSelectedConnectorSlug.takeIf { searchActive }
    val connectorNavigation =
        if (connectorsOpen) connectors?.uiState?.collectAsStateWithLifecycle() else null
    val connectorPermissionsOpen by
        remember(connectorNavigation, selectedConnector) {
            derivedStateOf(structuralEqualityPolicy()) {
                connectorNavigation?.value?.let {
                    it.slug == selectedConnector && it.permissionsOpen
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
                            ?.let { it.slug to it.permissionGrants.data?.rules }
                    }
                }
            permissionState?.let { rememberConnectorPermissionTime(it.second) }
        } else null
    LaunchedEffect(connectors, connectorsOpen, selectedConnector) {
        if (connectorsOpen) connectors?.select(selectedConnector)
    }
    val activeConnectorFilter = connectorBrowseFilter.takeIf { searchActive }
    LaunchedEffect(connectors, connectorsOpen, activeConnectorFilter) {
        if (connectorsOpen) connectors?.setFilter(activeConnectorFilter)
    }
    var enteredConnectorDirectory by remember(connectors) { mutableStateOf(false) }
    var enteredConnectorConnected by
        remember(connectors) {
            mutableStateOf(connectorDirectory.connected)
        }
    val connectorDirectoryVisible =
        connectorsCatalogOpen && (listWidth != null || hubSelectedConnectorSlug == null)
    LaunchedEffect(connectors, connectorDirectory.connected, connectorDirectoryVisible) {
        if (!connectorDirectoryVisible) {
            enteredConnectorDirectory = false
        } else if (
            !enteredConnectorDirectory || enteredConnectorConnected != connectorDirectory.connected
        ) {
            enteredConnectorDirectory = true
            enteredConnectorConnected = connectorDirectory.connected
            connectors?.enterDirectoryTab(connectorDirectory.connected)
        }
    }
    WorkspaceSearchLifecycleEffect(
        workspaceSearch,
        searchKeyword,
        activeHubSearch.type,
        searchArtifactsAvailable,
        visible = searchActive && !phoneHubDetailVisible,
    )
    // These destinations still belong to the workspace while Settings or a direct tool covers it.
    val resourcesId =
        thread?.id?.takeIf {
            chatArtifacts != null &&
                !hubShowingDirectoryDetail &&
                !managingChatConnectors &&
                navigation.chatResourcesId == it
        }
    val showingFind =
        !hubShowingDirectoryDetail &&
            !managingChatConnectors &&
            resourcesId == null &&
            findVisit?.let { it.target == null } == true
    val findVisible = workspaceActive && showingFind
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
                !hubShowingDirectoryDetail &&
                !managingChatConnectors &&
                resourcesId == null &&
                (listWidth != null || !workspaceSearchOpen)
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
    if (lostInMemoryArtifactPreview) {
        val savedFocus = navigation.chatArtifactFocusKey
        LaunchedEffect(navigation.chatArtifactLink, savedFocus) {
            val inlineFocus = savedFocus?.takeIf { it.startsWith("link/") }?.removePrefix("link/")
            if (inlineFocus != null) linkFocusKey = inlineFocus
            navigation =
                navigation.copy(
                    chatArtifactLink = null,
                    chatArtifactFocusKey = if (inlineFocus != null) null else savedFocus,
                )
        }
    }
    val showChatArtifactPane =
        workspaceActive && (inlineArtifactLink != null || resourcesId != null)
    if (chatArtifacts != null && !showChatArtifactPane) {
        LaunchedEffect(chatArtifacts) { chatArtifacts.previewStore.clearSaveResult() }
    }
    val draftPreviewVisit =
        activeWorkspaceDraftPreview(
            composer = composer,
            target = target,
            hasChat = thread != null || selection.awaitingCreatedChat,
            wide = listWidth != null,
            forYou = forYou,
            blocked =
                hubShowingDirectoryDetail ||
                    managingChatConnectors ||
                    resourcesId != null ||
                    inlineArtifactLink != null ||
                    showingFind ||
                    (listWidth == null && workspaceSearchOpen),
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
    LaunchedEffect(listOwner, activeChatId) {
        if (listOwner != null) codeReading.retainChat(activeChatId)
    }
    // A Back gesture from Settings or a direct tool can reveal the workspace's reader.
    val codeVisit =
        codeReading.visit?.takeIf {
            it.threadId == activeChatId &&
                thread != null &&
                !hubShowingDirectoryDetail &&
                !managingChatConnectors &&
                resourcesId == null &&
                !showingFind &&
                inlineArtifactLink == null &&
                draftPreviewVisit == null
        }
    val codeVisible = workspaceActive && codeVisit != null
    val expandedCode = listWidth != null && codeVisit?.expanded == true
    val paneCodeVisit = codeVisit.takeUnless { expandedCode }
    val showList =
        when {
            codeVisit != null -> listWidth != null && !codeVisit.expanded
            phoneHubDetailVisible -> false
            else -> listWidth != null || workspaceSearchOpen || target == WorkspaceTarget.List
        }
    val showChatList = workspaceActive && showList && !workspaceSearchOpen
    val linkedFrom = linkReturns.lastOrNull()
    val showWorkspaceBack =
        linkedFrom != null ||
            recoveryNewChatOrigin != null && target is WorkspaceTarget.NewChat ||
            artifactSource != null ||
            chatFromWorkflows ||
            target == WorkspaceTarget.ForYou ||
            navigation.forYouReturnThread == (target as? WorkspaceTarget.Chat)?.id &&
                navigation.forYouReturnThread != null ||
            listWidth == null && !workspaceSearchOpen && target != WorkspaceTarget.List
    val forYouVisible =
        target == WorkspaceTarget.ForYou &&
            settings == null &&
            inlineArtifactLink == null &&
            draftPreviewVisit == null &&
            (!searchActive ||
                (listWidth != null && !hubShowingDirectoryDetail && !managingChatConnectors)) &&
            !showingDirectWorkflow &&
            !showingDirectConnector &&
            artifactSource == null
    DisposableEffect(forYou, forYouVisible) {
        forYou?.visible(forYouVisible, forYouPositions.lastId)
        onDispose { if (forYouVisible) forYou?.visible(false) }
    }
    LaunchedEffect(selectedForYouCard) {
        selectedForYouCard?.let {
            forYouPositions.open(it)
            forYouEditorState.open(it)
        }
    }
    val listPositions =
        ChatListFilter.entries.map { filter -> key(filter) { rememberLazyListState() } }
    val listUndoFocus = remember(listOwner, showChatList) { DirectoryReturnFocus() }
    LaunchedEffect(showChatList, restoreForYouEntry) {
        if (showChatList && restoreForYouEntry) {
            listUndoFocus.returningFrom(ForYouRowKey, returnInputMode.inputMode)
            restoreForYouEntry = false
        }
    }
    val settingsPosition = rememberScrollState()
    val developerOptionsPosition = rememberScrollState()
    settingsVisibility(settings.takeUnless { showingDirectConnector || showingDirectWorkflow })
    val conversations = rememberConversationUiState()
    val copyFeedback = remember(chats) { ConversationCopyFeedback() }
    val conversationNavigationErrors =
        remember(chats) {
            mutableStateListOf<ConversationNavigationError>()
        }
    var unavailableTriggerLinks by
        remember(chats, workflows) {
            mutableStateOf(emptySet<ConversationLink>())
        }
    val searchPaneVisible =
        searchActive &&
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
    LaunchedEffect(chats, showChatList, searchPaneVisible) {
        listNavigationErrors.removeAll { if (it.inSearch) !searchPaneVisible else !showChatList }
    }
    DisposableEffect(chats, searchPaneVisible) {
        onDispose { if (searchPaneVisible) chats?.retireSearchDeleteFeedback() }
    }
    val scope = rememberCoroutineScope()
    val hasPendingNotification = pendingNotification != null
    val latestPendingNotification by rememberUpdatedState(pendingNotification)
    fun cancelNotificationRouting() {
        latestPendingNotification?.cancel()
    }
    val context = LocalContext.current
    val linkUnavailable = stringResource(R.string.conversation_link_unavailable)
    val browserUnavailable = stringResource(UiR.string.browser_unavailable)
    val mailAppUnavailable = stringResource(R.string.mail_app_unavailable)

    fun retireLinkPages(links: List<ConversationLinkReturn>) {
        for (link in links) {
            val source = link.navigation
            source.chatResourcesId?.let { id ->
                if (
                    navigation.chatResourcesId != id &&
                        linkReturns.none { it.navigation.chatResourcesId == id }
                ) {
                    resourcesPageState.removeState(resourcesPageKey(id))
                }
            }
            source.inlineArtifactPageKey()?.let { key ->
                if (
                    navigation.inlineArtifactPageKey() != key &&
                        linkReturns.none { it.navigation.inlineArtifactPageKey() == key }
                ) {
                    inlineArtifactPageState.removeState(key)
                }
            }
        }
    }

    fun clearConversationLinks() {
        recoveryNewChatOrigin = null
        conversationNavigationErrors.clear()
        chatDocumentReturn.clearPending()
        if (linkReturns.isNotEmpty()) {
            val retired = linkReturns
            linkReturns = emptyList()
            linkDepth = 0
            linkGeneration++
            retireLinkPages(retired)
        }
        linkPosition = null
        linkFocusKey = null
    }
    val missingChat = stringResource(R.string.history_missing)
    val historyFailed = stringResource(R.string.history_failed)
    val missingMessage = stringResource(R.string.chat_search_message_unavailable)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun openChatArtifact(link: String, focusKey: String?, visit: ArtifactPreviewVisit? = null) {
        cancelNotificationRouting()
        focus.clearFocus()
        keyboard?.hide()
        chatDocumentReturn.clearPending()
        chatArtifacts?.showArtifactVisit(visit)
        navigation = navigation.copy(chatArtifactLink = link, chatArtifactFocusKey = focusKey)
    }
    fun conversationArtifactActions(threadId: String): ChatArtifactActions? =
        chatArtifacts?.let { model ->
            ChatArtifactActions(
                open = { link, key -> openChatArtifact(link, key) },
                restoreKey = navigation.chatArtifactFocusKey,
                restored = {
                    navigation =
                        navigation.copy(
                            chatArtifactLink = null,
                            chatArtifactFocusKey = null,
                        )
                },
                images = model.inlineImages,
                threadId = threadId,
                openPreview = { visit, key -> openChatArtifact(visit.initialLink, key, visit) },
            )
        }
    val openComposerAttachment: ((ChatAttachmentReference) -> Unit)? =
        if (chatArtifacts == null) null
        else { attachment -> openChatArtifact(attachment.attachmentPreviewId(), null) }

    fun closeFind(returnToActions: Boolean = false) {
        val find = findVisit ?: return
        if (find.inputFocused) {
            focus.clearFocus()
            keyboard?.hide()
        }
        if (returnToActions) restoreConversationActionsFocus = find.restoreActionsFocus
        findHost.visit = null
    }

    val activeFind = findVisit
    if (activeFind != null && chats != null && target is WorkspaceTarget.Chat) {
        LaunchedEffect(chats.history, target.id, activeFind, findVisible) {
            chats.history.observe(target.id).first { state ->
                state.phase == HistoryPhase.Missing ||
                    (state.thread?.id == target.id &&
                        activeFind.hasLoadedMessages &&
                        state.transcript == null)
            }
            if (findHost.visit === activeFind) {
                if (findVisible) closeFind() else findHost.visit = null
            }
        }
    }

    val chatFilterFocus = remember { FocusRequester() }
    val settingsFocus = remember { FocusRequester() }
    val searchEntryFocus = remember { FocusRequester() }
    val draftHandoff = workflows?.draftHandoff?.collectAsStateWithLifecycle()?.value
    val handoffPending = draftHandoff != null
    var workflowDraftError by remember { mutableStateOf<WorkflowDraftError?>(null) }
    var searchEntryFocused by remember { mutableStateOf(false) }
    var restoreSearchFocus by remember { mutableStateOf(false) }
    var restoreSettingsFocus by remember { mutableStateOf(false) }
    var restoreModelAccountsFailureId by remember(chats, target) { mutableStateOf<String?>(null) }
    var pendingHubDiscard by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingPermissionExit by remember(connectors) { mutableStateOf<(() -> Unit)?>(null) }

    fun removeSavedArtifactPreview(id: String?) {
        if (id != null) artifactVisit.previews.removeState(id)
    }

    fun removeSavedWorkflowDetail(id: String?) {
        if (id != null && workflowChatReturns.none { it.route.id == id }) {
            workflowPageState.removeState("workflow:$id")
        }
    }

    fun retainWorkflowPage(id: String): Boolean =
        workflowRoute.id == id || workflowChatReturns.any { it.route.id == id }

    fun replaceWorkflowReturns(returns: List<WorkflowChatReturn>, depth: Int = 0) {
        val retired = workflowChatReturns
        workflowChatReturns = returns
        workflowReturnDepth = depth
        for (entry in retired) {
            val id = entry.route.id ?: continue
            if (!retainWorkflowPage(id)) workflowPageState.removeState("workflow:$id")
        }
    }

    fun clearArtifactSelection() {
        removeSavedArtifactPreview(navigation.artifacts?.searchResultId ?: artifactPage.selectedId)
        artifactPage.selectedId = null
        artifactPage.openingRow = null
        artifactPage.catalogOpening = null
        artifactPage.restoreSourceArtifactId = null
        hubChatReturn.clearPending()
        artifacts?.showArtifactVisit(null)
        artifacts?.select(null)
        if (navigation.artifacts != null) {
            navigation = navigation.copy(artifacts = null)
        }
    }

    fun clearConnectorSelection() {
        pendingPermissionExit = null
        connectorOpeningRow = null
        connectorDirectory.slug = null
        connectors?.select(null)
    }

    fun clearWorkflowDraftReturn(draftReturn: WorkflowDraftReturn?) {
        if (
            workflowRoute.mode == WorkflowsMode.Directory &&
                draftReturn?.restoreFocus == true &&
                workflowRoute.draftReturn == draftReturn
        ) {
            workflowRoute = workflowRoute.copy(draftReturn = null)
        }
    }

    fun cancelWorkflowDraftHandoff() {
        clearWorkflowDraftReturn(workflows?.cancelDraftHandoff()?.draftReturn)
    }

    fun clearHubWorkflowSelection() {
        cancelWorkflowDraftHandoff()
        workflowOpeningRow = null
        if (workflowRoute.mode == WorkflowsMode.Directory && workflowRoute.id != null) {
            removeSavedWorkflowDetail(workflowRoute.id)
            changeWorkflowRoute(
                workflowRoute.copy(
                    id = null,
                    tab = WorkflowTab.Instructions,
                    draftReturn = null,
                ),
            )
        }
    }

    fun clearHubDetails(
        keepWorkflow: Boolean = false,
        keepArtifact: Boolean = false,
        keepConnector: Boolean = false,
    ) {
        if (!keepWorkflow) clearHubWorkflowSelection()
        if (!keepArtifact) clearArtifactSelection()
        if (!keepConnector) clearConnectorSelection()
    }

    fun activeHubConnectorPermissions(): ConnectorUiState? =
        connectors?.uiState?.value?.takeIf {
            searchActive && selectedHubDetail == HubDetailKind.Connector && it.permissionsOpen
        }

    fun guardHubEdit(action: () -> Unit): Boolean {
        val currentConnector = activeHubConnectorPermissions()
        if (currentConnector?.permissionSave == ConnectorPermissionSave.Saving) return false
        if (currentConnector?.permissionSavePlan(Clock.System.now()) != null) {
            pendingPermissionExit = action
            return false
        }
        val current = workflows?.state?.value
        if (current?.writing == true) return false
        if (current?.editing?.draft?.changed == true) {
            pendingHubDiscard = action
            return false
        }
        if (current?.editing != null) workflows.edit(null)
        action()
        return true
    }

    fun closeResources(
        returnToActions: Boolean = false,
        returnToCard: Boolean = false,
        preservePage: Boolean = false,
    ) {
        composer?.closeDraftPreview(restoreFocus = false)
        if (navigation.chatArtifactLink != null) {
            val pageKey = navigation.inlineArtifactPageKey()
            val savedFocus = navigation.chatArtifactFocusKey.takeIf { returnToCard }
            val inlineLinkFocus =
                savedFocus?.takeIf { it.startsWith("link/") }?.removePrefix("link/")
            if (inlineLinkFocus != null) linkFocusKey = inlineLinkFocus
            navigation =
                navigation.copy(
                    chatArtifactLink = null,
                    chatArtifactFocusKey = if (inlineLinkFocus != null) null else savedFocus,
                )
            if (!preservePage) {
                chatDocumentReturn.clearPending()
                chatArtifacts?.showArtifactVisit(null)
                chatArtifacts?.select(null)
                if (
                    pageKey != null &&
                        linkReturns.none { it.navigation.inlineArtifactPageKey() == pageKey }
                ) {
                    inlineArtifactPageState.removeState(pageKey)
                }
            }
        }
        if (!returnToCard && navigation.chatArtifactFocusKey != null) {
            navigation = navigation.copy(chatArtifactFocusKey = null)
        }
        val resourcesThread = navigation.chatResourcesId ?: return
        if (!returnToActions) restoreConversationActionsFocus = false
        navigation = navigation.copy(chatResourcesId = null)
        if (!preservePage) {
            chatDocumentReturn.clearPending()
            chatArtifacts?.showArtifactVisit(null)
            chatArtifacts?.select(null)
            if (linkReturns.none { it.navigation.chatResourcesId == resourcesThread }) {
                resourcesPageState.removeState(resourcesPageKey(resourcesThread))
            }
        }
    }

    fun releaseSearchFocus() {
        focus.clearFocus()
        keyboard?.hide()
        focusSearch = false
    }

    fun resetHubWorkflowRoute() {
        if (workflowRoute.mode == WorkflowsMode.Directory) {
            removeSavedWorkflowDetail(workflowRoute.id)
            changeWorkflowRoute(WorkflowsRoute())
        }
    }

    fun resetHubTransientState(
        preserveArtifactPage: Boolean = false,
        artifactId: String? = navigation.artifacts?.searchResultId ?: artifactPage.selectedId,
    ) {
        cancelWorkflowDraftHandoff()
        pendingHubDiscard = null
        pendingPermissionExit = null
        previousArtifactQuery = ArtifactQuery()
        artifactRefreshAnnouncements.retain(emptyList())
        if (!preserveArtifactPage) {
            artifactVisit.reset(artifactId)
            hubChatReturn.clearPending()
        }
        artifacts?.showArtifactVisit(null)
        artifacts?.select(null)
        connectorOpeningRow = null
        connectorReturnFocus.cancel()
        connectorPosition.requestScrollToItem(0)
        connectorDirectory.reset()
        connectors?.select(null)
        workflowOpeningRow = null
        workflowReturnFocus.cancel()
        workflowDirectoryPosition.requestScrollToItem(0)
        workflowDraftError = null
        resetHubWorkflowRoute()
    }

    fun closeSearchNow() {
        cancelNotificationRouting()
        releaseSearchFocus()
        val artifactId = navigation.artifacts?.searchResultId ?: artifactPage.selectedId
        resetHubTransientState(artifactId = artifactId)
        searchHost.reset()
        if (managingChatConnectors) {
            chatConnectorVisit = null
            hubArtifacts.takeConnectorSource()?.let { source ->
                navigation = source
                artifacts?.previewStore?.finishSourceDetour(restore = true)
            }
        } else {
            restoreSearchFocus = true
            navigation = navigation.copy(search = SearchRoute.Closed, artifacts = null)
        }
    }

    fun closeSearch() {
        guardHubEdit { closeSearchNow() }
    }

    fun closeCodeReader() {
        cancelNotificationRouting()
        codeReading.close()
        if (listWidth == null && searchActive) {
            releaseSearchFocus()
            navigation = navigation.copy(search = SearchRoute.ReturnOnBack)
        }
    }

    fun openSearch() {
        cancelNotificationRouting()
        closeResources()
        if (artifactSource != null) {
            linkPosition = null
            clearArtifactSelection()
        }
        restoreSearchFocus = searchEntryFocused
        focus.clearFocus()
        restoreModelAccountsFailureId = null
        resetHubTransientState()
        workspaceSearchHost.reset()
        focusSearch = true
        navigation =
            navigation.copy(
                target = target,
                settings = null,
                settingsReturnDirectly = false,
                search = SearchRoute.Open,
                artifacts = null,
            )
    }

    fun openWorkflows(
        id: String,
        tab: WorkflowTab = WorkflowTab.Instructions,
        sourceRow: String? = null,
        triggerSource: ConversationLinkSource? = null,
    ) {
        cancelNotificationRouting()
        focus.clearFocus()
        keyboard?.hide()
        if (
            (triggerSource != null || sourceRow != null) && workflowRoute.mode == WorkflowsMode.Chat
        ) {
            replaceWorkflowReturns(
                (workflowChatReturns + WorkflowChatReturn(workflowOrigin, workflowRoute)).takeLast(
                    16,
                ),
                workflowReturnDepth + 1,
            )
        } else {
            replaceWorkflowReturns(emptyList())
        }
        workflowOrigin = navigation
        workflowDraftError = null
        if (id != workflowRoute.id) removeSavedWorkflowDetail(workflowRoute.id)
        changeWorkflowRoute(
            WorkflowsRoute(
                mode = WorkflowsMode.Directory,
                id = id,
                tab = tab,
                sourceReturnRow = sourceRow,
                triggerSource = triggerSource,
            ),
        )
    }

    fun finishWorkflowArtifactSource(restore: Boolean) {
        val selectedId = navigation.artifacts?.searchResultId ?: artifactPage.selectedId
        if (hubArtifacts.finishWorkflowDraft(selectedId, restore)) {
            artifacts?.previewStore?.finishSourceDetour(restore)
        }
    }

    fun replaceHubWorkflowOrigin() {
        finishWorkflowArtifactSource(restore = false)
        replaceWorkflowReturns(emptyList())
        workflowOrigin = navigation
    }

    fun closeWorkflows(restoreSource: Boolean = true) {
        cancelWorkflowDraftHandoff()
        workflowConnectionReturn = null
        val closedId = workflowRoute.id
        val previous = workflowChatReturns.lastOrNull().takeIf { restoreSource }
        if (restoreSource) {
            workflowRoute.triggerSource?.let {
                linkPosition = ConversationLinkPosition(source = it)
                linkFocusKey = it.key
            }
            if (navigation.chatResourcesId != null)
                workflowRoute.sourceReturnRow?.let { linkFocusKey = it }
        }
        val returns = if (previous == null) emptyList() else workflowChatReturns.dropLast(1)
        if (previous != null) workflowOrigin = previous.origin
        changeWorkflowRoute(previous?.route ?: WorkflowsRoute())
        replaceWorkflowReturns(
            returns,
            if (returns.isEmpty()) 0 else (workflowReturnDepth - 1).coerceAtLeast(0),
        )
        if (closedId != workflowRoute.id) removeSavedWorkflowDetail(closedId)
        if (!restoreSource) finishWorkflowArtifactSource(restore = false)
    }

    fun leaveWorkflowChat() {
        if (chatFromWorkflows) closeWorkflows(restoreSource = false)
    }

    fun workflowReturnRoute(): WorkflowsRoute {
        val draftReturn = workflowRoute.draftReturn
        val showDirectory = draftReturn?.action == WorkflowDraftAction.Create && listWidth == null
        return workflowRoute.copy(
            mode = WorkflowsMode.Directory,
            id = workflowRoute.id.takeUnless { showDirectory },
            tab = if (showDirectory) WorkflowTab.Instructions else workflowRoute.tab,
            draftReturn = draftReturn?.takeIf { it.restoreFocus },
        )
    }

    fun returnToWorkflows() {
        clearConversationLinks()
        composer?.closeDraftPreview(restoreFocus = false)
        if (workflowOrigin.artifacts?.sourceId != null) {
            finishWorkflowArtifactSource(restore = true)
        }
        navigation = workflowOrigin
        changeWorkflowRoute(workflowReturnRoute())
    }

    fun openSearchArtifact(searchResultId: String, visit: ArtifactPreviewVisit? = null) {
        cancelNotificationRouting()
        closeResources()
        val previousId = navigation.artifacts?.searchResultId ?: artifactPage.selectedId
        if (searchResultId != previousId) {
            removeSavedArtifactPreview(previousId)
        }
        clearHubDetails(keepArtifact = true)
        releaseSearchFocus()
        artifactPage.restoreSourceArtifactId = null
        hubChatReturn.clearPending()
        artifacts?.showArtifactVisit(visit)
        val searchEntry = visit?.entries?.getOrNull(visit.selectedIndex)
        navigation =
            navigation.copy(
                artifacts =
                    ArtifactsDestination(
                        searchResultId = searchResultId,
                        searchResultMode = searchEntry?.previewMode ?: ArtifactPreviewMode.Standard,
                    ),
            )
    }

    fun closeHubArtifactDetail() {
        focus.clearFocus()
        keyboard?.hide()
        if (navigation.artifacts?.searchResultId != null) {
            clearArtifactSelection()
            return
        }
        val current = artifactPage.selectedId ?: return
        val gallery = artifacts?.previewVisit?.takeIf { it.initialLink == current }
        val denied = gallery?.edge == ArtifactPreviewEdge.Denied
        val openingQuery =
            (gallery?.query ?: artifactPage.catalogOpening?.query).takeUnless {
                denied
            }
        openingQuery?.let {
            previousArtifactQuery = it
            artifactPage.filter = it.filter
            if (activeHubSearch.keyword != it.keyword) {
                activeHubSearch.restoreQuery(it.keyword)
            }
            artifacts?.query(it, debounce = false)
        }
        artifactReturnFocus.returningFrom(
            current,
            returnInputMode.inputMode,
            keyboardOnly = false,
            previousIndex = artifactPage.openingRow?.index,
            rowOffset = artifactPage.openingRow?.offset.takeUnless { denied },
        )
        clearArtifactSelection()
    }

    fun closeHubWorkflowDetail() {
        focus.clearFocus()
        keyboard?.hide()
        val id = workflowRoute.id
        if (id != null && !handoffPending) {
            if (activeHubSearch.type == WorkspaceSearchType.Workflows) {
                workflowReturnFocus.returningFrom(
                    id,
                    returnInputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = workflowOpeningRow?.index,
                    rowOffset = workflowOpeningRow?.offset,
                )
            }
            workflowOpeningRow = null
            removeSavedWorkflowDetail(id)
            changeWorkflowRoute(
                workflowRoute.copy(
                    mode = WorkflowsMode.Directory,
                    id = null,
                    tab = WorkflowTab.Instructions,
                    draftReturn = null,
                ),
            )
        } else {
            closeSearch()
        }
    }

    fun closeHubConnectorDetail() {
        focus.clearFocus()
        keyboard?.hide()
        val slug = connectorDirectory.slug
        if (slug != null) {
            if (activeHubSearch.type == WorkspaceSearchType.Connectors) {
                connectorReturnFocus.returningFrom(
                    "connector-$slug",
                    returnInputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = connectorOpeningRow?.index,
                    rowOffset = connectorOpeningRow?.offset,
                )
                if (listWidth == null) {
                    enteredConnectorDirectory = true
                    enteredConnectorConnected = connectorDirectory.connected
                    connectors?.enterDirectoryTab(connectorDirectory.connected)
                }
            }
            clearConnectorSelection()
        } else {
            closeSearch()
        }
    }

    fun returnSearchRoute() =
        when (navigation.search) {
            SearchRoute.Open,
            SearchRoute.OpenBeforeLink -> SearchRoute.Open
            SearchRoute.ReturnOnBack ->
                if (listWidth == null) SearchRoute.Open else SearchRoute.Closed
            SearchRoute.Closed -> SearchRoute.Closed
        }

    fun resetSearchOnExit(next: SearchRoute) {
        if (next != SearchRoute.Closed) return
        // A workflow draft can still return to Search even when the chat has no search route.
        if (workflowRoute.mode == WorkflowsMode.Chat && workflowOrigin.search.isOpen) return
        if (navigation.search != SearchRoute.Closed || chatFromWorkflows)
            workspaceSearchHost.reset()
    }

    fun returnToList() {
        clearConversationLinks()
        closeResources()
        val search = returnSearchRoute()
        resetSearchOnExit(search)
        navigation =
            navigation.copy(
                target = WorkspaceTarget.List,
                search = search,
                searchMessageAnchor = null,
                forYouReturnThread = null,
            )
    }

    val visibleThread = thread?.takeIf {
        settings == null &&
            !showingDirectWorkflow &&
            !showingDirectConnector &&
            !hubShowingDirectoryDetail &&
            !managingChatConnectors &&
            (!searchActive || listWidth != null)
    }
    LaunchedEffect(workspaceSearch, visibleThread?.id, visibleThread?.archived) {
        if (visibleThread != null) workspaceSearch?.opened(visibleThread)
    }

    var confirmingProjectDelete by remember(chats) { mutableStateOf<String?>(null) }
    val renameEditor = namePresentation?.editor
    val projectCreationEditor = namePresentation?.projectCreation
    val renameFocus = namePresentation?.focusReturn
    fun finishRenameFocus(request: WorkspaceRenameTarget) {
        namePresentation?.finishFocus(request)
    }

    var composerOverlayDismiss by remember { mutableIntStateOf(0) }
    LaunchedEffect(composerOverlayDismiss) {
        if (composerOverlayDismiss > 0) {
            withFrameNanos {}
            composerOverlayDismiss = 0
        }
    }

    fun leaveConnectorHubSource(keepCurrentArtifact: Boolean = false) {
        if (
            hubArtifacts.abandonConnectorSource(
                navigation.artifacts?.searchResultId ?: artifactPage.selectedId,
                keepCurrentVisit = keepCurrentArtifact,
            )
        ) {
            artifacts?.previewStore?.finishSourceDetour(restore = false)
        }
    }

    fun promoteManageConnectorsToOpenSearch(
        adoptSearch: Boolean = true,
        keepCurrentArtifact: Boolean = false,
    ): Boolean {
        val visit = chatConnectorVisit?.takeIf { it.slug == null } ?: return false
        leaveConnectorHubSource(keepCurrentArtifact)
        if (adoptSearch) hubArtifacts.active.search.visit.adoptFrom(manageConnectorsSearch.visit)
        chatConnectorVisit = null
        manageConnectorsSearch.reset()
        dismissComposerOptionsFor(visit.composerKey)
        return true
    }

    fun openConversation(
        threadId: String,
        destination: WorkspaceTarget,
        fromSearch: Boolean,
        fromLink: Boolean = false,
        searchMessageAnchor: SearchMessageAnchor? = null,
        keepAttachmentVisit: Boolean = false,
    ) {
        cancelNotificationRouting()
        if (!fromLink) clearConversationLinks()
        if (!keepAttachmentVisit) closeResources(preservePage = fromLink)
        val leavingArtifactSource = artifactSource != null && !fromLink
        if (leavingArtifactSource) {
            resetHubTransientState()
            clearArtifactSelection()
        }
        val search =
            when {
                fromLink && navigation.search.isOpen -> SearchRoute.OpenBeforeLink
                fromLink -> navigation.search
                fromSearch && listWidth == null -> SearchRoute.ReturnOnBack
                !fromSearch && !leavingArtifactSource && navigation.search.isOpen ->
                    SearchRoute.Open
                !fromSearch && !leavingArtifactSource && listWidth == null -> navigation.search
                else -> SearchRoute.Closed
            }
        if (fromSearch) {
            clearHubDetails()
            if (
                !promoteManageConnectorsToOpenSearch(
                    adoptSearch = search != SearchRoute.Closed,
                ) && chatConnectorVisit != null
            ) {
                dismissComposerOptionsFor(chatConnectorVisit?.composerKey)
                chatConnectorVisit = null
                manageConnectorsSearch.reset()
            }
        }
        if (fromSearch) releaseSearchFocus()
        closeFind()
        resetSearchOnExit(search)
        conversations.open(threadId)
        if (destination is WorkspaceTarget.NewChat) {
            conversations.open(ComposerTarget(projectId = destination.projectId).key)
        }
        restoreModelAccountsFailureId = null
        navigation =
            navigation.copy(
                target = destination,
                settings = null,
                settingsReturnDirectly = false,
                search = search,
                artifacts = navigation.artifacts.takeUnless { fromLink },
                searchMessageAnchor = searchMessageAnchor,
                forYouReturnThread = null,
            )
    }

    fun openChat(
        chat: ConfirmedChat,
        fromSearch: Boolean = false,
        fromLink: Boolean = false,
        keepAttachmentVisit: Boolean = false,
        refreshIfSame: Boolean = false,
    ) {
        val activeChats = listOwner ?: return
        val pending = composer?.uiState?.value?.pendingNewChat(chat.id).takeIf { chats != null }
        val destination =
            if (pending == null) WorkspaceTarget.Chat(chat.id)
            else WorkspaceTarget.NewChat(pending.projectId)
        openConversation(
            chat.id,
            destination,
            fromSearch,
            fromLink,
            keepAttachmentVisit = keepAttachmentVisit,
        )
        if (chats != null && pending == null) composer?.acknowledge(chat.id)
        activeChats.history.open(chat, refreshIfSame = refreshIfSame)
    }

    fun returnFromLink(chatUnavailable: Boolean = false): Boolean {
        val sourceIndex = linkReturns.lastIndex
        val source = linkReturns[sourceIndex]
        linkReturns = linkReturns.dropLast(1)
        linkDepth = if (linkReturns.isEmpty()) 0 else (linkDepth - 1).coerceAtLeast(0)
        closeFind()
        closeResources()
        linkPosition =
            ConversationLinkPosition(source = source.source).takeUnless { source.fromPreview }
        linkFocusKey = source.source.key.takeUnless { source.fromPreview }
        val returnedToDocument =
            if (source.fromPreview) {
                val preview = source.preview
                if (preview != null) chatArtifacts?.showArtifactVisit(preview)
                val fallbackArtifactId =
                    preview?.let { it.entries.getOrNull(it.selectedIndex)?.source }
                        ?: source.navigation.chatArtifactLink
                chatDocumentReturn.completeReturn(
                    origin = source.documentOrigin,
                    chatUnavailable = chatUnavailable,
                    fallbackArtifactId = fallbackArtifactId,
                )
            } else false
        val search =
            if (navigation.search == SearchRoute.OpenBeforeLink) source.navigation.search
            else navigation.search
        navigation =
            source.navigation.copy(
                settings = navigation.settings,
                settingsReturnDirectly = navigation.settingsReturnDirectly,
                search = search,
            )
        threads.visibleChat(source.threadId)?.let { chats?.history?.open(it) }
        return returnedToDocument
    }

    LaunchedEffect(forYou, forYouChat, forYouVisible) {
        val requestedChat = forYouChat
        if (forYou != null && requestedChat != null && forYouVisible) {
            forYou.takeOpenChat(requestedChat)
            val destination = threads.visibleChat(requestedChat)
            if (destination != null) {
                openChat(destination)
                navigation = navigation.copy(forYouReturnThread = destination.id)
            } else forYou.chatUnavailable()
        }
    }

    fun showConversationNavigationError(threadId: String, message: String) {
        conversationNavigationErrors.add(ConversationNavigationError(threadId, message))
    }

    fun reportBrowserUnavailable(threadId: String) {
        showConversationNavigationError(threadId, browserUnavailable)
    }

    fun openConversationWebLink(url: String, threadId: String?) {
        if (!openWebLink(context, url) && threadId != null) {
            reportBrowserUnavailable(threadId)
        }
    }

    fun returnFromUnavailableLink(source: ConversationLinkReturn, confirmed: Boolean = false) {
        if (linkReturns.lastOrNull() !== source) return
        val destination = linkPosition?.destination
        val threadId = (navigation.target as? WorkspaceTarget.Chat)?.id
        if (
            confirmed &&
                triggerFocusMessage(source.source.key) != null &&
                destination != null &&
                threadId != null
        )
            unavailableTriggerLinks +=
                ConversationLink.Chat(
                    threadId,
                    MessageLinkAnchor(destination.id, destination.isRun),
                )
        val returnedToDocument = returnFromLink(chatUnavailable = source.fromPreview)
        if (source.fromPreview && returnedToDocument) {
            return
        }
        showConversationNavigationError(source.threadId, linkUnavailable)
    }

    fun openMessageLink(
        link: ConversationLink,
        source: ConversationLinkSource,
        fromArtifact: Boolean = false,
        documentOrigin: ArtifactDocumentChatOrigin? = null,
    ) {
        when (link) {
            is ConversationLink.Mail -> {
                val threadId = (target as? WorkspaceTarget.Chat)?.id
                if (!openMailLink(context, link.uri) && threadId != null) {
                    showConversationNavigationError(threadId, mailAppUnavailable)
                }
            }
            is ConversationLink.Workflow -> {
                val current = thread ?: return
                if (
                    link in unavailableTriggerLinks || !workflows?.state?.value.allowsTriggerLinks
                ) {
                    showConversationNavigationError(current.id, linkUnavailable)
                    return
                }
                linkFocusKey = null
                openWorkflows(link.workflowId, WorkflowTab.Automations, triggerSource = source)
            }
            is ConversationLink.Web -> {
                val artifactLink =
                    if (
                        !fromArtifact &&
                            navigation.chatResourcesId == null &&
                            triggerFocusMessage(source.key) == null
                    ) {
                        chatArtifacts?.parseArtifactLink(link)
                    } else null
                if (artifactLink != null) {
                    openChatArtifact(artifactLink, "link/${source.key}")
                } else {
                    openConversationWebLink(
                        link.url.toString(),
                        (target as? WorkspaceTarget.Chat)?.id,
                    )
                }
            }
            is ConversationLink.Chat -> {
                val current = thread ?: return
                val destination = threads.visibleChat(link.threadId)
                if (destination == null) {
                    showConversationNavigationError(current.id, linkUnavailable)
                    return
                }
                if (destination.id == current.id && link.anchor == null && !fromArtifact) return
                val preview = chatArtifacts?.previewVisit.takeIf { fromArtifact }
                val entry =
                    ConversationLinkReturn(
                        navigation,
                        current.id,
                        source,
                        fromArtifact,
                        preview,
                        documentOrigin = documentOrigin.takeIf { fromArtifact },
                    )
                val next = linkReturns + entry
                val retired = next.dropLast(16)
                val kept = next.takeLast(16)
                linkReturns = kept
                linkDepth++
                if (fromArtifact) chatDocumentReturn.clearPending()
                retireLinkPages(retired)
                linkPosition =
                    ConversationLinkPosition(
                        destination =
                            link.anchor?.let { ConversationFindTarget(it.id, null, it.isRun) },
                    )
                linkFocusKey = null
                focus.clearFocus()
                keyboard?.hide()
                openChat(destination, fromLink = true)
            }
        }
    }

    fun showArtifactSource(request: ArtifactChatSourceRequest) {
        cancelNotificationRouting()
        openMessageLink(
            request.chat,
            ConversationLinkSource("", null),
            fromArtifact = true,
            documentOrigin = request.origin,
        )
    }

    fun openSearchMessage(hit: SearchMessageHit) {
        val activeChats = chats ?: return
        val result =
            activeChats.uiState.value.threads.firstOrNull {
                it.id == hit.threadId && it.hidden != true
            } ?: return
        leaveWorkflowChat()
        openConversation(
            result.id,
            WorkspaceTarget.Chat(result.id),
            fromSearch = true,
            searchMessageAnchor = SearchMessageAnchor(hit.seqId, hit.sourceRange),
        )
        composer?.acknowledge(result.id)
        activeChats.history.open(result)
    }

    fun openProvisionalChat(chat: ProvisionalChat) {
        leaveWorkflowChat()
        val entry =
            composer?.uiState?.value?.journal?.entries?.entries?.firstOrNull {
                it.key.startsWith("new:") && it.value.createdThreadId == chat.threadId
            }
        val pending = composer?.uiState?.value?.pendingNewChat(chat.threadId)
        val destination =
            when {
                pending != null -> WorkspaceTarget.NewChat(pending.projectId)
                entry != null ->
                    WorkspaceTarget.NewChat(entry.key.removePrefix("new:").ifEmpty { null })
                else -> WorkspaceTarget.Chat(chat.threadId)
            }
        openConversation(chat.threadId, destination, fromSearch = false)
    }

    fun startNewChat(projectId: String?, resetDestination: Boolean = true) {
        val activeComposer = composer ?: return
        cancelNotificationRouting()
        leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        val leavingArtifactSource = artifactSource != null
        if (leavingArtifactSource) {
            resetHubTransientState()
            clearArtifactSelection()
        }
        if (resetDestination) activeComposer.beginNew(projectId)
        conversations.open(ComposerTarget(projectId = projectId).key)
        val search =
            if (!leavingArtifactSource && navigation.search.isOpen) SearchRoute.Open
            else SearchRoute.Closed
        resetSearchOnExit(search)
        navigation =
            navigation.copy(
                target = WorkspaceTarget.NewChat(projectId),
                search = search,
                searchMessageAnchor = null,
            )
    }

    var moveTarget by remember(chats) { mutableStateOf<ChatMoveTarget?>(null) }
    var shareEpoch by remember { mutableIntStateOf(0) }
    var restoreShareFocus by rememberConversationShareFocus((target as? WorkspaceTarget.Chat)?.id)
    fun dismissOverlaysForDeepLink() {
        deepLinkEpoch++
        dismissHostOverlays()
        if (workflowRoute.mode != WorkflowsMode.Closed) {
            closeWorkflows(restoreSource = false)
        }
        resetHubTransientState()
        val shareOriginComposerKey =
            chatConnectorVisit?.composerKey
                ?: (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" }
                ?: (target as? WorkspaceTarget.NewChat)?.let {
                    ComposerTarget(projectId = it.projectId).key
                }
                ?: ComposerTarget().key.takeIf {
                    listWidth != null && target == WorkspaceTarget.List
                }
        dismissComposerOptionsFor(shareOriginComposerKey)
        leaveConnectorHubSource()
        chatConnectorVisit = null
        connectorPermissionsReturnKey = null
        workflowConnectorVisit = null
        workflowConnectionReturn = null
        connectors?.select(null)
        clearConversationLinks()
        closeResources()
        closeFind()
        codeReading.close()
        confirmingProjectDelete = null
        moveTarget = null
        renameEditor?.let { namePresentation.dismiss(it) }
        projectCreationEditor?.let { editor ->
            namePresentation.dismissProjectCreation(editor, chats)
        }
        focusSearch = false
        workspaceSearchHost.reset()
        manageConnectorsSearch.reset()
        restoreModelAccountsFailureId = null
        restoreForYouEntry = false
        restoreConversationActionsFocus = false
        restoreShareFocus = false
        chats?.let { owner -> owner.shareVisit.value?.let(owner::closeConversationShare) }
        restoreSearchFocus = false
        restoreSettingsFocus = false
        focus.clearFocus()
        keyboard?.hide()
        composer?.closeDraftPreview(restoreFocus = false)
        composer?.replyFork?.let(composer::closeFork)
        shareEpoch++
        composerOverlayDismiss++
        navigation =
            navigation.copy(
                settings = null,
                settingsReturnDirectly = false,
                search = SearchRoute.Closed,
                artifacts = null,
                chatResourcesId = null,
                chatArtifactLink = null,
                chatArtifactFocusKey = null,
                searchMessageAnchor = null,
                forYouReturnThread = null,
            )
    }

    LaunchedEffect(incomingShare?.id, composer) {
        val share = incomingShare ?: return@LaunchedEffect
        val activeComposer = composer ?: return@LaunchedEffect
        activeComposer.uiState.first { it.canReceiveShare }
        val consumed = consumeIncomingShare(share.id) ?: return@LaunchedEffect
        cancelNotificationRouting()
        dismissOverlaysForDeepLink()
        activeComposer.receiveShare(consumed.text, consumed.uris)
        conversations.open(ComposerTarget().key)
        navigation = navigation.copy(target = WorkspaceTarget.NewChat(null))
    }

    fun currentNotificationRouteOrigin() =
        NotificationRouteOrigin(
            navigation = navigation,
            workflowMode = workflowRoute.mode,
            chatConnectorVisit = chatConnectorVisit,
            workflowConnectorVisit = workflowConnectorVisit,
            findVisit = findHost.visit,
            codeVisit = codeReading.visit,
            draftPreviewVisit = composer?.draftPreviewVisit,
        )

    LaunchedEffect(pendingNotification?.destination?.id, chats) {
        val tap = pendingNotification ?: return@LaunchedEffect
        val activeChats = chats ?: return@LaunchedEffect
        dismissOverlaysForDeepLink()
        val origin = currentNotificationRouteOrigin()
        val resolved = coroutineScope {
            val watchNavigation = launch {
                snapshotFlow { currentNotificationRouteOrigin() }.first { it != origin }
                tap.cancel()
            }
            try {
                activeChats.resolveThread(tap.destination.threadId)
            } finally {
                watchNavigation.cancel()
            }
        }
        // Keep the tap in the process inbox across recreation until its owner can finish routing.
        if (currentNotificationRouteOrigin() != origin) {
            tap.cancel()
            return@LaunchedEffect
        }
        val consumed = tap.consume() ?: return@LaunchedEffect
        deepLinkEpoch++
        dismissHostOverlays()
        when (resolved) {
            is ThreadResolution.Found -> {
                openChat(resolved.chat, refreshIfSame = true)
                linkPosition =
                    ConversationLinkPosition(
                        destination = ConversationFindTarget(consumed.runId, null, isRun = true),
                    )
            }
            ThreadResolution.Missing,
            ThreadResolution.ReadFailed -> {
                navigation = navigation.copy(target = WorkspaceTarget.List)
                val message =
                    if (resolved == ThreadResolution.Missing) missingChat else historyFailed
                listNavigationErrors.add(ListNavigationError(false, FeedbackReceipt(message)))
            }
        }
    }

    fun workflowDraft(
        prefix: String,
        workflowId: String? = null,
        draftReturn: WorkflowDraftReturn? = null,
    ) {
        val activeComposer = composer ?: return
        val activeWorkflows = workflows ?: return
        if (!workspaceReady) return
        val useOriginTab =
            workflowRoute.tab.takeIf { draftReturn?.action == WorkflowDraftAction.Use }
        val promoteManageConnectors = managingChatConnectors
        val originNavigation =
            if (promoteManageConnectors) navigation.copy(search = SearchRoute.Open) else navigation
        val started =
            activeWorkflows.startDraftHandoff(
                workflowId,
                originNavigation,
                useOriginTab,
                promoteManageConnectors,
                draftReturn,
            ) {
                activeComposer.prefillNew(prefix)
            }
        if (!started) return
        cancelNotificationRouting()
        if (draftReturn?.restoreFocus == true)
            workflowRoute = workflowRoute.copy(draftReturn = draftReturn)
        workflowDraftError = null
    }

    LaunchedEffect(workflows, workspaceReady, draftHandoff?.requestId, draftHandoff?.outcome) {
        if (!workspaceReady || draftHandoff == null) return@LaunchedEffect
        val result = workflows.consumeDraftHandoff(draftHandoff.requestId) ?: return@LaunchedEffect
        if (result.outcome == WorkflowDraftOutcome.Failed) {
            workflowDraftError =
                WorkflowDraftError(result.workflowId, R.string.workflow_draft_unavailable)
            clearWorkflowDraftReturn(result.draftReturn)
            return@LaunchedEffect
        }
        if (result.promoteManageConnectors) promoteManageConnectorsToOpenSearch()
        if (chatFromWorkflows) {
            finishWorkflowArtifactSource(restore = false)
            replaceWorkflowReturns(emptyList())
        }
        result.originNavigation.artifacts
            ?.takeIf { it.sourceId != null }
            ?.let { source ->
                (source.searchResultId ?: artifactPage.selectedId)?.let { id ->
                    artifacts?.previewStore?.retainSourcePreview()
                    hubArtifacts.suspendForWorkflowDraft(id)
                    artifacts?.showArtifactVisit(null)
                }
            }
        clearConversationLinks()
        composer?.closeDraftPreview(restoreFocus = false)
        focus.clearFocus()
        keyboard?.hide()
        conversations.open(ComposerTarget().key)
        workflowOrigin = result.originNavigation
        restoreModelAccountsFailureId = null
        navigation =
            navigation.copy(
                target = WorkspaceTarget.NewChat(null),
                settings = null,
                settingsReturnDirectly = false,
                search = SearchRoute.Closed,
                artifacts = null,
                searchMessageAnchor = null,
            )
        changeWorkflowRoute(
            workflowRoute.copy(
                mode = WorkflowsMode.Chat,
                tab = result.useOriginTab ?: workflowRoute.tab,
                draftReturn = result.draftReturn,
            ),
        )
    }

    val awaitingCreatedChat = selection.awaitingCreatedChat
    val pendingNewChat by
        remember(composerInput, target) {
            derivedStateOf(structuralEqualityPolicy()) {
                (target as? WorkspaceTarget.Chat)?.let {
                    composerInput?.value?.pendingNewChat(it.id)
                }
            }
        }
    fun returnFromArtifactSource(chatUnavailable: Boolean = false) {
        linkPosition = null
        closeResources()
        closeFind()
        codeReading.close()
        hubChatReturn.completeReturn(
            origin = navigation.artifacts?.documentOrigin,
            chatUnavailable = chatUnavailable,
            fallbackArtifactId = navigation.artifacts?.searchResultId ?: artifactPage.selectedId,
        )
        navigation =
            navigation.copy(
                artifacts =
                    navigation.artifacts
                        ?.takeIf { it.searchResultId != null }
                        ?.copy(sourceId = null, documentOrigin = null),
            )
    }

    fun returnFromUnavailableDocumentLink(sourceId: String) {
        if (artifactSource != sourceId) return
        returnFromArtifactSource(chatUnavailable = true)
    }

    LaunchedEffect(
        target,
        selection,
        listWidth,
        pendingNewChat,
        showingDirectWorkflow,
        hubShowingDirectoryDetail,
        linkedFrom,
        hasPendingNotification,
    ) {
        if (hasPendingNotification) return@LaunchedEffect
        if (
            target is WorkspaceTarget.Chat && !showingDirectWorkflow && !hubShowingDirectoryDetail
        ) {
            val pending = pendingNewChat
            if (artifactSource != null) {
                if (thread != null) listOwner?.history?.open(thread)
                else if (selection.missingFromReadyList) {
                    returnFromArtifactSource(chatUnavailable = true)
                }
            } else if (pending != null && navigation.target == target) {
                conversations.open(pending.key)
                navigation = navigation.copy(target = WorkspaceTarget.NewChat(pending.projectId))
            } else if (thread != null) listOwner?.history?.open(thread)
            else if (
                !awaitingCreatedChat &&
                    selection.missingFromReadyList &&
                    navigation.target == target
            ) {
                if (linkedFrom != null) returnFromUnavailableLink(linkedFrom)
                else if (chatFromWorkflows) returnToWorkflows()
                else if (navigation.forYouReturnThread == target.id)
                    navigation =
                        navigation.copy(target = WorkspaceTarget.ForYou, forYouReturnThread = null)
                else {
                    returnToList()
                    listNavigationErrors.add(
                        ListNavigationError(navigation.search.isOpen, FeedbackReceipt(missingChat)),
                    )
                }
            }
        }
    }
    val newChat = target as? WorkspaceTarget.NewChat
    val wideWelcome = listWidth != null && target == WorkspaceTarget.List && composer != null
    fun draftTarget(destination: WorkspaceTarget): ComposerTarget? =
        when (destination) {
            is WorkspaceTarget.NewChat -> ComposerTarget(projectId = destination.projectId)
            WorkspaceTarget.List ->
                if (listWidth != null && composer != null) ComposerTarget() else null
            else -> null
        }
    val newTarget = draftTarget(target)
    val activeComposerKey =
        (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" } ?: newTarget?.key
    var openModelDirectly by remember(chats, activeComposerKey) { mutableStateOf(false) }
    LaunchedEffect(activeComposerKey) {
        if (connectorPermissionsReturnKey != activeComposerKey) {
            connectorPermissionsReturnKey = null
        }
    }
    LaunchedEffect(chatConnectorVisit, activeComposerKey, workspaceReady) {
        val visit = chatConnectorVisit
        if (workspaceReady && visit != null && visit.composerKey != activeComposerKey) {
            if (!connectorsHubOpen && workflowConnectorVisit == null) connectors?.select(null)
            dismissComposerOptionsFor(visit.composerKey)
            leaveConnectorHubSource()
            chatConnectorVisit = null
            if (visit.slug == null) {
                manageConnectorsSearch.reset()
            }
        }
    }

    fun manageChatConnectors(
        origin: ComposerTarget,
        account: ConnectorAccountTarget?,
        openPermissions: Boolean = false,
    ) {
        cancelNotificationRouting()
        connectorPermissionsReturnKey = null
        if (wideWelcome) navigation = navigation.copy(target = WorkspaceTarget.NewChat(null))
        dismissedComposerOptions = dismissedComposerOptions - origin.key
        if (account == null) {
            if (artifactSource != null) {
                artifacts?.previewStore?.retainSourcePreview()
            }
            resetHubTransientState(preserveArtifactPage = artifactSource != null)
            if (artifactSource != null) {
                hubArtifacts.suspendForConnectors(navigation)
                navigation =
                    navigation.copy(
                        target = target,
                        search = SearchRoute.Closed,
                        artifacts = null,
                        searchMessageAnchor = null,
                        forYouReturnThread = null,
                    )
            }
            manageConnectorsSearch.reset()
            focusSearch = false
        }
        chatConnectorVisit =
            ChatConnectorVisit(
                origin.key,
                account?.slug,
                account?.connectionId,
                openPermissions,
            )
    }
    val submission by
        remember(composerInput, newChat, newTarget, chats) {
            derivedStateOf(structuralEqualityPolicy()) {
                newTarget
                    ?.takeIf { newChat != null && chats != null }
                    ?.let { composerInput?.value?.entry(it) }
                    ?.let { it.pending?.threadId to it.createdThreadId }
            }
        }
    val (pendingId, createdId) = submission ?: (null to null)
    val provisionalId = pendingId ?: createdId
    val detailConversationId = activeChatId ?: provisionalId
    val provisionalChat =
        remember(listState, provisionalId) {
                derivedStateOf(structuralEqualityPolicy()) {
                    provisionalId?.let { threads.visibleChat(it) }
                }
            }
            .value
    // An open conversation uses the live list projection for its title and chat actions.
    val needsChatList =
        settings == null &&
            !showingDirectWorkflow &&
            !showingDirectConnector &&
            (showList ||
                hubSelectedArtifactId != null ||
                (provisionalId != null && provisionalChat == null) ||
                target is WorkspaceTarget.Chat)
    DisposableEffect(chats, needsChatList) {
        chats?.listVisibilityChanged(needsChatList)
        onDispose { chats?.listVisibilityChanged(false) }
    }
    DisposableEffect(chats, showChatList) {
        chats?.listPaneVisibilityChanged(showChatList)
        onDispose { chats?.listPaneVisibilityChanged(false) }
    }
    LaunchedEffect(
        newChat,
        provisionalId,
        provisionalChat,
        createdId,
        composerConnectorOptions,
        hasPendingNotification,
    ) {
        if (newChat != null && navigation.target == newChat && provisionalId != null) {
            if (incomingShare != null && composer?.uiState?.value?.canReceiveShare == true)
                return@LaunchedEffect
            if (hasPendingNotification) return@LaunchedEffect
            val draftTarget = ComposerTarget(projectId = newChat.projectId)
            val live = composer?.uiState?.value?.entry(draftTarget) ?: return@LaunchedEffect
            if ((live.pending?.threadId ?: live.createdThreadId) != provisionalId) {
                return@LaunchedEffect
            }
            conversations.open(provisionalId)
            val draftKey = draftTarget.key
            if (createdId != null && live.createdThreadId == createdId) {
                composerConnectorOptions?.handOffPolicyOrigin(
                    draftKey,
                    ComposerTarget(threadId = createdId).key,
                )
            }
            if (provisionalChat != null) {
                if (createdId != null && live.createdThreadId == createdId) {
                    conversations.handOffComposer(draftKey, createdId)
                    openChat(
                        provisionalChat,
                        keepAttachmentVisit =
                            chatArtifacts?.previewVisit?.threadId == provisionalId ||
                                (navigation.chatArtifactLink == null &&
                                    attachmentFocusMessage(navigation.chatArtifactFocusKey) !=
                                        null),
                    )
                } else chats?.history?.open(provisionalChat)
            }
        }
    }

    val returnsToForYou =
        navigation.forYouReturnThread != null &&
            navigation.forYouReturnThread == (target as? WorkspaceTarget.Chat)?.id
    val settingsParent =
        when (settings) {
            SettingsDestination.OpenSourceLicenseDetail -> SettingsDestination.OpenSourceLicenses
            SettingsDestination.FeatureSwitches -> SettingsDestination.DeveloperOptions
            null,
            SettingsDestination.Overview -> null
            else -> SettingsDestination.Overview.takeUnless { navigation.settingsReturnDirectly }
        }

    fun back() {
        cancelNotificationRouting()
        val find = findVisit
        if (settings == null && find != null) {
            if (find.target == null) closeFind(returnToActions = true)
            else {
                focus.clearFocus()
                find.returnToResults(returnInputMode.inputMode)
            }
            return
        }
        when (settings) {
            SettingsDestination.OpenSourceLicenseDetail ->
                navigation = navigation.copy(settings = SettingsDestination.OpenSourceLicenses)
            SettingsDestination.FeatureSwitches ->
                navigation =
                    navigation.copy(
                        settings = SettingsDestination.DeveloperOptions,
                        settingsReturnDirectly = false,
                    )
            SettingsDestination.Instructions,
            SettingsDestination.ModelAccounts,
            SettingsDestination.ModelUsage,
            SettingsDestination.CreditBalance,
            SettingsDestination.ProactiveServices,
            SettingsDestination.BuiltInTools,
            SettingsDestination.Account,
            SettingsDestination.OpenSourceLicenses,
            SettingsDestination.DeveloperOptions ->
                navigation =
                    navigation.copy(
                        settings = settingsParent,
                        settingsReturnDirectly = false,
                    )
            SettingsDestination.Overview -> {
                restoreModelAccountsFailureId = null
                navigation = navigation.copy(settings = null, settingsReturnDirectly = false)
            }
            null ->
                when {
                    linkReturns.isNotEmpty() -> returnFromLink()
                    recoveryNewChatOrigin != null && target is WorkspaceTarget.NewChat -> {
                        val source = checkNotNull(recoveryNewChatOrigin)
                        recoveryNewChatOrigin = null
                        navigation = source
                        val threadId = (source.target as? WorkspaceTarget.Chat)?.id
                        threadId?.let(conversations::open)
                        threadId?.let { threads.visibleChat(it) }?.let { chats?.history?.open(it) }
                    }
                    returnsToForYou ->
                        navigation =
                            navigation.copy(
                                target = WorkspaceTarget.ForYou,
                                forYouReturnThread = null,
                            )
                    target == WorkspaceTarget.ForYou -> {
                        restoreForYouEntry = true
                        returnToList()
                    }
                    artifactSource != null -> returnFromArtifactSource()
                    navigation.search.isOpen || managingChatConnectors -> closeSearch()
                    chatFromWorkflows -> returnToWorkflows()
                    else -> returnToList()
                }
        }
    }

    val controlThreadId =
        if (
            showingDirectWorkflow ||
                showingDirectConnector ||
                hubShowingDirectoryDetail ||
                managingChatConnectors
        )
            null
        else
            when (target) {
                is WorkspaceTarget.Chat ->
                    target.id.takeIf { thread != null || awaitingCreatedChat }
                is WorkspaceTarget.NewChat -> createdId
                else -> null
            }
    val runControlModel = controls.takeIf {
        settings == null &&
            controlThreadId != null &&
            pendingNewChat == null &&
            (!searchActive || listWidth != null)
    }
    val runHistory = chats?.history.takeIf { runControlModel != null }
    if (runControlModel != null && runHistory != null && controlThreadId != null) {
        ConversationRunControlVerification(runControlModel, runHistory, controlThreadId)
    }
    val runPresentation: @Composable () -> ConversationRunControls? = {
        if (runControlModel != null && runHistory != null && controlThreadId != null)
            conversationRunControls(runControlModel, runHistory, controlThreadId, composer)
        else null
    }
    val navigationHistoryOwner =
        listOwner?.history.takeIf { target is WorkspaceTarget.Chat } ?: runHistory
    val navigationHistory = navigationHistoryOwner?.let { history ->
        key(history) { history.uiState.collectAsStateWithLifecycle() }
    }
    val conversationMissing by
        remember(navigationHistory, controlThreadId) {
            derivedStateOf(structuralEqualityPolicy()) {
                navigationHistory?.value?.let {
                    it.thread?.id == controlThreadId && it.phase == HistoryPhase.Missing
                } == true
            }
        }
    LaunchedEffect(inlineArtifactLink, draftPreviewVisit, conversationMissing, workspaceActive) {
        if (workspaceActive && conversationMissing) {
            if (inlineArtifactLink != null) closeResources()
            else if (draftPreviewVisit != null) composer?.closeDraftPreview(restoreFocus = false)
        }
    }
    val actionableThread = thread.takeUnless { conversationMissing }
    val detailPaneVisible =
        settings == null &&
            !showingDirectWorkflow &&
            !showingDirectConnector &&
            !hubShowingDirectoryDetail &&
            !managingChatConnectors &&
            resourcesId == null &&
            inlineArtifactLink == null &&
            draftPreviewVisit == null &&
            codeVisit == null &&
            !showingFind &&
            (listWidth != null || !searchActive)
    val visibleConversationId =
        (actionableThread?.id
                ?: provisionalId?.takeIf { it == controlThreadId && !conversationMissing })
            ?.takeIf { detailPaneVisible }
    LocalConversationActionCards.current?.let { cards ->
        val overlayChatId =
            (activeChatId ?: provisionalId)?.takeIf { detailPaneVisible && !conversationMissing }
        LaunchedEffect(cards, overlayChatId) { cards.onConversationChanged(overlayChatId) }
        ConversationCardOverlayHost(cards, ::reportBrowserUnavailable)
    }
    val openedShare = chats?.shareVisit?.collectAsStateWithLifecycle()?.value
    val activeShare = openedShare?.takeIf { workspaceReady && visibleConversationId == it.threadId }
    val shareVisit = activeShare?.takeIf { it.replyId == null }
    val replyShare = activeShare?.takeIf { it.replyId != null }
    val shareChromeConversation = visibleConversationId?.takeIf {
        workspaceReady && actionableThread?.id == it
    }
    val shareCloseFocus = remember { FocusRequester() }
    fun finishShare() {
        val visit = activeShare ?: return
        if (visit.replyId == null) {
            restoreConversationActionsFocus = restoreShareFocus
            restoreShareFocus = false
        }
        chats.closeConversationShare(visit)
    }
    LaunchedEffect(openedShare, activeShare) {
        if (openedShare != null && activeShare == null) {
            restoreShareFocus = false
            chats.closeConversationShare(openedShare)
        }
    }
    val directTool = showingDirectWorkflow || showingDirectConnector
    val phonePage = settings == null && !directTool && listWidth == null
    val phoneDetailReturnsToStart =
        phonePage &&
            target != WorkspaceTarget.List &&
            !searchActive &&
            activeShare == null &&
            codeVisit == null &&
            findVisit == null &&
            resourcesId == null &&
            inlineArtifactLink == null &&
            draftPreviewVisit == null &&
            linkReturns.isEmpty() &&
            artifactSource == null &&
            !returnsToForYou &&
            !(recoveryNewChatOrigin != null && target is WorkspaceTarget.NewChat) &&
            !chatFromWorkflows
    val phoneHubBack = if (phonePage) selectedHubDetail else null
    val hubWorkflowHandlesBack = searchActive && selectedHubDetail == HubDetailKind.Workflow
    val workflowGuards =
        if (searchActive || showingDirectWorkflow)
            workflows?.let { model ->
                key(model) {
                    val read = model.state.collectAsStateWithLifecycle()
                    remember(read) {
                            derivedStateOf(structuralEqualityPolicy()) {
                                read.value.workspaceGuards()
                            }
                        }
                        .value
                }
            }
        else null
    val workflowGuardActive =
        handoffPending || workflowGuards?.let { it.editing || it.writing } == true
    val settingsPredictiveBackEnabled =
        !directTool && settings != null && settings != SettingsDestination.Instructions
    val searchOwnsFallbackBack =
        searchActive &&
            (listWidth == null || navigation.search == SearchRoute.Open || managingChatConnectors)
    val searchPredictiveBackEnabled =
        searchOwnsFallbackBack &&
            selectedHubDetail == null &&
            !managingChatConnectors &&
            showList &&
            activeShare == null &&
            codeVisit == null &&
            // Wide Search still owns Back when Find has results or an open match.
            (listWidth != null || findVisit == null) &&
            resourcesId == null &&
            inlineArtifactLink == null &&
            draftPreviewVisit == null &&
            workflowGuards?.let { !it.writing && !it.dirty } != false
    val modelVisible = visibleConversationId != null || (detailPaneVisible && newTarget != null)
    DisposableEffect(defaultModel, modelVisible) {
        defaultModel?.showConversation(modelVisible)
        onDispose { defaultModel?.showConversation(false) }
    }
    DisposableEffect(recovery, visibleConversationId != null) {
        recovery?.showConversation(visibleConversationId != null)
        onDispose { recovery?.showConversation(false) }
    }
    conversationDebugVisibility(visibleConversationId != null)
    // The original draft owns feedback even while its provisional transcript is displayed.
    val firstSendFeedbackTarget = newTarget?.key?.takeIf { detailPaneVisible && createdId == null }
    val conversationSnackbar =
        remember(
            chats,
            firstSendFeedbackTarget,
            composer.takeIf { firstSendFeedbackTarget != null },
        ) {
            SnackbarHostState()
        }
    val draftsLoaded by
        remember(composerInput) {
            derivedStateOf(structuralEqualityPolicy()) { composerInput?.value?.journal != null }
        }
    // A Back preview draws the reply actions, but only the visible chat can host the sheet.
    val forkSource = actionableThread?.takeIf {
        workspaceReady && draftsLoaded && activeShare == null
    }
    if (composer != null) {
        ConversationForkHost(
            composer,
            forkSource?.takeIf { it.id == visibleConversationId },
            projects,
            defaultModel,
            attachmentPicker,
            chatArtifacts?.inlineImages,
            conversationSnackbar,
        ) { created ->
            val latest = listState.value
            val confirmed = latest.threads.firstOrNull { it.id == created && it.hidden != true }
            if (confirmed != null) openChat(confirmed)
            else
                latest.acceptedNewChats
                    .firstOrNull { it.threadId == created }
                    ?.let(::openProvisionalChat)
        }
    }
    DisposableEffect(composer, firstSendFeedbackTarget) {
        composer?.showFirstSendFeedbackFor(firstSendFeedbackTarget)
        onDispose { composer?.showFirstSendFeedbackFor(null) }
    }
    val firstSendFailure =
        if (composer != null && firstSendFeedbackTarget != null)
            key(composer, firstSendFeedbackTarget) {
                val feedback by composer.firstSendFeedback.collectAsStateWithLifecycle()
                feedback.takeIf { it.targetKey == firstSendFeedbackTarget }?.failures?.firstOrNull()
            }
        else null
    // Keep the initial history read alive if Find was opened before its snapshot was available.
    val pendingFind = findVisit?.takeIf { it.needsSnapshot }
    val waitingForFindHistory = findVisible && pendingFind != null
    val findHistory =
        if (pendingFind != null && listOwner != null && target is WorkspaceTarget.Chat) {
            val history = listOwner.history
            val read = history.uiState.collectAsStateWithLifecycle()
            FindSnapshotHydrator(
                pendingFind,
                history,
                read,
                chatArtifacts,
                actionOrgId,
                actionUserId,
            )
            read
        } else null
    val conversationReadVisit =
        if (
            listOwner != null &&
                activeChatId != null &&
                !awaitingCreatedChat &&
                (visibleConversationId != null || codeVisible || waitingForFindHistory)
        ) {
            val history = listOwner.history
            val read = checkNotNull(navigationHistory)
            val generation by
                remember(read) {
                    derivedStateOf(structuralEqualityPolicy()) { read.value.generation }
                }
            rememberConversationReadVisit(history, activeChatId, generation, visible = true)
        } else null
    val suspendedReadVisit = if (codeVisible) conversationReadVisit?.value else null
    LaunchedEffect(suspendedReadVisit) {
        suspendedReadVisit?.showRunActivity(null)
    }
    val copyFeedbackThreadId =
        visibleConversationId ?: provisionalId?.takeIf { detailPaneVisible && !conversationMissing }
    if (visibleConversationId != null) {
        DisposableEffect(visibleConversationId) {
            onDispose {
                // The destination can already have its own navigation error.
                conversationNavigationErrors.removeAll { it.threadId == visibleConversationId }
            }
        }
    }
    DisposableEffect(copyFeedback, copyFeedbackThreadId) {
        copyFeedback.showFor(copyFeedbackThreadId)
        onDispose { copyFeedback.showFor(null) }
    }
    DisposableEffect(controls, visibleConversationId) {
        controls?.showActionFeedbackFor(visibleConversationId)
        onDispose { controls?.showActionFeedbackFor(null) }
    }
    if (renameFocus != null) {
        val originVisible =
            when (renameFocus) {
                is WorkspaceRenameTarget.Chat ->
                    if (renameFocus.fromConversation) visibleConversationId == renameFocus.id
                    else showChatList
                is WorkspaceRenameTarget.Project -> showChatList
            }
        if (!originVisible) LaunchedEffect(renameFocus) { finishRenameFocus(renameFocus) }
    }
    WorkspaceProjectCreationHost(
        chats,
        namePresentation,
        projectExpansion,
        listState,
        workspaceReady,
    )
    val selectedDestination by
        remember(composerInput, newTarget) {
            derivedStateOf(structuralEqualityPolicy()) {
                newTarget?.let { composerInput?.value?.entry(it)?.sendDestination }
            }
        }
    val awaitingProjectChildren by
        remember(composerInput) {
            derivedStateOf(structuralEqualityPolicy()) {
                composerInput?.value?.journal?.awaitingProjectChildren.orEmpty()
            }
        }
    fun handOffRecoveredProjectDraft(recovered: ComposerTarget) {
        if (
            newChat?.projectId != null &&
                newChat.projectId == recovered.projectId &&
                navigation.target == newChat
        ) {
            conversations.handOffNewChat(recovered.key)
            navigation = navigation.copy(target = WorkspaceTarget.NewChat(null))
        }
    }
    WorkspaceProjectDraftRecovery(
        composer,
        listOwner,
        newTarget,
        hasPendingNotification,
        isActive = { draft ->
            when (val route = navigation.target) {
                is WorkspaceTarget.NewChat -> route.projectId == draft.projectId
                WorkspaceTarget.List -> wideWelcome && draft.projectId == null
                else -> false
            }
        },
        onRecovered = ::handOffRecoveredProjectDraft,
    )
    // Workflow pages also show feedback from chat operations.
    if (chats != null) {
        WorkspaceChatFeedback(
            chats,
            listState,
            snackbar,
            conversationSnackbar,
            showChatList,
            listNavigationError = listNavigationError.takeIf { showChatList },
            dismissListNavigationError = { receipt ->
                listNavigationErrors.removeAll { it.receipt == receipt }
            },
            onFocusedListUndo = { listUndoFocus.returningFrom(it, InputMode.Keyboard) },
            onFocusedConversationUndo = { resourcesFocus.requestFocus() },
            visibleConversationId = visibleConversationId,
            firstSendFeedbackTarget = firstSendFeedbackTarget,
            firstSendFailure = firstSendFailure,
            dismissFirstSendFailure = { composer?.dismissFirstSendFailure(it) },
            connectorOptions = composerConnectorOptions,
            connectorFeedbackInSheet = connectorSheetVisible,
            navigationError =
                conversationNavigationErrors.firstOrNull { it.threadId == visibleConversationId },
            dismissNavigationError = { conversationNavigationErrors.remove(it) },
            runControls = runControlModel.takeIf { visibleConversationId == controlThreadId },
            copyFeedback = copyFeedback.noticesFor(copyFeedbackThreadId),
            dismissCopyFeedback = copyFeedback::dismiss,
            visibleWorkflowId =
                workflowRoute.id.takeIf {
                    showingDirectWorkflow || (searchActive && hubSelectedWorkflowId != null)
                },
            confirmingProjectDelete = confirmingProjectDelete,
            dismissProjectDelete = { confirmingProjectDelete = null },
            confirmProjectDelete = { id ->
                confirmingProjectDelete = null
                val draft = newTarget.takeUnless { hasPendingNotification }
                deleteWorkspaceProject(chats, composer, id, draft, ::handOffRecoveredProjectDraft)
            },
            renameEditor = renameEditor,
            dismissRename = { namePresentation?.dismiss(it) },
        )
    }

    val workflowCreationPrompt = stringResource(R.string.workflow_creation_prompt)
    fun leaveDirectConnector() {
        if (workflowConnectorVisit != null) {
            workflowConnectionReturn = workflowConnectorVisit
            workflowConnectorVisit = null
        } else {
            connectorPermissionsReturnKey =
                chatConnectorVisit?.takeIf { it.openPermissions }?.composerKey
            chatConnectorVisit = null
        }
    }

    fun directConnectorContent(page: WorkspaceScreen.DirectConnector): @Composable () -> Unit = {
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
            close = ::leaveDirectConnector,
        )
    }

    fun directWorkflowContent(route: WorkflowsRoute): @Composable () -> Unit = {
        val input = workflows?.state?.collectAsStateWithLifecycle()?.value
        val linkedWorkflowId = route.id.takeIf { route.triggerSource != null }
        if (linkedWorkflowId != null) {
            val state = input ?: WorkflowState()
            val failure = state.detailFailure.takeIf { state.detail == null }
            LaunchedWhenInteractive(linkedWorkflowId, failure) {
                if (failure != null) {
                    if (failure == WorkflowReadFailure.Unavailable)
                        unavailableTriggerLinks += ConversationLink.Workflow(linkedWorkflowId)
                    val threadId =
                        workflowOrigin.artifacts?.sourceId
                            ?: (workflowOrigin.target as? WorkspaceTarget.Chat)?.id
                    closeWorkflows()
                    if (threadId != null) showConversationNavigationError(threadId, linkUnavailable)
                }
            }
        }
        val id = checkNotNull(route.id)
        workflowPageState.Content("workflow:$id", retain = { retainWorkflowPage(id) }) {
            Box(
                Modifier.fillMaxSize().imePadding(),
            ) {
                WorkflowDetailHost(
                    model = workflows,
                    state = input,
                    actionsEnabled = workspaceReady,
                    startupRecovery = startupRecovery.takeIf { chats == null },
                    route = route,
                    changeRoute = {
                        if (it.id != workflowRoute.id && workflowDraftError?.workflowId != null)
                            workflowDraftError = null
                        changeWorkflowRoute(it.copy(draftReturn = null))
                    },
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
                    onBack = { closeWorkflows() },
                    onUse = { detail, focused ->
                        workflowDraft(
                            "/${detail.name} ",
                            detail.id,
                            draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Use, focused),
                        )
                    },
                    onDraftFocusRestored = {
                        workflowRoute = workflowRoute.copy(draftReturn = null)
                    },
                    onViewConnection =
                        if (canOpenConnectors) {
                            { slug, ruleId ->
                                focus.clearFocus()
                                keyboard?.hide()
                                workflowConnectionReturn = null
                                workflowConnectorVisit = WorkflowConnectorVisit(slug, ruleId)
                            }
                        } else null,
                    connectionReturn = workflowConnectionReturn,
                    onConnectionFocusRestored = { workflowConnectionReturn = null },
                    handleRootBack = false,
                )
            }
        }
    }

    @Composable
    fun settingsTitle(destination: SettingsDestination, licenseName: String?): String =
        when (destination) {
            SettingsDestination.Overview,
            SettingsDestination.Instructions -> stringResource(R.string.settings)
            SettingsDestination.ModelAccounts ->
                stringResource(SettingsR.string.settings_model_accounts)
            SettingsDestination.ModelUsage -> stringResource(SettingsR.string.settings_model_usage)
            SettingsDestination.CreditBalance ->
                stringResource(SettingsR.string.settings_credit_balance)
            SettingsDestination.ProactiveServices ->
                stringResource(SettingsR.string.settings_proactive_services)
            SettingsDestination.BuiltInTools ->
                stringResource(SettingsR.string.settings_built_in_tools)
            SettingsDestination.DeveloperOptions ->
                stringResource(SettingsR.string.settings_developer_options)
            SettingsDestination.FeatureSwitches ->
                stringResource(SettingsR.string.settings_feature_switches)
            SettingsDestination.OpenSourceLicenses ->
                stringResource(SettingsR.string.settings_open_source_licenses)
            SettingsDestination.OpenSourceLicenseDetail ->
                licenseName ?: stringResource(SettingsR.string.settings_open_source_licenses)
            SettingsDestination.Account ->
                stringResource(SettingsR.string.settings_account_security)
        }
    @Composable
    fun detailTitle(target: WorkspaceTarget, thread: ConfirmedChat?) =
        when (target) {
            WorkspaceTarget.List ->
                stringResource(if (wideWelcome) R.string.composer_new else UiR.string.app_name)
            WorkspaceTarget.ForYou -> stringResource(R.string.for_you)
            is WorkspaceTarget.Chat ->
                thread?.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.composer_new)
            is WorkspaceTarget.NewChat -> stringResource(R.string.composer_new)
        }
    val projectId =
        when {
            createdId != null && provisionalChat != null -> provisionalChat.projectId
            selectedDestination != null -> selectedDestination?.projectId
            else -> newChat?.projectId ?: thread?.projectId
        }
    val projectSubtitle =
        remember(listState, composerInput, projectId) {
                derivedStateOf(structuralEqualityPolicy()) {
                    projectId?.let { id ->
                        projects.firstOrNull { it.id == id }?.name
                            ?: awaitingProjectChildren[id]?.name
                    }
                }
            }
            .value
    val conversationModel =
        if (chats != null && actionableThread != null) {
            val edits by
                remember(listState, actionableThread.id) {
                    derivedStateOf(structuralEqualityPolicy()) {
                        listState.value.conversationModelEdits[actionableThread.id]
                    }
                }
            ConversationModelControls(chats, actionableThread, edits)
        } else null
    val modelPicker =
        rememberChatModelPicker(defaultModel, conversationModel, newTarget, composerInput)
    val barModel = modelPicker?.takeIf {
        target != WorkspaceTarget.ForYou &&
            workspaceReady &&
            it.visible &&
            it.selectionKnown &&
            (newTarget != null || pendingNewChat == null)
    }
    val baseConversationTitleStyle = MaterialTheme.typography.titleMedium
    fun useConversationTitleStyle(sharing: Boolean) = !sharing && target != WorkspaceTarget.ForYou
    val conversationTitleStyle =
        remember(baseConversationTitleStyle) {
            baseConversationTitleStyle.copy(
                fontSize = 18.sp,
                lineHeight = 24.sp,
                letterSpacing = 0.sp,
            )
        }
    val titleLineHeight =
        if (useConversationTitleStyle(shareVisit != null)) conversationTitleStyle.lineHeight
        else MaterialTheme.typography.titleLarge.lineHeight
    val subtitleLineHeight = MaterialTheme.typography.labelMedium.lineHeight
    val appBarHeight =
        with(LocalDensity.current) {
            val textHeight =
                if (shareVisit != null || (projectSubtitle == null && barModel == null))
                    titleLineHeight.toDp()
                else titleLineHeight.toDp() + subtitleLineHeight.toDp()
            val selectorPadding =
                if (shareVisit == null && barModel != null) DetailTitleGap * 2 else 0.dp
            maxOf(TopAppBarDefaults.TopAppBarExpandedHeight, textHeight + selectorPadding + 16.dp)
        }
    val compactForYouEditor =
        if (forYouVisible && WindowInsets.isImeVisible) {
            val density = LocalDensity.current
            val safeInsets = WindowInsets.safeDrawing
            remember(forYouState, window.height, appBarHeight, density, safeInsets) {
                    derivedStateOf(structuralEqualityPolicy()) {
                        if (forYouState?.value?.direction == null) return@derivedStateOf false
                        val insets = safeInsets.getTop(density) + safeInsets.getBottom(density)
                        val paneHeight = window.height.dp - with(density) { insets.toDp() }
                        paneHeight - appBarHeight < ForYouDirectionMinHeight
                    }
                }
                .value
        } else false
    val showHomeToolbar =
        listWidth != null || !showingFind && codeVisit == null && !compactForYouEditor
    val workflowOverlay = remember { ComposerWorkflowOverlay() }
    // A resource visit owns its list position while its workflow is open.
    val canOpenQueue = controlThreadId != null && navigation.chatResourcesId == null
    val queueOpenState = if (canOpenQueue) rememberConversationQueueFlag(controlThreadId) else null
    val queueOpen = queueOpenState?.value == true
    // The queue can move a notice between windows without restarting its accessible timeout.
    WorkspaceFeedbackTimeout(conversationSnackbar)
    val queuePosition = if (queueOpen) key(controlThreadId) { rememberLazyListState() } else null
    val queueTrigger = remember(controlThreadId) { FocusRequester() }
    var queueTriggerFocused by remember(controlThreadId) { mutableStateOf(false) }
    val restoreQueueTrigger =
        if (canOpenQueue) rememberConversationQueueFlag(controlThreadId) else null
    val queueOpenedFromKeyboard = restoreQueueTrigger?.value == true

    val queueCountState =
        if (
            runControlModel != null &&
                runHistory != null &&
                controlThreadId != null &&
                canOpenQueue &&
                !conversationMissing
        )
            rememberConversationQueueCount(runControlModel, runHistory, controlThreadId)
        else null
    LaunchedEffect(conversationMissing) {
        if (conversationMissing) queueOpenState?.value = false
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
    fun rowAction(id: String, action: ChatRowAction, fromConversation: Boolean = false): Boolean {
        val feedbackFromConversation = action == ChatRowAction.Delete && fromConversation
        val started =
            chats?.performRowAction(
                id,
                action,
                fromConversation,
                feedbackWorkflowId =
                    workflowRoute.id.takeIf { feedbackFromConversation && chatFromWorkflows },
                feedbackInSearch =
                    feedbackFromConversation &&
                        !chatFromWorkflows &&
                        artifactSource != id &&
                        returnSearchRoute().isOpen,
            ) == true
        if (
            started && action == ChatRowAction.Delete && (target as? WorkspaceTarget.Chat)?.id == id
        ) {
            when {
                artifactSource == id -> returnFromArtifactSource()
                chatFromWorkflows -> returnToWorkflows()
                else -> returnToList()
            }
        }
        return started
    }
    val inputMode = LocalInputModeManager.current
    var moveFocus by remember(chats) { mutableStateOf<ProjectMoveFocus?>(null) }
    LaunchedEffect(showChatList) { if (!showChatList) moveFocus = null }
    fun moveChat(from: ChatMoveTarget, destination: String?) {
        if (
            chats?.moveThreadToProject(
                from.threadId,
                destination,
                fromConversation = !from.fromList,
            ) == true &&
                showChatList &&
                destination != null &&
                inputMode.inputMode == InputMode.Keyboard
        ) {
            moveFocus = ProjectMoveFocus(from.threadId, destination)
        }
    }
    fun requestMove(id: String, fromList: Boolean) {
        val list = listState.value
        val chat = list.threads.firstOrNull { it.id == id && it.hidden != true } ?: return
        if (ChatRowAction.MoveProject !in list.rowActions(chat) || id in list.pendingRowActions)
            return
        moveTarget = ChatMoveTarget(id, fromList)
    }
    moveTarget?.let { from ->
        WorkspaceChatMovePicker(
            from.threadId,
            listState,
            dismiss = { moveTarget = null },
            move = { destination ->
                moveTarget = null
                moveChat(from, destination)
            },
            nameProject = {
                moveTarget = null
                namePresentation?.openProjectCreation(
                    restoreFocus = false,
                    fromThreadId = from.threadId,
                )
            },
        )
    }
    val detailActions: @Composable () -> Unit = {
        val queueCount = queueCountState?.value ?: 0
        if (queueCount > 0) {
            LaunchedWhenInteractive(
                controlThreadId,
                queueOpen,
                restoreQueueTrigger?.value == true,
            ) {
                if (!queueOpen && restoreQueueTrigger?.value == true) {
                    restoreQueueTrigger.value = false
                    if (returnInputMode.inputMode == InputMode.Keyboard) {
                        queueTrigger.requestFocus()
                    }
                }
            }
            ConversationQueueButton(
                queueCount,
                onClick = {
                    restoreQueueTrigger?.value =
                        returnInputMode.inputMode.isKeyboardFocus(queueTriggerFocused)
                    queueOpenState?.value = true
                },
                modifier =
                    Modifier.focusRequester(queueTrigger).onFocusChanged {
                        queueTriggerFocused = it.isFocused
                    },
            )
        }
        ConversationToolbarActions(
            listState = listState,
            thread = actionableThread.takeIf { chats != null },
            onRowAction = { id, action -> rowAction(id, action, fromConversation = true) },
            onMove = { requestMove(it, fromList = false) },
            onRename = { id, restore ->
                namePresentation?.openChat(
                    id,
                    fromConversation = true,
                    restoreFocus = restore,
                    list = listState.value,
                )
            },
            renameFocus =
                (renameFocus as? WorkspaceRenameTarget.Chat)?.takeIf {
                    it.fromConversation && it.id == visibleConversationId
                },
            onRenameFocusFinished = ::finishRenameFocus,
            openResources =
                actionableThread
                    ?.id
                    ?.takeIf { chatArtifacts != null }
                    ?.let { id ->
                        { restore ->
                            cancelNotificationRouting()
                            restoreConversationActionsFocus = restore
                            focus.clearFocus()
                            keyboard?.hide()
                            navigation = navigation.copy(chatResourcesId = id)
                        }
                    },
            actionsFocus = resourcesFocus,
            onFind =
                actionableThread?.let { selected ->
                    { restoreFocus ->
                        cancelNotificationRouting()
                        val find = findVisit
                        if (find != null) {
                            focus.clearFocus()
                            find.returnToResults(returnInputMode.inputMode)
                        } else {
                            val history = chats?.history
                            val transcript =
                                history
                                    ?.uiState
                                    ?.value
                                    ?.takeIf { it.thread?.id == selected.id }
                                    ?.transcript
                            val rows = history?.checkpoint(selected.id)?.rows.orEmpty()
                            findHost.visit =
                                ConversationFindVisit(
                                    transcript,
                                    rows,
                                    chatArtifacts != null,
                                    restoreFocus,
                                    chatArtifacts?.inlineImages?.names(selected.id),
                                    threadId = selected.id,
                                    actionOrgId = actionOrgId,
                                    actionUserId = actionUserId,
                                    awaitingSnapshot = transcript == null,
                                )
                        }
                    }
                },
            canShare = {
                workspaceReady &&
                    actionableThread?.id?.let { chats?.canShareConversation(it) } == true
            },
            onShare =
                actionableThread?.let { selected ->
                    { restore ->
                        cancelNotificationRouting()
                        restoreShareFocus = restore
                        focus.clearFocus()
                        keyboard?.hide()
                        chats?.shareConversation(selected.id)
                    }
                },
            dismissToken = composerOverlayDismiss,
        )
        LaunchedWhenInteractive(restoreConversationActionsFocus, actionableThread != null) {
            if (restoreConversationActionsFocus && actionableThread != null) {
                restoreConversationActionsFocus = false
                resourcesFocus.requestFocus()
            }
        }
    }
    val toolbarActions: @Composable () -> Unit = {
        key(shareEpoch) {
            WorkspaceToolbarActions(
                showFilter = true,
                listState = listState,
                selectFilter = listOwner?.let { it::selectFilter },
                markAllRead = chats?.let { it::markAllRead },
                update = updateToolbarAction,
                filterFocus = chatFilterFocus,
                settingsFocus = settingsFocus,
                openSettings = { restore ->
                    cancelNotificationRouting()
                    restoreSettingsFocus = restore
                    restoreModelAccountsFailureId = null
                    focus.clearFocus()
                    keyboard?.hide()
                    navigation =
                        navigation.copy(
                            settings = SettingsDestination.Overview,
                            settingsReturnDirectly = false,
                        )
                },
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
                restoreSettingsFocus = false
                settingsFocus.requestFocus()
            }
        }
    }
    val workspaceDetailBar: @Composable (Any) -> Unit = { transitionKey ->
        ConversationShareChrome(
            shareChromeConversation,
            shareVisit != null,
            Alignment.TopStart,
            transitionKey = transitionKey,
        ) { sharing ->
            val visit = retainLivePageContent(shareVisit != null, shareVisit)
            val conversationTitle = useConversationTitleStyle(sharing)
            val titleModel = barModel.takeUnless { sharing }
            WorkspaceDetailTopBar(
                title =
                    if (sharing) stringResource(R.string.conversation_share_title)
                    else detailTitle(target, thread),
                titleTransitionKey =
                    transitionKey.takeUnless { sharing || target == WorkspaceTarget.ForYou },
                titleActionModifier =
                    titleModel?.let { Modifier.chatModelSelector(it) { openModelDirectly = true } },
                subtitle = { if (!sharing) ChatModelSubtitle(titleModel, projectSubtitle) },
                titleStyle =
                    if (conversationTitle) conversationTitleStyle
                    else MaterialTheme.typography.titleLarge,
                onBack =
                    if (sharing) ::finishShare
                    else if (showWorkspaceBack || findVisit?.target != null) {
                        {
                            focus.clearFocus()
                            keyboard?.hide()
                            back()
                        }
                    } else null,
                backLabel =
                    stringResource(
                        if (sharing) UiR.string.updates_close
                        else if (
                            (artifactSource != null || linkedFrom?.fromPreview == true) &&
                                findVisit?.target == null
                        )
                            R.string.artifact_return_preview
                        else UiR.string.back,
                    ),
                backIcon =
                    if (sharing) UiR.drawable.okou_ic_close else UiR.drawable.okou_ic_arrow_back,
                backModifier = if (sharing) Modifier.focusRequester(shareCloseFocus) else Modifier,
                horizontalInset = if (conversationTitle && window.width < 360) 8.dp else 12.dp,
                noBackTitleStartInset = if (listWidth == 344) 40.dp else 32.dp,
                actions =
                    if (sharing) ({ if (visit != null) ConversationShareSelectAll(visit) })
                    else ({ detailActions() }),
            )
        }
        LaunchedWhenInteractive(shareVisit) {
            if (shareVisit != null && restoreShareFocus) {
                shareCloseFocus.requestFocus()
            }
        }
    }
    @Composable
    fun settingsTopBar(destination: SettingsDestination, licenseName: String?) {
        WorkspaceDetailTopBar(
            title = settingsTitle(destination, licenseName),
            wrapTitle =
                destination == SettingsDestination.OpenSourceLicenses ||
                    destination == SettingsDestination.OpenSourceLicenseDetail,
            onBack = {
                focus.clearFocus()
                keyboard?.hide()
                back()
            },
            noBackTitleStartInset = if (listWidth == 344) 40.dp else 32.dp,
            actions = { settingsActions(destination) },
        )
    }

    val workflowDepth = workflowReturnDepth * 2 + 1
    val workspaceDepth = if (chatFromWorkflows) workflowDepth + 1 else 0
    val screen =
        when {
            directConnectorSlug != null ->
                WorkspaceScreen.DirectConnector(
                    directConnectorSlug,
                    if (workflowConnectorVisit == null) chatConnectorVisit?.accountId else null,
                    if (workflowConnectorVisit != null && opensWorkflowDirectly(workflowRoute))
                        workflowDepth + 1
                    else workspaceDepth + 1,
                    openPermissions = initialConnectorPermissions,
                )
            showingDirectWorkflow -> WorkspaceScreen.DirectWorkflow(workflowRoute, workflowDepth)
            settings != null -> WorkspaceScreen.Settings(settings, workspaceDepth)
            else -> WorkspaceScreen.Workspace(workspaceDepth)
        }
    val displayedWorkflowRoute = workflowRoute
    val detailArtifactFromAllSearch = navigation.artifacts?.searchResultId != null
    val detailHubArtifactId = navigation.artifacts?.searchResultId ?: artifactPage.selectedId
    val openingHubMode =
        if (detailArtifactFromAllSearch) {
            navigation.artifacts?.searchResultMode ?: ArtifactPreviewMode.Standard
        } else {
            artifactPage.catalogOpening?.mode ?: ArtifactPreviewMode.Standard
        }
    val inlineArtifactThreadId = thread?.id ?: provisionalId
    val inlineArtifactVisit =
        chatArtifacts?.previewVisit?.takeIf {
            it.initialLink == inlineArtifactLink && it.threadId == inlineArtifactThreadId
        }
    val inlineArtifactStateKey =
        remember(navigation.chatArtifactLink) { navigation.inlineArtifactPageKey() }
    val openingInlineImage =
        remember(chatArtifacts, inlineArtifactVisit, inlineArtifactLink, inlineArtifactThreadId) {
            inlineArtifactVisit?.opensImage
                ?: (inlineArtifactLink?.let {
                    chatArtifacts?.knownArtifactKind(it, inlineArtifactThreadId)
                } == ArtifactKind.Image)
        }
    fun mainPage(destination: WorkspaceTarget, draft: ComposerTarget? = draftTarget(destination)) =
        WorkspaceDetailPage.Main(
            destination,
            ((destination as? WorkspaceTarget.Chat)?.id ?: draft?.key)?.let(
                conversations::composerKey,
            ),
        )
    val mainDetailPage = mainPage(target, newTarget)
    val detailPage =
        resolveWorkspaceDetailPage(
            activeHubDetailKind = activeHubDetailKind,
            paneCodeVisit = paneCodeVisit,
            inlineArtifactStateKey = inlineArtifactStateKey,
            inlineArtifactLink = inlineArtifactLink,
            inlineArtifactThreadId = inlineArtifactThreadId,
            inlineArtifactVisit = inlineArtifactVisit,
            openingInlineImage = openingInlineImage,
            draftPreviewVisit = draftPreviewVisit,
            conversationMissing = conversationMissing,
            resourcesId = resourcesId,
            activeFindVisit = findVisit.takeIf { showingFind },
            mainDetailPage = mainDetailPage,
        )
    val detailRoute =
        WorkspaceDetailRoute(
            detailPage,
            linkDepth,
            linkGeneration,
            origin =
                when {
                    artifactSource != null -> WorkspaceDetailOrigin.HubArtifact
                    activeChatId != null && navigation.forYouReturnThread == activeChatId ->
                        WorkspaceDetailOrigin.ForYou
                    target is WorkspaceTarget.NewChat ->
                        recoveryNewChatOrigin?.let { origin ->
                            WorkspaceDetailOrigin.Recovery(navigationTarget(origin))
                        }
                    else -> null
                },
        )
    val unavailableHistoryThreads =
        if (linkReturns.isNotEmpty() && listOwner != null) {
            listOwner.history.unavailableThreads.collectAsStateWithLifecycle().value
        } else {
            emptySet()
        }
    fun resolveLinkReturnPage(entry: ConversationLinkReturn): WorkspaceDetailPage? {
        if (
            threads.visibleChat(entry.threadId) == null ||
                entry.threadId in unavailableHistoryThreads
        ) {
            return null
        }
        val sourceNav = entry.navigation
        if (sourceNav.chatResourcesId != null) {
            if (
                chatArtifacts == null ||
                    chats == null ||
                    sourceNav.chatResourcesId != entry.threadId
            ) {
                return null
            }
            return WorkspaceDetailPage.Resources(
                threadId = entry.threadId,
                retainedPreviewVisit = entry.preview.takeIf { entry.fromPreview },
            )
        }
        val rawLink = sourceNav.chatArtifactLink
        if (rawLink != null) {
            val artifactModel = chatArtifacts ?: return null
            val resolvedLink =
                when (rawLink) {
                    RetainedExternalImagePreview ->
                        entry.preview?.initialLink
                            ?: artifactModel.previewStore.retainedExternalImageId()
                    MermaidChatImageSource ->
                        entry.preview?.initialLink?.takeIf { it == rawLink }
                            ?: artifactModel.previewVisit?.initialLink?.takeIf { it == rawLink }
                    else -> rawLink
                } ?: return null
            val resolvedVisit = entry.preview?.takeIf { it.initialLink == resolvedLink }
            if (rawLink == MermaidChatImageSource && resolvedVisit == null) return null
            val stateKey = sourceNav.inlineArtifactPageKey() ?: return null
            val ownerPage = mainPage(WorkspaceTarget.Chat(entry.threadId))
            val opensImage =
                resolvedVisit?.opensImage
                    ?: (artifactModel.knownArtifactKind(resolvedLink, entry.threadId) ==
                        ArtifactKind.Image)
            return WorkspaceDetailPage.InlineArtifact(
                stateKey = stateKey,
                ownerKey = ownerPage.key,
                link = resolvedLink,
                threadId = entry.threadId,
                visit = resolvedVisit,
                opensImage = opensImage,
            )
        }
        return mainPage(WorkspaceTarget.Chat(entry.threadId))
    }
    fun contextualBackPage(): WorkspaceDetailPage? {
        if (linkedFrom != null) return null
        val recoveryOrigin = recoveryNewChatOrigin
        return when {
            recoveryOrigin != null && target is WorkspaceTarget.NewChat ->
                mainPage(navigationTarget(recoveryOrigin))
            returnsToForYou -> mainPage(WorkspaceTarget.ForYou)
            artifactSource != null -> WorkspaceDetailPage.Hub(HubDetailKind.Artifact)
            else -> null
        }
    }
    val mainRoute = detailRoute.copy(page = mainDetailPage)
    val linkAncestorRoutes: List<WorkspaceDetailRoute> =
        buildLinkAncestorRoutes(
            linkReturns = linkReturns,
            linkDepth = linkDepth,
            linkGeneration = linkGeneration,
            currentMainKey = mainRoute.key,
            resolvePage = ::resolveLinkReturnPage,
            mainPage = { mainPage(it) },
        )
    val baseDetailAncestors: List<WorkspaceDetailRoute> =
        if (linkReturns.isNotEmpty()) {
            linkAncestorRoutes
        } else {
            listOfNotNull(
                contextualBackPage()
                    ?.takeUnless { it.key == mainRoute.key }
                    ?.let { WorkspaceDetailRoute(it, linkDepth, linkGeneration) },
            )
        }
    val detailBackStack: List<WorkspaceDetailRoute> =
        when (detailPage) {
            is WorkspaceDetailPage.Hub -> listOf(detailRoute)
            is WorkspaceDetailPage.Main ->
                deduplicateBackStack(baseDetailAncestors + detailRoute, WorkspaceDetailRoute::key)
            is WorkspaceDetailPage.FullCode,
            is WorkspaceDetailPage.InlineArtifact,
            is WorkspaceDetailPage.DraftPreview,
            is WorkspaceDetailPage.Resources,
            is WorkspaceDetailPage.Find ->
                deduplicateBackStack(
                    baseDetailAncestors + mainRoute + detailRoute,
                    WorkspaceDetailRoute::key,
                )
        }
    val detailBackSuppressed =
        settings != null ||
            directTool ||
            activeShare != null ||
            expandedCode ||
            managingChatConnectors
    val detailBackAction: (() -> Unit)? =
        if (detailBackSuppressed || detailBackStack.size <= 1) {
            null
        } else {
            when (detailPage) {
                is WorkspaceDetailPage.FullCode -> ::closeCodeReader
                is WorkspaceDetailPage.InlineArtifact -> ({ closeResources(returnToCard = true) })
                is WorkspaceDetailPage.DraftPreview -> ({
                        composer?.closeDraftPreview(restoreFocus = true)
                    })
                is WorkspaceDetailPage.Resources -> ({ closeResources(returnToActions = true) })
                is WorkspaceDetailPage.Find -> if (!searchOwnsFallbackBack) ::back else null
                is WorkspaceDetailPage.Main ->
                    // Pages above a Find match can still preview the conversation.
                    if (!searchOwnsFallbackBack && findVisit?.target == null) ::back else null
                is WorkspaceDetailPage.Hub -> null
            }
        }
    val panePredictiveBack =
        when {
            !workspaceActive -> null
            expandedCode -> WorkspacePaneBack(WorkspacePane.Start, ::closeCodeReader)
            phoneHubBack == HubDetailKind.Artifact ->
                WorkspacePaneBack(WorkspacePane.Start, ::closeHubArtifactDetail)
            phoneHubBack == HubDetailKind.Connector && !connectorPermissionsOpen ->
                WorkspacePaneBack(
                    if (managingChatConnectors) WorkspacePane.ContextualHub
                    else WorkspacePane.Start,
                    ::closeHubConnectorDetail,
                )
            phoneHubBack == HubDetailKind.Workflow &&
                !managingChatConnectors &&
                !workflowGuardActive ->
                WorkspacePaneBack(WorkspacePane.Start, ::closeHubWorkflowDetail)
            phonePage &&
                searchActive &&
                managingChatConnectors &&
                selectedHubDetail == null &&
                !workflowGuardActive -> WorkspacePaneBack(WorkspacePane.Detail, ::closeSearch)
            phoneDetailReturnsToStart -> WorkspacePaneBack(WorkspacePane.Start, ::back)
            else -> null
        }
    val directConnectorPermissionsOwnBack =
        when (screen) {
            is WorkspaceScreen.DirectConnector ->
                if (screen.openPermissions) {
                    val ownsBack by
                        remember(connectorNavigation, directPermissionTime) {
                            derivedStateOf(structuralEqualityPolicy()) {
                                val state = connectorNavigation?.value
                                directPermissionTime != null &&
                                    state != null &&
                                    (state.permissionSave == ConnectorPermissionSave.Saving ||
                                        state.permissionSavePlan(directPermissionTime) != null)
                            }
                        }
                    ownsBack
                } else {
                    connectorPermissionsOpen
                }
            else -> false
        }
    val outerBackStack: List<WorkspaceScreen> =
        when (screen) {
            is WorkspaceScreen.DirectConnector -> {
                val ancestors =
                    if (workflowConnectorVisit != null && opensWorkflowDirectly(workflowRoute)) {
                        listOf(
                            WorkspaceScreen.Workspace(workspaceDepth),
                            WorkspaceScreen.DirectWorkflow(workflowRoute, workflowDepth),
                        )
                    } else {
                        listOf(WorkspaceScreen.Workspace(workspaceDepth))
                    }
                deduplicateBackStack(ancestors + screen, WorkspaceScreen::key)
            }
            is WorkspaceScreen.DirectWorkflow ->
                listOf(WorkspaceScreen.Workspace(workspaceDepth), screen)
            is WorkspaceScreen.Settings -> {
                val base = WorkspaceScreen.Workspace(workspaceDepth)
                val overview =
                    WorkspaceScreen.Settings(SettingsDestination.Overview, workspaceDepth)
                        .takeUnless { navigation.settingsReturnDirectly }
                val ancestors =
                    when (screen.page) {
                        SettingsDestination.Overview,
                        SettingsDestination.Instructions -> listOf(base)
                        SettingsDestination.OpenSourceLicenseDetail ->
                            listOfNotNull(
                                base,
                                overview,
                                WorkspaceScreen.Settings(
                                    SettingsDestination.OpenSourceLicenses,
                                    workspaceDepth,
                                ),
                            )
                        SettingsDestination.FeatureSwitches ->
                            listOfNotNull(
                                base,
                                overview,
                                WorkspaceScreen.Settings(
                                    SettingsDestination.DeveloperOptions,
                                    workspaceDepth,
                                ),
                            )
                        else -> listOfNotNull(base, overview)
                    }
                deduplicateBackStack(ancestors + screen, WorkspaceScreen::key)
            }
            is WorkspaceScreen.Workspace -> {
                val returnRoute = workflowReturnRoute().takeIf { chatFromWorkflows }
                if (
                    returnRoute != null &&
                        opensWorkflowDirectly(
                            returnRoute,
                            searchOpen = workflowOrigin.search.isOpen,
                        )
                ) {
                    listOf(WorkspaceScreen.DirectWorkflow(returnRoute, workflowDepth), screen)
                } else {
                    listOf(screen)
                }
            }
        }
    val outerBackAction: (() -> Unit)? =
        if (outerBackStack.size <= 1) {
            null
        } else {
            when (screen) {
                is WorkspaceScreen.DirectConnector ->
                    if (directConnectorPermissionsOwnBack) {
                        null
                    } else {
                        {
                            focus.clearFocus()
                            keyboard?.hide()
                            connectors?.select(null)
                            leaveDirectConnector()
                        }
                    }
                is WorkspaceScreen.DirectWorkflow ->
                    if (!workflowGuardActive) ({ closeWorkflows() }) else null
                is WorkspaceScreen.Settings -> if (settingsPredictiveBackEnabled) ::back else null
                is WorkspaceScreen.Workspace ->
                    if (
                        !searchActive &&
                            activeShare == null &&
                            findVisit == null &&
                            detailPage == mainDetailPage &&
                            linkedFrom == null &&
                            recoveryNewChatOrigin == null &&
                            !returnsToForYou &&
                            artifactSource == null
                    ) {
                        ::back
                    } else {
                        null
                    }
            }
        }
    val fallbackBackEnabled =
        !directTool &&
            activeShare == null &&
            outerBackAction == null &&
            panePredictiveBack == null &&
            detailBackAction == null &&
            !searchPredictiveBackEnabled &&
            !connectorPermissionsOpen &&
            !hubWorkflowHandlesBack &&
            (codeVisible ||
                settings != null ||
                showWorkspaceBack ||
                searchActive ||
                findVisit != null)
    // A same-chat jump changes the return stack even when both routes use ordinary Back.
    key(screen, detailRoute) {
        LiveDestinationBackHandler(fallbackBackEnabled) {
            if (codeVisible) closeCodeReader()
            else if (searchActive && selectedHubDetail == HubDetailKind.Artifact)
                closeHubArtifactDetail()
            else if (searchActive && selectedHubDetail == HubDetailKind.Connector)
                closeHubConnectorDetail()
            else if (searchOwnsFallbackBack) closeSearch() else back()
        }
    }
    LiveDestinationBackHandler(enabled = shareVisit != null, onBack = ::finishShare)
    val searchMessageAnchor =
        navigation.searchMessageAnchor.takeIf {
            artifactSource == null && navigation.target == target
        }
    val expandedCodeVisit = codeVisit?.takeIf { expandedCode }
    val lastExpandedCodeVisit = retainLivePageContent(expandedCodeVisit != null, expandedCodeVisit)
    val retainedCodeVisit = expandedCodeVisit ?: lastExpandedCodeVisit
    val latestExpandedCode = rememberUpdatedState(expandedCode)
    val latestPaneCodeVisit = rememberUpdatedState(paneCodeVisit)
    val fullCodeReader =
        rememberConversationFullCode(
            codeReading.visit,
            ::closeCodeReader,
            codeReading::toggleExpanded,
        )
    fun workspaceContent(): @Composable () -> Unit = {
        val showingWorkspaceChatList = showList && !workspaceSearchOpen
        Column(Modifier.fillMaxSize()) {
            if (
                !showingWorkspaceChatList &&
                    !(workspaceSearchOpen && (showList || phoneHubDetailVisible)) &&
                    startupRecovery != null
            ) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    startupRecovery()
                }
            }
            WorkspaceTwoPaneLayout(
                listWidth = listWidth,
                showList = showList,
                showDetail =
                    hubShowingDirectoryDetail ||
                        wideWelcome ||
                        codeVisit != null ||
                        (!workspaceSearchOpen && target != WorkspaceTarget.List) ||
                        (chats != null && listWidth != null && !managingChatConnectors),
                contextualHub = managingChatConnectors,
                hubDetail = phoneHubDetailVisible,
                hubImagePreview =
                    activeHubDetailKind == HubDetailKind.Artifact &&
                        openingHubMode == ArtifactPreviewMode.Image,
                composerKey =
                    if (managingChatConnectors) chatConnectorVisit?.composerKey
                    else activeComposerKey,
                showingFullCode = codeVisit != null,
                animateNavigation = animateNavigation,
                predictiveBack = panePredictiveBack,
                expandedCodeContent = { modifier ->
                    if (
                        retainedCodeVisit != null &&
                            latestPaneCodeVisit.value == null &&
                            listOwner != null
                    ) {
                        Box(modifier) {
                            fullCodeReader(
                                listOwner.history,
                                runPresentation()?.presentation,
                                retainedCodeVisit,
                                true,
                            )
                        }
                    }
                },
                list = { listModifier ->
                    val interactive = LocalDestinationInteractive.current
                    val listSearch =
                        workspaceSearchOpen ||
                            !interactive &&
                                target != WorkspaceTarget.List &&
                                artifactSource == null &&
                                returnSearchRoute().isOpen
                    val transition =
                        if (listSearch || showHomeToolbar || !interactive) {
                            rememberWorkspaceSearchTransition(
                                listSearch,
                                ownsBack = searchPredictiveBackEnabled,
                                animateNavigation = animateNavigation,
                                closeSearch = ::closeSearch,
                            )
                        } else null
                    WorkspaceSearchPane(
                        transition = transition,
                        liveSearch = listSearch,
                        modifier =
                            if (listSearch) {
                                listModifier
                                    .observeReturnFocus(
                                        activeHubSearch.returnFocus,
                                        active =
                                            interactive &&
                                                hubSelectedArtifactId == null &&
                                                workflowRoute.id == null &&
                                                hubSelectedConnectorSlug == null,
                                    )
                                    .testTag("chat_search")
                            } else listModifier,
                        toolbar = { transition ->
                            WorkspaceListSearchToolbar(
                                widthDp = window.width,
                                listWidth = listWidth,
                                transition = transition,
                                liveSearch = listSearch,
                                avatar = workspaceAvatar,
                                searchBack = {
                                    WorkspaceSearchBackButton(::closeSearch)
                                },
                                field = { modifier, search ->
                                    if (search) {
                                        val savingPermissions by
                                            remember(connectorNavigation, selectedHubDetail) {
                                                derivedStateOf(structuralEqualityPolicy()) {
                                                    selectedHubDetail == HubDetailKind.Connector &&
                                                        connectorNavigation?.value?.let {
                                                            it.permissionsOpen &&
                                                                it.permissionSave ==
                                                                    ConnectorPermissionSave.Saving
                                                        } == true
                                                }
                                            }
                                        WorkspaceHubSearchField(
                                            modifier,
                                            retainLivePageContent(listSearch, activeHubSearch),
                                            searchInputFocus,
                                            enabled =
                                                !savingPermissions &&
                                                    workflowGuards?.let {
                                                        !it.editing && !it.writing
                                                    } != false,
                                            focusOnEntry = focusSearch,
                                            onFocused = {
                                                focusSearch = false
                                            },
                                            onInputFocusGained = {
                                                // A late Find result must
                                                // yield to focus in
                                                // this pane.
                                                findVisit?.returnFocus?.cancel()
                                            },
                                        )
                                    } else {
                                        WorkspaceSearchEntry(
                                            modifier,
                                            searchEntryFocus,
                                            onSearchFocusChanged = {
                                                searchEntryFocused = it
                                            },
                                            openSearch = ::openSearch,
                                        )
                                        LaunchedWhenInteractive(
                                            chatFromWorkflows,
                                            restoreSearchFocus,
                                        ) {
                                            if (restoreSearchFocus) {
                                                restoreSearchFocus = false
                                                searchEntryFocus.requestFocus()
                                            }
                                        }
                                    }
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
                                connectorFilter =
                                    retainLivePageContent(listSearch, connectorBrowseFilter),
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
                                createError =
                                    workflowDraftError?.takeIf { it.workflowId == null }?.message,
                                onSelectType = { next ->
                                    val defersUntilDiscard =
                                        workflows?.state?.value?.editing?.draft?.changed == true ||
                                            activeHubConnectorPermissions()
                                                ?.permissionSavePlan(
                                                    Clock.System.now(),
                                                ) != null
                                    guardHubEdit {
                                        when (next) {
                                            WorkspaceSearchType.Artifacts -> {
                                                clearHubDetails(
                                                    keepArtifact = true,
                                                )
                                                val searchArtifact = navigation.artifacts
                                                if (searchArtifact?.searchResultId != null) {
                                                    if (searchArtifact.sourceId != null) {
                                                        hubChatReturn.clearPending()
                                                    }
                                                    artifactPage.selectedId =
                                                        searchArtifact.searchResultId
                                                    artifactPage.catalogOpening =
                                                        ArtifactCatalogOpening(
                                                            ArtifactQuery(
                                                                artifactPage.filter,
                                                                activeHubSearch.keyword,
                                                            ),
                                                            searchArtifact.searchResultMode,
                                                        )
                                                    navigation =
                                                        navigation.copy(
                                                            artifacts = null,
                                                        )
                                                }
                                            }
                                            WorkspaceSearchType.Workflows ->
                                                clearHubDetails(
                                                    keepWorkflow = true,
                                                )
                                            WorkspaceSearchType.Connectors ->
                                                clearHubDetails(
                                                    keepConnector = true,
                                                )
                                            else -> clearHubDetails()
                                        }
                                        activeHubSearch.selectType(next)
                                        if (defersUntilDiscard) {
                                            if (
                                                next == WorkspaceSearchType.Messages &&
                                                    activeHubSearch.keyword.isEmpty()
                                            ) {
                                                focusSearch = true
                                            } else {
                                                releaseSearchFocus()
                                            }
                                        }
                                    }
                                },
                                guardResultNavigation = {
                                    guardHubEdit(it)
                                },
                                actionErrors = { searchSnackbar ->
                                    listOf(
                                        listNavigationError
                                            ?.takeIf { searchPaneVisible }
                                            ?.let { error ->
                                                PaneFeedbackError(
                                                    error.order,
                                                ) {
                                                    PaneFeedbackFailure(
                                                        searchSnackbar,
                                                        error,
                                                        error.value,
                                                    ) {
                                                        listNavigationErrors.removeAll {
                                                            it.receipt == error
                                                        }
                                                    }
                                                }
                                            },
                                        chats?.let {
                                            chatRowFailureError(
                                                it,
                                                listState.value.rowActionFailures.firstOrNull {
                                                    failure ->
                                                    failure.feedbackInSearch
                                                },
                                                searchSnackbar,
                                            )
                                        },
                                    )
                                },
                                onOpenChat = {
                                    leaveWorkflowChat()
                                    openChat(it, fromSearch = true)
                                },
                                onOpenMessage = ::openSearchMessage,
                                onOpenSearchWorkflow = { hit ->
                                    releaseSearchFocus()
                                    if (hit.id != workflowRoute.id) {
                                        removeSavedWorkflowDetail(
                                            workflowRoute.id,
                                        )
                                    }
                                    clearHubDetails(keepWorkflow = true)
                                    workflowDraftError = null
                                    replaceHubWorkflowOrigin()
                                    changeWorkflowRoute(
                                        workflowRoute.copy(
                                            mode = WorkflowsMode.Directory,
                                            id = hit.id,
                                            tab = WorkflowTab.Instructions,
                                            draftReturn = null,
                                            sourceReturnRow = null,
                                            triggerSource = null,
                                        ),
                                    )
                                },
                                onOpenSearchArtifact = ::openSearchArtifact,
                                onOpenSearchConnector = { hit ->
                                    releaseSearchFocus()
                                    clearHubDetails(keepConnector = true)
                                    connectorDirectory.slug = hit.slug
                                    connectors?.select(hit.slug, hit.entry)
                                },
                                onSelectArtifactFilter = { next ->
                                    if (artifactPage.filter != next) {
                                        artifactPage.filter = next
                                        artifactReturnFocus.cancel()
                                        artifactPosition.requestScrollToItem(0)
                                        artifacts?.query(
                                            ArtifactQuery(
                                                next,
                                                activeHubSearch.keyword,
                                            ),
                                            debounce = false,
                                        )
                                    }
                                },
                                onSelectArtifactItem = { item, visit ->
                                    guardHubEdit {
                                        activeHubSearch.cancelComposition()
                                        artifactReturnFocus.cancel()
                                        val previousId =
                                            navigation.artifacts?.searchResultId
                                                ?: artifactPage.selectedId
                                        if (item.id != previousId) {
                                            removeSavedArtifactPreview(
                                                previousId,
                                            )
                                        }
                                        clearHubDetails(keepArtifact = true)
                                        val row =
                                            artifactPosition.layoutInfo.visibleItemsInfo
                                                .firstOrNull {
                                                    it.key == item.id
                                                }
                                        artifactPage.openingRow = row?.let {
                                            DirectoryOpeningRow(
                                                it.index,
                                                it.offset,
                                            )
                                        }
                                        artifactPage.catalogOpening =
                                            ArtifactCatalogOpening(
                                                artifactVisibleQuery,
                                                item.kind.previewMode(),
                                            )
                                        if (
                                            listWidth == null ||
                                                returnInputMode.inputMode != InputMode.Keyboard
                                        ) {
                                            focus.clearFocus()
                                        }
                                        keyboard?.hide()
                                        hubChatReturn.clearPending()
                                        artifacts?.showArtifactVisit(visit)
                                        artifactPage.selectedId = item.id
                                        artifactPage.restoreSourceArtifactId = null
                                        artifacts?.select(item.id, item)
                                    }
                                },
                                onSelectWorkflowScope = { next ->
                                    if (next != workflowRoute.scope) {
                                        workflowDirectoryPosition.requestScrollToItem(0)
                                        changeWorkflowRoute(
                                            workflowRoute.copy(
                                                scope = next,
                                            ),
                                        )
                                    }
                                },
                                onSelectWorkflowItem = { workflowId ->
                                    guardHubEdit {
                                        activeHubSearch.cancelComposition()
                                        workflowReturnFocus.cancel()
                                        clearHubDetails(keepWorkflow = true)
                                        val row =
                                            workflowDirectoryPosition.layoutInfo.visibleItemsInfo
                                                .firstOrNull {
                                                    it.key == workflowId
                                                }
                                        workflowOpeningRow = row?.let {
                                            DirectoryOpeningRow(
                                                it.index,
                                                it.offset,
                                            )
                                        }
                                        if (
                                            listWidth == null ||
                                                returnInputMode.inputMode != InputMode.Keyboard
                                        ) {
                                            focus.clearFocus()
                                        }
                                        keyboard?.hide()
                                        replaceHubWorkflowOrigin()
                                        if (workflowId != workflowRoute.id) {
                                            removeSavedWorkflowDetail(
                                                workflowRoute.id,
                                            )
                                            workflowDraftError = null
                                            changeWorkflowRoute(
                                                workflowRoute.copy(
                                                    mode = WorkflowsMode.Directory,
                                                    id = workflowId,
                                                    tab = WorkflowTab.Instructions,
                                                    draftReturn = null,
                                                    sourceReturnRow = null,
                                                    triggerSource = null,
                                                ),
                                            )
                                        }
                                    }
                                },
                                onCreateWorkflow = { focused ->
                                    workflowDraft(
                                        "$workflowCreationPrompt\n\n",
                                        draftReturn =
                                            WorkflowDraftReturn(
                                                WorkflowDraftAction.Create,
                                                focused,
                                            ),
                                    )
                                },
                                onWorkflowDraftFocusRestored = {
                                    workflowRoute =
                                        workflowRoute.copy(
                                            draftReturn = null,
                                        )
                                },
                                onSelectConnectorConnectedOnly = { next ->
                                    if (connectorDirectory.connected != next) {
                                        connectorOpeningRow = null
                                        connectorPosition.requestScrollToItem(0)
                                        connectorDirectory.connected = next
                                    }
                                },
                                onSelectConnectorCategory = { next ->
                                    if (connectorDirectory.category != next) {
                                        connectorOpeningRow = null
                                        connectorPosition.requestScrollToItem(0)
                                        connectorDirectory.category = next
                                    }
                                },
                                onSelectConnectorItem = { entry ->
                                    guardHubEdit {
                                        activeHubSearch.cancelComposition()
                                        connectorReturnFocus.cancel()
                                        clearHubDetails(
                                            keepConnector = true,
                                        )
                                        val row =
                                            connectorPosition.layoutInfo.visibleItemsInfo
                                                .firstOrNull {
                                                    it.key == "connector-${entry.slug}"
                                                }
                                        connectorOpeningRow = row?.let {
                                            DirectoryOpeningRow(
                                                it.index,
                                                it.offset,
                                            )
                                        }
                                        if (
                                            listWidth == null ||
                                                returnInputMode.inputMode != InputMode.Keyboard
                                        ) {
                                            focus.clearFocus()
                                        }
                                        keyboard?.hide()
                                        connectorDirectory.slug = entry.slug
                                        connectors?.select(
                                            entry.slug,
                                            entry,
                                        )
                                    }
                                },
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
                                awaitingProjectChildren = awaitingProjectChildren,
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
                                onOpenChat = {
                                    if (target != WorkspaceTarget.Chat(it.id)) leaveWorkflowChat()
                                    openChat(it)
                                },
                                onOpenProvisionalChat = ::openProvisionalChat,
                                onRowAction = { id, action ->
                                    rowAction(id, action)
                                },
                                onRequestMove = {
                                    requestMove(it, fromList = true)
                                },
                                onMoveFocusFinished = { request ->
                                    if (moveFocus == request) moveFocus = null
                                },
                                onRenameFocusFinished = ::finishRenameFocus,
                                onConfirmProjectDelete = { id ->
                                    confirmingProjectDelete = id
                                },
                                onNewChat = { startNewChat(it) },
                                onOpenForYou = {
                                    cancelNotificationRouting()
                                    leaveWorkflowChat()
                                    clearConversationLinks()
                                    closeResources()
                                    closeFind()
                                    if (artifactSource != null) {
                                        resetHubTransientState()
                                        clearArtifactSelection()
                                    }
                                    resetSearchOnExit(SearchRoute.Closed)
                                    navigation =
                                        navigation.copy(
                                            target = WorkspaceTarget.ForYou,
                                            search = SearchRoute.Closed,
                                            forYouReturnThread = null,
                                            searchMessageAnchor = null,
                                        )
                                },
                            )
                        }
                    }
                },
                detail =
                    workspaceDetailContent(
                        backStack = detailBackStack,
                        animate =
                            animateNavigation &&
                                !expandedCode &&
                                !conversationMissing &&
                                !lostInMemoryArtifactPreview,
                        onBack = detailBackAction,
                    ) detailPane@{ page ->
                        val interactive = LocalDestinationInteractive.current
                        if (page is WorkspaceDetailPage.Hub) {
                            when (page.kind) {
                                HubDetailKind.Workflow -> {
                                    // Retain hub route across the phone Pop exit after selection
                                    // clears.
                                    val route =
                                        retainLivePageContent(interactive, displayedWorkflowRoute)
                                    val workflowId = route.id
                                    val workflowContent: @Composable () -> Unit = {
                                        WorkflowDetailHost(
                                            model = workflows,
                                            state =
                                                workflows
                                                    ?.state
                                                    ?.collectAsStateWithLifecycle()
                                                    ?.value,
                                            actionsEnabled = workspaceReady,
                                            startupRecovery =
                                                startupRecovery.takeIf {
                                                    chats == null
                                                },
                                            route = route,
                                            changeRoute = {
                                                if (
                                                    it.id != workflowRoute.id &&
                                                        workflowDraftError?.workflowId != null
                                                ) {
                                                    workflowDraftError = null
                                                }
                                                changeWorkflowRoute(
                                                    it.copy(
                                                        draftReturn = null,
                                                    ),
                                                )
                                            },
                                            positions = workflowPositions,
                                            wide = listWidth != null,
                                            timezone = workflowTimezone,
                                            handoffPending = handoffPending,
                                            useError =
                                                workflowDraftError
                                                    ?.takeIf {
                                                        it.workflowId == workflowId
                                                    }
                                                    ?.message,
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
                                            onBack = ::closeHubWorkflowDetail,
                                            onUse = { detail, focused ->
                                                workflowDraft(
                                                    "/${detail.name} ",
                                                    detail.id,
                                                    draftReturn =
                                                        WorkflowDraftReturn(
                                                            WorkflowDraftAction.Use,
                                                            focused,
                                                        ),
                                                )
                                            },
                                            onDraftFocusRestored = {
                                                workflowRoute =
                                                    workflowRoute.copy(
                                                        draftReturn = null,
                                                    )
                                            },
                                            onViewConnection =
                                                if (canOpenConnectors) {
                                                    { slug, ruleId ->
                                                        focus.clearFocus()
                                                        keyboard?.hide()
                                                        workflowConnectionReturn = null
                                                        workflowConnectorVisit =
                                                            WorkflowConnectorVisit(
                                                                slug,
                                                                ruleId,
                                                            )
                                                    }
                                                } else null,
                                            connectionReturn = workflowConnectionReturn,
                                            onConnectionFocusRestored = {
                                                workflowConnectionReturn = null
                                            },
                                            pendingDiscardAction = pendingHubDiscard,
                                            onClearPendingDiscard = {
                                                pendingHubDiscard = null
                                            },
                                            handleSystemBack = hubWorkflowHandlesBack,
                                            handleRootBack =
                                                listWidth != null || managingChatConnectors,
                                        )
                                    }
                                    if (workflowId != null) {
                                        workflowPageState.Content(
                                            "workflow:$workflowId",
                                            retain = { retainWorkflowPage(workflowId) },
                                            content = workflowContent,
                                        )
                                    } else {
                                        workflowContent()
                                    }
                                }
                                HubDetailKind.Connector -> {
                                    // Retain selected connector slug across the phone Pop exit.
                                    val selectedConnector =
                                        retainLivePageContent(interactive, hubSelectedConnectorSlug)
                                    ConnectorDetailHost(
                                        model = connectors,
                                        state =
                                            connectors
                                                ?.uiState
                                                ?.collectAsStateWithLifecycle()
                                                ?.value ?: remember { ConnectorUiState() },
                                        selected = selectedConnector,
                                        filter = connectorBrowseFilter,
                                        connectedOnly = connectorDirectory.connected,
                                        wide = listWidth != null,
                                        detailAnnouncements = connectorDetailAnnouncements,
                                        actionsEnabled = workspaceReady,
                                        startupRecovery =
                                            startupRecovery.takeIf {
                                                chats == null
                                            },
                                        onBack = ::closeHubConnectorDetail,
                                        pendingPermissionExit = pendingPermissionExit,
                                        dismissPermissionExit = { pendingPermissionExit = null },
                                    )
                                }
                                HubDetailKind.Artifact -> {
                                    // Retain opening state across the phone Pop exit after clearing
                                    // selection because Compose updates this lambda's captures
                                    // live.
                                    val previewVisit =
                                        retainLivePageContent(interactive, artifactVisit)
                                    val retainedArtifactId =
                                        retainLivePageContent(interactive, detailHubArtifactId)
                                    val retainedFromAllSearch =
                                        retainLivePageContent(
                                            interactive,
                                            detailArtifactFromAllSearch,
                                        )
                                    val retainedOpeningMode =
                                        retainLivePageContent(interactive, openingHubMode)
                                    val artifactContent: @Composable () -> Unit = {
                                        ArtifactDetailPane(
                                            model = artifacts,
                                            page = previewVisit.page,
                                            selectedId = retainedArtifactId,
                                            fromAllSearch = retainedFromAllSearch,
                                            openingMode = retainedOpeningMode,
                                            wide = listWidth != null,
                                            saveLauncher = artifactSaveLauncher,
                                            threads = threads,
                                            onBack = ::closeHubArtifactDetail,
                                            onSource = { request ->
                                                val source = request.chat
                                                leaveWorkflowChat()
                                                clearConversationLinks()
                                                closeResources()
                                                closeFind()
                                                codeReading.close()
                                                val promoted =
                                                    promoteManageConnectorsToOpenSearch(
                                                        keepCurrentArtifact = true,
                                                    )
                                                hubChatReturn.clearPending()
                                                linkPosition =
                                                    source.anchor?.let {
                                                        ConversationLinkPosition(
                                                            destination =
                                                                ConversationFindTarget(
                                                                    it.id,
                                                                    null,
                                                                    it.isRun,
                                                                ),
                                                        )
                                                    }
                                                conversations.open(source.threadId)
                                                navigation =
                                                    navigation.copy(
                                                        search =
                                                            if (promoted) SearchRoute.Open
                                                            else navigation.search,
                                                        artifacts =
                                                            (navigation.artifacts
                                                                    ?: ArtifactsDestination())
                                                                .copy(
                                                                    sourceId = source.threadId,
                                                                    documentOrigin = request.origin,
                                                                ),
                                                    )
                                            },
                                            startupRecovery =
                                                startupRecovery.takeIf {
                                                    chats == null
                                                },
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
                                                    navigation.artifacts?.searchResultId,
                                                )
                                            },
                                            content = artifactContent,
                                        )
                                    } else {
                                        artifactContent()
                                    }
                                }
                            }
                            return@detailPane
                        }
                        if (page is WorkspaceDetailPage.FullCode) {
                            if (!latestExpandedCode.value) {
                                fullCodeReader(
                                    checkNotNull(listOwner).history,
                                    runPresentation()?.presentation,
                                    page.visit,
                                    listWidth != null,
                                )
                            }
                            return@detailPane
                        }
                        if (page is WorkspaceDetailPage.InlineArtifact) {
                            if (chatArtifacts == null) return@detailPane
                            val inlineArtifactStateKey = page.stateKey
                            inlineArtifactPageState.Content(
                                inlineArtifactStateKey,
                                retain = {
                                    navigation.inlineArtifactPageKey() == inlineArtifactStateKey ||
                                        linkReturns.any {
                                            it.navigation.inlineArtifactPageKey() ==
                                                inlineArtifactStateKey
                                        }
                                },
                            ) {
                                val close = {
                                    closeResources(returnToCard = true)
                                }
                                val allowSource =
                                    retainLivePageContent(
                                        LocalDestinationInteractive.current,
                                        thread != null,
                                    )
                                val inlineSource = ::showArtifactSource.takeIf { allowSource }
                                if (page.visit != null) {
                                    ChatArtifactSequence(
                                        chatArtifacts,
                                        page.visit,
                                        listWidth != null,
                                        close,
                                        threads = threads,
                                        onSource = inlineSource,
                                        handleSystemBack = detailBackAction == null,
                                        chatReturn = chatDocumentReturn,
                                    )
                                } else {
                                    ChatArtifactLinkPreview(
                                        chatArtifacts,
                                        page.link,
                                        listWidth != null,
                                        onClose = close,
                                        threadId = page.threadId,
                                        threads = threads,
                                        onSource = inlineSource,
                                        handleSystemBack = detailBackAction == null,
                                        chatReturn = chatDocumentReturn,
                                    )
                                }
                            }
                            return@detailPane
                        }
                        if (page is WorkspaceDetailPage.DraftPreview) {
                            if (composer == null) return@detailPane
                            WorkspaceDraftPreviewPage(
                                composer = composer,
                                page = page,
                                wide = listWidth != null,
                                handleSystemBack = detailBackAction == null,
                            )
                            return@detailPane
                        }
                        if (page is WorkspaceDetailPage.Resources) {
                            if (chatArtifacts == null || chats == null) return@detailPane
                            val resourcesId = page.threadId
                            val history = chats.history
                            val resourcesHistory by
                                remember(history, resourcesId) { history.observe(resourcesId) }
                                    .collectAsStateWithLifecycle()
                            if (LocalDestinationInteractive.current) {
                                LifecycleResumeEffect(history, resourcesId) {
                                    history.invalidate(resourcesId)
                                    onPauseOrDispose {}
                                }
                            }
                            val availableChats =
                                remember(threads) {
                                    threads
                                        .filter { it.hidden != true }
                                        .associate { it.id to it.title }
                                }
                            resourcesPageState.Content(
                                resourcesPageKey(resourcesId),
                                retain = {
                                    navigation.chatResourcesId == resourcesId ||
                                        linkReturns.any {
                                            it.navigation.chatResourcesId == resourcesId
                                        }
                                },
                            ) {
                                ChatArtifactResources(
                                    chatArtifacts,
                                    resourcesId,
                                    listWidth != null,
                                    onClose = {
                                        closeResources(
                                            returnToActions = true,
                                        )
                                    },
                                    history =
                                        resourcesHistory.takeIf {
                                            it.thread?.id == resourcesId ||
                                                it.phase == HistoryPhase.Missing
                                        } ?: ConversationUiState(),
                                    resourceFocusKey = linkFocusKey.takeIf { interactive },
                                    availableRelatedChats = availableChats,
                                    threads = threads,
                                    onSource = ::showArtifactSource,
                                    onResourceFocusTaken = {
                                        linkFocusKey = null
                                    },
                                    onOpenLink = { link, key ->
                                        openMessageLink(
                                            link,
                                            ConversationLinkSource(
                                                key,
                                                null,
                                            ),
                                        )
                                    },
                                    onOpenWorkflow =
                                        if (workflows != null) {
                                            { id, key ->
                                                openWorkflows(
                                                    id,
                                                    WorkflowTab.Automations,
                                                    key,
                                                )
                                            }
                                        } else null,
                                    handleRootBack = detailBackAction == null,
                                    chatReturn = chatDocumentReturn,
                                    retainedPreviewVisit = page.retainedPreviewVisit,
                                )
                            }
                            return@detailPane
                        }
                        if (page is WorkspaceDetailPage.Find) {
                            val visit = page.visit
                            Box(Modifier.fillMaxSize().imePadding()) {
                                ConversationFind(
                                    visit,
                                    history =
                                        retainLivePageContent(
                                            interactive,
                                            findHistory?.value?.takeIf {
                                                it.thread?.id == visit.threadId
                                            },
                                        ),
                                    onClose = {
                                        closeFind(returnToActions = true)
                                    },
                                )
                            }
                            return@detailPane
                        }
                        if (page !is WorkspaceDetailPage.Main) return@detailPane
                        val currentMain = page.target == target
                        val chatTarget = page.target as? WorkspaceTarget.Chat
                        val pageThread =
                            if (currentMain) actionableThread
                            else chatTarget?.let { threads.visibleChat(it.id) }
                        val pageDraft = draftTarget(page.target)
                        val pageShareVisit = shareVisit.takeIf { currentMain }
                        val pageReplyShare = replyShare.takeIf { currentMain }
                        val pageShareChromeConversation =
                            retainLivePageContent(currentMain, shareChromeConversation)
                        val pageConversationTitle = page.target != WorkspaceTarget.ForYou
                        val recoveryOrigin = recoveryNewChatOrigin.takeIf {
                            !currentMain && target is WorkspaceTarget.NewChat
                        }
                        val recoveryChatId = (recoveryOrigin?.target as? WorkspaceTarget.Chat)?.id
                        val recoveryBack =
                            recoveryOrigin != null &&
                                (recoveryOrigin.artifacts?.sourceId != null ||
                                    (recoveryChatId != null &&
                                        recoveryOrigin.forYouReturnThread == recoveryChatId))
                        val underlayLinkIndex =
                            if (!currentMain && chatTarget != null && linkedFrom != null) {
                                linkReturns.indexOfLast {
                                    it.threadId == chatTarget.id &&
                                        it.navigation.chatResourcesId == null &&
                                        it.navigation.chatArtifactLink == null
                                }
                            } else -1
                        val underlayReturn = linkReturns.getOrNull(underlayLinkIndex)
                        val underlayReturnBack =
                            underlayReturn != null &&
                                (underlayLinkIndex > 0 ||
                                    underlayReturn.navigation.artifacts?.sourceId != null ||
                                    chatFromWorkflows ||
                                    underlayReturn.navigation.forYouReturnThread ==
                                        underlayReturn.threadId)
                        val underlayReturnPreviewBack =
                            underlayReturn != null &&
                                ((underlayLinkIndex > 0 &&
                                    linkReturns[underlayLinkIndex - 1].fromPreview) ||
                                    (underlayLinkIndex == 0 &&
                                        underlayReturn.navigation.artifacts?.sourceId != null))
                        val pageShowsBack =
                            retainLivePageContent(
                                currentMain,
                                if (currentMain) showWorkspaceBack || findVisit?.target != null
                                else
                                    listWidth == null ||
                                        page.target == WorkspaceTarget.ForYou ||
                                        recoveryBack ||
                                        underlayReturnBack,
                            )
                        val pageBackLabel =
                            retainLivePageContent(
                                currentMain,
                                if (currentMain) {
                                    if (
                                        (artifactSource != null ||
                                            linkedFrom?.fromPreview == true) &&
                                            findVisit?.target == null
                                    )
                                        R.string.artifact_return_preview
                                    else UiR.string.back
                                } else if (
                                    recoveryOrigin?.artifacts?.sourceId != null ||
                                        underlayReturnPreviewBack
                                )
                                    R.string.artifact_return_preview
                                else UiR.string.back,
                            )
                        val liveBarActive = currentMain && shareVisit == null
                        val liveChrome =
                            if (currentMain) {
                                WorkspaceDetailChromeSnapshot(
                                    title = detailTitle(target, thread),
                                    barModel = barModel.takeIf { liveBarActive },
                                    projectSubtitle = projectSubtitle.takeIf { liveBarActive },
                                    queueCount =
                                        if (liveBarActive) queueCountState?.value ?: 0 else 0,
                                    hasToolbarActions = liveBarActive && actionableThread != null,
                                    forkSource = forkSource,
                                )
                            } else null
                        val retainedLiveChrome = retainLivePageContent(currentMain, liveChrome)
                        val pageChrome =
                            liveChrome
                                ?: retainedLiveChrome
                                ?: run {
                                    val underlayProjectId =
                                        (page.target as? WorkspaceTarget.NewChat)?.projectId
                                            ?: pageThread?.projectId
                                    val underlayProjectSubtitle = underlayProjectId?.let { id ->
                                        projects.firstOrNull { it.id == id }?.name
                                            ?: awaitingProjectChildren[id]?.name
                                    }
                                    val underlayConversationModel =
                                        if (chats != null && pageThread != null) {
                                            val edits by
                                                remember(listState, pageThread.id) {
                                                    derivedStateOf(structuralEqualityPolicy()) {
                                                        listState.value.conversationModelEdits[
                                                                pageThread.id,
                                                            ]
                                                    }
                                                }
                                            ConversationModelControls(chats, pageThread, edits)
                                        } else null
                                    val underlayBarModel =
                                        rememberChatModelPicker(
                                                defaultModel,
                                                underlayConversationModel,
                                                pageDraft,
                                                composerInput,
                                            )
                                            ?.takeIf {
                                                page.target != WorkspaceTarget.ForYou &&
                                                    workspaceReady &&
                                                    it.visible &&
                                                    it.selectionKnown &&
                                                    (pageDraft != null || pendingNewChat == null)
                                            }
                                    val underlayQueueCount =
                                        if (
                                            runControlModel != null &&
                                                runHistory != null &&
                                                pageThread != null
                                        ) {
                                            rememberConversationQueueCount(
                                                    runControlModel,
                                                    runHistory,
                                                    pageThread.id,
                                                )
                                                .value
                                        } else 0
                                    WorkspaceDetailChromeSnapshot(
                                        title = detailTitle(page.target, pageThread),
                                        barModel = underlayBarModel,
                                        projectSubtitle = underlayProjectSubtitle,
                                        queueCount = underlayQueueCount,
                                        hasToolbarActions = pageThread != null,
                                        forkSource =
                                            pageThread?.takeIf {
                                                workspaceReady &&
                                                    draftsLoaded &&
                                                    pageShareVisit == null &&
                                                    pageReplyShare == null
                                            },
                                    )
                                }
                        if (
                            (page.target != WorkspaceTarget.List || wideWelcome) &&
                                !(page.target == WorkspaceTarget.ForYou && compactForYouEditor)
                        ) {
                            if (currentMain) workspaceDetailBar(page.key)
                            else
                                WorkspaceDetailTopBar(
                                    title = pageChrome.title,
                                    titleActionModifier =
                                        pageChrome.barModel?.let {
                                            Modifier.chatModelSelector(it) {}
                                        },
                                    subtitle = {
                                        ChatModelSubtitle(
                                            pageChrome.barModel,
                                            pageChrome.projectSubtitle,
                                        )
                                    },
                                    titleStyle =
                                        if (pageConversationTitle) conversationTitleStyle
                                        else MaterialTheme.typography.titleLarge,
                                    onBack = if (pageShowsBack) ::back else null,
                                    backLabel = stringResource(pageBackLabel),
                                    horizontalInset =
                                        if (pageConversationTitle && window.width < 360) 8.dp
                                        else 12.dp,
                                    noBackTitleStartInset = if (listWidth == 344) 40.dp else 32.dp,
                                    actions =
                                        if (
                                            pageChrome.queueCount > 0 ||
                                                pageChrome.hasToolbarActions
                                        ) {
                                            {
                                                if (pageChrome.queueCount > 0) {
                                                    ConversationQueueButton(
                                                        pageChrome.queueCount,
                                                        onClick = {},
                                                    )
                                                }
                                                if (pageChrome.hasToolbarActions) {
                                                    ConversationToolbarActionsButton(onClick = {})
                                                }
                                            }
                                        } else null,
                                )
                        }
                        val contentWidth =
                            Modifier.widthIn(
                                max = ConversationContentMaxWidth,
                            )
                        Column(
                            Modifier.fillMaxWidth().weight(1f).imePadding(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) detail@{
                            if (page.target == WorkspaceTarget.ForYou) {
                                if (forYou != null && forYouState != null && composer != null)
                                    ForYouScreen(
                                        forYou,
                                        forYouState,
                                        composer,
                                        attachmentPicker,
                                        forYouPositions,
                                        editorState = forYouEditorState,
                                        wide = listWidth != null,
                                        compactEditor = compactForYouEditor,
                                        workflowOverlay = workflowOverlay,
                                        appBarHeight =
                                            if (compactForYouEditor) 0.dp else appBarHeight,
                                        openUploadedAttachment = openComposerAttachment,
                                        attachmentImages = chatArtifacts?.inlineImages,
                                    )
                                return@detail
                            }
                            val confirmedTarget = pageThread?.let {
                                ComposerTarget(
                                    threadId = it.id,
                                    projectId = it.projectId,
                                )
                            }
                            val composerTarget =
                                pageDraft
                                    ?: confirmedTarget
                                    ?: chatTarget
                                        ?.takeIf {
                                            currentMain &&
                                                awaitingCreatedChat &&
                                                !conversationMissing
                                        }
                                        ?.let {
                                            ComposerTarget(threadId = it.id)
                                        }
                            val hasComposer =
                                composerTarget != null &&
                                    composer != null &&
                                    (pageDraft != null || pendingNewChat == null)
                            var followup by
                                remember(chatTarget, confirmedTarget) {
                                    mutableStateOf<String?>(null)
                                }
                            Box(Modifier.fillMaxWidth().weight(1f)) {
                                // Keep the transcript mounted when the list confirms a first send.
                                val threadId =
                                    chatTarget?.id ?: provisionalId.takeIf { currentMain }
                                val destinationClearance =
                                    composerDestinationHeadroom(
                                        interactive = true,
                                    ) - ChatComposerTopInset
                                val newChatFeedback = conversationSnackbar.takeIf {
                                    currentMain &&
                                        firstSendFeedbackTarget != null &&
                                        !conversationFeedbackInOptions
                                }
                                if (threadId != null) {
                                    conversations.Content(threadId) {
                                        val workflowAccess =
                                            workflows
                                                .takeIf { chatTarget != null }
                                                ?.state
                                                ?.collectAsStateWithLifecycle()
                                        val canOpenWorkflow by
                                            remember(workflowAccess) {
                                                derivedStateOf(structuralEqualityPolicy()) {
                                                    workflowAccess?.value.allowsTriggerLinks
                                                }
                                            }
                                        val notificationPosition = linkPosition?.takeIf {
                                            currentMain &&
                                                chatTarget != null &&
                                                linkedFrom == null &&
                                                artifactSource == null &&
                                                it.destination?.isRun == true
                                        }
                                        ConversationRoute(
                                            checkNotNull(listOwner).history,
                                            threadId,
                                            listState,
                                            Modifier.fillMaxSize(),
                                            visible = LocalDestinationInteractive.current,
                                            composer = composer,
                                            historyAvailable =
                                                if (chatTarget == null) provisionalChat != null
                                                else if (currentMain) !awaitingCreatedChat
                                                else pageThread != null,
                                            controls = if (currentMain) runPresentation() else null,
                                            workflowOverlay = workflowOverlay,
                                            feedback =
                                                conversationSnackbar.takeIf {
                                                    visibleConversationId == threadId &&
                                                        !conversationFeedbackInOptions
                                                },
                                            feedbackBottomPadding =
                                                if (hasComposer && chatTarget != null)
                                                    8.dp - ChatComposerTopInset
                                                else 8.dp,
                                            restorePaneFocus = {
                                                resourcesFocus.requestFocus()
                                            },
                                            queueOpen = currentMain && queueOpen,
                                            queueOpenedFromKeyboard = queueOpenedFromKeyboard,
                                            queuePosition = queuePosition,
                                            dismissQueue = {
                                                queueOpenState?.value = false
                                            },
                                            overlayDismissEpoch = deepLinkEpoch,
                                            codeReading = codeReading.takeIf { chatTarget != null },
                                            readVisit =
                                                conversationReadVisit.takeIf { currentMain },
                                            modelOptions =
                                                defaultModel
                                                    ?.state
                                                    ?.collectAsStateWithLifecycle()
                                                    ?.value
                                                    ?.options,
                                            actionOrgId = actionOrgId,
                                            actionUserId = actionUserId,
                                            shareVisit = pageShareVisit,
                                            onShareReply =
                                                if (
                                                    chatTarget != null &&
                                                        workspaceReady &&
                                                        listOwner.conversationSharingAvailable
                                                ) {
                                                    { replyId ->
                                                        listOwner
                                                            .shareConversation(
                                                                threadId,
                                                                replyId,
                                                            )
                                                            .also { opened ->
                                                                if (opened)
                                                                    cancelNotificationRouting()
                                                            }
                                                    }
                                                } else null,
                                            shareReplyId = pageReplyShare?.replyId,
                                            forkReplyId =
                                                composer?.replyFork?.fork?.eventId.takeIf {
                                                    currentMain && chatTarget != null
                                                },
                                            onForkReply =
                                                if (
                                                    hasComposer &&
                                                        pageChrome.forkSource != null &&
                                                        pageChrome.forkSource.id == threadId
                                                ) {
                                                    { output ->
                                                        composer
                                                            .startFork(
                                                                pageChrome.forkSource,
                                                                output,
                                                            )
                                                            .also {
                                                                if (it) cancelNotificationRouting()
                                                            }
                                                    }
                                                } else null,
                                            usageAuthorized = workspaceReady,
                                            debugRunLinksEnabled = debugRunLinksEnabled,
                                            htmlPreviewEnabled = htmlPreviewEnabled,
                                            onFollowup =
                                                if (hasComposer && confirmedTarget != null) {
                                                    { prompt ->
                                                        followup = prompt
                                                    }
                                                } else null,
                                            artifactActions =
                                                if (chatTarget == null || pageThread != null)
                                                    conversationArtifactActions(threadId)
                                                else null,
                                            findTarget = findVisit?.target.takeIf { currentMain },
                                            linkPosition =
                                                linkPosition.takeIf {
                                                    currentMain && chatTarget != null
                                                },
                                            onLink =
                                                if (chatTarget != null)
                                                    { link, source ->
                                                        openMessageLink(link, source)
                                                    }
                                                else null,
                                            onBrowserUnavailable = ::reportBrowserUnavailable,
                                            onCopyFeedback = {
                                                copyFeedback.report(threadId, it)
                                            },
                                            canOpenTriggerLink = { link ->
                                                link !in unavailableTriggerLinks &&
                                                    when (link) {
                                                        is ConversationLink.Chat ->
                                                            threads.visibleChat(
                                                                link.threadId,
                                                            ) != null
                                                        is ConversationLink.Workflow ->
                                                            canOpenWorkflow
                                                        is ConversationLink.Mail,
                                                        is ConversationLink.Web -> true
                                                    }
                                            },
                                            linkFocusKey =
                                                linkFocusKey.takeIf {
                                                    currentMain && chatTarget != null
                                                },
                                            onLinkFocusRestored = {
                                                linkFocusKey = null
                                            },
                                            onLinkUnavailable =
                                                if (chatTarget == null) null
                                                else
                                                    linkedFrom
                                                        ?.takeIf { currentMain }
                                                        ?.let { source ->
                                                            { confirmed ->
                                                                returnFromUnavailableLink(
                                                                    source,
                                                                    confirmed,
                                                                )
                                                            }
                                                        }
                                                        ?: artifactSource
                                                            ?.takeIf { currentMain }
                                                            ?.let { sourceId ->
                                                                { _ ->
                                                                    returnFromUnavailableDocumentLink(
                                                                        sourceId,
                                                                    )
                                                                }
                                                            },
                                            onNotificationRunUnavailable =
                                                notificationPosition?.let { position ->
                                                    {
                                                        if (
                                                            navigation.target == chatTarget &&
                                                                linkPosition === position
                                                        ) {
                                                            linkPosition = null
                                                            showConversationNavigationError(
                                                                threadId,
                                                                missingMessage,
                                                            )
                                                        }
                                                    }
                                                },
                                            searchMessageAnchor =
                                                searchMessageAnchor.takeIf {
                                                    currentMain && chatTarget != null
                                                },
                                            onSearchMessageResolved = { anchor, found ->
                                                if (
                                                    navigation.target == chatTarget &&
                                                        navigation.searchMessageAnchor == anchor
                                                ) {
                                                    navigation =
                                                        navigation.copy(
                                                            searchMessageAnchor = null,
                                                        )
                                                    if (!found) {
                                                        showConversationNavigationError(
                                                            threadId,
                                                            missingMessage,
                                                        )
                                                    }
                                                }
                                            },
                                        ) { failure ->
                                            if (
                                                recovery != null &&
                                                    composer != null &&
                                                    confirmedTarget != null
                                            )
                                                AssistantRecoveryPanel(
                                                    recovery,
                                                    composer,
                                                    confirmedTarget,
                                                    failure = failure,
                                                    restoreOpenModelAccountsFocus =
                                                        if (
                                                            restoreModelAccountsFailureId ==
                                                                failure.id
                                                        ) {
                                                            {
                                                                restoreModelAccountsFailureId = null
                                                            }
                                                        } else null,
                                                    onOpenModelAccounts = { restore ->
                                                        restoreModelAccountsFailureId =
                                                            failure.id.takeIf {
                                                                restore
                                                            }
                                                        focus.clearFocus()
                                                        keyboard?.hide()
                                                        navigation =
                                                            navigation.copy(
                                                                settings =
                                                                    SettingsDestination
                                                                        .ModelAccounts,
                                                                settingsReturnDirectly = true,
                                                            )
                                                    },
                                                    onOpenClaude = {
                                                        openConversationWebLink(
                                                            "https://claude.ai",
                                                            confirmedTarget.threadId,
                                                        )
                                                    },
                                                    onOpenCredits = {
                                                        focus.clearFocus()
                                                        keyboard?.hide()
                                                        navigation =
                                                            navigation.copy(
                                                                settings =
                                                                    SettingsDestination
                                                                        .CreditBalance,
                                                                settingsReturnDirectly = true,
                                                            )
                                                    },
                                                    onNewChat = {
                                                        val origin = navigation
                                                        startNewChat(pageThread.projectId)
                                                        recoveryNewChatOrigin = origin
                                                    },
                                                    onChangeModel = {
                                                        openModelDirectly = true
                                                    },
                                                    listState = listState,
                                                )
                                            else
                                                ConversationFailureCard(
                                                    failure,
                                                )
                                        }
                                    }
                                } else if (pageDraft != null) {
                                    val welcome =
                                        contentWidth
                                            .align(
                                                Alignment.TopCenter,
                                            )
                                            .then(
                                                if (wideWelcome)
                                                    Modifier.testTag(
                                                        "workspace_new_chat",
                                                    )
                                                else Modifier,
                                            )
                                    NewConversationWelcome(
                                        welcome.padding(
                                            bottom = destinationClearance,
                                        ),
                                    )
                                }
                                if (newChatFeedback != null) {
                                    Box(
                                        Modifier.align(
                                            Alignment.BottomCenter,
                                        ),
                                    ) {
                                        WorkspaceFeedbackHost(
                                            newChatFeedback,
                                            Modifier.padding(
                                                    bottom = destinationClearance + 8.dp,
                                                )
                                                .testTag(
                                                    "conversation_feedback",
                                                ),
                                            manageTimeout = false,
                                        )
                                    }
                                }
                            }
                            if (pageReplyShare != null) {
                                ConversationShareSheet(
                                    pageReplyShare,
                                    workspaceName,
                                    onDone = ::finishShare,
                                )
                            }
                            ConversationShareChrome(
                                pageShareChromeConversation,
                                pageShareVisit != null,
                                Alignment.BottomCenter,
                                transitionKey = page.key,
                            ) { sharing ->
                                if (sharing) {
                                    val visit =
                                        retainLivePageContent(
                                            pageShareVisit != null,
                                            pageShareVisit,
                                        )
                                    if (visit != null) {
                                        ConversationShareActions(
                                            visit,
                                            workspaceName,
                                            onDone = ::finishShare,
                                        )
                                    }
                                } else if (hasComposer) {
                                    val composerId = chatTarget?.id ?: composerTarget.key
                                    conversations.ComposerContent(composerId) {
                                        ChatComposerField(
                                            composer,
                                            composerTarget,
                                            modifier = contentWidth,
                                            followup = followup,
                                            onFollowupInserted = {
                                                followup = null
                                            },
                                            beforeSend = {
                                                if (wideWelcome)
                                                    startNewChat(
                                                        null,
                                                        resetDestination = false,
                                                    )
                                            },
                                            sendAvailable =
                                                workspaceReady &&
                                                    (pageDraft != null || confirmedTarget != null),
                                            workspacePreparing = !workspaceReady,
                                            connectorOptions = composerConnectorOptions,
                                            manageConnectors = {
                                                manageChatConnectors(
                                                    composerTarget,
                                                    it,
                                                )
                                            },
                                            openConnectorPermissions = { slug ->
                                                manageChatConnectors(
                                                    composerTarget,
                                                    ConnectorAccountTarget(slug, null),
                                                    openPermissions = true,
                                                )
                                            },
                                            restoreConnectorPermissionFocus =
                                                if (
                                                    currentMain &&
                                                        connectorPermissionsReturnKey ==
                                                            composerTarget.key
                                                )
                                                    ({ connectorPermissionsReturnKey = null })
                                                else null,
                                            defaultModel =
                                                defaultModel.takeIf {
                                                    pageDraft != null || confirmedTarget != null
                                                },
                                            modelPicker = modelPicker.takeIf { currentMain },
                                            openModelDirectly = currentMain && openModelDirectly,
                                            onDirectModelOpened = { openModelDirectly = false },
                                            conversationSnackbar =
                                                conversationSnackbar.takeIf {
                                                    currentMain &&
                                                        (firstSendFeedbackTarget != null ||
                                                            visibleConversationId != null &&
                                                                visibleConversationId ==
                                                                    (chatTarget?.id
                                                                        ?: provisionalId))
                                                },
                                            onOptionsFeedbackInOverlay = {
                                                conversationFeedbackInOptions = it
                                            },
                                            onConnectorFeedbackInSheet = {
                                                connectorSheetVisible = it
                                            },
                                            attachmentPicker = attachmentPicker,
                                            openUploadedAttachment = openComposerAttachment,
                                            attachmentImages = chatArtifacts?.inlineImages,
                                            workflowOverlay = workflowOverlay,
                                            appBarHeight = appBarHeight,
                                            sendProjects =
                                                if (pageDraft != null) projects else null,
                                            dismissOverlaysToken = composerOverlayDismiss,
                                            dismissChatOptions =
                                                currentMain &&
                                                    composerTarget.key in dismissedComposerOptions,
                                            onChatOptionsDismissed = {
                                                dismissedComposerOptions -= composerTarget.key
                                            },
                                            editorKey = Unit,
                                            hostDraftPreviewInRoute = true,
                                        )
                                    }
                                }
                            }
                        }
                    },
            )
        }
    }

    val workspace = workspaceContent()
    val pageContent: @Composable (WorkspaceScreen) -> Unit = { page ->
        when (page) {
            is WorkspaceScreen.Workspace -> {
                val content = retainLivePageContent(screen is WorkspaceScreen.Workspace, workspace)
                content()
            }
            is WorkspaceScreen.DirectConnector -> directConnectorContent(page)()
            is WorkspaceScreen.DirectWorkflow -> directWorkflowContent(page.route)()
            is WorkspaceScreen.Settings -> {
                val destination = page.page
                val visit = retainLivePageContent(licensesVisit != null, licensesVisit)
                val selectedLicense = visit?.detail
                val scroll =
                    when (destination) {
                        SettingsDestination.Overview,
                        SettingsDestination.Instructions -> settingsPosition
                        SettingsDestination.DeveloperOptions -> developerOptionsPosition
                        else -> rememberScrollState()
                    }
                val openSettingsPage: (SettingsDestination) -> Unit = { page ->
                    restoreModelAccountsFailureId = null
                    navigation = navigation.copy(settings = page, settingsReturnDirectly = false)
                }
                Column(Modifier.fillMaxSize()) {
                    settingsTopBar(destination, selectedLicense?.name)
                    when (destination) {
                        SettingsDestination.OpenSourceLicenses ->
                            OpenSourceLicensesList(checkNotNull(visit)) {
                                focus.clearFocus()
                                keyboard?.hide()
                                openSettingsPage(SettingsDestination.OpenSourceLicenseDetail)
                            }
                        SettingsDestination.OpenSourceLicenseDetail -> {
                            if (selectedLicense == null) {
                                OpenSourceLicensesReadStatus(visit?.result?.isFailure == true)
                            } else {
                                SettingsPage(scroll) {
                                    OpenSourceLicenseDetail(
                                        selectedLicense,
                                        checkNotNull(visit.catalog),
                                        snackbar,
                                    )
                                }
                            }
                        }
                        else ->
                            SettingsPage(scroll, progress = { settingsProgress(destination) }) {
                                viewport ->
                                settingsContent(destination, viewport, openSettingsPage, ::back)
                            }
                    }
                }
            }
        }
    }

    // Keep Scaffold's composite key independent of conditional effects above it so nested
    // saveable state (including SaveableStateProvider("workflow")) restores across recreation
    // and direct-connector detours.
    key("workspace_scaffold") {
        val htmlPreviewDensity = LocalDensity.current
        val htmlPreviewInk = MaterialTheme.colorScheme.onSurface
        val markdownHtmlPreview =
            if (htmlPreviewEnabled) {
                remember(
                    renderContext,
                    actionOrgId,
                    actionUserId,
                    htmlPreviewDensity,
                    htmlPreviewInk,
                ) {
                    MarkdownHtmlPreviewHost { startChatWebView(renderContext) }
                }
            } else null
        val voicePlayback =
            remember(composer, workspaceReady) {
                if (workspaceReady)
                    composer?.voiceService?.let {
                        VoicePlayback(
                            it,
                            composer.workspaceStorageKey,
                            authorized = composer::isVoiceAuthorized,
                            onSessionFailure = composer::reportVoiceFailure,
                        )
                    }
                else null
            }
        CompositionLocalProvider(
            LocalConversationMermaidRenderer provides mermaidRenderer,
            LocalMarkdownHtmlPreview provides markdownHtmlPreview,
            LocalVoicePlayback provides voicePlayback,
        ) {
            Scaffold(
                modifier =
                    Modifier.fillMaxSize()
                        .onGloballyPositioned { workflowOverlay.contentCoordinates = it }
                        .pointerInput(workflowOverlay) {
                            awaitEachGesture {
                                val down =
                                    awaitFirstDown(
                                        requireUnconsumed = false,
                                        pass = PointerEventPass.Initial,
                                    )
                                workflowOverlay.onContentPress(down.position)
                            }
                        },
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = {
                    if (
                        screen !is WorkspaceScreen.DirectConnector &&
                            screen !is WorkspaceScreen.DirectWorkflow &&
                            !showChatList &&
                            !searchPaneVisible &&
                            visibleConversationId == null
                    ) {
                        // The visible host can move into the model picker during the same notice.
                        WorkspaceFeedbackTimeout(snackbar)
                        if (!feedbackInOverlay)
                            WorkspaceFeedbackHost(
                                snackbar,
                                Modifier.padding(bottom = 8.dp),
                                manageTimeout = false,
                            )
                    }
                },
            ) { insets ->
                WorkspaceOuterHost(
                    backStack = outerBackStack,
                    modifier = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets),
                    animate = animateNavigation,
                    onBack = outerBackAction,
                    content = pageContent,
                )
            }
        }
    }
}

private data class WorkspaceDetailChromeSnapshot(
    val title: String,
    val barModel: ChatModelPickerState?,
    val projectSubtitle: String?,
    val queueCount: Int,
    val hasToolbarActions: Boolean,
    val forkSource: ConfirmedChat?,
)

@Composable
private fun activeWorkspaceDraftPreview(
    composer: ChatComposerModel?,
    target: WorkspaceTarget,
    hasChat: Boolean,
    wide: Boolean,
    forYou: ForYouModel?,
    blocked: Boolean,
): ChatDraftPreviewVisit? {
    val visit = composer?.draftPreviewVisit?.takeUnless { it.inModal } ?: return null
    val matchesOwnerTarget =
        when (target) {
            is WorkspaceTarget.Chat -> visit.targetKey == "thread:${target.id}"
            is WorkspaceTarget.NewChat ->
                visit.targetKey == ComposerTarget(projectId = target.projectId).key
            WorkspaceTarget.List -> visit.targetKey == ComposerTarget().key
            WorkspaceTarget.ForYou ->
                forYou
                    ?.state
                    ?.collectAsStateWithLifecycle()
                    ?.value
                    ?.let { state -> state.direction?.takeIf { it.cardId == state.current?.id } }
                    ?.let {
                        visit.targetKey ==
                            ComposerTarget(threadId = it.chat?.id, suggestionId = it.cardId).key
                    } == true
        }
    val draftKey =
        composer.uiState.collectAsStateWithLifecycle().value.draftKey(visit.composerTarget)
    val ownerMatches = matchesOwnerTarget && visit.draftKey == draftKey
    if (!ownerMatches) {
        LaunchedEffect(composer, visit) {
            if (composer.draftPreviewVisit === visit) {
                composer.closeDraftPreview(restoreFocus = false)
            }
        }
        return null
    }
    if (blocked) return null
    val visibleInTarget =
        when (target) {
            is WorkspaceTarget.Chat -> hasChat
            WorkspaceTarget.List -> wide
            is WorkspaceTarget.NewChat,
            WorkspaceTarget.ForYou -> true
        }
    return visit.takeIf { visibleInTarget }
}

private fun resolveWorkspaceDetailPage(
    activeHubDetailKind: HubDetailKind?,
    paneCodeVisit: ConversationCodeVisit?,
    inlineArtifactStateKey: String?,
    inlineArtifactLink: String?,
    inlineArtifactThreadId: String?,
    inlineArtifactVisit: ArtifactPreviewVisit?,
    openingInlineImage: Boolean,
    draftPreviewVisit: ChatDraftPreviewVisit?,
    conversationMissing: Boolean,
    resourcesId: String?,
    activeFindVisit: ConversationFindVisit?,
    mainDetailPage: WorkspaceDetailPage.Main,
): WorkspaceDetailPage =
    when {
        activeHubDetailKind != null -> WorkspaceDetailPage.Hub(activeHubDetailKind)
        paneCodeVisit != null -> WorkspaceDetailPage.FullCode(paneCodeVisit)
        inlineArtifactStateKey != null && inlineArtifactLink != null && !conversationMissing ->
            WorkspaceDetailPage.InlineArtifact(
                inlineArtifactStateKey,
                mainDetailPage.key,
                inlineArtifactLink,
                inlineArtifactThreadId,
                inlineArtifactVisit,
                openingInlineImage,
            )
        draftPreviewVisit != null && !conversationMissing ->
            WorkspaceDetailPage.DraftPreview(
                mainDetailPage.key,
                draftPreviewVisit.composerTarget,
                draftPreviewVisit,
            )
        resourcesId != null -> WorkspaceDetailPage.Resources(resourcesId)
        activeFindVisit != null -> WorkspaceDetailPage.Find(activeFindVisit)
        else -> mainDetailPage
    }

@Composable
private fun WorkspaceDraftPreviewPage(
    composer: ChatComposerModel,
    page: WorkspaceDetailPage.DraftPreview,
    wide: Boolean,
    handleSystemBack: Boolean,
) {
    val composerState by composer.uiState.collectAsStateWithLifecycle()
    ChatDraftPreviewViewer(
        model = composer,
        target = page.target,
        visit = page.visit,
        attachments = composerState.attachments(page.target).filterNot { it.voice },
        wide = wide,
        handleSystemBack = handleSystemBack,
        onBack = { composer.closeDraftPreview(restoreFocus = true) },
    )
}
