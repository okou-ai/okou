package ai.okou.android.settings

import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.SettingsDestination.*

internal enum class SettingsRedirect(
    val destination: SettingsDestination,
    val overviewOrigin: SettingsDestination?,
) {
    DeveloperOptionsUnavailable(Overview, Account),
    ModelUsageUnavailable(Overview, ModelAccounts),
    MemberBalancesUnavailable(CreditBalance, null),
}

internal class SettingsPageAvailability(
    settings: WorkspaceSettingsState?,
    private val credits: CreditBalanceState?,
    hasBuiltInTools: Boolean,
    hasProactiveServices: Boolean,
    workspaceLoading: Boolean,
    private val startupReadFailed: Boolean,
) {
    private enum class Availability {
        Pending,
        Available,
        Unavailable,
    }

    private val missingSettings = settings == null && !workspaceLoading
    private val switches = settings?.conversationOptions
    private val developerOptions = switchAccess(switches?.value?.debug)
    private val modelUsage = switchAccess(switches?.value?.usageSubscriptionTokens)
    private val memberBalancesUnavailable =
        missingSettings ||
            (credits != null &&
                (!credits.showWorkspaceCredits ||
                    credits.orgMembers.value?.let { it.size <= 1 } == true))

    val showDeveloperOptions = developerOptions == Availability.Available
    val showModelUsage = modelUsage == Availability.Available
    val showBuiltInTools = settings == null || hasBuiltInTools
    val showProactiveServices = settings == null || hasProactiveServices

    private fun switchAccess(enabled: Boolean?): Availability =
        when {
            enabled == true -> Availability.Available
            enabled == false || switches?.initialFailure == true || missingSettings ->
                Availability.Unavailable
            else -> Availability.Pending
        }

    fun redirectFrom(page: SettingsDestination): SettingsRedirect? =
        when {
            page.belongsToOverviewOrigin(DeveloperOptions) &&
                developerOptions == Availability.Unavailable ->
                SettingsRedirect.DeveloperOptionsUnavailable
            page == ModelUsage && modelUsage == Availability.Unavailable ->
                SettingsRedirect.ModelUsageUnavailable
            page == MemberCreditBalances && memberBalancesUnavailable ->
                SettingsRedirect.MemberBalancesUnavailable
            else -> null
        }

    fun showReadFailure(page: SettingsDestination): Boolean =
        when (page) {
            ModelAccounts,
            ModelUsage,
            CreditBalance,
            MemberCreditBalances,
            CreditUsage,
            FeatureSwitches -> missingSettings
            BuiltInTools -> missingSettings || !showBuiltInTools
            ProactiveServices -> missingSettings || !showProactiveServices
            else -> false
        }

    // A failed read can remove the row without revoking access to the detail page.
    private fun memberBalancesRow(): Availability =
        when {
            memberBalancesUnavailable -> Availability.Unavailable
            credits == null -> Availability.Pending
            credits.usagePack.value != null && credits.showMemberCreditBalances ->
                Availability.Available
            credits.usagePack.initialFailure ||
                credits.memberCredits.initialFailure ||
                credits.orgMembers.initialFailure -> Availability.Unavailable
            else -> Availability.Pending
        }

    fun returnToRow(
        page: SettingsDestination,
        focusTaken: () -> Boolean,
    ): SettingsFocusAction? {
        val row =
            when (page) {
                DeveloperOptions,
                FeatureSwitches -> developerOptions
                ModelUsage -> modelUsage
                MemberCreditBalances -> memberBalancesRow()
                BuiltInTools ->
                    if (showBuiltInTools) Availability.Available else Availability.Unavailable
                ProactiveServices ->
                    if (showProactiveServices) Availability.Available else Availability.Unavailable
                CreditBalance,
                CreditUsage,
                ModelAccounts,
                Instructions,
                Account,
                OpenSourceLicenses -> Availability.Available
                Overview,
                OpenSourceLicenseDetail -> Availability.Unavailable
            }
        return when (row) {
            Availability.Available -> SettingsFocusAction.Row(page)
            Availability.Unavailable -> SettingsFocusAction.Discard
            Availability.Pending ->
                if (startupReadFailed || focusTaken()) SettingsFocusAction.Discard else null
        }
    }
}
