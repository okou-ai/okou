package ai.okou.android

import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactVisibilityLifecycle
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLocalMessage
import ai.okou.android.chat.ConversationReadSession
import ai.okou.android.chat.ConversationRunControlVerification
import ai.okou.android.chat.ConversationRunControls
import ai.okou.android.chat.ConversationShareVisit
import ai.okou.android.chat.ConversationUiState as HistoryConversationUiState
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.ForYouRowKey
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.NewProjectChild
import ai.okou.android.chat.PendingComposerEntry
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.ThreadResolution
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.attachmentFocusMessage
import ai.okou.android.chat.conversationRunControls
import ai.okou.android.chat.rememberConversationReadVisit
import ai.okou.android.connectors.ConnectorVisibilityLifecycle
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.WorkspaceAppEntry
import ai.okou.android.entry.toComposerEntryKind
import ai.okou.android.push.WorkspaceNotificationTap
import ai.okou.android.remotedevices.ComputersVisibilityLifecycle
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.ComputersDirectoryState
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey
import ai.okou.android.workflows.WorkflowDraftOutcome
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    val forkReady: Boolean,
    val firstSendFailure: FeedbackReceipt<Int>?,
    val findHistory: State<HistoryConversationUiState>?,
    val conversationReadVisit: State<ConversationReadSession?>?,
    val copyFeedbackThreadId: String?,
    val selectedDestination: DraftSendDestination?,
    val awaitingProjectChildrenState: State<Map<String, NewProjectChild>>,
)

@Composable
internal fun rememberConversationPreviews(
    input: State<ComposerState>?,
    threadId: String,
): List<ConversationLocalMessage> {
    val previews by
        remember(input, threadId) {
            derivedStateOf(structuralEqualityPolicy()) {
                input?.value?.messagesFor(threadId).orEmpty().map {
                    it.toConversationLocalMessage()
                }
            }
        }
    return previews
}

@Composable
internal fun WorkspaceConversationSession.runPresentation(
    input: State<ComposerState>?,
): ConversationRunControls? {
    if (runControlModel == null || runHistory == null || controlThreadId == null) return null
    val recoveryInProgress by
        remember(input, controlThreadId) {
            derivedStateOf(structuralEqualityPolicy()) {
                input?.value?.recovering?.keys?.any { it.threadId == controlThreadId } == true
            }
        }
    return conversationRunControls(
        runControlModel,
        runHistory,
        controlThreadId,
        rememberConversationPreviews(input, controlThreadId),
        recoveryInProgress,
    )
}

private val WorkspaceState.detailPaneVisible: Boolean
    get() =
        navigation.settings == null &&
            !hub.showingDirectWorkflow &&
            !hub.showingDirectConnector &&
            !hub.hubShowingDirectoryDetail &&
            resourcesId == null &&
            inlineArtifactLink == null &&
            draftPreviewVisit == null &&
            codeVisit == null &&
            !showingFind &&
            (listWidth != null || !hub.searchActive)

// Routes and workspace panels can change before the next frame is composed.
internal fun WorkspaceState.isInputVisible(
    page: WorkspaceTarget,
    fork: ComposerTarget? = null,
): Boolean {
    val composer = models.composer
    if (target != page || composer?.replyFork != fork || composer?.draftPreviewVisit != null)
        return false
    if (attachmentPicker?.active == true) return false
    val names = models.namePresentation
    if (
        names?.editor != null ||
            names?.projectCreation != null ||
            chrome.confirmingProjectDelete != null
    )
        return false
    return if (page == WorkspaceTarget.ForYou) forYouVisible
    else detailPaneVisible && models.sharing?.visit?.value == null
}

