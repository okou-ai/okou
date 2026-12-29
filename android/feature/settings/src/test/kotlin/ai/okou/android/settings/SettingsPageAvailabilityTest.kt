package ai.okou.android.settings

import ai.okou.android.settings.SettingsFocusAction.*
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.SettingsDestination.*
import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.*
import org.junit.Test

internal class SettingsPageAvailabilityTest {
    private val focus =
        SettingsReturnFocus(
            mutableStateOf(null),
            mutableStateOf(false),
            mutableStateOf(false),
            mutableStateOf(false),
        )
    private val members =
        listOf(
            WorkspaceMemberProfile("a", "a@example.com"),
            WorkspaceMemberProfile("b", "b@example.com"),
        )
    private val balance =
        CreditBalanceState(
            showWorkspaceCredits = true,
            usagePack = SettingsRead(UsagePackCredits(10, 10, 0)),
            memberCredits = SettingsRead(emptyList()),
            orgMembers = SettingsRead(members),
        )

    private fun pages(
        switches: SettingsRead<ConversationSwitches> = SettingsRead(),
        credits: CreditBalanceState = balance,
        tools: Boolean = true,
        proactive: Boolean = true,
        startupReadFailed: Boolean = false,
    ) =
        SettingsPageAvailability(
            settings = WorkspaceSettingsState(conversationOptions = switches),
            credits = credits,
            hasBuiltInTools = tools,
            hasProactiveServices = proactive,
            workspaceLoading = false,
            startupReadFailed = startupReadFailed,
        )

    private fun returnTo(
        destination: SettingsDestination,
        pages: SettingsPageAvailability,
        focusTaken: Boolean = false,
    ): SettingsFocusAction? {
        focus.reconcile(destination)
        val action = focus.actionFor(destination, pages) { focusTaken }
        if (action != null) focus.consume(destination)
        return action
    }

    @Test
    fun missingModelWaitsWhileWorkspaceLoadsAndSettlesWhenStartupEnds() {
        fun missing(loading: Boolean) =
            SettingsPageAvailability(
                settings = null,
                credits = null,
                hasBuiltInTools = false,
                hasProactiveServices = false,
                workspaceLoading = loading,
                startupReadFailed = false,
            )
        val loading = missing(true)
        val unavailable = missing(false)
        for (page in listOf(DeveloperOptions, FeatureSwitches, ModelUsage, MemberCreditBalances)) {
            assertNull(loading.redirectFrom(page))
            assertNotNull(unavailable.redirectFrom(page))
        }
        for (page in
            listOf(CreditBalance, CreditUsage, ModelAccounts, BuiltInTools, ProactiveServices)) {
            assertFalse(loading.showReadFailure(page))
            assertTrue(unavailable.showReadFailure(page))
        }
        focus.opened(MemberCreditBalances)
        assertNull(returnTo(CreditBalance, loading))
        assertEquals(Discard, returnTo(CreditBalance, unavailable))
    }

    @Test
    fun switchPagesWaitForConfirmationAndKeepConfirmedAccessOnRefreshFailure() {
        val pending = pages()
        val debug = pages(SettingsRead(ConversationSwitches(debug = true)))
        val usage =
            pages(
                SettingsRead(
                    ConversationSwitches(usageSubscriptionTokens = true),
                    refreshFailure = SettingsRefreshFailure(),
                ),
            )
        assertFalse(pending.showDeveloperOptions)
        assertFalse(pending.showModelUsage)
        assertTrue(debug.showDeveloperOptions)
        assertFalse(debug.showModelUsage)
        assertFalse(usage.showDeveloperOptions)
        assertTrue(usage.showModelUsage)
        for (page in listOf(DeveloperOptions, FeatureSwitches, ModelUsage)) {
            assertNull(pending.redirectFrom(page))
            assertNull((if (page == ModelUsage) usage else debug).redirectFrom(page))
        }
        focus.opened(ModelUsage)
        assertNull(returnTo(Overview, pending))
        assertEquals(Row(ModelUsage), returnTo(Overview, usage))
        assertNull(returnTo(Overview, usage))
    }

    @Test
    fun disabledOrFailedSwitchesRedirectToTheMatchingOverviewRow() {
        for (denied in
            listOf(
                pages(SettingsRead(ConversationSwitches())),
                pages(SettingsRead(unavailable = true)),
            )) {
            for (page in listOf(DeveloperOptions, FeatureSwitches, ModelUsage)) {
                focus.opened(page)
                val redirect = checkNotNull(denied.redirectFrom(page))
                assertEquals(Overview, redirect.destination)
                focus.redirected(redirect)
                val expected = if (page == ModelUsage) ModelAccounts else Account
                assertEquals(Row(expected), returnTo(Overview, denied))
            }
        }
    }

