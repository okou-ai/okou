package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.state.SettingsDestination as Dest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class CreditRealtimeTest : SettingsModelTestFixture() {
    private val changes = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
    private val usage = WorkspaceSettingsRealtimeInvalidation(creditUsage = true)
    private val billing = WorkspaceSettingsRealtimeInvalidation(billing = true)
    private val resync = WorkspaceSettingsRealtimeInvalidation(resync = true)
    private val member = WorkspaceMemberProfile("user-1", "alex@example.com", "Alex")

    private fun TestScope.creditModel(
        api: SettingsTestApi,
        service: WorkspaceSettingsService,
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

    private inner class CreditService(delegate: WorkspaceSettingsService) :
        WorkspaceSettingsService by delegate {
        var profile = member
        var packReads = 0
        var billingReads = 0
        var directoryReads = 0
        var accountReads = 0
        var awaitPack: suspend () -> Unit = {}
        var awaitDirectory: suspend () -> Unit = {}
        var awaitBilling: suspend () -> Unit = {}

        override suspend fun usagePackCredits(): UsagePackCreditsResponse {
            awaitPack()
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

    private val pauses =
        listOf(
            Triple(1_000L, 2_000L, listOf(0L, 9_000L, 18_000L)),
            Triple(10_000L, 11_000L, listOf(0L, 9_000L, 18_000L)),
            Triple(1_000L, 11_000L, listOf(0L, 11_000L, 20_000L)),
            Triple(10_000L, 21_000L, listOf(0L, 9_000L, 21_000L)),
        )

    @Test
    fun foregroundReturnKeepsEachBalanceAndDirectoryRetryAtItsDeadline() {
        for ((pause, resume, expected) in pauses) {
            withSettingsApi { api, _ ->
                val service = CreditService(api.service)
                val model = creditModel(api, service)
                val balance = model.creditBalance.state
                showAndRun(model, Dest.CreditBalance)
                val confirmed = balance.value
                val pack = mutableListOf<Long>()
                val billing = mutableListOf<Long>()
                val directory = mutableListOf<Long>()
                fun fail(times: MutableList<Long>): Nothing {
                    times += testScheduler.currentTime
                    throw httpError(429, retryAfter = 9)
                }
                service.awaitPack = { fail(pack) }
                service.awaitBilling = { fail(billing) }
                service.awaitDirectory = { fail(directory) }
                invalidate(resync)
                advanceAndRun(pause)
                model.visible(Dest.CreditBalance, foreground = false)
                advanceAndRun(resume - pause)
                showAndRun(model, Dest.CreditBalance)
                advanceUntilIdle()

                assertEquals(expected, pack)
                assertEquals(expected, billing)
                assertEquals(expected, directory)
                assertEquals(confirmed.usagePack.value, balance.value.usagePack.value)
                assertEquals(confirmed.workspaceCredits.value, balance.value.workspaceCredits.value)
                assertTrue(balance.value.showMemberCreditBalances)
                assertNotNull(balance.value.refreshFailure)
            }
        }
    }

    @Test
    fun aPausedRoleLookupKeepsItsWaitAndBudgetAcrossCreditPages() {
        for ((pause, resume, expected) in pauses) {
            withSettingsApi(immediateMain = true) { api, _ ->
                val service = CreditService(api.service)
                val checks = mutableListOf<Long>()
                val model =
                    creditModel(api, service) {
                        checks += testScheduler.currentTime
                        throw httpError(429, retryAfter = 9)
                    }
                val owner = model.creditBalance
                owner.visible(Dest.CreditBalance)
                advanceAndRun(pause)
                owner.visible(Dest.CreditBalance, foreground = false)
                owner.visible(Dest.CreditUsage, foreground = false)
                advanceAndRun(resume - pause)
                owner.visible(Dest.CreditUsage)
                advanceUntilIdle()

                assertEquals(expected, checks)
                assertEachCount(0, service.billingReads, service.directoryReads)
                assertTrue(owner.state.value.orgMembers.initialFailure)
            }
        }
    }

    @Test
    fun switchingToMemberBalancesWhilePausedKeepsOnlyTheSharedReads() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        val model = creditModel(api, service)
        val balance = model.creditBalance.state
        showAndRun(model, Dest.CreditBalance)
        service.awaitDirectory = { throw httpError(429, retryAfter = 9) }
        service.awaitPack = service.awaitDirectory
        service.awaitBilling = service.awaitDirectory
        invalidate(resync)
        advanceAndRun(1_000L)
        model.visible(Dest.CreditBalance, foreground = false)
        model.visible(Dest.MemberCreditBalances, foreground = false)
        invalidate(billing)
        service.awaitDirectory = {}
        service.awaitPack = {}
        service.profile = member.copy(firstName = "Alexandra")
        showAndRun(model, Dest.MemberCreditBalances)
        assertEquals(member, balance.value.orgMembers.value?.first())
        assertEquals(1, service.packReads)
        advanceAndRun(8_000L)

        assertEquals(service.profile, balance.value.orgMembers.value?.first())
        assertEquals(98L, balance.value.memberCredits.value?.single()?.totalCredits)
        assertEquals(2, service.billingReads)
    }

    @Test
    fun bothProtectedReadersKeepSpentDataAttemptsWhileTheirRoleRetryIsPaused() =
        withSettingsApi { api, _ ->
            val service = CreditService(api.service)
            val checks = mutableListOf<Long>()
            val model =
                creditModel(api, service) {
                    checks += testScheduler.currentTime
                    if (checks.size == 2) throw httpError(429, retryAfter = 9)
                    true
                }
            service.awaitBilling = { throw httpError(429, retryAfter = 9) }
            service.awaitDirectory = { throw httpError(429, retryAfter = 9) }
            showAndRun(model, Dest.CreditBalance)
            invalidate(resync)
            advanceAndRun(10_000L)
            model.visible(Dest.CreditBalance, foreground = false)
            advanceAndRun(1_000L)
            showAndRun(model, Dest.CreditBalance)
            advanceUntilIdle()

            assertEquals(listOf(0L, 9_000L, 18_000L), checks)
            assertEachCount(2, service.billingReads, service.directoryReads)
            assertTrue(model.creditBalance.state.value.workspaceCredits.initialFailure)
            assertTrue(model.creditBalance.state.value.orgMembers.initialFailure)
        }

    @Test
    fun anOverdueBillingRetryCannotReuseTheGrantFromBeforeAPause() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        var admin = true
        val model = creditModel(api, service) { admin }
        val balance = model.creditBalance.state
        showAndRun(model, Dest.CreditBalance)
        service.awaitBilling = { throw httpError(429, retryAfter = 9) }
        invalidate(usage)
        advanceAndRun(1_000L)
        model.visible(Dest.CreditBalance, foreground = false)
        admin = false
        advanceAndRun(10_000L)
        assertTrue(balance.value.showMemberCreditBalances)
        showAndRun(model, Dest.CreditBalance)
        advanceUntilIdle()

        assertEquals(2, service.billingReads)
        assertEquals(1, service.directoryReads)
        assertFalse(balance.value.showWorkspaceCredits)
        assertAllNull(
            balance.value.workspaceCredits.value,
            balance.value.memberCredits.value,
            balance.value.orgMembers.value,
        )
        assertNotNull(balance.value.usagePack.value)
    }

    @Test
    fun exitWhilePausedRetiresTheBalanceAndSharedRoleWaits() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        val roles = mutableListOf<Long>()
        val packs = mutableListOf<Long>()
        val model =
            creditModel(api, service) {
                roles += testScheduler.currentTime
                throw httpError(429, retryAfter = 9)
            }
        service.awaitPack = {
            packs += testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }
        showAndRun(model, Dest.CreditBalance)
        advanceAndRun(1_000L)
        model.visible(Dest.CreditBalance, foreground = false)
        model.visible(null)
        advanceAndRun(1_000L)
        showAndRun(model, Dest.CreditBalance)
        advanceUntilIdle()

        assertEquals(listOf(0L, 2_000L, 11_000L, 20_000L), roles)
        assertEquals(roles, packs)
        assertEachCount(0, service.directoryReads, service.billingReads)
    }

    @Test
    fun usageRefreshesBothBalancesWithoutRefreshingTheDirectoryOrAccounts() =
        withSettingsApi { api, _ ->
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
            assertEachCount(3, service.packReads, service.billingReads)
            assertEquals(2, service.directoryReads)
        }

    @Test
    fun queuedDirectoryRefreshSurvivesMovingFromBalanceToMemberBalances() =
        withSettingsApi { api, _ ->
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
        withSettingsApi { api, _ ->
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
            repeat(2) { invalidate(resync) }
            assertEquals(2, service.directoryReads)
            assertEquals(member, balance.value.orgMembers.value?.first())
            runStep { release.complete(Unit) }
            assertEquals(3, service.directoryReads)
            assertEquals(service.profile, balance.value.orgMembers.value?.first())

            admin = false
            invalidate(billing)
            assertFalse(balance.value.showWorkspaceCredits)
            assertAllNull(balance.value.orgMembers.value, balance.value.memberCredits.value)
            assertEquals(3, service.directoryReads)
        }

    @Test
    fun resyncDuringBalanceRoleLookupCannotUseTheOlderGrant() = withSettingsApi { api, _ ->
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
        expectAfter(1_000L) { assertFalse(balance.value.showWorkspaceCredits) }
        assertAllNull(balance.value.workspaceCredits.value, balance.value.orgMembers.value)
        assertEquals(97L, balance.value.usagePack.value?.totalCredits)
        assertEachCount(1, service.billingReads, service.directoryReads)
    }

    @Test
    fun billingRetryAfterResyncRechecksRoleWhileDirectoryIsBusy() = withSettingsApi { api, _ ->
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
        assertEachCount(1, service.directoryReads, service.billingReads)

        // The directory cannot run its queued role check before the billing retry.
        admin = false
        invalidate(resync)
        expectAfter(1_000L) { assertFalse(balance.value.showWorkspaceCredits) }
        assertAllNull(balance.value.workspaceCredits.value, balance.value.memberCredits.value)
        assertEquals(98L, balance.value.usagePack.value?.totalCredits)
        assertEquals(1, service.billingReads)
    }

    @Test
    fun finalBillingFailureStillChecksAccessForTheQueuedDirectory() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        var admin = true
        val model = creditModel(api, service) { admin }
        val balance = model.creditBalance.state
        showAndRun(model, Dest.CreditBalance)
        assertEquals(member, balance.value.orgMembers.value?.first())

        for (keepAccess in listOf(true, false)) {
            val last = SuspendGate()
            val before = service.billingReads
            service.awaitBilling = {
                if (service.billingReads == before + 3) last.hold()
                throw httpError(503)
            }
            completeOnExit(last.release) {
                invalidate(usage)
                last.started.await()
                service.profile = member.copy(firstName = "Alexandra")
                admin = keepAccess
                invalidate(resync)
                runStep { last.release.complete(Unit) }
            }
            assertEquals(before + 3, service.billingReads)
            assertEquals(2, service.directoryReads)
            assertEquals(keepAccess, balance.value.showWorkspaceCredits)
            if (keepAccess) {
                assertTrue(balance.value.workspaceCredits.unavailable)
                assertEquals(service.profile, balance.value.orgMembers.value?.first())
            } else {
                assertAllNull(balance.value.workspaceCredits.value, balance.value.orgMembers.value)
            }
        }
    }

    @Test
    fun directoryDoesNotRestartAnExhaustedRoleCheck() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        var roleChecks = 0
        var roleUnavailable = false
        val model =
            creditModel(api, service) {
                roleChecks++
                if (roleUnavailable) throw httpError(503)
                true
            }
        showAndRun(model, Dest.CreditBalance)
        service.awaitBilling = { throw httpError(503) }
        invalidate(usage)
        roleUnavailable = true
        invalidate(resync)
        advanceAndRun(6_000L)

        // Entry and usage each checked the role. Only the two remaining retries recheck it.
        assertEquals(4, roleChecks)
        assertEquals(1, service.directoryReads)
        assertTrue(model.creditBalance.state.value.workspaceCredits.unavailable)
    }

    @Test
    fun aQueuedDirectoryReadWaitsForTheBalanceRoleRetry() {
        for (firstRequestFails in listOf(false, true)) {
            withSettingsApi { api, _ ->
                val service = CreditService(api.service)
                val checks = mutableListOf<Long>()
                var limited = false
                val model =
                    creditModel(api, service) {
                        if (limited) {
                            checks += testScheduler.currentTime
                            if (checks.size == 1) throw httpError(429, retryAfter = 9)
                        }
                        true
                    }
                showAndRun(model, Dest.CreditBalance)
                val directory = SuspendGate()
                service.awaitDirectory = {
                    if (service.directoryReads == 2) {
                        directory.hold()
                        if (firstRequestFails) throw httpError(503)
                    }
                }
                completeOnExit(directory.release) {
                    invalidate(billing)
                    directory.started.await()
                    service.profile = member.copy(firstName = "Alexandra")
                    limited = true
                    invalidate(resync)
                }
                advanceAndRun(4_000L)
                assertEquals(member, model.creditBalance.state.value.orgMembers.value?.first())
                assertEquals(2, service.directoryReads)
                invalidate(resync)
                advanceUntilIdle()

                val state = model.creditBalance.state.value
                assertEquals(listOf(0L, 9_000L), checks)
                assertEachCount(3, service.directoryReads, service.billingReads)
                assertEquals(service.profile, state.orgMembers.value?.first())
                assertFalse(state.orgMembers.unavailable)
                assertFalse(state.workspaceCredits.unavailable)
            }
        }
    }

    @Test
    fun switchingCreditPagesPreservesBothRoleRetryDeadlines() {
        for (immediate in listOf(false, true)) {
            for (wait in listOf(1_000L, 10_000L)) {
                checkPageSwitch(Dest.CreditBalance, wait, immediate)
                checkPageSwitch(Dest.MemberCreditBalances, wait, immediate)
            }
        }
    }

    private fun checkPageSwitch(destination: Dest, wait: Long, immediate: Boolean) =
        withSettingsApi(immediateMain = immediate) { api, _ ->
            val service = CreditService(api.service)
            val checks = mutableListOf<Long>()
            var limited = false
            val model =
                creditModel(api, service) {
                    if (limited) {
                        checks += testScheduler.currentTime
                        throw httpError(429, retryAfter = 9)
                    }
                    true
                }
            val balance = model.creditBalance.state
            showAndRun(model, Dest.CreditBalance)
            val toBalance = destination == Dest.CreditBalance
            if (toBalance) showAndRun(model, Dest.MemberCreditBalances)
            limited = true
            invalidate(resync)
            advanceAndRun(wait)
            assertTrue(balance.value.showMemberCreditBalances)
            showAndRun(model, destination)
            advanceUntilIdle()

            assertEquals("$destination after $wait ms", listOf(0L, 9_000L, 18_000L), checks)
            assertEquals(1, service.billingReads)
            assertTrue(balance.value.orgMembers.unavailable)
            assertEquals(toBalance, balance.value.workspaceCredits.unavailable)
            assertNotNull(balance.value.refreshFailure)

            limited = false
            service.profile = member.copy(firstName = "Alexandra")
            invalidate(resync)
            assertEquals(if (toBalance) 2 else 1, service.billingReads)
            assertEquals(service.profile, balance.value.orgMembers.value?.first())
            assertFalse(balance.value.orgMembers.unavailable)
            assertFalse(balance.value.workspaceCredits.unavailable)
            assertNull(balance.value.refreshFailure)
        }

    @Test
    fun lastDirectoryFailureSharesTheBalanceRoleRetryBudget() {
        val attempts = listOf(6_000L, 15_000L, 24_000L)
        checkRoleRetries(attempts)
        checkRoleRetries(attempts) { advanceUntilIdle() }
        // Billing used its first attempt before the resync. The directory exhausted at 6 s.
        checkRoleRetries(listOf(9_000L, 18_000L), billingInBackoff = true)
    }

    @Test
    fun usageChangeCannotRestartAnExhaustedRoleCheckWhileTheDirectoryIsPending() {
        checkRoleRetries(listOf(6_000L, 15_000L, 24_000L)) { model ->
            showAndRun(model, Dest.MemberCreditBalances)
            advanceUntilIdle()
            invalidate(usage)
        }
    }

    private fun checkRoleRetries(
        expected: List<Long>,
        billingInBackoff: Boolean = false,
        beforeDirectoryFailure: suspend TestScope.(WorkspaceSettingsModel) -> Unit = {},
    ) = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        val attempts = mutableListOf<Long>()
        var roleUnavailable = false
        val model =
            creditModel(api, service) {
                if (roleUnavailable) {
                    attempts += testScheduler.currentTime
                    throw httpError(429, retryAfter = 9)
                }
                true
            }
        val balance = model.creditBalance.state
        showAndRun(model, Dest.CreditBalance)
        if (billingInBackoff) service.awaitBilling = { throw httpError(429, retryAfter = 9) }
        duringLastDirectoryRead(service) {
            roleUnavailable = true
            invalidate(resync)
            beforeDirectoryFailure(model)
        }
        advanceUntilIdle()

        assertEquals(expected, attempts)
        assertEquals(2, service.billingReads)
        assertEquals(4, service.directoryReads)
        assertTrue(balance.value.showMemberCreditBalances)
        assertEquals(
            balance.value.destination == Dest.CreditBalance,
            balance.value.workspaceCredits.unavailable,
        )
        assertTrue(balance.value.orgMembers.unavailable)

        roleUnavailable = false
        service.awaitBilling = {}
        service.awaitDirectory = {}
        invalidate(resync)
        assertFalse(balance.value.workspaceCredits.unavailable)
        assertFalse(balance.value.orgMembers.unavailable)
    }

    @Test
    fun memberBalancesKeepTheInFlightRoleLookupWhenLeavingBalance() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        val role = SuspendGate()
        var admin = true
        var pendingChecks = 0
        val model =
            creditModel(api, service) {
                if (!admin) {
                    pendingChecks++
                    role.hold()
                }
                admin
            }
        val balance = model.creditBalance.state
        showAndRun(model, Dest.CreditBalance)
        assertTrue(balance.value.showMemberCreditBalances)
        completeOnExit(role.release) {
            duringLastDirectoryRead(service) {
                admin = false
                invalidate(resync)
                role.started.await()
                showAndRun(model, Dest.MemberCreditBalances)
            }
        }
        advanceUntilIdle()

        assertEquals(1, pendingChecks)
        assertEquals(4, service.directoryReads)
        assertFalse(balance.value.showWorkspaceCredits)
        assertAllNull(balance.value.orgMembers.value, balance.value.memberCredits.value)
    }

    @Test
    fun accessLossDuringTheLastDirectoryCallClearsCachedMemberData() {
        finishDirectoryAfterResync(keepAccess = false)
        finishDirectoryAfterResync(keepAccess = false) { throw httpError(403) }
    }

    @Test
    fun retainingAdminAccessDoesNotRestartAnExhaustedDirectory() =
        finishDirectoryAfterResync(keepAccess = true)

    private fun finishDirectoryAfterResync(
        keepAccess: Boolean,
        recheck: () -> Boolean = { keepAccess },
    ) = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        var invalidated = false
        var roleChecks = 0
        val model =
            creditModel(api, service) {
                roleChecks++
                if (invalidated) recheck() else true
            }
        val balance = model.creditBalance.state
        showAndRun(model, Dest.MemberCreditBalances)
        assertTrue(balance.value.showMemberCreditBalances)
        duringLastDirectoryRead(service) {
            invalidated = true
            service.awaitPack = { throw httpError(503) }
            invalidate(resync)
        }
        advanceUntilIdle()

        // One initial load and three directory attempts. Only the role check can follow.
        assertEquals(4, service.directoryReads)
        assertEquals(5, roleChecks)
        assertEquals(keepAccess, balance.value.showMemberCreditBalances)
        if (keepAccess) {
            assertTrue(balance.value.orgMembers.unavailable)
            assertEquals(member, balance.value.orgMembers.value?.first())
        } else {
            assertAllNull(balance.value.orgMembers.value, balance.value.memberCredits.value)
        }
    }

    @Test
    fun returningToBalanceDuringTheRoleCheckRefreshesMembers() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        val role = SuspendGate()
        var awaitRole: suspend () -> Unit = {}
        val model =
            creditModel(api, service) {
                awaitRole()
                true
            }
        showAndRun(model, Dest.MemberCreditBalances)
        completeOnExit(role.release) {
            duringLastDirectoryRead(service) {
                awaitRole = { role.hold() }
                invalidate(resync)
            }
            assertTrue(role.started.isCompleted)
            awaitRole = {}
            service.profile = member.copy(firstName = "Alexandra")
            service.awaitDirectory = {}
            showAndRun(model, Dest.CreditBalance)
        }
        advanceUntilIdle()
        assertEquals(5, service.directoryReads)
        assertEquals(service.profile, model.creditBalance.state.value.orgMembers.value?.first())
    }

    @Test
    fun aFailedRoleRecheckKeepsTheMemberNoticeDismissed() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        var roleUnavailable = false
        val model =
            creditModel(api, service) {
                if (roleUnavailable) throw httpError(503)
                true
            }
        val balance = model.creditBalance
        showAndRun(model, Dest.MemberCreditBalances)
        duringLastDirectoryRead(service) {
            roleUnavailable = true
            service.awaitPack = { throw httpError(400) }
            invalidate(resync)
            balance.dismissRefreshFailure(checkNotNull(balance.state.value.refreshFailure))
        }
        advanceUntilIdle()

        assertTrue(balance.state.value.showMemberCreditBalances)
        assertTrue(balance.state.value.orgMembers.unavailable)
        assertNull(balance.state.value.refreshFailure)
        invalidate(usage)
        assertNotNull(balance.state.value.refreshFailure)
    }

    @Test
    fun aResyncAfterDismissalGetsTheFinalDirectoryFailure() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        val model = creditModel(api, service)
        val balance = model.creditBalance
        showAndRun(model, Dest.MemberCreditBalances)
        service.awaitPack = { throw httpError(400) }
        duringLastDirectoryRead(service) {
            balance.dismissRefreshFailure(checkNotNull(balance.state.value.refreshFailure))
            service.awaitPack = {}
            invalidate(resync)
        }
        advanceUntilIdle()

        assertEquals(4, service.directoryReads)
        assertFalse(balance.state.value.memberCredits.unavailable)
        assertTrue(balance.state.value.orgMembers.unavailable)
        assertNotNull(balance.state.value.refreshFailure)
    }

    private suspend fun TestScope.duringLastDirectoryRead(
        service: CreditService,
        action: suspend () -> Unit,
    ) {
        val last = SuspendGate()
        service.awaitDirectory = {
            if (service.directoryReads == 4) last.hold()
            throw httpError(503)
        }
        completeOnExit(last.release) {
            invalidate(billing)
            last.started.await()
            action()
            runStep { last.release.complete(Unit) }
        }
    }

    @Test
    fun resyncDuringDirectoryBackoffRechecksAccessBeforeRetrying() = withSettingsApi { api, _ ->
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
        expectAfter(1_000L) { assertFalse(balance.value.showWorkspaceCredits) }
        assertAllNull(balance.value.orgMembers.value, balance.value.memberCredits.value)
        assertEquals(2, service.directoryReads)
    }

    @Test
    fun demotionDiscardsLateDirectoryAndQueuedUpdatesWhilePersonalCreditsKeepRefreshing() =
        withSettingsApi { api, _ ->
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
            assertAllNull(balance.value.workspaceCredits.value, balance.value.memberCredits.value)
            assertNull(balance.value.orgMembers.value)
            assertEquals(2, service.directoryReads)
        }

    @Test
    fun usageRefreshesOnlyTheForegroundTabAndResyncRechecksTeamAccess() =
        withSettingsApi { api, _ ->
            val personalReads = mutableListOf<Triple<ModelUsageRange, String, Int>>()
            var teamReads = 0
            var admin = true
            var profile = member
            val service =
                object : WorkspaceSettingsService by api.service {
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
            val expected =
                listOf(1, 2, 1, 2).map { Triple(ModelUsageRange.Last7Days, "Asia/Shanghai", it) }
            assertEquals(expected, personalReads)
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
            assertAllNull(page.state.value.teamData.value, directory.value.orgMembers.value)
        }
}
