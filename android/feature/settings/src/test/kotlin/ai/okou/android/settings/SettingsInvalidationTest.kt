package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.state.SettingsDestination as Dest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

internal class SettingsInvalidationTest : SettingsModelTestFixture() {
    private val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()

    @Test
    fun lateAdminAndQueuedWorkspaceReadsHonorTheDismissedBalanceNotice() =
        withSettingsApi { api, fixture ->
            val grantAdmin = CompletableDeferred<Boolean>()
            val billingRead = SuspendGate()
            val service =
                object : WorkspaceSettingsService by api.service {
                    override suspend fun recoveryBilling() =
                        api.service.recoveryBilling().also {
                            fixture.billingStatus = 400
                            billingRead.hold()
                        }
                }
            val billing = WorkspaceSettingsRealtimeInvalidation(billing = true)
            val model =
                settings(
                    api,
                    service = service,
                    readWorkspaceAdmin = { grantAdmin.await() },
                    realtimeInvalidations = invalidations,
                )
            val balance = model.creditBalance
            model.visible(Dest.CreditBalance)
            balance.state.first { it.usagePack.value != null }

            // Only the personal read can run while the first role lookup is pending.
            fixture.usagePackStatus = 400
            invalidations.emit(billing)
            val notice =
                checkNotNull(balance.state.first { it.refreshFailure != null }.refreshFailure)
            balance.dismissRefreshFailure(notice)

            // The fresh role check grants access. Its member pack failure stays dismissed.
            grantAdmin.complete(true)
            val late = balance.state.first { it.memberCredits.initialFailure }
            assertNotNull(late.usagePack.value)
            assertNull(late.refreshFailure)

            // Queue another refresh behind the authorized balance read and dismiss its notice.
            billingRead.started.await()
            invalidations.emit(billing)
            val next =
                checkNotNull(balance.state.first { it.refreshFailure != null }.refreshFailure)
            assertNotSame(notice, next)
            balance.dismissRefreshFailure(next)
            billingRead.release.complete(Unit)
            val queued = balance.state.first { it.workspaceCredits.unavailable }
            assertTrue(queued.memberCredits.initialFailure)
            assertNotNull(queued.usagePack.value)
            assertNotNull(queued.workspaceCredits.value)
            assertNull(queued.refreshFailure)
        }

    @Test
    fun aLateBalanceFailureStaysDismissedWhileTheNextBillingRefreshStarts() =
        withSettingsApi { api, fixture ->
            val oldBilling = SuspendGate()
            val nextPackStarted = gate()
            val nextBillingGate = SuspendGate()
            var packReads = 0
            var billingReads = 0
            val service =
                object : WorkspaceSettingsService by api.service {
                    override suspend fun usagePackCredits(): UsagePackCreditsResponse {
                        if (++packReads == 3) {
                            nextPackStarted.complete(Unit)
                            nextBillingGate.release.await()
                        }
                        return api.service.usagePackCredits()
                    }

                    override suspend fun recoveryBilling(): WorkspaceBillingSummary {
                        when (++billingReads) {
                            2 -> oldBilling.hold()
                            3 -> nextBillingGate.hold()
                        }
                        return api.service.recoveryBilling()
                    }
                }
            val model =
                settings(
                    api,
                    admin = true,
                    service = service,
                    realtimeInvalidations = invalidations,
                )
            val balance = model.creditBalance
            model.visible(Dest.CreditBalance)
            balance.state.first { it.usagePack.value != null && it.workspaceCredits.value != null }

            fixture.usagePackStatus = 400
            fixture.billingStatus = 400
            val billing = WorkspaceSettingsRealtimeInvalidation(billing = true)
            invalidations.emit(billing)
            val first =
                checkNotNull(balance.state.first { it.refreshFailure != null }.refreshFailure)
            balance.dismissRefreshFailure(first)

            // An invalidation during the role check can join the same billing read.
            // Wait for dispatch so the next refresh must queue behind the dismissed one.
            oldBilling.started.await()
            invalidations.emit(billing)
            nextPackStarted.await()
            oldBilling.release.signalAndAwait { nextBillingGate.started.await() }
            assertNull(balance.state.value.refreshFailure)
            assertFalse(balance.state.value.workspaceCredits.unavailable)

            nextBillingGate.release.complete(Unit)
            val next = balance.state.first { it.refreshFailure != null }
            assertNotSame(first, next.refreshFailure)
        }

