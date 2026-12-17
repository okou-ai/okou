package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatRenameEditor
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationCardOverlayHost
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationContent
import ai.okou.android.chat.ConversationForkHost
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.ConversationRunControls
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.LocalConversationMermaidRenderer
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.chat.LocalVoicePlayback
import ai.okou.android.chat.MarkdownHtmlPreviewHost
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.VoicePlayback
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.deleteWorkspaceProject
import ai.okou.android.chat.startChatWebView
import ai.okou.android.connectors.ChatConnectorOptions
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.OpenSourceLicenseDetail
import ai.okou.android.settings.OpenSourceLicensesList
import ai.okou.android.settings.OpenSourceLicensesReadStatus
import ai.okou.android.settings.OpenSourceLicensesVisit
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import android.content.Context
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun settingsTitle(destination: SettingsDestination, licenseName: String?): String =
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
        SettingsDestination.BuiltInTools -> stringResource(SettingsR.string.settings_built_in_tools)
        SettingsDestination.DeveloperOptions ->
            stringResource(SettingsR.string.settings_developer_options)
        SettingsDestination.FeatureSwitches ->
            stringResource(SettingsR.string.settings_feature_switches)
        SettingsDestination.OpenSourceLicenses ->
            stringResource(SettingsR.string.settings_open_source_licenses)
        SettingsDestination.OpenSourceLicenseDetail ->
            licenseName ?: stringResource(SettingsR.string.settings_open_source_licenses)
        SettingsDestination.Account -> stringResource(SettingsR.string.settings_account_security)
    }

@Composable
internal fun WorkspaceSettingsTopBar(
    destination: SettingsDestination,
    licenseName: String?,
    listWidth: Int?,
    focus: FocusManager,
    keyboard: SoftwareKeyboardController?,
    onBack: () -> Unit,
    settingsActions: @Composable (SettingsDestination) -> Unit,
) {
    WorkspaceDetailTopBar(
        title = settingsTitle(destination, licenseName),
        wrapTitle =
            destination == SettingsDestination.OpenSourceLicenses ||
                destination == SettingsDestination.OpenSourceLicenseDetail,
        onBack = {
            focus.clearFocus()
            keyboard?.hide()
            onBack()
        },
        noBackTitleStartInset = if (listWidth == 344) 40.dp else 32.dp,
        actions = { settingsActions(destination) },
    )
}

