package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.advanceAndRun
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.completeOnExit
import ai.okou.android.runStep
import ai.okou.android.state.SettingsDestination as Dest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class CreditRealtimeTest : WorkspaceSettingsModelTestFixture() {
    private val changes = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
    private val usage = WorkspaceSettingsRealtimeInvalidation(creditUsage = true)
    private val billing = WorkspaceSettingsRealtimeInvalidation(billing = true)
    private val resync = WorkspaceSettingsRealtimeInvalidation(resync = true)
    private val member = WorkspaceMemberProfile("user-1", "alex@example.com", "Alex")

    private fun TestScope.creditModel(
        api: ChatListApiFixture,
        service: WorkspaceSession,
        readAdmin: suspend () -> Boolean = { true },
    ) =
        settings(
            api,
            admin = true,
            service = service,
            readWorkspaceAdmin = readAdmin,
            realtimeInvalidations = changes,
        )

    private suspend fun TestScope.invalidate(change: WorkspaceSettingsRealtimeInvalidation) {
        runStep { changes.emit(change) }
    }

    private inner class CreditService(delegate: WorkspaceSession) : WorkspaceSession by delegate {
        var profile = member
        var packReads = 0
        var billingReads = 0
        var directoryReads = 0
        var accountReads = 0
        var awaitDirectory: suspend () -> Unit = {}
        var awaitBilling: suspend () -> Unit = {}

        override suspend fun usagePackCredits(): UsagePackCreditsResponse {
            val remaining = 100L - ++packReads
            return UsagePackCreditsResponse(
                UsagePackCredits(remaining, remaining, 0),
                listOf(UsagePackMemberCredits(member.userId, remaining, remaining, 0)),
            )
        }

        override suspend fun recoveryBilling(): WorkspaceBillingSummary {
            val remaining = 200.0 - ++billingReads
            awaitBilling()
            return WorkspaceBillingSummary(remaining)
        }

        override suspend fun orgMembers(): List<WorkspaceMemberProfile> {
            directoryReads++
            val snapshot = profile
            awaitDirectory()
            return listOf(snapshot, WorkspaceMemberProfile("user-2", "sam@example.com"))
        }

        override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
            accountReads++
            return ModelAccountSubscriptions(emptyList())
        }
    }

    @Test
    fun usageRefreshesBothBalancesWithoutRefreshingTheDirectoryOrAccounts() =
        withSettingsSession { api ->
            val service = CreditService(api.service)
            var roleReads = 0
            val model =
                creditModel(api, service) {
                    roleReads++
                    true
                }
            val balance = model.creditBalance.state
            showAndRun(model, Dest.CreditBalance)
            invalidate(usage)
            assertEquals(98L, balance.value.usagePack.value?.totalCredits)
            assertEquals(198.0, balance.value.workspaceCredits.value?.credits)
            assertEquals(1, service.directoryReads)

            invalidate(usage.copy(billing = true, resync = true))
            assertEquals(97L, balance.value.usagePack.value?.totalCredits)
            assertEquals(197.0, balance.value.workspaceCredits.value?.credits)
            assertEquals(2, service.directoryReads)
            assertEquals(3, roleReads)

            showAndRun(model, Dest.ModelAccounts)
            invalidate(usage)
            assertEquals(emptyList<ModelAccountSubscription>(), model.uiState.value.accounts.value)
            assertEquals(1, service.accountReads)
            assertEquals(3, service.packReads)
            assertEquals(3, service.billingReads)
            assertEquals(2, service.directoryReads)
        }

    @Test
    fun queuedDirectoryRefreshSurvivesMovingFromBalanceToMemberBalances() =
        withSettingsSession { api ->
            val service = CreditService(api.service)
            val model = creditModel(api, service)
            val balance = model.creditBalance.state
            showAndRun(model, Dest.CreditBalance)
            assertTrue(balance.value.showMemberCreditBalances)
            val directory = gate()
            val workspace = gate()
            service.awaitDirectory = { directory.await() }
            service.awaitBilling = { workspace.await() }
            invalidate(billing)
            service.profile = member.copy(firstName = "Alexandra")
            invalidate(resync)
            showAndRun(model, Dest.MemberCreditBalances)
            assertEquals(2, service.directoryReads)
            assertEquals(member, balance.value.orgMembers.value?.first())
            runStep { directory.complete(Unit) }
            assertEquals(3, service.directoryReads)
            assertEquals(service.profile, balance.value.orgMembers.value?.first())
            assertTrue(balance.value.showMemberCreditBalances)
        }

    @Test
    fun memberBalancesRetainProfilesUntilOneTrailingReadAndClearThemOnDemotion() =
        withSettingsSession { api ->
            val service = CreditService(api.service)
            var admin = true
            val model = creditModel(api, service) { admin }
            val balance = model.creditBalance.state
            showAndRun(model, Dest.MemberCreditBalances)
            invalidate(usage)
            assertEquals(98L, balance.value.memberCredits.value?.single()?.totalCredits)
            assertEquals(1, service.directoryReads)
            assertEquals(0, service.billingReads)

            val release = gate()
            service.awaitDirectory = { release.await() }
            invalidate(billing)
            service.profile = member.copy(firstName = "Alexandra")
            repeat(2) {
                invalidate(resync)
            }
            assertEquals(2, service.directoryReads)
            assertEquals(member, balance.value.orgMembers.value?.first())
            runStep { release.complete(Unit) }
            assertEquals(3, service.directoryReads)
            assertEquals(service.profile, balance.value.orgMembers.value?.first())

            admin = false
            invalidate(billing)
            assertFalse(balance.value.showWorkspaceCredits)
            assertNull(balance.value.orgMembers.value)
            assertNull(balance.value.memberCredits.value)
            assertEquals(3, service.directoryReads)
        }

    @Test
    fun resyncDuringBalanceRoleLookupCannotUseTheOlderGrant() = withSettingsSession { api ->
        val service = CreditService(api.service)
        var admin = true
        var awaitRole: suspend () -> Unit = {}
        val model = creditModel(api, service) { admin.also { awaitRole() } }
        val balance = model.creditBalance.state
        showAndRun(model, Dest.CreditBalance)
        val release = gate()
        awaitRole = { release.await() }
        invalidate(usage)
        assertTrue(balance.value.showMemberCreditBalances)

        admin = false
        invalidate(resync)
        // A retry of billing would consume the queued resync without another role lookup.
        service.awaitBilling = {
            if (service.billingReads == 2) throw httpError(503, retryAfter = 1)
        }
        runStep { release.complete(Unit) }
        advanceAndRun(1_000L)
        assertFalse(balance.value.showWorkspaceCredits)
        assertNull(balance.value.workspaceCredits.value)
        assertNull(balance.value.orgMembers.value)
        assertEquals(97L, balance.value.usagePack.value?.totalCredits)
        assertEquals(1, service.billingReads)
        assertEquals(1, service.directoryReads)
    }

    @Test
    fun billingRetryAfterResyncRechecksRoleWhileDirectoryIsBusy() = withSettingsSession { api ->
        val service = CreditService(api.service)
        val directory = gate()
        service.awaitDirectory = { directory.await() }
        service.awaitBilling = {
            if (service.billingReads == 1) throw httpError(503, retryAfter = 1)
        }
        var admin = true
        val model = creditModel(api, service) { admin }
        val balance = model.creditBalance.state
        showAndRun(model, Dest.CreditBalance)
        assertEquals(1, service.directoryReads)
        assertEquals(1, service.billingReads)

        // The directory cannot run its queued role check before the billing retry.
        admin = false
        invalidate(resync)
        advanceAndRun(1_000L)
        assertFalse(balance.value.showWorkspaceCredits)
        assertNull(balance.value.workspaceCredits.value)
        assertNull(balance.value.memberCredits.value)
        assertEquals(98L, balance.value.usagePack.value?.totalCredits)
        assertEquals(1, service.billingReads)
    }

    @Test
    fun resyncDuringDirectoryBackoffRechecksAccessBeforeRetrying() = withSettingsSession { api ->
        val service = CreditService(api.service)
        var admin = true
        val model = creditModel(api, service) { admin }
        val balance = model.creditBalance.state
        showAndRun(model, Dest.MemberCreditBalances)
        service.awaitDirectory = { throw httpError(503, retryAfter = 1) }
        invalidate(billing)
        assertEquals(2, service.directoryReads)
        assertTrue(balance.value.showMemberCreditBalances)

        admin = false
        service.awaitDirectory = {}
        invalidate(resync)
        advanceAndRun(1_000L)
        assertFalse(balance.value.showWorkspaceCredits)
        assertNull(balance.value.orgMembers.value)
        assertNull(balance.value.memberCredits.value)
        assertEquals(2, service.directoryReads)
    }

    @Test
    fun demotionDiscardsLateDirectoryAndQueuedUpdatesWhilePersonalCreditsKeepRefreshing() =
        withSettingsSession { api ->
            val service = CreditService(api.service)
            var admin = true
            val model = creditModel(api, service) { admin }
            val balance = model.creditBalance.state
            showAndRun(model, Dest.CreditBalance)
            val release = gate()
            service.awaitDirectory = { withContext(NonCancellable) { release.await() } }
            completeOnExit(release) {
                invalidate(billing)
                assertEquals(2, service.directoryReads)
                assertTrue(balance.value.showMemberCreditBalances)
                admin = false
                invalidate(resync)
                assertFalse(balance.value.showWorkspaceCredits)
                assertNull(balance.value.orgMembers.value)
            }
            invalidate(usage)
            assertEquals(96L, balance.value.usagePack.value?.totalCredits)
            assertNull(balance.value.workspaceCredits.value)
            assertNull(balance.value.memberCredits.value)
            assertNull(balance.value.orgMembers.value)
            assertEquals(2, service.directoryReads)
        }

    @Test
    fun usageRefreshesOnlyTheForegroundTabAndResyncRechecksTeamAccess() =
        withSettingsSession { api ->
            val personalReads = mutableListOf<Triple<ModelUsageRange, String, Int>>()
            var teamReads = 0
            var admin = true
            var profile = member
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun orgMembers() = listOf(profile)

                    override suspend fun usageRecord(
                        range: ModelUsageRange,
                        timezone: String,
                        page: Int,
                        pageSize: Int,
                    ): CreditUsageRecordPage {
                        personalReads += Triple(range, timezone, page)
                        return CreditUsageRecordPage(
                            null,
                            List(pageSize) {
                                CreditUsageRecordRow(
                                    "thread-$page-$it",
                                    "Thread $page-$it",
                                    1.0,
                                    10.0,
                                    emptyList(),
                                    "2026-12-13T10:00:00Z",
                                )
                            },
                            personalReads.size.toDouble(),
                            CreditUsagePagination(page, pageSize, 3 * pageSize),
                        )
                    }

                    override suspend fun usageMembers(
                        range: ModelUsageRange,
                        timezone: String,
                    ): TeamUsageSnapshot {
                        val row =
                            TeamMemberUsageItem(
                                member.userId,
                                member.email,
                                (++teamReads).toDouble(),
                                emptyList(),
                            )
                        return TeamUsageSnapshot(null, listOf(row))
                    }
                }
            val model = creditModel(api, service) { admin }
            val page = model.creditUsage
            val directory = model.creditBalance.state
            model.visible(Dest.CreditUsage)
            page.show("Asia/Shanghai", isAdmin = true)
            runStep { page.selectRange(ModelUsageRange.Last7Days) }
            runStep { page.loadMore() }
            invalidate(usage)
            assertEquals(4.0, page.state.value.myData.value?.totalCredits)
            assertEquals(
                listOf(1, 2, 1, 2).map { Triple(ModelUsageRange.Last7Days, "Asia/Shanghai", it) },
                personalReads,
            )
            assertEquals(0, teamReads)

            runStep { page.selectTab(CreditUsageTab.Team) }
            profile = member.copy(firstName = "Alexandra")
            invalidate(usage)
            assertEquals(2.0, page.state.value.teamData.value?.members?.single()?.creditsCharged)
            assertEquals(4, personalReads.size)
            assertEquals(member, directory.value.orgMembers.value?.single())
            invalidate(billing)
            assertEquals(profile, directory.value.orgMembers.value?.single())

            page.setForeground(false)
            model.visible(null)
            changes.emit(usage)
            invalidate(resync)
            assertEquals(3, teamReads)

            model.visible(Dest.CreditUsage)
            runStep { page.setForeground(true) }
            admin = false
            invalidate(resync)
            assertEquals(CreditUsageTab.Mine, page.state.value.selectedTab)
            assertNull(page.state.value.teamData.value)
            assertNull(directory.value.orgMembers.value)
        }
}
