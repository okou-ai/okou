package ai.okou.android.auth

import ai.okou.android.BuildConfig
import ai.okou.android.ContentReadFailure
import ai.okou.android.EntryBrand
import ai.okou.android.EntryContentGutter
import ai.okou.android.EntryContentWidth
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouApp
import ai.okou.android.OkouAppConfig
import ai.okou.android.OkouAppHost
import ai.okou.android.OkouAppModels
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.R
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsScreen
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsTrigger
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.LocalConversationCardModelsPending
import ai.okou.android.chat.LocalConversationMathRenderer
import ai.okou.android.chat.RaTeXMathRenderer
import ai.okou.android.chat.WorkspaceRealtimeLifecycle
import ai.okou.android.chat.rememberChatCameraCapture
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.entry.WorkspaceAppEntry
import ai.okou.android.entryBrandNameStyle
import ai.okou.android.entrySpacing
import ai.okou.android.entryTopPadding
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.instructions.PersonalInstructionsSettings
import ai.okou.android.isShortWindowHeight
import ai.okou.android.preferences.MemberPreferencesSettings
import ai.okou.android.preferences.toUiColorPalette
import ai.okou.android.preferences.toUiThemeMode
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.push.WorkspaceNotificationTap
import ai.okou.android.rememberSystemTimeFormatRevision
import ai.okou.android.settings.BuiltInToolsPage
import ai.okou.android.settings.ConversationDebugVisibility
import ai.okou.android.settings.CreditUsagePage
import ai.okou.android.settings.DefaultModelSetting
import ai.okou.android.settings.DeveloperOptionsPage
import ai.okou.android.settings.EmailSubscriptionSetting
import ai.okou.android.settings.ModelUsagePage
import ai.okou.android.settings.ProactiveSettingsPage
import ai.okou.android.settings.SettingsDetailStatus
import ai.okou.android.settings.WorkspaceSettingsDataPage
import ai.okou.android.settings.WorkspaceSettingsFeedback
import ai.okou.android.settings.WorkspaceSettingsProgress
import ai.okou.android.settings.WorkspaceSettingsVisibility
import ai.okou.android.settings.settingsWebClick
import ai.okou.android.share.IncomingShare
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.rememberSettingsFlag
import ai.okou.android.state.rememberSettingsReturnFocus
import ai.okou.android.state.rememberWorkspacePresentationState
import ai.okou.android.state.rememberWorkspaceSwitchTarget
import ai.okou.android.updateFocusOutline
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.web.AuthenticatedWebSessionScope
import ai.okou.android.web.LocalAuthenticatedWebOpener
import ai.okou.android.web.rememberAuthenticatedWebOpener
import ai.okou.android.workspaceSearchControlHeight
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.clerk.api.ui.ClerkColors
import com.clerk.api.ui.ClerkTheme
import com.clerk.api.ui.ClerkTypography
import com.clerk.ui.auth.AuthView
import kotlinx.coroutines.launch