@Composable
internal fun WorkspaceSettingsScreenHost(
    destination: SettingsDestination,
    licensesVisit: OpenSourceLicensesVisit?,
    settingsPosition: ScrollState,
    developerOptionsPosition: ScrollState,
    listWidth: Int?,
    focus: FocusManager,
    keyboard: SoftwareKeyboardController?,
    snackbar: SnackbarHostState,
    settingsProgress: @Composable (SettingsDestination) -> Unit,
    settingsActions: @Composable (SettingsDestination) -> Unit,
    settingsContent:
        @Composable
        (
            SettingsDestination,
            viewportHeight: Dp,
            open: (SettingsDestination) -> Unit,
            close: () -> Unit,
        ) -> Unit,
    onOpenSettingsPage: (SettingsDestination) -> Unit,
    onBack: () -> Unit,
) {
    val visit = retainLivePageContent(licensesVisit != null, licensesVisit)
    val selectedLicense = visit?.detail
    val scroll =
        when (destination) {
            SettingsDestination.Overview,
            SettingsDestination.Instructions -> settingsPosition
            SettingsDestination.DeveloperOptions -> developerOptionsPosition
            else -> rememberScrollState()
        }
    Column(Modifier.fillMaxSize()) {
        WorkspaceSettingsTopBar(
            destination = destination,
            licenseName = selectedLicense?.name,
            listWidth = listWidth,
            focus = focus,
            keyboard = keyboard,
            onBack = onBack,
            settingsActions = settingsActions,
        )
        when (destination) {
            SettingsDestination.OpenSourceLicenses ->
                OpenSourceLicensesList(checkNotNull(visit)) {
                    focus.clearFocus()
                    keyboard?.hide()
                    onOpenSettingsPage(SettingsDestination.OpenSourceLicenseDetail)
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
                SettingsPage(scroll, progress = { settingsProgress(destination) }) { viewport ->
                    settingsContent(destination, viewport, onOpenSettingsPage, onBack)
                }
        }
    }
}

@Composable
internal fun WorkspaceTwoPaneHost(
    showList: Boolean,
    workspaceSearchOpen: Boolean,
    phoneHubDetailVisible: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
    listWidth: Int?,
    hubShowingDirectoryDetail: Boolean,
    wideWelcome: Boolean,
    codeVisit: ConversationCodeVisit?,
    target: WorkspaceTarget,
    chats: ChatListModel?,
    managingChatConnectors: Boolean,
    activeHubDetailKind: HubDetailKind?,
    openingHubMode: ArtifactPreviewMode,
    composerKey: String?,
    animateNavigation: Boolean,
    panePredictiveBack: WorkspacePaneBack?,
    retainedCodeVisit: ConversationCodeVisit?,
    latestPaneCodeVisit: State<ConversationCodeVisit?>,
    listOwner: ChatListModel?,
    runPresentation: @Composable () -> ConversationRunControls?,
    fullCodeReader:
        @Composable
        (ConversationHistoryModel, ConversationContent?, ConversationCodeVisit, Boolean) -> Unit,
    detailBackStack: List<WorkspaceDetailRoute>,
    animateDetail: Boolean,
    detailBackAction: (() -> Unit)?,
    listPane: @Composable (Modifier) -> Unit,
    hubDetail: @Composable (HubDetailKind, Boolean) -> Unit,
    subpageDetail: @Composable (WorkspaceDetailPage, Boolean) -> Unit,
    mainDetail: @Composable ColumnScope.(WorkspaceDetailPage.Main) -> Unit,
) {
    val showingWorkspaceChatList = showList && !workspaceSearchOpen
    Column(Modifier.fillMaxSize()) {
        if (
            !showingWorkspaceChatList &&
                !(workspaceSearchOpen && (showList || phoneHubDetailVisible)) &&
                startupRecovery != null
        ) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { startupRecovery() }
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
            composerKey = composerKey,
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
            list = listPane,
            detail =
                workspaceDetailContent(
                    backStack = detailBackStack,
                    animate = animateDetail,
                    onBack = detailBackAction,
                ) { page ->
                    val interactive = LocalDestinationInteractive.current
                    when (page) {
                        is WorkspaceDetailPage.Hub -> hubDetail(page.kind, interactive)
                        is WorkspaceDetailPage.FullCode,
                        is WorkspaceDetailPage.InlineArtifact,
                        is WorkspaceDetailPage.DraftPreview,
                        is WorkspaceDetailPage.Resources,
                        is WorkspaceDetailPage.Find -> subpageDetail(page, interactive)
                        is WorkspaceDetailPage.Main -> mainDetail(page)
                    }
                },
        )
    }
}

