package ai.okou.android.settings

import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.SettingsDestination.*
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

internal sealed interface SettingsFocusAction {
    data class Row(val page: SettingsDestination) : SettingsFocusAction

    data object Email : SettingsFocusAction

    data object Discard : SettingsFocusAction
}

/** The workspace owns the saved slots. A nested visit keeps its parent's Overview origin. */
class SettingsReturnFocus(
    pageState: MutableState<SettingsDestination?>,
    emailState: MutableState<Boolean>,
    featureSwitchesState: MutableState<Boolean>,
    memberBalancesState: MutableState<Boolean>,
) {
    private var overviewOrigin by pageState
    private var email by emailState
    private var featureSwitches by featureSwitchesState
    private var memberBalances by memberBalancesState

    internal fun opened(page: SettingsDestination) {
        when (page) {
            FeatureSwitches -> featureSwitches = true
            MemberCreditBalances -> memberBalances = true
            else -> {
                email = false
                overviewOrigin = page
            }
        }
    }

    internal fun openedAccountFromEmail() {
        overviewOrigin = null
        email = true
    }

    internal fun redirected(redirect: SettingsRedirect) {
        featureSwitches = false
        memberBalances = false
        redirect.overviewOrigin?.let(::opened)
    }

    fun reconcile(destination: SettingsDestination?) {
        if (destination?.belongsToOverviewOrigin(DeveloperOptions) != true) featureSwitches = false
        if (destination?.belongsToOverviewOrigin(CreditBalance) != true) memberBalances = false
        if (destination == Overview) return
        if (destination != Account) email = false
        val origin = overviewOrigin
        if (origin != null && destination?.belongsToOverviewOrigin(origin) != true)
            overviewOrigin = null
    }

    /** A pending row produces no action. Keep its request until data arrives or focus moves. */
    internal fun actionFor(
        destination: SettingsDestination,
        pages: SettingsPageAvailability,
        focusTaken: () -> Boolean,
    ): SettingsFocusAction? {
        val target =
            when (destination) {
                DeveloperOptions -> FeatureSwitches.takeIf { featureSwitches }
                CreditBalance -> MemberCreditBalances.takeIf { memberBalances }
                Overview -> if (email) return SettingsFocusAction.Email else overviewOrigin
                else -> null
            } ?: return null
        return pages.returnToRow(target, focusTaken)
    }

    internal fun consume(destination: SettingsDestination) {
        when (destination) {
            DeveloperOptions -> featureSwitches = false
            CreditBalance -> memberBalances = false
            Overview -> {
                email = false
                overviewOrigin = null
            }
            else -> Unit
        }
    }
}
