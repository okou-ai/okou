package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactVisibilityLifecycle
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationReadSession
import ai.okou.android.chat.ConversationRunControlVerification
import ai.okou.android.chat.ConversationRunControls
import ai.okou.android.chat.ConversationShareVisit
import ai.okou.android.chat.ConversationUiState as HistoryConversationUiState
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.ForYouRowKey
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.NewProjectChild
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.ThreadResolution
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.attachmentFocusMessage
import ai.okou.android.chat.conversationRunControls
import ai.okou.android.chat.rememberConversationReadVisit
import ai.okou.android.connectors.ChatConnectorOptions
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.ConnectorVisibilityLifecycle
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.push.WorkspaceNotificationTap
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.OpenSourceLicensesVisit
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.HubArtifactVisit
import ai.okou.android.state.RecentPageState
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey
import ai.okou.android.workflows.WorkflowDraftHandoff
import ai.okou.android.workflows.WorkflowDraftOutcome
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.time.Instant
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class WorkspaceConversationSession(
    val awaitingCreatedChat: Boolean,
    val pendingNewChat: ComposerTarget?,
    val newChat: WorkspaceTarget.NewChat?,
    val wideWelcome: Boolean,
    val newTarget: ComposerTarget?,
    val activeComposerKey: String?,
    val createdId: String?,
    val provisionalId: String?,
    val detailConversationId: String?,
    val provisionalChat: ConfirmedChat?,
    val needsChatList: Boolean,
    val returnsToForYou: Boolean,
    val controlThreadId: String?,
    val runControlModel: RunControlsModel?,
    val runHistory: ConversationHistoryModel?,
    val runPresentation: @Composable () -> ConversationRunControls?,
    val conversationMissing: Boolean,
    val actionableThread: ConfirmedChat?,
    val detailPaneVisible: Boolean,
    val visibleConversationId: String?,
    val openedShare: ConversationShareVisit?,
    val activeShare: ConversationShareVisit?,
    val shareVisit: ConversationShareVisit?,
    val replyShare: ConversationShareVisit?,
    val shareChromeConversation: String?,
    val modelVisible: Boolean,
    val firstSendFeedbackTarget: String?,
    val conversationSnackbar: SnackbarHostState,
    val draftsLoaded: Boolean,
    val forkSource: ConfirmedChat?,
    val firstSendFailure: FeedbackReceipt<Int>?,
    val findHistory: State<HistoryConversationUiState>?,
    val conversationReadVisit: State<ConversationReadSession?>?,
    val copyFeedbackThreadId: String?,
    val selectedDestination: DraftSendDestination?,
    val awaitingProjectChildrenState: State<Map<String, NewProjectChild>>,
)

