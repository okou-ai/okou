@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.state.SettingsDestination as Dest
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class CreditBalanceSettingsTest : WorkspaceSettingsModelTestFixture() {
    private val WorkspaceSettingsModel.credit
        get() = creditBalance.state.value

    private val WorkspaceSettingsModel.pack
        get() = credit.usagePack

    private val WorkspaceSettingsModel.credits
        get() = credit.workspaceCredits

    private fun gate() = CompletableDeferred<Unit>()

    private fun http(code: Int, retryAfter: Long? = null) =
        ApiFailure.Http(code, null, null, retryAfter)

    private fun withSettingsApi(
        configure: SettingsApiFixture.() -> Unit = {},
        block: suspend TestScope.(ChatListApiFixture, SettingsApiFixture) -> Unit,
    ) = withSettingsSession { api -> block(api, SettingsApiFixture(api).apply(configure)) }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun TestScope.showAndRun(m: WorkspaceSettingsModel, page: Dest) {
        m.visible(page)
        runCurrent()
    }

    private fun WorkspaceSettingsModel.reopen(page: Dest) {
        visible(null)
        visible(page)
    }

    private suspend fun WorkspaceSettingsModel.awaitCredit(p: (CreditBalanceState) -> Boolean) =
        creditBalance.state.first(p)

    private suspend fun WorkspaceSettingsModel.openPack(): CreditBalanceState {
        visible(Dest.CreditBalance)
        return awaitCredit { it.usagePack.value != null }
    }

    private fun WorkspaceSession.onBilling(fn: suspend () -> WorkspaceBillingSummary) =
        object : WorkspaceSession by this {
            override suspend fun recoveryBilling() = fn()
        }

    private fun WorkspaceSession.onPack(fn: suspend () -> UsagePackCreditsResponse) =
        object : WorkspaceSession by this {
            override suspend fun usagePackCredits() = fn()
        }

    private suspend fun WorkspaceSettingsCache.saveCredits(id: WorkspaceIdentity, amount: Double) =
        WorkspaceCreditSummary(amount, emptyList()).also {
            save(
                id,
                CreditBalanceSettings.WORKSPACE_CREDITS_CACHE_KEY,
                WorkspaceCreditSummary.serializer(),
                ConfirmedSetting(it, 0L),
            )
        }

    private suspend fun WorkspaceSettingsCache.loadCredits(id: WorkspaceIdentity) =
        load(
            id,
            CreditBalanceSettings.WORKSPACE_CREDITS_CACHE_KEY,
            WorkspaceCreditSummary.serializer(),
        )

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
            m.visible(null)
            runCurrent()
            assertEquals(860L, m.pack.value!!.totalCredits)
            fixture.billingStatus = 200
            m.visible(Dest.CreditBalance)
            assertEquals(
                2400.0,
                m.awaitCredit { it.workspaceCredits.value != null }
                    .workspaceCredits
                    .value!!
                    .credits,
                0.0,
            )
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
        val confirmed = m.awaitCredit {
            it.usagePack.value != null && it.workspaceCredits.value != null
        }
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
            val personal = checkNotNull(m.awaitCredit { it.refreshFailure != null }.refreshFailure)
            assertNotSame(label, previousFailure, personal)
            m.creditBalance.dismissRefreshFailure(personal)
            releaseRole.complete(Unit)
            val failed = m.awaitCredit {
                it.usagePack.unavailable && it.workspaceCredits.unavailable
            }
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
        withSettingsApi { api, _ ->
            val releaseStore = gate()
            try {
                val file = settingsFile()
                val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
                val cache = WorkspaceSettingsCache(prefs, backgroundScope)
                val cached = cache.saveCredits(api.identity, 2_400.0)
                val deny = gate()
                val service =
                    api.service.onBilling {
                        deny.await()
                        throw http(403)
                    }
                val store = newStore()
                val m = settings(api, store = store, admin = true, cache = cache, service = service)
                m.visible(Dest.CreditBalance)
                val initial = m.awaitCredit {
                    it.usagePack.value != null && it.workspaceCredits.value != null
                }
                assertEquals(cached, initial.workspaceCredits.value)
                val storeOccupied = gate()
                val pendingWrite = backgroundScope.launch {
                    prefs.edit {
                        storeOccupied.complete(Unit)
                        releaseStore.await()
                    }
                }
                storeOccupied.await()
                deny.complete(Unit)
                val _ = m.awaitCredit { it.workspaceCredits.initialFailure }
                m.visible(null)
                store.clear()
                releaseStore.complete(Unit)
                pendingWrite.join()
                val restored = settings(api, admin = true, cache = cache).openPack()
                assertEquals(initial.usagePack.value, restored.usagePack.value)
                assertNull(restored.workspaceCredits.value)
            } finally {
                releaseStore.complete(Unit)
            }
        }

    @Test
    fun confirmedBalancesRepopulateACorruptSettingsFile() = withSettingsApi { api, _ ->
        val file = settingsFile()
        file.writeBytes(byteArrayOf(0x0a, 0x04, 0x0a))
        val cache = settingsCache(file)
        val store = newStore()
        val confirmed = settings(api, store = store, cache = cache).openPack().usagePack.value
        store.clear()
        assertEquals(confirmed, settings(api, cache = cache).openPack().usagePack.value)
    }

    @Test
    fun restoredCreditRemainsVisibleAndOnlyAStaleReadShowsProgress() = withSettingsSession { api ->
        val file = settingsFile()
        val ser = UsagePackCredits.serializer()
        val saved = UsagePackCredits(100, 90, 10)
        val writerScope = CoroutineScope(StandardTestDispatcher(testScheduler))
        try {
            val writer = WorkspaceSettingsCache.create(writerScope) { file }
            writer.save(
                api.identity,
                CreditBalanceSettings.USAGE_PACK_CACHE_KEY,
                ser,
                ConfirmedSetting(saved, 0),
            )
            assertEquals(
                saved,
                writer.load(api.identity, CreditBalanceSettings.USAGE_PACK_CACHE_KEY, ser)?.value,
            )
        } finally {
            writerScope.cancel()
        }
        runCurrent()
        val cache = settingsCache(file)
        for (id in
            listOf(
                api.identity.copy(userId = "other-user"),
                api.identity.copy(workspaceId = "other-workspace"),
                api.identity.copy(authorizationScope = "other-access"),
            )) {
            assertNull(
                "identity=$id",
                cache.load(id, CreditBalanceSettings.USAGE_PACK_CACHE_KEY, ser),
            )
        }
        var time = 600_000L
        val reply = CompletableDeferred<UsagePackCreditsResponse>()
        val m = settings(api, cache = cache, service = api.service.onPack(reply::await)) { time }
        assertEquals(saved, m.openPack().usagePack.value)
        runCurrent()
        assertFalse(m.pack.refreshing)
        m.visible(null)
        runCurrent()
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
        withSettingsSession { api ->
            val confirmed = UsagePackCredits(860, 800, 60)
            val failedAttempts = mutableListOf<Long>()
            var available = true
            var time = 0L
            val service =
                api.service.onPack {
                    if (available) UsagePackCreditsResponse(confirmed)
                    else {
                        failedAttempts += testScheduler.currentTime
                        throw http(503, if (failedAttempts.size == 1) 1L else null)
                    }
                }
            val m = settings(api, service = service) { time }
            showAndRun(m, Dest.CreditBalance)
            assertEquals(confirmed, m.pack.value)
            available = false
            time = 600_001L
            m.reopen(Dest.CreditBalance)
            runCurrent()
            assertEquals(listOf(0L), failedAttempts)
            assertTrue(m.pack.refreshing)
            assertFalse(m.pack.unavailable)
            advance(999L)
            assertEquals(listOf(0L), failedAttempts)
            advance(1L)
            assertEquals(listOf(0L, 1_000L), failedAttempts)
            assertTrue(m.pack.refreshing)
            assertFalse(m.pack.unavailable)
            advance(3_000L)
            assertEquals(confirmed, m.pack.value)
            assertFalse(m.pack.refreshing)
            assertTrue(m.pack.unavailable)
            advance(60_000L)
            assertEquals(listOf(0L, 1_000L, 4_000L), failedAttempts)
        }

    @Test
    fun closingCreditBalanceCancelsItsRetryWait() = withSettingsSession { api ->
        val attempts = mutableListOf<Long>()
        val service =
            api.service.onPack {
                attempts += testScheduler.currentTime
                throw http(503, 1L)
            }
        val m = settings(api, service = service)
        showAndRun(m, Dest.CreditBalance)
        assertEquals(listOf(0L), attempts)
        val initialRead = checkNotNull(m.pack.initialReadStartedAt)
        advanceTimeBy(500L)
        assertSame(initialRead, m.pack.initialReadStartedAt)
        m.visible(null)
        advance(10_000L)
        assertEquals(listOf(0L), attempts)
        assertNull(m.pack.initialReadStartedAt)
    }

    @Test
    fun reopeningThePageRecoversAnInitialCreditFailure() =
        withSettingsApi({ usagePackStatus = 400 }) { api, fixture ->
            val m = settings(api, admin = true)
            m.visible(Dest.CreditBalance)
            val _ = m.awaitCredit {
                it.usagePack.initialFailure && it.workspaceCredits.value != null
            }
            fixture.usagePackStatus = 200
            m.reopen(Dest.CreditBalance)
            val recovered = m.awaitCredit { it.usagePack.value != null }
            assertEquals(860L, recovered.usagePack.value!!.totalCredits)
            assertEquals(2, fixture.usagePackReads.get())
            assertFalse(recovered.usagePack.unavailable)
        }

    @Test
    fun memberNeverRequestsWorkspaceBalance() = withSettingsApi { api, fixture ->
        assertEquals(860L, settings(api).openPack().usagePack.value!!.totalCredits)
        assertEquals(0, fixture.billingReads.get())
    }

    @Test
    fun losingAdminWhileAwayDropsTheCachedBalanceAndDiscardsTheOldResponse() =
        withSettingsApi { api, fixture ->
            val releaseOldRead = gate()
            try {
                val cache = settingsCache()
                val cached = cache.saveCredits(api.identity, 120.0)
                val oldReadStarted = gate()
                val newRole = CompletableDeferred<Boolean>()
                var roleReads = 0
                val service =
                    api.service.onBilling {
                        withContext(NonCancellable) {
                            oldReadStarted.complete(Unit)
                            releaseOldRead.await()
                            api.service.recoveryBilling()
                        }
                    }
                val store = newStore()
                val m =
                    settings(
                        api,
                        store = store,
                        admin = true,
                        cache = cache,
                        service = service,
                        readWorkspaceAdmin = { if (++roleReads == 1) true else newRole.await() },
                    )
                m.visible(Dest.CreditBalance)
                oldReadStarted.await()
                assertEquals(cached, m.credits.value)
                m.reopen(Dest.CreditBalance)
                val personal = m.awaitCredit { it.usagePack.value != null }
                assertTrue(personal.showWorkspaceCredits)
                assertEquals(cached, personal.workspaceCredits.value)
                newRole.complete(false)
                val revoked = m.awaitCredit { !it.showWorkspaceCredits }
                assertNull(revoked.workspaceCredits.value)
                assertEquals(860L, revoked.usagePack.value?.totalCredits)
                releaseOldRead.complete(Unit)
                m.visible(null)
                store.clear()
                presentationJobs.joinAll()
                assertEquals(1, fixture.billingReads.get())
                assertNull(m.credits.value)
                assertNull(cache.loadCredits(api.identity))
            } finally {
                releaseOldRead.complete(Unit)
            }
        }

    @Test
    fun failedRoleLookupKeepsConfirmedAdminBalanceUntilLaterRefresh() =
        withSettingsApi { api, fixture ->
            val releaseRole = gate()
            val releaseBalance = gate()
            val service =
                api.service.onBilling {
                    releaseBalance.await()
                    api.service.recoveryBilling()
                }
            var unavailable = false
            var roleReads = 0
            val m =
                settings(
                    api,
                    service = service,
                    readWorkspaceAdmin = {
                        releaseRole.await()
                        roleReads++
                        if (unavailable) throw http(503)
                        true
                    },
                )
            showAndRun(m, Dest.CreditBalance)
            assertFalse(m.credit.showWorkspaceCredits)
            val startedAt = checkNotNull(m.credits.initialReadStartedAt)
            releaseRole.complete(Unit)
            val granted = m.awaitCredit { it.showWorkspaceCredits }
            assertSame(startedAt, granted.workspaceCredits.initialReadStartedAt)
            assertNull(granted.workspaceCredits.value)
            releaseBalance.complete(Unit)
            val confirmed = m.awaitCredit { it.workspaceCredits.value != null }
            assertTrue(confirmed.showWorkspaceCredits)
            unavailable = true
            m.reopen(Dest.CreditBalance)
            val failed = m.awaitCredit { it.workspaceCredits.unavailable }
            assertEquals(4, roleReads)
            assertTrue(failed.showWorkspaceCredits)
            assertEquals(confirmed.workspaceCredits.value, failed.workspaceCredits.value)
            assertTrue(m.awaitCredit { it.refreshFailure != null }.showWorkspaceCredits)
            assertEquals(1, fixture.billingReads.get())
            unavailable = false
            m.reopen(Dest.CreditBalance)
            val recovered = m.awaitCredit {
                !it.workspaceCredits.unavailable && it.workspaceCredits.value != null
            }
            assertTrue(recovered.showWorkspaceCredits)
            assertEquals(5, roleReads)
            assertEquals(2, fixture.billingReads.get())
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
                if (reject403) throw http(403)
                if (attempts.size <= 2) throw http(503)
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
        firstAttempt.await()
        runCurrent()
        assertEquals(listOf(0L), attempts)
        advance(3_000L)
        assertEquals(listOf(0L, 3_000L), attempts)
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
    fun adminMemberCachesKeepExitContentRetainOnPauseAndColdReadAfterExpiry() =
        withSettingsApi { api, fixture ->
            var nowMonotonic = 1_000L
            var isAdmin = true
            val m =
                settings(
                    api,
                    admin = true,
                    readWorkspaceAdmin = { isAdmin },
                    monotonicMillis = { nowMonotonic },
                )
            m.visible(Dest.CreditBalance)
            val loaded = m.awaitCredit {
                it.orgMembers.value?.size == 2 && it.memberCredits.value != null
            }
            assertTrue(loaded.showMemberCreditBalances)
            assertEquals(1, fixture.orgMembersReads.get())

            // Leaving to Overview keeps displayed members & memberCredits intact for exit
            // transitions, and re-entering within 10 minutes restores fresh caches without
            // blanking.
            fixture.usagePackStatus = 400
            fixture.orgMembersStatus = 400
            m.visible(Dest.Overview)
            assertEquals(2, m.credit.orgMembers.value?.size)
            assertNotNull(m.credit.memberCredits.value)
            m.visible(Dest.CreditBalance)
            assertEquals(2, m.credit.orgMembers.value?.size)
            assertNotNull(m.credit.memberCredits.value)
            val balanceFailure =
                m.awaitCredit { it.refreshFailure != null && it.orgMembers.unavailable }
                    .refreshFailure
            assertNotNull(balanceFailure)
            fixture.usagePackStatus = 200
            m.visible(Dest.MemberCreditBalances)
            val memberFailure = m.awaitCredit {
                it.refreshFailure != null && it.refreshFailure !== balanceFailure
            }
            val memberNotice = memberFailure.refreshFailure
            assertNotNull(memberNotice)
            assertEquals(2, m.credit.orgMembers.value?.size)

            // Pausing while staying on MemberCreditBalances past 10 minutes keeps already-shown
            // member data on screen instead of blanking on resume.
            m.visible(null)
            nowMonotonic += 660_000L
            m.visible(Dest.MemberCreditBalances)
            assertEquals(2, m.credit.orgMembers.value?.size)
            assertNotNull(m.credit.memberCredits.value)
            val resumedFailure = m.awaitCredit {
                it.refreshFailure != null && it.refreshFailure !== memberNotice
            }
            assertEquals(2, resumedFailure.orgMembers.value?.size)

            // Leaving settings and re-entering after the 10-minute memory cache expires treats
            // both orgMembers and memberCredits as cold first reads.
            fixture.usagePackStatus = 400
            m.leaveSettings()
            assertEquals(2, m.credit.orgMembers.value?.size)
            assertNotNull(m.credit.memberCredits.value)
            nowMonotonic += 660_000L
            m.visible(Dest.MemberCreditBalances)
            assertNull(m.credit.orgMembers.value)
            assertNull(m.credit.memberCredits.value)
            val expiredFailure = m.awaitCredit {
                it.orgMembers.initialFailure && it.memberCredits.initialFailure
            }
            assertNull(expiredFailure.orgMembers.value)
            assertNull(expiredFailure.memberCredits.value)
            assertFalse(expiredFailure.showMemberCreditBalances)
            assertNull(expiredFailure.refreshFailure)

            // Recover fresh admin member caches, then verify admin revocation clears all admin
            // state while keeping personal usagePack intact.
            fixture.orgMembersStatus = 200
            fixture.usagePackStatus = 200
            m.reopen(Dest.MemberCreditBalances)
            val recovered = m.awaitCredit { it.showMemberCreditBalances }
            assertEquals(2, recovered.orgMembers.value?.size)
            assertNotNull(recovered.memberCredits.value)
            isAdmin = false
            nowMonotonic += 660_000L
            m.reopen(Dest.MemberCreditBalances)
            val revoked = m.awaitCredit { !it.showWorkspaceCredits }
            assertFalse(revoked.showMemberCreditBalances)
            assertNull(revoked.orgMembers.value)
            assertNull(revoked.memberCredits.value)
            assertNull(revoked.workspaceCredits.value)
            assertEquals(860L, revoked.usagePack.value?.totalCredits)
        }

    @Test
    fun memberCreditsStayMemoryOnlyAndRetryCleanlyFromColdReadFailure() =
        withSettingsApi { api, fixture ->
            var nowMonotonic = 1_000L
            val cache = settingsCache()
            // Personal usagePack disk cache stores only personal credits; an admin starting from
            // persisted personal cache must still confirm memberCredits over the network.
            cache.save(
                api.identity,
                CreditBalanceSettings.USAGE_PACK_CACHE_KEY,
                UsagePackCredits.serializer(),
                ConfirmedSetting(UsagePackCredits(860, 800, 60), 1_000L),
            )
            fixture.usagePackStatus = 400
            var holdRetry = false
            val retryStarted = gate()
            val releaseRetry = gate()
            val retryService =
                api.service.onPack {
                    if (holdRetry) {
                        retryStarted.complete(Unit)
                        releaseRetry.await()
                    }
                    api.service.usagePackCredits()
                }
            val admin =
                settings(
                    api,
                    service = retryService,
                    admin = true,
                    readWorkspaceAdmin = { true },
                    cache = cache,
                    monotonicMillis = { nowMonotonic },
                )
            try {
                admin.visible(Dest.CreditBalance)
                val unconfirmed = admin.awaitCredit {
                    it.orgMembers.value?.size == 2 &&
                        it.usagePack.value != null &&
                        it.memberCredits.initialFailure
                }
                assertFalse(unconfirmed.showMemberCreditBalances)
                assertNotNull(unconfirmed.refreshFailure)

                // On MemberCreditBalances itself, when memberCredits is still cold-failing, even
                // a failing refresh of already-cached orgMembers must not raise a cached-refresh
                // Snackbar alongside the full-page SettingsReadError().
                val readsBeforeMembersPage = fixture.usagePackReads.get()
                fixture.orgMembersStatus = 400
                admin.visible(Dest.MemberCreditBalances)
                val failedMembersPage = admin.awaitCredit {
                    fixture.usagePackReads.get() > readsBeforeMembersPage &&
                        it.memberCredits.initialFailure &&
                        !it.memberCredits.refreshing &&
                        it.orgMembers.unavailable &&
                        !it.orgMembers.refreshing
                }
                assertNull(failedMembersPage.memberCredits.value)
                assertEquals(2, failedMembersPage.orgMembers.value?.size)
                assertNull(failedMembersPage.orgMembers.refreshFailure)
                assertNull(failedMembersPage.refreshFailure)

                // Reopening MemberCreditBalances clears memberCredits.unavailable immediately and
                // stamps initialReadStartedAt while the retry is in flight.
                fixture.orgMembersStatus = 200
                fixture.usagePackStatus = 200
                holdRetry = true
                admin.reopen(Dest.MemberCreditBalances)
                retryStarted.await()
                assertFalse(admin.credit.memberCredits.unavailable)
                assertFalse(admin.credit.memberCredits.refreshing)
                assertNotNull(admin.credit.memberCredits.initialReadStartedAt)
                releaseRetry.complete(Unit)
                val recovered = admin.awaitCredit { it.showMemberCreditBalances }
                assertNotNull(recovered.memberCredits.value)
                assertFalse(recovered.memberCredits.unavailable)
                assertFalse(recovered.usagePack.unavailable)
            } finally {
                releaseRetry.complete(Unit)
            }

            // A non-admin never populates memberCredits even if the server payload contains them.
            val nonAdmin = settings(api, admin = false, readWorkspaceAdmin = { false })
            val memberState = nonAdmin.openPack()
            assertEquals(860L, memberState.usagePack.value?.totalCredits)
            assertNull(memberState.memberCredits.value)
            assertFalse(memberState.showMemberCreditBalances)
        }

    @Test
    fun serverOmittingMemberCreditsSetsInitialFailureAndSessionLossClearsAdminCaches() =
        withSettingsApi { api, fixture ->
            var authorized = true
            val omittedService =
                api.service.onPack {
                    UsagePackCreditsResponse(
                        personal = UsagePackCredits(860, 800, 60),
                        memberCredits = null,
                    )
                }
            val omittedModel =
                settings(
                    api,
                    service = omittedService,
                    admin = true,
                    readWorkspaceAdmin = { true },
                )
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
                    readWorkspaceAdmin = { true },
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
            assertNull(cleared.orgMembers.value)
            assertNull(cleared.memberCredits.value)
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
    fun realtimeBillingRefreshClearsPriorRefreshFailureAndReportsSubsequentFailure() =
        withSettingsApi { api, fixture ->
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
            val m =
                settings(
                    api,
                    admin = true,
                    readWorkspaceAdmin = { true },
                    realtimeInvalidations = invalidations,
                )
            m.visible(Dest.CreditBalance)
            val _ = m.awaitCredit {
                it.usagePack.value != null && it.workspaceCredits.value != null
            }

            // Initial cached refresh failure raises one notice.
            fixture.usagePackStatus = 400
            fixture.billingStatus = 400
            m.reopen(Dest.CreditBalance)
            val firstFailure =
                checkNotNull(m.awaitCredit { it.refreshFailure != null }.refreshFailure)
            m.awaitCredit { it.usagePack.unavailable && it.workspaceCredits.unavailable }

            // A distinct billing refresh can fail again after the first notice was dismissed.
            m.creditBalance.dismissRefreshFailure(firstFailure)
            assertNull(m.credit.refreshFailure)
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val repeated = checkNotNull(m.awaitCredit { it.refreshFailure != null }.refreshFailure)
            assertNotSame(firstFailure, repeated)

            // Subsequent realtime billing recovery clears the stale failure notice.
            fixture.usagePackStatus = 200
            fixture.billingStatus = 200
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val recovered = m.awaitCredit {
                !it.usagePack.unavailable && !it.workspaceCredits.unavailable
            }
            assertNull(recovered.refreshFailure)

            // A later realtime billing refresh failure on the same visit raises a new notice.
            fixture.usagePackStatus = 400
            fixture.billingStatus = 400
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val secondFailure =
                checkNotNull(m.awaitCredit { it.refreshFailure != null }.refreshFailure)
            assertNotSame(firstFailure, secondFailure)
        }

    @Test
    fun aPartialRecoveryKeepsOneNoticeUntilTheLastVisibleBalanceRecovers() =
        withSettingsApi { api, fixture ->
            val releaseBilling = gate()
            var holdBilling = false
            val service =
                api.service.onBilling {
                    if (holdBilling) releaseBilling.await()
                    api.service.recoveryBilling()
                }
            val m = settings(api, admin = true, service = service)
            try {
                m.visible(Dest.CreditBalance)
                m.awaitCredit { it.usagePack.value != null && it.workspaceCredits.value != null }

                fixture.usagePackStatus = 400
                fixture.billingStatus = 400
                m.creditBalance.refreshOnBillingInvalidation()
                val both = m.awaitCredit {
                    it.usagePack.unavailable && it.workspaceCredits.unavailable
                }
                val notice = checkNotNull(both.refreshFailure)
                assertSame(notice, both.usagePack.refreshFailure)
                assertSame(notice, both.workspaceCredits.refreshFailure)

                holdBilling = true
                fixture.usagePackStatus = 200
                fixture.billingStatus = 200
                m.creditBalance.refreshOnBillingInvalidation()
                val partial = m.awaitCredit { !it.usagePack.unavailable }
                assertNull(partial.usagePack.refreshFailure)
                assertSame(notice, partial.refreshFailure)

                releaseBilling.complete(Unit)
                val recovered = m.awaitCredit { !it.workspaceCredits.unavailable }
                assertNull(recovered.refreshFailure)
            } finally {
                releaseBilling.complete(Unit)
            }
        }

    @Test
    fun deniedRefreshClearsStaleRefreshFailureWhenSectionSwitchesToInitialError() =
        withSettingsApi { api, fixture ->
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
            val m =
                settings(
                    api,
                    admin = true,
                    readWorkspaceAdmin = { true },
                    realtimeInvalidations = invalidations,
                )
            m.visible(Dest.CreditBalance)
            val _ = m.awaitCredit {
                it.usagePack.value != null && it.workspaceCredits.value != null
            }

            // Cached usage-pack failure raises a Snackbar while workspace balance stays clean.
            fixture.usagePackStatus = 400
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val firstNotice =
                checkNotNull(m.awaitCredit { it.refreshFailure != null }.refreshFailure)

            // A subsequent 403 evicts usage-pack to an inline initial error; because workspace
            // balance is clean, the cached-balance Snackbar must clear instead of persisting.
            fixture.usagePackStatus = 403
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val packDenied = m.awaitCredit { it.usagePack.initialFailure }
            assertNull(packDenied.refreshFailure)

            // Restore both, fail cached workspace balance, then clear it via 403 -> clears
            // Snackbar too.
            fixture.usagePackStatus = 200
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val _ = m.awaitCredit { it.usagePack.value != null && !it.usagePack.unavailable }
            fixture.billingStatus = 400
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val workspaceNotice =
                checkNotNull(m.awaitCredit { it.refreshFailure != null }.refreshFailure)
            assertNotSame(firstNotice, workspaceNotice)
            m.creditBalance.dismissRefreshFailure(firstNotice)
            assertSame(workspaceNotice, m.credit.refreshFailure)
            fixture.billingStatus = 403
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val workspaceDenied = m.awaitCredit { it.workspaceCredits.initialFailure }
            assertNull(workspaceDenied.refreshFailure)
        }

    @Test
    fun revokingAdminAccessClearsWorkspaceRefreshFailureAndAllowsSubsequentPersonalNotice() =
        withSettingsApi { api, fixture ->
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
            val m =
                settings(
                    api,
                    admin = true,
                    readWorkspaceAdmin = { true },
                    realtimeInvalidations = invalidations,
                )
            m.visible(Dest.CreditBalance)
            val _ = m.awaitCredit {
                it.usagePack.value != null && it.workspaceCredits.value != null
            }

            // Fail cached workspace balance while personal usage pack remains fresh.
            fixture.billingStatus = 400
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val workspaceNotice =
                checkNotNull(m.awaitCredit { it.refreshFailure != null }.refreshFailure)

            // Revoking admin hides the workspace balance card, leaving only a clean personal card:
            // the stale workspace Snackbar must clear and allow a future personal notice.
            m.creditBalance.revokeAdminAccess()
            val revoked = m.credit
            assertFalse(revoked.showWorkspaceCredits)
            assertNull(revoked.refreshFailure)

            fixture.usagePackStatus = 400
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            val personalNotice =
                checkNotNull(m.awaitCredit { it.refreshFailure != null }.refreshFailure)
            assertNotSame(workspaceNotice, personalNotice)
        }
}
