package ai.okou.android

import ai.okou.android.artifacts.ChatArtifactLinkPreview
import ai.okou.android.artifacts.ChatArtifactSequence
import ai.okou.android.artifacts.ChatResourcesScreen
import ai.okou.android.artifacts.isComposerDraftAttachmentPreview
import ai.okou.android.artifacts.rememberArtifactPreviewActions
import ai.okou.android.artifacts.rememberChatArtifactQuoteHandler
import ai.okou.android.artifacts.resourceHistory
import ai.okou.android.auth.LocalWorkspaceAccount
import ai.okou.android.chat.AssistantRecoveryPanel
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerTopInset
import ai.okou.android.chat.ChatDraftPreviewViewer
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ChatModelPickerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationContent
import ai.okou.android.chat.ConversationContentMaxWidth
import ai.okou.android.chat.ConversationFailureCard
import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationInteraction
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ConversationModelControls
import ai.okou.android.chat.ConversationPageInset
import ai.okou.android.chat.ConversationProjectSubtitle
import ai.okou.android.chat.ConversationQueueButton
import ai.okou.android.chat.ConversationRoute
import ai.okou.android.chat.ConversationShareActions
import ai.okou.android.chat.ConversationShareChrome
import ai.okou.android.chat.ConversationShareSelectAll
import ai.okou.android.chat.ConversationShareSheet
import ai.okou.android.chat.ConversationShareVisit
import ai.okou.android.chat.ConversationStopNotice
import ai.okou.android.chat.ConversationToolbarActions
import ai.okou.android.chat.ConversationToolbarActionsButton
import ai.okou.android.chat.ConversationToolbarDestination
import ai.okou.android.chat.ConversationUiState as HistoryConversationUiState
import ai.okou.android.chat.HistoryInlineReference
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.LocalSendMotion
import ai.okou.android.chat.NewConversationWelcome
import ai.okou.android.chat.SendFlightOverlay
import ai.okou.android.chat.SendMotion
import ai.okou.android.chat.WorkspaceArtifactParser
import ai.okou.android.chat.WorkspaceExternalActions
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.allowsComputerLink
import ai.okou.android.chat.composerDestinationHeadroom
import ai.okou.android.chat.conversationAttachmentPickerAction
import ai.okou.android.chat.rememberChatModelPicker
import ai.okou.android.chat.rememberConversationInteraction
import ai.okou.android.chat.rememberConversationLinkHost
import ai.okou.android.chat.rememberConversationQueueCount
import ai.okou.android.chat.rememberWorkspaceComposerAttachmentPreviews
import ai.okou.android.chat.rememberWorkspaceComposerDestination
import ai.okou.android.chat.rememberWorkspaceComposerModelControls
import ai.okou.android.chat.rememberWorkspaceExternalActions
import ai.okou.android.chat.toConversationPresentation
import ai.okou.android.chat.toModelLabelMap
import ai.okou.android.chat.workspaceConversationUsageRows
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.browser.R as BrowserR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.foryou.ForYouDirectionMinHeight
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouScreen
import ai.okou.android.foryou.ForYouSubtitle
import ai.okou.android.foryou.forYouGround
import ai.okou.android.foryou.rememberForYouScene
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.workflows.ChatAutomationsPage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class WorkspaceDetailBarMetrics(
    val projectSubtitle: String?,
    val modelPicker: ChatModelPickerState?,
    val conversationTitleStyle: TextStyle,
    val appBarHeight: Dp,
    val compactForYouEditor: Boolean,
    val showHomeToolbar: Boolean,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun rememberWorkspaceDetailBarMetrics(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
): WorkspaceDetailBarMetrics {
    val models = state.models
    val target = state.target
    val thread = state.thread
    val listWidth = state.listWidth
    val projectsState = models.projectsState
    val awaitingProjectChildrenState = session.awaitingProjectChildrenState
    val projectId =
        when {
            session.createdId != null && session.provisionalChat != null ->
                session.provisionalChat.projectId
            session.selectedDestination != null -> session.selectedDestination.projectId
            else -> session.newChat?.projectId ?: thread?.projectId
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
    val actionableThread = session.actionableThread
    val conversationModel =
        if (models.chats != null && actionableThread != null) {
            val edits by
                remember(models.listState, actionableThread.id) {
                    derivedStateOf(structuralEqualityPolicy()) {
                        models.listState.value.conversationModelEdits(actionableThread.id)
                    }
                }
            ConversationModelControls(models.chats, actionableThread, edits)
        } else null
    val modelPicker =
        rememberChatModelPicker(
            models.defaultModel,
            conversationModel,
            session.newTarget,
            models.composerInput,
        )
    val baseConversationTitleStyle = MaterialTheme.typography.titleMedium
    // iOS Headline (17 semibold), the role of a bar's inline title.
    val conversationTitleStyle =
        remember(baseConversationTitleStyle) {
            baseConversationTitleStyle.copy(
                fontSize = 17.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.sp,
            )
        }
    val titleLineHeight =
        if (session.shareVisit == null && target != WorkspaceTarget.ForYou) {
            conversationTitleStyle.lineHeight
        } else {
            MaterialTheme.typography.titleLarge.lineHeight
        }
    val subtitleLineHeight = MaterialTheme.typography.bodySmall.lineHeight
    val appBarHeight =
        with(LocalDensity.current) {
            val textHeight =
                if (session.shareVisit == null && target == WorkspaceTarget.ForYou) {
                    titleLineHeight.toDp() + OkouSpace.two + subtitleLineHeight.toDp()
                } else if (session.shareVisit != null || projectSubtitle == null) {
                    titleLineHeight.toDp()
                } else {
                    titleLineHeight.toDp() + subtitleLineHeight.toDp()
                }
            maxOf(TopAppBarDefaults.TopAppBarExpandedHeight, textHeight + 16.dp)
        }
    val compactForYouEditor =
        if (state.forYouVisible && WindowInsets.isImeVisible) {
            val density = LocalDensity.current
            val safeInsets = WindowInsets.safeDrawing
            val forYouState = models.forYouState
            val windowHeightDp = state.windowHeightDp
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
        listWidth != null || !state.showingFind && state.codeVisit == null && !compactForYouEditor
    return WorkspaceDetailBarMetrics(
        projectSubtitle = projectSubtitle,
        modelPicker = modelPicker,
        conversationTitleStyle = conversationTitleStyle,
        appBarHeight = appBarHeight,
        compactForYouEditor = compactForYouEditor,
        showHomeToolbar = showHomeToolbar,
    )
}

@Stable
internal class WorkspaceQueueState(
    val openState: MutableState<Boolean>?,
    val restoreTriggerState: MutableState<Boolean>?,
    val position: LazyListState?,
    val trigger: FocusRequester,
    private val triggerFocusedState: MutableState<Boolean>,
    val countState: State<Int>?,
) {
    val open: Boolean
        get() = openState?.value == true

    val openedFromKeyboard: Boolean
        get() = restoreTriggerState?.value == true

    var triggerFocused: Boolean
        get() = triggerFocusedState.value
        set(value) {
            triggerFocusedState.value = value
        }

    fun dismiss() {
        openState?.value = false
    }
}

@Composable
internal fun rememberWorkspaceQueueState(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
): WorkspaceQueueState {
    // A resource visit owns its list position while its workflow is open.
    val canOpenQueue = session.controlThreadId != null && state.navigation.chatResourcesId == null
    val openState =
        if (canOpenQueue) key(session.controlThreadId) { rememberSavedBoolean() } else null
    val open = openState?.value == true
    // The queue can move a notice between windows without restarting its accessible timeout.
    WorkspaceFeedbackTimeout(session.conversationSnackbar)
    val position = if (open) key(session.controlThreadId) { rememberLazyListState() } else null
    val trigger = remember(session.controlThreadId) { FocusRequester() }
    val triggerFocusedState = remember(session.controlThreadId) { mutableStateOf(false) }
    val restoreTriggerState =
        if (canOpenQueue) key(session.controlThreadId) { rememberSavedBoolean() } else null
    val countState =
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
        if (session.conversationMissing) openState?.value = false
    }
    LaunchedEffect(state.chrome.composerOverlayDismiss) {
        if (state.chrome.composerOverlayDismiss > 0) {
            openState?.value = false
            restoreTriggerState?.value = false
        }
    }
    if (!open && restoreTriggerState?.value == true && (countState?.value ?: 0) == 0) {
        LaunchedEffect(restoreTriggerState) { restoreTriggerState.value = false }
    }
    return WorkspaceQueueState(
        openState = openState,
        restoreTriggerState = restoreTriggerState,
        position = position,
        trigger = trigger,
        triggerFocusedState = triggerFocusedState,
        countState = countState,
    )
}

internal data class WorkspaceDetailChromeSnapshot(
    val title: String,
    val projectSubtitle: String?,
    val queueCount: Int,
    val hasToolbarActions: Boolean,
)

private data class WorkspaceMainPageContext(
    val pageKey: Any,
    val currentMain: Boolean,
    val interaction: ConversationInteraction,
    val findMatch: Boolean,
    val chatTarget: WorkspaceTarget.Chat?,
    val pageThread: ConfirmedChat?,
    val pageDraft: ComposerTarget?,
    val confirmedTarget: ComposerTarget?,
    val composerTarget: ComposerTarget?,
    val hasComposer: Boolean,
    val pageShareVisit: ConversationShareVisit?,
    val pageReplyShare: ConversationShareVisit?,
    val pageShareChromeConversation: String?,
)

@Composable
internal fun detailTitle(
    target: WorkspaceTarget,
    thread: ConfirmedChat?,
    wideWelcome: Boolean,
): String =
    when (target) {
        WorkspaceTarget.List ->
            stringResource(if (wideWelcome) UiR.string.composer_new else UiR.string.app_name)
        WorkspaceTarget.ForYou -> stringResource(UiR.string.for_you)
        is WorkspaceTarget.Chat ->
            thread?.title?.takeIf { it.isNotBlank() } ?: stringResource(UiR.string.composer_new)
        is WorkspaceTarget.NewChat -> stringResource(UiR.string.composer_new)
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
internal fun WorkspaceDetailActionsHost(state: WorkspaceState, frame: WorkspaceFrameSnapshot) {
    val models = frame.models
    val session = frame.session
    val queue = frame.queue
    val chrome = state.chrome
    val platform = state.platform
    val actions = state.actions
    val actionableThread = session.actionableThread
    val browserTitle = stringResource(BrowserR.string.conversation_browser_session_title)
    val queueCount = queue.countState?.value ?: 0
    if (queueCount > 0) {
        val restoreTrigger = queue.restoreTriggerState
        LaunchedWhenInteractive(
            session.controlThreadId,
            queue.open,
            restoreTrigger?.value == true,
        ) {
            if (!queue.open && restoreTrigger?.value == true) {
                restoreTrigger.value = false
                queue.trigger.restoreFocusIfKeyboard(platform.returnInputMode)
            }
        }
        ConversationQueueButton(
            queueCount,
            onClick = {
                queue.restoreTriggerState?.value =
                    platform.returnInputMode.inputMode.isKeyboardFocus(queue.triggerFocused)
                queue.openState?.value = true
            },
            modifier =
                Modifier.focusRequester(queue.trigger).onFocusChanged {
                    queue.triggerFocused = it.isFocused
                },
        )
    }
    val manageThread = actionableThread.takeIf { models.chats != null }
    val toolbarActions = rememberWorkspaceConversationToolbarActions(models.listState, manageThread)
    val renameFocus =
        (models.namePresentation?.focusReturn as? WorkspaceRenameTarget.Chat)?.takeIf {
            it.fromConversation && it.id == session.visibleConversationId
        }
    val resourcesLabel = stringResource(ArtifactsR.string.chat_resources)
    val automationsLabel = stringResource(WorkflowsR.string.workflow_automations)
    ConversationToolbarActions(
        threadId = manageThread?.id,
        actionState = toolbarActions,
        onManage =
            manageThread?.let { selected ->
                {
                    models.namePresentation?.manageChat(
                        WorkspaceRenameTarget.Chat(selected.id, fromConversation = true),
                        restoreFocus = true,
                    )
                }
            },
        restoreManageFocusKey = renameFocus,
        onManageFocusRestored = { renameFocus?.let(actions::finishRenameFocus) },
        openResources =
            actionableThread
                ?.id
                ?.takeIf { models.chatArtifacts != null }
                ?.let { id ->
                    ConversationToolbarDestination(
                        label = resourcesLabel,
                        onClick = { actions.openResources(id) },
                    )
                },
        openAutomations =
            actionableThread
                ?.id
                ?.takeIf { models.workflows != null && models.chats != null }
                ?.let { id ->
                    ConversationToolbarDestination(
                        label = automationsLabel,
                        onClick = { actions.openResources(id, automations = true) },
                    )
                },
        openBrowser =
            actionableThread
                ?.id
                ?.takeIf { frame.workspaceReady }
                ?.let { id -> { actions.openConversationBrowser(id, browserTitle) } },
        actionsFocus = chrome.resourcesFocus,
        onFind = actionableThread?.let { selected -> { actions.openFind(selected) } },
        canShare = {
            frame.workspaceReady &&
                actionableThread?.id?.let { models.sharing?.canShare(it) } == true
        },
        onShare = actionableThread?.let { selected -> { actions.openShare(selected.id) } },
        dismissToken = chrome.composerOverlayDismiss,
    )
    LaunchedWhenInteractive(chrome.restoreConversationActionsThreadId, actionableThread?.id) {
        val targetThreadId =
            chrome.restoreConversationActionsThreadId ?: return@LaunchedWhenInteractive
        val currentThreadId = actionableThread?.id ?: return@LaunchedWhenInteractive
        chrome.restoreConversationActionsThreadId = null
        if (currentThreadId == targetThreadId) {
            chrome.resourcesFocus.restoreFocusIfKeyboard(platform.returnInputMode)
        }
    }
}

/** The bar's side inset; For You's is iOS `ForYouHeader`'s. */
private fun detailBarInset(conversation: Boolean, forYou: Boolean): Dp =
    when {
        conversation -> ConversationPageInset
        forYou -> OkouSpace.lg
        else -> OkouSpace.md
    }

/** The space between Back and the title; For You's is iOS `ForYouHeader`'s. */
private fun detailBarTitleGap(conversation: Boolean, forYou: Boolean): Dp =
    when {
        conversation -> OkouSpace.md
        forYou -> OkouSpace.ten
        else -> DetailTitleGap
    }

@Composable
internal fun WorkspaceDetailBarHost(
    transitionKey: Any,
    findMatch: Boolean,
    state: WorkspaceState,
    frame: WorkspaceFrameSnapshot,
) {
    val session = frame.session
    val detailBarMetrics = frame.detailBarMetrics
    val chrome = state.chrome
    val platform = state.platform
    val actions = state.actions
    val target = frame.target
    val shareVisit = session.shareVisit
    val showsBack =
        retainLivePageContent(
            LocalDestinationInteractive.current,
            frame.showWorkspaceBack || findMatch,
        )
    val previewBackLabel =
        retainLivePageContent(
            LocalDestinationInteractive.current,
            (frame.hub.artifactSource != null || frame.linkedFrom?.fromPreview == true) &&
                !findMatch,
        )
    ConversationShareChrome(
        session.shareChromeConversation,
        shareVisit != null,
        Alignment.TopStart,
        transitionKey = transitionKey,
    ) { sharing ->
        val visit = retainLivePageContent(shareVisit != null, shareVisit)
        val conversationTitle = !sharing && target != WorkspaceTarget.ForYou
        val showsForYou = !sharing && target == WorkspaceTarget.ForYou
        WorkspaceDetailTopBar(
            title =
                if (sharing)
                    stringResource(
                        ConversationR.string.conversation_share_selected,
                        visit?.state?.collectAsStateWithLifecycle()?.value?.selected?.size ?: 0,
                    )
                else detailTitle(target, frame.thread, session.wideWelcome),
            titleTransitionKey =
                transitionKey.takeUnless { sharing || target == WorkspaceTarget.ForYou },
            subtitle = {
                if (showsForYou) ForYouSubtitle()
                else if (!sharing)
                    detailBarMetrics.projectSubtitle?.let { ConversationProjectSubtitle(it) }
            },
            titleStyle =
                if (conversationTitle) detailBarMetrics.conversationTitleStyle
                else MaterialTheme.typography.titleLarge,
            onBack =
                if (sharing) {
                    { actions.finishShare(visit) }
                } else if (showsBack) {
                    {
                        platform.focus.clearFocus()
                        platform.keyboard?.hide()
                        actions.back(frame.backNavigation.backStep)
                    }
                } else null,
            backLabel =
                stringResource(
                    if (sharing) UiR.string.updates_close
                    else if (previewBackLabel) R.string.artifact_return_preview
                    else UiR.string.okou_back,
                ),
            backIcon = if (sharing) UiR.drawable.okou_ic_close else UiR.drawable.okou_ic_arrow_back,
            backModifier =
                if (sharing) Modifier.focusRequester(chrome.shareCloseFocus) else Modifier,
            horizontalInset = detailBarInset(conversationTitle, forYou = showsForYou),
            titleGap = detailBarTitleGap(conversationTitle, forYou = showsForYou),
            noBackTitleStartInset = if (frame.listWidth == 344) 40.dp else 32.dp,
            showDivider = sharing,
            floatingBack = !sharing,
            containerColor =
                if (sharing) MaterialTheme.colorScheme.background else Color.Transparent,
            windowInsets = PageBarInsets,
            actions =
                if (sharing) ({ if (visit != null) ConversationShareSelectAll(visit) })
                else ({ WorkspaceDetailActionsHost(state, frame) }),
        )
    }
    LaunchedWhenInteractive(shareVisit) {
        if (shareVisit != null && chrome.restoreShareFocus) {
            chrome.shareCloseFocus.restoreFocusIfKeyboard(platform.returnInputMode)
        }
    }
}

@Composable
internal fun WorkspaceConversationSubpageHost(
    page: WorkspaceDetailPage,
    interactive: Boolean,
    state: WorkspaceState,
    frame: WorkspaceFrameSnapshot,
    fullCodeReader:
        @Composable
        (ConversationHistoryModel, ConversationContent?, ConversationCodeVisit, Boolean) -> Unit,
) {
    val models = frame.models
    val session = frame.session
    val chrome = state.chrome
    val actions = state.actions
    val listWidth = frame.listWidth
    val detailBackAction = frame.backNavigation.detailBackAction
    when (page) {
        is WorkspaceDetailPage.FullCode -> {
            // Check live expandedCode so expanding full code hands off ownership on the same frame
            // the expanded overlay mounts fullCodeReader.
            if (!state.expandedCode) {
                fullCodeReader(
                    checkNotNull(models.history),
                    session.runPresentation(models.composerInput)?.presentation,
                    page.visit,
                    listWidth != null,
                )
            }
        }
        is WorkspaceDetailPage.InlineArtifact -> {
            val chatArtifacts = models.chatArtifacts ?: return
            val inlineArtifactStateKey = page.stateKey
            chrome.inlineArtifactPageState.Content(
                inlineArtifactStateKey,
                retain = { actions.retainInlineArtifactPage(inlineArtifactStateKey) },
            ) {
                val close = { actions.closeResources(returnToCard = true) }
                val allowSource =
                    retainLivePageContent(LocalDestinationInteractive.current, frame.thread != null)
                val inlineSource = actions::showArtifactSource.takeIf { allowSource }
                val inlineChatId =
                    frame.thread?.id?.takeIf { page.threadId == null || page.threadId == it }
                val canQuoteInline =
                    inlineChatId != null &&
                        !session.conversationMissing &&
                        session.shareVisit == null &&
                        session.replyShare == null &&
                        !isComposerDraftAttachmentPreview(
                            link = page.link,
                            visit = page.visit,
                            focusKey = frame.navigation.chatArtifactFocusKey,
                            parseArtifact = chatArtifacts::parseArtifact,
                        )
                val quoteHandler =
                    rememberChatArtifactQuoteHandler(
                        enabled = canQuoteInline,
                        chatId = inlineChatId,
                        composer = models.composer,
                        composerInput = models.composerInput,
                        parseArtifact = chatArtifacts::parseArtifact,
                        onQuoteAccepted = {
                            state.platform.cancelNotificationRouting()
                            actions.closeResources(returnToActions = false, returnToCard = false)
                        },
                    )
                val previewActions =
                    rememberArtifactPreviewActions(
                        threads = models.threadsState.value,
                        onSource = inlineSource,
                        chatReturn = chrome.chatDocumentReturn,
                        quoteHandler = quoteHandler,
                        forwardQuoteToDocumentOverlay = quoteHandler != null,
                    )
                if (page.visit != null) {
                    ChatArtifactSequence(
                        chatArtifacts,
                        page.visit,
                        listWidth != null,
                        close,
                        actions = previewActions,
                        handleSystemBack = detailBackAction == null,
                    )
                } else {
                    ChatArtifactLinkPreview(
                        chatArtifacts,
                        page.link,
                        listWidth != null,
                        onClose = close,
                        threadId = page.threadId,
                        actions = previewActions,
                        handleSystemBack = detailBackAction == null,
                    )
                }
            }
        }
        is WorkspaceDetailPage.DraftPreview -> {
            val composer = models.composer ?: return
            WorkspaceDraftPreviewPage(
                composer = composer,
                page = page,
                wide = listWidth != null,
                handleSystemBack = detailBackAction == null,
            )
        }
        is WorkspaceDetailPage.Resources -> {
            if (page.automations) {
                val workflows = models.workflows ?: return
                val id = page.threadId
                chrome.resourcesPageState.Content(
                    resourcesPageKey(id),
                    retain = { actions.retainResourcesPage(id) },
                ) {
                    ChatAutomationsPage(
                        model = workflows,
                        threadId = id,
                        timezone = models.workflowTimezone,
                        wide = listWidth != null,
                        enabled = frame.workspaceReady,
                        onClose = { actions.closeResources(returnToActions = true) },
                        onOpenRule = { workflowId, ruleId ->
                            actions.openWorkflows(
                                workflowId,
                                WorkflowTab.Automations,
                                "automation:$ruleId",
                            )
                        },
                        returnRow =
                            chrome.linkFocusKey?.removePrefix("automation:").takeIf { interactive },
                        onFocusRestored = { chrome.linkFocusKey = null },
                        handleRootBack = detailBackAction == null,
                    )
                }
                return
            }
            val chatArtifacts = models.chatArtifacts ?: return
            val history = models.authorizedHistory ?: return
            val resourcesId = page.threadId
            val resourcesHistory by
                remember(history, resourcesId) { history.observe(resourcesId) }
                    .collectAsStateWithLifecycle()
            if (LocalDestinationInteractive.current) {
                LifecycleResumeEffect(history, resourcesId) {
                    history.invalidate(resourcesId)
                    onPauseOrDispose {}
                }
            }
            val threads = models.threadsState.value
            val availableChats =
                remember(threads) {
                    threads.filter { it.hidden != true }.associate { it.id to it.title }
                }
            val resourcesChatId = threads.visibleChat(resourcesId)?.id
            val quoteHandler =
                rememberChatArtifactQuoteHandler(
                    enabled =
                        resourcesChatId != null &&
                            resourcesHistory.phase != HistoryPhase.Missing &&
                            session.shareVisit == null &&
                            session.replyShare == null,
                    chatId = resourcesChatId,
                    composer = models.composer,
                    composerInput = models.composerInput,
                    parseArtifact = chatArtifacts::parseArtifact,
                    onQuoteAccepted = {
                        state.platform.cancelNotificationRouting()
                        actions.closeResources(returnToActions = false, returnToCard = false)
                    },
                )
            chrome.resourcesPageState.Content(
                resourcesPageKey(resourcesId),
                retain = { actions.retainResourcesPage(resourcesId) },
            ) {
                val currentHistory =
                    resourcesHistory.takeIf {
                        it.thread?.id == resourcesId || it.phase == HistoryPhase.Missing
                    } ?: HistoryConversationUiState()
                ChatResourcesScreen(
                    chatArtifacts,
                    resourcesId,
                    listWidth != null,
                    onClose = { actions.closeResources(returnToActions = true) },
                    history =
                        currentHistory.resourceHistory(
                            onOpenWorkflow =
                                if (models.workflows != null) {
                                    { id, key ->
                                        actions.openWorkflows(id, WorkflowTab.Automations, key)
                                    }
                                } else null,
                        ),
                    resourceFocusKey = chrome.linkFocusKey.takeIf { interactive },
                    availableRelatedChats = availableChats,
                    actions =
                        rememberArtifactPreviewActions(
                            threads = threads,
                            onSource = actions::showArtifactSource,
                            chatReturn = chrome.chatDocumentReturn,
                            quoteHandler = quoteHandler,
                            forwardQuoteToDocumentOverlay = quoteHandler != null,
                        ),
                    onResourceFocusTaken = { chrome.linkFocusKey = null },
                    onOpenLink = { link, key ->
                        actions.openMessageLink(link, ConversationLinkSource(key, null))
                    },
                    handleRootBack = detailBackAction == null,
                    retainedPreviewVisit = page.retainedPreviewVisit,
                )
            }
        }
        is WorkspaceDetailPage.Find -> {
            val visit = page.visit
            Box(Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background)) {
                ConversationFind(
                    visit,
                    htmlPreviewEnabled = models.htmlPreviewEnabled,
                    chatFormsEnabled = models.chatFormsEnabled,
                    artifactParser = WorkspaceArtifactParser,
                    externalActions = WorkspaceExternalActions(),
                    history =
                        retainLivePageContent(
                            interactive,
                            session.findHistory?.value?.takeIf { it.thread?.id == visit.threadId },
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
    route: WorkspaceDetailRoute,
    page: WorkspaceDetailPage.Main,
    state: WorkspaceState,
    frame: WorkspaceFrameSnapshot,
) {
    val models = frame.models
    val session = frame.session
    val detailBarMetrics = frame.detailBarMetrics
    val queue = frame.queue
    val chrome = state.chrome
    val target = frame.target
    val listWidth = frame.listWidth
    val currentMain = page.target == target
    val chatTarget = page.target as? WorkspaceTarget.Chat
    val pageThread =
        if (currentMain) session.actionableThread
        else chatTarget?.let { models.threadsState.value.visibleChat(it.id) }
    val pageDraft = resolveDraftTarget(page.target, listWidth != null, models.composer != null)
    val pageShareVisit = session.shareVisit.takeIf { currentMain }
    val pageReplyShare = session.replyShare.takeIf { currentMain }
    val pageShareChromeConversation =
        retainLivePageContent(currentMain, session.shareChromeConversation)
    val pageConversationTitle = page.target != WorkspaceTarget.ForYou
    val underlayBack =
        if (!currentMain) {
            resolveUnderlayMainBackState(
                pageTarget = page.target,
                currentTarget = target,
                wide = listWidth != null,
                recoveryNewChatOrigin = frame.recoveryNewChatOrigin,
                linkReturns = frame.linkReturns,
                chatFromWorkflows = frame.chatFromWorkflows,
            )
        } else null
    val pageShowsBack =
        retainLivePageContent(
            currentMain,
            if (currentMain) frame.showWorkspaceBack || page.findMatch
            else underlayBack?.showsBack == true,
        )
    val pageBackLabel =
        retainLivePageContent(
            currentMain,
            if (currentMain) {
                if (
                    (frame.hub.artifactSource != null || frame.linkedFrom?.fromPreview == true) &&
                        !page.findMatch
                )
                    R.string.artifact_return_preview
                else UiR.string.okou_back
            } else if (underlayBack?.usePreviewBackLabel == true) R.string.artifact_return_preview
            else UiR.string.okou_back,
        )
    val liveBarActive = currentMain && session.shareVisit == null
    val liveChrome =
        if (currentMain) {
            WorkspaceDetailChromeSnapshot(
                title = detailTitle(target, frame.thread, session.wideWelcome),
                projectSubtitle = detailBarMetrics.projectSubtitle.takeIf { liveBarActive },
                queueCount = if (liveBarActive) queue.countState?.value ?: 0 else 0,
                hasToolbarActions = liveBarActive && session.actionableThread != null,
            )
        } else null
    val retainedLiveChrome = retainLivePageContent(currentMain, liveChrome)
    val pageChrome =
        liveChrome
            ?: retainedLiveChrome
            ?: rememberUnderlayChromeSnapshot(
                pageTarget = page.target,
                pageThread = pageThread,
                frame = frame,
            )
    // For You's page and its bar are drawn on one ground and move on one progress.
    val forYouScene =
        if (page.target == WorkspaceTarget.ForYou) rememberForYouScene(models.forYouState) else null
    val showsBar =
        (page.target != WorkspaceTarget.List || session.wideWelcome) &&
            !(page.target == WorkspaceTarget.ForYou && detailBarMetrics.compactForYouEditor)
    val safeInsets = WindowInsets.safeDrawing
    val bar: @Composable () -> Unit = {
        if (showsBar) {
            if (currentMain) {
                WorkspaceDetailBarHost(route.key, page.findMatch, state, frame)
            } else {
                WorkspaceDetailTopBar(
                    title = pageChrome.title,
                    subtitle = {
                        if (forYouScene != null) ForYouSubtitle()
                        else pageChrome.projectSubtitle?.let { ConversationProjectSubtitle(it) }
                    },
                    titleStyle =
                        if (pageConversationTitle) detailBarMetrics.conversationTitleStyle
                        else MaterialTheme.typography.titleLarge,
                    onBack =
                        if (pageShowsBack) ({ state.actions.back(frame.backNavigation.backStep) })
                        else null,
                    backLabel = stringResource(pageBackLabel),
                    horizontalInset =
                        detailBarInset(pageConversationTitle, forYou = forYouScene != null),
                    titleGap =
                        detailBarTitleGap(pageConversationTitle, forYou = forYouScene != null),
                    noBackTitleStartInset = if (listWidth == 344) 40.dp else 32.dp,
                    containerColor = Color.Transparent,
                    windowInsets = PageBarInsets,
                    floatingBack = true,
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
    }
    if (forYouScene != null) {
        Column(
            Modifier.fillMaxSize().forYouGround(forYouScene),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            bar()
            Column(
                // The bar floats over the page, which runs on behind it.
                Modifier.zIndex(-1f)
                    .fillMaxWidth()
                    .weight(1f)
                    .then( // The bar's own color already fills the status bar.
                        if (showsBar)
                            Modifier.consumeWindowInsets(safeInsets.only(WindowInsetsSides.Top))
                        else Modifier,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val resumed by rememberUpdatedState(rememberDestinationResumed())
                val isCurrentDestination = {
                    resumed && currentMain && !queue.open && state.isInputVisible(page.target)
                }
                val forYou = models.forYou
                val forYouState = models.forYouState
                val composer = models.composer
                if (forYou != null && forYouState != null) {
                    ForYouScreen(
                        forYou,
                        forYouState,
                        chrome.forYouPositions,
                        editorState = chrome.forYouEditorState,
                        wide = listWidth != null,
                        compactEditor = detailBarMetrics.compactForYouEditor,
                        scene = forYouScene,
                        hasDirectionInput = { cardId ->
                            composer?.hasDirectionInput(cardId) == true
                        },
                        isCurrentDestination = isCurrentDestination,
                        attemptedOption = { cardId ->
                            models.composerInput
                                ?.value
                                ?.entry(ComposerTarget(suggestionId = cardId))
                                ?.suggestionOption
                        },
                    ) { direction, open, inset, modifier, snackbar, feedback, onVoiceBusy ->
                        if (composer != null) {
                            WorkspaceForYouEditor(
                                model = forYou,
                                busy = forYouState.value.busy,
                                isCurrentDestination = isCurrentDestination,
                                composer = composer,
                                attachmentPicker = frame.attachmentPicker,
                                direction = direction,
                                open = open,
                                inset = inset,
                                onVoiceBusy = onVoiceBusy,
                                modifier = modifier,
                                snackbar = snackbar,
                                onOptionsFeedbackInOverlay = feedback,
                                compact = detailBarMetrics.compactForYouEditor,
                                workflowOverlay = chrome.workflowOverlay,
                                appBarHeight =
                                    if (detailBarMetrics.compactForYouEditor) 0.dp
                                    else detailBarMetrics.appBarHeight,
                                openUploadedAttachment = frame.openComposerAttachment,
                                attachmentImages = models.chatArtifacts?.inlineImages,
                            )
                        }
                    }
                }
            }
        }
        return
    }
    bar()
    val titleHeight =
        with(LocalDensity.current) {
            detailBarMetrics.conversationTitleStyle.lineHeight.toDp() +
                if (pageChrome.projectSubtitle == null) 0.dp
                else MaterialTheme.typography.bodySmall.lineHeight.toDp()
        }
    Column(
        // The bar floats over the page, which runs on behind it.
        Modifier.zIndex(-1f)
            .fillMaxWidth()
            .weight(1f)
            .then( // The bar's own color already fills the status bar.
                if (showsBar) Modifier.consumeWindowInsets(safeInsets.only(WindowInsetsSides.Top))
                else Modifier,
            )
            .windowInsetsPadding(safeInsets),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val resumed by rememberUpdatedState(rememberDestinationResumed())
        val isCurrentDestination = {
            resumed && currentMain && !queue.open && state.isInputVisible(page.target)
        }
        val confirmedTarget = pageThread?.let {
            ComposerTarget(threadId = it.id, projectId = it.projectId)
        }
        val composerTarget =
            pageDraft
                ?: confirmedTarget
                ?: chatTarget
                    ?.takeIf {
                        currentMain && session.awaitingCreatedChat && !session.conversationMissing
                    }
                    ?.let { ComposerTarget(threadId = it.id) }
        val hasComposer =
            composerTarget != null &&
                models.composer != null &&
                (pageDraft != null || session.pendingNewChat == null)
        val pageContext =
            WorkspaceMainPageContext(
                pageKey = route.key,
                currentMain = currentMain,
                interaction =
                    rememberConversationInteraction(
                        chatTarget?.id ?: session.provisionalId.takeIf { currentMain },
                        frame.deepLinkEpoch,
                        models.history?.responseFeedback,
                        isCurrentDestination,
                    ),
                findMatch = page.findMatch,
                chatTarget = chatTarget,
                pageThread = pageThread,
                pageDraft = pageDraft,
                confirmedTarget = confirmedTarget,
                composerTarget = composerTarget,
                hasComposer = hasComposer,
                pageShareVisit = pageShareVisit,
                pageReplyShare = pageReplyShare,
                pageShareChromeConversation = pageShareChromeConversation,
            )
        var followup by
            remember(pageContext.interaction, models.composer, confirmedTarget) {
                mutableStateOf<String?>(null)
            }
        val sendMotion = remember { SendMotion() }
        val composerHost =
            remember(pageContext.interaction, models.composer) {
                WorkspaceConversationComposerHost(models.composer)
            }
        CompositionLocalProvider(
            LocalSendMotion provides sendMotion.takeUnless { rememberReducedMotion() },
        ) {
            WorkspaceConversationTranscriptHost(
                state = state,
                frame = frame,
                pageContext = pageContext,
                composerHost = composerHost,
                onFollowup = { if (composerHost.canActOnEditor()) followup = it },
                titleHeight = titleHeight.takeIf { showsBar },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            if (pageReplyShare != null) {
                ConversationShareSheet(
                    pageReplyShare,
                    models.workspaceName,
                    chatFormsEnabled = models.chatFormsEnabled,
                    artifactParser = WorkspaceArtifactParser,
                    onDone = { state.actions.finishShare(pageReplyShare) },
                )
            }
            val runControlModel = session.runControlModel
            val runHistory = session.runHistory
            val stopThreadId = confirmedTarget?.threadId
            if (runControlModel != null && runHistory != null && stopThreadId != null)
                ConversationStopNotice(
                    runControlModel,
                    runHistory,
                    stopThreadId,
                    Modifier.align(Alignment.CenterHorizontally),
                )
            WorkspaceConversationBottomBar(
                state = state,
                frame = frame,
                pageContext = pageContext,
                composerHost = composerHost,
                followup = followup,
                onFollowupInserted = { followup = null },
            )
        }
        SendFlightOverlay(sendMotion)
    }
}

@Composable
private fun rememberUnderlayChromeSnapshot(
    pageTarget: WorkspaceTarget,
    pageThread: ConfirmedChat?,
    frame: WorkspaceFrameSnapshot,
): WorkspaceDetailChromeSnapshot {
    val models = frame.models
    val session = frame.session
    val underlayProjectId =
        (pageTarget as? WorkspaceTarget.NewChat)?.projectId ?: pageThread?.projectId
    val underlayProjectSubtitle = underlayProjectId?.let { id ->
        models.projectsState.value.firstOrNull { it.id == id }?.name
            ?: session.awaitingProjectChildrenState.value[id]?.name
    }
    val underlayQueueCount =
        if (session.runControlModel != null && session.runHistory != null && pageThread != null) {
            rememberConversationQueueCount(
                    session.runControlModel,
                    session.runHistory,
                    pageThread.id,
                )
                .value
        } else 0
    return WorkspaceDetailChromeSnapshot(
        title = detailTitle(pageTarget, pageThread, session.wideWelcome),
        projectSubtitle = underlayProjectSubtitle,
        queueCount = underlayQueueCount,
        hasToolbarActions = pageThread != null,
    )
}

@Composable
private fun WorkspaceConversationTranscriptHost(
    state: WorkspaceState,
    frame: WorkspaceFrameSnapshot,
    pageContext: WorkspaceMainPageContext,
    composerHost: WorkspaceConversationComposerHost,
    onFollowup: (String) -> Unit,
    titleHeight: Dp?,
    modifier: Modifier = Modifier,
) {
    val models = frame.models
    val session = frame.session
    val queue = frame.queue
    val chrome = state.chrome
    val actions = state.actions
    val currentMain = pageContext.currentMain
    val chatTarget = pageContext.chatTarget
    val pageThread = pageContext.pageThread
    val pageDraft = pageContext.pageDraft
    val confirmedTarget = pageContext.confirmedTarget
    val hasComposer = pageContext.hasComposer
    Box(modifier) {
        // Keep the transcript mounted when the list confirms a first send.
        val threadId = pageContext.interaction.threadId
        val destinationClearance =
            composerDestinationHeadroom(interactive = true) - ChatComposerTopInset
        val newChatFeedback =
            session.conversationSnackbar.takeIf {
                currentMain &&
                    session.firstSendFeedbackTarget != null &&
                    !chrome.conversationFeedbackInOptions
            }
        if (threadId != null) {
            chrome.conversations.Content(threadId) {
                val workflowAccess =
                    models.workflows
                        .takeIf { chatTarget != null }
                        ?.state
                        ?.collectAsStateWithLifecycle()
                val canOpenWorkflow by
                    remember(workflowAccess) {
                        derivedStateOf(structuralEqualityPolicy()) {
                            workflowAccess?.value.allowsTriggerLinks
                        }
                    }
                val notificationPosition =
                    frame.linkPosition?.takeIf {
                        currentMain &&
                            chatTarget != null &&
                            frame.linkedFrom == null &&
                            frame.hub.artifactSource == null &&
                            it.destination?.isRun == true
                    }
                val history = checkNotNull(models.history)
                val directory = models.computers?.uiState?.collectAsStateWithLifecycle()
                val sharing = models.sharing
                val hasArtifactActions = chatTarget == null || pageThread != null
                val chatArtifacts = models.chatArtifacts
                val chatArtifactFocusKey = frame.navigation.chatArtifactFocusKey
                val artifactActions =
                    remember(
                        hasArtifactActions,
                        models.mediaGalleryEnabled,
                        chatArtifacts,
                        threadId,
                        chatArtifactFocusKey,
                        actions,
                    ) {
                        if (hasArtifactActions) {
                            chatArtifacts?.let { model ->
                                ChatArtifactActions(
                                    open = { link, key -> actions.openChatArtifact(link, key) },
                                    restoreKey = chatArtifactFocusKey,
                                    restored = actions::clearChatArtifactFocus,
                                    images = model.inlineImages,
                                    mediaGalleryEnabled = models.mediaGalleryEnabled,
                                    threadId = threadId,
                                    openPreview = { visit, key ->
                                        actions.openChatArtifact(visit.initialLink, key, visit)
                                    },
                                )
                            }
                        } else null
                    }
                val composer = models.composer
                val canForkReply =
                    retainLivePageContent(
                        currentMain,
                        session.forkReady &&
                            hasComposer &&
                            chatTarget != null &&
                            pageThread?.id == threadId,
                    )
                val canQuoteDraft by
                    remember(models.composerInput, confirmedTarget) {
                        derivedStateOf(structuralEqualityPolicy()) {
                            confirmedTarget != null &&
                                models.composerInput?.value?.canAddFeedback(confirmedTarget) == true
                        }
                    }
                val composerDraftKey by
                    remember(models.composerInput, confirmedTarget) {
                        derivedStateOf(structuralEqualityPolicy()) {
                            val input = models.composerInput?.value
                            if (confirmedTarget != null && input?.journal != null) {
                                input.draftKey(confirmedTarget)
                            } else {
                                null
                            }
                        }
                    }
                val attachmentPickerSharing =
                    pageContext.pageShareVisit != null || pageContext.pageReplyShare != null
                val attachmentPicker = frame.attachmentPicker
                val onPickAttachment =
                    remember(
                        hasComposer,
                        confirmedTarget,
                        composerDraftKey,
                        attachmentPickerSharing,
                        attachmentPicker,
                        attachmentPicker?.active,
                        state,
                        composerHost,
                    ) {
                        conversationAttachmentPickerAction(
                                hasComposer = hasComposer,
                                confirmedTarget = confirmedTarget,
                                draftKey = composerDraftKey,
                                sharing = attachmentPickerSharing,
                                attachmentPicker = attachmentPicker,
                                onLaunch = { state.platform.cancelNotificationRouting() },
                            )
                            ?.let { launch ->
                                {
                                    if (composerHost.canActOnEditor()) launch()
                                }
                            }
                    }
                val controls =
                    if (currentMain) session.runPresentation(models.composerInput) else null
                val historyAvailable =
                    if (chatTarget == null) session.provisionalChat != null
                    else if (currentMain) !session.awaitingCreatedChat else pageThread != null
                val artifacts =
                    remember(artifactActions) { artifactActions?.toConversationPresentation() }
                val modelOptions =
                    models.defaultModel?.state?.collectAsStateWithLifecycle()?.value?.options
                val modelLabels = remember(modelOptions) { modelOptions.toModelLabelMap() }
                val externalActions =
                    rememberWorkspaceExternalActions(
                        remoteAccessVerified = frame.workspaceReady,
                        allowTriggers = hasComposer && confirmedTarget != null,
                    )
                val externalLinks =
                    rememberConversationLinkHost(
                        threadId = threadId,
                        historyAvailable = historyAvailable,
                        overlayDismissEpoch = frame.deepLinkEpoch,
                        onQuoteSelection =
                            if (
                                hasComposer &&
                                    composer != null &&
                                    confirmedTarget != null &&
                                    pageContext.pageShareVisit == null &&
                                    pageContext.pageReplyShare == null &&
                                    canQuoteDraft
                            ) {
                                { selection ->
                                    composer.addFeedback(confirmedTarget, selection).also {
                                        if (it) state.platform.cancelNotificationRouting()
                                    }
                                }
                            } else null,
                    )
                val threadState =
                    rememberWorkspaceConversationThreadState(models.listState, threadId)
                ConversationRoute(
                    history,
                    threadId,
                    threadState,
                    Modifier.fillMaxSize(),
                    visible = LocalDestinationInteractive.current,
                    localMessages =
                        if (controls == null)
                            rememberConversationPreviews(models.composerInput, threadId)
                        else emptyList(),
                    interaction = pageContext.interaction,
                    onRetryRejectedSend =
                        composer?.let {
                            { eventId -> composerHost.retryRejectedSend(threadId, eventId) }
                        },
                    historyAvailable = historyAvailable,
                    controls = controls,
                    runControlHost = composerHost,
                    workflowOpen = chrome.workflowOverlay.open,
                    feedback =
                        session.conversationSnackbar.takeIf {
                            session.visibleConversationId == threadId &&
                                !chrome.conversationFeedbackInOptions
                        },
                    feedbackBottomPadding =
                        if (hasComposer && chatTarget != null) 8.dp - ChatComposerTopInset
                        else 8.dp,
                    restorePaneFocus = { chrome.resourcesFocus.requestFocus() },
                    queueOpen = currentMain && queue.open,
                    queueOpenedFromKeyboard = queue.openedFromKeyboard,
                    queuePosition = queue.position,
                    dismissQueue = queue::dismiss,
                    overlayDismissEpoch = frame.deepLinkEpoch,
                    titleHeight = titleHeight,
                    underComposer = hasComposer && pageContext.pageShareVisit == null,
                    codeReading = frame.codeReading.takeIf { chatTarget != null },
                    readVisit = session.conversationReadVisit.takeIf { currentMain },
                    modelLabels = modelLabels,
                    actionOrgId = models.actionOrgId,
                    actionUserId = models.actionUserId,
                    shareVisit = pageContext.pageShareVisit,
                    onShareReply =
                        if (
                            chatTarget != null && frame.workspaceReady && sharing?.available == true
                        ) {
                            { replyId ->
                                sharing.open(threadId, replyId).also { opened ->
                                    if (opened) state.platform.cancelNotificationRouting()
                                }
                            }
                        } else null,
                    shareReplyId = pageContext.pageReplyShare?.replyId,
                    forkReplyId =
                        composer?.replyFork?.fork?.eventId.takeIf {
                            currentMain && chatTarget != null
                        },
                    onForkReply =
                        if (canForkReply) {
                            { output, selection ->
                                composerHost.canActOnEditor() &&
                                    actions.openFork(
                                        threadId,
                                        output,
                                        selection?.toComposerFeedbackSelection(),
                                    )
                            }
                        } else null,
                    onQuoteSelection =
                        if (
                            hasComposer &&
                                composer != null &&
                                confirmedTarget != null &&
                                pageContext.pageShareVisit == null &&
                                pageContext.pageReplyShare == null &&
                                canQuoteDraft
                        ) {
                            { selection ->
                                composerHost.quoteSelection(confirmedTarget, selection).also {
                                    if (it) state.platform.cancelNotificationRouting()
                                }
                            }
                        } else null,
                    remoteAccessVerified = frame.workspaceReady,
                    debugRunLinksEnabled = models.debugRunLinksEnabled,
                    htmlPreviewEnabled = models.htmlPreviewEnabled,
                    chatFormsEnabled = models.chatFormsEnabled,
                    onFollowup = if (hasComposer && confirmedTarget != null) onFollowup else null,
                    onPickAttachment = onPickAttachment,
                    artifacts = artifacts,
                    externalActions = externalActions,
                    externalLinks = externalLinks,
                    formatUsageRows = { usage -> workspaceConversationUsageRows(usage) },
                    findTarget =
                        if (pageContext.findMatch) {
                            retainLivePageContent(
                                LocalDestinationInteractive.current,
                                frame.findVisit?.target,
                            )
                        } else {
                            null
                        },
                    linkPosition = frame.linkPosition.takeIf { currentMain && chatTarget != null },
                    onLink =
                        if (chatTarget != null) {
                            { link, source -> actions.openMessageLink(link, source) }
                        } else null,
                    onBrowserUnavailable = actions::reportBrowserUnavailable,
                    canOpenUserReference = { item ->
                        state.workspaceReady &&
                            state.models.authorizedHistory === history &&
                            when (item) {
                                is HistoryInlineReference.Project ->
                                    models.projectsState.value.any {
                                        it.id.equals(item.projectId, ignoreCase = true)
                                    }
                                is HistoryInlineReference.Computer ->
                                    directory?.value?.allowsComputerLink(item.deviceId) == true
                                else -> true
                            }
                    },
                    onCopyFeedback = { chrome.copyFeedback.report(threadId, it) },
                    canOpenTriggerLink = { link ->
                        link !in chrome.unavailableTriggerLinks &&
                            when (link) {
                                is ConversationLink.Chat ->
                                    models.threadsState.value.visibleChat(link.threadId) != null
                                is ConversationLink.Workflow -> canOpenWorkflow
                                is ConversationLink.Mail,
                                is ConversationLink.Web -> true
                            }
                    },
                    linkFocusKey = chrome.linkFocusKey.takeIf { currentMain && chatTarget != null },
                    onLinkFocusRestored = { chrome.linkFocusKey = null },
                    onLinkUnavailable =
                        if (chatTarget == null) null
                        else
                            frame.linkedFrom
                                ?.takeIf { currentMain }
                                ?.let { source ->
                                    { confirmed ->
                                        actions.returnFromUnavailableLink(source, confirmed)
                                    }
                                }
                                ?: frame.hub.artifactSource
                                    ?.takeIf { currentMain }
                                    ?.let { sourceId ->
                                        { _ -> actions.returnFromUnavailableDocumentLink(sourceId) }
                                    },
                    onNotificationRunUnavailable =
                        notificationPosition?.let { position ->
                            {
                                actions.reportNotificationRunUnavailable(
                                    chatTarget = chatTarget,
                                    position = position,
                                    threadId = threadId,
                                )
                            }
                        },
                    searchMessageAnchor =
                        frame.searchMessageAnchor.takeIf { currentMain && chatTarget != null },
                    onSearchMessageResolved = { anchor, found ->
                        actions.resolveSearchMessage(
                            chatTarget = chatTarget,
                            anchor = anchor,
                            found = found,
                            threadId = threadId,
                        )
                    },
                ) { failure ->
                    val recovery = models.recovery
                    val input = models.composerInput
                    if (recovery != null && input != null && confirmedTarget != null) {
                        val savingModelState =
                            remember(models.listState, confirmedTarget.threadId) {
                                derivedStateOf(structuralEqualityPolicy()) {
                                    confirmedTarget.threadId?.let { id ->
                                        models.listState.value.hasPendingModelSwitch(id)
                                    } == true
                                }
                            }
                        AssistantRecoveryPanel(
                            recovery,
                            input,
                            composerHost,
                            confirmedTarget,
                            failure = failure,
                            restoreOpenModelAccountsFocus =
                                if (chrome.restoreModelAccountsFailureId == failure.id) {
                                    { chrome.restoreModelAccountsFailureId = null }
                                } else null,
                            onOpenModelAccounts = { actions.openModelAccountsRecovery(failure.id) },
                            onOpenClaude = {
                                actions.openConversationWebLink(
                                    "https://claude.ai",
                                    confirmedTarget.threadId,
                                )
                            },
                            onOpenCredits = actions::openCreditsRecovery,
                            onNewChat = { actions.openRecoveryNewChat(confirmedTarget.projectId) },
                            savingModelState = savingModelState,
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
                    .then(
                        if (session.wideWelcome) Modifier.testTag("workspace_new_chat")
                        else Modifier,
                    )
            NewConversationWelcome(
                welcome.padding(bottom = destinationClearance),
                firstName = LocalWorkspaceAccount.current?.firstName,
            )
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
    state: WorkspaceState,
    frame: WorkspaceFrameSnapshot,
    pageContext: WorkspaceMainPageContext,
    composerHost: WorkspaceConversationComposerHost,
    followup: String?,
    onFollowupInserted: () -> Unit,
) {
    val models = frame.models
    val session = frame.session
    val detailBarMetrics = frame.detailBarMetrics
    val chrome = state.chrome
    val actions = state.actions
    val composer = models.composer
    val currentMain = pageContext.currentMain
    val chatTarget = pageContext.chatTarget
    val pageDraft = pageContext.pageDraft
    val confirmedTarget = pageContext.confirmedTarget
    val composerTarget = pageContext.composerTarget
    val pageShareVisit = pageContext.pageShareVisit
    ConversationShareChrome(
        pageContext.pageShareChromeConversation,
        pageShareVisit != null,
        Alignment.BottomCenter,
        transitionKey = pageContext.pageKey,
    ) { sharing ->
        if (sharing) {
            val visit = retainLivePageContent(pageShareVisit != null, pageShareVisit)
            if (visit != null) {
                ConversationShareActions(
                    visit,
                    models.workspaceName,
                    chatFormsEnabled = models.chatFormsEnabled,
                    artifactParser = WorkspaceArtifactParser,
                    onDone = { actions.finishShare(visit) },
                )
            }
        } else if (pageContext.hasComposer && composer != null && composerTarget != null) {
            val composerId = chatTarget?.id ?: composerTarget.key
            chrome.conversations.ComposerContent(composerId) {
                val modelControls =
                    rememberWorkspaceComposerModelControls(
                        defaultModel =
                            models.defaultModel.takeIf {
                                pageDraft != null || confirmedTarget != null
                            },
                        modelPicker = detailBarMetrics.modelPicker.takeIf { currentMain },
                        composer = composer,
                        target = composerTarget,
                    )
                val attachmentPreviews =
                    rememberWorkspaceComposerAttachmentPreviews(
                        model = composer,
                        target = composerTarget,
                        threadId = composerTarget.threadId.orEmpty(),
                        inlineImages = models.chatArtifacts?.inlineImages,
                        openUploadedAttachment = frame.openComposerAttachment,
                        hostDraftPreviewInRoute = true,
                    )
                val destinationPicker =
                    if (pageDraft != null) {
                        rememberWorkspaceComposerDestination(
                            targetKey = composerTarget.key,
                            projects = models.projectsState,
                        )
                    } else null
                ChatComposerField(
                    composer,
                    composerTarget,
                    // The transcript runs on behind the composer, which keeps its own touches.
                    modifier =
                        Modifier.widthIn(max = ConversationContentMaxWidth).pointerInput(Unit) {},
                    followup = followup,
                    onFollowupInserted = onFollowupInserted,
                    conversationHost = composerHost,
                    isCurrentDestination = pageContext.interaction::canAct,
                    beforeSend = {
                        if (session.wideWelcome) {
                            actions.startNewChat(null, resetDestination = false)
                        }
                    },
                    sendAvailable =
                        frame.workspaceReady && (pageDraft != null || confirmedTarget != null),
                    workspacePreparing = !frame.workspaceReady,
                    modelControls = modelControls,
                    conversationSnackbar =
                        session.conversationSnackbar.takeIf {
                            currentMain &&
                                (session.firstSendFeedbackTarget != null ||
                                    session.visibleConversationId != null &&
                                        session.visibleConversationId ==
                                            (chatTarget?.id ?: session.provisionalId))
                        },
                    onOptionsFeedbackInOverlay = { chrome.conversationFeedbackInOptions = it },
                    attachmentPicker = frame.attachmentPicker,
                    attachmentPreviews = attachmentPreviews,
                    workflowOverlay = chrome.workflowOverlay,
                    appBarHeight = detailBarMetrics.appBarHeight,
                    destinationPicker = destinationPicker,
                    dismissOverlaysToken = chrome.composerOverlayDismiss,
                    dismissChatOptions =
                        currentMain && composerTarget.key in frame.dismissedComposerOptions,
                    onChatOptionsDismissed = {
                        state.dismissedComposerOptions -= composerTarget.key
                    },
                    editorKey = Unit,
                    pendingEntry =
                        frame.pendingComposerEntry.takeIf {
                            currentMain && pageDraft != null && pageDraft.projectId == null
                        },
                    onPendingEntryHandled = { id ->
                        if (state.pendingComposerEntry?.id == id) {
                            state.pendingComposerEntry = null
                        }
                    },
                )
            }
        }
    }
}
