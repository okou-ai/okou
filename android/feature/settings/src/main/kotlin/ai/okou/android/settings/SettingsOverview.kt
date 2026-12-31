package ai.okou.android.settings

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LazySettingsPage
import ai.okou.android.LocalSettingsRowPin
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.UpdateSettings
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowLeading
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.feature.settings.R
import ai.okou.android.preferences.*
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.SettingsDestination.*
import ai.okou.android.state.rememberSavedNullableEnum
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyLayoutScrollScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** App-owned controls that share the overview with Settings rows. */
class SettingsOverviewSlots(
    val position: LazyListState,
    val preferenceState: MemberPreferencesState?,
    val profile: @Composable () -> Unit,
    val workspace: @Composable (creditRows: @Composable () -> Unit) -> Unit,
    val workspaceStatus: String?,
    val notifications: (@Composable () -> Unit)?,
    val appUpdates: UpdateSettings?,
    val support: @Composable () -> Unit,
    val accountEmail: String?,
    val revealAccountFailure: (suspend () -> Unit)? = null,
    val account: @Composable (accountRows: @Composable () -> Unit) -> Unit,
)

private enum class OverviewItem(
    vararg val destinations: SettingsDestination,
    val isPreference: Boolean = false,
) {
    Profile,
    Workspace(CreditBalance, CreditUsage),
    Models(ModelAccounts, ModelUsage),
    Tools(BuiltInTools),
    Personal(Instructions, ProactiveServices),
    Appearance(isPreference = true),
    ColorTheme(isPreference = true),
    Language(isPreference = true),
    Timezone(isPreference = true),
    Status,
    Device(DeveloperOptions),
    Support,
    About(OpenSourceLicenses),
    AccountRows(Account),
}

private val preferenceRows = OverviewItem.entries.filter { it.isPreference }

private fun SettingsOverviewSlots.overviewItems(pages: SettingsPageAvailability) =
    OverviewItem.entries.filter { item ->
        when (item) {
            OverviewItem.Tools -> pages.showBuiltInTools
            OverviewItem.Status -> workspaceStatus != null
            OverviewItem.Device ->
                notifications != null || appUpdates != null || pages.showDeveloperOptions
            else -> true
        }
    }

/** Redirects and window size changes can put the keyboard target outside the saved viewport. */
internal suspend fun SettingsOverviewSlots.revealForFocus(
    action: SettingsFocusAction,
    pages: SettingsPageAvailability,
) {
    val page =
        when (action) {
            SettingsFocusAction.Discard -> return
            SettingsFocusAction.Email -> Account
            is SettingsFocusAction.Row -> action.page
        }
    val items = overviewItems(pages)
    position.revealItem(items, items.first { page in it.destinations })
}

private suspend fun LazyListState.revealItem(items: List<OverviewItem>, target: OverviewItem) {
    if (layoutInfo.visibleItemsInfo.none { it.key == target }) {
        scrollToItem(items.indexOf(target))
    }
}