@Composable
internal fun SessionRoot(
    state: SessionUiState,
    retry: () -> Unit,
    chooseWorkspace: (String) -> Unit,
    signOut: () -> Unit,
    acceptInvitation: (String) -> Unit = {},
    createWorkspace: () -> Unit = {},
    refreshWorkspaceChooser: () -> Unit = {},
    account: NativeAccount? = null,
    appUpdates: @Composable (() -> Unit)? = null,
    notifications: @Composable (() -> Unit)? = null,
    pushDiagnostics: @Composable (() -> Unit)? = null,
    updateToolbarAction: UpdateToolbarAction? = null,
    incomingShare: IncomingShare? = null,
    consumeIncomingShare: (String) -> IncomingShare? = { null },
    notificationTaps: NotificationTapInbox? = null,
    appEntries: AppEntryInbox? = null,
    notificationSwitchFailureId: String? = null,
    dismissNotificationSwitchFailure: (String) -> Unit = {},
    dismissHostOverlays: () -> Unit = {},
) {
    var switchTarget by rememberWorkspaceSwitchTarget()
    val workspaceSwitch = state.workspaceSwitch
    LaunchedEffect(workspaceSwitch) {
        if (workspaceSwitch?.failed == true) {
            val clear =
                when (workspaceSwitch.kind) {
                    WorkspaceSwitchKind.Switch -> switchTarget == workspaceSwitch.target
                    WorkspaceSwitchKind.Join ->
                        switchTarget == workspaceSwitch.workspaceId ||
                            switchTarget == workspaceSwitch.target
                    WorkspaceSwitchKind.Create ->
                        switchTarget?.startsWith(CREATE_WORKSPACE_TARGET) == true
                }
            if (clear) switchTarget = null
        }
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        val ready = state.ready
        val opened = state.opening as? OpeningWorkspace.Authorized
        val cached = state.opening as? OpeningWorkspace.Cached
        val entries = state.ready?.entries ?: state.opening.entryModels()
        val identity = ready?.identity ?: state.opening?.identity
        val activeComposer =
            ready?.composer
                ?: opened?.composer
                ?: cached?.draftComposer
                ?: (state.opening as? OpeningWorkspace.CheckingAccess)?.draftComposer
        val clearPendingCamera =
            state.signingOut ||
                state.workspaceSwitch?.failed == false ||
                when (state.stage) {
                    SessionStage.SignIn,
                    SessionStage.ChooseWorkspace,
                    SessionStage.AccessRemoved,
                    SessionStage.UpdateRequired -> true
                    else -> false
                }
        val cameraCapture =
            rememberChatCameraCapture(
                activeWorkspaceKey = identity?.workspaceStorageKey(),
                composer = activeComposer,
                clearPending = clearPendingCamera,
            )
        val workspace = state.memberships.firstOrNull { it.id == identity?.workspaceId }
        val switchWorkspace: (String) -> Unit = { id ->
            switchTarget = id
            chooseWorkspace(id)
        }
        val joinWorkspace: (WorkspaceInvitation) -> Unit = { invitation ->
            switchTarget = invitation.workspaceId
            acceptInvitation(invitation.id)
        }
        val createNewWorkspace: () -> Unit = {
            switchTarget =
                identity?.workspaceId?.let { "$CREATE_WORKSPACE_TARGET:$it" }
                    ?: CREATE_WORKSPACE_TARGET
            createWorkspace()
        }
        if (identity != null) {
            key(
                identity.apiOrigin,
                identity.userId,
                identity.sessionId,
                identity.workspaceId,
                state.generation,
            ) {
                val presentation = rememberWorkspacePresentationState()
                val actionCards = ready?.actionCards ?: opened?.actionCards
                val workspaceContent: @Composable () -> Unit = {
                    if (ready != null) WorkspaceRealtimeLifecycle(ready.chats.updates)
                    val snackbar = remember { SnackbarHostState() }
                    val settingsReturn =
                        WorkspaceSettingsReturn(
                            rememberSettingsReturnFocus(),
                            rememberSettingsFlag(),
                            rememberSettingsFlag(),
                            rememberSettingsReturnFocus(),
                        )
                    var feedbackInOverlay by remember { mutableStateOf(false) }
                    var avatarDismissToken by remember { mutableIntStateOf(0) }
                    LaunchedEffect(avatarDismissToken) {
                        if (avatarDismissToken > 0) {
                            withFrameNanos {}
                            avatarDismissToken = 0
                        }
                    }
                    val startupRecovery: (@Composable () -> Unit)? =
                        if (state.stage == SessionStage.Unavailable && !state.working) {
                            {
                                WorkspaceStartupRecovery(
                                    signOut,
                                    signOutFailed =
                                        state.entryFailure == SessionEntryFailure.SignOut,
                                )
                            }
                        } else null
                    val settingsModel = ready?.settings ?: entries?.settings
                    val preferences =
                        ready?.preferences?.uiState?.collectAsStateWithLifecycle()?.value
                    val confirmedTimezone =
                        preferences?.confirmed?.timezone
                            ?: state.cachedPreferences?.timezone
                            ?: remember(rememberSystemTimeFormatRevision()) {
                                java.util.TimeZone.getDefault().id
                            }
                    val switches =
                        settingsModel?.conversationSwitches?.collectAsStateWithLifecycle()?.value
                    val pendingNotification = notificationTaps?.let { inbox ->
                        val destination =
                            inbox.pending.collectAsStateWithLifecycle().value?.takeIf {
                                it.userId == identity.userId &&
                                    it.workspaceId == identity.workspaceId &&
                                    startupRecovery == null &&
                                    workspaceSwitch?.failed != false
                            }
                        remember(inbox, destination) {
                            destination?.let { WorkspaceNotificationTap(it, inbox) }
                        }
                    }
                    val pendingAppEntry = appEntries?.let { inbox ->
                        val request =
                            inbox.pending.collectAsStateWithLifecycle().value?.takeIf { entry ->
                                startupRecovery == null &&
                                    workspaceSwitch?.failed != false &&
                                    when (val action = entry.action) {
                                        is AppEntryAction.OpenChat ->
                                            action.userId == identity.userId &&
                                                action.workspaceId == identity.workspaceId
                                        else -> true
                                    }
                            }
                        remember(inbox, request) { request?.let { WorkspaceAppEntry(it, inbox) } }
                    }
                    OkouApp(
                        models =
                            OkouAppModels(
                                chats = ready?.chats ?: opened?.chats,
                                cachedStartupChats = cached?.chats,
                                composer = activeComposer,
                                controls = ready?.controls,
                                projectExpansion =
                                    ready?.projectExpansion
                                        ?: opened?.projectExpansion
                                        ?: cached?.projectExpansion,
                                recovery = ready?.recovery,
                                artifacts = entries?.artifacts,
                                chatArtifacts = entries?.chatArtifacts,
                                workspaceSearch = entries?.search,
                                connectors = entries?.connectors,
                                computers = entries?.computers,
                                workflows = entries?.workflows,
                                defaultModel = ready?.settings?.defaultModel,
                                memberPreferences = ready?.preferences,
                                forYou = ready?.forYou ?: opened?.forYou ?: cached?.forYou,
                                namePresentation =
                                    ready?.namePresentation
                                        ?: opened?.namePresentation
                                        ?: cached?.namePresentation
                                        ?: (state.opening as? OpeningWorkspace.CheckingAccess)
                                            ?.namePresentation,
                            ),
                        host =
                            OkouAppHost(
                                settingsContent = {
                                    destination,
                                    viewport,
                                    scroll,
                                    open,
                                    close,
                                    openChat ->
                                    WorkspaceSettingsContent(
                                        destination,
                                        viewport,
                                        scroll,
                                        state,
                                        identity.workspaceId,
                                        workspace,
                                        confirmedTimezone,
                                        open,
                                        close,
                                        openChat,
                                        switchWorkspace,
                                        joinWorkspace,
                                        createNewWorkspace,
                                        refreshWorkspaceChooser,
                                        account?.takeIf { it.userId == identity.userId },
                                        signOut,
                                        appUpdates,
                                        notifications,
                                        pushDiagnostics,
                                        snackbar,
                                        { feedbackInOverlay = it },
                                        settingsReturn,
                                    )
                                },
                                workspaceAvatar = {
                                    val restore =
                                        restoreWorkspaceAvatarFocus(
                                            switchTarget,
                                            identity.workspaceId,
                                        )
                                    WorkspaceAvatar(
                                        identity.workspaceId,
                                        workspace,
                                        state,
                                        switchWorkspace,
                                        joinWorkspace,
                                        createNewWorkspace,
                                        refreshWorkspaceChooser,
                                        restoreFocus = restore,
                                        onRestored = { switchTarget = null },
                                        dismissToken = avatarDismissToken,
                                    )
                                },
                                startupRecovery = startupRecovery,
                                settingsProgress = { destination ->
                                    (ready?.settings ?: entries?.settings)?.let {
                                        WorkspaceSettingsProgress(destination, it)
                                    }
                                },
                                settingsActions = { destination ->
                                    val settings = ready?.settings ?: entries?.settings
                                    if (
                                        destination == SettingsDestination.FeatureSwitches &&
                                            settings != null
                                    ) {
                                        ai.okou.android.settings.FeatureSwitchToolbar(
                                            settings.featureSwitches,
                                            ready?.organization?.name ?: workspace?.name.orEmpty(),
                                            enabled = ready != null,
                                        )
                                    }
                                },
                                settingsVisibility = { destination, settingsMounted ->
                                    WorkspaceSettingsVisibility(
                                        settingsModel,
                                        destination,
                                        settingsMounted,
                                    )
                                    LaunchedEffect(destination) {
                                        if (destination == null) {
                                            settingsReturn.page = null
                                            settingsReturn.email = false
                                            settingsReturn.featureSwitches = false
                                            settingsReturn.creditBalanceRow = null
                                        }
                                    }
                                },
                                conversationDebugVisibility = { visible ->
                                    ConversationDebugVisibility(settingsModel, visible)
                                },
                                consumeIncomingShare = consumeIncomingShare,
                            ),
                        config =
                            OkouAppConfig(
                                workspaceReady = ready != null,
                                workflowDirectoryReadAnnouncements =
                                    entries?.workflowDirectoryReadAnnouncements,
                                workflowDetailReadAnnouncements =
                                    entries?.workflowDetailReadAnnouncements,
                                workflowTimezone = preferences?.timezone ?: confirmedTimezone,
                                feedbackInOverlay = feedbackInOverlay,
                                debugRunLinksEnabled = switches?.debug == true,
                                htmlPreviewEnabled = switches?.markdownHtmlPreview == true,
                                actionOrgId = identity.workspaceId,
                                actionUserId = identity.userId,
                                workspaceName = ready?.organization?.name ?: workspace?.name,
                                computerLimit = ready?.organization?.computerLimit?.toInt(),
                                isWorkspaceAdmin =
                                    ready?.organization?.role?.let { it == OrganizationRole.ADMIN }
                                        ?: (workspace?.role == "org:admin"),
                                updateToolbarAction = updateToolbarAction,
                                incomingShare =
                                    incomingShare.takeUnless {
                                        startupRecovery != null || workspaceSwitch?.failed == false
                                    },
                                pendingNotification = pendingNotification,
                                pendingAppEntry = pendingAppEntry,
                                cameraCapture = cameraCapture,
                            ),
                        dismissHostOverlays = {
                            avatarDismissToken++
                            actionCards?.dismissOverlays()
                            dismissHostOverlays()
                        },
                        snackbar = snackbar,
                    )
                }
                if (!state.signingOut) {
                    val applicationContext = LocalContext.current.applicationContext
                    val mathRenderer =
                        remember(applicationContext) { RaTeXMathRenderer(applicationContext) }
                    val authenticatedWebOpener =
                        rememberAuthenticatedWebOpener(
                            sessionScope =
                                AuthenticatedWebSessionScope(
                                    apiOrigin = identity.apiOrigin,
                                    userId = identity.userId,
                                    sessionId = identity.sessionId,
                                    workspaceId = identity.workspaceId,
                                ),
                            themeMode = {
                                (ready?.preferences?.uiState?.value?.theme
                                        ?: state.cachedPreferences?.theme)
                                    ?.toUiThemeMode() ?: OkouThemeMode.SYSTEM
                            },
                            colorPalette = {
                                (ready?.preferences?.uiState?.value?.colorTheme
                                        ?: state.cachedPreferences?.colorTheme)
                                    ?.toUiColorPalette() ?: OkouColorPalette.DEFAULT
                            },
                        )
                    CompositionLocalProvider(
                        LocalConversationMathRenderer provides mathRenderer,
                        LocalConversationCardModelsPending provides
                            (ready == null && cached != null),
                        LocalConversationActionCards provides actionCards,
                        LocalAuthenticatedWebOpener provides authenticatedWebOpener,
                    ) {
                        presentation.SaveableStateProvider("workspace", workspaceContent)
                    }
                }
            }
        }
        if (state.signingOut || identity == null) {
            if (state.stage == SessionStage.SignIn && !state.signingOut) {
                NativeAuthentication()
            } else {
                SessionEntryScreen(
                    state,
                    retry,
                    chooseWorkspace,
                    signOut,
                    acceptInvitation,
                    createWorkspace,
                )
            }
        }
        if (
            notificationSwitchFailureId != null &&
                !state.signingOut &&
                state.stage != SessionStage.SignIn &&
                state.stage != SessionStage.UpdateRequired &&
                state.stage != SessionStage.AccessRemoved
        ) {
            val snackbar = remember { SnackbarHostState() }
            PaneFeedbackFailure(
                snackbar,
                notificationSwitchFailureId,
                stringResource(R.string.auth_switch_workspace_failed),
            ) {
                dismissNotificationSwitchFailure(notificationSwitchFailureId)
            }
            Box(
                Modifier.fillMaxSize().safeDrawingPadding(),
                contentAlignment = Alignment.BottomCenter,
            ) {
                WorkspaceFeedbackHost(snackbar, Modifier.padding(bottom = 8.dp))
            }
        }
    }
}

