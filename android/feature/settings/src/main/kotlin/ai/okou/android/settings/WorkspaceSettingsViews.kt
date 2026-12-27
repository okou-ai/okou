package ai.okou.android.settings

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadProgress
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.PackagedBuildCommit
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouRowCheckmark
import ai.okou.android.designsystem.components.listsandrows.OkouRowLeading
import ai.okou.android.designsystem.components.listsandrows.okouLeadingSize
import ai.okou.android.designsystem.components.statusandfeedback.OkouUsageMeter
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R
import ai.okou.android.formatClockTime
import ai.okou.android.formatRemainingDuration
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.openWebLink
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.preferences.memberPreferenceSaveError
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberModalOpener
import ai.okou.android.rememberPendingInteraction
import ai.okou.android.rememberSystemTimeFormatRevision
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.settingsRowRipple
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.SettingsDestination
import ai.okou.android.updateFocusOutline
import ai.okou.android.web.LocalAuthenticatedWebOpener
import android.icu.text.MeasureFormat
import android.icu.util.Calendar
import android.icu.util.TimeZone as IcuTimeZone
import android.text.format.DateFormat as AndroidDateFormat
import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import java.text.DateFormat
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Composable
fun WorkspaceSettingsProgress(
    destination: SettingsDestination,
    model: WorkspaceSettingsModel,
) {
    if (destination == SettingsDestination.FeatureSwitches) {
        val state by model.featureSwitches.state.collectAsStateWithLifecycle()
        key(model, destination) {
            ContentReadProgress(
                R.string.settings_feature_switches_refreshing,
                visible = state.catalog.refreshing,
            )
        }
        return
    }
    if (destination == SettingsDestination.ModelUsage) {
        val state by model.modelUsage.state.collectAsStateWithLifecycle()
        key(model, destination) {
            ContentReadProgress(
                R.string.settings_refreshing_model_usage,
                visible = state.data.refreshing,
            )
        }
        return
    }
    if (destination == SettingsDestination.CreditUsage) {
        val state by model.creditUsage.state.collectAsStateWithLifecycle()
        key(model, destination) {
            ContentReadProgress(
                R.string.settings_refreshing_credit_usage,
                visible = state.activeRefreshing,
            )
        }
        return
    }
    if (
        destination == SettingsDestination.CreditBalance ||
            destination == SettingsDestination.MemberCreditBalances
    ) {
        val state by model.creditBalance.state.collectAsStateWithLifecycle()
        val refreshing =
            if (destination == SettingsDestination.MemberCreditBalances) {
                state.orgMembers.value != null &&
                    state.memberCredits.value != null &&
                    (state.memberCredits.refreshing || state.orgMembers.refreshing)
            } else {
                state.usagePack.refreshing || state.workspaceCredits.refreshing
            }
        key(model, destination) {
            ContentReadProgress(
                R.string.settings_refreshing_credit_balance,
                visible = refreshing,
            )
        }
        return
    }
    if (destination != SettingsDestination.ModelAccounts) return
    val state by model.uiState.collectAsStateWithLifecycle()
    key(model, destination) {
        ContentReadProgress(
            R.string.settings_refreshing_model_accounts,
            visible = state.accounts.refreshing,
        )
    }
}

private fun stopActiveSettingsReads(model: WorkspaceSettingsModel) {
    model.visible(null)
    model.builtInTools?.hidePage()
    model.proactive?.hidePage()
    model.modelUsage.hide()
    model.creditUsage.hide()
}

private fun resetExitedSettings(model: WorkspaceSettingsModel) {
    model.leaveSettings()
    model.builtInTools?.leaveSettings()
    model.proactive?.leaveSettings()
    model.modelUsage.leaveSettings()
    model.creditUsage.leaveSettings()
}

@Composable
fun WorkspaceSettingsVisibility(
    model: WorkspaceSettingsModel?,
    destination: SettingsDestination?,
    settingsMounted: () -> Boolean = { false },
    fromSettings: Boolean = false,
) {
    if (model == null) return
    val activity = LocalActivity.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val inSettings = destination != null
    val pendingExitReset = remember(model) { mutableStateOf(false) }

    // Finalize any still-deferred exit reset if the model/activity changes or this host unmounts
    // before the Settings exit animation finishes (for example workspace switch, sign-out, or
    // configuration change after Settings already closed).
    DisposableEffect(model, activity) {
        onDispose {
            if (pendingExitReset.value) {
                pendingExitReset.value = false
                resetExitedSettings(model)
            }
        }
    }

    // Track active Settings visit entry/exit in composition order before OkouNavDisplay child
    // pages, so rapid re-entry flushes a deferred reset before the reopened page calls show().
    if (inSettings) {
        val visibleDestination = destination.takeIf { lifecycle.isAtLeast(Lifecycle.State.RESUMED) }
        DisposableEffect(model, activity) {
            if (pendingExitReset.value) {
                pendingExitReset.value = false
                resetExitedSettings(model)
            }
            onDispose {
                if (activity?.isChangingConfigurations == true) {
                    pendingExitReset.value = false
                    stopActiveSettingsReads(model)
                } else if (settingsMounted()) {
                    pendingExitReset.value = true
                    stopActiveSettingsReads(model)
                } else {
                    pendingExitReset.value = false
                    resetExitedSettings(model)
                }
            }
        }
        SideEffect { model.visible(visibleDestination, fromSettings = fromSettings) }
    } else if (pendingExitReset.value) {
        // Observe mounted Settings scenes only while a deferred exit reset is pending so normal
        // Settings navigation and outside-Settings rendering incur zero extra recompositions.
        val mounted = settingsMounted()
        if (!mounted) {
            DisposableEffect(model, activity) {
                if (pendingExitReset.value) {
                    pendingExitReset.value = false
                    resetExitedSettings(model)
                }
                onDispose {}
            }
        }
    }
}