    @Test
    fun featureSwitchesWaitsForTheDeveloperRowWithoutForgettingTheOuterOrigin() {
        val enabled = pages(SettingsRead(ConversationSwitches(debug = true)))
        focus.opened(DeveloperOptions)
        focus.opened(FeatureSwitches)
        focus.reconcile(FeatureSwitches)
        assertNull(returnTo(DeveloperOptions, pages()))
        assertEquals(Row(FeatureSwitches), returnTo(DeveloperOptions, enabled))
        assertEquals(Row(DeveloperOptions), returnTo(Overview, enabled))
    }

    @Test
    fun deliberateFocusOrFailedStartupRetiresPendingReturnsBeforeLateDataArrives() {
        val enabled = pages(SettingsRead(ConversationSwitches(debug = true)))
        focus.opened(DeveloperOptions)
        assertNull(returnTo(Overview, pages()))
        assertEquals(Discard, returnTo(Overview, pages(), focusTaken = true))
        assertNull(returnTo(Overview, enabled))
        focus.opened(DeveloperOptions)
        assertEquals(Discard, returnTo(Overview, pages(startupReadFailed = true)))
        assertNull(returnTo(Overview, enabled))
    }

    @Test
    fun memberBalancesWaitsForAllRowReadsButReadFailuresStayOnTheDetailPage() {
        for (pending in
            listOf(
                balance.copy(usagePack = SettingsRead()),
                balance.copy(memberCredits = SettingsRead()),
                balance.copy(orgMembers = SettingsRead()),
            )) {
            val waiting = pages(credits = pending)
            focus.opened(MemberCreditBalances)
            assertNull(waiting.redirectFrom(MemberCreditBalances))
            assertNull(returnTo(CreditBalance, waiting))
            assertEquals(Row(MemberCreditBalances), returnTo(CreditBalance, pages()))
        }
        for (failed in
            listOf(
                balance.copy(usagePack = SettingsRead(unavailable = true)),
                balance.copy(memberCredits = SettingsRead(unavailable = true)),
                balance.copy(orgMembers = SettingsRead(unavailable = true)),
            )) {
            val unavailable = pages(credits = failed)
            focus.opened(MemberCreditBalances)
            assertNull(unavailable.redirectFrom(MemberCreditBalances))
            assertEquals(Discard, returnTo(CreditBalance, unavailable))
            assertNull(returnTo(CreditBalance, pages()))
        }
    }

    @Test
    fun lossOfMemberAccessReturnsToBalanceAndPreservesItsOverviewOrigin() {
        for (credits in
            listOf(
                balance.copy(showWorkspaceCredits = false),
                balance.copy(orgMembers = SettingsRead(members.take(1))),
            )) {
            val unavailable = pages(credits = credits)
            focus.opened(CreditBalance)
            focus.opened(MemberCreditBalances)
            focus.reconcile(MemberCreditBalances)
            val redirect = checkNotNull(unavailable.redirectFrom(MemberCreditBalances))
            assertEquals(CreditBalance, redirect.destination)
            focus.redirected(redirect)
            assertNull(returnTo(CreditBalance, unavailable))
            assertEquals(Row(CreditBalance), returnTo(Overview, unavailable))
        }
    }

    @Test
    fun missingOptionalServicesRetireOnlyTheirOwnRows() {
        val toolsOnly = pages(proactive = false)
        val proactiveOnly = pages(tools = false)
        for (page in listOf(BuiltInTools, ProactiveServices)) {
            val available = if (page == BuiltInTools) toolsOnly else proactiveOnly
            val missing = if (page == BuiltInTools) proactiveOnly else toolsOnly
            focus.opened(page)
            assertEquals(Row(page), returnTo(Overview, available))
            focus.opened(page)
            assertTrue(missing.showReadFailure(page))
            assertEquals(Discard, returnTo(Overview, missing))
        }
    }

    @Test
    fun emailAndAccountShareTheProfileButRestoreDifferentOrigins() {
        focus.openedAccountFromEmail()
        focus.reconcile(Account)
        assertEquals(Email, returnTo(Overview, pages()))
        focus.opened(Account)
        focus.reconcile(Account)
        assertEquals(Row(Account), returnTo(Overview, pages()))
    }

    @Test
    fun nestedLicenseKeepsItsOriginAndLeavingTheRouteClearsOutstandingRequests() {
        focus.opened(OpenSourceLicenses)
        focus.reconcile(OpenSourceLicenseDetail)
        assertEquals(Row(OpenSourceLicenses), returnTo(Overview, pages()))
        focus.openedAccountFromEmail()
        focus.reconcile(CreditUsage)
        assertNull(returnTo(Overview, pages()))
        focus.opened(CreditBalance)
        focus.opened(MemberCreditBalances)
        focus.reconcile(null)
        assertNull(returnTo(CreditBalance, pages()))
        assertNull(returnTo(Overview, pages()))
    }
}