@Composable
private fun NativeAuthentication() {
    val windowHeight = currentWindowSizeDp().height
    val compact = isShortWindowHeight(windowHeight)
    // Clerk 1.5 supplies 8dp above and below the logo and 18dp on each side of the form.
    val clerkAppBarPadding = 8.dp
    val hostTop = entryTopPadding(windowHeight) - clerkAppBarPadding
    val logoBottom = entrySpacing(compact) - clerkAppBarPadding
    val maxHostWidth = EntryContentWidth + EntryContentGutter * 2
    // Resolve the app-owned brand style above Clerk's theme, which has no titleLarge override.
    val brandNameStyle = entryBrandNameStyle(compact)
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val theme =
        ClerkTheme(
            colors =
                ClerkColors(
                    primary = colors.primary,
                    primaryForeground = colors.onPrimary,
                    background = colors.background,
                    foreground = colors.onBackground,
                    input = colors.surface,
                    inputForeground = colors.onSurface,
                    muted = colors.surfaceVariant,
                    mutedForeground = colors.onSurfaceVariant,
                    border = colors.outline,
                    ring = colors.onSurface,
                    danger = colors.error,
                    secondaryButtonBackground = colors.surface,
                    secondaryButtonForeground = colors.onSurface,
                ),
            typography =
                ClerkTypography(
                    displaySmall = type.displaySmall,
                    headlineLarge = type.headlineLarge,
                    headlineMedium = type.headlineMedium,
                    headlineSmall = type.headlineSmall,
                    titleMedium = type.titleMedium,
                    titleSmall = type.titleSmall,
                    bodyLarge = type.bodyLarge,
                    bodyMedium = type.bodyMedium,
                    bodySmall = type.bodySmall,
                    labelMedium = type.labelMedium,
                    labelSmall = type.labelSmall,
                ),
        )
    Box(
        Modifier.fillMaxSize().safeDrawingPadding().padding(top = hostTop),
        contentAlignment = Alignment.TopCenter,
    ) {
        // AuthView fills its incoming constraints before applying its modifier.
        Box(Modifier.widthIn(max = maxHostWidth).fillMaxSize()) {
            AuthView(
                clerkTheme = theme,
                logo = {
                    EntryBrand(
                        compact,
                        Modifier.padding(bottom = logoBottom),
                        nameStyle = brandNameStyle,
                    )
                },
                isDismissible = false,
                persistIdentifiers = false,
                preferGoogleOneTap = false,
            )
        }
    }
}

