package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactsRoute
import ai.okou.android.artifacts.ChatArtifactLinkPreview
import ai.okou.android.artifacts.ChatArtifactResources
import ai.okou.android.artifacts.ChatArtifactSequence
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.chatAttachment
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.AssistantRecoveryPanel
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerTopInset
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ComposerPrefillResult
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationCodeReading
import ai.okou.android.chat.ConversationContentMaxWidth
import ai.okou.android.chat.ConversationFailureCard
import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationFullCode
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.ConversationModelControls
import ai.okou.android.chat.ConversationQueueButton
import ai.okou.android.chat.ConversationRoute
import ai.okou.android.chat.ConversationStopButton
import ai.okou.android.chat.ConversationStopPlacement
import ai.okou.android.chat.ConversationToolbarActions
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.CreateProjectSheet
import ai.okou.android.chat.ForYouEntry
import ai.okou.android.chat.ForYouRowKey
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.MermaidChatImageSource
import ai.okou.android.chat.MessageLinkAnchor
import ai.okou.android.chat.NewConversationWelcome
import ai.okou.android.chat.NewProjectChild
import ai.okou.android.chat.ProjectCreatePhase
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.ProjectMovePicker
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.SearchWorkflowIntro
import ai.okou.android.chat.ThreadResolution
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.attachmentFocusMessage
import ai.okou.android.chat.composerDestinationHeadroom
import ai.okou.android.chat.conversationRunControls
import ai.okou.android.chat.openConversationWebLink
import ai.okou.android.chat.projectDestinations
import ai.okou.android.chat.rememberChatAttachmentPicker
import ai.okou.android.chat.rememberConversationReadVisit
import ai.okou.android.chat.rowActions
import ai.okou.android.chat.searchCatalog
import ai.okou.android.chat.searchWorkflowById
import ai.okou.android.chat.triggerFocusMessage
import ai.okou.android.chat.unconfirmedProjectChildren
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorsPage
import ai.okou.android.foryou.ForYouDirectionMinHeight
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouScreen
import ai.okou.android.foryou.ForYouState
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.push.NotificationDestination
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ChatConnectorVisit
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.RetainedExternalImagePreview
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
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.state.rememberChatConnectorVisit
import ai.okou.android.state.rememberChatSearchState
import ai.okou.android.state.rememberConnectorsOpen
import ai.okou.android.state.rememberConversationCodeVisit
import ai.okou.android.state.rememberConversationFindHost
import ai.okou.android.state.rememberConversationLinkPosition
import ai.okou.android.state.rememberConversationLinkReturns
import ai.okou.android.state.rememberConversationQueueFlag
import ai.okou.android.state.rememberConversationUiState
import ai.okou.android.state.rememberForYouCardPositions
import ai.okou.android.state.rememberForYouEditorState
import ai.okou.android.state.rememberForYouEntryReturn
import ai.okou.android.state.rememberSearchWorkflowId
import ai.okou.android.state.rememberWorkflowChatReturns
import ai.okou.android.state.rememberWorkflowConnectorVisit
import ai.okou.android.state.rememberWorkflowPageState
import ai.okou.android.state.rememberWorkflowsRoute
import ai.okou.android.state.rememberWorkspaceNavigation
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowScreen
import ai.okou.android.workflows.WorkflowState
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import java.util.TimeZone
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private data class ChatMoveTarget(val threadId: String, val fromList: Boolean)

private data class WorkflowDraftError(val workflowId: String?, val message: Int)

private data class ListNavigationError(val inSearch: Boolean, val receipt: FeedbackReceipt<String>)

