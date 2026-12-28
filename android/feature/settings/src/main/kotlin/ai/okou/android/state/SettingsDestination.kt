package ai.okou.android.state

enum class SettingsDestination(
    private val parent: SettingsDestination?,
    val preservesDirectReturn: Boolean = false,
) {
    Overview(null),
    Instructions(Overview),
    ModelAccounts(Overview),
    ModelUsage(Overview),
    CreditBalance(Overview),
    MemberCreditBalances(CreditBalance, preservesDirectReturn = true),
    CreditUsage(Overview),
    Account(Overview),
    ProactiveServices(Overview),
    BuiltInTools(Overview),
    DeveloperOptions(Overview),
    FeatureSwitches(DeveloperOptions),
    OpenSourceLicenses(Overview),
    OpenSourceLicenseDetail(OpenSourceLicenses, preservesDirectReturn = true);

    // Instructions is restored separately but opens over the existing Overview screen.
    val isOverlay: Boolean
        get() = this == Instructions

    val screen: SettingsDestination
        get() = if (isOverlay) Overview else this

    val depth: Int
        get() = 1 + (screen.parent?.depth ?: 0)

    fun backDestination(returnDirectly: Boolean): SettingsDestination? = parent?.takeUnless {
        returnDirectly && it == Overview
    }

    fun ancestors(returnDirectly: Boolean): List<SettingsDestination> = buildList {
        var ancestor = screen.backDestination(returnDirectly)
        while (ancestor != null) {
            add(ancestor)
            ancestor = ancestor.backDestination(returnDirectly)
        }
        reverse()
    }

    fun belongsToOverviewOrigin(origin: SettingsDestination): Boolean =
        this == origin || (parent != Overview && parent == origin)

    // Explicitly opening a parent preserves recovery only for the member balances redirect.
    fun preservesDirectReturnFrom(from: SettingsDestination?): Boolean =
        (preservesDirectReturn && from == parent) ||
            (from == MemberCreditBalances && this == from.parent)
}