private class WorkspaceSettingsReturn(
    pageState: MutableState<SettingsDestination?>,
    emailState: MutableState<Boolean>,
    featureSwitchesState: MutableState<Boolean>,
    creditBalanceRowState: MutableState<SettingsDestination?>,
) {
    var page by pageState
    var email by emailState
    var featureSwitches by featureSwitchesState
    var creditBalanceRow by creditBalanceRowState
}

@Composable
private fun WorkspaceSettingsContent(
    destination: SettingsDestination,
    viewportHeight: Dp,
    scroll: ScrollState,
    state: SessionUiState,
    workspaceId: String,
    workspace: WorkspaceMembership?,
    confirmedTimezone: String,
    open: (SettingsDestination) -> Unit,
    close: () -> Unit,
    openChat: (String) -> Boolean,
    switchWorkspace: (String) -> Unit,
    joinWorkspace: (WorkspaceInvitation) -> Unit,
    createWorkspace: () -> Unit,
    refreshWorkspaceChooser: () -> Unit,
    account: NativeAccount?,
    signOut: () -> Unit,
    appUpdates: @Composable (() -> Unit)?,
    notifications: @Composable (() -> Unit)?,
    pushDiagnostics: @Composable (() -> Unit)?,
    snackbar: SnackbarHostState,
    onFeedbackInOverlay: (Boolean) -> Unit,
    returnFocus: WorkspaceSettingsReturn,
) {
    val ready = state.ready
    val entries = state.ready?.entries ?: state.opening.entryModels()
    val settings = entries?.settings
    val settingsState = settings?.uiState?.collectAsStateWithLifecycle()?.value
    val creditState = settings?.creditBalance?.state?.collectAsStateWithLifecycle()?.value
    val showDeveloperOptions = settingsState?.conversationOptions?.value?.debug == true
    val developerOptionsUnavailable =
        settingsState != null &&
            (settingsState.conversationOptions.value?.debug == false ||
                settingsState.conversationOptions.initialFailure)
    val showModelUsage = settingsState?.conversationOptions?.value?.usageSubscriptionTokens == true
    val modelUsageUnavailable =
        settingsState != null &&
            (settingsState.conversationOptions.value?.usageSubscriptionTokens == false ||
                settingsState.conversationOptions.initialFailure)
    val memberBalancesUnavailable =
        creditState != null &&
            (!creditState.showWorkspaceCredits ||
                creditState.orgMembers.value?.let { it.size <= 1 } == true)
    val feedbackScope = rememberCoroutineScope()
    val unavailableChatMessage = stringResource(UiR.string.history_missing)
    val tools = settings?.builtInTools
    val showBuiltInTools = settings == null || tools != null
    val proactive = settings?.proactive
    val workspaceName =
        ready?.organization?.name ?: workspace?.name ?: stringResource(R.string.auth_workspace)
    val actionsEnabled = ready != null
    val waitingForSettings = settings == null && state.working
    val interactive = LocalDestinationInteractive.current
    val startupReadFailed =
        state.stage == SessionStage.Unavailable &&
            !state.working &&
            state.opening !is OpeningWorkspace.Authorized
    if (interactive && settings != null) {
        WorkspaceSettingsFeedback(settings, ready?.preferences, snackbar, destination)
    }
    val rowFocus = remember { SettingsDestination.entries.associateWith { FocusRequester() } }
    val emailFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf<SettingsDestination?>(null) }
    fun focusFor(page: SettingsDestination) =
        Modifier.focusRequester(rowFocus.getValue(page)).onFocusChanged {
            if (it.isFocused) focused = page else if (focused == page) focused = null
        }
    fun openPage(page: SettingsDestination) {
        returnFocus.email = false
        when {
            page == SettingsDestination.FeatureSwitches -> {
                returnFocus.featureSwitches = page == focused
            }
            destination == SettingsDestination.CreditBalance &&
                (page == SettingsDestination.MemberCreditBalances ||
                    page == SettingsDestination.CreditUsage) -> {
                returnFocus.creditBalanceRow = page.takeIf { it == focused }
            }
            else -> returnFocus.page = page.takeIf { it == focused }
        }
        open(page)
    }
    LaunchedWhenInteractive(
        destination,
        settings,
        waitingForSettings,
        developerOptionsUnavailable,
        modelUsageUnavailable,
        memberBalancesUnavailable,
    ) {
        if (
            destination in
                setOf(
                    SettingsDestination.DeveloperOptions,
                    SettingsDestination.FeatureSwitches,
                ) && (developerOptionsUnavailable || (settings == null && !waitingForSettings))
        ) {
            returnFocus.featureSwitches = false
            returnFocus.page = SettingsDestination.Account
            open(SettingsDestination.Overview)
        } else if (
            destination == SettingsDestination.ModelUsage &&
                (modelUsageUnavailable || (settings == null && !waitingForSettings))
        ) {
            returnFocus.page = SettingsDestination.ModelAccounts
            open(SettingsDestination.Overview)
        } else if (
            destination == SettingsDestination.MemberCreditBalances &&
                (memberBalancesUnavailable || (settings == null && !waitingForSettings))
        ) {
            returnFocus.creditBalanceRow = SettingsDestination.CreditUsage
            open(SettingsDestination.CreditBalance)
        }
    }
    val hasPageContent =
        when (destination) {
            SettingsDestination.ModelAccounts,
            SettingsDestination.ModelUsage,
            SettingsDestination.CreditBalance,
            SettingsDestination.MemberCreditBalances,
            SettingsDestination.CreditUsage -> settings != null
            SettingsDestination.BuiltInTools -> tools != null
            SettingsDestination.ProactiveServices -> proactive != null
            SettingsDestination.FeatureSwitches -> settings != null
            else -> true
        }
    // Back can reactivate the same settings page before its exit finishes.
    LaunchedWhileInteractive(destination) {
        if (destination == SettingsDestination.DeveloperOptions && returnFocus.featureSwitches) {
            rowFocus.getValue(SettingsDestination.FeatureSwitches).requestFocus()
            returnFocus.featureSwitches = false
        }
        if (destination == SettingsDestination.CreditBalance) {
            if (hasPageContent || waitingForSettings) {
                returnFocus.creditBalanceRow?.let { row ->
                    val target =
                        if (
                            row == SettingsDestination.MemberCreditBalances &&
                                (creditState?.usagePack?.value == null ||
                                    !creditState.showMemberCreditBalances)
                        ) {
                            SettingsDestination.CreditUsage
                        } else row
                    rowFocus.getValue(target).requestFocus()
                }
            }
            returnFocus.creditBalanceRow = null
        }
        if (destination == SettingsDestination.Overview) {
            if (returnFocus.email) emailFocus.requestFocus()
            else
                returnFocus.page?.let { page ->
                    val rowAvailable =
                        when (page) {
                            SettingsDestination.BuiltInTools -> showBuiltInTools
                            SettingsDestination.DeveloperOptions -> showDeveloperOptions
                            SettingsDestination.ModelUsage -> showModelUsage
                            else -> true
                        }
                    if (rowAvailable) {
                        rowFocus.getValue(page).requestFocus()
                    }
                }
            returnFocus.email = false
            returnFocus.page = null
        }
    }
    if (!hasPageContent && !waitingForSettings) {
        ContentReadFailure(
            UiR.string.chat_list_first_load_failed,
            Modifier.fillMaxWidth().heightIn(min = viewportHeight),
        )
        return
    }
    when (destination) {
        SettingsDestination.OpenSourceLicenses,
        SettingsDestination.OpenSourceLicenseDetail -> Unit // The app shell owns the offline pages.
        SettingsDestination.ModelAccounts,
        SettingsDestination.CreditBalance,
        SettingsDestination.MemberCreditBalances ->
            WorkspaceSettingsDataPage(
                destination = destination,
                workspace = workspaceName,
                model = settings,
                viewportHeight = viewportHeight,
                snackbar = snackbar,
                webOrigin = BuildConfig.WEB_ORIGIN,
                actionsEnabled = actionsEnabled,
                startupReadFailed = startupReadFailed,
                onOpenMemberBalances = { openPage(SettingsDestination.MemberCreditBalances) },
                onOpenCreditUsage = { openPage(SettingsDestination.CreditUsage) },
                rowFocusModifier = ::focusFor,
            )
        SettingsDestination.CreditUsage ->
            CreditUsagePage(
                workspaceName = workspaceName,
                model = settings?.creditUsage,
                timezone = confirmedTimezone,
                showTeamTab = creditState?.showWorkspaceCredits == true,
                orgMembers = creditState?.orgMembers?.value.orEmpty(),
                scroll = scroll,
                onOpenChat = { threadId ->
                    if (!openChat(threadId)) {
                        feedbackScope.launch {
                            snackbar.showFeedbackFailure(unavailableChatMessage)
                        }
                    }
                },
                startupReadFailed = startupReadFailed,
            )
        SettingsDestination.ModelUsage -> {
            if (showModelUsage) {
                ModelUsagePage(
                    workspaceName = workspaceName,
                    model = settings.modelUsage,
                    timezone = confirmedTimezone,
                    startupReadFailed = startupReadFailed,
                )
            }
        }
        SettingsDestination.Account ->
            AccountSettings(
                account,
                state.entryFailure == SessionEntryFailure.SignOut,
                settingsWebClick(BuildConfig.WEB_ORIGIN, "preference", snackbar),
                signOut,
            )
        SettingsDestination.DeveloperOptions -> {
            if (showDeveloperOptions) {
                DeveloperOptionsPage(
                    snackbar,
                    pushDiagnostics = pushDiagnostics,
                    featureSwitches = {
                        SettingsGroup {
                            SettingsRow(
                                stringResource(SettingsR.string.settings_feature_switches),
                                leading = {},
                                modifier = focusFor(SettingsDestination.FeatureSwitches),
                                onClick = { openPage(SettingsDestination.FeatureSwitches) },
                            )
                        }
                    },
                )
            }
        }
        SettingsDestination.FeatureSwitches -> {
            if (showDeveloperOptions) {
                ai.okou.android.settings.FeatureSwitchPage(
                    settings.featureSwitches,
                    actionsEnabled,
                    viewportHeight,
                )
            }
        }
        SettingsDestination.BuiltInTools ->
            BuiltInToolsPage(
                workspaceName,
                tools,
                snackbar,
                actionsEnabled = actionsEnabled,
                startupReadFailed = startupReadFailed,
                onFeedbackInOverlay = onFeedbackInOverlay,
            )
        SettingsDestination.ProactiveServices ->
            ProactiveSettingsPage(
                workspaceName,
                proactive,
                ready?.preferences,
                actionsEnabled,
                startupReadFailed,
            )
        SettingsDestination.Overview,
        SettingsDestination.Instructions -> {
            val instructionsOpen = destination == SettingsDestination.Instructions
            val preferenceModel = ready?.preferences
            SettingsScreen(
                appUpdates = appUpdates,
                notifications = notifications,
                workspacePreferences = {
                    MemberPreferencesSettings(preferenceModel, state.cachedPreferences)
                    if (state.stage == SessionStage.Unavailable && !state.working) {
                        SettingsDetailStatus(stringResource(R.string.auth_unavailable))
                    }
                },
                workspace = {
                    WorkspaceSettings(
                        workspaceId,
                        workspace,
                        state,
                        switchWorkspace,
                        joinWorkspace,
                        createWorkspace,
                        refreshWorkspaceChooser,
                    ) {
                        SettingsRow(
                            stringResource(SettingsR.string.settings_credit_balance),
                            leading = { SettingsIcon(R.drawable.ic_paid) },
                            modifier = focusFor(SettingsDestination.CreditBalance),
                            onClick = { openPage(SettingsDestination.CreditBalance) },
                        )
                        HorizontalDivider()
                        SettingsRow(
                            stringResource(SettingsR.string.settings_credit_usage),
                            leading = { SettingsIcon(UiR.drawable.okou_ic_history) },
                            modifier = focusFor(SettingsDestination.CreditUsage),
                            onClick = { openPage(SettingsDestination.CreditUsage) },
                        )
                    }
                },
                models = {
                    DefaultModelSetting(
                        ready?.settings?.defaultModel,
                        snackbar,
                        onFeedbackInOverlay,
                        fallbackFocus = rowFocus.getValue(SettingsDestination.ModelAccounts),
                    )
                    SettingsRow(
                        stringResource(SettingsR.string.settings_model_accounts),
                        leading = { SettingsIcon(R.drawable.ic_account_circle) },
                        modifier = focusFor(SettingsDestination.ModelAccounts),
                        onClick = { openPage(SettingsDestination.ModelAccounts) },
                    )
                    if (showModelUsage) {
                        HorizontalDivider()
                        SettingsRow(
                            stringResource(SettingsR.string.settings_model_usage),
                            leading = { SettingsIcon(UiR.drawable.okou_ic_monitoring) },
                            modifier = focusFor(SettingsDestination.ModelUsage),
                            onClick = { openPage(SettingsDestination.ModelUsage) },
                        )
                    }
                },
                tools =
                    if (showBuiltInTools) {
                        {
                            SettingsRow(
                                stringResource(SettingsR.string.settings_built_in_tools),
                                leading = { SettingsIcon(R.drawable.ic_home_repair_service) },
                                modifier = focusFor(SettingsDestination.BuiltInTools),
                                onClick = { openPage(SettingsDestination.BuiltInTools) },
                            )
                        }
                    } else null,
                myOkou = {
                    InstructionsSetting(instructionsOpen, true) {
                        open(SettingsDestination.Instructions)
                    }
                    if (settings == null || settings.proactive != null) {
                        HorizontalDivider()
                        SettingsRow(
                            stringResource(SettingsR.string.settings_proactive_services),
                            leading = { SettingsIcon(R.drawable.ic_auto_awesome) },
                            modifier = focusFor(SettingsDestination.ProactiveServices),
                            onClick = { openPage(SettingsDestination.ProactiveServices) },
                        )
                    }
                },
                account = {
                    SettingsSection(stringResource(UiR.string.settings_account)) {
                        SettingsGroup {
                            SettingsRow(
                                stringResource(SettingsR.string.settings_account_security),
                                leading = { SettingsIcon(R.drawable.ic_verified_user) },
                                modifier = focusFor(SettingsDestination.Account),
                                onClick = { openPage(SettingsDestination.Account) },
                            )
                            HorizontalDivider()
                            EmailSubscriptionSetting(
                                settings?.emailSubscription,
                                modifier = Modifier.focusRequester(emailFocus),
                                actionsEnabled = actionsEnabled,
                                startupReadFailed = startupReadFailed,
                            ) { restoreEmailFocus ->
                                returnFocus.page = null
                                returnFocus.email = restoreEmailFocus
                                open(SettingsDestination.Account)
                            }
                        }
                    }
                },
                developerOptions =
                    if (showDeveloperOptions) {
                        {
                            SettingsRow(
                                stringResource(SettingsR.string.settings_developer_options),
                                leading = { SettingsIcon(R.drawable.ic_code) },
                                modifier = focusFor(SettingsDestination.DeveloperOptions),
                                onClick = { openPage(SettingsDestination.DeveloperOptions) },
                            )
                        }
                    } else null,
                about = {
                    SettingsRow(
                        stringResource(SettingsR.string.settings_open_source_licenses),
                        leading = { SettingsIcon(UiR.drawable.okou_ic_description) },
                        modifier = focusFor(SettingsDestination.OpenSourceLicenses),
                        onClick = { openPage(SettingsDestination.OpenSourceLicenses) },
                    )
                },
            )
            if (instructionsOpen) {
                PersonalInstructionsSettings(
                    entries?.instructions,
                    close,
                    actionsEnabled = actionsEnabled,
                    startupReadFailed = startupReadFailed,
                )
            }
        }
    }
}

