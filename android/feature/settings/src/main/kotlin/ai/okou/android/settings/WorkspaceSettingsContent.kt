package ai.okou.android.settings

import ai.okou.android.ContentReadFailure
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsPage
import ai.okou.android.SettingsPageColumn
import ai.okou.android.SettingsRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import ai.okou.android.instructions.PersonalInstructionsModel
import ai.okou.android.instructions.PersonalInstructionsSettings
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.restoreOrClearFocus
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.SettingsDestination
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun settingsTitle(
    destination: SettingsDestination,
    @StringRes overviewTitle: Int,
    licenseName: String?,
): String =
    when (destination) {
        SettingsDestination.Overview,
        SettingsDestination.Instructions -> stringResource(overviewTitle)
        SettingsDestination.ModelAccounts -> stringResource(R.string.settings_model_accounts)
        SettingsDestination.ModelUsage -> stringResource(R.string.settings_model_usage)
        SettingsDestination.CreditBalance -> stringResource(R.string.settings_credit_balance)
        SettingsDestination.MemberCreditBalances ->
            stringResource(R.string.settings_credit_member_balances)
        SettingsDestination.CreditUsage -> stringResource(UiR.string.okou_credit_usage)
        SettingsDestination.ProactiveServices ->
            stringResource(R.string.settings_proactive_services)
        SettingsDestination.BuiltInTools -> stringResource(R.string.settings_built_in_tools)
        SettingsDestination.DeveloperOptions -> stringResource(R.string.settings_developer_options)
        SettingsDestination.FeatureSwitches -> stringResource(R.string.settings_feature_switches)
        SettingsDestination.OpenSourceLicenses ->
            stringResource(R.string.settings_open_source_licenses)
        SettingsDestination.OpenSourceLicenseDetail ->
            licenseName ?: stringResource(R.string.settings_open_source_licenses)
        SettingsDestination.Account -> stringResource(R.string.settings_account_security)
    }

@Composable
fun SettingsPageActions(
    destination: SettingsDestination,
    settings: WorkspaceSettingsModel?,
    workspaceName: String,
    actionsEnabled: Boolean,
) {
    if (destination == SettingsDestination.FeatureSwitches && settings != null) {
        FeatureSwitchToolbar(settings.featureSwitches, workspaceName, enabled = actionsEnabled)
    }
}

