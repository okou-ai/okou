@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.CreditBalanceSettings as BalanceSettings
import ai.okou.android.state.SettingsDestination as Dest
import androidx.datastore.preferences.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class CreditBalanceSettingsTest : SettingsModelTestFixture() {
    private val WorkspaceSettingsModel.credit
        get() = creditBalance.state.value

    private val WorkspaceSettingsModel.pack
        get() = credit.usagePack

    private val WorkspaceSettingsModel.credits
        get() = credit.workspaceCredits

    private suspend fun WorkspaceSettingsModel.awaitCredit(p: (CreditBalanceState) -> Boolean) =
        creditBalance.state.first(p)

    private suspend fun WorkspaceSettingsModel.awaitBalances() = awaitCredit {
        it.usagePack.value != null && it.workspaceCredits.value != null
    }

    private suspend fun WorkspaceSettingsModel.awaitUnavailableBalances() = awaitCredit {
        it.usagePack.unavailable && it.workspaceCredits.unavailable
    }

    private suspend fun WorkspaceSettingsModel.openPack(): CreditBalanceState {
        visible(Dest.CreditBalance)
        return awaitCredit { it.usagePack.value != null }
    }

    private fun WorkspaceSettingsService.onBilling(fn: suspend () -> WorkspaceBillingSummary) =
        object : WorkspaceSettingsService by this {
            override suspend fun recoveryBilling() = fn()
        }

    private fun WorkspaceSettingsService.onPack(fn: suspend () -> UsagePackCreditsResponse) =
        object : WorkspaceSettingsService by this {
            override suspend fun usagePackCredits() = fn()
        }

    private suspend fun WorkspaceSettingsCache.saveCredits(id: WorkspaceIdentity, amount: Double) =
        WorkspaceCreditSummary(amount, emptyList()).also {
            save(
                id,
                BalanceSettings.WORKSPACE_CREDITS_CACHE_KEY,
                WorkspaceCreditSummary.serializer(),
                ConfirmedSetting(it, 0L),
            )
        }

    private suspend fun WorkspaceSettingsCache.loadCredits(id: WorkspaceIdentity) =
        load(id, BalanceSettings.WORKSPACE_CREDITS_CACHE_KEY, WorkspaceCreditSummary.serializer())

    private val billingChange = WorkspaceSettingsRealtimeInvalidation(billing = true)

    private suspend fun WorkspaceSettingsModel.awaitRefreshFailure() =
        checkNotNull(awaitCredit { it.refreshFailure != null }.refreshFailure)

    private fun withLiveBalances(
        block:
            suspend TestScope.(
                WorkspaceSettingsModel,
                SettingsApiFixture,
                MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>,
            ) -> Unit,
    ) = withSettingsApi { api, fixture ->
        val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
        val model = settings(api, admin = true, realtimeInvalidations = invalidations)
        model.visible(Dest.CreditBalance)
        val _ = model.awaitBalances()
        block(model, fixture, invalidations)
    }

    @Test
    fun creditsKeepTheMemberValueWhenTheWorkspaceReadFailsAndRefetchOnReentry() =
        withSettingsApi({ billingStatus = 403 }) { api, fixture ->
            val releaseRole = gate()
            val m =
                settings(
                    api,
                    admin = true,
                    readWorkspaceAdmin = {
                        releaseRole.await()
                        true
                    },
                )
            val memberReady = m.openPack()
            assertNull(memberReady.usagePack.initialReadStartedAt)
            assertNotNull(memberReady.workspaceCredits.initialReadStartedAt)
            assertNull(memberReady.workspaceCredits.value)
            assertEquals(0, fixture.billingReads.get())
            releaseRole.complete(Unit)
            val initial = m.awaitCredit {
                it.usagePack.value != null && it.workspaceCredits.unavailable
            }
            assertEquals(860L, initial.usagePack.value!!.totalCredits)
            assertNull(initial.workspaceCredits.value)
            assertNull(initial.workspaceCredits.initialReadStartedAt)
            runStep { m.visible(null) }
            assertEquals(860L, m.pack.value!!.totalCredits)
            fixture.billingStatus = 200
            m.visible(Dest.CreditBalance)
            val actual =
                m.awaitCredit { it.workspaceCredits.value != null }.workspaceCredits.value!!.credits
            assertEquals(2400.0, actual, 0.0)
            assertEquals(2, fixture.billingReads.get())
        }

    @Test
    fun bothCachedCreditReadFailuresShareOneNoticePerRefresh() = withSettingsApi { api, fixture ->
        var pendingRole: CompletableDeferred<Unit>? = null
        val m =
            settings(
                api,
                admin = true,
                readWorkspaceAdmin = {
                    pendingRole?.await()
                    true
                },
            )
        m.visible(Dest.CreditBalance)
        val confirmed = m.awaitBalances()
        var previousFailure: SettingsRefreshFailure? = null
        repeat(2) { i ->
            val label = "iteration=$i"
            m.visible(null)
            assertNull(label, m.credit.refreshFailure)
            fixture.usagePackStatus = 400
            fixture.billingStatus = 400
            val releaseRole = gate()
            pendingRole = releaseRole
            m.visible(Dest.CreditBalance)
            val personal = m.awaitRefreshFailure()
            assertNotSame(label, previousFailure, personal)
            m.creditBalance.dismissRefreshFailure(personal)
            releaseRole.complete(Unit)
            val failed = m.awaitUnavailableBalances()
            runCurrent()
            assertEquals(label, confirmed.usagePack.value, failed.usagePack.value)
            assertEquals(label, confirmed.workspaceCredits.value, failed.workspaceCredits.value)
            assertNull(label, m.credit.refreshFailure)
            previousFailure = personal
            pendingRole = null
            fixture.usagePackStatus = 200
            fixture.billingStatus = 200
            m.reopen(Dest.CreditBalance)
            val _ = m.awaitCredit { !it.usagePack.unavailable && !it.workspaceCredits.unavailable }
            assertNull(label, m.credit.refreshFailure)
        }
    }

    @Test
    fun aDeniedBalanceIsRemovedFromDiskEvenWhenThePageClosesDuringTheWrite() =
        withSettingsApi { api, fixture ->
            val releaseStore = gate()
            completeOnExit(releaseStore) {
                val file = settingsFile()
                val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
                val cache = WorkspaceSettingsCache(prefs, backgroundScope)
                val cached = cache.saveCredits(api.identity, 2_400.0)
                val deny = gate()
                val service =
                    api.service.onBilling {
                        deny.await()
                        throw httpError(403)
                    }
                val store = newStore()
                val m = settings(api, store = store, admin = true, cache = cache, service = service)
                m.visible(Dest.CreditBalance)
                val initial = m.awaitBalances()
                assertEquals(cached, initial.workspaceCredits.value)
                val storeOccupied = gate()
                val pendingWrite = backgroundScope.launch {
                    prefs.edit {
                        storeOccupied.signalAndAwait { releaseStore.await() }
                    }
                }
                storeOccupied.await()
                deny.complete(Unit)
                val _ = m.awaitCredit { it.workspaceCredits.initialFailure }
                m.visible(null)
                store.clear()
                releaseStore.complete(Unit)
                pendingWrite.join()

                // Neither refresh can supply or replace the restored balances.
                fixture.usagePackStatus = 400
                fixture.billingStatus = 400
                val reopened = settings(api, admin = true, cache = cache)
                reopened.visible(Dest.CreditBalance)
                val restored = reopened.awaitUnavailableBalances()
                assertEquals(initial.usagePack.value, restored.usagePack.value)
                assertNull(restored.workspaceCredits.value)
            }
        }

    @Test
    fun confirmedBalancesRepopulateACorruptSettingsFile() = withSettingsApi { api, fixture ->
        val file = settingsFile()
        file.writeBytes(byteArrayOf(0x0a, 0x04, 0x0a))
        val cache = settingsCache(file)
        val store = newStore()
        val confirmed = settings(api, store = store, cache = cache).openPack().usagePack.value
        store.clear()

        fixture.usagePackStatus = 400
        val reopened = settings(api, cache = cache)
        reopened.visible(Dest.CreditBalance)
        val restored = reopened.awaitCredit { it.usagePack.unavailable }
        assertEquals(confirmed, restored.usagePack.value)
    }

    @Test
    fun restoredCreditRemainsVisibleAndOnlyAStaleReadShowsProgress() = withSettingsApi { api, _ ->
        val file = settingsFile()
        val ser = UsagePackCredits.serializer()
        val saved = UsagePackCredits(100, 90, 10)
        withFixtureScope(StandardTestDispatcher(testScheduler)) { writerScope ->
            val writer = WorkspaceSettingsCache.create(writerScope) { file }
            writer.save(
                api.identity,
                BalanceSettings.USAGE_PACK_CACHE_KEY,
                ser,
                ConfirmedSetting(saved, 0),
            )
            val actual = writer.load(api.identity, BalanceSettings.USAGE_PACK_CACHE_KEY, ser)?.value
            assertEquals(saved, actual)
        }
        runCurrent()
        val cache = settingsCache(file)
        for (id in
            listOf(
                api.identity.copy(userId = "other-user"),
                api.identity.copy(workspaceId = "other-workspace"),
                api.identity.copy(authorizationScope = "other-access"),
            )) assertNull("identity=$id", cache.load(id, BalanceSettings.USAGE_PACK_CACHE_KEY, ser))
        var time = 600_000L
        val reply = CompletableDeferred<UsagePackCreditsResponse>()
        val m = settings(api, cache = cache, service = api.service.onPack(reply::await)) { time }
        assertEquals(saved, m.openPack().usagePack.value)
        runCurrent()
        assertFalse(m.pack.refreshing)
        runStep { m.visible(null) }
        time += 1
        m.visible(Dest.CreditBalance)
        assertEquals(saved, m.awaitCredit { it.usagePack.refreshing }.usagePack.value)
        reply.complete(UsagePackCreditsResponse(UsagePackCredits(200, 180, 20)))
        val fresh = m.awaitCredit { it.usagePack.value?.totalCredits == 200L }
        assertFalse(fresh.usagePack.refreshing)
        assertNull(fresh.workspaceCredits.value)
    }

    @Test
    fun staleCreditKeepsProgressThroughTwoRetriesAndKeepsTheBalanceAfterFailure() =
        withSettingsApi { api, _ ->
            val confirmed = UsagePackCredits(860, 800, 60)
            val failedAttempts = mutableListOf<Long>()
            var available = true
            var time = 0L
            val service =
                api.service.onPack {
                    if (available) UsagePackCreditsResponse(confirmed)
                    else {
                        failedAttempts += testScheduler.currentTime
                        throw httpError(
                            503,
                            retryAfter = if (failedAttempts.size == 1) 1L else null,
                        )
                    }
                }
            val m = settings(api, service = service) { time }
            showAndRun(m, Dest.CreditBalance)
            assertEquals(confirmed, m.pack.value)
            available = false
            time = 600_001L
            runStep { m.reopen(Dest.CreditBalance) }
            assertEquals(listOf(0L), failedAttempts)
            assertTrue(m.pack.refreshing)
            assertFalse(m.pack.unavailable)
            expectAfter(999L) { assertEquals(listOf(0L), failedAttempts) }
            expectAfter(1L) { assertEquals(listOf(0L, 1_000L), failedAttempts) }
            assertTrue(m.pack.refreshing)
            assertFalse(m.pack.unavailable)
            expectAfter(3_000L) { assertEquals(confirmed, m.pack.value) }
            assertFalse(m.pack.refreshing)
            assertTrue(m.pack.unavailable)
            expectAfter(60_000L) { assertEquals(listOf(0L, 1_000L, 4_000L), failedAttempts) }
        }

    @Test
    fun closingCreditBalanceCancelsItsRetryWait() = withSettingsApi { api, _ ->
        val attempts = mutableListOf<Long>()
        val service =
            api.service.onPack {
                attempts += testScheduler.currentTime
                throw httpError(503, retryAfter = 1L)
            }
        val m = settings(api, service = service)
        showAndRun(m, Dest.CreditBalance)
        assertEquals(listOf(0L), attempts)
        val initialRead = checkNotNull(m.pack.initialReadStartedAt)
        advanceTimeBy(500L)
        assertSame(initialRead, m.pack.initialReadStartedAt)
        m.visible(null)
        expectAfter(10_000L) { assertEquals(listOf(0L), attempts) }
        assertNull(m.pack.initialReadStartedAt)
    }

    @Test
    fun membershipAndBillingShareTheAttemptsOfOneBalanceRefresh() = withSettingsApi { api, _ ->
        val roles = mutableListOf<Long>()
        val billing = mutableListOf<Long>()
        val last = SuspendGate()
        val service =
            api.service.onBilling {
                billing += testScheduler.currentTime
                if (billing.size == 2) last.hold()
                throw httpError(503)
            }
        val model =
            settings(
                api,
                admin = true,
                service = service,
                readWorkspaceAdmin = {
                    roles += testScheduler.currentTime
                    if (roles.size == 1) throw httpError(429, retryAfter = 9)
                    true
                },
            )
        completeOnExit(last.release) {
            model.visible(Dest.CreditBalance)
            last.started.await()
            model.creditBalance.refreshOnCreditInvalidation(billing = false)
        }
        advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L), roles)
        assertEquals(listOf(9_000L, 12_000L), billing)
        assertTrue(model.credits.initialFailure)
    }

    @Test
    fun resyncDuringAnEarlyMembershipFailureStillChecksForDemotion() =
        withSettingsApi { api, fixture ->
            val outdated = SuspendGate()
            var admin = true
            var checks = 0
            val model =
                settings(
                    api,
                    admin = true,
                    readWorkspaceAdmin = {
                        if (++checks == 2) {
                            outdated.hold()
                            error("Authentication request failed")
                        }
                        admin
                    },
                )
            model.visible(Dest.MemberCreditBalances)
            model.awaitCredit { it.showMemberCreditBalances }
            completeOnExit(outdated.release) {
                model.creditBalance.refreshOnCreditInvalidation(billing = true)
                outdated.started.await()
                admin = false
                model.creditBalance.refreshOnCreditInvalidation(billing = true)
            }
            advanceUntilIdle()

            assertEquals(3, checks)
            assertEquals(1, fixture.orgMembersReads.get())
            assertFalse(model.credit.showWorkspaceCredits)
            assertAllNull(model.credit.orgMembers.value, model.credit.memberCredits.value)
        }

    @Test
    fun billingDenialDoesNotDiscardAQueuedMembershipChange() {
        checkBillingDenial(keepAccess = true)
        checkBillingDenial(keepAccess = false)
    }

    private fun checkBillingDenial(keepAccess: Boolean) = withSettingsApi { api, fixture ->
        val outdated = SuspendGate()
        var admin = true
        var reads = 0
        val service =
            api.service.onBilling {
                if (++reads == 1) WorkspaceBillingSummary(100.0)
                else {
                    outdated.hold()
                    throw httpError(403)
                }
            }
        val model = settings(api, admin = true, service = service, readWorkspaceAdmin = { admin })
        model.visible(Dest.CreditBalance)
        model.awaitCredit { it.showMemberCreditBalances && it.workspaceCredits.value != null }
        completeOnExit(outdated.release) {
            model.creditBalance.refreshOnCreditInvalidation(billing = false)
            outdated.started.await()
            admin = keepAccess
            model.creditBalance.refreshOnCreditInvalidation(billing = true)
        }
        advanceUntilIdle()

        assertEquals(2, reads)
        assertNull(model.credits.value)
        assertEquals(keepAccess, model.credit.showWorkspaceCredits)
        assertEquals(keepAccess, model.credit.showMemberCreditBalances)
        assertEquals(if (keepAccess) 2 else 1, fixture.orgMembersReads.get())
        if (!keepAccess)
            assertAllNull(model.credit.orgMembers.value, model.credit.memberCredits.value)
    }

    @Test
    fun resyncDuringTheLastMembershipAttemptPublishesTheFailureOnce() =
        withSettingsApi { api, fixture ->
            val last = SuspendGate()
            var checks = 0
            val model =
                settings(
                    api,
                    admin = true,
                    readWorkspaceAdmin = {
                        if (++checks == 3) last.hold()
                        throw httpError(429, retryAfter = 9)
                    },
                )
            completeOnExit(last.release) {
                model.visible(Dest.CreditBalance)
                last.started.await()
                model.creditBalance.refreshOnCreditInvalidation(billing = true)
            }
            advanceUntilIdle()

            assertEquals(3, checks)
            assertEquals(0, fixture.billingReads.get())
            assertTrue(model.credits.initialFailure)
        }

    @Test
    fun leavingTheCreditSectionCancelsTheSharedRoleRetry() = withSettingsApi { api, fixture ->
        val roles = mutableListOf<Long>()
        val model =
            settings(
                api,
                admin = true,
                readWorkspaceAdmin = {
                    roles += testScheduler.currentTime
                    throw httpError(429, retryAfter = 9)
                },
            )
        showAndRun(model, Dest.CreditBalance)
        advanceAndRun(1_000L)
        showAndRun(model, Dest.CreditUsage)
        advanceAndRun(9_000L)
        runStep { model.leaveSettings() }
        advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L), roles)
        assertEquals(0, fixture.billingReads.get())
        assertEquals(0, fixture.orgMembersReads.get())
    }

    @Test
    fun billingRetryReusesConfirmedAdminRoleAndClearsCacheOn403() = withSettingsApi { api, _ ->
        val cache = settingsCache()
        var roleChecks = 0
        val firstAttempt = gate()
        val attempts = mutableListOf<Long>()
        var reject403 = false
        val service =
            api.service.onBilling {
                attempts += testScheduler.currentTime
                firstAttempt.complete(Unit)
                if (reject403) throw httpError(403)
                if (attempts.size <= 2) throw httpError(503)
                api.service.recoveryBilling()
            }
        val m =
            settings(
                api,
                admin = true,
                cache = cache,
                service = service,
                readWorkspaceAdmin = {
                    roleChecks++
                    true
                },
                nowMillis = { testScheduler.currentTime },
            )
        m.visible(Dest.CreditBalance)
        runStep { firstAttempt.await() }
        assertEquals(listOf(0L), attempts)
        expectAfter(3_000L) { assertEquals(listOf(0L, 3_000L), attempts) }
        advanceTimeBy(3_000L)
        val _ = m.awaitCredit { it.workspaceCredits.value != null }
        assertEquals(1, roleChecks)
        assertEquals(listOf(0L, 3_000L, 6_000L), attempts)
        assertNotNull(cache.loadCredits(api.identity))
        reject403 = true
        m.reopen(Dest.CreditBalance)
        val _ = m.awaitCredit { it.workspaceCredits.initialFailure }
        assertEquals(2, roleChecks)
        assertEquals(4, attempts.size)
        assertNull(m.credits.value)
        assertNull(cache.loadCredits(api.identity))
    }

    @Test
    fun serverOmittingMemberCreditsSetsInitialFailureAndSessionLossClearsAdminCaches() =
        withSettingsApi { api, fixture ->
            var authorized = true
            val omittedService =
                api.service.onPack {
                    UsagePackCreditsResponse(personal = UsagePackCredits(860, 800, 60))
                }
            val omittedModel = settings(api, service = omittedService, admin = true)
            omittedModel.visible(Dest.MemberCreditBalances)
            val omittedState = omittedModel.awaitCredit {
                it.orgMembers.value?.size == 2 && it.memberCredits.initialFailure
            }
            assertNull(omittedState.memberCredits.value)
            assertFalse(omittedState.showMemberCreditBalances)

            val sessionModel =
                settings(
                    api,
                    admin = true,
                    authorized = { authorized },
                    onSessionFailure = { authorized = false },
                )
            sessionModel.visible(Dest.CreditBalance)
            val loaded = sessionModel.awaitCredit { it.showMemberCreditBalances }
            assertEquals(2, loaded.orgMembers.value?.size)
            assertNotNull(loaded.memberCredits.value)

            fixture.usagePackStatus = 401
            sessionModel.reopen(Dest.CreditBalance)
            val cleared = sessionModel.awaitCredit {
                it.orgMembers.value == null && it.memberCredits.value == null
            }
            assertFalse(cleared.showMemberCreditBalances)
            assertAllNull(cleared.orgMembers.value, cleared.memberCredits.value)
        }

    @Test
    fun orgMembers401ReportsSessionFailureWithoutRevokingAdminAccess() =
        withSettingsApi { api, fixture ->
            var authorized = true
            var sessionFailures = 0
            val cache = settingsCache()
            val m =
                settings(
                    api,
                    admin = true,
                    cache = cache,
                    readWorkspaceAdmin = { true },
                    authorized = { authorized },
                    onSessionFailure = {
                        sessionFailures++
                        authorized = false
                    },
                )
            m.visible(Dest.CreditBalance)
            val loaded = m.awaitCredit {
                it.showMemberCreditBalances && it.workspaceCredits.value != null
            }
            assertEquals(2, loaded.orgMembers.value?.size)

            fixture.orgMembersStatus = 401
            m.visible(Dest.MemberCreditBalances)
            val cleared = m.awaitCredit {
                it.orgMembers.value == null && it.memberCredits.value == null
            }
            assertEquals(1, sessionFailures)
            assertFalse(authorized)
            assertTrue(cleared.showWorkspaceCredits)
            assertEquals(loaded.workspaceCredits.value, cache.loadCredits(api.identity)?.value)
        }

    @Test
    fun deniedRefreshClearsStaleRefreshFailureWhenSectionSwitchesToInitialError() =
        withLiveBalances { m, fixture, invalidations ->

            // Cached usage-pack failure raises a Snackbar while workspace balance stays clean.
            fixture.usagePackStatus = 400
            invalidations.emit(billingChange)
            val firstNotice = m.awaitRefreshFailure()

            // A subsequent 403 evicts usage-pack to an inline initial error; because workspace
            // balance is clean, the cached-balance Snackbar must clear instead of persisting.
            fixture.usagePackStatus = 403
            invalidations.emit(billingChange)
            assertNull(m.awaitCredit { it.usagePack.initialFailure }.refreshFailure)

            // Restore both, fail cached workspace balance, then clear it via 403 -> clears
            // Snackbar too.
            fixture.usagePackStatus = 200
            invalidations.emit(billingChange)
            val _ = m.awaitCredit { it.usagePack.value != null && !it.usagePack.unavailable }
            fixture.billingStatus = 400
            invalidations.emit(billingChange)
            val workspaceNotice = m.awaitRefreshFailure()
            assertNotSame(firstNotice, workspaceNotice)
            m.creditBalance.dismissRefreshFailure(firstNotice)
            assertSame(workspaceNotice, m.credit.refreshFailure)
            fixture.billingStatus = 403
            invalidations.emit(billingChange)
            assertNull(m.awaitCredit { it.workspaceCredits.initialFailure }.refreshFailure)
        }

    @Test
    fun revokingAdminAccessClearsWorkspaceRefreshFailureAndAllowsSubsequentPersonalNotice() =
        withLiveBalances { m, fixture, invalidations ->

            // Fail cached workspace balance while personal usage pack remains fresh.
            fixture.billingStatus = 400
            invalidations.emit(billingChange)
            val workspaceNotice = m.awaitRefreshFailure()

            // Revoking admin hides the workspace balance card, leaving only a clean personal card:
            // the stale workspace Snackbar must clear and allow a future personal notice.
            m.creditBalance.revokeAdminAccess()
            val revoked = m.credit
            assertFalse(revoked.showWorkspaceCredits)
            assertNull(revoked.refreshFailure)

            fixture.usagePackStatus = 400
            invalidations.emit(billingChange)
            assertNotSame(workspaceNotice, m.awaitRefreshFailure())
        }
}
