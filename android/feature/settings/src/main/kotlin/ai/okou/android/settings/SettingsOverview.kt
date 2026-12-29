package ai.okou.android.settings

import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowLeading
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.feature.settings.R
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.preferences.MemberPreferencesSettings
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.SettingsDestination.*
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource

/** App-owned controls that share the overview with Settings rows. */
class SettingsOverviewSlots(
    val profile: @Composable () -> Unit,
    val workspace: @Composable (creditRows: @Composable () -> Unit) -> Unit,
    val workspaceStatus: String?,
    val notifications: (@Composable () -> Unit)?,
    val appUpdates: (@Composable () -> Unit)?,
    val support: @Composable () -> Unit,
    val accountEmail: String?,
    val account: @Composable (accountRows: @Composable () -> Unit) -> Unit,
)

@Composable
internal fun ColumnScope.SettingsOverview(
    slots: SettingsOverviewSlots,
    pages: SettingsPageAvailability,
    defaultModel: DefaultModelSettings?,
    preferences: MemberPreferencesModel?,
    cachedPreferences: CachedMemberPreferences?,
    emailSubscription: EmailSubscriptionSettings?,
    actionsEnabled: Boolean,
    startupReadFailed: Boolean,
    snackbar: SnackbarHostState,
    onFeedbackInOverlay: (Boolean) -> Unit,
    modelAccountsFocus: FocusRequester,
    focusFor: (SettingsDestination) -> Modifier,
    openPage: (SettingsDestination) -> Unit,
    emailModifier: Modifier,
    openAccountFromEmail: () -> Unit,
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

    slots.profile()
    slots.workspace {
        WorkspaceCardDivider()
        PageRow(CreditBalance, R.string.settings_credit_balance, UiR.drawable.okou_ic_coins)
        WorkspaceCardDivider()
        PageRow(CreditUsage, UiR.string.okou_credit_usage, UiR.drawable.okou_ic_history)
        WorkspaceCardDivider()
    }
    SettingsSection(stringResource(UiR.string.settings_models)) {
        SettingsGroup {
            DefaultModelSetting(
                defaultModel,
                snackbar,
                onFeedbackInOverlay,
                fallbackFocus = modelAccountsFocus,
            )
            PageRow(ModelAccounts, R.string.settings_model_accounts, UiR.drawable.okou_ic_cpu)
            if (pages.showModelUsage) {
                SettingsDivider()
                PageRow(ModelUsage, R.string.settings_model_usage, UiR.drawable.okou_ic_monitoring)
            }
        }
    }
    if (pages.showBuiltInTools) {
        SettingsSection(stringResource(UiR.string.settings_tools)) {
            SettingsGroup {
                PageRow(BuiltInTools, R.string.settings_built_in_tools, R.drawable.okou_ic_build)
            }
        }
    }
    SettingsSection(stringResource(UiR.string.settings_my_okou)) {
        SettingsGroup {
            PageRow(Instructions, R.string.instructions_title, UiR.drawable.okou_ic_pencil)
            if (pages.showProactiveServices) {
                SettingsDivider()
                PageRow(
                    ProactiveServices,
                    R.string.settings_proactive_services,
                    UiR.drawable.okou_ic_auto_awesome,
                )
            }
        }
    }
    MemberPreferencesSettings(preferences, cachedPreferences)
    slots.workspaceStatus?.let { SettingsDetailStatus(it) }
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
    val deviceRows = listOfNotNull(slots.notifications, slots.appUpdates, developerOptions)
    if (deviceRows.isNotEmpty()) {
        SettingsSection(stringResource(UiR.string.on_this_device)) {
            SettingsGroup {
                deviceRows.forEachIndexed { index, row ->
                    if (index > 0) SettingsDivider()
                    row()
                }
            }
        }
    }
    SettingsSection(stringResource(UiR.string.settings_support)) {
        SettingsGroup { slots.support() }
    }
    SettingsSection(stringResource(UiR.string.settings_about)) {
        SettingsGroup {
            PageRow(
                OpenSourceLicenses,
                R.string.settings_open_source_licenses,
                UiR.drawable.okou_ic_description,
            )
        }
    }
    slots.account {
        PageRow(
            Account,
            R.string.settings_account_security,
            UiR.drawable.okou_ic_account_circle,
            slots.accountEmail,
        )
        SettingsDivider()
        EmailSubscriptionSetting(
            emailSubscription,
            modifier = emailModifier,
            actionsEnabled = actionsEnabled,
            startupReadFailed = startupReadFailed,
            openAccount = openAccountFromEmail,
        )
    }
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