private data class NotificationRouteOrigin(
    val navigation: WorkspaceNavigation,
    val workflowMode: WorkflowsMode,
    val connectorsOpen: Boolean,
    val chatConnectorVisit: ChatConnectorVisit?,
    val workflowConnectorVisit: WorkflowConnectorVisit?,
    val findVisit: Any?,
    val codeVisit: Any?,
)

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
    cachedStartupChats: ChatListModel? = null,
    forYou: ForYouModel? = null,
    incomingShare: IncomingShare? = null,
    consumeIncomingShare: (String) -> IncomingShare? = { null },
    actionOrgId: String? = null,
    actionUserId: String? = null,
    pendingNotification: NotificationDestination? = null,
    notificationTaps: NotificationTapInbox? = null,
    dismissHostOverlays: () -> Unit = {},
) {
    val startupPhase = if (startupRecovery == null) ChatReadPhase.Loading else ChatReadPhase.Idle
    val listOwner = chats ?: cachedStartupChats
    val listState =
        listOwner?.uiState?.collectAsStateWithLifecycle()
            ?: rememberUpdatedState(
                remember(startupPhase) { ChatListUiState(listPhase = startupPhase) },
            )
    val list by rememberWorkspaceChatNavigation(listState)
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
    val attachmentPicker =
        composer
            ?.takeIf { it.acceptsAttachments }
            ?.let {
                key(it.attachmentPickerKey) { rememberChatAttachmentPicker(it) }
            }
    var linkReturns by rememberConversationLinkReturns()
    var linkPosition by rememberConversationLinkPosition()
    var linkFocusKey by remember(chats) { mutableStateOf<String?>(null) }
    var connectorsOpen by rememberConnectorsOpen()
    var chatConnectorVisit by rememberChatConnectorVisit()
    var workflowConnectorVisit by rememberWorkflowConnectorVisit()
    var workflowConnectionReturn by remember { mutableStateOf<WorkflowConnectorVisit?>(null) }
    val workflowPageState = rememberWorkflowPageState()
    val canOpenConnectors = connectors != null
    val composerConnectorOptions = connectors?.chatOptions.takeIf { workspaceReady }
    val showingConnectors =
        connectorsOpen || workflowConnectorVisit != null || chatConnectorVisit != null
    var workflowOrigin by rememberWorkspaceNavigation()
    var workflowRoute by rememberWorkflowsRoute()
    var workflowChatReturns by rememberWorkflowChatReturns()
    val returnInputMode = LocalInputModeManager.current
    val workflowQuery = rememberChatSearchState()
    val workflowPositions =
        key(workflowRoute.id) {
            WorkflowTab.entries.map { tab -> key(tab) { rememberLazyListState() } }
        }
    val workflowInput = workflows?.state?.collectAsStateWithLifecycle()
    val directoryReadAnnouncements =
        workflowDirectoryReadAnnouncements ?: remember(workflows) { PaneReadAnnouncements() }
    val detailReadAnnouncements =
        workflowDetailReadAnnouncements ?: remember(workflows) { PaneReadAnnouncements() }
    val showWorkflows = !showingConnectors && workflowRoute.mode == WorkflowsMode.Directory
    val chatFromWorkflows = workflows != null && workflowRoute.mode == WorkflowsMode.Chat
    val retainWorkflowVisit = workflowConnectionReturn != null
    fun syncWorkflowDestination(route: WorkflowsRoute, open: Boolean) {
        workflows?.let {
            if (open) it.select(route.id, route.tab)
            it.visibilityChanged(open, retainCurrentVisit = retainWorkflowVisit)
        }
    }
    fun changeWorkflowRoute(route: WorkflowsRoute) {
        if (route != workflowRoute) workflowConnectionReturn = null
        syncWorkflowDestination(route, !showingConnectors && route.mode == WorkflowsMode.Directory)
        workflowRoute = route
    }
    LaunchedEffect(workflows, workflowRoute.id, workflowRoute.tab, showWorkflows) {
        syncWorkflowDestination(workflowRoute, showWorkflows)
    }
    val artifactPageState = rememberArtifactPageHolder()
    val resourcesPageState = rememberArtifactPageHolder()
    val inlineArtifactPageState = rememberArtifactPageHolder()
    val resourcesFocus = remember { FocusRequester() }
    var restoreConversationActionsFocus by remember { mutableStateOf(false) }
    val artifactEntryFocus = remember { FocusRequester() }
    var restoreArtifactEntryFocus by remember { mutableStateOf(false) }
    val artifactsOpen = navigation.artifacts != null
    val searchArtifactId = navigation.artifacts?.searchResultId
    val artifactSource = navigation.artifacts?.sourceId
    val showArtifacts = artifactsOpen && artifactSource == null
    val composerInput = composer?.uiState?.collectAsStateWithLifecycle()
    val settings = navigation.settings
    SideEffect {
        defaultModel?.showSettings(settings)
        memberPreferences?.showSettings(settings != null)
    }
    val requestedTarget = artifactSource?.let { WorkspaceTarget.Chat(it) } ?: navigation.target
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
    val activeFindChatId = (target as? WorkspaceTarget.Chat)?.id
    val findVisit = findHost.visit?.takeIf { listOwner != null && it.threadId == activeFindChatId }
    LaunchedEffect(listOwner, activeFindChatId, findHost.visit) {
        if (
            listOwner != null &&
                findHost.visit != null &&
                findHost.visit?.threadId != activeFindChatId
        ) {
            findHost.visit = null
        }
    }
    // Window configuration changes on resize. IME insets only change the space inside the panes.
    val window = currentWindowSizeDp()
    val listWidth = workspaceListPaneWidth(window.width, window.height)
    val thread =
        (target as? WorkspaceTarget.Chat)?.let { chat ->
            list.threads.firstOrNull { it.id == chat.id && it.hidden != true }
        }
    val resourcesId =
        thread?.id?.takeIf {
            chatArtifacts != null &&
                settings == null &&
                !showArtifacts &&
                !showWorkflows &&
                navigation.chatResourcesId == it
        }
    val showingFind =
        settings == null &&
            !showArtifacts &&
            resourcesId == null &&
            findVisit?.let { it.target == null } == true
    val searchState = rememberChatSearchState()
    var searchWorkflowId by rememberSearchWorkflowId(searchState)
    var focusSearch by remember { mutableStateOf(false) }
    val searchActive = !artifactsOpen && !showWorkflows && navigation.search.isOpen
    val searchKeyword =
        searchState.keyword.takeIf { navigation.search != SearchRoute.Closed }.orEmpty()
    val searchWorkflowsAvailable = workflows != null || listOwner == null
    val searchArtifactsAvailable = artifacts != null || listOwner == null
    val searchCatalogOpen =
        navigation.search.isOpen && !artifactsOpen && !showingConnectors && settings == null
    if (workflows != null) {
        LifecycleResumeEffect(workflows) {
            workflows.foregroundChanged(true)
            onPauseOrDispose { workflows.foregroundChanged(false) }
        }
        LaunchedEffect(workflows, searchCatalogOpen) {
            workflows.searchVisibilityChanged(searchCatalogOpen)
        }
        DisposableEffect(workflows) { onDispose { workflows.searchVisibilityChanged(false) } }
    }
    val searchVisible =
        workspaceSearch != null &&
            searchActive &&
            settings == null &&
            LocalLifecycleOwner.current.lifecycle
                .currentStateAsState()
                .value
                .isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(
        workspaceSearch,
        searchKeyword,
        searchState.type,
        searchArtifactsAvailable,
        searchVisible,
    ) {
        workspaceSearch?.update(
            searchKeyword,
            searchState.type,
            artifactsAvailable = searchArtifactsAvailable,
            visible = searchVisible,
        )
    }
    DisposableEffect(workspaceSearch) { onDispose { workspaceSearch?.pauseReads() } }
    val inlineArtifactLink =
        when (val link = navigation.chatArtifactLink) {
            RetainedExternalImagePreview -> chatArtifacts?.retainedExternalImageId()
            MermaidChatImageSource ->
                chatArtifacts?.previewVisit?.initialLink?.takeIf { it == link }
            else -> link
        }.takeIf {
            val composerPreview =
                it != null &&
                    chatAttachment(it) != null &&
                    (target is WorkspaceTarget.NewChat ||
                        target == WorkspaceTarget.ForYou ||
                        listWidth != null && target == WorkspaceTarget.List)
            (thread != null || composerPreview) &&
                chatArtifacts != null &&
                settings == null &&
                !showArtifacts &&
                !showWorkflows &&
                resourcesId == null &&
                (listWidth != null || !searchActive)
        }
    val lostInMemoryArtifactPreview =
        chatArtifacts != null &&
            when (navigation.chatArtifactLink) {
                RetainedExternalImagePreview -> chatArtifacts.retainedExternalImageId() == null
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
        !showingConnectors && (inlineArtifactLink != null || resourcesId != null)
    if (chatArtifacts != null && !showChatArtifactPane) {
        LaunchedEffect(chatArtifacts) { chatArtifacts.clearSaveConfirmation() }
    }
    var conversationFeedbackInOptions by remember(chats, target) { mutableStateOf(false) }
    var connectorFeedbackInSheet by remember(chats, target) { mutableStateOf(false) }
    val savedCodeVisit = rememberConversationCodeVisit()
    val renderContext = LocalContext.current.applicationContext
    val codeReading =
        remember(listOwner, savedCodeVisit, renderContext) {
            ConversationCodeReading(savedCodeVisit, ConversationMermaidRenderer(renderContext))
        }
    val codeThread = (target as? WorkspaceTarget.Chat)?.id
    LaunchedEffect(listOwner, codeThread) {
        if (listOwner != null) codeReading.retainChat(codeThread)
    }
    val codeVisit =
        codeReading.visit?.takeIf {
            it.threadId == codeThread &&
                thread != null &&
                settings == null &&
                !showWorkflows &&
                !showingConnectors &&
                !showArtifacts &&
                resourcesId == null &&
                !showingFind &&
                inlineArtifactLink == null
        }
    val showList =
        if (codeVisit != null) listWidth != null && !codeVisit.expanded
        else listWidth != null || searchActive || target == WorkspaceTarget.List
    val showChatList =
        settings == null &&
            showList &&
            !searchActive &&
            !showArtifacts &&
            !showWorkflows &&
            !showingConnectors
    val linkedFrom = linkReturns.lastOrNull()
    val showWorkspaceBack =
        linkedFrom != null ||
            artifactSource != null ||
            chatFromWorkflows ||
            target == WorkspaceTarget.ForYou ||
            navigation.forYouReturnThread == (target as? WorkspaceTarget.Chat)?.id &&
                navigation.forYouReturnThread != null ||
            listWidth == null && !searchActive && target != WorkspaceTarget.List
    val forYouVisible =
        target == WorkspaceTarget.ForYou &&
            settings == null &&
            inlineArtifactLink == null &&
            (!searchActive || listWidth != null) &&
            !showArtifacts &&
            !showWorkflows &&
            !showingConnectors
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
    val subpagePosition =
        if (
            settings != null &&
                settings != SettingsDestination.Overview &&
                settings != SettingsDestination.Instructions
        )
            key(settings) { rememberScrollState() }
        else settingsPosition
    val conversations = rememberConversationUiState()
    val conversationNavigationErrors =
        remember(chats) {
            mutableStateListOf<ConversationNavigationError>()
        }
    var unavailableTriggerLinks by
        remember(chats, workflows) {
            mutableStateOf(emptySet<ConversationLink>())
        }
    val searchPaneVisible =
        settings == null && searchActive && showList && !showingConnectors && !showArtifacts
    val listNavigationErrors = remember(chats) { mutableStateListOf<ListNavigationError>() }
    val listNavigationError =
        listNavigationErrors
            .firstOrNull {
                if (it.inSearch) searchPaneVisible else showChatList
            }
            ?.receipt
    LaunchedEffect(chats, showChatList, searchPaneVisible) {
        listNavigationErrors.removeAll { if (it.inSearch) !searchPaneVisible else !showChatList }
    }
    DisposableEffect(chats, searchPaneVisible) {
        onDispose { if (searchPaneVisible) chats?.retireSearchDeleteFeedback() }
    }
    val scope = rememberCoroutineScope()
    val inboxPendingNotification =
        notificationTaps?.pending?.collectAsStateWithLifecycle()?.value ?: pendingNotification
    val hasPendingNotification = inboxPendingNotification != null
    val latestInboxPendingNotification by rememberUpdatedState(inboxPendingNotification)
    fun cancelNotificationRouting() {
        (latestInboxPendingNotification ?: notificationTaps?.pending?.value)?.let {
            notificationTaps?.clearIfId(it.id)
        }
    }
    val context = LocalContext.current
    val linkUnavailable = stringResource(R.string.conversation_link_unavailable)
    val browserUnavailable = stringResource(R.string.conversation_link_no_browser)

    fun clearConversationLinks() {
        conversationNavigationErrors.clear()
        linkReturns.forEach { link ->
            link.navigation.chatResourcesId?.let {
                resourcesPageState.removeState("chat-resources:$it")
            }
        }
        linkReturns = emptyList()
        linkPosition = null
        linkFocusKey = null
    }
    val missingChat = stringResource(R.string.history_missing)
    val missingMessage = stringResource(R.string.chat_search_message_unavailable)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun openChatArtifact(link: String, focusKey: String?, visit: ArtifactPreviewVisit? = null) {
        cancelNotificationRouting()
        focus.clearFocus()
        keyboard?.hide()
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
        LaunchedEffect(chats.history, target.id, activeFind, showingFind) {
            chats.history.uiState.first { state ->
                state.thread?.id == target.id &&
                    (state.phase == HistoryPhase.Missing ||
                        activeFind.hasLoadedMessages && state.transcript == null)
            }
            if (findHost.visit === activeFind) {
                if (showingFind) closeFind() else findHost.visit = null
            }
        }
    }

    val settingsFocus = remember { FocusRequester() }
    val searchEntryFocus = remember { FocusRequester() }
    val connectorEntryFocus = remember { FocusRequester() }
    val workflowsFocus = remember { FocusRequester() }
    var workflowEntryFocused by remember { mutableStateOf(false) }
    var restoreWorkflowFocus by remember { mutableStateOf(false) }
    var handoff by remember { mutableStateOf<Job?>(null) }
    var handoffPending by remember { mutableStateOf(false) }
    var workflowDraftError by remember { mutableStateOf<WorkflowDraftError?>(null) }
    var searchEntryFocused by remember { mutableStateOf(false) }
    var restoreSearchFocus by remember { mutableStateOf(false) }
    var restoreSettingsFocus by remember { mutableStateOf(false) }
    var restoreModelAccountsFailureId by remember(chats, target) { mutableStateOf<String?>(null) }
    var connectorEntryFocused by remember { mutableStateOf(false) }
    var restoreConnectorFocus by remember { mutableStateOf(false) }

    fun dismissWorkflowIntro() {
        handoff?.cancel()
        searchWorkflowId = null
    }

    LaunchedEffect(searchWorkflowsAvailable) {
        if (searchWorkflowId != null && !searchWorkflowsAvailable) {
            dismissWorkflowIntro()
        }
    }

    fun closeArtifacts(restoreFocus: Boolean) {
        restoreArtifactEntryFocus = restoreFocus
        navigation = navigation.copy(artifacts = null)
        artifacts?.select(null)
        artifacts?.showArtifactVisit(null)
        artifactPageState.removeState("artifacts")
    }

    fun closeResources(
        returnToActions: Boolean = false,
        returnToCard: Boolean = false,
        preservePage: Boolean = false,
    ) {
        composer?.showDraftImages(null)
        if (navigation.chatArtifactLink != null) {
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
                chatArtifacts?.select(null)
                chatArtifacts?.showArtifactVisit(null)
                inlineArtifactPageState.removeState("chat-artifact-link")
            }
        }
        if (!returnToCard && navigation.chatArtifactFocusKey != null) {
            navigation = navigation.copy(chatArtifactFocusKey = null)
        }
        val resourcesThread = navigation.chatResourcesId ?: return
        if (!returnToActions) restoreConversationActionsFocus = false
        navigation = navigation.copy(chatResourcesId = null)
        if (!preservePage) {
            chatArtifacts?.select(null)
            chatArtifacts?.showArtifactVisit(null)
            resourcesPageState.removeState("chat-resources:$resourcesThread")
        }
    }

    fun releaseSearchFocus() {
        focus.clearFocus()
        keyboard?.hide()
        focusSearch = false
    }

    fun closeSearch() {
        cancelNotificationRouting()
        searchWorkflowId = null
        releaseSearchFocus()
        restoreSearchFocus = true
        searchState.reset()
        navigation = navigation.copy(search = SearchRoute.Closed)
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
        if (artifactSource != null) closeArtifacts(restoreFocus = false)
        restoreSearchFocus = searchEntryFocused
        restoreModelAccountsFailureId = null
        searchState.reset()
        focusSearch = true
        navigation =
            navigation.copy(
                target = target,
                settings = null,
                settingsReturnDirectly = false,
                search = SearchRoute.Open,
            )
    }

    fun openWorkflows(
        id: String? = null,
        tab: WorkflowTab = WorkflowTab.Instructions,
        sourceRow: String? = null,
        triggerSource: ConversationLinkSource? = null,
    ) {
        cancelNotificationRouting()
        restoreWorkflowFocus = id == null && workflowEntryFocused
        searchWorkflowId = null
        if (artifactSource != null) closeArtifacts(restoreFocus = false)
        focus.clearFocus()
        keyboard?.hide()
        workflowChatReturns =
            if (triggerSource != null && workflowRoute.mode == WorkflowsMode.Chat) {
                (workflowChatReturns + WorkflowChatReturn(workflowOrigin, workflowRoute)).takeLast(
                    16,
                )
            } else emptyList()
        workflowOrigin = navigation
        workflowQuery.reset()
        workflowDraftError = null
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

    fun closeWorkflows(restoreSource: Boolean = true) {
        handoff?.cancel()
        handoff = null
        workflowConnectionReturn = null
        workflowPageState.removeState("workflow")
        val previous = workflowChatReturns.lastOrNull().takeIf { restoreSource }
        if (restoreSource) {
            workflowRoute.triggerSource?.let {
                linkPosition = ConversationLinkPosition(source = it)
                linkFocusKey = it.key
            }
            if (navigation.chatResourcesId != null)
                workflowRoute.sourceReturnRow?.let { linkFocusKey = it }
        }
        workflowChatReturns = if (previous == null) emptyList() else workflowChatReturns.dropLast(1)
        if (previous != null) workflowOrigin = previous.origin
        changeWorkflowRoute(previous?.route ?: WorkflowsRoute())
    }

    fun leaveWorkflowChat() {
        if (!chatFromWorkflows) return
        restoreWorkflowFocus = false
        closeWorkflows(restoreSource = false)
    }

    fun returnToWorkflows() {
        clearConversationLinks()
        navigation = workflowOrigin
        val draftReturn = workflowRoute.draftReturn
        val showDirectory = draftReturn?.action == WorkflowDraftAction.Create && listWidth == null
        changeWorkflowRoute(
            workflowRoute.copy(
                mode = WorkflowsMode.Directory,
                id = workflowRoute.id.takeUnless { showDirectory },
                tab = if (showDirectory) WorkflowTab.Instructions else workflowRoute.tab,
                draftReturn = draftReturn?.takeIf { it.restoreFocus },
            ),
        )
    }

    fun openArtifacts(searchResultId: String? = null, visit: ArtifactPreviewVisit? = null) {
        cancelNotificationRouting()
        if (searchResultId == null) leaveWorkflowChat()
        closeResources()
        focus.clearFocus()
        keyboard?.hide()
        artifacts?.showArtifactVisit(visit)
        val searchEntry = visit?.entries?.getOrNull(visit.selectedIndex)
        navigation =
            navigation.copy(
                artifacts =
                    ArtifactsDestination(
                        searchResultId = searchResultId,
                        searchResultIsImage = searchEntry?.isImage == true,
                        searchResultIsVideo = searchEntry?.isVideo == true,
                    ),
            )
    }

    fun returnSearchRoute() =
        when (navigation.search) {
            SearchRoute.Open,
            SearchRoute.OpenBeforeLink -> SearchRoute.Open
            SearchRoute.ReturnOnBack ->
                if (listWidth == null) SearchRoute.Open else SearchRoute.Closed
            SearchRoute.Closed -> SearchRoute.Closed
        }
    fun returnToList() {
        clearConversationLinks()
        closeResources()
        val search = returnSearchRoute()
        if (search == SearchRoute.Closed) {
            searchState.reset()
        }
        navigation =
            navigation.copy(
                target = WorkspaceTarget.List,
                search = search,
                searchMessageAnchor = null,
                forYouReturnThread = null,
            )
    }

    val visibleThread = thread?.takeIf {
        settings == null && !showWorkflows && !showArtifacts && (!searchActive || listWidth != null)
    }
    LaunchedEffect(workspaceSearch, visibleThread?.id, visibleThread?.archived) {
        if (visibleThread != null) workspaceSearch?.opened(visibleThread)
    }

    var confirmingProjectDelete by remember(chats) { mutableStateOf<String?>(null) }
    val renameEditor = namePresentation?.editor
    val projectCreationEditor = namePresentation?.projectCreation
    val projectCreation by
        remember(listState) {
            derivedStateOf { listState.value.projectList.creation }
        }
    val renameFocus = namePresentation?.focusReturn
    fun finishRenameFocus(request: WorkspaceRenameTarget) {
        namePresentation?.finishFocus(request)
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
        if (artifactSource != null && !fromLink) closeArtifacts(restoreFocus = false)
        val search =
            when {
                fromLink && navigation.search.isOpen -> SearchRoute.OpenBeforeLink
                fromLink -> navigation.search
                fromSearch && listWidth == null -> SearchRoute.ReturnOnBack
                !fromSearch && navigation.search.isOpen -> SearchRoute.Open
                !fromSearch && listWidth == null -> navigation.search
                else -> SearchRoute.Closed
            }
        if (fromSearch) releaseSearchFocus()
        closeFind()
        if (search == SearchRoute.Closed) searchState.reset()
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

    fun returnFromLink() {
        val source = linkReturns.last()
        linkReturns = linkReturns.dropLast(1)
        closeFind()
        closeResources()
        linkPosition =
            ConversationLinkPosition(source = source.source).takeUnless { source.fromPreview }
        linkFocusKey = source.source.key.takeUnless { source.fromPreview }
        if (source.fromPreview && source.preview != null)
            chatArtifacts?.showArtifactVisit(source.preview)
        val search =
            if (navigation.search == SearchRoute.OpenBeforeLink) source.navigation.search
            else navigation.search
        navigation =
            source.navigation.copy(
                settings = navigation.settings,
                settingsReturnDirectly = navigation.settingsReturnDirectly,
                search = search,
            )
        list.threads
            .firstOrNull { it.id == source.threadId && it.hidden != true }
            ?.let { chats?.history?.open(it) }
    }

    LaunchedEffect(forYou, forYouChat, forYouVisible) {
        val requestedChat = forYouChat
        if (forYou != null && requestedChat != null && forYouVisible) {
            forYou.takeOpenChat(requestedChat)
            val destination =
                listState.value.threads.firstOrNull { it.id == requestedChat && it.hidden != true }
            if (destination != null) {
                openChat(destination)
                navigation = navigation.copy(forYouReturnThread = destination.id)
            } else forYou.chatUnavailable()
        }
    }

    fun showConversationNavigationError(threadId: String, message: String) {
        conversationNavigationErrors.add(ConversationNavigationError(threadId, message))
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
        returnFromLink()
        showConversationNavigationError(source.threadId, linkUnavailable)
    }

    fun canOpenTriggerLink(link: ConversationLink): Boolean {
        if (link in unavailableTriggerLinks) return false
        return when (link) {
            is ConversationLink.Chat ->
                list.threads.any { it.id == link.threadId && it.hidden != true }
            is ConversationLink.Workflow ->
                workflows != null &&
                    workflowInput?.value?.catalogFailure != WorkflowReadFailure.Unavailable
            is ConversationLink.Web -> true
        }
    }

    fun openMessageLink(
        link: ConversationLink,
        source: ConversationLinkSource,
        fromArtifact: Boolean = false,
    ) {
        when (link) {
            is ConversationLink.Workflow -> {
                val current = thread ?: return
                if (!canOpenTriggerLink(link)) {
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
                        chatArtifacts?.parseArtifactLink(link.url.toString())
                    } else null
                if (artifactLink != null) {
                    openChatArtifact(artifactLink, "link/${source.key}")
                } else if (!openConversationWebLink(context, link)) {
                    (target as? WorkspaceTarget.Chat)?.let {
                        showConversationNavigationError(it.id, browserUnavailable)
                    }
                }
            }
            is ConversationLink.Chat -> {
                val current = thread ?: return
                val destination =
                    list.threads.firstOrNull { it.id == link.threadId && it.hidden != true }
                if (destination == null) {
                    showConversationNavigationError(current.id, linkUnavailable)
                    return
                }
                if (destination.id == current.id && link.anchor == null && !fromArtifact) return
                val preview = chatArtifacts?.previewVisit.takeIf { fromArtifact }
                val next =
                    (linkReturns +
                            ConversationLinkReturn(
                                navigation,
                                current.id,
                                source,
                                fromArtifact,
                                preview,
                            ))
                        .takeLast(
                            16,
                        )
                if (linkReturns.size == 16) {
                    linkReturns.first().navigation.chatResourcesId?.let { dropped ->
                        if (next.none { it.navigation.chatResourcesId == dropped }) {
                            resourcesPageState.removeState("chat-resources:$dropped")
                        }
                    }
                }
                linkReturns = next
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

    fun showArtifactSource(chat: ConfirmedChat) {
        openMessageLink(
            ConversationLink.Chat(chat.id, null),
            ConversationLinkSource("", null),
            fromArtifact = true,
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
        if (artifactSource != null) closeArtifacts(restoreFocus = false)
        if (resetDestination) activeComposer.beginNew(projectId)
        conversations.open(ComposerTarget(projectId = projectId).key)
        val search = if (navigation.search.isOpen) SearchRoute.Open else SearchRoute.Closed
        if (search == SearchRoute.Closed) searchState.reset()
        navigation =
            navigation.copy(
                target = WorkspaceTarget.NewChat(projectId),
                search = search,
                searchMessageAnchor = null,
            )
    }

    var moveTarget by remember(chats) { mutableStateOf<ChatMoveTarget?>(null) }
    var shareEpoch by remember { mutableIntStateOf(0) }
    var shareOverlayDismiss by remember { mutableIntStateOf(0) }
    LaunchedEffect(shareOverlayDismiss) {
        if (shareOverlayDismiss > 0) {
            withFrameNanos {}
            shareOverlayDismiss = 0
        }
    }
    val shareReady by
        remember(composerInput) {
            derivedStateOf {
                val journal = composerInput?.value?.journal ?: return@derivedStateOf false
                journal.entries[ComposerTarget().key]?.pending == null
            }
        }
    fun dismissOverlaysForDeepLink() {
        dismissHostOverlays()
        if (workflowRoute.mode != WorkflowsMode.Closed) {
            restoreWorkflowFocus = false
            closeWorkflows(restoreSource = false)
        }
        dismissWorkflowIntro()
        connectorsOpen = false
        chatConnectorVisit = null
        workflowConnectorVisit = null
        workflowConnectionReturn = null
        connectors?.select(null)
        clearConversationLinks()
        closeResources()
        closeFind()
        codeReading.close()
        if (artifactsOpen) closeArtifacts(restoreFocus = false)
        confirmingProjectDelete = null
        moveTarget = null
        renameEditor?.let { namePresentation.dismiss(it) }
        projectCreationEditor?.let { editor ->
            val phase = chats?.uiState?.value?.projectList?.creation?.phase
            if (phase?.inProgress != true && phase != ProjectCreatePhase.Confirmed) {
                val retain = phase == ProjectCreatePhase.Unconfirmed
                namePresentation.closeProjectCreation(editor, retain)
                if (!retain) chats?.dismissProjectCreation()
            }
        }
        searchWorkflowId = null
        focusSearch = false
        searchState.reset()
        restoreModelAccountsFailureId = null
        restoreForYouEntry = false
        restoreConversationActionsFocus = false
        restoreArtifactEntryFocus = false
        restoreSearchFocus = false
        restoreSettingsFocus = false
        restoreConnectorFocus = false
        focus.clearFocus()
        keyboard?.hide()
        composer?.showDraftImages(null)
        shareEpoch++
        shareOverlayDismiss++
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

    LaunchedEffect(incomingShare?.id, composer, shareReady) {
        val share = incomingShare ?: return@LaunchedEffect
        val activeComposer = composer ?: return@LaunchedEffect
        if (!shareReady) return@LaunchedEffect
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
            connectorsOpen = connectorsOpen,
            chatConnectorVisit = chatConnectorVisit,
            workflowConnectorVisit = workflowConnectorVisit,
            findVisit = findHost.visit,
            codeVisit = codeReading.visit,
        )

    LaunchedEffect(pendingNotification?.id, chats) {
        val targetNotification = pendingNotification ?: return@LaunchedEffect
        val activeChats = chats ?: return@LaunchedEffect
        dismissOverlaysForDeepLink()
        val origin = currentNotificationRouteOrigin()
        val resolved = coroutineScope {
            val watchNavigation = launch {
                snapshotFlow { currentNotificationRouteOrigin() }.first { it != origin }
                notificationTaps?.clearIfId(targetNotification.id)
            }
            try {
                activeChats.resolveThread(targetNotification.threadId)
            } finally {
                watchNavigation.cancel()
            }
        }
        // Keep the tap in the process inbox across recreation until its owner can finish routing.
        if (currentNotificationRouteOrigin() != origin) {
            notificationTaps?.clearIfId(targetNotification.id)
            return@LaunchedEffect
        }
        val consumed = notificationTaps?.consume(targetNotification.id) ?: return@LaunchedEffect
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
                if (resolved == ThreadResolution.Missing) {
                    listNavigationErrors.add(
                        ListNavigationError(false, FeedbackReceipt(missingChat)),
                    )
                }
            }
        }
    }

    fun workflowDraft(
        prefix: String,
        workflowId: String? = null,
        fromSearch: Boolean = false,
        draftReturn: WorkflowDraftReturn? = null,
    ) {
        val activeComposer = composer ?: return
        if (!workspaceReady || handoffPending) return
        cancelNotificationRouting()
        val useOriginTab =
            workflowRoute.tab.takeIf { draftReturn?.action == WorkflowDraftAction.Use }
        handoffPending = true
        if (draftReturn?.restoreFocus == true)
            workflowRoute = workflowRoute.copy(draftReturn = draftReturn)
        workflowDraftError = null
        handoff = scope.launch {
            try {
                when (activeComposer.prefillNew(prefix)) {
                    ComposerPrefillResult.Ready -> {
                        handoff = null
                        if (fromSearch) leaveWorkflowChat()
                        clearConversationLinks()
                        focus.clearFocus()
                        keyboard?.hide()
                        conversations.open(ComposerTarget().key)
                        val nextSearch =
                            if (fromSearch && listWidth == null) SearchRoute.ReturnOnBack
                            else SearchRoute.Closed
                        if (fromSearch) {
                            searchWorkflowId = null
                            if (nextSearch == SearchRoute.Closed) searchState.reset()
                        }
                        restoreModelAccountsFailureId = null
                        navigation =
                            navigation.copy(
                                target = WorkspaceTarget.NewChat(null),
                                settings = null,
                                settingsReturnDirectly = false,
                                search = nextSearch,
                                searchMessageAnchor = null,
                            )
                        if (!fromSearch) {
                            changeWorkflowRoute(
                                workflowRoute.copy(
                                    mode = WorkflowsMode.Chat,
                                    tab = useOriginTab ?: workflowRoute.tab,
                                    draftReturn = draftReturn,
                                ),
                            )
                        }
                    }
                    ComposerPrefillResult.NetworkFailed,
                    ComposerPrefillResult.Unavailable -> {
                        workflowDraftError =
                            WorkflowDraftError(workflowId, R.string.workflow_draft_unavailable)
                    }
                }
            } finally {
                if (
                    draftReturn?.restoreFocus == true &&
                        workflowRoute.mode == WorkflowsMode.Directory
                )
                    workflowRoute = workflowRoute.copy(draftReturn = null)
                handoffPending = false
            }
        }
    }

    val pendingChats by
        remember(composerInput) {
            derivedStateOf(structuralEqualityPolicy()) {
                composerInput?.value?.pendingNewChats().orEmpty()
            }
        }
    val provisionalChats =
        remember(pendingChats, list.acceptedNewChats) {
            (pendingChats + list.acceptedNewChats).distinctBy { it.threadId }
        }
    val awaitingCreatedChat =
        target is WorkspaceTarget.Chat &&
            thread == null &&
            provisionalChats.any { it.threadId == target.id }
    val pendingNewChat by
        remember(composerInput, target) {
            derivedStateOf(structuralEqualityPolicy()) {
                (target as? WorkspaceTarget.Chat)?.let {
                    composerInput?.value?.pendingNewChat(it.id)
                }
            }
        }
    LaunchedEffect(
        target,
        thread,
        list.listPhase,
        listWidth,
        pendingNewChat,
        awaitingCreatedChat,
        showArtifacts,
        showWorkflows,
        linkedFrom,
        hasPendingNotification,
    ) {
        if (hasPendingNotification) return@LaunchedEffect
        if (target is WorkspaceTarget.Chat && !showArtifacts && !showWorkflows) {
            val pending = pendingNewChat
            if (artifactSource != null) {
                if (thread != null) listOwner?.history?.open(thread)
                else if (list.listPhase == ChatReadPhase.Ready) {
                    navigation =
                        navigation.copy(artifacts = navigation.artifacts?.copy(sourceId = null))
                }
            } else if (pending != null && navigation.target == target) {
                conversations.open(pending.key)
                navigation = navigation.copy(target = WorkspaceTarget.NewChat(pending.projectId))
            } else if (thread != null) listOwner?.history?.open(thread)
            else if (
                !awaitingCreatedChat &&
                    list.listPhase == ChatReadPhase.Ready &&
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
    val newTarget =
        when {
            newChat != null -> ComposerTarget(projectId = newChat.projectId)
            wideWelcome -> ComposerTarget()
            else -> null
        }
    val activeComposerKey =
        (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" } ?: newTarget?.key
    LaunchedEffect(chatConnectorVisit, activeComposerKey, workspaceReady) {
        if (
            workspaceReady &&
                chatConnectorVisit?.composerKey?.let { it != activeComposerKey } == true
        ) {
            if (!connectorsOpen && workflowConnectorVisit == null) connectors?.select(null)
            chatConnectorVisit = null
        }
    }

    fun manageChatConnectors(origin: ComposerTarget, account: ConnectorAccountTarget?) {
        cancelNotificationRouting()
        if (wideWelcome) navigation = navigation.copy(target = WorkspaceTarget.NewChat(null))
        chatConnectorVisit = ChatConnectorVisit(origin.key, account?.slug, account?.connectionId)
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
    val provisionalChat = provisionalId?.let { id ->
        list.threads.firstOrNull { it.id == id && it.hidden != true }
    }
    // An open conversation uses the live list projection for its title and chat actions.
    val needsChatList =
        settings == null &&
            !showWorkflows &&
            !showingConnectors &&
            (showArtifacts ||
                showList ||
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
    LaunchedEffect(newChat, provisionalId, provisionalChat, createdId, composerConnectorOptions) {
        if (newChat != null && navigation.target == newChat && provisionalId != null) {
            if (incomingShare != null && shareReady) return@LaunchedEffect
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
            SettingsDestination.Instructions,
            SettingsDestination.ModelAccounts,
            SettingsDestination.CreditBalance,
            SettingsDestination.ProactiveServices,
            SettingsDestination.BuiltInTools,
            SettingsDestination.Account,
            SettingsDestination.DeveloperOptions ->
                navigation =
                    navigation.copy(
                        settings =
                            if (navigation.settingsReturnDirectly) null
                            else SettingsDestination.Overview,
                        settingsReturnDirectly = false,
                    )
            SettingsDestination.Overview -> {
                restoreModelAccountsFailureId = null
                navigation = navigation.copy(settings = null, settingsReturnDirectly = false)
            }
            null ->
                when {
                    linkReturns.isNotEmpty() -> returnFromLink()
                    navigation.forYouReturnThread != null &&
                        navigation.forYouReturnThread == (target as? WorkspaceTarget.Chat)?.id ->
                        navigation =
                            navigation.copy(
                                target = WorkspaceTarget.ForYou,
                                forYouReturnThread = null,
                            )
                    target == WorkspaceTarget.ForYou -> {
                        restoreForYouEntry = true
                        returnToList()
                    }
                    artifactSource != null ->
                        navigation =
                            navigation.copy(artifacts = navigation.artifacts?.copy(sourceId = null))
                    navigation.search.isOpen -> closeSearch()
                    chatFromWorkflows -> returnToWorkflows()
                    else -> returnToList()
                }
        }
    }

    BackHandler(
        !showWorkflows &&
            !showArtifacts &&
            !showingConnectors &&
            (codeVisit != null ||
                settings != null ||
                showWorkspaceBack ||
                searchActive ||
                findVisit != null),
        onBack = {
            if (codeVisit != null) closeCodeReader()
            else if (
                settings == null &&
                    searchActive &&
                    (listWidth == null || navigation.search == SearchRoute.Open)
            )
                closeSearch()
            else back()
        },
    )

    val controlThreadId =
        if (showWorkflows || showingConnectors || showArtifacts) null
        else
            when (target) {
                is WorkspaceTarget.Chat ->
                    target.id.takeIf { thread != null || awaitingCreatedChat }
                is WorkspaceTarget.NewChat -> createdId
                else -> null
            }
    val runActions =
        if (
            settings == null &&
                controlThreadId != null &&
                controls != null &&
                pendingNewChat == null &&
                (!searchActive || listWidth != null)
        )
            conversationRunControls(
                controls,
                checkNotNull(chats).history,
                controlThreadId,
                composer,
            )
        else null
    val historyState =
        listOwner
            ?.history
            ?.takeIf { target is WorkspaceTarget.Chat }
            ?.uiState
            ?.collectAsStateWithLifecycle()
    val findHistoryTranscript =
        historyState?.value?.takeIf { it.thread?.id == findVisit?.threadId }?.transcript
    LaunchedEffect(
        findVisit,
        findHistoryTranscript,
        listOwner,
        chatArtifacts,
        actionOrgId,
        actionUserId,
    ) {
        val active = findVisit
        if (
            active != null &&
                active.needsSnapshot &&
                listOwner != null &&
                findHistoryTranscript != null
        ) {
            active.hydrateSnapshot(
                findHistoryTranscript,
                listOwner.history.checkpoint(active.threadId)?.rows.orEmpty(),
                chatArtifacts != null,
                chatArtifacts?.inlineImages?.names(active.threadId),
                actionOrgId = actionOrgId,
                actionUserId = actionUserId,
            )
        }
    }
    val missingHistory by
        remember(historyState, controlThreadId) {
            derivedStateOf {
                historyState?.value?.let {
                    it.thread?.id == controlThreadId && it.phase == HistoryPhase.Missing
                } == true
            }
        }
    val conversationMissing = missingHistory || runActions?.confirmed?.phase == HistoryPhase.Missing
    LaunchedEffect(inlineArtifactLink, conversationMissing) {
        if (inlineArtifactLink != null && conversationMissing) closeResources()
    }
    val actionableThread = thread.takeUnless { conversationMissing }
    val detailPaneVisible =
        settings == null &&
            !showWorkflows &&
            !showingConnectors &&
            !showArtifacts &&
            resourcesId == null &&
            inlineArtifactLink == null &&
            codeVisit == null &&
            !showingFind &&
            (listWidth != null || !searchActive)
    val visibleConversationId =
        (actionableThread?.id
                ?: provisionalId?.takeIf { it == controlThreadId && !conversationMissing })
            ?.takeIf { detailPaneVisible }
    DisposableEffect(defaultModel, visibleConversationId != null) {
        defaultModel?.showConversation(visibleConversationId != null)
        onDispose { defaultModel?.showConversation(false) }
    }
    DisposableEffect(recovery, visibleConversationId != null) {
        recovery?.showConversation(visibleConversationId != null)
        onDispose { recovery?.showConversation(false) }
    }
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
    // The transcript and complete source are destinations within the same live visit.
    val conversationReadVisit =
        if (
            listOwner != null &&
                codeThread != null &&
                !awaitingCreatedChat &&
                (visibleConversationId != null || codeVisit != null)
        ) {
            val generation =
                runActions?.confirmed?.generation ?: checkNotNull(historyState).value.generation
            rememberConversationReadVisit(listOwner.history, codeThread, generation, visible = true)
        } else null
    if (codeVisit != null) {
        SideEffect { conversationReadVisit?.value?.showRunActivity(null) }
    }
    if (visibleConversationId != null) {
        DisposableEffect(codeReading, visibleConversationId) {
            codeReading.showFeedbackFor(visibleConversationId)
            onDispose {
                // The destination can already have its own navigation error.
                conversationNavigationErrors.removeAll { it.threadId == visibleConversationId }
                codeReading.showFeedbackFor(null)
            }
        }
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
    if (projectCreationEditor != null) {
        CreateProjectSheet(
            projectCreationEditor,
            projectCreation?.phase,
            canSubmit = workspaceReady && chats != null,
            create = { name -> chats?.createProject(name) },
            dismiss = {
                val phase = chats?.uiState?.value?.projectList?.creation?.phase
                if (phase?.inProgress != true && phase != ProjectCreatePhase.Confirmed) {
                    val retain = phase == ProjectCreatePhase.Unconfirmed
                    namePresentation.closeProjectCreation(projectCreationEditor, retain)
                    if (!retain) chats?.dismissProjectCreation()
                }
            },
        )
    }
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
    val composerJournalReady by
        remember(composerInput) { derivedStateOf { composerInput?.value?.journal != null } }
    val newTargetDestinationUnavailable by
        remember(composerInput, newTarget) {
            derivedStateOf(structuralEqualityPolicy()) {
                newTarget?.let { composerInput?.value?.entry(it)?.destinationUnavailable } == true
            }
        }
    fun isDeletedNewChatProject(id: String): Boolean =
        id !in awaitingProjectChildren &&
            (id in list.deletingProjectIds ||
                (list.projectsSource == ChatListSource.Network &&
                    list.projectsPhase == ChatReadPhase.Ready &&
                    list.projects.none { it.id == id }))
    val unsentRouteProjectId = newChat?.projectId
    val unsentEffectiveProjectId =
        if (selectedDestination != null) selectedDestination?.projectId else unsentRouteProjectId
    fun recoverUnsentProjectNewChat(deletedId: String) {
        if (
            hasPendingNotification ||
                !composerJournalReady ||
                newTarget == null ||
                provisionalId != null ||
                newTargetDestinationUnavailable ||
                deletedId in awaitingProjectChildren ||
                (unsentEffectiveProjectId != deletedId && unsentRouteProjectId != deletedId)
        )
            return
        composer?.recoverDeletedProjectNewChat(newTarget, deletedId)
        if (newChat?.projectId != null && navigation.target == newChat) {
            conversations.handOffNewChat(newTarget.key)
            navigation = navigation.copy(target = WorkspaceTarget.NewChat(null))
        }
    }
    val deletedUnsentProjectId =
        if (
            !composerJournalReady ||
                newTarget == null ||
                provisionalId != null ||
                newTargetDestinationUnavailable
        )
            null
        else
            unsentEffectiveProjectId?.takeIf(::isDeletedNewChatProject)
                ?: unsentRouteProjectId?.takeIf(::isDeletedNewChatProject)
    LaunchedEffect(composer, newTarget, newChat, deletedUnsentProjectId) {
        deletedUnsentProjectId?.let(::recoverUnsentProjectNewChat)
    }
    // Workflow pages also show feedback from chat operations.
    if (chats != null) {
        val creation = projectCreation
        if (creation?.phase == ProjectCreatePhase.Confirmed) {
            val filter = listState.value.filter
            LaunchedEffect(creation, filter, projectCreationEditor) {
                if (
                    projectCreationEditor != null &&
                        normalizedRenameName(projectCreationEditor.field.input.text) !=
                            creation.name
                ) {
                    chats.dismissProjectCreation()
                    return@LaunchedEffect
                }
                val projectId =
                    creation.id.takeIf { id ->
                        projectCreationEditor != null &&
                            listState.value.projects.any { it.id == id }
                    }
                if (projectId != null) {
                    if (filter != ChatListFilter.Inbox) {
                        chats.selectFilter(ChatListFilter.Inbox)
                        return@LaunchedEffect
                    }
                    keyboard?.hide()
                    projectExpansion?.setExpanded(projectId, true)
                }
                namePresentation?.finishProjectCreation(projectId)
                chats.dismissProjectCreation()
            }
        }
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
            provisionalChats = provisionalChats,
            visibleConversationId = visibleConversationId,
            firstSendFeedbackTarget = firstSendFeedbackTarget,
            firstSendFailure = firstSendFailure,
            dismissFirstSendFailure = { composer?.dismissFirstSendFailure(it) },
            connectorOptions = composerConnectorOptions,
            connectorFeedbackInSheet = connectorFeedbackInSheet,
            navigationError =
                conversationNavigationErrors.firstOrNull { it.threadId == visibleConversationId },
            dismissNavigationError = { conversationNavigationErrors.remove(it) },
            runControls = runActions,
            copyFeedback =
                codeReading.copyFeedback.takeIf { visibleConversationId != null }.orEmpty(),
            dismissCopyFeedback = codeReading::dismissFeedback,
            visibleWorkflowId = workflowRoute.id.takeIf { showWorkflows },
            confirmingProjectDelete = confirmingProjectDelete,
            dismissProjectDelete = { confirmingProjectDelete = null },
            confirmProjectDelete = { id ->
                confirmingProjectDelete = null
                chats.deleteProject(id)
                if (id in chats.uiState.value.projectList.deletingProjectIds) {
                    recoverUnsentProjectNewChat(id)
                }
            },
            renameEditor = renameEditor,
            dismissRename = { namePresentation?.dismiss(it) },
        )
    }

    if (showWorkflows) {
        val linkedWorkflowId = workflowRoute.id.takeIf { workflowRoute.triggerSource != null }
        if (linkedWorkflowId != null) {
            val state = workflowInput?.value ?: WorkflowState()
            val failure = state.detailFailure.takeIf { state.detail == null }
            LaunchedEffect(linkedWorkflowId, failure) {
                if (failure != null) {
                    if (failure == WorkflowReadFailure.Unavailable)
                        unavailableTriggerLinks += ConversationLink.Workflow(linkedWorkflowId)
                    val threadId = (workflowOrigin.target as? WorkspaceTarget.Chat)?.id
                    closeWorkflows()
                    if (threadId != null) showConversationNavigationError(threadId, linkUnavailable)
                }
            }
        }
        val creation = stringResource(R.string.workflow_creation_prompt)
        workflowPageState.SaveableStateProvider("workflow") {
            WorkflowScreen(
                model = workflows,
                state = workflowInput?.value,
                actionsEnabled = workspaceReady,
                startupRecovery = startupRecovery.takeIf { chats == null },
                route = workflowRoute,
                changeRoute = {
                    if (it.id != workflowRoute.id && workflowDraftError?.workflowId != null)
                        workflowDraftError = null
                    changeWorkflowRoute(it.copy(draftReturn = null))
                },
                query = workflowQuery,
                positions = workflowPositions,
                listWidth = listWidth,
                timezone = workflowTimezone,
                handoffPending = handoffPending,
                createError = workflowDraftError?.takeIf { it.workflowId == null }?.message,
                useError =
                    workflowDraftError?.takeIf { it.workflowId == workflowRoute.id }?.message,
                directoryReadAnnouncements = directoryReadAnnouncements,
                detailReadAnnouncements = detailReadAnnouncements,
                detailPaneFeedback = { readErrors, detailSnackbar ->
                    WorkspaceWorkflowFeedback(
                        chats,
                        listState,
                        workflowRoute.id,
                        readErrors,
                        detailSnackbar,
                    )
                },
                onClose = { closeWorkflows() },
                directEntry =
                    workflowOrigin.search.isOpen ||
                        workflowRoute.sourceReturnRow != null ||
                        workflowRoute.triggerSource != null,
                onCreate = { focused ->
                    workflowDraft(
                        "$creation\n\n",
                        draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Create, focused),
                    )
                },
                onUse = { detail, focused ->
                    workflowDraft(
                        "/${detail.name} ",
                        detail.id,
                        draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Use, focused),
                    )
                },
                onDraftFocusRestored = { workflowRoute = workflowRoute.copy(draftReturn = null) },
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
            )
        }
        return
    }

    if (showingConnectors) {
        ConnectorsPage(
            connectors,
            listWidth,
            actionsEnabled = workspaceReady,
            startupRecovery = startupRecovery.takeIf { chats == null },
            initialSlug = workflowConnectorVisit?.slug ?: chatConnectorVisit?.slug,
            initialAccountId = chatConnectorVisit?.accountId,
        ) {
            workflowConnectionReturn = workflowConnectorVisit
            workflowConnectorVisit = null
            chatConnectorVisit = null
            connectorsOpen = false
        }
        return
    }

    if (showArtifacts) {
        artifactPageState.SaveableStateProvider("artifacts") {
            ArtifactsRoute(
                artifacts,
                list.threads,
                listWidth,
                onClose = { closeArtifacts(restoreFocus = searchArtifactId == null) },
                searchArtifactId = searchArtifactId,
                searchArtifactIsImage = navigation.artifacts?.searchResultIsImage == true,
                searchArtifactIsVideo = navigation.artifacts?.searchResultIsVideo == true,
                startupRecovery = startupRecovery.takeIf { chats == null },
                onSource = { source ->
                    cancelNotificationRouting()
                    leaveWorkflowChat()
                    clearConversationLinks()
                    closeFind()
                    conversations.open(source.id)
                    navigation =
                        navigation.copy(
                            artifacts = navigation.artifacts?.copy(sourceId = source.id),
                        )
                },
            )
        }
        return
    }

    val title =
        when (settings) {
            SettingsDestination.Overview,
            SettingsDestination.Instructions -> stringResource(R.string.settings)
            SettingsDestination.ModelAccounts -> stringResource(R.string.settings_model_accounts)
            SettingsDestination.CreditBalance -> stringResource(R.string.settings_credit_balance)
            SettingsDestination.ProactiveServices ->
                stringResource(R.string.settings_proactive_services)
            SettingsDestination.BuiltInTools -> stringResource(R.string.settings_built_in_tools)
            SettingsDestination.Account -> stringResource(R.string.settings_account_security)
            SettingsDestination.DeveloperOptions ->
                stringResource(R.string.settings_developer_options)
            null ->
                when (target) {
                    WorkspaceTarget.List ->
                        stringResource(
                            if (wideWelcome) R.string.composer_new else R.string.app_name,
                        )
                    WorkspaceTarget.ForYou -> stringResource(R.string.for_you)
                    is WorkspaceTarget.Chat ->
                        thread?.title?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.chat_untitled)
                    is WorkspaceTarget.NewChat -> stringResource(R.string.composer_new)
                }
        }
    val projectId =
        when {
            createdId != null && provisionalChat != null -> provisionalChat.projectId
            selectedDestination != null -> selectedDestination?.projectId
            else -> newChat?.projectId ?: thread?.projectId
        }
    val projectSubtitle = projectId?.let { id ->
        list.projects.firstOrNull { it.id == id }?.name ?: awaitingProjectChildren[id]?.name
    }
    val useConversationTitleStyle = settings == null && target != WorkspaceTarget.ForYou
    val baseConversationTitleStyle = MaterialTheme.typography.titleMedium
    val conversationTitleStyle =
        remember(baseConversationTitleStyle) {
            baseConversationTitleStyle.copy(
                fontSize = 18.sp,
                lineHeight = 24.sp,
                letterSpacing = 0.sp,
            )
        }
    val titleLineHeight =
        if (useConversationTitleStyle) conversationTitleStyle.lineHeight
        else MaterialTheme.typography.titleLarge.lineHeight
    val subtitleLineHeight = MaterialTheme.typography.labelMedium.lineHeight
    val appBarHeight =
        with(LocalDensity.current) {
            val textHeight =
                if (settings != null || projectSubtitle == null) titleLineHeight.toDp()
                else titleLineHeight.toDp() + subtitleLineHeight.toDp()
            maxOf(TopAppBarDefaults.TopAppBarExpandedHeight, textHeight + 16.dp)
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
    val stopPlacement = remember(controlThreadId) { ConversationStopPlacement() }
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

    val queueCount =
        runActions?.takeIf { canOpenQueue && !conversationMissing }?.presentation?.queue?.size ?: 0
    LaunchedEffect(conversationMissing) {
        if (conversationMissing) queueOpenState?.value = false
    }
    LaunchedEffect(shareOverlayDismiss) {
        if (shareOverlayDismiss > 0) queueOpenState?.value = false
    }
    LaunchedEffect(queueOpen, queueCount) {
        if (!queueOpen && restoreQueueTrigger?.value == true) {
            restoreQueueTrigger.value = false
            if (queueCount > 0) queueTrigger.requestFocus()
        }
    }
    fun rowAction(id: String, action: ChatRowAction, fromConversation: Boolean = false) {
        val feedbackFromConversation = action == ChatRowAction.Delete && fromConversation
        val started =
            chats?.performRowAction(
                id,
                action,
                fromConversation,
                feedbackWorkflowId =
                    workflowRoute.id.takeIf {
                        feedbackFromConversation && chatFromWorkflows
                    },
                feedbackInSearch =
                    feedbackFromConversation && !chatFromWorkflows && returnSearchRoute().isOpen,
            ) == true
        if (
            started && action == ChatRowAction.Delete && (target as? WorkspaceTarget.Chat)?.id == id
        ) {
            if (chatFromWorkflows) returnToWorkflows() else returnToList()
        }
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
        val destinations = list.projectDestinations(chat)
        val from = ChatMoveTarget(id, fromList)
        if (destinations.size == 1) moveChat(from, destinations[0].id)
        else if (destinations.isNotEmpty()) moveTarget = from
    }
    moveTarget?.let { from ->
        WorkspaceChatMovePicker(from.threadId, listState, dismiss = { moveTarget = null }) {
            destination ->
            moveTarget = null
            moveChat(from, destination)
        }
    }
    val detailActions =
        @Composable {
            if (!conversationMissing && !stopPlacement.inline && runActions?.currentRunId != null)
                ConversationStopButton(runActions, stopPlacement, inline = false)
            if (queueCount > 0) {
                ConversationQueueButton(
                    queueCount,
                    onClick = {
                        restoreQueueTrigger?.value = queueTriggerFocused
                        queueOpenState?.value = true
                    },
                    modifier =
                        Modifier.focusRequester(queueTrigger).onFocusChanged {
                            queueTriggerFocused = it.isFocused
                        },
                )
            }
            ConversationToolbarActions(
                state = listState.value,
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
                                    )
                            }
                        }
                    },
                dismissToken = shareOverlayDismiss,
            )
            LaunchedEffect(Unit) {
                if (restoreConversationActionsFocus && actionableThread != null) {
                    restoreConversationActionsFocus = false
                    resourcesFocus.requestFocus()
                }
            }
        }

    val toolbarActions =
        @Composable {
            if (settings == null && !searchActive) {
                key(shareEpoch) {
                    WorkspaceToolbarActions(
                        showFilter = showList,
                        list = listState.value,
                        selectFilter = listOwner?.let { it::selectFilter },
                        markAllRead = chats?.let { it::markAllRead },
                        update = updateToolbarAction.takeIf { showList },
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
                        openProjectCreation = namePresentation?.let { it::openProjectCreation },
                    )
                }
                if (namePresentation?.restoreCreationFocus == true) {
                    LaunchedEffect(namePresentation) {
                        settingsFocus.requestFocus()
                        namePresentation.finishCreationFocus()
                    }
                }
                LaunchedEffect(Unit) {
                    if (restoreSettingsFocus) {
                        restoreSettingsFocus = false
                        settingsFocus.requestFocus()
                    }
                }
            }
        }
    val listToolbar =
        @Composable {
            Column {
                WorkspaceListToolbar(
                    widthDp = window.width,
                    listWidth = listWidth,
                    avatar = workspaceAvatar,
                    searchFocus = searchEntryFocus,
                    onSearchFocusChanged = { searchEntryFocused = it },
                    openSearch = ::openSearch,
                    actions = toolbarActions,
                )
                WorkspaceToolEntries(
                    openWorkflows = { openWorkflows() },
                    workflowsFocus = workflowsFocus,
                    onWorkflowsFocusChanged = { workflowEntryFocused = it },
                    openArtifacts = { openArtifacts() },
                    artifactFocus = artifactEntryFocus,
                    connectorFocus = connectorEntryFocus,
                    onConnectorFocusChanged = { connectorEntryFocused = it },
                    openConnectors = {
                        cancelNotificationRouting()
                        restoreConnectorFocus = connectorEntryFocused
                        focus.clearFocus()
                        keyboard?.hide()
                        connectorsOpen = true
                    },
                )
                LaunchedEffect(Unit) {
                    if (restoreConnectorFocus) {
                        restoreConnectorFocus = false
                        connectorEntryFocus.requestFocus()
                    }
                }
            }
            LaunchedEffect(chatFromWorkflows) {
                if (restoreSearchFocus) {
                    restoreSearchFocus = false
                    searchEntryFocus.requestFocus()
                }
                if (restoreWorkflowFocus && !chatFromWorkflows) {
                    restoreWorkflowFocus = false
                    workflowsFocus.requestFocus()
                }
                if (restoreArtifactEntryFocus) {
                    restoreArtifactEntryFocus = false
                    artifactEntryFocus.requestFocus()
                }
            }
        }
    val detailBar =
        @Composable {
            WorkspaceDetailTopBar(
                title = title,
                subtitle = projectSubtitle.takeIf { settings == null },
                titleStyle =
                    if (useConversationTitleStyle) conversationTitleStyle
                    else MaterialTheme.typography.titleLarge,
                onBack =
                    if (settings != null || showWorkspaceBack || findVisit?.target != null) {
                        {
                            focus.clearFocus()
                            keyboard?.hide()
                            back()
                        }
                    } else null,
                backLabel =
                    stringResource(
                        if (
                            (artifactSource != null || linkedFrom?.fromPreview == true) &&
                                settings == null &&
                                findVisit?.target == null
                        )
                            R.string.artifact_return_preview
                        else R.string.back,
                    ),
                noBackTitleStartInset = if (listWidth == 344) 40.dp else 32.dp,
                windowInsets =
                    if (settings == null && listWidth != null) WindowInsets(0, 0, 0, 0)
                    else TopAppBarDefaults.windowInsets,
                actions = if (settings == null) ({ detailActions() }) else null,
            )
        }

    Scaffold(
        modifier =
            Modifier.fillMaxSize()
                .onGloballyPositioned { stopPlacement.contentCoordinates = it }
                .pointerInput(stopPlacement) {
                    awaitEachGesture {
                        val down =
                            awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial,
                            )
                        stopPlacement.onContentPress(down.position)
                    }
                },
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = {
            if (!showChatList && !searchPaneVisible && visibleConversationId == null) {
                // The visible host can move into the model picker during the same notice.
                WorkspaceFeedbackTimeout(snackbar)
                if (!feedbackInOverlay)
                    WorkspaceFeedbackHost(
                        snackbar,
                        Modifier.padding(bottom = if (settings != null) 8.dp else 16.dp),
                        manageTimeout = false,
                    )
            }
        },
        topBar = {
            if (!showingFind && codeVisit == null && !compactForYouEditor) {
                if (settings == null && listWidth == null && showList && !searchActive) {
                    Box(Modifier.windowInsetsPadding(TopAppBarDefaults.windowInsets)) {
                        listToolbar()
                    }
                } else if (
                    settings != null ||
                        listWidth == null &&
                            !searchActive &&
                            resourcesId == null &&
                            inlineArtifactLink == null
                ) {
                    detailBar()
                }
            }
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
            if (settings != null) {
                SettingsPage(subpagePosition, progress = { settingsProgress(settings) }) { viewport
                    ->
                    settingsContent(
                        settings,
                        viewport,
                        { destination ->
                            restoreModelAccountsFailureId = null
                            navigation =
                                navigation.copy(
                                    settings = destination,
                                    settingsReturnDirectly = false,
                                )
                        },
                        ::back,
                    )
                }
            } else {
                if (!showChatList && startupRecovery != null) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { startupRecovery() }
                }
                WorkspaceTwoPaneLayout(
                    listWidth = listWidth,
                    showList = showList,
                    showDetail =
                        wideWelcome ||
                            codeVisit != null ||
                            (!searchActive && target != WorkspaceTarget.List) ||
                            (chats != null && listWidth != null),
                    list = { listModifier ->
                        Column(
                            listModifier,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (searchActive) {
                                WorkspaceSearchPane(
                                    listState = listState,
                                    listOwner = listOwner,
                                    chats = chats,
                                    searchState = searchState,
                                    workspaceSearch = workspaceSearch,
                                    workflowInput = workflowInput,
                                    searchWorkflowId = searchWorkflowId,
                                    focusSearch = focusSearch,
                                    workspaceReady = workspaceReady,
                                    startupRecovery = startupRecovery,
                                    searchWorkflowsAvailable = searchWorkflowsAvailable,
                                    handoffPending = handoffPending,
                                    workflowDraftError = workflowDraftError,
                                    onFocused = { focusSearch = false },
                                    onInputFocusGained = {
                                        // A late Find result must yield to focus in this pane.
                                        findVisit?.returnFocus?.cancel()
                                    },
                                    onClose = ::closeSearch,
                                    onOpenChat = {
                                        leaveWorkflowChat()
                                        openChat(it, fromSearch = true)
                                    },
                                    onOpenMessage = ::openSearchMessage,
                                    onSelectWorkflow = { id ->
                                        releaseSearchFocus()
                                        workflowDraftError = null
                                        searchWorkflowId = id
                                    },
                                    onDismissWorkflowIntro = ::dismissWorkflowIntro,
                                    onDismissUnavailableWorkflow = { id ->
                                        if (searchWorkflowId == id) dismissWorkflowIntro()
                                    },
                                    onUseWorkflow = { prefix, id ->
                                        workflowDraft(prefix, id, fromSearch = true)
                                    },
                                    onOpenWorkflowDetails = { openWorkflows(it) },
                                    onOpenArtifact =
                                        ::openArtifacts.takeIf { searchArtifactsAvailable },
                                    actionErrors = { searchSnackbar ->
                                        listOf(
                                            listNavigationError?.let { error ->
                                                PaneFeedbackError(error.order) {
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
                                    provisionalChats = provisionalChats,
                                    listPositions = listPositions,
                                    listUndoFocus = listUndoFocus,
                                    moveFocus = moveFocus,
                                    confirmingProjectDelete = confirmingProjectDelete,
                                    selectedChatId =
                                        if (listWidth != null)
                                            (target as? WorkspaceTarget.Chat)?.id ?: provisionalId
                                        else null,
                                    wide = listWidth != null,
                                    forYouVisible = forYouVisible,
                                    shareEpoch = shareEpoch,
                                    startupRecovery = startupRecovery,
                                    snackbar = snackbar,
                                    listToolbar = listToolbar,
                                    onOpenChat = {
                                        if (target != WorkspaceTarget.Chat(it.id))
                                            leaveWorkflowChat()
                                        openChat(it)
                                    },
                                    onOpenProvisionalChat = ::openProvisionalChat,
                                    onRowAction = { id, action -> rowAction(id, action) },
                                    onRequestMove = { requestMove(it, fromList = true) },
                                    onMoveFocusFinished = { request ->
                                        if (moveFocus == request) moveFocus = null
                                    },
                                    onRenameFocusFinished = ::finishRenameFocus,
                                    onConfirmProjectDelete = { id -> confirmingProjectDelete = id },
                                    onNewChat = { startNewChat(it) },
                                    onOpenForYou = {
                                        cancelNotificationRouting()
                                        leaveWorkflowChat()
                                        clearConversationLinks()
                                        closeResources()
                                        closeFind()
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
                    detail = { detailModifier ->
                        Column(
                            detailModifier,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) detailPane@{
                            if (codeVisit != null) {
                                key(codeVisit.threadId, codeVisit.target) {
                                    ConversationFullCode(
                                        checkNotNull(listOwner).history,
                                        runActions?.presentation,
                                        codeVisit,
                                        wide = listWidth != null,
                                        back = ::closeCodeReader,
                                        expand = codeReading::toggleExpanded,
                                    )
                                }
                                return@detailPane
                            }
                            if (
                                inlineArtifactLink != null &&
                                    chatArtifacts != null &&
                                    !conversationMissing
                            ) {
                                inlineArtifactPageState.SaveableStateProvider(
                                    "chat-artifact-link",
                                ) {
                                    val visit =
                                        chatArtifacts.previewVisit?.takeIf {
                                            it.initialLink == inlineArtifactLink &&
                                                it.threadId == (thread?.id ?: provisionalId)
                                        }
                                    val close = { closeResources(returnToCard = true) }
                                    if (visit != null) {
                                        ChatArtifactSequence(
                                            chatArtifacts,
                                            visit,
                                            listWidth != null,
                                            close,
                                            threads = list.threads,
                                            onSource = ::showArtifactSource,
                                        )
                                    } else {
                                        ChatArtifactLinkPreview(
                                            chatArtifacts,
                                            inlineArtifactLink,
                                            listWidth != null,
                                            onClose = close,
                                            threadId = thread?.id ?: provisionalId,
                                            threads = list.threads,
                                            onSource = ::showArtifactSource,
                                        )
                                    }
                                }
                                return@detailPane
                            }
                            if (resourcesId != null && chatArtifacts != null) {
                                val conversation by
                                    checkNotNull(chats)
                                        .history
                                        .uiState
                                        .collectAsStateWithLifecycle()
                                LifecycleStartEffect(checkNotNull(chats).history, resourcesId) {
                                    checkNotNull(chats).history.invalidate(resourcesId)
                                    onStopOrDispose {}
                                }
                                val availableChats =
                                    remember(list.threads) {
                                        list.threads
                                            .filter { it.hidden != true }
                                            .associate { it.id to it.title }
                                    }
                                resourcesPageState.SaveableStateProvider(
                                    "chat-resources:$resourcesId",
                                ) {
                                    ChatArtifactResources(
                                        chatArtifacts,
                                        resourcesId,
                                        listWidth != null,
                                        onClose = { closeResources(returnToActions = true) },
                                        history =
                                            conversation.takeIf { it.thread?.id == resourcesId }
                                                ?: ConversationUiState(),
                                        resourceFocusKey = linkFocusKey,
                                        availableRelatedChats = availableChats,
                                        threads = list.threads,
                                        onSource = ::showArtifactSource,
                                        onResourceFocusTaken = { linkFocusKey = null },
                                        onOpenLink = { link, key ->
                                            openMessageLink(
                                                link,
                                                ConversationLinkSource(key, null),
                                            )
                                        },
                                        onOpenWorkflow =
                                            if (workflows != null) {
                                                { id, key ->
                                                    openWorkflows(id, WorkflowTab.Automations, key)
                                                }
                                            } else null,
                                    )
                                }
                                return@detailPane
                            }
                            if (showingFind) {
                                Box(Modifier.fillMaxSize().imePadding()) {
                                    ConversationFind(
                                        checkNotNull(findVisit),
                                        onClose = { closeFind(returnToActions = true) },
                                    )
                                }
                                return@detailPane
                            }
                            if (
                                listWidth != null &&
                                    (target != WorkspaceTarget.List || wideWelcome) &&
                                    !compactForYouEditor
                            ) {
                                detailBar()
                            }
                            val contentWidth = Modifier.widthIn(max = ConversationContentMaxWidth)
                            Column(
                                Modifier.fillMaxWidth().weight(1f).imePadding(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                val chatTarget = target as? WorkspaceTarget.Chat
                                val confirmedTarget = actionableThread?.let {
                                    ComposerTarget(threadId = it.id, projectId = it.projectId)
                                }
                                val composerTarget =
                                    newTarget
                                        ?: confirmedTarget
                                        ?: chatTarget
                                            ?.takeIf { awaitingCreatedChat && !conversationMissing }
                                            ?.let { ComposerTarget(threadId = it.id) }
                                val hasComposer =
                                    composerTarget != null &&
                                        composer != null &&
                                        (newTarget != null || pendingNewChat == null)
                                var followup by
                                    remember(chatTarget, confirmedTarget) {
                                        mutableStateOf<String?>(null)
                                    }
                                when (target) {
                                    WorkspaceTarget.ForYou ->
                                        if (
                                            forYou != null &&
                                                forYouState != null &&
                                                composer != null
                                        )
                                            ForYouScreen(
                                                forYou,
                                                forYouState,
                                                composer,
                                                attachmentPicker,
                                                forYouPositions,
                                                editorState = forYouEditorState,
                                                wide = listWidth != null,
                                                compactEditor = compactForYouEditor,
                                                stopPlacement = stopPlacement,
                                                appBarHeight =
                                                    if (compactForYouEditor) 0.dp else appBarHeight,
                                                openUploadedAttachment = openComposerAttachment,
                                                attachmentImages = chatArtifacts?.inlineImages,
                                            )
                                    is WorkspaceTarget.Chat ->
                                        conversations.Content(target.id) {
                                            ConversationRoute(
                                                checkNotNull(listOwner).history,
                                                target.id,
                                                listState.value,
                                                Modifier.weight(1f),
                                                composer = composer,
                                                historyAvailable = !awaitingCreatedChat,
                                                controls = runActions,
                                                stopPlacement = stopPlacement,
                                                feedback =
                                                    conversationSnackbar.takeIf {
                                                        visibleConversationId == target.id &&
                                                            !conversationFeedbackInOptions
                                                    },
                                                feedbackBottomPadding =
                                                    if (hasComposer) 8.dp - ChatComposerTopInset
                                                    else 8.dp,
                                                restorePaneFocus = {
                                                    resourcesFocus.requestFocus()
                                                },
                                                queueOpen = queueOpen,
                                                queuePosition = queuePosition,
                                                dismissQueue = { queueOpenState?.value = false },
                                                codeReading = codeReading,
                                                readVisit = conversationReadVisit,
                                                modelOptions =
                                                    defaultModel
                                                        ?.state
                                                        ?.collectAsStateWithLifecycle()
                                                        ?.value
                                                        ?.options,
                                                actionOrgId = actionOrgId,
                                                actionUserId = actionUserId,
                                                onFollowup =
                                                    if (hasComposer && confirmedTarget != null) {
                                                        { prompt -> followup = prompt }
                                                    } else null,
                                                artifactActions =
                                                    thread?.let {
                                                        conversationArtifactActions(it.id)
                                                    },
                                                findTarget = findVisit?.target,
                                                linkPosition = linkPosition,
                                                onLink = ::openMessageLink,
                                                canOpenTriggerLink = ::canOpenTriggerLink,
                                                linkFocusKey = linkFocusKey,
                                                onLinkFocusRestored = { linkFocusKey = null },
                                                onLinkUnavailable =
                                                    linkedFrom?.let { source ->
                                                        { confirmed ->
                                                            returnFromUnavailableLink(
                                                                source,
                                                                confirmed,
                                                            )
                                                        }
                                                    },
                                                searchMessageAnchor =
                                                    navigation.searchMessageAnchor.takeIf {
                                                        artifactSource == null &&
                                                            navigation.target == target
                                                    },
                                                onSearchMessageResolved = { anchor, found ->
                                                    if (
                                                        navigation.target == target &&
                                                            navigation.searchMessageAnchor == anchor
                                                    ) {
                                                        navigation =
                                                            navigation.copy(
                                                                searchMessageAnchor = null,
                                                            )
                                                        if (!found) {
                                                            showConversationNavigationError(
                                                                target.id,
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
                                                                    restoreModelAccountsFailureId =
                                                                        null
                                                                }
                                                            } else null,
                                                        onOpenModelAccounts = { restore ->
                                                            restoreModelAccountsFailureId =
                                                                failure.id.takeIf { restore }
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
                                                    )
                                                else ConversationFailureCard(failure)
                                            }
                                        }
                                    is WorkspaceTarget.NewChat,
                                    WorkspaceTarget.List -> {
                                        val destinationClearance =
                                            composerDestinationHeadroom(interactive = true) -
                                                ChatComposerTopInset
                                        val newChatFeedback = conversationSnackbar.takeIf {
                                            firstSendFeedbackTarget != null &&
                                                !conversationFeedbackInOptions
                                        }
                                        Box(Modifier.fillMaxWidth().weight(1f)) {
                                            if (provisionalId != null) {
                                                conversations.Content(provisionalId) {
                                                    ConversationRoute(
                                                        checkNotNull(chats).history,
                                                        provisionalId,
                                                        listState.value,
                                                        Modifier.fillMaxSize(),
                                                        composer = composer,
                                                        historyAvailable = provisionalChat != null,
                                                        controls = runActions,
                                                        modelOptions =
                                                            defaultModel
                                                                ?.state
                                                                ?.collectAsStateWithLifecycle()
                                                                ?.value
                                                                ?.options,
                                                        actionOrgId = actionOrgId,
                                                        actionUserId = actionUserId,
                                                        stopPlacement = stopPlacement,
                                                        feedback =
                                                            conversationSnackbar.takeIf {
                                                                visibleConversationId ==
                                                                    provisionalId &&
                                                                    !conversationFeedbackInOptions
                                                            },
                                                        restorePaneFocus = {
                                                            resourcesFocus.requestFocus()
                                                        },
                                                        artifactActions =
                                                            conversationArtifactActions(
                                                                provisionalId,
                                                            ),
                                                        queueOpen = queueOpen,
                                                        queuePosition = queuePosition,
                                                        dismissQueue = {
                                                            queueOpenState?.value = false
                                                        },
                                                    )
                                                }
                                            } else if (newTarget != null) {
                                                val welcome =
                                                    contentWidth
                                                        .align(Alignment.TopCenter)
                                                        .then(
                                                            if (wideWelcome)
                                                                Modifier.testTag(
                                                                    "workspace_new_chat",
                                                                )
                                                            else Modifier,
                                                        )
                                                NewConversationWelcome(
                                                    welcome.padding(bottom = destinationClearance),
                                                )
                                            }
                                            if (newChatFeedback != null) {
                                                Box(Modifier.align(Alignment.BottomCenter)) {
                                                    WorkspaceFeedbackHost(
                                                        newChatFeedback,
                                                        Modifier.padding(
                                                                bottom =
                                                                    destinationClearance + 8.dp,
                                                            )
                                                            .testTag("conversation_feedback"),
                                                        manageTimeout = false,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                if (hasComposer) {
                                    val composerId = chatTarget?.id ?: composerTarget.key
                                    val conversationModel =
                                        if (chats != null && actionableThread != null) {
                                            val modelEdits by
                                                remember(listState, actionableThread.id) {
                                                    derivedStateOf {
                                                        listState.value.conversationModelEdits[
                                                                actionableThread.id]
                                                    }
                                                }
                                            ConversationModelControls(
                                                chats,
                                                actionableThread,
                                                modelEdits,
                                            )
                                        } else null
                                    conversations.ComposerContent(composerId) {
                                        ChatComposerField(
                                            composer,
                                            composerTarget,
                                            modifier = contentWidth,
                                            followup = followup,
                                            onFollowupInserted = { followup = null },
                                            beforeSend = {
                                                if (wideWelcome)
                                                    startNewChat(null, resetDestination = false)
                                            },
                                            sendAvailable =
                                                workspaceReady &&
                                                    (newTarget != null || confirmedTarget != null),
                                            workspacePreparing = !workspaceReady,
                                            connectorOptions = composerConnectorOptions,
                                            manageConnectors = {
                                                manageChatConnectors(composerTarget, it)
                                            },
                                            defaultModel =
                                                defaultModel.takeIf {
                                                    newTarget != null || confirmedTarget != null
                                                },
                                            conversationModel = conversationModel,
                                            conversationSnackbar =
                                                conversationSnackbar.takeIf {
                                                    firstSendFeedbackTarget != null ||
                                                        chatTarget != null &&
                                                            visibleConversationId == chatTarget.id
                                                },
                                            onOptionsFeedbackInOverlay = {
                                                conversationFeedbackInOptions = it
                                            },
                                            onConnectorFeedbackInSheet = {
                                                connectorFeedbackInSheet = it
                                            },
                                            attachmentPicker = attachmentPicker,
                                            openUploadedAttachment = openComposerAttachment,
                                            attachmentImages = chatArtifacts?.inlineImages,
                                            stopPlacement = stopPlacement,
                                            appBarHeight = appBarHeight,
                                            sendProjects =
                                                list.projects.takeIf { newTarget != null },
                                            dismissOverlaysToken = shareOverlayDismiss,
                                            editorKey = Unit,
                                        )
                                    }
                                }
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun WorkspaceSearchPane(
    listState: State<ChatListUiState>,
    listOwner: ChatListModel?,
    chats: ChatListModel?,
    searchState: ChatSearchState,
    workspaceSearch: WorkspaceSearchModel?,
    workflowInput: State<WorkflowState>?,
    searchWorkflowId: String?,
    focusSearch: Boolean,
    workspaceReady: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
    searchWorkflowsAvailable: Boolean,
    handoffPending: Boolean,
    workflowDraftError: WorkflowDraftError?,
    onFocused: () -> Unit,
    onInputFocusGained: () -> Unit,
    onClose: () -> Unit,
    onOpenChat: (ConfirmedChat) -> Unit,
    onOpenMessage: (SearchMessageHit) -> Unit,
    onSelectWorkflow: (String) -> Unit,
    onDismissWorkflowIntro: () -> Unit,
    onDismissUnavailableWorkflow: (String) -> Unit,
    onUseWorkflow: (String, String) -> Unit,
    onOpenWorkflowDetails: (String) -> Unit,
    onOpenArtifact: ((String, ArtifactPreviewVisit?) -> Unit)?,
    actionErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?>,
) {
    val remote = workspaceSearch?.results?.collectAsStateWithLifecycle()?.value
    val workflowState = workflowInput?.value
    val workflowRead =
        remember(
            workflowState?.catalog,
            workflowState?.catalogRefreshing,
            workflowState?.catalogFailure,
            searchState.keyword,
        ) {
            if (searchState.keyword.isEmpty()) null
            else workflowState?.searchCatalog(searchState.keyword)
        }
    val intro =
        remember(workflowState?.catalog, searchWorkflowId) {
            searchWorkflowId?.let { workflowState?.searchWorkflowById(it) }
        }
    val unavailableWorkflowId = searchWorkflowId.takeIf {
        workflowRead == SearchRead.Failed ||
            workflowRead == SearchRead.AccessLost ||
            workflowRead is SearchRead.Ready && intro == null
    }
    val currentDismissUnavailable by rememberUpdatedState(onDismissUnavailableWorkflow)
    LaunchedEffect(unavailableWorkflowId) {
        if (unavailableWorkflowId != null) {
            currentDismissUnavailable(unavailableWorkflowId)
        }
    }
    val recents = workspaceSearch?.recentlyOpened?.collectAsStateWithLifecycle()?.value
    WorkspaceSearchScreen(
        state = listState.value,
        search = searchState,
        focusOnEntry = focusSearch,
        onFocused = onFocused,
        onInputFocusGained = onInputFocusGained,
        onClose = onClose,
        resolveMessageChats = { ids -> listOwner?.resolveSearchChats(ids) ?: emptySet() },
        onOpen = onOpenChat,
        remote = remote,
        workflowResults = workflowRead,
        workflowReadStartedAt = workflowState?.catalogStartedAt,
        workspacePreparation =
            when {
                workspaceReady -> null
                startupRecovery != null && chats == null -> SearchRead.Failed
                else -> SearchRead.Loading
            },
        actionErrors = actionErrors,
        recentlyOpened = recents.orEmpty(),
        onOpenMessage = onOpenMessage,
        restoreResultFocus = searchWorkflowId == null,
        onMoreArtifacts = { term, cursor -> workspaceSearch?.nextArtifacts(term, cursor) },
        onOpenWorkflow =
            if (!searchWorkflowsAvailable) null else ({ hit -> onSelectWorkflow(hit.id) }),
        onOpenArtifact = onOpenArtifact,
    )
    if (searchWorkflowsAvailable && intro != null) {
        SearchWorkflowIntro(
            intro,
            canStartDraft = workspaceReady,
            pending = handoffPending,
            failed = workflowDraftError?.workflowId == intro.id,
            onClose = onDismissWorkflowIntro,
            onUse = { onUseWorkflow("/${intro.name} ", intro.id) },
            onOpenDetails = { onOpenWorkflowDetails(intro.id) },
        )
    }
}

@Composable
private fun WorkspaceChatListPane(
    listState: State<ChatListUiState>,
    listOwner: ChatListModel?,
    chats: ChatListModel?,
    cachedStartupChats: ChatListModel?,
    composer: ChatComposerModel?,
    composerInput: State<ComposerState>?,
    projectExpansion: ProjectExpansionModel?,
    namePresentation: WorkspaceNamePresentation?,
    forYouState: State<ForYouState>?,
    awaitingProjectChildren: Map<String, NewProjectChild>,
    provisionalChats: List<ProvisionalChat>,
    listPositions: List<LazyListState>,
    listUndoFocus: DirectoryReturnFocus,
    moveFocus: ProjectMoveFocus?,
    confirmingProjectDelete: String?,
    selectedChatId: String?,
    wide: Boolean,
    forYouVisible: Boolean,
    shareEpoch: Int,
    startupRecovery: (@Composable () -> Unit)?,
    snackbar: SnackbarHostState,
    listToolbar: @Composable () -> Unit,
    onOpenChat: (ConfirmedChat) -> Unit,
    onOpenProvisionalChat: (ProvisionalChat) -> Unit,
    onRowAction: (String, ChatRowAction) -> Unit,
    onRequestMove: (String) -> Unit,
    onMoveFocusFinished: (ProjectMoveFocus) -> Unit,
    onRenameFocusFinished: (WorkspaceRenameTarget) -> Unit,
    onConfirmProjectDelete: (String) -> Unit,
    onNewChat: (String?) -> Unit,
    onOpenForYou: () -> Unit,
) {
    if (wide) listToolbar()
    val observed = listState.value
    val pendingProjectChildren by
        remember(composerInput) {
            derivedStateOf(structuralEqualityPolicy()) {
                composerInput?.value?.journal?.unconfirmedProjectChildren().orEmpty()
            }
        }
    val confirmedChildren =
        awaitingProjectChildren
            .mapNotNull { (id, child) ->
                observed.confirmedThreads.firstOrNull { it.id == child.threadId }?.let { id to it }
            }
            .toMap()
    val expandProjects =
        confirmedChildren
            .filter { (id, child) ->
                child.hidden != true &&
                    child.projectId == id &&
                    observed.projects.any { it.id == id }
            }
            .keys
    val retiredChildren =
        confirmedChildren
            .filter { (id, child) -> child.hidden == true || child.projectId != id }
            .keys
    val settledProjects = expandProjects + retiredChildren
    LaunchedEffect(composer, settledProjects, expandProjects) {
        if (settledProjects.isNotEmpty()) {
            expandProjects.forEach { projectExpansion?.setExpanded(it, true) }
            composer?.acknowledgeProjectChildren(settledProjects)
        }
    }
    val missingChildren =
        if (observed.listPhase == ChatReadPhase.Ready)
            awaitingProjectChildren - confirmedChildren.keys
        else emptyMap()
    if (chats != null && composer != null && missingChildren.isNotEmpty()) {
        LaunchedEffect(chats, composer, missingChildren, observed.confirmedAt) {
            for ((id, child) in missingChildren) {
                if (chats.acceptedChatIsMissing(child.threadId) == true)
                    composer.acknowledgeProjectChildren(setOf(id))
            }
        }
    }
    val hiddenGroups = (awaitingProjectChildren - settledProjects) + pendingProjectChildren
    val list =
        if (hiddenGroups.isEmpty()) observed
        else
            observed.copy(
                threads =
                    observed.threads.filterNot {
                        hiddenGroups.values.any { child -> child.threadId == it.id }
                    },
                projectList =
                    observed.projectList.copy(
                        rows = observed.projects.filterNot { it.id in hiddenGroups },
                    ),
            )
    val forYouUnreadCount by
        remember(forYouState) {
            derivedStateOf(structuralEqualityPolicy()) { forYouState?.value?.unreadCount }
        }
    key(shareEpoch) {
        ChatListScreen(
            list,
            composerInput,
            onOpenChat,
            provisionalChats,
            onOpenProvisionalChat,
            onRowAction,
            onRequestMove,
            moveFocus = moveFocus,
            onMoveFocusFinished = onMoveFocusFinished,
            renameThread = { id, restore ->
                namePresentation?.openChat(
                    id,
                    fromConversation = false,
                    restoreFocus = restore,
                    list = listState.value,
                )
            },
            renameProject = { id, restore ->
                namePresentation?.openProject(id, restore, listState.value)
            },
            setProjectArchived = { id, archived ->
                chats?.setProjectArchived(id, archived) == true
            },
            stepProject = { id, up -> chats?.stepProject(id, up) == true },
            renamingProjectId =
                (namePresentation?.editor?.target as? WorkspaceRenameTarget.Project)?.id,
            renameFocus = namePresentation?.focusReturn,
            onRenameFocusFinished = onRenameFocusFinished,
            requestDeleteProject = onConfirmProjectDelete,
            confirmingProjectDelete = confirmingProjectDelete,
            projectExpansion = projectExpansion,
            listState = listPositions[list.filter.ordinal],
            expandProjects = expandProjects,
            undoReturnFocus = listUndoFocus,
            newChat = onNewChat,
            showInbox = { listOwner?.selectFilter(ChatListFilter.Inbox) },
            selectedChatId = selectedChatId,
            wide = wide,
            newChatEnabled = composer != null,
            chatActionsEnabled = chats != null,
            cachedRowsOpen = cachedStartupChats != null,
            startupSyncPending = cachedStartupChats != null && startupRecovery == null,
            startupPending = chats == null && startupRecovery == null,
            startupRecovery = startupRecovery,
            dismissProjectRenameRejection = { chats?.dismissProjectRenameRejection(it) },
            forYou =
                forYouUnreadCount?.let { unreadCount ->
                    ForYouEntry(unreadCount, wide && forYouVisible, onOpenForYou)
                },
            feedback = {
                WorkspaceFeedbackHost(
                    snackbar,
                    Modifier.testTag("chat_list_feedback"),
                    restorePaneFocus = { threadId ->
                        listUndoFocus.returningFrom(threadId.orEmpty(), InputMode.Keyboard)
                    },
                )
            },
        )
    }
}

internal data class WorkspaceChatNavigation(
    val threads: List<ConfirmedChat>,
    val projects: List<ConfirmedProject>,
    val deletingProjectIds: Set<String>,
    val acceptedNewChats: List<ProvisionalChat>,
    val listPhase: ChatReadPhase,
    val projectsPhase: ChatReadPhase,
    val projectsSource: ChatListSource?,
)

@Composable
internal fun rememberWorkspaceChatNavigation(
    listState: State<ChatListUiState>,
): State<WorkspaceChatNavigation> =
    remember(listState) {
        derivedStateOf(structuralEqualityPolicy()) {
            val list = listState.value
            WorkspaceChatNavigation(
                list.threads,
                list.projects,
                list.projectList.deletingProjectIds,
                list.acceptedNewChats,
                list.listPhase,
                list.projectsPhase,
                list.projectsSource,
            )
        }
    }

@Composable
private fun WorkspaceChatMovePicker(
    threadId: String,
    listState: State<ChatListUiState>,
    dismiss: () -> Unit,
    move: (String?) -> Unit,
) {
    val list = listState.value
    val chat = list.threads.firstOrNull { it.id == threadId && it.hidden != true }
    if (
        chat != null &&
            ChatRowAction.MoveProject in list.rowActions(chat) &&
            threadId !in list.pendingRowActions
    ) {
        ProjectMovePicker(list.projectDestinations(chat), dismiss = dismiss, move = move)
    } else {
        LaunchedEffect(threadId) { dismiss() }
    }
}

/** Returns the persistent list width in dp when the window has room for both panes. */
internal fun workspaceListPaneWidth(widthDp: Int, heightDp: Int): Int? =
    when {
        !supportsWorkspacePanes(widthDp, heightDp) -> null
        widthDp >= 1100 -> 344
        else -> 320
    }