@Composable
internal fun WorkspaceScaffoldHost(
    htmlPreviewEnabled: Boolean,
    renderContext: Context,
    actionOrgId: String?,
    actionUserId: String?,
    composer: ChatComposerModel?,
    workspaceReady: Boolean,
    mermaidRenderer: ConversationMermaidRenderer,
    workflowOverlay: ComposerWorkflowOverlay,
    screen: WorkspaceScreen,
    showChatList: Boolean,
    searchPaneVisible: Boolean,
    visibleConversationId: String?,
    snackbar: SnackbarHostState,
    feedbackInOverlay: Boolean,
    outerBackStack: List<WorkspaceScreen>,
    animateNavigation: Boolean,
    outerBackAction: (() -> Unit)?,
    pageContent: @Composable (WorkspaceScreen) -> Unit,
) {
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
            if (workspaceReady) {
                composer?.voiceService?.let {
                    VoicePlayback(
                        it,
                        composer.workspaceStorageKey,
                        authorized = composer::isVoiceAuthorized,
                        onSessionFailure = composer::reportVoiceFailure,
                    )
                }
            } else null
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
                    if (!feedbackInOverlay) {
                        WorkspaceFeedbackHost(
                            snackbar,
                            Modifier.padding(bottom = 8.dp),
                            manageTimeout = false,
                        )
                    }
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

@Composable
internal fun WorkspaceOverlayHost(
    activeChatId: String?,
    provisionalId: String?,
    detailPaneVisible: Boolean,
    conversationMissing: Boolean,
    composer: ChatComposerModel?,
    forkSource: ConfirmedChat?,
    visibleConversationId: String?,
    projectsState: State<List<ConfirmedProject>>,
    defaultModel: DefaultModelSettings?,
    attachmentPicker: ChatAttachmentPicker?,
    chatArtifacts: ArtifactCatalogModel?,
    conversationSnackbar: SnackbarHostState,
    listState: State<ChatListUiState>,
    chats: ChatListModel?,
    listOwner: ChatListModel?,
    namePresentation: WorkspaceNamePresentation?,
    projectExpansion: ProjectExpansionModel?,
    workspaceReady: Boolean,
    newTarget: ComposerTarget?,
    hasPendingNotification: Boolean,
    navigation: WorkspaceNavigation,
    wideWelcome: Boolean,
    snackbar: SnackbarHostState,
    showChatList: Boolean,
    listNavigationError: FeedbackReceipt<String>?,
    listNavigationErrors: SnapshotStateList<ListNavigationError>,
    listUndoFocus: DirectoryReturnFocus,
    resourcesFocus: FocusRequester,
    firstSendFeedbackTarget: String?,
    firstSendFailure: FeedbackReceipt<Int>?,
    composerConnectorOptions: ChatConnectorOptions?,
    connectorSheetVisible: Boolean,
    conversationNavigationErrors: SnapshotStateList<ConversationNavigationError>,
    runControlModel: RunControlsModel?,
    controlThreadId: String?,
    copyFeedback: ConversationCopyFeedback,
    copyFeedbackThreadId: String?,
    workflowRoute: WorkflowsRoute,
    showingDirectWorkflow: Boolean,
    searchActive: Boolean,
    hubSelectedWorkflowId: String?,
    confirmingProjectDeleteState: MutableState<String?>,
    renameEditor: ChatRenameEditor?,
    moveTargetState: MutableState<ChatMoveTarget?>,
    actions: WorkspaceNavigationActions,
) {
    LocalConversationActionCards.current?.let { cards ->
        val overlayChatId =
            (activeChatId ?: provisionalId)?.takeIf { detailPaneVisible && !conversationMissing }
        LaunchedEffect(cards, overlayChatId) { cards.onConversationChanged(overlayChatId) }
        ConversationCardOverlayHost(cards, actions::reportBrowserUnavailable)
    }
    if (composer != null) {
        ConversationForkHost(
            composer,
            forkSource?.takeIf { it.id == visibleConversationId },
            projectsState.value,
            defaultModel,
            attachmentPicker,
            chatArtifacts?.inlineImages,
            conversationSnackbar,
        ) { created ->
            val latest = listState.value
            val confirmed = latest.threads.firstOrNull { it.id == created && it.hidden != true }
            if (confirmed != null) actions.openChat(confirmed)
            else {
                latest.acceptedNewChats
                    .firstOrNull { it.threadId == created }
                    ?.let(actions::openProvisionalChat)
            }
        }
    }
    WorkspaceProjectCreationHost(
        chats,
        namePresentation,
        projectExpansion,
        listState,
        workspaceReady,
    )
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
        onRecovered = actions::handOffRecoveredProjectDraft,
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
            confirmingProjectDelete = confirmingProjectDeleteState.value,
            dismissProjectDelete = { confirmingProjectDeleteState.value = null },
            confirmProjectDelete = { id ->
                confirmingProjectDeleteState.value = null
                val draft = newTarget.takeUnless { hasPendingNotification }
                deleteWorkspaceProject(
                    chats,
                    composer,
                    id,
                    draft,
                    actions::handOffRecoveredProjectDraft,
                )
            },
            renameEditor = renameEditor,
            dismissRename = { namePresentation?.dismiss(it) },
        )
    }
    moveTargetState.value?.let { from ->
        WorkspaceChatMovePicker(
            from.threadId,
            listState,
            dismiss = { moveTargetState.value = null },
            move = { destination ->
                moveTargetState.value = null
                actions.moveChat(from, destination)
            },
            nameProject = {
                moveTargetState.value = null
                namePresentation?.openProjectCreation(
                    restoreFocus = false,
                    fromThreadId = from.threadId,
                )
            },
        )
    }
}