@Composable
internal fun rememberWorkspaceConversationSession(
    state: WorkspaceState,
): WorkspaceConversationSession {
    val inputs = state.inputs
    val models = inputs.models
    val chats = models.chats
    val history = models.history
    val threadsState = inputs.threadsState
    val composer = models.composer
    val composerInput = inputs.composerInput
    val controls = models.controls
    val chatArtifacts = models.chatArtifacts
    val navigation = state.navigation
    val target = state.target
    val activeChatId = state.activeChatId
    val selection = state.selection
    val hub = state.hub
    val listWidth = state.listWidth
    val codeVisible = state.codeVisible
    val findVisit = state.findVisit
    val findVisible = state.findVisible
    val showList = state.showList
    val workspaceReady = state.workspaceReady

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
        if (hub.showingDirectWorkflow || showingDirectConnector || hub.hubShowingDirectoryDetail) {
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
    val runHistory = models.authorizedHistory.takeIf { runControlModel != null }
    if (runControlModel != null && runHistory != null && controlThreadId != null) {
        ConversationRunControlVerification(runControlModel, runHistory, controlThreadId)
    }
    val navigationHistoryOwner = history.takeIf { target is WorkspaceTarget.Chat } ?: runHistory
    val navigationHistory = navigationHistoryOwner?.let { owner ->
        key(owner) { owner.uiState.collectAsStateWithLifecycle() }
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
    val detailPaneVisible = state.detailPaneVisible
    val visibleConversationId =
        (actionableThread?.id
                ?: provisionalId?.takeIf { it == controlThreadId && !conversationMissing })
            ?.takeIf { detailPaneVisible }
    val openedShare = models.sharing?.visit?.collectAsStateWithLifecycle()?.value
    val activeShare = openedShare?.takeIf { workspaceReady && visibleConversationId == it.threadId }
    val shareVisit = activeShare?.takeIf { it.replyId == null }
    val replyShare = activeShare?.takeIf { it.replyId != null }
    val shareChromeConversation = visibleConversationId?.takeIf {
        workspaceReady && actionableThread?.id == it
    }
    val modelVisible = visibleConversationId != null || (detailPaneVisible && newTarget != null)
    // The original draft owns feedback even while its provisional transcript is displayed.
    val firstSendFeedbackTarget = newTarget?.key?.takeIf { detailPaneVisible && createdId == null }
    // The workspace outlives the startup chat and composer models that authorization replaces.
    val conversationSnackbar =
        remember(inputs.snackbar, firstSendFeedbackTarget) { SnackbarHostState() }
    val draftsLoaded by
        remember(composerInput) {
            derivedStateOf(structuralEqualityPolicy()) { composerInput?.value?.journal != null }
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
        if (pendingFind != null && history != null && target is WorkspaceTarget.Chat) {
            val read = history.uiState.collectAsStateWithLifecycle()
            FindSnapshotHydrator(
                pendingFind,
                history,
                read,
                chatArtifacts,
                inputs.actionOrgId,
                inputs.actionUserId,
            )
            read
        } else null
    val conversationReadVisit =
        if (
            history != null &&
                activeChatId != null &&
                !awaitingCreatedChat &&
                (visibleConversationId != null || codeVisible || waitingForFindHistory)
        ) {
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
        forkReady = workspaceReady && draftsLoaded,
        firstSendFailure = firstSendFailure,
        findHistory = findHistory,
        conversationReadVisit = conversationReadVisit,
        copyFeedbackThreadId = copyFeedbackThreadId,
        selectedDestination = selectedDestination,
        awaitingProjectChildrenState = awaitingProjectChildrenState,
    )
}

@Composable
internal fun WorkspaceHubVisibilityEffects(state: WorkspaceState) {
    val models = state.models
    val chrome = state.chrome
    val hub = state.hub
    val activeHubSearch = state.activeHubSearch
    val artifactVisit = state.artifactVisit
    val workflows = models.workflows
    val workflowRoute = state.workflowRoute
    val artifacts = models.artifacts
    val connectors = models.connectors
    val computers = models.computers
    val connectorDirectory = state.connectorDirectory
    val artifactPage = artifactVisit.page
    val artifactPosition = artifactVisit.position
    val artifactReturnFocus = artifactVisit.returnFocus

    LaunchedEffect(
        workflows,
        workflowRoute.mode,
        workflowRoute.id,
        workflowRoute.tab,
        hub.workflowsFullVisible,
    ) {
        state.actions.syncWorkflowDestination(workflowRoute, hub.workflowsFullVisible)
    }
    if (workflows != null) {
        val automationChat =
            state.resourcesId.takeIf {
                state.navigation.chatAutomations && hub.workspaceActive && !hub.workflowsFullVisible
            }
        DisposableEffect(workflows, automationChat) {
            workflows.showChatAutomations(automationChat)
            onDispose { workflows.showChatAutomations(null) }
        }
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
    ResetHubDirectoriesOnKeywordChange(
        keyword = activeHubSearch.keyword,
        workflowReturnFocus = chrome.workflowReturnFocus,
        clearWorkflowOpeningRow = { chrome.workflowOpeningRow = null },
        workflowPosition = chrome.workflowDirectoryPosition,
        connectorReturnFocus = chrome.connectorReturnFocus,
        clearConnectorOpeningRow = { chrome.connectorOpeningRow = null },
        connectorPosition = chrome.connectorPosition,
        computersReturnFocus = chrome.computersReturnFocus,
        clearComputersOpeningRow = { chrome.computersOpeningRow = null },
        computersPosition = chrome.computersPosition,
    )
    LaunchedEffect(
        artifactVisit,
        hub.artifactsCatalogOpen,
        hub.artifactsFromAllSearch,
        artifactVisibleQuery,
    ) {
        if (hub.artifactsCatalogOpen && !hub.artifactsFromAllSearch) {
            val changed = artifactVisibleQuery != chrome.previousArtifactQuery
            chrome.previousArtifactQuery = artifactVisibleQuery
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
    LaunchedEffect(
        connectors,
        hub.connectorsOpen,
        hub.connectorsCatalogOpen,
        hub.connectorsAllSearchOpen,
    ) {
        connectors?.setOpen(
            hub.connectorsOpen,
            loadBrowse = hub.connectorsCatalogOpen,
            loadCustom = hub.connectorsCatalogOpen || hub.connectorsAllSearchOpen,
        )
    }
    if (hub.connectorsOpen) {
        DisposableEffect(connectors) { onDispose { connectors?.setOpen(false) } }
    }
    LaunchedEffect(connectors, hub.connectorsOpen, hub.selectedConnector) {
        if (hub.connectorsOpen) connectors?.select(hub.selectedConnector)
    }
    val pendingCreatedCustom = state.connectorNavigation?.value?.createdCustomConnector
    LaunchedEffect(connectors, pendingCreatedCustom?.id) {
        if (connectors != null && pendingCreatedCustom != null) {
            connectors.consumeCreatedCustomConnector(pendingCreatedCustom.id)
            state.hubActions.selectCreatedCustomConnector(pendingCreatedCustom)
        }
    }
    val activeConnectorFilter = hub.connectorBrowseFilter.takeIf { hub.searchActive }
    LaunchedEffect(connectors, hub.connectorsOpen, activeConnectorFilter) {
        if (hub.connectorsOpen) connectors?.setFilter(activeConnectorFilter)
    }
    LaunchedEffect(connectors, connectorDirectory.scope, hub.connectorDirectoryVisible) {
        if (!hub.connectorDirectoryVisible) {
            chrome.enteredConnectorDirectory = false
        } else if (
            !chrome.enteredConnectorDirectory ||
                chrome.enteredConnectorScope != connectorDirectory.scope
        ) {
            chrome.enteredConnectorDirectory = true
            chrome.enteredConnectorScope = connectorDirectory.scope
            connectors?.enterDirectoryTab(connectorDirectory.scope)
        }
    }
    WorkspaceComputersLifecycle(
        computers,
        hub.computersHubOpen,
        hub.computersDirectoryVisible,
        hub.computersCatalogOpen,
        state.computersDirectory,
        folderPicker = state.projectFolderPickerOpen,
    )
    WorkspaceSearchLifecycleEffect(
        models.workspaceSearch,
        hub.searchKeyword,
        activeHubSearch.type,
        hub.searchArtifactsAvailable,
        visible = hub.searchActive && !hub.phoneHubDetailVisible,
    )
}

@Composable
internal fun WorkspaceNavigationEffects(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
    incomingShare: IncomingShare?,
    consumeIncomingShare: (String) -> IncomingShare?,
    pendingNotification: WorkspaceNotificationTap?,
    pendingAppEntry: WorkspaceAppEntry? = null,
) {
    val inputs = state.inputs
    val models = inputs.models
    val chrome = state.chrome
    val platform = state.platform
    val actions = state.actions
    val conversationActions = state.conversationActions
    val hub = state.hub
    val chats = models.chats
    val listOwner = models.listOwner
    val composer = models.composer
    val connectors = models.connectors
    val workflows = models.workflows
    val artifacts = models.artifacts
    val chatArtifacts = models.chatArtifacts
    val forYou = models.forYou
    val target = state.target
    val activeChatId = state.activeChatId
    val selection = state.selection
    val thread = selection.thread
    val findHost = state.findHost
    val findVisit = state.findVisit
    val findVisible = state.findVisible
    val linkedFrom = state.linkedFrom
    val chatFromWorkflows = state.chatFromWorkflows
    val draftHandoff = state.draftHandoff
    val inlineArtifactLink = state.inlineArtifactLink
    val resourcesId = state.resourcesId
    val draftPreviewVisit = state.draftPreviewVisit
    val forYouVisible = state.forYouVisible
    val searchPaneVisible = state.searchPaneVisible
    val visibleThread = state.visibleThread
    val settings = state.navigation.settings
    val selectedForYouCard by
        remember(inputs.forYouState) { derivedStateOf { inputs.forYouState?.value?.selectedId } }
    val forYouChat by
        remember(inputs.forYouState) { derivedStateOf { inputs.forYouState?.value?.openChat } }

    if (
        settings == SettingsDestination.OpenSourceLicenseDetail &&
            state.licensesVisit?.catalog != null &&
            state.licensesVisit?.detail == null
    ) {
        LaunchedEffect(Unit) {
            state.navigation =
                state.navigation.copy(settings = SettingsDestination.OpenSourceLicenses)
        }
    }
    LaunchedEffect(models.defaultModel, models.memberPreferences, settings) {
        models.defaultModel?.showSettings(settings)
        models.memberPreferences?.showSettings(settings != null)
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
    if (state.lostInMemoryArtifactPreview) {
        val savedFocus = state.navigation.chatArtifactFocusKey
        LaunchedEffect(state.navigation.chatArtifactLink, savedFocus) {
            val inlineFocus = savedFocus?.takeIf { it.startsWith("link/") }?.removePrefix("link/")
            if (inlineFocus != null) chrome.linkFocusKey = inlineFocus
            state.navigation =
                state.navigation.copy(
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
        if (listOwner != null) state.codeReading.retainChat(activeChatId)
    }
    DisposableEffect(forYou, forYouVisible) {
        forYou?.visible(forYouVisible, chrome.forYouPages.lastCardId)
        onDispose { if (forYouVisible) forYou?.visible(false) }
    }
    LaunchedEffect(selectedForYouCard) { selectedForYouCard?.let(chrome.forYouPages::open) }
    LaunchedEffect(state.showChatList, state.restoreForYouEntry) {
        if (state.showChatList && state.restoreForYouEntry) {
            chrome.listUndoFocus.returningFrom(ForYouRowKey)
            state.restoreForYouEntry = false
        }
    }
    LaunchedEffect(chats, state.showChatList, searchPaneVisible) {
        chrome.listNavigationErrors.removeAll {
            if (it.inSearch) !searchPaneVisible else !state.showChatList
        }
    }
    DisposableEffect(chats, searchPaneVisible) {
        onDispose { if (searchPaneVisible) chats?.retireSearchDeleteFeedback() }
    }
    LaunchedEffect(models.workspaceSearch, visibleThread?.id, visibleThread?.archived) {
        if (visibleThread != null) models.workspaceSearch?.opened(visibleThread)
    }
    LaunchedEffect(chrome.composerOverlayDismiss) {
        if (chrome.composerOverlayDismiss > 0) {
            withFrameNanos {}
            chrome.composerOverlayDismiss = 0
        }
    }
    DisposableEffect(chats, session.needsChatList) {
        chats?.listVisibilityChanged(session.needsChatList)
        onDispose { chats?.listVisibilityChanged(false) }
    }
    DisposableEffect(chats, state.showChatList) {
        chats?.listPaneVisibilityChanged(state.showChatList)
        onDispose { chats?.listPaneVisibilityChanged(false) }
    }
    LaunchedEffect(state.showChatList) {
        if (!state.showChatList) chrome.moveFocus = null
    }

    val authorizedHistory = models.authorizedHistory
    if (findVisit != null && authorizedHistory != null && target is WorkspaceTarget.Chat) {
        LaunchedEffect(authorizedHistory, target.id, findVisit, findVisible) {
            authorizedHistory.observe(target.id).first { history ->
                history.phase == HistoryPhase.Missing ||
                    (history.thread?.id == target.id &&
                        findVisit.hasLoadedMessages &&
                        history.transcript == null)
            }
            if (findHost.visit === findVisit) {
                if (findVisible) conversationActions.closeFind() else findHost.visit = null
            }
        }
    }
    LaunchedEffect(forYou, forYouChat, forYouVisible) {
        val requestedChat = forYouChat
        if (forYou != null && requestedChat != null && forYouVisible) {
            forYou.takeOpenChat(requestedChat)
            val destination = inputs.threadsState.value.visibleChat(requestedChat)
            if (destination != null) {
                conversationActions.openChat(destination)
                state.navigation = state.navigation.copy(forYouReturnThread = destination.id)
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
        platform.cancelNotificationRouting()
        actions.dismissOverlaysForDeepLink()
        activeComposer.receiveShare(consumed.text, consumed.uris)
        chrome.conversations.open(ComposerTarget().key)
        state.navigation = state.navigation.copy(target = WorkspaceTarget.NewChat(null))
    }
    val actionCards by rememberUpdatedState(LocalConversationActionCards.current)
    fun currentNotificationRouteOrigin() =
        NotificationRouteOrigin(
            navigation = state.navigation,
            workflowMode = state.workflowRoute.mode,
            workflowConnectorVisit = state.workflowConnectorVisit,
            findVisit = findHost.visit,
            codeVisit = state.codeReading.visit,
            draftPreviewVisit = composer?.draftPreviewVisit,
        )
    suspend fun <T> resolveAndOpenDeepLinkedChat(
        activeChats: ChatListModel,
        threadId: String,
        cancel: () -> Unit,
        consume: () -> T?,
        afterOpen: (T) -> Unit = {},
    ) {
        actions.dismissOverlaysForDeepLink()
        val origin = currentNotificationRouteOrigin()
        val resolved = coroutineScope {
            val watchNavigation = launch {
                snapshotFlow { currentNotificationRouteOrigin() }.first { it != origin }
                cancel()
            }
            try {
                activeChats.resolveThread(threadId)
            } finally {
                watchNavigation.cancel()
            }
        }
        // Keep the entry in the process inbox across recreation until its owner can finish routing.
        if (currentNotificationRouteOrigin() != origin) {
            cancel()
            return
        }
        val consumed = consume() ?: return
        actions.dismissOverlaysForDeepLink()
        when (resolved) {
            is ThreadResolution.Found -> {
                if (state.activeChatId == resolved.chat.id) {
                    actionCards?.onConversationReopened(resolved.chat.id)
                }
                conversationActions.openChat(resolved.chat, refreshIfSame = true)
                afterOpen(consumed)
            }
            ThreadResolution.Missing,
            ThreadResolution.ReadFailed -> {
                state.navigation = state.navigation.copy(target = WorkspaceTarget.List)
                val message =
                    if (resolved == ThreadResolution.Missing) platform.strings.missingChat
                    else platform.strings.historyFailed
                chrome.listNavigationErrors.add(
                    ListNavigationError(false, FeedbackReceipt(message)),
                )
            }
        }
    }
    LaunchedEffect(pendingNotification?.destination?.id, chats) {
        val tap = pendingNotification ?: return@LaunchedEffect
        val activeChats = chats ?: return@LaunchedEffect
        resolveAndOpenDeepLinkedChat(
            activeChats = activeChats,
            threadId = tap.destination.threadId,
            cancel = tap::cancel,
            consume = tap::consume,
            afterOpen = { consumed ->
                state.linkPosition =
                    ConversationLinkPosition(
                        destination = ConversationFindTarget(consumed.runId, null, isRun = true),
                    )
            },
        )
    }
    LaunchedEffect(
        target,
        settings,
        hub.searchActive,
        hub.showingDirectWorkflow,
        state.showingDirectConnector,
    ) {
        if (
            target !is WorkspaceTarget.NewChat ||
                settings != null ||
                hub.searchActive ||
                hub.showingDirectWorkflow ||
                state.showingDirectConnector
        ) {
            state.pendingComposerEntry = null
        }
    }
    val pendingOpenChat = pendingAppEntry?.takeIf { it.request.action is AppEntryAction.OpenChat }
    val pendingQuickEntry = pendingAppEntry?.takeIf {
        it.request.action !is AppEntryAction.OpenChat
    }
    val quickEntryReady =
        when (pendingQuickEntry?.request?.action) {
            AppEntryAction.Search -> chats != null
            AppEntryAction.NewChat -> chats != null && composer != null
            null -> false
            else -> state.workspaceReady && composer != null
        }
    LaunchedEffect(pendingOpenChat?.request?.id, chats) {
        val entry = pendingOpenChat ?: return@LaunchedEffect
        val action = entry.request.action as? AppEntryAction.OpenChat ?: return@LaunchedEffect
        val activeChats = chats ?: return@LaunchedEffect
        resolveAndOpenDeepLinkedChat(
            activeChats = activeChats,
            threadId = action.threadId,
            cancel = entry::cancel,
            consume = entry::consume,
        )
    }
    LaunchedEffect(pendingQuickEntry?.request?.id, quickEntryReady, composer, chats) {
        val entry = pendingQuickEntry ?: return@LaunchedEffect
        if (!quickEntryReady) return@LaunchedEffect
        when (entry.request.action) {
            AppEntryAction.Search -> {
                if (chats == null) return@LaunchedEffect
                if (entry.consume() == null) return@LaunchedEffect
                actions.dismissOverlaysForDeepLink()
                state.hubActions.openSearch()
            }
            AppEntryAction.NewChat,
            AppEntryAction.VoiceInput,
            AppEntryAction.TakePhoto,
            AppEntryAction.PickPhotos,
            AppEntryAction.PickFiles -> {
                val activeComposer = composer ?: return@LaunchedEffect
                activeComposer.uiState.first { it.journal != null }
                val consumed = entry.consume() ?: return@LaunchedEffect
                platform.cancelNotificationRouting()
                actions.dismissOverlaysForDeepLink()
                activeComposer.beginNew(null)
                chrome.conversations.open(ComposerTarget().key)
                state.navigation = state.navigation.copy(target = WorkspaceTarget.NewChat(null))
                state.pendingComposerEntry =
                    PendingComposerEntry(
                        id = consumed.id,
                        kind = checkNotNull(consumed.action.toComposerEntryKind()),
                    )
            }
            is AppEntryAction.OpenChat -> Unit
        }
    }
    LaunchedEffect(
        workflows,
        state.workspaceReady,
        draftHandoff?.requestId,
        draftHandoff?.outcome,
    ) {
        if (!state.workspaceReady || draftHandoff == null) return@LaunchedEffect
        val result = workflows?.consumeDraftHandoff(draftHandoff.requestId) ?: return@LaunchedEffect
        if (result.outcome == WorkflowDraftOutcome.Failed) {
            state.workflowDraftError =
                WorkflowDraftError(result.workflowId, R.string.workflow_draft_unavailable)
            actions.clearWorkflowDraftReturn(result.draftReturn)
            return@LaunchedEffect
        }
        if (chatFromWorkflows) {
            actions.finishWorkflowArtifactSource(restore = false)
            actions.replaceWorkflowReturns(emptyList())
        }
        val originNavigation = result.origin as WorkspaceNavigation
        originNavigation.artifacts
            ?.takeIf { it.sourceId != null }
            ?.let { source ->
                (source.searchResultId ?: state.artifactPage.selectedId)?.let { id ->
                    artifacts?.previewStore?.retainSourcePreview()
                    state.hubArtifacts.suspendForWorkflowDraft(id)
                    artifacts?.showArtifactVisit(null)
                }
            }
        conversationActions.clearConversationLinks()
        composer?.closeDraftPreview(restoreFocus = false)
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        chrome.conversations.open(ComposerTarget().key)
        state.workflowOrigin = originNavigation
        chrome.restoreModelAccountsFailureId = null
        chrome.restoreConversationActionsThreadId = null
        state.navigation =
            state.navigation.copy(
                target = WorkspaceTarget.NewChat(null),
                settings = null,
                settingsReturnDirectly = false,
                search = SearchRoute.Closed,
                artifacts = null,
                searchMessageAnchor = null,
            )
        actions.changeWorkflowRoute(
            state.workflowRoute.copy(
                mode = WorkflowsMode.Chat,
                tab = result.useOriginTab ?: state.workflowRoute.tab,
                draftReturn = result.draftReturn,
            ),
        )
    }
    LaunchedEffect(
        target,
        selection,
        state.listWidth,
        session.pendingNewChat,
        hub.showingDirectWorkflow,
        hub.hubShowingDirectoryDetail,
        linkedFrom,
        state.hasPendingNotification,
    ) {
        if (state.hasPendingNotification) return@LaunchedEffect
        if (
            target is WorkspaceTarget.Chat &&
                !hub.showingDirectWorkflow &&
                !hub.hubShowingDirectoryDetail
        ) {
            val pending = session.pendingNewChat
            if (hub.artifactSource != null) {
                if (thread != null) models.history?.open(thread)
                else if (selection.missingFromReadyList) {
                    conversationActions.returnFromArtifactSource(chatUnavailable = true)
                }
            } else if (pending != null && state.navigation.target == target) {
                chrome.conversations.open(pending.key)
                state.navigation =
                    state.navigation.copy(target = WorkspaceTarget.NewChat(pending.projectId))
            } else if (thread != null) {
                models.history?.open(thread)
            } else if (
                !session.awaitingCreatedChat &&
                    selection.missingFromReadyList &&
                    state.navigation.target == target
            ) {
                when (
                    resolveMissingChatFallback(
                        targetId = target.id,
                        artifactSource = hub.artifactSource,
                        hasLinkedFrom = linkedFrom != null,
                        chatFromWorkflows = chatFromWorkflows,
                        forYouReturnThread = state.navigation.forYouReturnThread,
                    )
                ) {
                    MissingChatFallback.ReturnFromArtifactSource ->
                        conversationActions.returnFromArtifactSource(chatUnavailable = true)
                    MissingChatFallback.ReturnFromUnavailableLink ->
                        conversationActions.returnFromUnavailableLink(checkNotNull(linkedFrom))
                    MissingChatFallback.ReturnToWorkflows -> actions.returnToWorkflows()
                    MissingChatFallback.ReturnToForYou ->
                        state.navigation =
                            state.navigation.copy(
                                target = WorkspaceTarget.ForYou,
                                forYouReturnThread = null,
                            )
                    MissingChatFallback.ReturnToListWithError -> {
                        conversationActions.returnToList()
                        chrome.listNavigationErrors.add(
                            ListNavigationError(
                                state.navigation.search.isOpen,
                                FeedbackReceipt(platform.strings.missingChat),
                            ),
                        )
                    }
                }
            }
        }
    }
    LaunchedEffect(
        session.newChat,
        session.provisionalId,
        session.provisionalChat,
        session.createdId,
        state.hasPendingNotification,
    ) {
        val newChat = session.newChat
        val provisionalId = session.provisionalId
        if (newChat != null && state.navigation.target == newChat && provisionalId != null) {
            if (incomingShare != null && composer?.uiState?.value?.canReceiveShare == true) {
                return@LaunchedEffect
            }
            if (state.hasPendingNotification) return@LaunchedEffect
            val draftTarget = ComposerTarget(projectId = newChat.projectId)
            val live = composer?.uiState?.value?.entry(draftTarget) ?: return@LaunchedEffect
            if ((live.pending?.threadId ?: live.createdThreadId) != provisionalId) {
                return@LaunchedEffect
            }
            chrome.conversations.open(provisionalId)
            val draftKey = draftTarget.key
            val provisionalChat = session.provisionalChat
            if (provisionalChat != null) {
                if (session.createdId != null && live.createdThreadId == session.createdId) {
                    chrome.conversations.handOffComposer(draftKey, session.createdId)
                    conversationActions.openChat(
                        provisionalChat,
                        keepAttachmentVisit =
                            chatArtifacts?.previewVisit?.threadId == provisionalId ||
                                (state.navigation.chatArtifactLink == null &&
                                    attachmentFocusMessage(state.navigation.chatArtifactFocusKey) !=
                                        null),
                    )
                } else {
                    authorizedHistory?.open(provisionalChat)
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
            if (state.navigation.chatAutomations) {
                state.navigation.chatResourcesId?.let { workflows?.forgetChatAutomations(it) }
                conversationActions.closeResources()
            } else if (inlineArtifactLink != null) conversationActions.closeResources()
            else if (draftPreviewVisit != null) composer?.closeDraftPreview(restoreFocus = false)
        }
    }
    LaunchedEffect(session.openedShare, session.activeShare) {
        if (session.openedShare != null && session.activeShare == null) {
            chrome.restoreShareFocus = false
            models.sharing?.close(session.openedShare)
        }
    }
    DisposableEffect(models.defaultModel, session.modelVisible) {
        models.defaultModel?.showConversation(session.modelVisible)
        onDispose { models.defaultModel?.showConversation(false) }
    }
    DisposableEffect(models.recovery, session.visibleConversationId != null) {
        models.recovery?.showConversation(session.visibleConversationId != null)
        onDispose { models.recovery?.showConversation(false) }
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
                chrome.conversationNavigationErrors.removeAll {
                    it.threadId == visibleConversationId
                }
            }
        }
    }
    DisposableEffect(chrome.copyFeedback, session.copyFeedbackThreadId) {
        chrome.copyFeedback.showFor(session.copyFeedbackThreadId)
        onDispose { chrome.copyFeedback.showFor(null) }
    }
    DisposableEffect(models.controls, visibleConversationId) {
        models.controls?.showActionFeedbackFor(visibleConversationId)
        onDispose { models.controls?.showActionFeedbackFor(null) }
    }
    val renameFocus = models.namePresentation?.focusReturn
    if (renameFocus != null) {
        val originVisible =
            when (renameFocus) {
                is WorkspaceRenameTarget.Chat ->
                    if (renameFocus.fromConversation) visibleConversationId == renameFocus.id
                    else state.showChatList
                is WorkspaceRenameTarget.Project -> state.showChatList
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
    val backStep: WorkspaceBackStep,
    val fallbackBackStep: WorkspaceFallbackBackStep,
    val workflowGuards: WorkspaceWorkflowGuards?,
    val searchPredictiveBackEnabled: Boolean,
    val hubWorkflowHandlesBack: Boolean,
)

@Composable
internal fun rememberWorkspaceBackNavigation(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
): WorkspaceBackNavigation {
    val inputs = state.inputs
    val models = inputs.models
    val chrome = state.chrome
    val platform = state.platform
    val actions = state.actions
    val conversationActions = state.conversationActions
    val hubActions = state.hubActions
    val hub = state.hub
    val navigation = state.navigation
    val settings = navigation.settings
    val workflowRoute = state.workflowRoute
    val workflowOrigin = state.workflowOrigin
    val workflowConnectorVisit = state.workflowConnectorVisit
    val linkReturns = state.linkReturns
    val linkDepth = state.linkDepth
    val linkGeneration = state.linkGeneration
    val workflowReturnDepth = state.workflowReturnDepth
    val recoveryNewChatOrigin = state.recoveryNewChatOrigin
    val listWidth = state.listWidth
    val composer = models.composer
    val conversations = chrome.conversations
    val history = models.history
    val chats = models.chats
    val chatArtifacts = models.chatArtifacts
    val connectors = models.connectors
    val workflows = models.workflows
    val activeShare = session.activeShare
    val chatFromWorkflows = state.chatFromWorkflows
    val showingDirectConnector = state.showingDirectConnector
    val codeVisit = state.codeVisit
    val paneCodeVisit = state.paneCodeVisit
    val expandedCode = state.expandedCode
    val inlineArtifactLink = state.inlineArtifactLink
    val thread = state.thread
    val draftPreviewVisit = state.draftPreviewVisit
    val resourcesId = state.resourcesId
    val findVisit = state.findVisit
    val target = state.target
    val linkedFrom = state.linkedFrom
    val connectorPermissionsOpen = state.connectorPermissionsOpen
    val connectorEditorOwnsBack = state.connectorEditorOwnsBack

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
        if (hub.showingDirectWorkflow || hubWorkflowHandlesBack) {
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
        state.handoffPending || workflowGuards?.let { it.editing || it.writing } == true
    val settingsPredictiveBackEnabled = !directTool && settings != null && !settings.isOverlay
    val searchOwnsFallbackBack =
        hub.searchActive && (listWidth == null || navigation.search == SearchRoute.Open)
    val searchShowsAll = state.activeHubSearch.type == WorkspaceSearchType.All
    val searchPredictiveBackEnabled =
        isSearchPredictiveBackEnabled(
            searchOwnsFallbackBack = searchOwnsFallbackBack,
            searchShowsAll = searchShowsAll,
            selectedHubDetail = hub.selectedHubDetail,
            showList = state.showList,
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
            workflowConnectorVisit = workflowConnectorVisit,
            showingDirectWorkflow = hub.showingDirectWorkflow,
            workflowRoute = workflowRoute,
            settings = settings,
            workflowDepth = workflowDepth,
            workspaceDepth = workspaceDepth,
            searchOpen = navigation.search.isOpen,
        )
    val inlineArtifactThreadId = thread?.id ?: session.provisionalId
    val inlineArtifactVisit =
        chatArtifacts?.previewVisit?.takeIf {
            it.initialLink == inlineArtifactLink && it.threadId == inlineArtifactThreadId
        }
    val inlineArtifactStateKey =
        remember(navigation.chatArtifactLink) { navigation.inlineArtifactPageKey() }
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
    val baseMainDetailPage = mainPage(target, session.newTarget)
    val activeFindMatchVisit = findVisit?.takeIf {
        !hub.hubShowingDirectoryDetail && it.target != null
    }
    val mainDetailPage =
        if (activeFindMatchVisit != null) baseMainDetailPage.copy(findMatch = true)
        else baseMainDetailPage
    val detailPage =
        resolveWorkspaceDetailPage(
            activeHubDetailKind = hub.activeHubDetailKind,
            paneCodeVisit = paneCodeVisit,
            inlineArtifactStateKey = inlineArtifactStateKey,
            inlineArtifactLink = inlineArtifactLink,
            inlineArtifactThreadId = inlineArtifactThreadId,
            inlineArtifactVisit = inlineArtifactVisit,
            draftPreviewVisit = draftPreviewVisit,
            conversationMissing = session.conversationMissing,
            resourcesId = resourcesId,
            chatAutomations = navigation.chatAutomations,
            activeFindVisit = findVisit.takeIf { state.showingFind },
            mainDetailPage = mainDetailPage,
        )
    val rawDetailRoute = WorkspaceDetailRoute(detailPage, linkDepth, linkGeneration)
    val unavailableHistoryThreads =
        if (linkReturns.isNotEmpty() && history != null) {
            history.unavailableThreads.collectAsStateWithLifecycle().value
        } else {
            emptySet()
        }
    val baseMainRoute = rawDetailRoute.copy(page = baseMainDetailPage)
    val activeFindRoute = activeFindMatchVisit?.let { visit ->
        rawDetailRoute.copy(page = WorkspaceDetailPage.Find(visit))
    }
    val findMatchMainRoute =
        if (activeFindMatchVisit != null) rawDetailRoute.copy(page = mainDetailPage) else null
    val linkAncestorRoutes =
        buildLinkAncestorRoutes(
            linkReturns = linkReturns,
            linkDepth = linkDepth,
            linkGeneration = linkGeneration,
            currentMainKey = baseMainRoute.key,
            resolvePage = { entry ->
                resolveLinkReturnPage(
                    entry = entry,
                    hasVisibleChat = { inputs.threadsState.value.visibleChat(it) != null },
                    unavailableHistoryThreads = unavailableHistoryThreads,
                    hasChatArtifacts = chatArtifacts != null,
                    hasChats = chats != null,
                    retainedExternalImageId = {
                        chatArtifacts?.previewStore?.retainedExternalImageId()
                    },
                    activePreviewInitialLink = { chatArtifacts?.previewVisit?.initialLink },
                    mainPage = { mainPage(it) },
                )
            },
            mainPage = { mainPage(it) },
        )
    val baseDetailAncestors =
        if (linkReturns.isNotEmpty()) {
            linkAncestorRoutes
        } else {
            resolveContextualBackPages(
                    hasLinkedFrom = linkedFrom != null,
                    recoveryNewChatOrigin = recoveryNewChatOrigin,
                    target = target,
                    returnsToForYou = session.returnsToForYou,
                    artifactSource = hub.artifactSource,
                    mainPage = { mainPage(it) },
                )
                .filterNot { it.key == baseMainRoute.key }
                .map { WorkspaceDetailRoute(it, linkDepth, linkGeneration) }
        }
    val detailBackStack =
        buildDetailBackStack(
            detailPage = detailPage,
            detailRoute = rawDetailRoute,
            mainRoute = baseMainRoute,
            baseDetailAncestors = baseDetailAncestors,
            findRoute = activeFindRoute,
            findMatchMainRoute = findMatchMainRoute,
        )
    val detailRoute = detailBackStack.last()
    val detailBackSuppressed = settings != null || directTool || activeShare != null || expandedCode
    val backStep =
        resolveWorkspaceBackStep(
            settings = settings,
            settingsReturnDirectly = navigation.settingsReturnDirectly,
            hasFind = findVisit != null,
            hasFindTarget = findVisit?.target != null,
            linkReturnDepth = if (linkReturns.isNotEmpty()) linkDepth else 0,
            recoveryNewChatOrigin = recoveryNewChatOrigin,
            target = target,
            returnsToForYou = session.returnsToForYou,
            artifactSource = hub.artifactSource,
            searchOpen = navigation.search.isOpen,
            chatFromWorkflows = chatFromWorkflows,
        )
    val backAction: () -> Unit = { actions.back(backStep) }
    val detailBackAction: (() -> Unit)? =
        if (detailBackSuppressed || detailBackStack.size <= 1) {
            null
        } else {
            when (detailPage) {
                is WorkspaceDetailPage.FullCode -> actions::closeCodeReader
                is WorkspaceDetailPage.InlineArtifact -> ({
                        conversationActions.closeResources(returnToCard = true)
                    })
                is WorkspaceDetailPage.DraftPreview -> ({
                        composer?.closeDraftPreview(restoreFocus = true)
                    })
                is WorkspaceDetailPage.Resources -> ({
                        conversationActions.closeResources(returnToActions = true)
                    })
                is WorkspaceDetailPage.Find -> if (!searchOwnsFallbackBack) backAction else null
                is WorkspaceDetailPage.Main -> if (!searchOwnsFallbackBack) backAction else null
                is WorkspaceDetailPage.Hub -> null
            }
        }
    val panePredictiveBack =
        when {
            !hub.workspaceActive -> null
            expandedCode -> WorkspacePaneBack(WorkspacePane.Start, actions::closeCodeReader)
            phoneHubBack == HubDetailKind.Artifact ->
                WorkspacePaneBack(WorkspacePane.Start, hubActions::closeArtifactDetail)
            phoneHubBack == HubDetailKind.Connector &&
                !connectorPermissionsOpen &&
                !connectorEditorOwnsBack ->
                WorkspacePaneBack(WorkspacePane.Start, hubActions::closeConnectorDetail)
            phoneHubBack == HubDetailKind.Computer ->
                WorkspacePaneBack(WorkspacePane.Start, hubActions::closeComputerDetail)
            phoneHubBack == HubDetailKind.Workflow && !workflowGuardActive ->
                WorkspacePaneBack(WorkspacePane.Start, hubActions::closeWorkflowDetail)
            phoneDetailReturnsToStart -> WorkspacePaneBack(WorkspacePane.Start, backAction)
            else -> null
        }
    val directConnectorPermissionsOwnBack =
        screen is WorkspaceScreen.DirectConnector && connectorPermissionsOpen
    val outerBackStack =
        buildOuterBackStack(
            screen = screen,
            workflowRoute = workflowRoute,
            workflowOriginSearchOpen = workflowOrigin.search.isOpen,
            searchOpen = navigation.search.isOpen,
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
                            platform.focus.clearFocus()
                            platform.keyboard?.hide()
                            connectors?.select(null)
                            actions.leaveDirectConnector()
                        }
                    }
                is WorkspaceScreen.DirectWorkflow ->
                    if (!workflowGuardActive) ({ actions.closeWorkflows() }) else null
                is WorkspaceScreen.Settings ->
                    if (settingsPredictiveBackEnabled) backAction else null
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
                        backAction
                    } else {
                        null
                    }
            }
        }
    val codeVisible = state.codeVisible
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
            showWorkspaceBack = state.showWorkspaceBack,
            searchActive = hub.searchActive,
            hasFindVisit = findVisit != null,
            connectorEditorOwnsBack = connectorEditorOwnsBack,
        )
    val fallbackBackStep =
        resolveFallbackBackStep(
            codeVisible = codeVisible,
            searchActive = hub.searchActive,
            selectedHubDetail = hub.selectedHubDetail,
            searchOwnsFallbackBack = searchOwnsFallbackBack,
            searchShowsAll = searchShowsAll,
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
        backStep = backStep,
        fallbackBackStep = fallbackBackStep,
        workflowGuards = workflowGuards,
        searchPredictiveBackEnabled = searchPredictiveBackEnabled,
        hubWorkflowHandlesBack = hubWorkflowHandlesBack,
    )
}

@Composable
internal fun WorkspaceBackHandlers(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
    backNavigation: WorkspaceBackNavigation,
) {
    // A same-chat jump changes the return stack even when both routes use ordinary Back.
    key(backNavigation.screen, backNavigation.detailRoute) {
        LiveDestinationBackHandler(backNavigation.fallbackBackEnabled) {
            when (backNavigation.fallbackBackStep) {
                WorkspaceFallbackBackStep.CloseCodeReader -> state.actions.closeCodeReader()
                WorkspaceFallbackBackStep.CloseHubArtifactDetail ->
                    state.hubActions.closeArtifactDetail()
                WorkspaceFallbackBackStep.CloseHubConnectorDetail ->
                    state.hubActions.closeConnectorDetail()
                WorkspaceFallbackBackStep.CloseHubComputerDetail ->
                    state.hubActions.closeComputerDetail()
                WorkspaceFallbackBackStep.ShowAllSearch -> state.hubActions.searchBack()
                WorkspaceFallbackBackStep.CloseSearch -> state.hubActions.closeSearch()
                WorkspaceFallbackBackStep.Back -> state.actions.back(backNavigation.backStep)
            }
        }
    }
    LiveDestinationBackHandler(
        enabled = session.shareVisit != null,
        onBack = { state.actions.finishShare(session.shareVisit) },
    )
}

@Composable
internal fun ResetHubDirectoriesOnKeywordChange(
    keyword: String,
    workflowReturnFocus: DirectoryReturnFocus,
    clearWorkflowOpeningRow: () -> Unit,
    workflowPosition: LazyListState,
    connectorReturnFocus: DirectoryReturnFocus,
    clearConnectorOpeningRow: () -> Unit,
    connectorPosition: LazyListState,
    computersReturnFocus: DirectoryReturnFocus,
    clearComputersOpeningRow: () -> Unit,
    computersPosition: LazyListState,
) {
    var previousHubKeyword by remember { mutableStateOf(keyword) }
    LaunchedEffect(keyword) {
        if (keyword != previousHubKeyword) {
            previousHubKeyword = keyword
            workflowReturnFocus.cancel()
            clearWorkflowOpeningRow()
            connectorReturnFocus.cancel()
            clearConnectorOpeningRow()
            computersReturnFocus.cancel()
            clearComputersOpeningRow()
            workflowPosition.requestScrollToItem(0)
            connectorPosition.requestScrollToItem(0)
            computersPosition.requestScrollToItem(0)
        }
    }
}

@Composable
internal fun WorkspaceComputersLifecycle(
    computers: RemoteDeviceDirectoryModel?,
    open: Boolean,
    catalogOpen: Boolean,
    catalogInScope: Boolean,
    directory: ComputersDirectoryState,
    folderPicker: Boolean = false,
) {
    val active = open || folderPicker
    ComputersVisibilityLifecycle(computers, active, directory)
    LaunchedEffect(computers, open, catalogOpen, catalogInScope, folderPicker) {
        computers?.setOpen(
            active,
            catalogOpen,
            catalogInScope,
            folderPickerOnly = !open && folderPicker,
        )
    }
    if (active) {
        val activity = LocalActivity.current
        DisposableEffect(computers, activity) {
            onDispose {
                // The retained directory owns the setup visit across window changes.
                if (activity?.isChangingConfigurations != true) computers?.setOpen(false)
            }
        }
    }
}
