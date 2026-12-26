package ai.okou.android

import ai.okou.android.auth.SessionStage
import ai.okou.android.chat.ChatManagement
import ai.okou.android.chat.ChatManagementPanel
import ai.okou.android.chat.ConversationCardOverlayHost
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationContent
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.LocalConversationMermaidRenderer
import ai.okou.android.chat.LocalMarkdownHtmlPreview
import ai.okou.android.chat.LocalReplyMarkdownCache
import ai.okou.android.chat.LocalWorkflowRecapConnectorNames
import ai.okou.android.chat.MarkdownHtmlPreviewHost
import ai.okou.android.chat.ProjectCreationHost
import ai.okou.android.chat.ProjectRename
import ai.okou.android.chat.ProjectRenameDialogHost
import ai.okou.android.chat.deleteWorkspaceProject
import ai.okou.android.chat.observeComposerWorkflowOutsidePress
import ai.okou.android.chat.rememberReplyMarkdownCache
import ai.okou.android.chat.startChatWebView
import ai.okou.android.chat.workflowRecapConnectorNames
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.remotedevices.ComputerSessionHost
import ai.okou.android.settings.OpenSourceLicenseDetail
import ai.okou.android.settings.OpenSourceLicensesList
import ai.okou.android.settings.OpenSourceLicensesReadStatus
import ai.okou.android.settings.SettingsPlaceholder
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkspaceTarget
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
        SettingsDestination.MemberCreditBalances ->
            stringResource(SettingsR.string.settings_credit_member_balances)
        SettingsDestination.CreditUsage -> stringResource(UiR.string.okou_credit_usage)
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
    state: WorkspaceState,
    onBack: () -> Unit,
    settingsActions: @Composable (SettingsDestination) -> Unit,
) {
    WorkspaceDetailTopBar(
        title = settingsTitle(destination, licenseName),
        wrapTitle =
            destination == SettingsDestination.OpenSourceLicenses ||
                destination == SettingsDestination.OpenSourceLicenseDetail,
        onBack = {
            state.platform.focus.clearFocus()
            state.platform.keyboard?.hide()
            onBack()
        },
        noBackTitleStartInset = if (state.listWidth == 344) 40.dp else 32.dp,
        showDivider = false,
        containerColor = LocalOkouColors.current.groupedBackground,
        actions = { settingsActions(destination) },
    )
}

internal typealias SettingsPageContent =
    @Composable
    ColumnScope.(
        SettingsDestination,
        viewportHeight: Dp,
        scroll: ScrollState,
        open: (SettingsDestination) -> Unit,
        close: () -> Unit,
        openChat: suspend (String) -> String?,
    ) -> Unit

@Composable
internal fun WorkspaceSettingsScreenHost(
    destination: SettingsDestination,
    state: WorkspaceState,
    backStep: WorkspaceBackStep,
    settingsProgress: @Composable (SettingsDestination) -> Unit,
    settingsActions: @Composable (SettingsDestination) -> Unit,
    settingsContent: SettingsPageContent,
) {
    val onBack = { state.actions.back(backStep) }
    if (destination == SettingsDestination.Account) {
        AccountSettingsPage(state, onBack)
        return
    }
    val visit = retainLivePageContent(state.licensesVisit != null, state.licensesVisit)
    val selectedLicense = visit?.detail
    val scroll =
        when (destination) {
            SettingsDestination.Overview,
            SettingsDestination.Instructions -> state.chrome.settingsPosition
            SettingsDestination.DeveloperOptions -> state.chrome.developerOptionsPosition
            else -> rememberScrollState()
        }
    // Settings is a grouped page, as the iOS settings sheet: white cards on the grouped ground.
    Column(Modifier.fillMaxSize().pageGround(LocalOkouColors.current.groupedBackground)) {
        WorkspaceSettingsTopBar(
            destination = destination,
            licenseName = selectedLicense?.name,
            state = state,
            onBack = onBack,
            settingsActions = settingsActions,
        )
        when (destination) {
            SettingsDestination.OpenSourceLicenses ->
                OpenSourceLicensesList(checkNotNull(visit)) {
                    state.platform.focus.clearFocus()
                    state.platform.keyboard?.hide()
                    state.actions.openSettingsPage(SettingsDestination.OpenSourceLicenseDetail)
                }
            SettingsDestination.OpenSourceLicenseDetail -> {
                if (selectedLicense == null) {
                    OpenSourceLicensesReadStatus(visit?.result?.isFailure == true)
                } else {
                    SettingsPage(scroll) {
                        OpenSourceLicenseDetail(
                            selectedLicense,
                            checkNotNull(visit.catalog),
                            state.models.snackbar,
                        )
                    }
                }
            }
            else ->
                SettingsPage(scroll, progress = { settingsProgress(destination) }) { viewport ->
                    settingsContent(
                        destination,
                        viewport,
                        scroll,
                        state.actions::openSettingsPage,
                        onBack,
                        state.actions::openUsageChat,
                    )
                }
        }
    }
}