@StringRes
private fun workspacePreparationMessage(state: SessionUiState): Int? =
    when {
        !state.working -> null
        state.stage == SessionStage.Unavailable -> UiR.string.chat_list_first_load_failed
        else -> R.string.auth_preparing_workspace
    }

@Composable
private fun WorkspaceStartupRecovery(
    signOut: () -> Unit,
    signOutFailed: Boolean,
) {
    Column {
        Text(
            stringResource(R.string.auth_unavailable),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        SettingsTrigger(content = { dismiss -> SignOutConfirmation(dismiss, signOut) }) {
            modifier,
            open ->
            OkouActionButton(
                label = stringResource(R.string.auth_sign_out),
                onClick = open,
                modifier = modifier,
                treatment = OkouActionTreatment.Text,
            )
        }
        if (signOutFailed) SignOutFailure(Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun WorkspaceSettings(
    workspaceId: String,
    workspace: WorkspaceMembership?,
    state: SessionUiState,
    chooseWorkspace: (String) -> Unit,
    acceptInvitation: (WorkspaceInvitation) -> Unit,
    createWorkspace: () -> Unit,
    refreshWorkspaceChooser: () -> Unit,
    creditRow: @Composable () -> Unit,
) {
    val enabled = !state.signingOut
    val label = stringResource(R.string.auth_workspace)
    val message = workspacePreparationMessage(state)
    val subtitle =
        if (message == null) label.takeIf { workspace != null } else stringResource(message)
    SettingsGroup {
        SettingsTrigger(
            enabled = enabled,
            content = { dismiss ->
                WorkspaceChooser(
                    workspaceId,
                    state.memberships,
                    state.workspaceSwitch,
                    state.ready != null,
                    chooseWorkspace,
                    dismiss,
                    invitations = state.invitations,
                    canCreateWorkspace = state.canCreateWorkspace,
                    acceptInvitation = acceptInvitation,
                    createWorkspace = createWorkspace,
                    onOpen = refreshWorkspaceChooser,
                )
            },
        ) { modifier, open ->
            SettingsRow(
                workspace?.name ?: label,
                leading = {
                    WorkspaceLogo(workspaceId, workspace?.name, workspace?.uploadedImageUrl, 40.dp)
                },
                modifier =
                    if (message == null) modifier
                    else modifier.semantics { liveRegion = LiveRegionMode.Polite },
                supportingText = subtitle,
                onClick = open,
                enabled = enabled,
            )
        }
        HorizontalDivider()
        creditRow()
    }
}

@Composable
private fun InstructionsSetting(
    instructionsOpen: Boolean,
    enabled: Boolean,
    openInstructions: () -> Unit,
) {
    val instructionsFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var restoreFocus by rememberSettingsFlag()
    LaunchedWhenInteractive(instructionsOpen, enabled, restoreFocus) {
        if (!instructionsOpen && restoreFocus && enabled) {
            restoreFocus = false
            instructionsFocus.requestFocus()
        }
    }
    SettingsRow(
        stringResource(SettingsR.string.instructions_title),
        leading = { SettingsIcon(R.drawable.ic_edit) },
        modifier =
            Modifier.focusRequester(instructionsFocus).onFocusChanged { focused = it.isFocused },
        enabled = enabled,
        onClick = {
            restoreFocus = focused
            openInstructions()
        },
    )
}

@Composable
private fun AccountSettings(
    account: NativeAccount?,
    signOutFailed: Boolean,
    openOnWeb: () -> Unit,
    signOut: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsGroup {
            if (account != null) {
                SettingsRow(
                    stringResource(SettingsR.string.settings_account_email),
                    leading = { SettingsIcon(UiR.drawable.okou_ic_mail) },
                    value = account.email,
                    valueMaxWidth = 192.dp,
                )
                HorizontalDivider()
            }
            SettingsRow(
                stringResource(SettingsR.string.settings_account_web),
                leading = { SettingsIcon(R.drawable.ic_verified_user) },
                trailingIcon = UiR.drawable.okou_ic_open_in_new,
                onClick = openOnWeb,
            )
            HorizontalDivider()
            SettingsTrigger(content = { dismiss -> SignOutConfirmation(dismiss, signOut) }) {
                modifier,
                open ->
                SettingsRow(
                    stringResource(R.string.auth_sign_out),
                    leading = { SettingsIcon(R.drawable.ic_logout) },
                    modifier = modifier,
                    onClick = open,
                    showChevron = false,
                )
            }
        }
        if (signOutFailed) SignOutFailure(Modifier.padding(horizontal = 8.dp))
    }
}

@Composable
private fun SignOutFailure(modifier: Modifier) {
    Text(
        stringResource(R.string.auth_sign_out_failed),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun WorkspaceAvatar(
    workspaceId: String,
    workspace: WorkspaceMembership?,
    state: SessionUiState,
    chooseWorkspace: (String) -> Unit,
    acceptInvitation: (WorkspaceInvitation) -> Unit,
    createWorkspace: () -> Unit,
    refreshWorkspaceChooser: () -> Unit,
    restoreFocus: Boolean,
    onRestored: () -> Unit,
    dismissToken: Int = 0,
) {
    val size = workspaceSearchControlHeight()
    val enabled = !state.signingOut
    val label = stringResource(R.string.auth_switch_workspace)
    val destinationFocus = remember { FocusRequester() }
    SettingsTrigger(
        enabled = enabled,
        dismissToken = dismissToken,
        content = { dismiss ->
            WorkspaceChooser(
                workspaceId,
                state.memberships,
                state.workspaceSwitch,
                state.ready != null,
                chooseWorkspace,
                dismiss,
                invitations = state.invitations,
                canCreateWorkspace = state.canCreateWorkspace,
                acceptInvitation = acceptInvitation,
                createWorkspace = createWorkspace,
                onOpen = refreshWorkspaceChooser,
            )
        },
    ) { modifier, open ->
        WithButtonFocusOutline(Color.Transparent) {
            IconButton(
                onClick = open,
                enabled = enabled,
                modifier =
                    Modifier.focusRequester(destinationFocus)
                        .then(modifier)
                        .size(size)
                        .updateFocusOutline(
                            CircleShape,
                            MaterialTheme.colorScheme.onSurface,
                            outlineInset = (-2).dp,
                        )
                        .semantics {
                            contentDescription = workspace?.name?.let { "$label, $it" } ?: label
                        },
            ) {
                WorkspaceLogo(workspaceId, workspace?.name, workspace?.uploadedImageUrl, size)
            }
        }
    }
    LaunchedWhenInteractive(restoreFocus, enabled) {
        if (restoreFocus && enabled) {
            destinationFocus.requestFocus()
            onRestored()
        }
    }
}

@Composable
internal fun WorkspaceChooser(
    currentId: String,
    memberships: List<WorkspaceMembership>,
    workspaceSwitch: WorkspaceSwitch?,
    canSwitch: Boolean,
    chooseWorkspace: (String) -> Unit,
    dismiss: () -> Unit,
    invitations: List<WorkspaceInvitation> = emptyList(),
    canCreateWorkspace: Boolean = false,
    acceptInvitation: (WorkspaceInvitation) -> Unit = {},
    createWorkspace: () -> Unit = {},
    onOpen: () -> Unit = {},
) {
    val currentOnOpen by rememberUpdatedState(onOpen)
    LaunchedWhenInteractive(canSwitch) { if (canSwitch) currentOnOpen() }
    var attemptedTarget by rememberWorkspaceSwitchTarget()
    val pending = workspaceSwitch?.failed == false
    val switchPendingDescription = stringResource(R.string.auth_switch_workspace_pending)
    val joinPendingDescription = stringResource(R.string.auth_join_workspace_pending)
    val createPendingDescription = stringResource(R.string.auth_create_workspace_pending)
    val failedSwitch = workspaceSwitch?.takeIf { it.failed && it.target == attemptedTarget }
    val initialIndex = memberships.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    SettingsChoicePanel(
        stringResource(R.string.auth_switch_workspace),
        dismiss,
        initialKey = memberships.getOrNull(initialIndex)?.id,
        isAvailable = { id ->
            memberships.any { it.id == id } ||
                invitations.any { invitationTargetKey(it.id) == id } ||
                (canCreateWorkspace && id == CREATE_WORKSPACE_TARGET)
        },
        selectionPending = pending,
    ) { position ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = false).selectableGroup(),
                state = scroll,
            ) {
                items(memberships, key = { it.id }) { workspace ->
                    val current = workspace.id == currentId
                    val switching = workspaceSwitch?.target == workspace.id && pending
                    SettingsChoiceRow(
                        workspace.name,
                        selected = current,
                        enabled = !pending && (current || canSwitch),
                        onClick = {
                            if (current) dismiss()
                            else {
                                attemptedTarget = workspace.id
                                chooseWorkspace(workspace.id)
                            }
                        },
                        modifier = position(workspace.id),
                        leading = {
                            WorkspaceLogo(
                                workspace.id,
                                workspace.name,
                                workspace.uploadedImageUrl,
                                40.dp,
                            )
                        },
                        selectionIndicator =
                            if (switching) {
                                {
                                    OkouCircularProgressIndicator(
                                        Modifier.size(20.dp).semantics {
                                            contentDescription = switchPendingDescription
                                            liveRegion = LiveRegionMode.Polite
                                        },
                                        strokeWidth = 2.dp,
                                    )
                                }
                            } else null,
                    )
                }
                if (invitations.isNotEmpty()) {
                    if (memberships.isNotEmpty()) {
                        item(key = "workspace-divider:invitations") {
                            HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        }
                    }
                    items(invitations, key = { invitationTargetKey(it.id) }) { invitation ->
                        val targetKey = invitationTargetKey(invitation.id)
                        val joining = workspaceSwitch?.target == targetKey && pending
                        SettingsChoiceRow(
                            invitation.workspaceName,
                            selected = false,
                            enabled = !pending && canSwitch,
                            onClick = {
                                attemptedTarget = targetKey
                                acceptInvitation(invitation)
                            },
                            modifier = position(targetKey),
                            leading = {
                                WorkspaceLogo(
                                    invitation.workspaceId,
                                    invitation.workspaceName,
                                    invitation.uploadedImageUrl,
                                    40.dp,
                                )
                            },
                            trailing =
                                if (!joining) {
                                    { contentColor ->
                                        Text(
                                            stringResource(R.string.auth_join_workspace),
                                            style = MaterialTheme.typography.labelLarge,
                                            color =
                                                if (!pending && canSwitch)
                                                    MaterialTheme.colorScheme.primary
                                                else contentColor,
                                        )
                                    }
                                } else null,
                            selectionIndicator =
                                if (joining) {
                                    {
                                        OkouCircularProgressIndicator(
                                            Modifier.size(20.dp).semantics {
                                                contentDescription = joinPendingDescription
                                                liveRegion = LiveRegionMode.Polite
                                            },
                                            strokeWidth = 2.dp,
                                        )
                                    }
                                } else null,
                            selectable = false,
                        )
                    }
                }
                if (canCreateWorkspace) {
                    if (memberships.isNotEmpty() || invitations.isNotEmpty()) {
                        item(key = "workspace-divider:create") {
                            HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        }
                    }
                    item(key = CREATE_WORKSPACE_TARGET) {
                        val creating = workspaceSwitch?.target == CREATE_WORKSPACE_TARGET && pending
                        SettingsChoiceRow(
                            stringResource(R.string.auth_create_workspace),
                            selected = false,
                            enabled = !pending && canSwitch,
                            onClick = {
                                attemptedTarget = CREATE_WORKSPACE_TARGET
                                createWorkspace()
                            },
                            modifier = position(CREATE_WORKSPACE_TARGET),
                            leading = {
                                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                                    Icon(
                                        painterResource(UiR.drawable.okou_ic_add),
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            },
                            selectionIndicator =
                                if (creating) {
                                    {
                                        OkouCircularProgressIndicator(
                                            Modifier.size(20.dp).semantics {
                                                contentDescription = createPendingDescription
                                                liveRegion = LiveRegionMode.Polite
                                            },
                                            strokeWidth = 2.dp,
                                        )
                                    }
                                } else null,
                            selectable = false,
                        )
                    }
                }
            }
            if (failedSwitch != null) {
                val failureMessage =
                    when (failedSwitch.kind) {
                        WorkspaceSwitchKind.Switch -> R.string.auth_switch_workspace_failed
                        WorkspaceSwitchKind.Join -> R.string.auth_join_workspace_failed
                        WorkspaceSwitchKind.Create -> R.string.auth_create_workspace_failed
                    }
                Text(
                    stringResource(failureMessage),
                    Modifier.padding(horizontal = 16.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

private fun restoreWorkspaceAvatarFocus(switchTarget: String?, workspaceId: String): Boolean {
    if (switchTarget == workspaceId) return true
    val prefix = "$CREATE_WORKSPACE_TARGET:"
    if (switchTarget == null || !switchTarget.startsWith(prefix)) return false
    return switchTarget != "$prefix$workspaceId"
}
