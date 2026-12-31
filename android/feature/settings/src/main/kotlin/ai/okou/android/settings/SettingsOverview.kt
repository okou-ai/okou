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
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowLeading
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.feature.settings.R
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.preferences.MemberPreferencesSettings
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.SettingsDestination.*
import ai.okou.android.state.rememberSavedNullableEnum
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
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
    val profile: @Composable () -> Unit,
    val workspace: @Composable (creditRows: @Composable () -> Unit) -> Unit,
    val workspaceStatus: String?,
    val notifications: (@Composable () -> Unit)?,
    val appUpdates: UpdateSettings?,
    val support: @Composable () -> Unit,
    val accountEmail: String?,
    val account: @Composable (accountRows: @Composable () -> Unit) -> Unit,
)

private enum class OverviewSection(vararg val destinations: SettingsDestination) {
    Profile,
    Workspace(CreditBalance, CreditUsage),
    Models(ModelAccounts, ModelUsage),
    Tools(BuiltInTools),
    Personal(Instructions, ProactiveServices),
    Preferences,
    Status,
    Device(DeveloperOptions),
    Support,
    About(OpenSourceLicenses),
    AccountRows(Account),
}

private fun SettingsOverviewSlots.sections(pages: SettingsPageAvailability) =
    OverviewSection.entries.filter { section ->
        when (section) {
            OverviewSection.Tools -> pages.showBuiltInTools
            OverviewSection.Status -> workspaceStatus != null
            OverviewSection.Device ->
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
    val sections = sections(pages)
    val target = sections.first { page in it.destinations }
    if (position.layoutInfo.visibleItemsInfo.none { it.key == target }) {
        position.scrollToItem(sections.indexOf(target))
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

    val sections = slots.sections(pages)
    val pinned = rememberSavedNullableEnum<OverviewSection>()
    val restored = remember { pinned.value }
    if (restored != null) {
        LaunchedWhenInteractive {
            val index = sections.indexOf(restored)
            if (index < 0) {
                pinned.value = null
                return@LaunchedWhenInteractive
            }
            slots.position.restorePinnedSection(restored, index)
        }
    }
    slots.appUpdates?.let { it.feedback(snackbar) }
    LazySettingsPage(
        state = slots.position,
        progress = progress,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        items(sections, key = { it }) { section ->
            CompositionLocalProvider(
                LocalSettingsRowPin provides { active -> pinned.value = section.takeIf { active } },
            ) {
                when (section) {
                    OverviewSection.Profile -> slots.profile()
                    OverviewSection.Workspace ->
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
                    OverviewSection.Models ->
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
                    OverviewSection.Tools ->
                        OverviewGroup(UiR.string.settings_tools) {
                            PageRow(
                                BuiltInTools,
                                R.string.settings_built_in_tools,
                                R.drawable.okou_ic_build,
                            )
                        }
                    OverviewSection.Personal ->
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
                    OverviewSection.Preferences ->
                        MemberPreferencesSettings(preferences, cachedPreferences)
                    OverviewSection.Status ->
                        SettingsDetailStatus(checkNotNull(slots.workspaceStatus))
                    OverviewSection.Device -> {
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
                    OverviewSection.Support ->
                        OverviewGroup(UiR.string.settings_support) { slots.support() }
                    OverviewSection.About ->
                        OverviewGroup(UiR.string.settings_about) {
                            PageRow(
                                OpenSourceLicenses,
                                R.string.settings_open_source_licenses,
                                UiR.drawable.okou_ic_description,
                            )
                        }
                    OverviewSection.AccountRows ->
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
            }
        }
    }
}

// A restored LazyListState has a viewport but no pins. Compose the overlay owner once so
// it can re-pin itself, then restore the viewport in the same frame, before a touch return.
private suspend fun LazyListState.restorePinnedSection(section: OverviewSection, index: Int) {
    scroll {
        if (layoutInfo.visibleItemsInfo.any { it.key == section }) return@scroll
        val first = firstVisibleItemIndex
        val offset = firstVisibleItemScrollOffset
        val scope = LazyLayoutScrollScope(this@restorePinnedSection, this)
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