@Composable
private fun AccountSettingsPage(state: WorkspaceState, onBack: () -> Unit) {
    // Clerk owns its toolbar and cannot disable editing or account switching during startup.
    val stage = state.sessionStage
    if (stage == SessionStage.Ready) {
        val app = LocalContext.current.applicationContext as OkouApplication
        app.accountProfile {
            if (state.navigation.settings == SettingsDestination.Account) onBack()
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        WorkspaceSettingsTopBar(SettingsDestination.Account, null, state, onBack) {}
        SettingsPage(rememberScrollState()) { viewport ->
            if (stage == SessionStage.Unavailable) {
                ContentReadFailure(
                    UiR.string.chat_list_first_load_failed,
                    Modifier.fillMaxWidth().heightIn(min = viewport),
                )
            } else {
                SettingsPlaceholder(
                    loadingLabel = stringResource(R.string.auth_preparing_workspace),
                    visible = rememberPreparationSkeleton(preparing = true),
                )
            }
        }
    }
}

@Composable
internal fun WorkspaceTwoPaneHost(
    state: WorkspaceState,
    frame: WorkspaceFrameSnapshot,
    workspaceAvatar: (@Composable () -> Unit)?,
    startupRecovery: (@Composable () -> Unit)?,
    fullCodeReader:
        @Composable
        (ConversationHistoryModel, ConversationContent?, ConversationCodeVisit, Boolean) -> Unit,
) {
    val models = frame.models
    val session = frame.session
    val backNavigation = frame.backNavigation
    val hub = frame.hub
    val showList = frame.showList
    val listWidth = frame.listWidth
    val codeVisit = frame.codeVisit
    val showingWorkspaceChatList = showList && !hub.workspaceSearchOpen
    val recoveryAbovePanes =
        startupRecovery != null &&
            !showingWorkspaceChatList &&
            !(hub.workspaceSearchOpen && (showList || hub.phoneHubDetailVisible))
    Column(Modifier.fillMaxSize()) {
        if (recoveryAbovePanes) {
            Box(
                Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background)
                    .windowInsetsPadding(PageBarInsets)
                    .padding(horizontal = 16.dp),
            ) {
                startupRecovery()
            }
        }
        WorkspaceTwoPaneLayout(
            listWidth = listWidth,
            showList = showList,
            // The recovery banner already stands below the status bar.
            modifier =
                if (recoveryAbovePanes) {
                    Modifier.consumeWindowInsets(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top),
                    )
                } else Modifier,
            showDetail =
                hub.hubShowingDirectoryDetail ||
                    session.wideWelcome ||
                    codeVisit != null ||
                    (!hub.workspaceSearchOpen && frame.target != WorkspaceTarget.List) ||
                    (models.chats != null && listWidth != null),
            hubDetail = hub.phoneHubDetailVisible,
            composerKey = session.activeComposerKey,
            showingFullCode = codeVisit != null,
            animateNavigation = frame.animateNavigation,
            predictiveBack = backNavigation.panePredictiveBack,
            expandedCodeContent = { modifier ->
                val retainedCodeVisit = frame.retainedCodeVisit
                val history = models.history
                // Check live paneCodeVisit so collapsing expanded code hands off ownership on the
                // same frame the detail pane mounts FullCode.
                if (retainedCodeVisit != null && state.paneCodeVisit == null && history != null) {
                    Box(modifier) {
                        fullCodeReader(
                            history,
                            session.runPresentation(models.composerInput)?.presentation,
                            retainedCodeVisit,
                            true,
                        )
                    }
                }
            },
            list = { listModifier ->
                WorkspaceListPaneHost(
                    state = state,
                    frame = frame,
                    workspaceAvatar = workspaceAvatar,
                    startupRecovery = startupRecovery,
                    modifier = listModifier,
                )
            },
            detail =
                workspaceDetailContent(
                    backStack = backNavigation.detailBackStack,
                    animate =
                        frame.animateNavigation &&
                            !frame.expandedCode &&
                            !session.conversationMissing &&
                            !frame.lostInMemoryArtifactPreview,
                    onBack = backNavigation.detailBackAction,
                ) { route ->
                    val interactive = LocalDestinationInteractive.current
                    when (val page = route.page) {
                        is WorkspaceDetailPage.Hub ->
                            WorkspaceHubDetailHost(
                                kind = page.kind,
                                interactive = interactive,
                                state = state,
                                frame = frame,
                                startupRecovery = startupRecovery,
                            )
                        is WorkspaceDetailPage.FullCode,
                        is WorkspaceDetailPage.InlineArtifact,
                        is WorkspaceDetailPage.DraftPreview,
                        is WorkspaceDetailPage.Resources,
                        is WorkspaceDetailPage.Find ->
                            WorkspaceConversationSubpageHost(
                                page = page,
                                interactive = interactive,
                                state = state,
                                frame = frame,
                                fullCodeReader = fullCodeReader,
                            )
                        is WorkspaceDetailPage.Main ->
                            WorkspaceMainDetailHost(
                                route = route,
                                page = page,
                                state = state,
                                frame = frame,
                            )
                    }
                },
        )
    }
}

