package ai.okou.android.auth

import ai.okou.android.ContentReadFailure
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalWorkspaceFeedbackRequest
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouApp
import ai.okou.android.OkouAppConfig
import ai.okou.android.OkouAppHost
import ai.okou.android.OkouAppModels
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouThemeMode
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.R
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsScreen
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsTrigger
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceFeedbackRequest
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.LocalConversationBuiltInCards
import ai.okou.android.chat.LocalConversationCardModelsPending
import ai.okou.android.chat.LocalConversationMathRenderer
import ai.okou.android.chat.RaTeXMathRenderer
import ai.okou.android.chat.WorkspaceRealtimeLifecycle
import ai.okou.android.chat.rememberChatCameraCapture
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.okouFloatingContainer
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.entry.WorkspaceAppEntry
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.instructions.PersonalInstructionsSettings
import ai.okou.android.preferences.MemberPreferencesSettings
import ai.okou.android.preferences.toUiColorPalette
import ai.okou.android.preferences.toUiThemeMode
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.push.WorkspaceNotificationTap
import ai.okou.android.rememberSystemTimeFormatRevision
import ai.okou.android.restoreFocusIfKeyboard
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
import ai.okou.android.share.IncomingShare
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.state.rememberSavedKey
import ai.okou.android.state.rememberSavedNullableEnum
import ai.okou.android.state.rememberWorkspacePresentationState
import ai.okou.android.updateFocusOutline
import ai.okou.android.web.AuthenticatedWebSessionScope
import ai.okou.android.web.LocalAuthenticatedWebOpener
import ai.okou.android.web.rememberAuthenticatedWebOpener
import ai.okou.android.workspaceSearchControlHeight
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.clerk.api.ui.ClerkColors
import com.clerk.api.ui.ClerkDesign
import com.clerk.api.ui.ClerkTheme
import com.clerk.api.ui.ClerkTypography
import kotlinx.coroutines.Job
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
    appUpdates: @Composable ((SnackbarHostState) -> Unit)? = null,
    notifications: @Composable (() -> Unit)? = null,
    pushDiagnostics: @Composable (() -> Unit)? = null,
    updateAvailable: Boolean = false,
    incomingShare: IncomingShare? = null,
    consumeIncomingShare: (String) -> IncomingShare? = { null },
    notificationTaps: NotificationTapInbox? = null,
    appEntries: AppEntryInbox? = null,
    notificationSwitchFailureId: String? = null,
    dismissNotificationSwitchFailure: (String) -> Unit = {},
    dismissHostOverlays: () -> Unit = {},
) {
    var switchTarget by rememberSavedKey()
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
        val switchFailureId = notificationSwitchFailureId?.takeUnless {
            state.signingOut ||
                state.stage == SessionStage.SignIn ||
                state.stage == SessionStage.UpdateRequired ||
                state.stage == SessionStage.AccessRemoved
        }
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
                    if (ready != null) WorkspaceRealtimeLifecycle(ready.updates)
                    val snackbar = remember { SnackbarHostState() }
                    val settingsReturn =
                        WorkspaceSettingsReturn(
                            rememberSavedNullableEnum<SettingsDestination>(),
                            rememberSavedBoolean(),
                            rememberSavedBoolean(),
                            rememberSavedBoolean(),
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
                    CompositionLocalProvider(
                        LocalWorkspaceAccount provides
                            account?.takeIf { it.userId == identity.userId },
                    ) {
                        OkouApp(
                            models =
                                OkouAppModels(
                                    chats = ready?.chats ?: opened?.chats,
                                    cachedStartupChats = cached?.chats,
                                    history = ready?.history ?: opened?.history ?: cached?.history,
                                    composer = activeComposer,
                                    controls = ready?.controls,
                                    projectExpansion =
                                        ready?.projectExpansion
                                            ?: opened?.projectExpansion
                                            ?: cached?.projectExpansion,
                                    recovery = ready?.recovery,
                                    sharing = ready?.sharing,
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
                                                ready?.organization?.name
                                                    ?: workspace?.name.orEmpty(),
                                                enabled = ready != null,
                                            )
                                        }
                                    },
                                    settingsVisibility = {
                                        destination,
                                        settingsMounted,
                                        fromSettings ->
                                        WorkspaceSettingsVisibility(
                                            settingsModel,
                                            destination,
                                            settingsMounted,
                                            fromSettings = fromSettings,
                                        )
                                        LaunchedEffect(destination) {
                                            settingsReturn.reconcile(destination)
                                        }
                                    },
                                    conversationDebugVisibility = { visible ->
                                        ConversationDebugVisibility(settingsModel, visible)
                                    },
                                    consumeIncomingShare = consumeIncomingShare,
                                ),
                            config =
                                OkouAppConfig(
                                    sessionStage = state.stage,
                                    workflowDirectoryReadAnnouncements =
                                        entries?.workflowDirectoryReadAnnouncements,
                                    workflowDetailReadAnnouncements =
                                        entries?.workflowDetailReadAnnouncements,
                                    workflowTimezone = preferences?.timezone ?: confirmedTimezone,
                                    feedbackInOverlay = feedbackInOverlay,
                                    debugRunLinksEnabled = switches?.debug == true,
                                    htmlPreviewEnabled = switches?.markdownHtmlPreview == true,
                                    chatFormsEnabled = switches?.chatForms == true,
                                    mediaGalleryEnabled = switches?.chatMediaGallery == true,
                                    actionOrgId = identity.workspaceId,
                                    actionUserId = identity.userId,
                                    workspaceName = ready?.organization?.name ?: workspace?.name,
                                    computerLimit = ready?.organization?.computerLimit?.toInt(),
                                    isWorkspaceAdmin =
                                        ready?.organization?.role?.let {
                                            it == OrganizationRole.ADMIN
                                        } ?: (workspace?.role == "org:admin"),
                                    updateAvailable = updateAvailable,
                                    incomingShare =
                                        incomingShare.takeUnless {
                                            startupRecovery != null ||
                                                workspaceSwitch?.failed == false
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
                    val switchFailure = switchFailureId?.let { id ->
                        val message = stringResource(R.string.auth_switch_workspace_failed)
                        val dismiss by rememberUpdatedState(dismissNotificationSwitchFailure)
                        remember(id, message) {
                            WorkspaceFeedbackRequest(message) { dismiss(id) }
                        }
                    }
                    CompositionLocalProvider(
                        LocalWorkspaceFeedbackRequest provides switchFailure,
                        LocalConversationMathRenderer provides mathRenderer,
                        LocalConversationCardModelsPending provides
                            (ready == null && cached != null),
                        LocalConversationActionCards provides actionCards,
                        LocalConversationBuiltInCards provides actionCards?.builtInCards,
                        LocalAuthenticatedWebOpener provides authenticatedWebOpener,
                    ) {
                        presentation.SaveableStateProvider("workspace", workspaceContent)
                    }
                }
            }
        }
        if (state.signingOut || identity == null) {
            if (state.stage == SessionStage.SignIn && !state.signingOut) {
                NativeAuthentication(viewModel { NativeAuthModel(ClerkNativeAuthService()) })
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
        if (identity == null && switchFailureId != null) {
            val snackbar = remember { SnackbarHostState() }
            PaneFeedbackFailure(
                snackbar,
                switchFailureId,
                stringResource(R.string.auth_switch_workspace_failed),
            ) {
                dismissNotificationSwitchFailure(switchFailureId)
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

/**
 * Okou's look for the pages Clerk draws: the extra sign-in steps and the account profile. [line] is
 * the ink of Clerk's borders, which it draws at 6 to 11 %: the page color hides those around the
 * fields and buttons, and the profile passes ink for the dividers between its rows.
 */
@Composable
internal fun okouClerkTheme(
    muted: Color = MaterialTheme.colorScheme.surfaceVariant,
    line: Color = MaterialTheme.colorScheme.background,
): ClerkTheme {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val okou = LocalOkouColors.current
    return ClerkTheme(
        colors =
            ClerkColors( // Sign-in's Continue is the brand commit: amber with an ink label, as on
                // iOS.
                primary = okou.primaryAction,
                primaryForeground = okou.onPrimaryAction,
                background = colors.background,
                foreground =
                    colors.onBackground, // Fields and provider buttons are tonal fills with no
                // outline, as in the app.
                input = okou.fieldFill.compositeOver(colors.background),
                inputForeground = colors.onSurface,
                muted = muted,
                mutedForeground = colors.onSurfaceVariant,
                border = line,
                ring = colors.onSurface,
                danger = colors.error,
                secondaryButtonBackground = okou.tonalFill.compositeOver(colors.background),
                secondaryButtonForeground = colors.onSurface,
                shadow = Color.Transparent,
            ), // iOS rounds the provider buttons, field and Continue at the control radius.
        design = ClerkDesign(borderRadius = OkouRadius.control),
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
}

private enum class ReturnTargetReadiness {
    Ready,
    Waiting,
    Retired,
}

private class WorkspaceSettingsReturn(
    pageState: MutableState<SettingsDestination?>,
    emailState: MutableState<Boolean>,
    featureSwitchesState: MutableState<Boolean>,
    memberBalancesState: MutableState<Boolean>,
) {
    var page by pageState
    var email by emailState
    var featureSwitches by featureSwitchesState
    var memberBalances by memberBalancesState

    fun reconcile(destination: SettingsDestination?) {
        if (destination == null) {
            page = null
            email = false
            featureSwitches = false
            memberBalances = false
            return
        }
        if (
            destination != SettingsDestination.DeveloperOptions &&
                destination != SettingsDestination.FeatureSwitches
        ) {
            featureSwitches = false
        }
        if (
            destination != SettingsDestination.CreditBalance &&
                destination != SettingsDestination.MemberCreditBalances
        ) {
            memberBalances = false
        }
        if (
            destination != SettingsDestination.Overview &&
                destination != SettingsDestination.Account
        ) {
            email = false
        }
        val target = page
        if (
            target != null &&
                destination != SettingsDestination.Overview &&
                !destination.belongsToOverviewOrigin(target)
        ) {
            page = null
        }
    }
}

private fun SettingsDestination.belongsToOverviewOrigin(origin: SettingsDestination): Boolean =
    when (origin) {
        SettingsDestination.DeveloperOptions ->
            this == SettingsDestination.DeveloperOptions ||
                this == SettingsDestination.FeatureSwitches
        SettingsDestination.CreditBalance ->
            this == SettingsDestination.CreditBalance ||
                this == SettingsDestination.MemberCreditBalances
        SettingsDestination.OpenSourceLicenses ->
            this == SettingsDestination.OpenSourceLicenses ||
                this == SettingsDestination.OpenSourceLicenseDetail
        else -> this == origin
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
    openChat: suspend (String) -> String?,
    switchWorkspace: (String) -> Unit,
    joinWorkspace: (WorkspaceInvitation) -> Unit,
    createWorkspace: () -> Unit,
    refreshWorkspaceChooser: () -> Unit,
    account: NativeAccount?,
    signOut: () -> Unit,
    appUpdates: @Composable ((SnackbarHostState) -> Unit)?,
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
    val tools = settings?.builtInTools
    val showBuiltInTools = settings == null || tools != null
    val proactive = settings?.proactive
    val showProactiveServices = settings == null || proactive != null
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
    val focusManager = LocalFocusManager.current
    val rowFocus = remember { SettingsDestination.entries.associateWith { FocusRequester() } }
    val emailFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf<SettingsDestination?>(null) }
    var emailFocused by remember { mutableStateOf(false) }
    var pageHasFocus by remember { mutableStateOf(false) }
    fun focusFor(page: SettingsDestination) =
        Modifier.focusRequester(rowFocus.getValue(page)).onFocusChanged {
            if (it.isFocused) focused = page else if (focused == page) focused = null
        }
    fun openPage(page: SettingsDestination) {
        if (focused == page) focusManager.clearFocus()
        when (page) {
            SettingsDestination.FeatureSwitches -> returnFocus.featureSwitches = true
            SettingsDestination.MemberCreditBalances -> returnFocus.memberBalances = true
            else -> {
                returnFocus.email = false
                returnFocus.page = page
            }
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
                setOf(SettingsDestination.DeveloperOptions, SettingsDestination.FeatureSwitches) &&
                (developerOptionsUnavailable || (settings == null && !waitingForSettings))
        ) {
            returnFocus.featureSwitches = false
            returnFocus.email = false
            returnFocus.page = SettingsDestination.Account
            open(SettingsDestination.Overview)
        } else if (
            destination == SettingsDestination.ModelUsage &&
                (modelUsageUnavailable || (settings == null && !waitingForSettings))
        ) {
            returnFocus.email = false
            returnFocus.page = SettingsDestination.ModelAccounts
            open(SettingsDestination.Overview)
        } else if (
            destination == SettingsDestination.MemberCreditBalances &&
                (memberBalancesUnavailable || (settings == null && !waitingForSettings))
        ) {
            returnFocus.memberBalances = false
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
    val memberBalancesRowReady =
        hasPageContent &&
            creditState?.usagePack?.value != null &&
            creditState.showMemberCreditBalances
    val memberBalancesRowRetired =
        (!hasPageContent && !waitingForSettings) ||
            startupReadFailed ||
            memberBalancesUnavailable ||
            (creditState != null &&
                (creditState.usagePack.initialFailure ||
                    creditState.memberCredits.initialFailure ||
                    creditState.orgMembers.initialFailure))
    val returnReadiness =
        when {
            destination == SettingsDestination.DeveloperOptions && returnFocus.featureSwitches ->
                when {
                    showDeveloperOptions -> ReturnTargetReadiness.Ready
                    startupReadFailed ||
                        developerOptionsUnavailable ||
                        (settings == null && !waitingForSettings) -> ReturnTargetReadiness.Retired
                    else -> ReturnTargetReadiness.Waiting
                }
            destination == SettingsDestination.CreditBalance && returnFocus.memberBalances ->
                when {
                    memberBalancesRowReady -> ReturnTargetReadiness.Ready
                    memberBalancesRowRetired -> ReturnTargetReadiness.Retired
                    else -> ReturnTargetReadiness.Waiting
                }
            destination == SettingsDestination.Overview && returnFocus.email ->
                ReturnTargetReadiness.Ready
            destination == SettingsDestination.Overview && returnFocus.page != null ->
                when (returnFocus.page) {
                    SettingsDestination.BuiltInTools ->
                        if (showBuiltInTools) ReturnTargetReadiness.Ready
                        else ReturnTargetReadiness.Retired
                    SettingsDestination.ProactiveServices ->
                        if (showProactiveServices) ReturnTargetReadiness.Ready
                        else ReturnTargetReadiness.Retired
                    SettingsDestination.DeveloperOptions ->
                        when {
                            showDeveloperOptions -> ReturnTargetReadiness.Ready
                            startupReadFailed ||
                                developerOptionsUnavailable ||
                                (settings == null && !waitingForSettings) ->
                                ReturnTargetReadiness.Retired
                            else -> ReturnTargetReadiness.Waiting
                        }
                    SettingsDestination.ModelUsage ->
                        when {
                            showModelUsage -> ReturnTargetReadiness.Ready
                            startupReadFailed ||
                                modelUsageUnavailable ||
                                (settings == null && !waitingForSettings) ->
                                ReturnTargetReadiness.Retired
                            else -> ReturnTargetReadiness.Waiting
                        }
                    SettingsDestination.CreditBalance,
                    SettingsDestination.CreditUsage,
                    SettingsDestination.ModelAccounts,
                    SettingsDestination.Instructions,
                    SettingsDestination.Account,
                    SettingsDestination.OpenSourceLicenses -> ReturnTargetReadiness.Ready
                    else -> ReturnTargetReadiness.Retired
                }
            else -> null
        }
    val inputMode = LocalInputModeManager.current
    val waitingFocusedElsewhere =
        returnReadiness == ReturnTargetReadiness.Waiting &&
            (pageHasFocus || focused != null || emailFocused)
    // Back can reactivate the same settings page before its exit finishes.
    LaunchedWhileInteractive(destination, returnReadiness, waitingFocusedElsewhere) {
        if (waitingFocusedElsewhere || returnReadiness == ReturnTargetReadiness.Retired) {
            when (destination) {
                SettingsDestination.DeveloperOptions -> returnFocus.featureSwitches = false
                SettingsDestination.CreditBalance -> returnFocus.memberBalances = false
                SettingsDestination.Overview -> {
                    returnFocus.email = false
                    returnFocus.page = null
                }
                else -> Unit
            }
            return@LaunchedWhileInteractive
        }
        if (returnReadiness != ReturnTargetReadiness.Ready) return@LaunchedWhileInteractive
        fun restoreOrClear(requester: FocusRequester, currentlyFocused: Boolean) {
            if (inputMode.inputMode == InputMode.Touch) {
                if (currentlyFocused) focusManager.clearFocus()
            } else {
                requester.restoreFocusIfKeyboard(inputMode)
            }
        }
        when (destination) {
            SettingsDestination.DeveloperOptions -> {
                if (returnFocus.featureSwitches) {
                    returnFocus.featureSwitches = false
                    restoreOrClear(
                        rowFocus.getValue(SettingsDestination.FeatureSwitches),
                        focused == SettingsDestination.FeatureSwitches,
                    )
                }
            }
            SettingsDestination.CreditBalance -> {
                if (returnFocus.memberBalances) {
                    returnFocus.memberBalances = false
                    restoreOrClear(
                        rowFocus.getValue(SettingsDestination.MemberCreditBalances),
                        focused == SettingsDestination.MemberCreditBalances,
                    )
                }
            }
            SettingsDestination.Overview -> {
                if (returnFocus.email) {
                    returnFocus.email = false
                    returnFocus.page = null
                    restoreOrClear(emailFocus, emailFocused)
                } else {
                    val page = returnFocus.page
                    returnFocus.page = null
                    if (page != null) {
                        restoreOrClear(rowFocus.getValue(page), focused == page)
                    }
                }
            }
            else -> Unit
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
        SettingsDestination.Account,
        SettingsDestination.OpenSourceLicenses,
        SettingsDestination.OpenSourceLicenseDetail -> Unit // The app shell owns these pages.
        SettingsDestination.ModelAccounts,
        SettingsDestination.CreditBalance,
        SettingsDestination.MemberCreditBalances ->
            Box(Modifier.fillMaxWidth().onFocusChanged { pageHasFocus = it.hasFocus }) {
                WorkspaceSettingsDataPage(
                    destination = destination,
                    workspace = workspaceName,
                    model = settings,
                    viewportHeight = viewportHeight,
                    actionsEnabled = actionsEnabled,
                    startupReadFailed = startupReadFailed,
                    onOpenMemberBalances = { openPage(SettingsDestination.MemberCreditBalances) },
                    rowFocusModifier = ::focusFor,
                )
            }
        SettingsDestination.CreditUsage -> {
            val openUsageChatScope = rememberCoroutineScope()
            val openUsageChatJob = remember { arrayOfNulls<Job>(1) }
            CreditUsagePage(
                workspaceName = workspaceName,
                model = settings?.creditUsage,
                timezone = confirmedTimezone,
                showTeamTab = creditState?.showWorkspaceCredits == true,
                orgMembers = creditState?.orgMembers?.value.orEmpty(),
                scroll = scroll,
                onOpenChat = { threadId ->
                    openUsageChatJob[0]?.cancel()
                    openUsageChatJob[0] = openUsageChatScope.launch {
                        openChat(threadId)?.let { snackbar.showFeedbackFailure(it) }
                    }
                },
                startupReadFailed = startupReadFailed,
            )
        }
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
        SettingsDestination.DeveloperOptions -> {
            if (showDeveloperOptions) {
                DeveloperOptionsPage(
                    snackbar,
                    preferences = ready?.preferences,
                    pushDiagnostics = pushDiagnostics,
                    featureSwitches = {
                        SettingsGroup {
                            SettingsRow(
                                stringResource(SettingsR.string.settings_feature_switches),
                                leading = null,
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
            Column(
                Modifier.fillMaxWidth().onFocusChanged { pageHasFocus = it.hasFocus },
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                SettingsScreen(
                    profile = { SettingsProfileCard(account) },
                    appUpdates =
                        if (appUpdates == null) null
                        else {
                            { appUpdates(snackbar) }
                        },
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
                            WorkspaceCardDivider()
                            SettingsRow(
                                stringResource(SettingsR.string.settings_credit_balance),
                                leading = { WorkspaceCardIcon(R.drawable.ic_paid) },
                                modifier = focusFor(SettingsDestination.CreditBalance),
                                onClick = { openPage(SettingsDestination.CreditBalance) },
                            )
                            WorkspaceCardDivider()
                            SettingsRow(
                                stringResource(UiR.string.okou_credit_usage),
                                leading = { WorkspaceCardIcon(UiR.drawable.okou_ic_history) },
                                modifier = focusFor(SettingsDestination.CreditUsage),
                                onClick = { openPage(SettingsDestination.CreditUsage) },
                            )
                            WorkspaceCardDivider()
                            OpenOnWebRow(snackbar)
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
                            leading = { SettingsIcon(UiR.drawable.okou_ic_cpu) },
                            modifier = focusFor(SettingsDestination.ModelAccounts),
                            onClick = { openPage(SettingsDestination.ModelAccounts) },
                        )
                        if (showModelUsage) {
                            SettingsDivider()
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
                        SettingsRow(
                            stringResource(SettingsR.string.instructions_title),
                            leading = { SettingsIcon(R.drawable.ic_edit) },
                            modifier = focusFor(SettingsDestination.Instructions),
                            onClick = { openPage(SettingsDestination.Instructions) },
                        )
                        if (showProactiveServices) {
                            SettingsDivider()
                            SettingsRow(
                                stringResource(SettingsR.string.settings_proactive_services),
                                leading = { SettingsIcon(UiR.drawable.okou_ic_auto_awesome) },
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
                                    leading = { SettingsIcon(R.drawable.ic_account_circle) },
                                    modifier = focusFor(SettingsDestination.Account),
                                    supportingText = account?.email,
                                    onClick = { openPage(SettingsDestination.Account) },
                                )
                                SettingsDivider()
                                EmailSubscriptionSetting(
                                    settings?.emailSubscription,
                                    modifier =
                                        Modifier.focusRequester(emailFocus).onFocusChanged {
                                            emailFocused = it.isFocused
                                        },
                                    actionsEnabled = actionsEnabled,
                                    startupReadFailed = startupReadFailed,
                                ) {
                                    if (emailFocused) focusManager.clearFocus()
                                    returnFocus.page = null
                                    returnFocus.email = true
                                    open(SettingsDestination.Account)
                                }
                                SettingsDivider()
                                SignOutRow(signOut)
                            }
                            if (state.entryFailure == SessionEntryFailure.SignOut) {
                                // The tapped row ends the page, so its answer lands under the fold.
                                // Settings opened later, from its top, keeps its place.
                                val reveal = remember { BringIntoViewRequester() }
                                LaunchedEffect(reveal) {
                                    withFrameNanos {}
                                    if (scroll.value > 0) reveal.bringIntoView()
                                }
                                SignOutFailure(
                                    Modifier.bringIntoViewRequester(reveal)
                                        .padding(horizontal = OkouListDefaults.RowEdge),
                                )
                            }
                        }
                    },
                    developerOptions =
                        if (showDeveloperOptions) {
                            {
                                SettingsRow(
                                    stringResource(SettingsR.string.settings_developer_options),
                                    leading = { SettingsIcon(UiR.drawable.okou_ic_code) },
                                    modifier = focusFor(SettingsDestination.DeveloperOptions),
                                    onClick = { openPage(SettingsDestination.DeveloperOptions) },
                                )
                            }
                        } else null,
                    support = { SettingsSupportRows(snackbar) },
                    about = {
                        SettingsRow(
                            stringResource(SettingsR.string.settings_open_source_licenses),
                            leading = { SettingsIcon(UiR.drawable.okou_ic_description) },
                            modifier = focusFor(SettingsDestination.OpenSourceLicenses),
                            onClick = { openPage(SettingsDestination.OpenSourceLicenses) },
                        )
                    },
                )
            }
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
private fun WorkspaceStartupRecovery(signOut: () -> Unit, signOutFailed: Boolean) {
    Column {
        Text(
            stringResource(R.string.auth_unavailable),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        SettingsTrigger(
            content = { dismiss ->
                SignOutConfirmation(
                    dismiss = dismiss,
                    signOut = {
                        dismiss.withoutFocusReturn()
                        signOut()
                    },
                )
            },
        ) { modifier, open ->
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
    workspaceRows: @Composable () -> Unit,
) {
    val enabled = !state.signingOut
    val message = workspacePreparationMessage(state)
    val rowHeight = workspaceRowHeight()
    SettingsSection(stringResource(R.string.settings_workspace)) {
        SettingsGroup {
            // The switcher menu opens from this row, not from the whole card.
            Box {
                SettingsMenuTrigger(
                    enabled = enabled && state.hasWorkspaceChoices,
                    menu = { expanded, dismiss ->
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
                            expanded = expanded,
                        )
                    },
                ) { modifier, open ->
                    SettingsRow(
                        workspace?.name ?: stringResource(R.string.auth_workspace),
                        leading = {
                            WorkspaceLogo(
                                workspaceId,
                                workspace?.name,
                                workspace?.uploadedImageUrl,
                                OkouAvatarSize.account,
                            )
                        },
                        modifier =
                            modifier
                                .heightIn(min = rowHeight)
                                .then(
                                    if (message == null) Modifier
                                    else
                                        Modifier.semantics {
                                            liveRegion = LiveRegionMode.Polite
                                        },
                                ),
                        supportingText = message?.let { stringResource(it) },
                        onClick = open.takeIf { state.hasWorkspaceChoices },
                        enabled = enabled,
                        showChevron = true,
                        trailingIcon = UiR.drawable.okou_ic_expand_more,
                    )
                }
            }
            workspaceRows()
        }
    }
}

/**
 * The workspace row's height with its preparation message, kept without one so the rows below stay
 * in place when the message goes. Measured, because large text makes two lines outgrow the logo.
 */
@Composable
private fun workspaceRowHeight(): Dp {
    val measurer = rememberTextMeasurer(cacheSize = 2)
    val typography = MaterialTheme.typography
    val base = LocalTextStyle.current
    val lines =
        with(LocalDensity.current) {
            listOf(typography.bodyLarge, typography.bodySmall)
                .sumOf { measurer.measure("M", base.merge(it), maxLines = 1).size.height }
                .toDp()
        }
    val padding = OkouListDefaults.RowContentPadding
    return lines + OkouSpace.one + padding.calculateTopPadding() + padding.calculateBottomPadding()
}

/** The workspace card's separator: its rows share the 40 dp slot of the workspace's logo. */
@Composable
private fun WorkspaceCardDivider() {
    SettingsDivider(startInset = OkouListDefaults.DividerInsetWithAccount)
}

/** iOS draws the last row of Settings, icon and title, in the destructive colour. */
@Composable
private fun SignOutRow(signOut: () -> Unit) {
    SettingsTrigger(
        content = { dismiss ->
            SignOutConfirmation(
                dismiss = dismiss,
                signOut = {
                    dismiss.withoutFocusReturn()
                    signOut()
                },
            )
        },
    ) { modifier, open ->
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.error) {
            SettingsRow(
                stringResource(R.string.auth_sign_out),
                leading = { SettingsIcon(R.drawable.ic_logout) },
                modifier = modifier,
                onClick = open,
                showChevron = false,
            )
        }
    }
}

@Composable
private fun SignOutFailure(modifier: Modifier) {
    Text(
        stringResource(R.string.auth_sign_out_failed),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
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
    val enabled = !state.signingOut && state.hasWorkspaceChoices
    val label = stringResource(R.string.auth_switch_workspace)
    val inputMode = LocalInputModeManager.current
    val destinationFocus = remember { FocusRequester() }
    // The menu opens from its parent, so the Box is the control it hangs under.
    Box {
        SettingsMenuTrigger(
            enabled = enabled,
            dismissToken = dismissToken,
            menu = { expanded, dismiss ->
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
                    expanded = expanded,
                )
            },
        ) { modifier, open ->
            // As on iOS (and Slack): the logo in a round control with the workspace's name beside
            // it, one control that opens the switcher. Android draws the iOS glass circle as the
            // flat floating surface its bar controls share, with the logo concentric at 28 dp.
            Row(
                Modifier.focusRequester(destinationFocus)
                    .then(modifier)
                    .clip(CircleShape)
                    .updateFocusOutline(
                        CircleShape,
                        MaterialTheme.colorScheme.onSurface,
                        outlineInset = (-2).dp,
                    )
                    .clickable(enabled = enabled, role = Role.Button, onClick = open)
                    .padding(end = 12.dp)
                    .semantics(mergeDescendants = true) {
                        contentDescription = workspace?.name?.let { "$label, $it" } ?: label
                    },
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WorkspaceHeaderLabel(
                    workspaceId,
                    workspace?.name,
                    workspace?.uploadedImageUrl,
                    size,
                )
            }
        }
    }
    LaunchedWhenInteractive(restoreFocus, enabled) {
        if (restoreFocus && enabled) {
            destinationFocus.restoreFocusIfKeyboard(inputMode)
            onRestored()
        }
    }
}

/**
 * iOS `OkouWorkspaceGlassLogo` and the workspace's headline beside it, for a Row: the logo
 * concentric at 28 dp in a flat round control of [size], on the surface and edge the bar's floating
 * controls share (no glass, no shadow).
 */
@Composable
internal fun WorkspaceHeaderLabel(
    workspaceId: String,
    name: String?,
    uploadedImageUrl: String?,
    size: Dp,
) {
    Box(Modifier.size(size).okouFloatingContainer(), contentAlignment = Alignment.Center) {
        // Round, as iOS clips it: concentric in the round control.
        WorkspaceLogo(workspaceId, name, uploadedImageUrl, OkouAvatarSize.glassControl, CircleShape)
    }
    if (name == null) {
        // iOS redacts the name until the workspace is read, so the header keeps its shape.
        OkouSkeletonBlock(
            Modifier.size(width = 112.dp, height = 16.dp).testTag("workspace_name_placeholder"),
            cornerRadius = OkouRadius.inline,
        )
    } else {
        Text(
            name,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

/**
 * The workspace switcher: the iOS header's anchored menu, each workspace behind its 28 dp logo with
 * a check on the current one, then pending invitations and Create workspace in their own groups. It
 * stays open while a switch settles, so a failure keeps its place under the list. It opens from its
 * parent layout: give it the trigger's own Box.
 */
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
    expanded: Boolean = true,
) {
    val pending = workspaceSwitch?.failed == false
    var items = emptyList<WorkspaceMenuItem>()
    var failure: Int? = null
    if (expanded) {
        val currentOnOpen by rememberUpdatedState(onOpen)
        LaunchedWhenInteractive(canSwitch) { if (canSwitch) currentOnOpen() }
        // Scoped to one opening, so an old failure is not shown again on the next.
        var attemptedTarget by rememberSavedKey()
        val target = workspaceSwitch?.target?.takeIf { pending }
        failure = workspaceSwitch?.takeIf { it.failed && it.target == attemptedTarget }?.message()
        items = buildList {
            for (workspace in memberships) {
                val current = workspace.id == currentId
                add(
                    WorkspaceMenuItem(
                        workspace.name,
                        selected = current,
                        enabled = !pending && (current || canSwitch),
                        key = workspace.id,
                        leading = {
                            WorkspaceLogo(
                                workspace.id,
                                workspace.name,
                                workspace.uploadedImageUrl,
                                OkouAvatarSize.glassControl,
                            )
                        },
                        trailing =
                            if (target == workspace.id) {
                                { SwitchProgress(R.string.auth_switch_workspace_pending) }
                            } else if (current)
                                null // The check's place, so a name keeps its width while it is
                            // opening.
                            else {
                                { Spacer(Modifier.size(menuTrailingSlot)) }
                            },
                    ) {
                        if (current) dismiss()
                        else {
                            attemptedTarget = workspace.id
                            chooseWorkspace(workspace.id)
                        }
                    },
                )
            }
            for (invitation in invitations) {
                val key = invitationTargetKey(invitation.id)
                val enabled = !pending && canSwitch
                add(
                    WorkspaceMenuItem(
                        invitation.workspaceName,
                        enabled = enabled,
                        key = key,
                        leading = {
                            WorkspaceLogo(
                                invitation.workspaceId,
                                invitation.workspaceName,
                                invitation.uploadedImageUrl,
                                OkouAvatarSize.glassControl,
                            )
                        },
                        trailing = {
                            if (target == key) SwitchProgress(R.string.auth_join_workspace_pending)
                            else JoinLabel(enabled)
                        },
                    ) {
                        attemptedTarget = key
                        acceptInvitation(invitation)
                    },
                )
            }
            if (canCreateWorkspace) {
                add(
                    WorkspaceMenuItem(
                        stringResource(R.string.auth_create_workspace),
                        enabled = !pending && canSwitch,
                        key = CREATE_WORKSPACE_TARGET,
                        leading = {
                            // The plus on the logos' axis.
                            Box(
                                Modifier.size(OkouAvatarSize.glassControl),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_add),
                                    contentDescription = null,
                                    modifier = Modifier.size(OkouIconSize.menu),
                                )
                            }
                        },
                        trailing =
                            if (target == CREATE_WORKSPACE_TARGET) {
                                { SwitchProgress(R.string.auth_create_workspace_pending) }
                            } else null,
                    ) {
                        attemptedTarget = CREATE_WORKSPACE_TARGET
                        createWorkspace()
                    },
                )
            }
        }
    }
    WorkspaceMenu(
        expanded = expanded,
        items = items,
        close = { if (!pending) dismiss() },
        separatorsBefore =
            setOfNotNull(
                memberships.size.takeIf { it > 0 && invitations.isNotEmpty() },
                (memberships.size + invitations.size).takeIf { it > 0 && canCreateWorkspace },
            ),
        showSelectedOnOpen = true,
        footer = failure?.let { { SwitchFailure(it) } },
        alignment = Alignment.Start,
    )
}

/** iOS keeps the switcher closed until there is a workspace to list, so it never opens empty. */
private val SessionUiState.hasWorkspaceChoices: Boolean
    get() = memberships.isNotEmpty() || invitations.isNotEmpty() || canCreateWorkspace
private val menuTrailingSlot = 24.dp

private fun WorkspaceSwitch.message(): Int =
    when (kind) {
        WorkspaceSwitchKind.Switch -> R.string.auth_switch_workspace_failed
        WorkspaceSwitchKind.Join -> R.string.auth_join_workspace_failed
        WorkspaceSwitchKind.Create -> R.string.auth_create_workspace_failed
    }

@Composable
private fun SwitchProgress(@StringRes label: Int) {
    val description = stringResource(label)
    Box(Modifier.size(menuTrailingSlot), contentAlignment = Alignment.Center) {
        OkouCircularProgressIndicator(
            Modifier.size(OkouIconSize.menu).semantics {
                contentDescription = description
                liveRegion = LiveRegionMode.Polite
            },
            strokeWidth = 2.dp,
        )
    }
}

@Composable
private fun JoinLabel(enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    Text(
        stringResource(R.string.auth_join_workspace),
        style = MaterialTheme.typography.labelLarge,
        color = if (enabled) colors.primary else colors.onSurface.copy(alpha = 0.38f),
    )
}

@Composable
private fun SwitchFailure(@StringRes message: Int) {
    Text(
        stringResource(message),
        Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp).semantics {
            liveRegion = LiveRegionMode.Polite
        },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}

private fun restoreWorkspaceAvatarFocus(switchTarget: String?, workspaceId: String): Boolean {
    if (switchTarget == workspaceId) return true
    val prefix = "$CREATE_WORKSPACE_TARGET:"
    if (switchTarget == null || !switchTarget.startsWith(prefix)) return false
    return switchTarget != "$prefix$workspaceId"
}