@Composable
fun ConversationDebugVisibility(
    model: WorkspaceSettingsModel?,
    visible: Boolean,
) {
    if (model == null || !visible) return
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    SideEffect {
        model.showConversation(lifecycle.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(model) { onDispose { model.showConversation(false) } }
}

@Composable
fun WorkspaceSettingsFeedback(
    model: WorkspaceSettingsModel,
    preferences: MemberPreferencesModel?,
    snackbar: SnackbarHostState,
    destination: SettingsDestination,
) {
    if (!rememberDestinationResumed()) return

    val state by model.uiState.collectAsStateWithLifecycle()
    val defaultModel by model.defaultModel.state.collectAsStateWithLifecycle()
    val tools = model.builtInTools
    val refreshError =
        when (destination) {
            SettingsDestination.ModelAccounts ->
                settingsRefreshError(
                    snackbar,
                    state.accounts.refreshFailure,
                    R.string.settings_accounts_update_failed,
                    model::dismissRefreshFailure,
                )
            SettingsDestination.ModelUsage -> {
                val usageState by model.modelUsage.state.collectAsStateWithLifecycle()
                settingsRefreshError(
                    snackbar,
                    usageState.data.refreshFailure,
                    R.string.settings_model_usage_refresh_failed,
                    model.modelUsage::dismissRefreshFailure,
                )
            }
            SettingsDestination.CreditBalance,
            SettingsDestination.MemberCreditBalances -> {
                val creditState by model.creditBalance.state.collectAsStateWithLifecycle()
                settingsRefreshError(
                    snackbar,
                    creditState.refreshFailure,
                    R.string.settings_credit_unavailable,
                    model.creditBalance::dismissRefreshFailure,
                )
            }
            SettingsDestination.CreditUsage -> {
                val usageState by model.creditUsage.state.collectAsStateWithLifecycle()
                settingsRefreshError(
                    snackbar,
                    usageState.activeRefreshFailure,
                    R.string.settings_credit_usage_refresh_failed,
                    model.creditUsage::dismissRefreshFailure,
                )
            }
            SettingsDestination.Overview ->
                settingsRefreshError(
                    snackbar,
                    defaultModel.settingsCatalogRefreshFailure,
                    R.string.settings_model_catalog_refresh_failed,
                    model.defaultModel::dismissCatalogFailure,
                )
            SettingsDestination.BuiltInTools ->
                tools?.let {
                    val toolsState by it.state.collectAsStateWithLifecycle()
                    settingsRefreshError(
                        snackbar,
                        toolsState.catalog.refreshFailure,
                        R.string.settings_tools_unavailable,
                        it::dismissCatalogFailure,
                    )
                }
            SettingsDestination.DeveloperOptions ->
                preferences?.let { member ->
                    val preferenceState by member.uiState.collectAsStateWithLifecycle()
                    settingsRefreshError(
                        snackbar,
                        preferenceState.debugRunRefreshFailure,
                        R.string.settings_refresh_failed,
                        member::dismissDebugRunRefreshFailure,
                    )
                }
            SettingsDestination.FeatureSwitches -> {
                val switchesState by model.featureSwitches.state.collectAsStateWithLifecycle()
                settingsRefreshError(
                    snackbar,
                    switchesState.catalog.refreshFailure,
                    R.string.settings_feature_switches_refresh_failed,
                    model.featureSwitches::dismissRefreshFailure,
                )
            }
            else -> null
        }
    PaneFeedback(
        snackbar = snackbar,
        errors =
            listOf(
                refreshError,
                state.actionFailures.firstOrNull()?.let { receipt ->
                    PaneFeedbackError(receipt.order) {
                        PaneFeedbackFailure(
                            snackbar,
                            receipt,
                            stringResource(receipt.value.message),
                        ) {
                            model.dismissActionFailure(receipt)
                        }
                    }
                },
                defaultModel.saveFeedback?.let { receipt ->
                    PaneFeedbackError(receipt.order) {
                        PaneFeedbackFailure(
                            snackbar,
                            receipt,
                            stringResource(R.string.settings_model_save_failed),
                        ) {
                            model.defaultModel.dismissSaveFailure(receipt)
                        }
                    }
                },
                preferences?.let { memberPreferenceSaveError(it, snackbar) },
            ),
    )
}

private val SettingsNotice.message: Int
    get() =
        when (this) {
            SettingsNotice.ModelAccountSwitchFailed -> R.string.settings_account_switch_failed
            SettingsNotice.ModelAccountResetFailed -> R.string.settings_account_reset_failed
            SettingsNotice.ModelAccountResetNothingToReset ->
                R.string.settings_account_reset_nothing
            SettingsNotice.ModelAccountResetNoCredit -> R.string.settings_account_reset_no_credit
            SettingsNotice.FeatureSwitchSaveFailed -> R.string.settings_feature_switches_save_failed
            SettingsNotice.EmailSubscriptionFailed -> R.string.settings_email_save_failed
            SettingsNotice.ImageModelSaveFailed -> R.string.settings_tool_image_save_failed
            SettingsNotice.ToolSaveFailed -> R.string.settings_tool_save_failed
            SettingsNotice.ToolSaveUnconfirmed -> R.string.settings_tool_save_unconfirmed
            SettingsNotice.MorningBriefSaveFailed -> R.string.settings_morning_brief_save_failed
            SettingsNotice.SuggestionsSaveFailed -> R.string.settings_suggestions_save_failed
            SettingsNotice.WhatsNewSaveFailed -> R.string.settings_whats_new_save_failed
            SettingsNotice.OffersSaveFailed -> R.string.settings_offers_save_failed
            SettingsNotice.SystemUpdatesSaveFailed -> R.string.settings_system_updates_save_failed
        }

fun settingsRefreshError(
    snackbar: SnackbarHostState,
    failure: SettingsRefreshFailure?,
    @StringRes message: Int,
    dismiss: (SettingsRefreshFailure) -> Unit,
): PaneFeedbackError? = failure?.let {
    PaneFeedbackError(it.order) {
        PaneFeedbackFailure(snackbar, it, stringResource(message)) { dismiss(it) }
    }
}

@Composable
fun ColumnScope.WorkspaceSettingsDataPage(
    destination: SettingsDestination,
    workspace: String,
    model: WorkspaceSettingsModel?,
    viewportHeight: Dp,
    actionsEnabled: Boolean = true,
    startupReadFailed: Boolean = false,
    onOpenMemberBalances: () -> Unit = {},
    rowFocusModifier: (SettingsDestination) -> Modifier = { Modifier },
) {
    when (destination) {
        SettingsDestination.ModelAccounts -> {
            val modelState = model?.uiState?.collectAsStateWithLifecycle()
            val current = modelState?.value ?: remember { WorkspaceSettingsState() }
            val state =
                if (startupReadFailed) {
                    current.copy(accounts = current.accounts.copy(unavailable = true))
                } else current
            val access = model?.accountAccess
            val prompt = access?.prompt?.collectAsStateWithLifecycle()?.value
            if (access != null && prompt != null && actionsEnabled)
                ModelAccountDialogs(access, prompt)
            ModelAccounts(
                workspace,
                state,
                viewportHeight,
                { model?.activate(it) },
                connectAccount = { provider, id -> model?.accountAccess?.connect(provider, id) },
                disconnectAccount = { model?.accountAccess?.requestDisconnect(it) },
                actionsEnabled = actionsEnabled,
                waitingForWorkspace = model == null,
                resetAccount = { model?.reset(it) },
                accountPromptOpen = prompt != null,
            )
        }
        SettingsDestination.CreditBalance,
        SettingsDestination.MemberCreditBalances -> {
            val creditModelState = model?.creditBalance?.state?.collectAsStateWithLifecycle()
            val current = creditModelState?.value ?: remember { CreditBalanceState() }
            val state =
                if (startupReadFailed) {
                    current.copy(
                        usagePack = current.usagePack.copy(unavailable = true),
                        workspaceCredits = current.workspaceCredits.copy(unavailable = true),
                        memberCredits = current.memberCredits.copy(unavailable = true),
                        orgMembers = current.orgMembers.copy(unavailable = true),
                    )
                } else current
            if (destination == SettingsDestination.CreditBalance) {
                CreditBalance(
                    workspace = workspace,
                    state = state,
                    waitingForWorkspace = model == null,
                    onOpenMemberBalances = onOpenMemberBalances,
                    rowFocusModifier = rowFocusModifier,
                )
            } else {
                MemberCreditBalancesPage(
                    workspace = workspace,
                    state = state,
                    waitingForWorkspace = model == null,
                )
            }
        }
        else -> Unit
    }
}

@Composable
private fun SettingsWebAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OkouActionButton(
        label = label,
        onClick = onClick,
        modifier = modifier,
        treatment = OkouActionTreatment.Text,
    )
}

private const val GITHUB_COMMIT_BASE_URL = "https://github.com/okou-ai/okou/commit"

fun githubCommitUrl(commitSha: String): HttpUrl =
    GITHUB_COMMIT_BASE_URL.toHttpUrl().newBuilder().addPathSegment(commitSha).build()

@Composable
fun ColumnScope.DeveloperOptionsPage(
    snackbar: SnackbarHostState,
    commitSha: String = PackagedBuildCommit.read(LocalContext.current.assets),
    preferences: MemberPreferencesModel? = null,
    pushDiagnostics: (@Composable ColumnScope.() -> Unit)? = null,
    featureSwitches: @Composable (() -> Unit)? = null,
) {
    val commitUrl = remember(commitSha) { githubCommitUrl(commitSha) }
    SettingsGroup {
        SettingsRow(
            stringResource(R.string.settings_developer_build_commit),
            leading = null,
            supportingText = commitSha,
            supportingTextStyle =
                MaterialTheme.typography.bodyMedium.copy(fontFamily = OkouMonoFontFamily),
            trailingIcon = UiR.drawable.okou_ic_open_in_new,
            onClick = settingsWebClick(commitUrl, snackbar),
        )
    }
    featureSwitches?.invoke()
    RunDebugLogs(preferences)
    pushDiagnostics?.invoke(this)
}

@Composable
fun settingsWebClick(
    url: HttpUrl,
    snackbar: SnackbarHostState,
): () -> Unit {
    val context = LocalContext.current
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current
    val scope = rememberCoroutineScope()
    val browserUnavailable = stringResource(UiR.string.browser_unavailable)
    return {
        if (!openWebLink(context, url, authenticatedWebOpener)) {
            scope.launch { snackbar.showFeedbackFailure(browserUnavailable) }
        }
    }
}

/**
 * A page's scope or status line, announced when it changes. It is a note like every other on the
 * page (`OkouSectionNote`): 13 sp on the row text's edge. Inside a card the block already carries
 * that edge, so pass an [inset] of 0.
 */
@Composable
fun SettingsDetailStatus(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    inset: Dp = OkouListDefaults.RowEdge,
) {
    Text(
        text,
        modifier.padding(horizontal = inset).semantics { liveRegion = LiveRegionMode.Polite },
        color = color,
        style = style,
    )
}

@Composable
fun SettingsReadError(
    failureLayout: ContentIllustrationLayout = ContentIllustrationLayout.Section,
) {
    ContentReadFailure(
        UiR.string.chat_list_first_load_failed,
        Modifier.fillMaxWidth(),
        failureLayout,
    )
}

/**
 * An empty result on a Settings page, drawn as iOS `OkouEmptyState`: a muted glyph on a soft
 * circle, a medium title and a muted description at a readable width, centred and never red.
 */
@Composable
internal fun SettingsEmptyState(
    @DrawableRes icon: Int,
    title: String,
    description: String?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Column(
        modifier.fillMaxWidth().padding(OkouSpace.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
    ) {
        Box(
            Modifier.size(OkouControl.emptyStateMark)
                .background(LocalOkouColors.current.tokens.stateHover, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.emptyState),
                tint = colors.onSurfaceVariant,
            )
        }
        Column(
            Modifier.widthIn(max = OkouControl.emptyStateWidth),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        ) {
            Text(
                title,
                style = typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
                textAlign = TextAlign.Center,
            )
            if (description != null) {
                Text(
                    description,
                    style = typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
fun SettingsPlaceholder(
    loadingLabel: String? = null,
    visible: Boolean,
    layoutReference: (@Composable () -> Unit)? = null,
) {
    val semantics =
        if (visible && loadingLabel != null)
            Modifier.semantics { contentDescription = loadingLabel }
        else Modifier
    Box(Modifier.alpha(if (visible) 1f else 0f).then(semantics)) {
        SettingsGroup {
            Box(contentAlignment = Alignment.CenterStart) {
                if (layoutReference != null) {
                    Box(Modifier.alpha(0f).clearAndSetSemantics { hideFromAccessibility() }) {
                        layoutReference()
                    }
                }
                SettingsRowPlaceholder()
            }
        }
    }
}

/**
 * One grouped row still loading, on the row's own parts and metrics: the leading graphic's 28 dp
 * slot when the row [leading]s with one, a title line and a supporting line. The row that arrives
 * takes the same place, so nothing moves.
 */
@Composable
internal fun SettingsRowPlaceholder(
    modifier: Modifier = Modifier,
    leading: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    OkouListItem(
        modifier = modifier.fillMaxWidth(),
        leadingContent =
            if (leading) {
                {
                    OkouRowLeading {
                        OkouSkeletonBlock(Modifier.size(okouLeadingSize(OkouIconSize.standard)))
                    }
                }
            } else null,
        supportingContent = {
            OkouSkeletonLine(
                MaterialTheme.typography.bodySmall.lineHeight,
                Modifier.padding(top = OkouSpace.one),
                Modifier.width(164.dp),
            )
        },
        trailingContent = trailing,
    ) {
        OkouSkeletonLine(
            MaterialTheme.typography.bodyLarge.lineHeight,
            barModifier = Modifier.width(112.dp),
        )
    }
}

private val defaultModelAccountProviders =
    listOf(ModelAccountProvider.ChatGPT, ModelAccountProvider.Claude)

@get:StringRes
internal val ModelAccountProvider.title: Int
    get() =
        when (this) {
            ModelAccountProvider.ChatGPT -> R.string.settings_account_provider_chatgpt
            ModelAccountProvider.Claude -> R.string.settings_account_provider_claude
            ModelAccountProvider.GoogleAi -> R.string.settings_account_provider_google_ai
        }

@Composable
fun ColumnScope.ModelAccounts(
    workspace: String,
    state: WorkspaceSettingsState,
    viewportHeight: Dp,
    activateAccount: (String) -> Unit,
    connectAccount: (ModelAccountProvider, String?) -> Unit = { _, _ -> },
    disconnectAccount: (String) -> Unit = {},
    actionsEnabled: Boolean = true,
    waitingForWorkspace: Boolean = false,
    resetAccount: (ModelAccountSubscription) -> Unit = {},
    accountPromptOpen: Boolean = false,
    nowMillis: () -> Long = System::currentTimeMillis,
) {
    val accounts = state.accounts.value
    val holdFocusReturn = accountPromptOpen || !LocalWindowInfo.current.isWindowFocused
    val accountActionsEnabled =
        actionsEnabled && state.switching.isEmpty() && state.resetting.isEmpty()
    var resetTarget by remember { mutableStateOf<ModelAccountSubscription?>(null) }
    var pendingResetFocusAccountId by rememberPendingInteraction<String>(Unit)
    if (
        pendingResetFocusAccountId != null &&
            accounts.orEmpty().none { it.id == pendingResetFocusAccountId }
    ) {
        SideEffect { pendingResetFocusAccountId = null }
    }
    val reviewedReset = resetTarget
    val confirmResetAccount = reviewedReset?.let { reviewed ->
        accounts?.find { it.matchesReviewedAccount(reviewed) }
    }
    val confirmResetCredits = confirmResetAccount?.availableResetCredits()
    if (reviewedReset != null && confirmResetAccount != null && confirmResetCredits != null) {
        val provider = confirmResetAccount.provider
        val accountName =
            reviewedReset.visibleName
                ?: provider?.let { stringResource(it.title) }
                ?: stringResource(R.string.settings_model_accounts)
        val locale = LocalLocale.current.platformLocale
        val remaining =
            remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(confirmResetCredits)
        val resetBusy =
            !actionsEnabled ||
                confirmResetAccount.id in state.resetting ||
                (provider != null && state.switching[provider] == confirmResetAccount.id)
        OkouConfirmationDialog(
            title = stringResource(R.string.settings_account_reset_title),
            confirm = stringResource(R.string.settings_account_reset_action),
            onDismiss = { resetTarget = null },
            onConfirm = {
                resetTarget = null
                resetAccount(reviewedReset)
            },
            confirmEnabled = !resetBusy,
            destructive = true,
        ) {
            Text(stringResource(R.string.settings_account_reset_confirm, accountName, remaining))
        }
    } else if (reviewedReset != null) {
        SideEffect { resetTarget = null }
    }
    if (accounts?.isEmpty() == true) {
        ContentEmpty(
            R.string.settings_accounts_empty,
            viewportHeight,
            supportingText = R.string.settings_accounts_empty_help,
            icon = UiR.drawable.okou_ic_cpu,
            leadingContent = {
                SettingsDetailStatus(
                    stringResource(R.string.settings_accounts_scope_empty, workspace),
                )
            },
            action = {
                ConnectAccountPicker(state, accountActionsEnabled, holdFocusReturn) {
                    connectAccount(it, null)
                }
            },
        )
        return
    }
    SettingsDetailStatus(stringResource(R.string.settings_accounts_scope, workspace))
    when {
        accounts == null && state.accounts.unavailable -> SettingsReadError()
        accounts == null -> {
            val showSkeleton =
                rememberContentPresentationSkeleton(
                    state.accounts.initialReadStartedAt,
                    preparing = waitingForWorkspace,
                )
            defaultModelAccountProviders.forEach { provider ->
                SettingsSection(
                    stringResource(provider.title),
                    leading = { ModelAccountProviderIcon(provider) },
                ) {
                    SettingsPlaceholder(visible = showSkeleton)
                }
            }
        }
        else -> {
            val groups = accounts.groupBy { it.provider }
            for (provider in ModelAccountProvider.entries) {
                val group = groups[provider].orEmpty()
                val linkingEnabled = state.isLinkingEnabled(provider)
                if (group.isEmpty() && !linkingEnabled) continue
                val providerName = stringResource(provider.title)
                // iOS Subscriptions: one card per account under the provider's heading, the
                // provider's Connect row in a card of its own after them.
                SettingsSection(
                    providerName,
                    leading = { ModelAccountProviderIcon(provider) },
                ) {
                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
                    ) {
                        if (group.isNotEmpty()) {
                            Column(
                                Modifier.fillMaxWidth().selectableGroup(),
                                verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
                            ) {
                                group.forEachIndexed { index, account ->
                                    key(account.id) {
                                        val switch = state.switching[provider]
                                        ModelAccountRow(
                                            account,
                                            providerName,
                                            index + 1,
                                            switch == account.id,
                                            switch != null,
                                            account.id in state.resetting,
                                            confirmResetAccount?.id == account.id &&
                                                confirmResetCredits != null,
                                            pendingResetFocusAccountId == account.id,
                                            actionsEnabled,
                                            activateAccount,
                                            accountActionsEnabled,
                                            holdFocusReturn,
                                            { connectAccount(provider, account.id) },
                                            { disconnectAccount(account.id) },
                                            {
                                                resetTarget = account
                                                pendingResetFocusAccountId = account.id
                                            },
                                            {
                                                if (pendingResetFocusAccountId == account.id) {
                                                    pendingResetFocusAccountId = null
                                                }
                                            },
                                            nowMillis,
                                        )
                                    }
                                }
                            }
                        }
                        if (linkingEnabled) {
                            SettingsGroup {
                                ConnectModelAccountRow(
                                    provider = providerName,
                                    atLimit = group.size >= MODEL_ACCOUNT_LIMIT_PER_PROVIDER,
                                    enabled = accountActionsEnabled,
                                    holdFocusReturn = holdFocusReturn,
                                ) {
                                    connectAccount(provider, null)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun accountDisplayName(
    account: ModelAccountSubscription,
    index: Int,
): String = account.visibleName ?: stringResource(R.string.settings_model_account_fallback, index)

@Composable
private fun ModelAccountRow(
    account: ModelAccountSubscription,
    providerName: String,
    index: Int,
    switching: Boolean,
    groupSwitching: Boolean,
    resetting: Boolean,
    resetDialogOpen: Boolean,
    restoreFocusAfterReset: Boolean,
    actionsEnabled: Boolean,
    activateAccount: (String) -> Unit,
    accountActionsEnabled: Boolean,
    holdFocusReturn: Boolean,
    reconnect: () -> Unit,
    disconnect: () -> Unit,
    requestReset: () -> Unit,
    onResetFocusRestored: () -> Unit,
    nowMillis: () -> Long,
) {
    val visibleName = account.visibleName
    val accessibleName = accountDisplayName(account, index)
    val isActive = account.isActive == true
    val plan =
        account.planType?.trim()?.takeIf(String::isNotEmpty)?.replaceFirstChar { it.titlecase() }
    val statusText =
        if (account.needsReconnect) stringResource(UiR.string.settings_account_reconnect) else null
    val colors = MaterialTheme.colorScheme
    val selectionEnabled = actionsEnabled && !account.needsReconnect
    val foreground = colors.onSurface
    val resetCredits = account.availableResetCredits()
    val showReset = resetCredits != null
    val resetEnabled = actionsEnabled && !resetting && !switching
    val rowFocus = remember { FocusRequester() }
    val reconnectFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    val resetButtonFocus = remember { FocusRequester() }
    var resetFocused by remember { mutableStateOf(false) }
    // Capture focus before Compose detaches a hidden reset button.
    val restoreHiddenResetFocus = !showReset && resetFocused
    if (restoreFocusAfterReset || restoreHiddenResetFocus) {
        val target =
            when {
                resetDialogOpen || resetting -> null
                showReset -> resetButtonFocus.takeIf { resetEnabled }
                account.needsReconnect -> reconnectFocus.takeIf { accountActionsEnabled }
                else -> rowFocus.takeIf { selectionEnabled }
            }
        if (target != null && LocalWindowInfo.current.isWindowFocused) {
            LaunchedWhenInteractive(target) {
                if (restoreFocusAfterReset) onResetFocusRestored()
                if (restoreHiddenResetFocus) resetFocused = false
                target.restoreFocusIfKeyboard(inputMode)
            }
        }
    }
    val okou = LocalOkouColors.current
    // iOS Subscriptions: the account is one card. Its identity row comes first, then one row for
    // each allowance meter (or the expired sign-in), then its credits and resets.
    SettingsGroup {
        CompositionLocalProvider(LocalContentColor provides foreground) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f)
                        .focusRequester(rowFocus)
                        .semantics {
                            if (groupSwitching) disabled()
                            if (visibleName == null) {
                                contentDescription = accessibleName
                            }
                        }
                        .updateFocusOutline(RoundedCornerShape(12.dp), foreground)
                        .selectable(
                            selected = isActive,
                            interactionSource = null,
                            indication = settingsRowRipple,
                            enabled = selectionEnabled,
                            role = Role.RadioButton,
                            onClick = { if (!groupSwitching) activateAccount(account.id) },
                        )
                        .heightIn(min = OkouControl.groupedRow)
                        .padding(start = OkouSpace.lg, top = OkouSpace.sm, bottom = OkouSpace.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                ) {
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
                    ) {
                        // The email in body medium on one line, truncated in the middle.
                        if (visibleName != null) {
                            Text(
                                visibleName,
                                color = foreground,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                            )
                        }
                        // The plan is a quiet capsule in caption medium on the nested fill.
                        if (plan != null) {
                            Text(
                                plan,
                                Modifier.background(okou.tokens.nestedFill, CircleShape)
                                    .padding(horizontal = OkouSpace.six, vertical = OkouSpace.one),
                                style = MaterialTheme.typography.labelMedium,
                                color = foreground,
                            )
                        }
                    }
                    Box(
                        Modifier.size(OkouIconSize.large),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (switching) {
                            val switchingDescription =
                                stringResource(R.string.settings_account_switching)
                            // Status is a quiet muted spinner (iOS `OkouLoadingRow`), not amber.
                            OkouCircularProgressIndicator(
                                Modifier.size(OkouIconSize.standard).semantics {
                                    contentDescription = switchingDescription
                                    liveRegion = LiveRegionMode.Polite
                                },
                                color = colors.onSurfaceVariant,
                                strokeWidth = OkouSpace.two,
                            )
                        } else {
                            OkouRowCheckmark(isActive)
                        }
                    }
                }
                AccountMenu(
                    providerName,
                    accessibleName,
                    accountActionsEnabled,
                    holdFocusReturn,
                    reconnect,
                    disconnect,
                )
            }
        }
        if (account.needsReconnect) {
            // iOS: without a valid sign-in there is no usage to show; one red row says what to
            // do and carries the Reconnect action.
            SettingsDivider(startInset = OkouListDefaults.DividerInset)
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = OkouControl.groupedRow)
                    .padding(start = OkouSpace.lg, end = OkouSpace.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            ) {
                Text(
                    statusText.orEmpty(),
                    Modifier.weight(1f),
                    color = colors.error,
                    style = MaterialTheme.typography.bodyLarge,
                )
                OkouActionButton(
                    stringResource(UiR.string.okou_action_reconnect),
                    rememberModalOpener(reconnectFocus, holdFocusReturn, reconnect),
                    Modifier.focusRequester(reconnectFocus),
                    enabled = accountActionsEnabled,
                    treatment = OkouActionTreatment.Text,
                )
            }
        } else {
            val quotas = account.quotas()
            val currentTime =
                rememberModelAccountResetClock(
                    account,
                    account.resetClockDeadlines(quotas),
                    nowMillis,
                )
            if (quotas.isEmpty()) {
                // Unknown usage is one muted row.
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                SettingsCardBlock {
                    SettingsDetailStatus(
                        stringResource(R.string.settings_quota_unavailable),
                        style = MaterialTheme.typography.bodyLarge,
                        inset = 0.dp,
                    )
                }
            } else {
                // One meter per row, full width, shortest window first (iOS `OkouUsageMeter`).
                quotas.forEach { quota ->
                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
                    ModelAccountQuotaRow(
                        quota,
                        currentTime,
                        Modifier.fillMaxWidth()
                            .padding(OkouListDefaults.RowContentPadding)
                            .okouAnimateContentSize(),
                    )
                }
            }
            val observedAt = account.subscriptionUsageCachedAt?.let { Instant.parseOrNull(it) }
            if (observedAt != null && quotas.isNotEmpty()) {
                SettingsDetailStatus(
                    formatRelativeDateTime(
                        observedAt,
                        LocalLocale.current.platformLocale,
                        currentTime,
                        todayRes = R.string.settings_quota_updated_today,
                        otherRes = R.string.settings_quota_updated,
                    ),
                )
            }
            val providerCredits = account.subscriptionCredits
            if (providerCredits is CanonicalOptional.Present) {
                val credits = providerCredits.value
                val balance = credits?.balance
                val value =
                    when {
                        credits?.unlimited == true ->
                            stringResource(R.string.settings_credits_unlimited)
                        balance == null ->
                            stringResource(R.string.settings_credits_unavailable_value)
                        balance > 0 && balance < 0.01 ->
                            stringResource(R.string.settings_credits_less_than, formatBalance(0.01))
                        else -> formatBalance(balance)
                    }
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                SettingsCardBlock {
                    SettingsValueLine(
                        stringResource(R.string.settings_provider_credit_balance, providerName),
                        value,
                    )
                }
            }
            if (resetCredits != null) {
                ModelAccountResetSection(
                    credits = resetCredits,
                    expiresAt = account.resetCreditExpiresAt(currentTime),
                    nowMillis = currentTime,
                    resetting = resetting,
                    enabled = resetEnabled,
                    resetButtonFocus = resetButtonFocus,
                    onResetFocusChanged = { resetFocused = it },
                    onRequestReset = {
                        if (resetFocused) focusManager.clearFocus()
                        requestReset()
                    },
                )
            }
        }
    }
}

/**
 * The account's reset credits as two rows of its card, as iOS draws "Reset usage": the count as a
 * value row with its expiry under it, then the action as a row of its own.
 */
@Composable
private fun ModelAccountResetSection(
    credits: Long,
    expiresAt: Instant?,
    nowMillis: Long,
    resetting: Boolean,
    enabled: Boolean,
    resetButtonFocus: FocusRequester,
    onResetFocusChanged: (Boolean) -> Unit,
    onRequestReset: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val locale = LocalLocale.current.platformLocale
    val countText = remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(credits)
    SettingsDivider(startInset = OkouListDefaults.DividerInset)
    SettingsCardBlock(verticalSpacing = OkouSpace.two) {
        SettingsValueLine(stringResource(R.string.settings_account_reset_available), countText)
        if (expiresAt != null) {
            val expiringSoon = expiresAt.isResetCreditExpiringSoon(nowMillis)
            Text(
                expiryLabel(expiresAt, locale, nowMillis),
                Modifier.fillMaxWidth(),
                color = if (expiringSoon) colors.error else colors.onSurfaceVariant,
                fontWeight = if (expiringSoon) FontWeight.Medium else null,
                style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            )
        }
    }
    SettingsDivider(startInset = OkouListDefaults.DividerInset)
    val resetLabelText = stringResource(R.string.settings_account_reset_action)
    val resettingLabelText = stringResource(R.string.settings_account_resetting)
    // The action row's text starts on the card's text edge (the text button's own 12 dp inset).
    Box(
        Modifier.fillMaxWidth()
            .heightIn(min = OkouControl.groupedRow)
            .padding(horizontal = OkouSpace.xs),
        contentAlignment = Alignment.CenterStart,
    ) {
        OkouActionButton(
            label = if (resetting) resettingLabelText else resetLabelText,
            onClick = onRequestReset,
            enabled = enabled,
            treatment = OkouActionTreatment.Text,
            layoutLabels = listOf(resetLabelText, resettingLabelText),
            pending = resetting,
            modifier =
                Modifier.focusRequester(resetButtonFocus)
                    .onFocusChanged { onResetFocusChanged(it.isFocused) }
                    .heightIn(min = OkouControl.minimumTarget),
        )
    }
}

@Composable
fun modelAccountQuotaLabel(quota: ModelAccountQuota): String {
    val modelLabel = quota.modelLabel?.trim()?.takeIf(String::isNotEmpty)
    if (quota.period == QuotaPeriod.ModelWeek && modelLabel != null) {
        return stringResource(R.string.settings_model_weekly_quota, modelLabel)
    }
    val seconds = quota.windowSeconds
    val isWeekly = quota.period == QuotaPeriod.Week || quota.period == QuotaPeriod.ModelWeek
    return when {
        seconds == 604_800.0 || seconds == null && isWeekly ->
            stringResource(R.string.settings_weekly_quota)
        seconds != null && seconds >= 86_400 && seconds % 86_400 == 0.0 ->
            stringResource(R.string.settings_day_quota, (seconds / 86_400).toInt())
        seconds != null && seconds >= 3_600 && seconds % 3_600 == 0.0 ->
            stringResource(R.string.settings_hour_quota, (seconds / 3_600).toInt())
        seconds != null && seconds >= 60 && seconds % 60 == 0.0 ->
            stringResource(R.string.settings_minute_quota, (seconds / 60).toInt())
        seconds == null && quota.period == QuotaPeriod.Short ->
            stringResource(R.string.settings_hour_quota, 5)
        else -> stringResource(R.string.settings_quota)
    }
}

/** What is left of an allowance, in iOS's words: "64% remaining", or "Limit reached" at zero. */
@Composable
fun modelAccountRemainingLabel(remaining: Double): String {
    if (remaining <= 0.0) return stringResource(R.string.settings_quota_limit_reached)
    val percent =
        NumberFormat.getPercentInstance(LocalLocale.current.platformLocale).format(remaining / 100)
    return stringResource(R.string.settings_quota_remaining, percent)
}

/** One allowance: what is left and when it resets, on the shared meter. */
@Composable
fun ModelAccountQuotaRow(
    quota: ModelAccountQuota,
    nowMillis: Long,
    modifier: Modifier = Modifier,
) {
    val label = modelAccountQuotaLabel(quota)
    val reset = quota.resetAt?.let { quotaResetLabel(it, nowMillis) }
    val remaining = quota.remaining
    if (remaining != null) {
        OkouUsageMeter(label, remaining, modelAccountRemainingLabel(remaining), modifier, reset)
        return
    }
    // The window is known but its use is not: its name, and when it resets if that much is known.
    Column(
        modifier.semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(OkouSpace.six),
    ) {
        Text(
            label,
            color = LocalOkouColors.current.tokens.foreground,
            style = MaterialTheme.typography.bodyLarge,
        )
        SettingsDetailStatus(
            reset ?: stringResource(R.string.settings_quota_unavailable),
            inset = 0.dp,
        )
    }
}

/** [nowMillis] for one account's allowance and reset-credit deadlines until the last passes. */
@Composable
fun rememberModelAccountResetClock(
    account: ModelAccountSubscription,
    deadlines: List<Instant>,
    nowMillis: () -> Long = System::currentTimeMillis,
): Long =
    key(account, nowMillis, rememberSystemTimeFormatRevision()) {
        rememberExpiryClock(deadlines, now = { Instant.fromEpochMilliseconds(nowMillis()) })
            .toEpochMilliseconds()
    }

/**
 * iOS `OkouUsageMeter.resetText`: a wait under a day in hours and minutes, otherwise the weekday
 * and time. Past a week, where a weekday would name the wrong day, the date.
 */
@Composable
private fun quotaResetLabel(resetAt: Instant, nowMillis: Long): String {
    val context = LocalContext.current
    val locale = LocalLocale.current.platformLocale
    val revision = rememberSystemTimeFormatRevision()
    val wait = resetAt - Instant.fromEpochMilliseconds(nowMillis)
    return when {
        wait <= 1.minutes -> stringResource(R.string.settings_quota_resets_soon)
        wait < 1.days -> {
            val duration =
                remember(wait, locale) {
                    formatRemainingDuration(locale, wait, MeasureFormat.FormatWidth.SHORT)
                }
            stringResource(R.string.settings_quota_resets_in, duration)
        }
        else -> {
            val withinWeek = wait < 7.days
            val moment =
                remember(context, resetAt, locale, withinWeek, revision) {
                    val hour = if (AndroidDateFormat.is24HourFormat(context)) "Hm" else "hm"
                    val skeleton = (if (withinWeek) "EEE" else "MMMd") + hour
                    val pattern = AndroidDateFormat.getBestDateTimePattern(locale, skeleton)
                    SimpleDateFormat(pattern, locale)
                        .apply { timeZone = TimeZone.getDefault() }
                        .format(Date(resetAt.toEpochMilliseconds()))
                }
            stringResource(R.string.settings_quota_resets, moment)
        }
    }
}

@Composable
private fun expiryLabel(value: Instant, locale: Locale, nowMillis: Long): String =
    formatRelativeDateTime(
        value,
        locale,
        nowMillis,
        todayRes = R.string.settings_account_reset_expires_today,
        otherRes = R.string.settings_account_reset_expires,
    )

@Composable
private fun formatRelativeDateTime(
    value: Instant,
    locale: Locale,
    nowMillis: Long,
    @StringRes todayRes: Int,
    @StringRes otherRes: Int,
): String {
    val context = LocalContext.current
    val revision = rememberSystemTimeFormatRevision()
    val (days, time, weekday, shortDate) =
        remember(context, value, locale, nowMillis, revision) {
            val zone = TimeZone.getDefault()
            val targetMillis = value.toEpochMilliseconds()
            val target = Date(targetMillis)
            val calendar = Calendar.getInstance(IcuTimeZone.getTimeZone(zone.id), locale)
            calendar.timeInMillis = nowMillis
            val today = calendar.get(Calendar.JULIAN_DAY)
            calendar.time = target
            val dayOffset = calendar.get(Calendar.JULIAN_DAY) - today
            val formattedTime = formatClockTime(context, locale, targetMillis, zone)
            val formattedWeekday =
                if (dayOffset in 1..6) {
                    SimpleDateFormat("EEE", locale).apply { timeZone = zone }.format(target)
                } else ""
            val formattedDate =
                if (dayOffset !in 0..6) {
                    DateFormat.getDateInstance(DateFormat.SHORT, locale)
                        .apply { timeZone = zone }
                        .format(target)
                } else ""
            RelativeDateTimeParts(dayOffset, formattedTime, formattedWeekday, formattedDate)
        }
    return when {
        days == 0 -> stringResource(todayRes, time)
        days in 1..6 -> stringResource(otherRes, weekday, time)
        else -> stringResource(otherRes, shortDate, time)
    }
}

private data class RelativeDateTimeParts(
    val days: Int,
    val time: String,
    val weekday: String,
    val shortDate: String,
)

@Composable
internal fun formatBalance(value: Number): String {
    val locale = LocalLocale.current.platformLocale
    return remember(locale) {
            NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
        }
        .format(value)
}