// Every page fills the window with its own ground and insets only its content.
@Composable
internal fun WorkspaceScaffoldHost(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
    backNavigation: WorkspaceBackNavigation,
    pageContent: @Composable (WorkspaceScreen) -> Unit,
) {
    val models = state.models
    val workflowOverlay = state.chrome.workflowOverlay
    val htmlPreviewDensity = LocalDensity.current
    val htmlPreviewInk = MaterialTheme.colorScheme.onSurface
    val markdownHtmlPreview =
        if (models.htmlPreviewEnabled) {
            remember(
                models.renderContext,
                models.actionOrgId,
                models.actionUserId,
                htmlPreviewDensity,
                htmlPreviewInk,
            ) {
                MarkdownHtmlPreviewHost { startChatWebView(models.renderContext) }
            }
        } else null
    val replyMarkdownCache = rememberReplyMarkdownCache(models.history)
    val workflowRecapConnectorNames =
        remember(models.connectors?.uiState) {
            workflowRecapConnectorNames(models.connectors?.uiState)
        }
    CompositionLocalProvider(
        LocalConversationMermaidRenderer provides models.mermaidRenderer,
        LocalMarkdownHtmlPreview provides markdownHtmlPreview,
        LocalReplyMarkdownCache provides replyMarkdownCache,
        LocalWorkflowRecapConnectorNames provides workflowRecapConnectorNames,
    ) {
        Box(Modifier.fillMaxSize().observeComposerWorkflowOutsidePress(workflowOverlay)) {
            WorkspaceOuterHost(
                backStack = backNavigation.outerBackStack,
                modifier = Modifier.fillMaxSize(),
                animate = state.animateNavigation,
                onBack = backNavigation.outerBackAction,
                content = pageContent,
            )
            val screen = backNavigation.screen
            if (
                screen !is WorkspaceScreen.DirectConnector &&
                    screen !is WorkspaceScreen.DirectWorkflow &&
                    !state.showChatList &&
                    !state.searchPaneVisible &&
                    session.visibleConversationId == null
            ) {
                // The visible host can move into the model picker during the same notice.
                WorkspaceFeedbackTimeout(models.snackbar)
                if (!models.feedbackInOverlay) {
                    Box(
                        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        WorkspaceFeedbackHost(
                            models.snackbar,
                            Modifier.padding(bottom = 8.dp),
                            manageTimeout = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun WorkspaceOverlayHost(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
) {
    val models = state.models
    val chrome = state.chrome
    val actions = state.actions
    val hub = state.hub
    val chats = models.chats
    val composer = models.composer
    val visibleConversationId = session.visibleConversationId
    LocalConversationActionCards.current?.let { cards ->
        val overlayChatId =
            (state.activeChatId ?: session.provisionalId)?.takeIf {
                session.detailPaneVisible && !session.conversationMissing
            }
        LaunchedEffect(cards, overlayChatId) { cards.onConversationChanged(overlayChatId) }
        ConversationCardOverlayHost(cards, actions::reportBrowserUnavailable)
    }
    if (composer != null) {
        WorkspaceReplyForkHost(
            composer,
            session.actionableThread?.takeIf {
                session.forkReady && session.activeShare == null && it.id == visibleConversationId
            },
            models.projectsState.value,
            models.defaultModel,
            state.attachmentPicker,
            models.chatArtifacts?.inlineImages,
            session.conversationSnackbar,
            isSourceVisible = { id, fork -> state.isInputVisible(WorkspaceTarget.Chat(id), fork) },
        ) { created ->
            val latest = models.listState.value
            val confirmed = latest.threads.firstOrNull { it.id == created && it.hidden != true }
            if (confirmed != null) actions.openChat(confirmed)
            else {
                latest.acceptedNewChats
                    .firstOrNull { it.threadId == created }
                    ?.let(actions::openProvisionalChat)
            }
        }
    }
    ProjectCreationHost(
        chats,
        models.namePresentation,
        models.projectExpansion,
        models.listState,
        state.workspaceReady,
        computers = { state.projectComputers(models.computers) },
    )
    WorkspaceProjectDraftRecovery(
        composer,
        models.listOwner,
        session.newTarget,
        state.hasPendingNotification,
        isActive = actions::isProjectDraftTargetActive,
        onRecovered = actions::handOffRecoveredProjectDraft,
    )
    models.computers?.let { ComputerSessionHost(it) }
    // Workflow pages also show feedback from chat operations.
    if (chats != null) {
        val names = models.namePresentation
        val editor = names?.editor
        if (names != null && editor != null)
            key(editor) {
                when (editor) {
                    is ProjectRename ->
                        ProjectRenameDialogHost(chats, models.listState.value, editor) {
                            names.dismiss(editor)
                        }
                    is ChatManagement -> {
                        val target = editor.target
                        ChatManagementPanel(
                            management = editor,
                            list = models.listState.value,
                            dismiss = { names.dismiss(editor) },
                            perform = { actions.rowAction(target.id, it, target.fromConversation) },
                            rename = { chats.renameThread(target.id, it, target.fromConversation) },
                            setStatus = {
                                chats.setChatStatus(target.id, it, target.fromConversation)
                            },
                            move = { destination ->
                                val focusingProject = actions.moveChat(target, destination)
                                names.dismiss(
                                    editor,
                                    restoreFocus = editor.restoreFocus && !focusingProject,
                                )
                            },
                            nameProject = {
                                names.dismiss(editor, restoreFocus = false)
                                names.openProjectCreation(
                                    restoreFocus = false,
                                    fromThreadId = target.id,
                                )
                            },
                            chats = chats,
                        )
                    }
                }
            }
        WorkspaceChatFeedback(
            chats,
            checkNotNull(models.history),
            models.listState,
            models.snackbar,
            session.conversationSnackbar,
            state.showChatList,
            listNavigationError = state.listNavigationError.takeIf { state.showChatList },
            dismissListNavigationError = { receipt ->
                chrome.listNavigationErrors.removeAll { it.receipt == receipt }
            },
            onFocusedListUndo = { chrome.listUndoFocus.returningFrom(it, InputMode.Keyboard) },
            onFocusedConversationUndo = { chrome.resourcesFocus.requestFocus() },
            visibleConversationId = visibleConversationId,
            firstSendFailure = session.firstSendFailure,
            dismissFirstSendFailure = { composer?.dismissFirstSendFailure(it) },
            navigationError =
                chrome.conversationNavigationErrors.firstOrNull {
                    it.threadId == visibleConversationId
                },
            dismissNavigationError = { chrome.conversationNavigationErrors.remove(it) },
            runControls =
                session.runControlModel.takeIf { visibleConversationId == session.controlThreadId },
            copyFeedback = chrome.copyFeedback.noticesFor(session.copyFeedbackThreadId),
            dismissCopyFeedback = chrome.copyFeedback::dismiss,
            visibleWorkflowId =
                state.workflowRoute.id.takeIf {
                    hub.showingDirectWorkflow ||
                        (hub.searchActive && hub.hubSelectedWorkflowId != null)
                },
            confirmingProjectDelete = chrome.confirmingProjectDelete,
            dismissProjectDelete = { chrome.confirmingProjectDelete = null },
            confirmProjectDelete = { id ->
                chrome.confirmingProjectDelete = null
                val draft = session.newTarget.takeUnless { state.hasPendingNotification }
                deleteWorkspaceProject(
                    chats,
                    composer,
                    id,
                    draft,
                    actions::handOffRecoveredProjectDraft,
                )
            },
            openRenameId = (editor as? ChatManagement)?.openRenameId,
        )
    }
}
