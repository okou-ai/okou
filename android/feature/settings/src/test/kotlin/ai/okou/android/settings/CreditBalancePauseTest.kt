package ai.okou.android.settings

import ai.okou.android.api.httpError
import ai.okou.android.assertAllNull
import ai.okou.android.assertEachCount
import ai.okou.android.completeOnExit
import ai.okou.android.state.SettingsDestination as Dest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class CreditBalancePauseTest : CreditSettingsTestFixture() {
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
    fun aSharedRoleFailureExhaustsOnlyTheReaderOnItsLastAttempt() = withSettingsApi { api, _ ->
        val service = CreditService(api.service)
        val role = gate()
        val checks = mutableListOf<Long>()
        val model =
            creditModel(api, service) {
                checks += testScheduler.currentTime
                if (checks.size == 3) {
                    role.await()
                    throw httpError(429, retryAfter = 9)
                }
                true
            }
        service.awaitBilling = {
            if (service.billingReads == 1) throw httpError(429, retryAfter = 9)
        }
        service.awaitDirectory = {
            if (service.directoryReads == 1) throw httpError(429, retryAfter = 3)
            if (service.directoryReads == 2) throw httpError(429, retryAfter = 9)
        }
        val balance = model.creditBalance.state
        completeOnExit(role) {
            showAndRun(model, Dest.CreditBalance)
            advanceAndRun(4_000L)
            model.visible(Dest.CreditBalance, foreground = false)
            advanceAndRun(1_000L)
            showAndRun(model, Dest.CreditBalance)
            // Billing rechecks at 9s. The directory joins at 12s after two failed reads.
            advanceAndRun(7_000L)
        }
        runCurrent()
        assertTrue(balance.value.orgMembers.initialFailure)
        advanceUntilIdle()

        assertEquals(listOf(0L, 3_000L, 9_000L, 21_000L), checks)
        assertEachCount(2, service.directoryReads, service.billingReads)
        assertTrue(balance.value.orgMembers.initialFailure)
        assertEquals(198.0, balance.value.workspaceCredits.value?.credits)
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
}