@Composable
internal fun rememberWorkspaceConversationSession(
    chats: ChatListModel?,
    listOwner: ChatListModel?,
    threadsState: State<List<ConfirmedChat>>,
    composer: ChatComposerModel?,
    composerInput: State<ComposerState>?,
    controls: RunControlsModel?,
    chatArtifacts: ArtifactCatalogModel?,
    navigation: WorkspaceNavigation,
    target: WorkspaceTarget,
    activeChatId: String?,
    selection: WorkspaceChatNavigation,
    hub: WorkspaceHubVisibility,
    managingChatConnectors: Boolean,
    listWidth: Int?,
    resourcesId: String?,
    inlineArtifactLink: String?,
    draftPreviewVisit: ChatDraftPreviewVisit?,
    codeVisit: ConversationCodeVisit?,
    codeVisible: Boolean,
    showingFind: Boolean,
    findVisit: ConversationFindVisit?,
    findVisible: Boolean,
    showList: Boolean,
    workspaceReady: Boolean,
    actionOrgId: String?,
    actionUserId: String?,
): WorkspaceConversationSession {
    val thread = selection.thread
    val awaitingCreatedChat = selection.awaitingCreatedChat
    val pendingNewChat by
        remember(composerInput, target) {
            derivedStateOf(structuralEqualityPolicy()) {
                (target as? WorkspaceTarget.Chat)?.let {
                    composerInput?.value?.pendingNewChat(it.id)
                }
            }
        }
    val newChat = target as? WorkspaceTarget.NewChat
    val wideWelcome = listWidth != null && target == WorkspaceTarget.List && composer != null
    val newTarget = resolveDraftTarget(target, listWidth != null, composer != null)
    val activeComposerKey = resolveActiveComposerKey(target, newTarget)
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
        remember(threadsState, provisionalId) {
                derivedStateOf(structuralEqualityPolicy()) {
                    provisionalId?.let { threadsState.value.visibleChat(it) }
                }
            }
            .value
    val settings = navigation.settings
    val showingDirectConnector = hub.showingDirectConnector
    // An open conversation uses the live list projection for its title and chat actions.
    val needsChatList =
        settings == null &&
            !hub.showingDirectWorkflow &&
            !showingDirectConnector &&
            (showList ||
                hub.hubSelectedArtifactId != null ||
                (provisionalId != null && provisionalChat == null) ||
                target is WorkspaceTarget.Chat)
    val returnsToForYou =
        navigation.forYouReturnThread != null &&
            navigation.forYouReturnThread == (target as? WorkspaceTarget.Chat)?.id
    val controlThreadId =
        if (
            hub.showingDirectWorkflow ||
                showingDirectConnector ||
                hub.hubShowingDirectoryDetail ||
                managingChatConnectors
        ) {
            null
        } else {
            when (target) {
                is WorkspaceTarget.Chat ->
                    target.id.takeIf { thread != null || awaitingCreatedChat }
                is WorkspaceTarget.NewChat -> createdId
                else -> null
            }
        }
    val runControlModel = controls.takeIf {
        settings == null &&
            controlThreadId != null &&
            pendingNewChat == null &&
            (!hub.searchActive || listWidth != null)
    }
    val runHistory = chats?.history.takeIf { runControlModel != null }
    if (runControlModel != null && runHistory != null && controlThreadId != null) {
        ConversationRunControlVerification(runControlModel, runHistory, controlThreadId)
    }
    val runPresentation: @Composable () -> ConversationRunControls? = {
        if (runControlModel != null && runHistory != null && controlThreadId != null) {
            conversationRunControls(runControlModel, runHistory, controlThreadId, composer)
        } else null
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
    val actionableThread = thread.takeUnless { conversationMissing }
    val detailPaneVisible =
        settings == null &&
            !hub.showingDirectWorkflow &&
            !showingDirectConnector &&
            !hub.hubShowingDirectoryDetail &&
            !managingChatConnectors &&
            resourcesId == null &&
            inlineArtifactLink == null &&
            draftPreviewVisit == null &&
            codeVisit == null &&
            !showingFind &&
            (listWidth != null || !hub.searchActive)
    val visibleConversationId =
        (actionableThread?.id
                ?: provisionalId?.takeIf { it == controlThreadId && !conversationMissing })
            ?.takeIf { detailPaneVisible }
    val openedShare = chats?.shareVisit?.collectAsStateWithLifecycle()?.value
    val activeShare = openedShare?.takeIf { workspaceReady && visibleConversationId == it.threadId }
    val shareVisit = activeShare?.takeIf { it.replyId == null }
    val replyShare = activeShare?.takeIf { it.replyId != null }
    val shareChromeConversation = visibleConversationId?.takeIf {
        workspaceReady && actionableThread?.id == it
    }
    val modelVisible = visibleConversationId != null || (detailPaneVisible && newTarget != null)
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
    val firstSendFailure =
        if (composer != null && firstSendFeedbackTarget != null) {
            key(composer, firstSendFeedbackTarget) {
                val feedback by composer.firstSendFeedback.collectAsStateWithLifecycle()
                feedback.takeIf { it.targetKey == firstSendFeedbackTarget }?.failures?.firstOrNull()
            }
        } else null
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
    LaunchedEffect(suspendedReadVisit) { suspendedReadVisit?.showRunActivity(null) }
    val copyFeedbackThreadId =
        visibleConversationId ?: provisionalId?.takeIf { detailPaneVisible && !conversationMissing }
    val selectedDestination by
        remember(composerInput, newTarget) {
            derivedStateOf(structuralEqualityPolicy()) {
                newTarget?.let { composerInput?.value?.entry(it)?.sendDestination }
            }
        }
    val awaitingProjectChildrenState =
        remember(composerInput) {
            derivedStateOf(structuralEqualityPolicy()) {
                composerInput?.value?.journal?.awaitingProjectChildren.orEmpty()
            }
        }
    return WorkspaceConversationSession(
        awaitingCreatedChat = awaitingCreatedChat,
        pendingNewChat = pendingNewChat,
        newChat = newChat,
        wideWelcome = wideWelcome,
        newTarget = newTarget,
        activeComposerKey = activeComposerKey,
        createdId = createdId,
        provisionalId = provisionalId,
        detailConversationId = detailConversationId,
        provisionalChat = provisionalChat,
        needsChatList = needsChatList,
        returnsToForYou = returnsToForYou,
        controlThreadId = controlThreadId,
        runControlModel = runControlModel,
        runHistory = runHistory,
        runPresentation = runPresentation,
        conversationMissing = conversationMissing,
        actionableThread = actionableThread,
        detailPaneVisible = detailPaneVisible,
        visibleConversationId = visibleConversationId,
        openedShare = openedShare,
        activeShare = activeShare,
        shareVisit = shareVisit,
        replyShare = replyShare,
        shareChromeConversation = shareChromeConversation,
        modelVisible = modelVisible,
        firstSendFeedbackTarget = firstSendFeedbackTarget,
        conversationSnackbar = conversationSnackbar,
        draftsLoaded = draftsLoaded,
        forkSource = forkSource,
        firstSendFailure = firstSendFailure,
        findHistory = findHistory,
        conversationReadVisit = conversationReadVisit,
        copyFeedbackThreadId = copyFeedbackThreadId,
        selectedDestination = selectedDestination,
        awaitingProjectChildrenState = awaitingProjectChildrenState,
    )
}

@Composable
internal fun WorkspaceHubVisibilityEffects(
    actionContext: WorkspaceActionContext,
    hub: WorkspaceHubVisibility,
    activeHubSearch: ChatSearchState,
    artifactVisit: HubArtifactVisit,
    workspaceSearch: WorkspaceSearchModel?,
    actions: WorkspaceNavigationActions,
) {
    val workflows = actionContext.workflows
    val workflowRoute = actionContext.workflowRouteState.value
    val artifacts = actionContext.artifacts
    val connectors = actionContext.connectors
    val connectorDirectory = actionContext.connectorDirectory
    val artifactPage = artifactVisit.page
    val artifactPosition = artifactVisit.position
    val artifactReturnFocus = artifactVisit.returnFocus

    LaunchedEffect(workflows, workflowRoute.id, workflowRoute.tab, hub.workflowsFullVisible) {
        actions.syncWorkflowDestination(workflowRoute, hub.workflowsFullVisible)
    }
    if (workflows != null) {
        LifecycleResumeEffect(workflows) {
            workflows.foregroundChanged(true)
            onPauseOrDispose { workflows.foregroundChanged(false) }
        }
        LaunchedEffect(workflows, hub.workflowsSearchVisible) {
            workflows.searchVisibilityChanged(hub.workflowsSearchVisible)
        }
        DisposableEffect(workflows) { onDispose { workflows.searchVisibilityChanged(false) } }
    }
    val artifactVisibleQuery = ArtifactQuery(artifactPage.filter, activeHubSearch.keyword)
    val currentArtifactQuery by rememberUpdatedState(artifactVisibleQuery)
    ArtifactVisibilityLifecycle(artifacts)
    if (hub.artifactsHubActive) {
        LaunchedEffect(artifacts, hub.artifactsFromAllSearch) {
            artifacts?.setActive(
                true,
                currentArtifactQuery,
                showCatalog = !hub.artifactsFromAllSearch,
            )
        }
        DisposableEffect(artifacts) { onDispose { artifacts?.setActive(false) } }
    }
    var previousHubKeyword by remember { mutableStateOf(activeHubSearch.keyword) }
    LaunchedEffect(activeHubSearch.keyword) {
        if (activeHubSearch.keyword != previousHubKeyword) {
            previousHubKeyword = activeHubSearch.keyword
            actionContext.workflowDirectoryPosition.requestScrollToItem(0)
            actionContext.connectorPosition.requestScrollToItem(0)
        }
    }
    var previousArtifactQuery by actionContext.previousArtifactQueryState
    LaunchedEffect(
        artifactVisit,
        hub.artifactsCatalogOpen,
        hub.artifactsFromAllSearch,
        artifactVisibleQuery,
    ) {
        if (hub.artifactsCatalogOpen && !hub.artifactsFromAllSearch) {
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
    ConnectorVisibilityLifecycle(connectors, hub.connectorsOpen)
    LaunchedEffect(connectors, hub.connectorsOpen, hub.connectorsCatalogOpen) {
        connectors?.setOpen(hub.connectorsOpen, loadBrowse = hub.connectorsCatalogOpen)
    }
    if (hub.connectorsOpen) {
        DisposableEffect(connectors) { onDispose { connectors?.setOpen(false) } }
    }
    LaunchedEffect(connectors, hub.connectorsOpen, hub.selectedConnector) {
        if (hub.connectorsOpen) connectors?.select(hub.selectedConnector)
    }
    val activeConnectorFilter = hub.connectorBrowseFilter.takeIf { hub.searchActive }
    LaunchedEffect(connectors, hub.connectorsOpen, activeConnectorFilter) {
        if (hub.connectorsOpen) connectors?.setFilter(activeConnectorFilter)
    }
    var enteredConnectorDirectory by actionContext.enteredConnectorDirectoryState
    var enteredConnectorConnected by actionContext.enteredConnectorConnectedState
    LaunchedEffect(connectors, connectorDirectory.connected, hub.connectorDirectoryVisible) {
        if (!hub.connectorDirectoryVisible) {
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
        hub.searchKeyword,
        activeHubSearch.type,
        hub.searchArtifactsAvailable,
        visible = hub.searchActive && !hub.phoneHubDetailVisible,
    )
}

@Composable
internal fun WorkspaceNavigationEffects(
    actionContext: WorkspaceActionContext,
    hub: WorkspaceHubVisibility,
    session: WorkspaceConversationSession,
    forYou: ForYouModel?,
    forYouChat: String?,
    selectedForYouCard: String?,
    forYouVisible: Boolean,
    forYouPositions: RecentPageState,
    forYouEditorState: RecentPageState,
    threadsState: State<List<ConfirmedChat>>,
    target: WorkspaceTarget,
    activeChatId: String?,
    selection: WorkspaceChatNavigation,
    linkedFrom: ConversationLinkReturn?,
    chatFromWorkflows: Boolean,
    hasPendingNotification: Boolean,
    pendingNotification: WorkspaceNotificationTap?,
    incomingShare: IncomingShare?,
    consumeIncomingShare: (String) -> IncomingShare?,
    findVisit: ConversationFindVisit?,
    findVisible: Boolean,
    draftHandoff: WorkflowDraftHandoff?,
    composerConnectorOptions: ChatConnectorOptions?,
    inlineArtifactLink: String?,
    resourcesId: String?,
    lostInMemoryArtifactPreview: Boolean,
    draftPreviewVisit: ChatDraftPreviewVisit?,
    licensesVisit: OpenSourceLicensesVisit?,
    defaultModel: DefaultModelSettings?,
    memberPreferences: MemberPreferencesModel?,
    recovery: AssistantRecoveryModel?,
    controls: RunControlsModel?,
    copyFeedback: ConversationCopyFeedback,
    listNavigationErrors: SnapshotStateList<ListNavigationError>,
    searchPaneVisible: Boolean,
    workspaceSearch: WorkspaceSearchModel?,
    visibleThread: ConfirmedChat?,
    renameFocus: WorkspaceRenameTarget?,
    listUndoFocus: DirectoryReturnFocus,
    missingChat: String,
    historyFailed: String,
    actions: WorkspaceNavigationActions,
) {
    val chats = actionContext.chats
    val listOwner = actionContext.listOwner
    val composer = actionContext.composer
    val connectors = actionContext.connectors
    val workflows = actionContext.workflows
    val artifacts = actionContext.artifacts
    val chatArtifacts = actionContext.chatArtifacts
    val artifactPage = actionContext.hubArtifacts.active.page
    val findHost = actionContext.findHost
    val codeReading = actionContext.codeReading
    val conversations = actionContext.conversations
    val focus = actionContext.focus
    val keyboard = actionContext.keyboard
    val thread = selection.thread
    var navigation by actionContext.navigationState
    var chatConnectorVisit by actionContext.chatConnectorVisitState
    var connectorPermissionsReturnKey by actionContext.connectorPermissionsReturnKeyState
    var restoreForYouEntry by actionContext.restoreForYouEntryState
    var composerOverlayDismiss by actionContext.composerOverlayDismissState
    val settings = navigation.settings

    if (
        settings == SettingsDestination.OpenSourceLicenseDetail &&
            licensesVisit?.catalog != null &&
            licensesVisit.detail == null
    ) {
        LaunchedEffect(Unit) {
            navigation = navigation.copy(settings = SettingsDestination.OpenSourceLicenses)
        }
    }
    LaunchedEffect(defaultModel, memberPreferences, settings) {
        defaultModel?.showSettings(settings)
        memberPreferences?.showSettings(settings != null)
    }
    LaunchedEffect(chatArtifacts, target) {
        (target as? WorkspaceTarget.Chat)?.let { chatArtifacts?.inlineImages?.revisit(it.id) }
    }
    LaunchedEffect(listOwner, activeChatId, findHost.visit) {
        if (
            listOwner != null && findHost.visit != null && findHost.visit?.threadId != activeChatId
        ) {
            findHost.visit = null
        }
    }
    if (lostInMemoryArtifactPreview) {
        val savedFocus = navigation.chatArtifactFocusKey
        LaunchedEffect(navigation.chatArtifactLink, savedFocus) {
            val inlineFocus = savedFocus?.takeIf { it.startsWith("link/") }?.removePrefix("link/")
            if (inlineFocus != null) actionContext.linkFocusKeyState.value = inlineFocus
            navigation =
                navigation.copy(
                    chatArtifactLink = null,
                    chatArtifactFocusKey = if (inlineFocus != null) null else savedFocus,
                )
        }
    }
    if (
        chatArtifacts != null &&
            !(hub.workspaceActive && (inlineArtifactLink != null || resourcesId != null))
    ) {
        LaunchedEffect(chatArtifacts) { chatArtifacts.previewStore.clearSaveResult() }
    }
    LaunchedEffect(listOwner, activeChatId) {
        if (listOwner != null) codeReading.retainChat(activeChatId)
    }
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
    LaunchedEffect(actionContext.showChatList, restoreForYouEntry) {
        if (actionContext.showChatList && restoreForYouEntry) {
            listUndoFocus.returningFrom(ForYouRowKey, actionContext.returnInputMode.inputMode)
            restoreForYouEntry = false
        }
    }
    LaunchedEffect(chats, actionContext.showChatList, searchPaneVisible) {
        listNavigationErrors.removeAll {
            if (it.inSearch) !searchPaneVisible else !actionContext.showChatList
        }
    }
    DisposableEffect(chats, searchPaneVisible) {
        onDispose { if (searchPaneVisible) chats?.retireSearchDeleteFeedback() }
    }
    LaunchedEffect(workspaceSearch, visibleThread?.id, visibleThread?.archived) {
        if (visibleThread != null) workspaceSearch?.opened(visibleThread)
    }
    LaunchedEffect(composerOverlayDismiss) {
        if (composerOverlayDismiss > 0) {
            withFrameNanos {}
            composerOverlayDismiss = 0
        }
    }
    DisposableEffect(chats, session.needsChatList) {
        chats?.listVisibilityChanged(session.needsChatList)
        onDispose { chats?.listVisibilityChanged(false) }
    }
    DisposableEffect(chats, actionContext.showChatList) {
        chats?.listPaneVisibilityChanged(actionContext.showChatList)
        onDispose { chats?.listPaneVisibilityChanged(false) }
    }
    LaunchedEffect(actionContext.showChatList) {
        if (!actionContext.showChatList) actionContext.moveFocusState.value = null
    }

    if (findVisit != null && chats != null && target is WorkspaceTarget.Chat) {
        LaunchedEffect(chats.history, target.id, findVisit, findVisible) {
            chats.history.observe(target.id).first { state ->
                state.phase == HistoryPhase.Missing ||
                    (state.thread?.id == target.id &&
                        findVisit.hasLoadedMessages &&
                        state.transcript == null)
            }
            if (findHost.visit === findVisit) {
                if (findVisible) actions.closeFind() else findHost.visit = null
            }
        }
    }
    LaunchedEffect(forYou, forYouChat, forYouVisible) {
        val requestedChat = forYouChat
        if (forYou != null && requestedChat != null && forYouVisible) {
            forYou.takeOpenChat(requestedChat)
            val destination = threadsState.value.visibleChat(requestedChat)
            if (destination != null) {
                actions.openChat(destination)
                navigation = navigation.copy(forYouReturnThread = destination.id)
            } else {
                forYou.chatUnavailable()
            }
        }
    }
    LaunchedEffect(incomingShare?.id, composer) {
        val share = incomingShare ?: return@LaunchedEffect
        val activeComposer = composer ?: return@LaunchedEffect
        activeComposer.uiState.first { it.canReceiveShare }
        val consumed = consumeIncomingShare(share.id) ?: return@LaunchedEffect
        actionContext.cancelNotificationRouting()
        actions.dismissOverlaysForDeepLink()
        activeComposer.receiveShare(consumed.text, consumed.uris)
        conversations.open(ComposerTarget().key)
        navigation = navigation.copy(target = WorkspaceTarget.NewChat(null))
    }
    fun currentNotificationRouteOrigin() =
        NotificationRouteOrigin(
            navigation = actionContext.navigationState.value,
            workflowMode = actionContext.workflowRouteState.value.mode,
            chatConnectorVisit = actionContext.chatConnectorVisitState.value,
            workflowConnectorVisit = actionContext.workflowConnectorVisitState.value,
            findVisit = findHost.visit,
            codeVisit = codeReading.visit,
            draftPreviewVisit = composer?.draftPreviewVisit,
        )
    LaunchedEffect(pendingNotification?.destination?.id, chats) {
        val tap = pendingNotification ?: return@LaunchedEffect
        val activeChats = chats ?: return@LaunchedEffect
        actions.dismissOverlaysForDeepLink()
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
        actionContext.deepLinkEpochState.intValue++
        actionContext.dismissHostOverlays()
        when (resolved) {
            is ThreadResolution.Found -> {
                actions.openChat(resolved.chat, refreshIfSame = true)
                actionContext.linkPositionState.value =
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
    LaunchedEffect(
        workflows,
        actionContext.workspaceReady,
        draftHandoff?.requestId,
        draftHandoff?.outcome,
    ) {
        if (!actionContext.workspaceReady || draftHandoff == null) return@LaunchedEffect
        val result = workflows?.consumeDraftHandoff(draftHandoff.requestId) ?: return@LaunchedEffect
        if (result.outcome == WorkflowDraftOutcome.Failed) {
            actionContext.workflowDraftErrorState.value =
                WorkflowDraftError(result.workflowId, R.string.workflow_draft_unavailable)
            actions.clearWorkflowDraftReturn(result.draftReturn)
            return@LaunchedEffect
        }
        if (result.promoteManageConnectors) actions.promoteManageConnectorsToOpenSearch()
        if (chatFromWorkflows) {
            actions.finishWorkflowArtifactSource(restore = false)
            actions.replaceWorkflowReturns(emptyList())
        }
        result.originNavigation.artifacts
            ?.takeIf { it.sourceId != null }
            ?.let { source ->
                (source.searchResultId ?: artifactPage.selectedId)?.let { id ->
                    artifacts?.previewStore?.retainSourcePreview()
                    actionContext.hubArtifacts.suspendForWorkflowDraft(id)
                    artifacts?.showArtifactVisit(null)
                }
            }
        actions.clearConversationLinks()
        composer?.closeDraftPreview(restoreFocus = false)
        focus.clearFocus()
        keyboard?.hide()
        conversations.open(ComposerTarget().key)
        actionContext.workflowOriginState.value = result.originNavigation
        actionContext.restoreModelAccountsFailureIdState.value = null
        navigation =
            navigation.copy(
                target = WorkspaceTarget.NewChat(null),
                settings = null,
                settingsReturnDirectly = false,
                search = SearchRoute.Closed,
                artifacts = null,
                searchMessageAnchor = null,
            )
        actions.changeWorkflowRoute(
            actionContext.workflowRouteState.value.copy(
                mode = WorkflowsMode.Chat,
                tab = result.useOriginTab ?: actionContext.workflowRouteState.value.tab,
                draftReturn = result.draftReturn,
            ),
        )
    }
    LaunchedEffect(
        target,
        selection,
        actionContext.listWidth,
        session.pendingNewChat,
        hub.showingDirectWorkflow,
        hub.hubShowingDirectoryDetail,
        linkedFrom,
        hasPendingNotification,
    ) {
        if (hasPendingNotification) return@LaunchedEffect
        if (
            target is WorkspaceTarget.Chat &&
                !hub.showingDirectWorkflow &&
                !hub.hubShowingDirectoryDetail
        ) {
            val pending = session.pendingNewChat
            if (hub.artifactSource != null) {
                if (thread != null) listOwner?.history?.open(thread)
                else if (selection.missingFromReadyList) {
                    actions.returnFromArtifactSource(chatUnavailable = true)
                }
            } else if (pending != null && navigation.target == target) {
                conversations.open(pending.key)
                navigation = navigation.copy(target = WorkspaceTarget.NewChat(pending.projectId))
            } else if (thread != null) {
                listOwner?.history?.open(thread)
            } else if (
                !session.awaitingCreatedChat &&
                    selection.missingFromReadyList &&
                    navigation.target == target
            ) {
                when (
                    resolveMissingChatFallback(
                        targetId = target.id,
                        artifactSource = hub.artifactSource,
                        hasLinkedFrom = linkedFrom != null,
                        chatFromWorkflows = chatFromWorkflows,
                        forYouReturnThread = navigation.forYouReturnThread,
                    )
                ) {
                    MissingChatFallback.ReturnFromArtifactSource ->
                        actions.returnFromArtifactSource(chatUnavailable = true)
                    MissingChatFallback.ReturnFromUnavailableLink ->
                        actions.returnFromUnavailableLink(checkNotNull(linkedFrom))
                    MissingChatFallback.ReturnToWorkflows -> actions.returnToWorkflows()
                    MissingChatFallback.ReturnToForYou ->
                        navigation =
                            navigation.copy(
                                target = WorkspaceTarget.ForYou,
                                forYouReturnThread = null,
                            )
                    MissingChatFallback.ReturnToListWithError -> {
                        actions.returnToList()
                        listNavigationErrors.add(
                            ListNavigationError(
                                navigation.search.isOpen,
                                FeedbackReceipt(missingChat),
                            ),
                        )
                    }
                }
            }
        }
    }
    LaunchedEffect(session.activeComposerKey) {
        if (connectorPermissionsReturnKey != session.activeComposerKey) {
            connectorPermissionsReturnKey = null
        }
    }
    LaunchedEffect(chatConnectorVisit, session.activeComposerKey, actionContext.workspaceReady) {
        val visit = chatConnectorVisit
        if (
            actionContext.workspaceReady &&
                visit != null &&
                visit.composerKey != session.activeComposerKey
        ) {
            if (!hub.connectorsHubOpen && actionContext.workflowConnectorVisitState.value == null) {
                connectors?.select(null)
            }
            actions.dismissComposerOptionsFor(visit.composerKey)
            actions.leaveConnectorHubSource()
            chatConnectorVisit = null
            if (visit.slug == null) {
                actionContext.manageConnectorsSearch.reset()
            }
        }
    }
    LaunchedEffect(
        session.newChat,
        session.provisionalId,
        session.provisionalChat,
        session.createdId,
        composerConnectorOptions,
        hasPendingNotification,
    ) {
        val newChat = session.newChat
        val provisionalId = session.provisionalId
        if (newChat != null && navigation.target == newChat && provisionalId != null) {
            if (incomingShare != null && composer?.uiState?.value?.canReceiveShare == true) {
                return@LaunchedEffect
            }
            if (hasPendingNotification) return@LaunchedEffect
            val draftTarget = ComposerTarget(projectId = newChat.projectId)
            val live = composer?.uiState?.value?.entry(draftTarget) ?: return@LaunchedEffect
            if ((live.pending?.threadId ?: live.createdThreadId) != provisionalId) {
                return@LaunchedEffect
            }
            conversations.open(provisionalId)
            val draftKey = draftTarget.key
            if (session.createdId != null && live.createdThreadId == session.createdId) {
                composerConnectorOptions?.handOffPolicyOrigin(
                    draftKey,
                    ComposerTarget(threadId = session.createdId).key,
                )
            }
            val provisionalChat = session.provisionalChat
            if (provisionalChat != null) {
                if (session.createdId != null && live.createdThreadId == session.createdId) {
                    conversations.handOffComposer(draftKey, session.createdId)
                    actions.openChat(
                        provisionalChat,
                        keepAttachmentVisit =
                            chatArtifacts?.previewVisit?.threadId == provisionalId ||
                                (navigation.chatArtifactLink == null &&
                                    attachmentFocusMessage(navigation.chatArtifactFocusKey) !=
                                        null),
                    )
                } else {
                    chats?.history?.open(provisionalChat)
                }
            }
        }
    }
    LaunchedEffect(
        inlineArtifactLink,
        draftPreviewVisit,
        session.conversationMissing,
        hub.workspaceActive,
    ) {
        if (hub.workspaceActive && session.conversationMissing) {
            if (inlineArtifactLink != null) actions.closeResources()
            else if (draftPreviewVisit != null) composer?.closeDraftPreview(restoreFocus = false)
        }
    }
    LaunchedEffect(session.openedShare, session.activeShare) {
        if (chats != null && session.openedShare != null && session.activeShare == null) {
            actionContext.restoreShareFocusState.value = false
            chats.closeConversationShare(session.openedShare)
        }
    }
    DisposableEffect(defaultModel, session.modelVisible) {
        defaultModel?.showConversation(session.modelVisible)
        onDispose { defaultModel?.showConversation(false) }
    }
    DisposableEffect(recovery, session.visibleConversationId != null) {
        recovery?.showConversation(session.visibleConversationId != null)
        onDispose { recovery?.showConversation(false) }
    }
    DisposableEffect(composer, session.firstSendFeedbackTarget) {
        composer?.showFirstSendFeedbackFor(session.firstSendFeedbackTarget)
        onDispose { composer?.showFirstSendFeedbackFor(null) }
    }
    val visibleConversationId = session.visibleConversationId
    if (visibleConversationId != null) {
        DisposableEffect(visibleConversationId) {
            onDispose {
                // The destination can already have its own navigation error.
                actionContext.conversationNavigationErrors.removeAll {
                    it.threadId == visibleConversationId
                }
            }
        }
    }
    DisposableEffect(copyFeedback, session.copyFeedbackThreadId) {
        copyFeedback.showFor(session.copyFeedbackThreadId)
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
                    else actionContext.showChatList
                is WorkspaceRenameTarget.Project -> actionContext.showChatList
            }
        if (!originVisible) {
            LaunchedEffect(renameFocus) { actions.finishRenameFocus(renameFocus) }
        }
    }
}

internal data class WorkspaceBackNavigation(
    val screen: WorkspaceScreen,
    val detailRoute: WorkspaceDetailRoute,
    val detailBackStack: List<WorkspaceDetailRoute>,
    val detailBackAction: (() -> Unit)?,
    val panePredictiveBack: WorkspacePaneBack?,
    val outerBackStack: List<WorkspaceScreen>,
    val outerBackAction: (() -> Unit)?,
    val fallbackBackEnabled: Boolean,
    val workflowGuards: WorkspaceWorkflowGuards?,
    val searchOwnsFallbackBack: Boolean,
    val searchPredictiveBackEnabled: Boolean,
    val hubWorkflowHandlesBack: Boolean,
)

@Composable
internal fun rememberWorkspaceBackNavigation(
    actionContext: WorkspaceActionContext,
    hub: WorkspaceHubVisibility,
    session: WorkspaceConversationSession,
    chatFromWorkflows: Boolean,
    directConnectorSlug: String?,
    showingDirectConnector: Boolean,
    initialConnectorPermissions: Boolean,
    managingChatConnectors: Boolean,
    codeVisit: ConversationCodeVisit?,
    paneCodeVisit: ConversationCodeVisit?,
    codeVisible: Boolean,
    expandedCode: Boolean,
    inlineArtifactLink: String?,
    thread: ConfirmedChat?,
    draftPreviewVisit: ChatDraftPreviewVisit?,
    resourcesId: String?,
    findVisit: ConversationFindVisit?,
    showingFind: Boolean,
    target: WorkspaceTarget,
    activeChatId: String?,
    threadsState: State<List<ConfirmedChat>>,
    linkedFrom: ConversationLinkReturn?,
    showList: Boolean,
    showWorkspaceBack: Boolean,
    connectorPermissionsOpen: Boolean,
    connectorNavigation: State<ConnectorUiState>?,
    directPermissionTime: Instant?,
    actions: WorkspaceNavigationActions,
): WorkspaceBackNavigation {
    val navigation = actionContext.navigationState.value
    val settings = navigation.settings
    val workflowRoute = actionContext.workflowRouteState.value
    val workflowOrigin = actionContext.workflowOriginState.value
    val workflowConnectorVisit = actionContext.workflowConnectorVisitState.value
    val chatConnectorVisit = actionContext.chatConnectorVisitState.value
    val linkReturns = actionContext.linkReturnsState.value
    val linkDepth = actionContext.linkDepthState.intValue
    val linkGeneration = actionContext.linkGenerationState.intValue
    val workflowReturnDepth = actionContext.workflowReturnDepthState.intValue
    val recoveryNewChatOrigin = actionContext.recoveryNewChatOriginState.value
    val listWidth = actionContext.listWidth
    val composer = actionContext.composer
    val conversations = actionContext.conversations
    val listOwner = actionContext.listOwner
    val chats = actionContext.chats
    val chatArtifacts = actionContext.chatArtifacts
    val connectors = actionContext.connectors
    val workflows = actionContext.workflows
    val focus = actionContext.focus
    val keyboard = actionContext.keyboard
    val activeShare = session.activeShare

    val directTool = hub.showingDirectWorkflow || showingDirectConnector
    val phonePage = settings == null && !directTool && listWidth == null
    val phoneDetailReturnsToStart =
        isPhoneDetailReturnsToStart(
            phonePage = phonePage,
            target = target,
            searchActive = hub.searchActive,
            hasActiveShare = activeShare != null,
            hasCodeVisit = codeVisit != null,
            hasFindVisit = findVisit != null,
            hasResources = resourcesId != null,
            hasInlineArtifact = inlineArtifactLink != null,
            hasDraftPreview = draftPreviewVisit != null,
            hasLinkReturns = linkReturns.isNotEmpty(),
            hasArtifactSource = hub.artifactSource != null,
            returnsToForYou = session.returnsToForYou,
            hasRecoveryNewChatOrigin = recoveryNewChatOrigin != null,
            chatFromWorkflows = chatFromWorkflows,
        )
    val phoneHubBack = if (phonePage) hub.selectedHubDetail else null
    val hubWorkflowHandlesBack = hub.searchActive && hub.selectedHubDetail == HubDetailKind.Workflow
    val workflowGuards =
        if (hub.searchActive || hub.showingDirectWorkflow) {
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
        } else null
    val workflowGuardActive =
        actionContext.handoffPending || workflowGuards?.let { it.editing || it.writing } == true
    val settingsPredictiveBackEnabled =
        !directTool && settings != null && settings != SettingsDestination.Instructions
    val searchOwnsFallbackBack =
        hub.searchActive &&
            (listWidth == null || navigation.search == SearchRoute.Open || managingChatConnectors)
    val searchPredictiveBackEnabled =
        isSearchPredictiveBackEnabled(
            searchOwnsFallbackBack = searchOwnsFallbackBack,
            selectedHubDetail = hub.selectedHubDetail,
            managingChatConnectors = managingChatConnectors,
            showList = showList,
            hasActiveShare = activeShare != null,
            hasCodeVisit = codeVisit != null,
            wide = listWidth != null,
            hasFindVisit = findVisit != null,
            hasResources = resourcesId != null,
            hasInlineArtifact = inlineArtifactLink != null,
            hasDraftPreview = draftPreviewVisit != null,
            workflowGuards = workflowGuards,
        )

    val workflowDepth = workflowReturnDepth * 2 + 1
    val workspaceDepth = if (chatFromWorkflows) workflowDepth + 1 else 0
    val screen =
        resolveOuterScreen(
            directConnectorSlug = directConnectorSlug,
            workflowConnectorVisit = workflowConnectorVisit,
            chatConnectorVisit = chatConnectorVisit,
            initialConnectorPermissions = initialConnectorPermissions,
            showingDirectWorkflow = hub.showingDirectWorkflow,
            workflowRoute = workflowRoute,
            settings = settings,
            workflowDepth = workflowDepth,
            workspaceDepth = workspaceDepth,
            searchOpen = navigation.search.isOpen,
            managingChatConnectors = managingChatConnectors,
        )
    val inlineArtifactThreadId = thread?.id ?: session.provisionalId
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
    fun mainPage(
        destination: WorkspaceTarget,
        draft: ComposerTarget? =
            resolveDraftTarget(destination, listWidth != null, composer != null),
    ) =
        WorkspaceDetailPage.Main(
            destination,
            ((destination as? WorkspaceTarget.Chat)?.id ?: draft?.key)?.let(
                conversations::composerKey,
            ),
        )
    val mainDetailPage = mainPage(target, session.newTarget)
    val detailPage =
        resolveWorkspaceDetailPage(
            activeHubDetailKind = hub.activeHubDetailKind,
            paneCodeVisit = paneCodeVisit,
            inlineArtifactStateKey = inlineArtifactStateKey,
            inlineArtifactLink = inlineArtifactLink,
            inlineArtifactThreadId = inlineArtifactThreadId,
            inlineArtifactVisit = inlineArtifactVisit,
            openingInlineImage = openingInlineImage,
            draftPreviewVisit = draftPreviewVisit,
            conversationMissing = session.conversationMissing,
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
                    hub.artifactSource != null -> WorkspaceDetailOrigin.HubArtifact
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
    val mainRoute = detailRoute.copy(page = mainDetailPage)
    val linkAncestorRoutes =
        buildLinkAncestorRoutes(
            linkReturns = linkReturns,
            linkDepth = linkDepth,
            linkGeneration = linkGeneration,
            currentMainKey = mainRoute.key,
            resolvePage = { entry ->
                resolveLinkReturnPage(
                    entry = entry,
                    hasVisibleChat = { threadsState.value.visibleChat(it) != null },
                    unavailableHistoryThreads = unavailableHistoryThreads,
                    hasChatArtifacts = chatArtifacts != null,
                    hasChats = chats != null,
                    retainedExternalImageId = {
                        chatArtifacts?.previewStore?.retainedExternalImageId()
                    },
                    activePreviewInitialLink = { chatArtifacts?.previewVisit?.initialLink },
                    knownArtifactKind = { link, threadId ->
                        chatArtifacts?.knownArtifactKind(link, threadId)
                    },
                    mainPage = { mainPage(it) },
                )
            },
            mainPage = { mainPage(it) },
        )
    val baseDetailAncestors =
        if (linkReturns.isNotEmpty()) {
            linkAncestorRoutes
        } else {
            listOfNotNull(
                resolveContextualBackPage(
                        hasLinkedFrom = linkedFrom != null,
                        recoveryNewChatOrigin = recoveryNewChatOrigin,
                        target = target,
                        returnsToForYou = session.returnsToForYou,
                        artifactSource = hub.artifactSource,
                        mainPage = { mainPage(it) },
                    )
                    ?.takeUnless { it.key == mainRoute.key }
                    ?.let { WorkspaceDetailRoute(it, linkDepth, linkGeneration) },
            )
        }
    val detailBackStack =
        buildDetailBackStack(
            detailPage = detailPage,
            detailRoute = detailRoute,
            mainRoute = mainRoute,
            baseDetailAncestors = baseDetailAncestors,
        )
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
                is WorkspaceDetailPage.FullCode -> actions::closeCodeReader
                is WorkspaceDetailPage.InlineArtifact -> ({
                        actions.closeResources(returnToCard = true)
                    })
                is WorkspaceDetailPage.DraftPreview -> ({
                        composer?.closeDraftPreview(restoreFocus = true)
                    })
                is WorkspaceDetailPage.Resources -> ({
                        actions.closeResources(returnToActions = true)
                    })
                is WorkspaceDetailPage.Find -> if (!searchOwnsFallbackBack) actions::back else null
                is WorkspaceDetailPage.Main ->
                    // Pages above a Find match can still preview the conversation.
                    if (!searchOwnsFallbackBack && findVisit?.target == null) actions::back
                    else null
                is WorkspaceDetailPage.Hub -> null
            }
        }
    val panePredictiveBack =
        when {
            !hub.workspaceActive -> null
            expandedCode -> WorkspacePaneBack(WorkspacePane.Start, actions::closeCodeReader)
            phoneHubBack == HubDetailKind.Artifact ->
                WorkspacePaneBack(WorkspacePane.Start, actions::closeHubArtifactDetail)
            phoneHubBack == HubDetailKind.Connector && !connectorPermissionsOpen ->
                WorkspacePaneBack(
                    if (managingChatConnectors) WorkspacePane.ContextualHub
                    else WorkspacePane.Start,
                    actions::closeHubConnectorDetail,
                )
            phoneHubBack == HubDetailKind.Workflow &&
                !managingChatConnectors &&
                !workflowGuardActive ->
                WorkspacePaneBack(WorkspacePane.Start, actions::closeHubWorkflowDetail)
            phonePage &&
                hub.searchActive &&
                managingChatConnectors &&
                hub.selectedHubDetail == null &&
                !workflowGuardActive ->
                WorkspacePaneBack(WorkspacePane.Detail, actions::closeSearch)
            phoneDetailReturnsToStart -> WorkspacePaneBack(WorkspacePane.Start, actions::back)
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
    val outerBackStack =
        buildOuterBackStack(
            screen = screen,
            workflowConnectorVisit = workflowConnectorVisit,
            workflowRoute = workflowRoute,
            workflowOriginSearchOpen = workflowOrigin.search.isOpen,
            searchOpen = navigation.search.isOpen,
            managingChatConnectors = managingChatConnectors,
            workflowDepth = workflowDepth,
            workspaceDepth = workspaceDepth,
            settingsReturnDirectly = navigation.settingsReturnDirectly,
            chatFromWorkflows = chatFromWorkflows,
            wide = listWidth != null,
        )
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
                            actions.leaveDirectConnector()
                        }
                    }
                is WorkspaceScreen.DirectWorkflow ->
                    if (!workflowGuardActive) ({ actions.closeWorkflows() }) else null
                is WorkspaceScreen.Settings ->
                    if (settingsPredictiveBackEnabled) actions::back else null
                is WorkspaceScreen.Workspace ->
                    if (
                        !hub.searchActive &&
                            activeShare == null &&
                            findVisit == null &&
                            detailPage == mainDetailPage &&
                            linkedFrom == null &&
                            recoveryNewChatOrigin == null &&
                            !session.returnsToForYou &&
                            hub.artifactSource == null
                    ) {
                        actions::back
                    } else {
                        null
                    }
            }
        }
    val fallbackBackEnabled =
        isFallbackBackEnabled(
            directTool = directTool,
            hasActiveShare = activeShare != null,
            hasOuterBackAction = outerBackAction != null,
            hasPanePredictiveBack = panePredictiveBack != null,
            hasDetailBackAction = detailBackAction != null,
            searchPredictiveBackEnabled = searchPredictiveBackEnabled,
            connectorPermissionsOpen = connectorPermissionsOpen,
            hubWorkflowHandlesBack = hubWorkflowHandlesBack,
            codeVisible = codeVisible,
            hasSettings = settings != null,
            showWorkspaceBack = showWorkspaceBack,
            searchActive = hub.searchActive,
            hasFindVisit = findVisit != null,
        )
    return WorkspaceBackNavigation(
        screen = screen,
        detailRoute = detailRoute,
        detailBackStack = detailBackStack,
        detailBackAction = detailBackAction,
        panePredictiveBack = panePredictiveBack,
        outerBackStack = outerBackStack,
        outerBackAction = outerBackAction,
        fallbackBackEnabled = fallbackBackEnabled,
        workflowGuards = workflowGuards,
        searchOwnsFallbackBack = searchOwnsFallbackBack,
        searchPredictiveBackEnabled = searchPredictiveBackEnabled,
        hubWorkflowHandlesBack = hubWorkflowHandlesBack,
    )
}

@Composable
internal fun WorkspaceBackHandlers(
    backNavigation: WorkspaceBackNavigation,
    codeVisible: Boolean,
    searchActive: Boolean,
    selectedHubDetail: HubDetailKind?,
    shareVisitActive: Boolean,
    actions: WorkspaceNavigationActions,
) {
    // A same-chat jump changes the return stack even when both routes use ordinary Back.
    key(backNavigation.screen, backNavigation.detailRoute) {
        LiveDestinationBackHandler(backNavigation.fallbackBackEnabled) {
            when (
                resolveFallbackBackStep(
                    codeVisible = codeVisible,
                    searchActive = searchActive,
                    selectedHubDetail = selectedHubDetail,
                    searchOwnsFallbackBack = backNavigation.searchOwnsFallbackBack,
                )
            ) {
                WorkspaceFallbackBackStep.CloseCodeReader -> actions.closeCodeReader()
                WorkspaceFallbackBackStep.CloseHubArtifactDetail -> actions.closeHubArtifactDetail()
                WorkspaceFallbackBackStep.CloseHubConnectorDetail ->
                    actions.closeHubConnectorDetail()
                WorkspaceFallbackBackStep.CloseSearch -> actions.closeSearch()
                WorkspaceFallbackBackStep.Back -> actions.back()
            }
        }
    }
    LiveDestinationBackHandler(enabled = shareVisitActive, onBack = actions::finishShare)
}
