package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ChatArtifactLinkPreview
import ai.okou.android.artifacts.ChatArtifactResources
import ai.okou.android.artifacts.ChatArtifactSequence
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.AssistantRecoveryPanel
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerTopInset
import ai.okou.android.chat.ChatDraftPreviewViewer
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatModelPickerState
import ai.okou.android.chat.ChatModelSubtitle
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationCodeReading
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationContent
import ai.okou.android.chat.ConversationContentMaxWidth
import ai.okou.android.chat.ConversationFailureCard
import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ConversationModelControls
import ai.okou.android.chat.ConversationQueueButton
import ai.okou.android.chat.ConversationReadSession
import ai.okou.android.chat.ConversationRoute
import ai.okou.android.chat.ConversationRunControls
import ai.okou.android.chat.ConversationShareActions
import ai.okou.android.chat.ConversationShareChrome
import ai.okou.android.chat.ConversationShareSelectAll
import ai.okou.android.chat.ConversationShareSheet
import ai.okou.android.chat.ConversationShareVisit
import ai.okou.android.chat.ConversationToolbarActions
import ai.okou.android.chat.ConversationToolbarActionsButton
import ai.okou.android.chat.ConversationUiState as HistoryConversationUiState
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.NewConversationWelcome
import ai.okou.android.chat.NewProjectChild
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.chatModelSelector
import ai.okou.android.chat.composerDestinationHeadroom
import ai.okou.android.chat.rememberChatModelPicker
import ai.okou.android.chat.rememberConversationQueueCount
import ai.okou.android.connectors.ChatConnectorOptions
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.foryou.ForYouDirectionMinHeight
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouScreen
import ai.okou.android.foryou.ForYouState
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.ConversationUiState
import ai.okou.android.state.RecentPageState
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspacePageState
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey
import ai.okou.android.workflows.WorkflowModel
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class WorkspaceDetailBarMetrics(
    val projectSubtitle: String?,
    val modelPicker: ChatModelPickerState?,
    val barModel: ChatModelPickerState?,
    val conversationTitleStyle: TextStyle,
    val appBarHeight: Dp,
    val compactForYouEditor: Boolean,
    val showHomeToolbar: Boolean,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun rememberWorkspaceDetailBarMetrics(
    createdId: String?,
    provisionalChat: ConfirmedChat?,
    selectedDestination: DraftSendDestination?,
    newChat: WorkspaceTarget.NewChat?,
    thread: ConfirmedChat?,
    listState: State<ChatListUiState>,
    composerInput: State<ComposerState>?,
    projectsState: State<List<ConfirmedProject>>,
    awaitingProjectChildrenState: State<Map<String, NewProjectChild>>,
    chats: ChatListModel?,
    actionableThread: ConfirmedChat?,
    defaultModel: DefaultModelSettings?,
    newTarget: ComposerTarget?,
    target: WorkspaceTarget,
    workspaceReady: Boolean,
    pendingNewChat: ComposerTarget?,
    shareVisit: ConversationShareVisit?,
    forYouVisible: Boolean,
    forYouState: State<ForYouState>?,
    windowHeightDp: Int,
    listWidth: Int?,
    showingFind: Boolean,
    codeVisit: ConversationCodeVisit?,
): WorkspaceDetailBarMetrics {
    val projectId =
        when {
            createdId != null && provisionalChat != null -> provisionalChat.projectId
            selectedDestination != null -> selectedDestination.projectId
            else -> newChat?.projectId ?: thread?.projectId
        }
    val projectSubtitle =
        remember(projectsState, awaitingProjectChildrenState, projectId) {
                derivedStateOf(structuralEqualityPolicy()) {
                    projectId?.let { id ->
                        projectsState.value.firstOrNull { it.id == id }?.name
                            ?: awaitingProjectChildrenState.value[id]?.name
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
    val conversationTitleStyle =
        remember(baseConversationTitleStyle) {
            baseConversationTitleStyle.copy(
                fontSize = 18.sp,
                lineHeight = 24.sp,
                letterSpacing = 0.sp,
            )
        }
    val titleLineHeight =
        if (shareVisit == null && target != WorkspaceTarget.ForYou) {
            conversationTitleStyle.lineHeight
        } else {
            MaterialTheme.typography.titleLarge.lineHeight
        }
    val subtitleLineHeight = MaterialTheme.typography.labelMedium.lineHeight
    val appBarHeight =
        with(LocalDensity.current) {
            val textHeight =
                if (shareVisit != null || (projectSubtitle == null && barModel == null)) {
                    titleLineHeight.toDp()
                } else {
                    titleLineHeight.toDp() + subtitleLineHeight.toDp()
                }
            val selectorPadding =
                if (shareVisit == null && barModel != null) DetailTitleGap * 2 else 0.dp
            maxOf(TopAppBarDefaults.TopAppBarExpandedHeight, textHeight + selectorPadding + 16.dp)
        }
    val compactForYouEditor =
        if (forYouVisible && WindowInsets.isImeVisible) {
            val density = LocalDensity.current
            val safeInsets = WindowInsets.safeDrawing
            remember(forYouState, windowHeightDp, appBarHeight, density, safeInsets) {
                    derivedStateOf(structuralEqualityPolicy()) {
                        if (forYouState?.value?.direction == null) return@derivedStateOf false
                        val insets = safeInsets.getTop(density) + safeInsets.getBottom(density)
                        val paneHeight = windowHeightDp.dp - with(density) { insets.toDp() }
                        paneHeight - appBarHeight < ForYouDirectionMinHeight
                    }
                }
                .value
        } else false
    val showHomeToolbar =
        listWidth != null || !showingFind && codeVisit == null && !compactForYouEditor
    return WorkspaceDetailBarMetrics(
        projectSubtitle = projectSubtitle,
        modelPicker = modelPicker,
        barModel = barModel,
        conversationTitleStyle = conversationTitleStyle,
        appBarHeight = appBarHeight,
        compactForYouEditor = compactForYouEditor,
        showHomeToolbar = showHomeToolbar,
    )
}

internal data class WorkspaceDetailChromeSnapshot(
    val title: String,
    val barModel: ChatModelPickerState?,
    val projectSubtitle: String?,
    val queueCount: Int,
    val hasToolbarActions: Boolean,
    val forkSource: ConfirmedChat?,
)

@Composable
internal fun detailTitle(
    target: WorkspaceTarget,
    thread: ConfirmedChat?,
    wideWelcome: Boolean,
): String =
    when (target) {
        WorkspaceTarget.List ->
            stringResource(if (wideWelcome) R.string.composer_new else UiR.string.app_name)
        WorkspaceTarget.ForYou -> stringResource(R.string.for_you)
        is WorkspaceTarget.Chat ->
            thread?.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.composer_new)
        is WorkspaceTarget.NewChat -> stringResource(R.string.composer_new)
    }

@Composable
internal fun activeWorkspaceDraftPreview(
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

@Composable
internal fun WorkspaceDraftPreviewPage(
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

@Composable
internal fun WorkspaceDetailActionsHost(
    queueCountState: State<Int>?,
    controlThreadId: String?,
    queueOpen: Boolean,
    queueOpenState: MutableState<Boolean>?,
    restoreQueueTrigger: MutableState<Boolean>?,
    returnInputMode: InputModeManager,
    queueTrigger: FocusRequester,
    queueTriggerFocused: Boolean,
    onQueueTriggerFocusChanged: (Boolean) -> Unit,
    listState: State<ChatListUiState>,
    chats: ChatListModel?,
    actionableThread: ConfirmedChat?,
    namePresentation: WorkspaceNamePresentation?,
    renameFocus: WorkspaceRenameTarget?,
    visibleConversationId: String?,
    chatArtifacts: ArtifactCatalogModel?,
    resourcesFocus: FocusRequester,
    actionOrgId: String?,
    actionUserId: String?,
    workspaceReady: Boolean,
    composerOverlayDismiss: Int,
    restoreConversationActionsFocus: Boolean,
    onConversationActionsFocusRestored: () -> Unit,
    actions: WorkspaceNavigationActions,
) {
    val queueCount = queueCountState?.value ?: 0
    if (queueCount > 0) {
        LaunchedWhenInteractive(controlThreadId, queueOpen, restoreQueueTrigger?.value == true) {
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
                    onQueueTriggerFocusChanged(it.isFocused)
                },
        )
    }
    ConversationToolbarActions(
        listState = listState,
        thread = actionableThread.takeIf { chats != null },
        onRowAction = { id, action -> actions.rowAction(id, action, fromConversation = true) },
        onMove = { actions.requestMove(it, fromList = false) },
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
        onRenameFocusFinished = actions::finishRenameFocus,
        openResources =
            actionableThread
                ?.id
                ?.takeIf { chatArtifacts != null }
                ?.let { id -> { restore -> actions.openResources(id, restore) } },
        actionsFocus = resourcesFocus,
        onFind =
            actionableThread?.let { selected ->
                { restoreFocus ->
                    actions.openFind(selected, restoreFocus, actionOrgId, actionUserId)
                }
            },
        canShare = {
            workspaceReady && actionableThread?.id?.let { chats?.canShareConversation(it) } == true
        },
        onShare =
            actionableThread?.let { selected ->
                { restore -> actions.openShare(selected.id, restore) }
            },
        dismissToken = composerOverlayDismiss,
    )
    LaunchedWhenInteractive(restoreConversationActionsFocus, actionableThread != null) {
        if (restoreConversationActionsFocus && actionableThread != null) {
            onConversationActionsFocusRestored()
            resourcesFocus.requestFocus()
        }
    }
}

@Composable
internal fun WorkspaceDetailBarHost(
    transitionKey: Any,
    shareChromeConversation: String?,
    shareVisit: ConversationShareVisit?,
    target: WorkspaceTarget,
    thread: ConfirmedChat?,
    wideWelcome: Boolean,
    barModel: ChatModelPickerState?,
    projectSubtitle: String?,
    conversationTitleStyle: TextStyle,
    onOpenModelDirectly: () -> Unit,
    showWorkspaceBack: Boolean,
    findVisit: ConversationFindVisit?,
    artifactSource: String?,
    linkedFrom: ConversationLinkReturn?,
    focus: FocusManager,
    keyboard: SoftwareKeyboardController?,
    shareCloseFocus: FocusRequester,
    restoreShareFocus: Boolean,
    windowWidthDp: Int,
    listWidth: Int?,
    detailActions: @Composable () -> Unit,
    actions: WorkspaceNavigationActions,
) {
    ConversationShareChrome(
        shareChromeConversation,
        shareVisit != null,
        Alignment.TopStart,
        transitionKey = transitionKey,
    ) { sharing ->
        val visit = retainLivePageContent(shareVisit != null, shareVisit)
        val conversationTitle = !sharing && target != WorkspaceTarget.ForYou
        val titleModel = barModel.takeUnless { sharing }
        WorkspaceDetailTopBar(
            title =
                if (sharing) stringResource(R.string.conversation_share_title)
                else detailTitle(target, thread, wideWelcome),
            titleTransitionKey =
                transitionKey.takeUnless { sharing || target == WorkspaceTarget.ForYou },
            titleActionModifier =
                titleModel?.let { Modifier.chatModelSelector(it, onOpenModelDirectly) },
            subtitle = { if (!sharing) ChatModelSubtitle(titleModel, projectSubtitle) },
            titleStyle =
                if (conversationTitle) conversationTitleStyle
                else MaterialTheme.typography.titleLarge,
            onBack =
                if (sharing) actions::finishShare
                else if (showWorkspaceBack || findVisit?.target != null) {
                    {
                        focus.clearFocus()
                        keyboard?.hide()
                        actions.back()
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
            backIcon = if (sharing) UiR.drawable.okou_ic_close else UiR.drawable.okou_ic_arrow_back,
            backModifier = if (sharing) Modifier.focusRequester(shareCloseFocus) else Modifier,
            horizontalInset = if (conversationTitle && windowWidthDp < 360) 8.dp else 12.dp,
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
internal fun WorkspaceConversationSubpageHost(
    page: WorkspaceDetailPage,
    interactive: Boolean,
    latestExpandedCode: State<Boolean>,
    fullCodeReader:
        @Composable
        (ConversationHistoryModel, ConversationContent?, ConversationCodeVisit, Boolean) -> Unit,
    listOwner: ChatListModel?,
    runPresentation: @Composable () -> ConversationRunControls?,
    listWidth: Int?,
    chatArtifacts: ArtifactCatalogModel?,
    inlineArtifactPageState: WorkspacePageState,
    navigation: WorkspaceNavigation,
    linkReturns: List<ConversationLinkReturn>,
    thread: ConfirmedChat?,
    threadsState: State<List<ConfirmedChat>>,
    detailBackAction: (() -> Unit)?,
    chatDocumentReturn: ArtifactChatReturnState,
    composer: ChatComposerModel?,
    chats: ChatListModel?,
    resourcesPageState: WorkspacePageState,
    linkFocusKey: String?,
    onLinkFocusTaken: () -> Unit,
    workflows: WorkflowModel?,
    findHistory: State<HistoryConversationUiState>?,
    actions: WorkspaceNavigationActions,
) {
    when (page) {
        is WorkspaceDetailPage.FullCode -> {
            if (!latestExpandedCode.value) {
                fullCodeReader(
                    checkNotNull(listOwner).history,
                    runPresentation()?.presentation,
                    page.visit,
                    listWidth != null,
                )
            }
        }
        is WorkspaceDetailPage.InlineArtifact -> {
            if (chatArtifacts == null) return
            val inlineArtifactStateKey = page.stateKey
            inlineArtifactPageState.Content(
                inlineArtifactStateKey,
                retain = {
                    navigation.inlineArtifactPageKey() == inlineArtifactStateKey ||
                        linkReturns.any {
                            it.navigation.inlineArtifactPageKey() == inlineArtifactStateKey
                        }
                },
            ) {
                val close = { actions.closeResources(returnToCard = true) }
                val allowSource =
                    retainLivePageContent(LocalDestinationInteractive.current, thread != null)
                val inlineSource = actions::showArtifactSource.takeIf { allowSource }
                if (page.visit != null) {
                    ChatArtifactSequence(
                        chatArtifacts,
                        page.visit,
                        listWidth != null,
                        close,
                        threads = threadsState.value,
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
                        threads = threadsState.value,
                        onSource = inlineSource,
                        handleSystemBack = detailBackAction == null,
                        chatReturn = chatDocumentReturn,
                    )
                }
            }
        }
        is WorkspaceDetailPage.DraftPreview -> {
            if (composer == null) return
            WorkspaceDraftPreviewPage(
                composer = composer,
                page = page,
                wide = listWidth != null,
                handleSystemBack = detailBackAction == null,
            )
        }
        is WorkspaceDetailPage.Resources -> {
            if (chatArtifacts == null || chats == null) return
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
            val threads = threadsState.value
            val availableChats =
                remember(threads) {
                    threads.filter { it.hidden != true }.associate { it.id to it.title }
                }
            resourcesPageState.Content(
                resourcesPageKey(resourcesId),
                retain = {
                    navigation.chatResourcesId == resourcesId ||
                        linkReturns.any { it.navigation.chatResourcesId == resourcesId }
                },
            ) {
                ChatArtifactResources(
                    chatArtifacts,
                    resourcesId,
                    listWidth != null,
                    onClose = { actions.closeResources(returnToActions = true) },
                    history =
                        resourcesHistory.takeIf {
                            it.thread?.id == resourcesId || it.phase == HistoryPhase.Missing
                        } ?: HistoryConversationUiState(),
                    resourceFocusKey = linkFocusKey.takeIf { interactive },
                    availableRelatedChats = availableChats,
                    threads = threads,
                    onSource = actions::showArtifactSource,
                    onResourceFocusTaken = onLinkFocusTaken,
                    onOpenLink = { link, key ->
                        actions.openMessageLink(link, ConversationLinkSource(key, null))
                    },
                    onOpenWorkflow =
                        if (workflows != null) {
                            { id, key -> actions.openWorkflows(id, WorkflowTab.Automations, key) }
                        } else null,
                    handleRootBack = detailBackAction == null,
                    chatReturn = chatDocumentReturn,
                    retainedPreviewVisit = page.retainedPreviewVisit,
                )
            }
        }
        is WorkspaceDetailPage.Find -> {
            val visit = page.visit
            Box(Modifier.fillMaxSize().imePadding()) {
                ConversationFind(
                    visit,
                    history =
                        retainLivePageContent(
                            interactive,
                            findHistory?.value?.takeIf { it.thread?.id == visit.threadId },
                        ),
                    onClose = { actions.closeFind(returnToActions = true) },
                )
            }
        }
        is WorkspaceDetailPage.Hub,
        is WorkspaceDetailPage.Main -> Unit
    }
}

@Composable
internal fun ColumnScope.WorkspaceMainDetailHost(
    page: WorkspaceDetailPage.Main,
    target: WorkspaceTarget,
    thread: ConfirmedChat?,
    actionableThread: ConfirmedChat?,
    threadsState: State<List<ConfirmedChat>>,
    projectsState: State<List<ConfirmedProject>>,
    awaitingProjectChildrenState: State<Map<String, NewProjectChild>>,
    listState: State<ChatListUiState>,
    listOwner: ChatListModel?,
    chats: ChatListModel?,
    composer: ChatComposerModel?,
    composerInput: State<ComposerState>?,
    defaultModel: DefaultModelSettings?,
    runControlModel: RunControlsModel?,
    runHistory: ConversationHistoryModel?,
    runPresentation: @Composable () -> ConversationRunControls?,
    workflows: WorkflowModel?,
    forYou: ForYouModel?,
    forYouState: State<ForYouState>?,
    forYouPositions: RecentPageState,
    forYouEditorState: RecentPageState,
    compactForYouEditor: Boolean,
    workflowOverlay: ComposerWorkflowOverlay,
    appBarHeight: Dp,
    openComposerAttachment: ((ChatAttachmentReference) -> Unit)?,
    chatArtifacts: ArtifactCatalogModel?,
    attachmentPicker: ChatAttachmentPicker?,
    shareVisit: ConversationShareVisit?,
    replyShare: ConversationShareVisit?,
    shareChromeConversation: String?,
    recoveryNewChatOrigin: WorkspaceNavigation?,
    linkedFrom: ConversationLinkReturn?,
    linkReturns: List<ConversationLinkReturn>,
    chatFromWorkflows: Boolean,
    showWorkspaceBack: Boolean,
    findVisit: ConversationFindVisit?,
    artifactSource: String?,
    listWidth: Int?,
    windowWidthDp: Int,
    wideWelcome: Boolean,
    barModel: ChatModelPickerState?,
    projectSubtitle: String?,
    queueCountState: State<Int>?,
    forkSource: ConfirmedChat?,
    workspaceReady: Boolean,
    draftsLoaded: Boolean,
    pendingNewChat: ComposerTarget?,
    conversationTitleStyle: TextStyle,
    workspaceDetailBar: @Composable (Any) -> Unit,
    awaitingCreatedChat: Boolean,
    conversationMissing: Boolean,
    provisionalId: String?,
    provisionalChat: ConfirmedChat?,
    conversations: ConversationUiState,
    conversationSnackbar: SnackbarHostState,
    firstSendFeedbackTarget: String?,
    conversationFeedbackInOptions: Boolean,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit,
    onConnectorFeedbackInSheet: (Boolean) -> Unit,
    visibleConversationId: String?,
    resourcesFocus: FocusRequester,
    queueOpen: Boolean,
    queueOpenedFromKeyboard: Boolean,
    queuePosition: LazyListState?,
    onDismissQueue: () -> Unit,
    deepLinkEpoch: Int,
    codeReading: ConversationCodeReading,
    conversationReadVisit: State<ConversationReadSession?>?,
    actionOrgId: String?,
    actionUserId: String?,
    debugRunLinksEnabled: Boolean,
    htmlPreviewEnabled: Boolean,
    linkPosition: ConversationLinkPosition?,
    onClearLinkPosition: () -> Unit,
    unavailableTriggerLinks: Set<ConversationLink>,
    linkFocusKey: String?,
    onLinkFocusRestored: () -> Unit,
    searchMessageAnchor: SearchMessageAnchor?,
    navigation: WorkspaceNavigation,
    onClearSearchMessageAnchor: () -> Unit,
    missingMessage: String,
    recovery: AssistantRecoveryModel?,
    restoreModelAccountsFailureId: String?,
    onRestoreModelAccountsFailureIdCleared: () -> Unit,
    onOpenModelDirectly: () -> Unit,
    copyFeedback: ConversationCopyFeedback,
    workspaceName: String?,
    composerConnectorOptions: ChatConnectorOptions?,
    connectorPermissionsReturnKey: String?,
    onClearConnectorPermissionsReturnKey: () -> Unit,
    modelPicker: ChatModelPickerState?,
    openModelDirectly: Boolean,
    onDirectModelOpened: () -> Unit,
    composerOverlayDismiss: Int,
    dismissedComposerOptions: List<String>,
    onChatOptionsDismissed: (String) -> Unit,
    cancelNotificationRouting: () -> Unit,
    actions: WorkspaceNavigationActions,
) {
    val currentMain = page.target == target
    val chatTarget = page.target as? WorkspaceTarget.Chat
    val pageThread =
        if (currentMain) actionableThread
        else chatTarget?.let { threadsState.value.visibleChat(it.id) }
    val pageDraft = resolveDraftTarget(page.target, listWidth != null, composer != null)
    val pageShareVisit = shareVisit.takeIf { currentMain }
    val pageReplyShare = replyShare.takeIf { currentMain }
    val pageShareChromeConversation = retainLivePageContent(currentMain, shareChromeConversation)
    val pageConversationTitle = page.target != WorkspaceTarget.ForYou
    val underlayBack =
        if (!currentMain) {
            resolveUnderlayMainBackState(
                pageTarget = page.target,
                currentTarget = target,
                wide = listWidth != null,
                recoveryNewChatOrigin = recoveryNewChatOrigin,
                linkReturns = linkReturns,
                chatFromWorkflows = chatFromWorkflows,
            )
        } else null
    val pageShowsBack =
        retainLivePageContent(
            currentMain,
            if (currentMain) showWorkspaceBack || findVisit?.target != null
            else underlayBack?.showsBack == true,
        )
    val pageBackLabel =
        retainLivePageContent(
            currentMain,
            if (currentMain) {
                if (
                    (artifactSource != null || linkedFrom?.fromPreview == true) &&
                        findVisit?.target == null
                )
                    R.string.artifact_return_preview
                else UiR.string.back
            } else if (underlayBack?.usePreviewBackLabel == true) R.string.artifact_return_preview
            else UiR.string.back,
        )
    val liveBarActive = currentMain && shareVisit == null
    val liveChrome =
        if (currentMain) {
            WorkspaceDetailChromeSnapshot(
                title = detailTitle(target, thread, wideWelcome),
                barModel = barModel.takeIf { liveBarActive },
                projectSubtitle = projectSubtitle.takeIf { liveBarActive },
                queueCount = if (liveBarActive) queueCountState?.value ?: 0 else 0,
                hasToolbarActions = liveBarActive && actionableThread != null,
                forkSource = forkSource,
            )
        } else null
    val retainedLiveChrome = retainLivePageContent(currentMain, liveChrome)
    val pageChrome =
        liveChrome
            ?: retainedLiveChrome
            ?: rememberUnderlayChromeSnapshot(
                pageTarget = page.target,
                pageThread = pageThread,
                pageDraft = pageDraft,
                wideWelcome = wideWelcome,
                projectsState = projectsState,
                awaitingProjectChildrenState = awaitingProjectChildrenState,
                chats = chats,
                listState = listState,
                defaultModel = defaultModel,
                composerInput = composerInput,
                workspaceReady = workspaceReady,
                draftsLoaded = draftsLoaded,
                pendingNewChat = pendingNewChat,
                runControlModel = runControlModel,
                runHistory = runHistory,
                pageShareVisit = pageShareVisit,
                pageReplyShare = pageReplyShare,
            )
    if (
        (page.target != WorkspaceTarget.List || wideWelcome) &&
            !(page.target == WorkspaceTarget.ForYou && compactForYouEditor)
    ) {
        if (currentMain) {
            workspaceDetailBar(page.key)
        } else {
            WorkspaceDetailTopBar(
                title = pageChrome.title,
                titleActionModifier =
                    pageChrome.barModel?.let { Modifier.chatModelSelector(it) {} },
                subtitle = { ChatModelSubtitle(pageChrome.barModel, pageChrome.projectSubtitle) },
                titleStyle =
                    if (pageConversationTitle) conversationTitleStyle
                    else MaterialTheme.typography.titleLarge,
                onBack = if (pageShowsBack) actions::back else null,
                backLabel = stringResource(pageBackLabel),
                horizontalInset = if (pageConversationTitle && windowWidthDp < 360) 8.dp else 12.dp,
                noBackTitleStartInset = if (listWidth == 344) 40.dp else 32.dp,
                actions =
                    if (pageChrome.queueCount > 0 || pageChrome.hasToolbarActions) {
                        {
                            if (pageChrome.queueCount > 0) {
                                ConversationQueueButton(pageChrome.queueCount, onClick = {})
                            }
                            if (pageChrome.hasToolbarActions) {
                                ConversationToolbarActionsButton(onClick = {})
                            }
                        }
                    } else null,
            )
        }
    }
    Column(
        Modifier.fillMaxWidth().weight(1f).imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) detail@{
        if (page.target == WorkspaceTarget.ForYou) {
            if (forYou != null && forYouState != null && composer != null) {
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
                    appBarHeight = if (compactForYouEditor) 0.dp else appBarHeight,
                    openUploadedAttachment = openComposerAttachment,
                    attachmentImages = chatArtifacts?.inlineImages,
                )
            }
            return@detail
        }
        val confirmedTarget = pageThread?.let {
            ComposerTarget(threadId = it.id, projectId = it.projectId)
        }
        val composerTarget =
            pageDraft
                ?: confirmedTarget
                ?: chatTarget
                    ?.takeIf { currentMain && awaitingCreatedChat && !conversationMissing }
                    ?.let { ComposerTarget(threadId = it.id) }
        val hasComposer =
            composerTarget != null &&
                composer != null &&
                (pageDraft != null || pendingNewChat == null)
        var followup by remember(chatTarget, confirmedTarget) { mutableStateOf<String?>(null) }
        WorkspaceConversationTranscriptHost(
            modifier = Modifier.fillMaxWidth().weight(1f),
            currentMain = currentMain,
            chatTarget = chatTarget,
            pageThread = pageThread,
            pageDraft = pageDraft,
            wideWelcome = wideWelcome,
            confirmedTarget = confirmedTarget,
            hasComposer = hasComposer,
            provisionalId = provisionalId,
            provisionalChat = provisionalChat,
            awaitingCreatedChat = awaitingCreatedChat,
            conversationSnackbar = conversationSnackbar,
            firstSendFeedbackTarget = firstSendFeedbackTarget,
            conversationFeedbackInOptions = conversationFeedbackInOptions,
            visibleConversationId = visibleConversationId,
            conversations = conversations,
            chatArtifacts = chatArtifacts,
            workflows = workflows,
            listOwner = listOwner,
            listState = listState,
            threadsState = threadsState,
            composer = composer,
            runPresentation = runPresentation,
            workflowOverlay = workflowOverlay,
            resourcesFocus = resourcesFocus,
            queueOpen = queueOpen,
            queueOpenedFromKeyboard = queueOpenedFromKeyboard,
            queuePosition = queuePosition,
            onDismissQueue = onDismissQueue,
            deepLinkEpoch = deepLinkEpoch,
            codeReading = codeReading,
            conversationReadVisit = conversationReadVisit,
            defaultModel = defaultModel,
            actionOrgId = actionOrgId,
            actionUserId = actionUserId,
            pageShareVisit = pageShareVisit,
            pageReplyShare = pageReplyShare,
            pageChrome = pageChrome,
            workspaceReady = workspaceReady,
            debugRunLinksEnabled = debugRunLinksEnabled,
            htmlPreviewEnabled = htmlPreviewEnabled,
            onFollowup = { followup = it },
            findVisit = findVisit,
            linkPosition = linkPosition,
            onClearLinkPosition = onClearLinkPosition,
            linkedFrom = linkedFrom,
            artifactSource = artifactSource,
            unavailableTriggerLinks = unavailableTriggerLinks,
            linkFocusKey = linkFocusKey,
            onLinkFocusRestored = onLinkFocusRestored,
            searchMessageAnchor = searchMessageAnchor,
            navigation = navigation,
            onClearSearchMessageAnchor = onClearSearchMessageAnchor,
            missingMessage = missingMessage,
            recovery = recovery,
            restoreModelAccountsFailureId = restoreModelAccountsFailureId,
            onRestoreModelAccountsFailureIdCleared = onRestoreModelAccountsFailureIdCleared,
            onOpenModelDirectly = onOpenModelDirectly,
            copyFeedback = copyFeedback,
            cancelNotificationRouting = cancelNotificationRouting,
            actions = actions,
        )
        if (pageReplyShare != null) {
            ConversationShareSheet(pageReplyShare, workspaceName, onDone = actions::finishShare)
        }
        WorkspaceConversationBottomBar(
            pageKey = page.key,
            currentMain = currentMain,
            chatTarget = chatTarget,
            pageDraft = pageDraft,
            confirmedTarget = confirmedTarget,
            composerTarget = composerTarget,
            hasComposer = hasComposer,
            wideWelcome = wideWelcome,
            provisionalId = provisionalId,
            visibleConversationId = visibleConversationId,
            firstSendFeedbackTarget = firstSendFeedbackTarget,
            pageShareChromeConversation = pageShareChromeConversation,
            pageShareVisit = pageShareVisit,
            workspaceName = workspaceName,
            conversations = conversations,
            composer = composer,
            followup = followup,
            onFollowupInserted = { followup = null },
            workspaceReady = workspaceReady,
            composerConnectorOptions = composerConnectorOptions,
            connectorPermissionsReturnKey = connectorPermissionsReturnKey,
            onClearConnectorPermissionsReturnKey = onClearConnectorPermissionsReturnKey,
            defaultModel = defaultModel,
            modelPicker = modelPicker,
            openModelDirectly = openModelDirectly,
            onDirectModelOpened = onDirectModelOpened,
            conversationSnackbar = conversationSnackbar,
            onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
            onConnectorFeedbackInSheet = onConnectorFeedbackInSheet,
            attachmentPicker = attachmentPicker,
            openComposerAttachment = openComposerAttachment,
            chatArtifacts = chatArtifacts,
            workflowOverlay = workflowOverlay,
            appBarHeight = appBarHeight,
            projectsState = projectsState,
            composerOverlayDismiss = composerOverlayDismiss,
            dismissedComposerOptions = dismissedComposerOptions,
            onChatOptionsDismissed = onChatOptionsDismissed,
            actions = actions,
        )
    }
}

@Composable
private fun rememberUnderlayChromeSnapshot(
    pageTarget: WorkspaceTarget,
    pageThread: ConfirmedChat?,
    pageDraft: ComposerTarget?,
    wideWelcome: Boolean,
    projectsState: State<List<ConfirmedProject>>,
    awaitingProjectChildrenState: State<Map<String, NewProjectChild>>,
    chats: ChatListModel?,
    listState: State<ChatListUiState>,
    defaultModel: DefaultModelSettings?,
    composerInput: State<ComposerState>?,
    workspaceReady: Boolean,
    draftsLoaded: Boolean,
    pendingNewChat: ComposerTarget?,
    runControlModel: RunControlsModel?,
    runHistory: ConversationHistoryModel?,
    pageShareVisit: ConversationShareVisit?,
    pageReplyShare: ConversationShareVisit?,
): WorkspaceDetailChromeSnapshot {
    val underlayProjectId =
        (pageTarget as? WorkspaceTarget.NewChat)?.projectId ?: pageThread?.projectId
    val underlayProjectSubtitle = underlayProjectId?.let { id ->
        projectsState.value.firstOrNull { it.id == id }?.name
            ?: awaitingProjectChildrenState.value[id]?.name
    }
    val underlayConversationModel =
        if (chats != null && pageThread != null) {
            val edits by
                remember(listState, pageThread.id) {
                    derivedStateOf(structuralEqualityPolicy()) {
                        listState.value.conversationModelEdits[pageThread.id]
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
                pageTarget != WorkspaceTarget.ForYou &&
                    workspaceReady &&
                    it.visible &&
                    it.selectionKnown &&
                    (pageDraft != null || pendingNewChat == null)
            }
    val underlayQueueCount =
        if (runControlModel != null && runHistory != null && pageThread != null) {
            rememberConversationQueueCount(runControlModel, runHistory, pageThread.id).value
        } else 0
    return WorkspaceDetailChromeSnapshot(
        title = detailTitle(pageTarget, pageThread, wideWelcome),
        barModel = underlayBarModel,
        projectSubtitle = underlayProjectSubtitle,
        queueCount = underlayQueueCount,
        hasToolbarActions = pageThread != null,
        forkSource =
            pageThread?.takeIf {
                workspaceReady && draftsLoaded && pageShareVisit == null && pageReplyShare == null
            },
    )
}

@Composable
private fun WorkspaceConversationTranscriptHost(
    modifier: Modifier,
    currentMain: Boolean,
    chatTarget: WorkspaceTarget.Chat?,
    pageThread: ConfirmedChat?,
    pageDraft: ComposerTarget?,
    wideWelcome: Boolean,
    confirmedTarget: ComposerTarget?,
    hasComposer: Boolean,
    provisionalId: String?,
    provisionalChat: ConfirmedChat?,
    awaitingCreatedChat: Boolean,
    conversationSnackbar: SnackbarHostState,
    firstSendFeedbackTarget: String?,
    conversationFeedbackInOptions: Boolean,
    visibleConversationId: String?,
    conversations: ConversationUiState,
    chatArtifacts: ArtifactCatalogModel?,
    workflows: WorkflowModel?,
    listOwner: ChatListModel?,
    listState: State<ChatListUiState>,
    threadsState: State<List<ConfirmedChat>>,
    composer: ChatComposerModel?,
    runPresentation: @Composable () -> ConversationRunControls?,
    workflowOverlay: ComposerWorkflowOverlay,
    resourcesFocus: FocusRequester,
    queueOpen: Boolean,
    queueOpenedFromKeyboard: Boolean,
    queuePosition: LazyListState?,
    onDismissQueue: () -> Unit,
    deepLinkEpoch: Int,
    codeReading: ConversationCodeReading,
    conversationReadVisit: State<ConversationReadSession?>?,
    defaultModel: DefaultModelSettings?,
    actionOrgId: String?,
    actionUserId: String?,
    pageShareVisit: ConversationShareVisit?,
    pageReplyShare: ConversationShareVisit?,
    pageChrome: WorkspaceDetailChromeSnapshot,
    workspaceReady: Boolean,
    debugRunLinksEnabled: Boolean,
    htmlPreviewEnabled: Boolean,
    onFollowup: (String) -> Unit,
    findVisit: ConversationFindVisit?,
    linkPosition: ConversationLinkPosition?,
    onClearLinkPosition: () -> Unit,
    linkedFrom: ConversationLinkReturn?,
    artifactSource: String?,
    unavailableTriggerLinks: Set<ConversationLink>,
    linkFocusKey: String?,
    onLinkFocusRestored: () -> Unit,
    searchMessageAnchor: SearchMessageAnchor?,
    navigation: WorkspaceNavigation,
    onClearSearchMessageAnchor: () -> Unit,
    missingMessage: String,
    recovery: AssistantRecoveryModel?,
    restoreModelAccountsFailureId: String?,
    onRestoreModelAccountsFailureIdCleared: () -> Unit,
    onOpenModelDirectly: () -> Unit,
    copyFeedback: ConversationCopyFeedback,
    cancelNotificationRouting: () -> Unit,
    actions: WorkspaceNavigationActions,
) {
    Box(modifier) {
        // Keep the transcript mounted when the list confirms a first send.
        val threadId = chatTarget?.id ?: provisionalId.takeIf { currentMain }
        val destinationClearance =
            composerDestinationHeadroom(interactive = true) - ChatComposerTopInset
        val newChatFeedback = conversationSnackbar.takeIf {
            currentMain && firstSendFeedbackTarget != null && !conversationFeedbackInOptions
        }
        if (threadId != null) {
            conversations.Content(threadId) {
                val workflowAccess =
                    workflows.takeIf { chatTarget != null }?.state?.collectAsStateWithLifecycle()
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
                val activeListOwner = checkNotNull(listOwner)
                val hasArtifactActions = chatTarget == null || pageThread != null
                val artifactActions =
                    remember(
                        hasArtifactActions,
                        chatArtifacts,
                        threadId,
                        navigation.chatArtifactFocusKey,
                        actions,
                    ) {
                        if (hasArtifactActions) {
                            chatArtifacts?.let { model ->
                                ChatArtifactActions(
                                    open = { link, key -> actions.openChatArtifact(link, key) },
                                    restoreKey = navigation.chatArtifactFocusKey,
                                    restored = actions::clearChatArtifactFocus,
                                    images = model.inlineImages,
                                    threadId = threadId,
                                    openPreview = { visit, key ->
                                        actions.openChatArtifact(visit.initialLink, key, visit)
                                    },
                                )
                            }
                        } else null
                    }
                ConversationRoute(
                    activeListOwner.history,
                    threadId,
                    listState,
                    Modifier.fillMaxSize(),
                    visible = LocalDestinationInteractive.current,
                    composer = composer,
                    historyAvailable =
                        if (chatTarget == null) provisionalChat != null
                        else if (currentMain) !awaitingCreatedChat else pageThread != null,
                    controls = if (currentMain) runPresentation() else null,
                    workflowOverlay = workflowOverlay,
                    feedback =
                        conversationSnackbar.takeIf {
                            visibleConversationId == threadId && !conversationFeedbackInOptions
                        },
                    feedbackBottomPadding =
                        if (hasComposer && chatTarget != null) 8.dp - ChatComposerTopInset
                        else 8.dp,
                    restorePaneFocus = { resourcesFocus.requestFocus() },
                    queueOpen = currentMain && queueOpen,
                    queueOpenedFromKeyboard = queueOpenedFromKeyboard,
                    queuePosition = queuePosition,
                    dismissQueue = onDismissQueue,
                    overlayDismissEpoch = deepLinkEpoch,
                    codeReading = codeReading.takeIf { chatTarget != null },
                    readVisit = conversationReadVisit.takeIf { currentMain },
                    modelOptions =
                        defaultModel?.state?.collectAsStateWithLifecycle()?.value?.options,
                    actionOrgId = actionOrgId,
                    actionUserId = actionUserId,
                    shareVisit = pageShareVisit,
                    onShareReply =
                        if (
                            chatTarget != null &&
                                workspaceReady &&
                                activeListOwner.conversationSharingAvailable
                        ) {
                            { replyId ->
                                activeListOwner.shareConversation(threadId, replyId).also { opened
                                    ->
                                    if (opened) cancelNotificationRouting()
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
                                composer != null &&
                                pageChrome.forkSource != null &&
                                pageChrome.forkSource.id == threadId
                        ) {
                            { output ->
                                composer.startFork(pageChrome.forkSource, output).also {
                                    if (it) cancelNotificationRouting()
                                }
                            }
                        } else null,
                    usageAuthorized = workspaceReady,
                    debugRunLinksEnabled = debugRunLinksEnabled,
                    htmlPreviewEnabled = htmlPreviewEnabled,
                    onFollowup = if (hasComposer && confirmedTarget != null) onFollowup else null,
                    artifactActions = artifactActions,
                    findTarget = findVisit?.target.takeIf { currentMain },
                    linkPosition = linkPosition.takeIf { currentMain && chatTarget != null },
                    onLink =
                        if (chatTarget != null) {
                            { link, source -> actions.openMessageLink(link, source) }
                        } else null,
                    onBrowserUnavailable = actions::reportBrowserUnavailable,
                    onCopyFeedback = { copyFeedback.report(threadId, it) },
                    canOpenTriggerLink = { link ->
                        link !in unavailableTriggerLinks &&
                            when (link) {
                                is ConversationLink.Chat ->
                                    threadsState.value.visibleChat(link.threadId) != null
                                is ConversationLink.Workflow -> canOpenWorkflow
                                is ConversationLink.Mail,
                                is ConversationLink.Web -> true
                            }
                    },
                    linkFocusKey = linkFocusKey.takeIf { currentMain && chatTarget != null },
                    onLinkFocusRestored = onLinkFocusRestored,
                    onLinkUnavailable =
                        if (chatTarget == null) null
                        else
                            linkedFrom
                                ?.takeIf { currentMain }
                                ?.let { source ->
                                    { confirmed ->
                                        actions.returnFromUnavailableLink(source, confirmed)
                                    }
                                }
                                ?: artifactSource
                                    ?.takeIf { currentMain }
                                    ?.let { sourceId ->
                                        { _ -> actions.returnFromUnavailableDocumentLink(sourceId) }
                                    },
                    onNotificationRunUnavailable =
                        notificationPosition?.let { position ->
                            {
                                if (navigation.target == chatTarget && linkPosition === position) {
                                    onClearLinkPosition()
                                    actions.showConversationNavigationError(
                                        threadId,
                                        missingMessage,
                                    )
                                }
                            }
                        },
                    searchMessageAnchor =
                        searchMessageAnchor.takeIf { currentMain && chatTarget != null },
                    onSearchMessageResolved = { anchor, found ->
                        if (
                            navigation.target == chatTarget &&
                                navigation.searchMessageAnchor == anchor
                        ) {
                            onClearSearchMessageAnchor()
                            if (!found) {
                                actions.showConversationNavigationError(threadId, missingMessage)
                            }
                        }
                    },
                ) { failure ->
                    if (recovery != null && composer != null && confirmedTarget != null) {
                        AssistantRecoveryPanel(
                            recovery,
                            composer,
                            confirmedTarget,
                            failure = failure,
                            restoreOpenModelAccountsFocus =
                                if (restoreModelAccountsFailureId == failure.id) {
                                    onRestoreModelAccountsFailureIdCleared
                                } else null,
                            onOpenModelAccounts = { restore ->
                                actions.openModelAccountsRecovery(failure.id, restore)
                            },
                            onOpenClaude = {
                                actions.openConversationWebLink(
                                    "https://claude.ai",
                                    confirmedTarget.threadId,
                                )
                            },
                            onOpenCredits = actions::openCreditsRecovery,
                            onNewChat = { actions.openRecoveryNewChat(confirmedTarget.projectId) },
                            onChangeModel = onOpenModelDirectly,
                            listState = listState,
                        )
                    } else {
                        ConversationFailureCard(failure)
                    }
                }
            }
        } else if (pageDraft != null) {
            val welcome =
                Modifier.widthIn(max = ConversationContentMaxWidth)
                    .align(Alignment.TopCenter)
                    .then(if (wideWelcome) Modifier.testTag("workspace_new_chat") else Modifier)
            NewConversationWelcome(welcome.padding(bottom = destinationClearance))
        }
        if (newChatFeedback != null) {
            Box(Modifier.align(Alignment.BottomCenter)) {
                WorkspaceFeedbackHost(
                    newChatFeedback,
                    Modifier.padding(bottom = destinationClearance + 8.dp)
                        .testTag("conversation_feedback"),
                    manageTimeout = false,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceConversationBottomBar(
    pageKey: Any,
    currentMain: Boolean,
    chatTarget: WorkspaceTarget.Chat?,
    pageDraft: ComposerTarget?,
    confirmedTarget: ComposerTarget?,
    composerTarget: ComposerTarget?,
    hasComposer: Boolean,
    wideWelcome: Boolean,
    provisionalId: String?,
    visibleConversationId: String?,
    firstSendFeedbackTarget: String?,
    pageShareChromeConversation: String?,
    pageShareVisit: ConversationShareVisit?,
    workspaceName: String?,
    conversations: ConversationUiState,
    composer: ChatComposerModel?,
    followup: String?,
    onFollowupInserted: () -> Unit,
    workspaceReady: Boolean,
    composerConnectorOptions: ChatConnectorOptions?,
    connectorPermissionsReturnKey: String?,
    onClearConnectorPermissionsReturnKey: () -> Unit,
    defaultModel: DefaultModelSettings?,
    modelPicker: ChatModelPickerState?,
    openModelDirectly: Boolean,
    onDirectModelOpened: () -> Unit,
    conversationSnackbar: SnackbarHostState,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit,
    onConnectorFeedbackInSheet: (Boolean) -> Unit,
    attachmentPicker: ChatAttachmentPicker?,
    openComposerAttachment: ((ChatAttachmentReference) -> Unit)?,
    chatArtifacts: ArtifactCatalogModel?,
    workflowOverlay: ComposerWorkflowOverlay,
    appBarHeight: Dp,
    projectsState: State<List<ConfirmedProject>>,
    composerOverlayDismiss: Int,
    dismissedComposerOptions: List<String>,
    onChatOptionsDismissed: (String) -> Unit,
    actions: WorkspaceNavigationActions,
) {
    ConversationShareChrome(
        pageShareChromeConversation,
        pageShareVisit != null,
        Alignment.BottomCenter,
        transitionKey = pageKey,
    ) { sharing ->
        if (sharing) {
            val visit = retainLivePageContent(pageShareVisit != null, pageShareVisit)
            if (visit != null) {
                ConversationShareActions(visit, workspaceName, onDone = actions::finishShare)
            }
        } else if (hasComposer && composer != null && composerTarget != null) {
            val composerId = chatTarget?.id ?: composerTarget.key
            conversations.ComposerContent(composerId) {
                ChatComposerField(
                    composer,
                    composerTarget,
                    modifier = Modifier.widthIn(max = ConversationContentMaxWidth),
                    followup = followup,
                    onFollowupInserted = onFollowupInserted,
                    beforeSend = {
                        if (wideWelcome) actions.startNewChat(null, resetDestination = false)
                    },
                    sendAvailable =
                        workspaceReady && (pageDraft != null || confirmedTarget != null),
                    workspacePreparing = !workspaceReady,
                    connectorOptions = composerConnectorOptions,
                    manageConnectors = { actions.manageChatConnectors(composerTarget, it) },
                    openConnectorPermissions = { slug ->
                        actions.manageChatConnectors(
                            composerTarget,
                            ConnectorAccountTarget(slug, null),
                            openPermissions = true,
                        )
                    },
                    restoreConnectorPermissionFocus =
                        if (currentMain && connectorPermissionsReturnKey == composerTarget.key) {
                            onClearConnectorPermissionsReturnKey
                        } else null,
                    defaultModel =
                        defaultModel.takeIf { pageDraft != null || confirmedTarget != null },
                    modelPicker = modelPicker.takeIf { currentMain },
                    openModelDirectly = currentMain && openModelDirectly,
                    onDirectModelOpened = onDirectModelOpened,
                    conversationSnackbar =
                        conversationSnackbar.takeIf {
                            currentMain &&
                                (firstSendFeedbackTarget != null ||
                                    visibleConversationId != null &&
                                        visibleConversationId == (chatTarget?.id ?: provisionalId))
                        },
                    onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
                    onConnectorFeedbackInSheet = onConnectorFeedbackInSheet,
                    attachmentPicker = attachmentPicker,
                    openUploadedAttachment = openComposerAttachment,
                    attachmentImages = chatArtifacts?.inlineImages,
                    workflowOverlay = workflowOverlay,
                    appBarHeight = appBarHeight,
                    sendProjects = if (pageDraft != null) projectsState.value else null,
                    dismissOverlaysToken = composerOverlayDismiss,
                    dismissChatOptions =
                        currentMain && composerTarget.key in dismissedComposerOptions,
                    onChatOptionsDismissed = { onChatOptionsDismissed(composerTarget.key) },
                    editorKey = Unit,
                    hostDraftPreviewInRoute = true,
                )
            }
        }
    }
}