@Composable
fun WorkspaceSettingsContent(
    destination: SettingsDestination,
    progress: @Composable () -> Unit,
    developerOptionsPosition: ScrollState,
    settings: WorkspaceSettingsModel?,
    defaultModel: DefaultModelSettings?,
    preferences: MemberPreferencesModel?,
    cachedPreferences: CachedMemberPreferences?,
    instructions: PersonalInstructionsModel?,
    workspaceName: String,
    confirmedTimezone: String,
    workspaceLoading: Boolean,
    actionsEnabled: Boolean,
    startupReadFailed: Boolean,
    overview: SettingsOverviewSlots,
    pushDiagnostics: (@Composable ColumnScope.() -> Unit)?,
    snackbar: SnackbarHostState,
    onFeedbackInOverlay: (Boolean) -> Unit,
    returnFocus: SettingsReturnFocus,
    open: (SettingsDestination) -> Unit,
    close: () -> Unit,
    openChat: suspend (String) -> String?,
) {
    val settingsState = settings?.uiState?.collectAsStateWithLifecycle()?.value
    val creditState = settings?.creditBalance?.state?.collectAsStateWithLifecycle()?.value
    val tools = settings?.builtInTools
    val proactive = settings?.proactive
    val pages =
        SettingsPageAvailability(
            settings = settingsState,
            credits = creditState,
            hasBuiltInTools = tools != null,
            hasProactiveServices = proactive != null,
            workspaceLoading = workspaceLoading,
            startupReadFailed = startupReadFailed,
        )
    if (LocalDestinationInteractive.current && settings != null) {
        WorkspaceSettingsFeedback(settings, preferences, snackbar, destination)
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
        returnFocus.opened(page)
        open(page)
    }
    val redirect = pages.redirectFrom(destination)
    LaunchedWhenInteractive(destination, redirect) {
        if (redirect != null) {
            returnFocus.redirected(redirect)
            open(redirect.destination)
        }
    }
    val inputMode = LocalInputModeManager.current
    val focusAction =
        returnFocus.actionFor(destination, pages) {
            pageHasFocus || focused != null || emailFocused
        }
    // Personal instructions can close before the Settings window regains focus.
    if (
        focusAction != null &&
            (focusAction == SettingsFocusAction.Discard || LocalWindowInfo.current.isWindowFocused)
    ) {
        LaunchedWhileInteractive(destination, focusAction) {
            if (
                destination == SettingsDestination.Overview &&
                    inputMode.inputMode == InputMode.Keyboard
            ) {
                overview.revealForFocus(focusAction, pages)
            }
            returnFocus.consume(destination)
            when (focusAction) {
                SettingsFocusAction.Discard -> Unit
                SettingsFocusAction.Email ->
                    emailFocus.restoreOrClearFocus(inputMode, focusManager, emailFocused)
                is SettingsFocusAction.Row ->
                    rowFocus
                        .getValue(focusAction.page)
                        .restoreOrClearFocus(inputMode, focusManager, focused == focusAction.page)
            }
        }
    }
    if (destination.screen == SettingsDestination.Overview) {
        SettingsOverview(
            modifier = Modifier.onFocusChanged { pageHasFocus = it.hasFocus },
            progress = progress,
            slots = overview,
            pages = pages,
            defaultModel = defaultModel,
            preferences = preferences,
            cachedPreferences = cachedPreferences,
            snackbar = snackbar,
            onFeedbackInOverlay = onFeedbackInOverlay,
            modelAccountsFocus = rowFocus.getValue(SettingsDestination.ModelAccounts),
            focusFor = ::focusFor,
            openPage = ::openPage,
            emailUpdates = {
                EmailSubscriptionSetting(
                    settings?.emailSubscription,
                    modifier =
                        Modifier.focusRequester(emailFocus).onFocusChanged {
                            emailFocused = it.isFocused
                        },
                    actionsEnabled = actionsEnabled,
                    startupReadFailed = startupReadFailed,
                    openAccount = {
                        if (emailFocused) focusManager.clearFocus()
                        returnFocus.openedAccountFromEmail()
                        open(SettingsDestination.Account)
                    },
                )
            },
        )
        if (destination == SettingsDestination.Instructions) {
            PersonalInstructionsSettings(
                instructions,
                close,
                actionsEnabled = actionsEnabled,
                startupReadFailed = startupReadFailed,
            )
        }
        return
    }
    val readFailure = pages.showReadFailure(destination)
    if (destination == SettingsDestination.CreditUsage && !readFailure) {
        val openUsageChatScope = rememberCoroutineScope()
        val openUsageChatJob = remember { arrayOfNulls<Job>(1) }
        CreditUsagePage(
            workspaceName = workspaceName,
            model = settings?.creditUsage,
            timezone = confirmedTimezone,
            showTeamTab = creditState?.showWorkspaceCredits == true,
            orgMembers = creditState?.orgMembers?.value.orEmpty(),
            progress = progress,
            onOpenChat = { threadId ->
                openUsageChatJob[0]?.cancel()
                openUsageChatJob[0] = openUsageChatScope.launch {
                    openChat(threadId)?.let { snackbar.showFeedbackFailure(it) }
                }
            },
            startupReadFailed = startupReadFailed,
        )
        return
    }
    val modelUsage =
        if (destination == SettingsDestination.ModelUsage && !readFailure && redirect == null) {
            settings?.modelUsage?.takeIf { pages.showModelUsage }
        } else null
    val modelUsageState =
        if (destination == SettingsDestination.ModelUsage) {
            modelUsage?.state?.collectAsStateWithLifecycle()?.value
                ?: remember { ModelUsageState() }
        } else null
    val scroll =
        if (destination == SettingsDestination.DeveloperOptions) developerOptionsPosition
        else rememberScrollState()
    // Measuring a short placeholder or empty redirecting body against the saved ScrollState would
    // clamp its restored offset before access and content return.
    val holdSavedScroll =
        when (destination) {
            SettingsDestination.DeveloperOptions -> !pages.showDeveloperOptions
            SettingsDestination.ModelUsage -> modelUsageState?.data?.value == null
            else -> false
        }
    val pageScroll = if (holdSavedScroll) remember { ScrollState(0) } else scroll
    SettingsPage(pageScroll, progress) { viewportHeight ->
        if (readFailure) {
            ContentReadFailure(
                UiR.string.chat_list_first_load_failed,
                Modifier.fillMaxWidth().heightIn(min = viewportHeight),
            )
            return@SettingsPage
        }
        when (destination) {
            SettingsDestination.Overview,
            SettingsDestination.Instructions,
            SettingsDestination.Account,
            SettingsDestination.OpenSourceLicenses,
            SettingsDestination.OpenSourceLicenseDetail,
            SettingsDestination.CreditUsage -> Unit // These pages own their scroll container.
            SettingsDestination.ModelAccounts,
            SettingsDestination.CreditBalance,
            SettingsDestination.MemberCreditBalances ->
                SettingsPageColumn(Modifier.onFocusChanged { pageHasFocus = it.hasFocus }) {
                    WorkspaceSettingsDataPage(
                        destination = destination,
                        workspace = workspaceName,
                        model = settings,
                        viewportHeight = viewportHeight,
                        actionsEnabled = actionsEnabled,
                        startupReadFailed = startupReadFailed,
                        onOpenMemberBalances = {
                            openPage(SettingsDestination.MemberCreditBalances)
                        },
                        rowFocusModifier = ::focusFor,
                    )
                }
            SettingsDestination.ModelUsage -> {
                if (redirect == null) {
                    ModelUsagePage(
                        workspaceName = workspaceName,
                        model = modelUsage,
                        timezone = confirmedTimezone,
                        startupReadFailed = startupReadFailed,
                        state = checkNotNull(modelUsageState),
                    )
                }
            }
            SettingsDestination.DeveloperOptions -> {
                if (pages.showDeveloperOptions) {
                    DeveloperOptionsPage(
                        snackbar,
                        preferences = preferences,
                        pushDiagnostics = pushDiagnostics,
                        featureSwitches = {
                            SettingsGroup {
                                SettingsRow(
                                    stringResource(R.string.settings_feature_switches),
                                    leading = null,
                                    modifier = focusFor(SettingsDestination.FeatureSwitches),
                                    onClick = { openPage(SettingsDestination.FeatureSwitches) },
                                )
                            }
                        },
                    )
                } else if (redirect == null) {
                    if (startupReadFailed) SettingsReadError()
                    else {
                        DeveloperOptionsPlaceholder(
                            visible =
                                rememberContentPresentationSkeleton(
                                    settingsState?.conversationOptions?.initialReadStartedAt,
                                    preparing = true,
                                ),
                        )
                    }
                }
            }
            SettingsDestination.FeatureSwitches -> {
                if (redirect == null) {
                    FeatureSwitchPage(
                        settings?.featureSwitches?.takeIf { pages.showDeveloperOptions },
                        actionsEnabled,
                        viewportHeight,
                        startupReadFailed = startupReadFailed,
                    )
                }
            }
            SettingsDestination.BuiltInTools ->
                BuiltInToolsPage(
                    workspaceName,
                    tools,
                    snackbar,
                    qwenImage35 = settingsState?.conversationOptions?.value?.qwenImage35 == true,
                    actionsEnabled = actionsEnabled,
                    startupReadFailed = startupReadFailed,
                    onFeedbackInOverlay = onFeedbackInOverlay,
                )
            SettingsDestination.ProactiveServices ->
                ProactiveSettingsPage(
                    workspaceName,
                    proactive,
                    preferences,
                    actionsEnabled,
                    startupReadFailed,
                )
        }
    }
}