@Composable
internal fun SettingsOverview(
    modifier: Modifier,
    progress: @Composable () -> Unit,
    slots: SettingsOverviewSlots,
    pages: SettingsPageAvailability,
    defaultModel: DefaultModelSettings?,
    preferences: MemberPreferencesModel?,
    cachedPreferences: CachedMemberPreferences?,
    snackbar: SnackbarHostState,
    onFeedbackInOverlay: (Boolean) -> Unit,
    modelAccountsFocus: FocusRequester,
    focusFor: (SettingsDestination) -> Modifier,
    openPage: (SettingsDestination) -> Unit,
    emailUpdates: @Composable () -> Unit,
) {
    @Composable
    fun PageRow(
        page: SettingsDestination,
        @StringRes label: Int,
        @DrawableRes icon: Int,
        supportingText: String? = null,
    ) {
        SettingsRow(
            stringResource(label),
            leading = {
                if (page == CreditBalance || page == CreditUsage) WorkspaceCardIcon(icon)
                else SettingsIcon(icon)
            },
            modifier = focusFor(page),
            supportingText = supportingText,
            onClick = { openPage(page) },
        )
    }

    val state = slots.preferenceState
    val items = slots.overviewItems(pages)
    val pinned = rememberSavedNullableEnum<OverviewItem>()
    val restored = remember { pinned.value }
    if (restored != null) {
        LaunchedWhenInteractive {
            val index = items.indexOf(restored)
            if (index < 0) {
                pinned.value = null
                return@LaunchedWhenInteractive
            }
            slots.position.restorePinnedItem(restored, index)
        }
    }
    slots.revealAccountFailure?.let { reveal ->
        LaunchedWhenInteractive {
            // A shorter window can restore the list without composing the inline error.
            slots.position.revealItem(items, OverviewItem.AccountRows)
            reveal()
        }
    }
    slots.appUpdates?.let { it.feedback(snackbar) }
    LazySettingsPage(
        state = slots.position,
        progress = progress,
        modifier = modifier,
    ) {
        items(items, key = { it }) { item ->
            CompositionLocalProvider(
                LocalSettingsRowPin provides { active -> pinned.value = item.takeIf { active } },
            ) {
                when (item) {
                    OverviewItem.Profile -> slots.profile()
                    OverviewItem.Workspace ->
                        slots.workspace {
                            WorkspaceCardDivider()
                            PageRow(
                                CreditBalance,
                                R.string.settings_credit_balance,
                                UiR.drawable.okou_ic_coins,
                            )
                            WorkspaceCardDivider()
                            PageRow(
                                CreditUsage,
                                UiR.string.okou_credit_usage,
                                UiR.drawable.okou_ic_history,
                            )
                            WorkspaceCardDivider()
                        }
                    OverviewItem.Models ->
                        OverviewGroup(UiR.string.settings_models) {
                            DefaultModelSetting(
                                defaultModel,
                                snackbar,
                                onFeedbackInOverlay,
                                fallbackFocus = modelAccountsFocus,
                            )
                            PageRow(
                                ModelAccounts,
                                R.string.settings_model_accounts,
                                UiR.drawable.okou_ic_cpu,
                            )
                            if (pages.showModelUsage) {
                                SettingsDivider()
                                PageRow(
                                    ModelUsage,
                                    R.string.settings_model_usage,
                                    UiR.drawable.okou_ic_monitoring,
                                )
                            }
                        }
                    OverviewItem.Tools ->
                        OverviewGroup(UiR.string.settings_tools) {
                            PageRow(
                                BuiltInTools,
                                R.string.settings_built_in_tools,
                                R.drawable.okou_ic_build,
                            )
                        }
                    OverviewItem.Personal ->
                        OverviewGroup(UiR.string.settings_my_okou) {
                            PageRow(
                                Instructions,
                                R.string.instructions_title,
                                UiR.drawable.okou_ic_pencil,
                            )
                            if (pages.showProactiveServices) {
                                SettingsDivider()
                                PageRow(
                                    ProactiveServices,
                                    R.string.settings_proactive_services,
                                    UiR.drawable.okou_ic_auto_awesome,
                                )
                            }
                        }
                    OverviewItem.Appearance -> {
                        OkouSectionHeader(
                            stringResource(R.string.settings_preferences),
                            Modifier.padding(bottom = OkouListDefaults.HeaderSpacing),
                        )
                        PreferenceRow(item) {
                            AppearanceSetting(
                                state?.theme ?: cachedPreferences?.theme ?: MemberTheme.SYSTEM,
                                preferences?.let { it::selectTheme },
                            )
                        }
                    }
                    OverviewItem.ColorTheme ->
                        PreferenceRow(item) {
                            ColorThemeSetting(
                                state?.colorTheme
                                    ?: cachedPreferences?.colorTheme
                                    ?: MemberColorTheme.DEFAULT,
                                preferences?.let { it::selectColorTheme },
                            )
                        }
                    OverviewItem.Language ->
                        PreferenceRow(item) {
                            LanguageSetting(
                                state,
                                cachedPreferences,
                                preferences?.let { it::selectLocale },
                            )
                        }
                    OverviewItem.Timezone -> {
                        PreferenceRow(item) {
                            TimezoneSetting(
                                state,
                                cachedPreferences,
                                preferences?.let { owner -> { owner.selectTimezone(it) } },
                            )
                        }
                        if (state != null)
                            TimezoneScheduleFeedback(
                                state,
                                Modifier.padding(top = OkouListDefaults.NoteSpacing),
                            )
                    }
                    OverviewItem.Status -> SettingsDetailStatus(checkNotNull(slots.workspaceStatus))
                    OverviewItem.Device -> {
                        val developerOptions: (@Composable () -> Unit)? =
                            if (pages.showDeveloperOptions) {
                                {
                                    PageRow(
                                        DeveloperOptions,
                                        R.string.settings_developer_options,
                                        UiR.drawable.okou_ic_code,
                                    )
                                }
                            } else null
                        val deviceRows =
                            listOfNotNull(
                                slots.notifications,
                                slots.appUpdates?.row,
                                developerOptions,
                            )
                        OverviewGroup(UiR.string.on_this_device) {
                            deviceRows.forEachIndexed { index, row ->
                                if (index > 0) SettingsDivider()
                                row()
                            }
                        }
                    }
                    OverviewItem.Support ->
                        OverviewGroup(UiR.string.settings_support) { slots.support() }
                    OverviewItem.About ->
                        OverviewGroup(UiR.string.settings_about) {
                            PageRow(
                                OpenSourceLicenses,
                                R.string.settings_open_source_licenses,
                                UiR.drawable.okou_ic_description,
                            )
                        }
                    OverviewItem.AccountRows ->
                        slots.account {
                            PageRow(
                                Account,
                                R.string.settings_account_security,
                                UiR.drawable.okou_ic_account_circle,
                                slots.accountEmail,
                            )
                            SettingsDivider()
                            emailUpdates()
                        }
                }
                if (item != items.last() && (!item.isPreference || item == preferenceRows.last())) {
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun PreferenceRow(item: OverviewItem, content: @Composable () -> Unit) {
    OkouGroupedItem(
        index = preferenceRows.indexOf(item),
        count = preferenceRows.size,
        dividerInset = OkouListDefaults.DividerInsetWithLeading,
        content = content,
    )
}

// A restored LazyListState has a viewport but no pins. Compose the overlay owner once so
// it can re-pin itself, then restore the viewport in the same frame, before a touch return.
private suspend fun LazyListState.restorePinnedItem(item: OverviewItem, index: Int) {
    scroll {
        if (layoutInfo.visibleItemsInfo.any { it.key == item }) return@scroll
        val first = firstVisibleItemIndex
        val offset = firstVisibleItemScrollOffset
        val scope = LazyLayoutScrollScope(this@restorePinnedItem, this)
        scope.snapToItem(index, 0)
        scope.snapToItem(first, offset)
    }
}

// LazySettingsPage already supplies the full card width to each inset group.
@Composable
private fun OverviewGroup(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    SettingsSection(stringResource(title)) { OkouInsetGroup(content = content) }
}

/**
 * The icon of a row that shares a card with a 40 dp mark (the workspace logo), centred in the
 * mark's slot so every title in the card starts on one edge.
 */
@Composable
fun WorkspaceCardIcon(@DrawableRes icon: Int) {
    OkouRowLeading(slot = OkouAvatarSize.account) { SettingsIcon(icon) }
}

/** The workspace card's separator: its rows share the 40 dp slot of the workspace's logo. */
@Composable
private fun WorkspaceCardDivider() {
    SettingsDivider(startInset = OkouListDefaults.DividerInsetWithAccount)
}