    @Test
    fun billingRealtimeInvalidationRefreshesActiveCreditsUsagePackAndAccounts() =
        withSettingsApi { api, _ ->
            val usagePackSecond = gate()
            val billingSecond = gate()
            val accountsSecond = gate()
            var usagePackReads = 0
            var billingReads = 0
            var accountReads = 0
            val service =
                object : WorkspaceSettingsService by api.service {
                    override suspend fun usagePackCredits() =
                        api.service.usagePackCredits().also {
                            if (++usagePackReads == 2) usagePackSecond.complete(Unit)
                        }

                    override suspend fun recoveryBilling() =
                        api.service.recoveryBilling().also {
                            if (++billingReads == 2) billingSecond.complete(Unit)
                        }

                    override suspend fun recoverySubscriptions() =
                        api.service.recoverySubscriptions().also {
                            if (++accountReads == 2) accountsSecond.complete(Unit)
                        }
                }
            val m =
                settings(
                    api,
                    admin = true,
                    service = service,
                    realtimeInvalidations = invalidations,
                )

            m.visible(Dest.CreditBalance)
            val _ =
                m.creditBalance.state.first {
                    it.usagePack.value != null && it.workspaceCredits.value != null
                }
            assertEachCount(1, usagePackReads, billingReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            usagePackSecond.await()
            billingSecond.await()
            assertEachCount(2, usagePackReads, billingReads)

            val _ = m.openAccounts()
            assertEquals(1, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            accountsSecond.await()
            assertEquals(2, accountReads)
        }

    @Test
    fun runModelsAndResyncRefreshActiveDefaultModelAccountsAndModelUsageInPlace() =
        withSettingsApi { api, fixture ->
            DefaultModelApiFixture(fixture.commands)
            // The open usage page must retain access when Subscriptions refreshes switches.
            fixture.commands.interceptCommandPath("/api/feature-switches/enabled") {
                """{"enabled":["usageSubscriptionTokens"]}""".toJsonResponse()
            }
            val accountsSecond = gate()
            val accountsThird = gate()
            val usageSecond = gate()
            val usageThird = gate()
            val modelsSecond = gate()
            val modelsThird = gate()
            var accountReads = 0
            var usageReads = 0
            var modelReads = 0
            val service =
                object : WorkspaceSettingsService by api.service {
                    override suspend fun recoverySubscriptions() =
                        api.service.recoverySubscriptions().also {
                            when (++accountReads) {
                                2 -> accountsSecond.complete(Unit)
                                3 -> accountsThird.complete(Unit)
                            }
                        }

                    override suspend fun subscriptionTokenUsage(
                        range: ModelUsageRange,
                        timezone: String,
                    ) =
                        api.service.subscriptionTokenUsage(range, timezone).also {
                            when (++usageReads) {
                                2 -> usageSecond.complete(Unit)
                                3 -> usageThird.complete(Unit)
                            }
                        }

                    override suspend fun userModels() =
                        api.service.userModels().also {
                            when (++modelReads) {
                                2 -> modelsSecond.complete(Unit)
                                3 -> modelsThird.complete(Unit)
                            }
                        }
                }
            val m =
                settings(
                    api,
                    admin = true,
                    service = service,
                    realtimeInvalidations = invalidations,
                )

            m.defaultModel.foreground(true)
            m.defaultModel.showSettings(Dest.Overview)
            val _ = m.defaultModel.state.first { it.options != null }
            assertEquals(1, modelReads)

            m.modelUsage.show("UTC", foreground = true)
            val _ = m.modelUsage.state.first { it.data.value != null }
            assertEquals(1, usageReads)

            val _ = m.openAccounts()
            assertEquals(1, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(runModels = true))
            accountsSecond.await()
            usageSecond.await()
            modelsSecond.await()
            assertEachCount(2, accountReads, usageReads, modelReads)
            assertNotNull(m.defaultModel.state.value.options)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(resync = true))
            accountsThird.await()
            usageThird.await()
            modelsThird.await()
            assertEachCount(3, accountReads, usageReads, modelReads)
        }
}
