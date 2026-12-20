@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.SettingsApiFixture.Companion as Acct
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.settings.ModelAccountType as SubType
import ai.okou.android.settings.SettingsNotice as Notice
import ai.okou.android.state.SettingsDestination as Dest
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal abstract class WorkspaceSettingsModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    internal val presentationJobs = mutableListOf<Job>()
    private val stores = mutableListOf<ViewModelStore>()

    internal fun newStore(): ViewModelStore = ViewModelStore().also { stores += it }

    internal fun withSettingsSession(
        immediateMain: Boolean = false,
        block: suspend TestScope.(ChatListApiFixture) -> Unit,
    ) = runTest {
        Dispatchers.setMain(
            if (immediateMain) UnconfinedTestDispatcher(testScheduler)
            else StandardTestDispatcher(testScheduler),
        )
        try {
            ChatListApiFixture().use { block(it) }
        } finally {
            try {
                withContext(NonCancellable) {
                    stores.forEach { it.clear() }
                    stores.clear()
                    presentationJobs.joinAll()
                    presentationJobs.clear()
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    internal fun settingsFile(name: String = "workspace-settings.preferences_pb"): File =
        temporary.newFolder().resolve(name)

    internal fun TestScope.settingsCache(file: File = settingsFile()): WorkspaceSettingsCache =
        WorkspaceSettingsCache.create(backgroundScope) { file }

    internal fun TestScope.settings(
        api: ChatListApiFixture,
        store: ViewModelStore = newStore(),
        admin: Boolean = false,
        cache: WorkspaceSettingsCache? = null,
        service: WorkspaceSession = api.service,
        identity: WorkspaceIdentity = api.identity,
        readWorkspaceAdmin: suspend () -> Boolean = { admin },
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        realtimeInvalidations: Flow<WorkspaceSettingsRealtimeInvalidation> = emptyFlow(),
        monotonicMillis: () -> Long = { testScheduler.currentTime },
        nowMillis: () -> Long = System::currentTimeMillis,
    ): WorkspaceSettingsModel =
        ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        val prefs =
                            PreferenceDataStoreFactory.create(scope = backgroundScope) {
                                settingsFile("default-model.preferences_pb")
                            }
                        WorkspaceSettingsModel(
                            service,
                            identity,
                            DefaultModelStore(prefs, backgroundScope),
                            admin,
                            readWorkspaceAdmin,
                            authorized,
                            onSessionFailure,
                            cache,
                            nowMillis,
                            monotonicMillis,
                            realtimeInvalidations = realtimeInvalidations,
                        )
                    }
                },
            )[WorkspaceSettingsModel::class.java]
            .also { presentationJobs += checkNotNull(it.viewModelScope.coroutineContext[Job]) }
}

internal class WorkspaceSettingsModelTest : WorkspaceSettingsModelTestFixture() {
    private val WorkspaceSettingsModel.ui
        get() = uiState.value

    private val WorkspaceSettingsModel.pack
        get() = ui.usagePack

    private val WorkspaceSettingsModel.credits
        get() = ui.workspaceCredits

    private val WorkspaceSettingsModel.accts
        get() = ui.accounts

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

    private suspend fun WorkspaceSettingsModel.await(p: (WorkspaceSettingsState) -> Boolean) =
        uiState.first(p)

    private suspend fun WorkspaceSettingsModel.openAccounts(): WorkspaceSettingsState {
        visible(Dest.ModelAccounts)
        return await { it.accounts.value != null }
    }

    private suspend fun WorkspaceSettingsModel.openPack(): WorkspaceSettingsState {
        visible(Dest.CreditBalance)
        return await { it.usagePack.value != null }
    }

    private fun WorkspaceSession.onBilling(fn: suspend () -> WorkspaceBillingSummary) =
        object : WorkspaceSession by this {
            override suspend fun recoveryBilling() = fn()
        }

    private fun WorkspaceSession.onPack(fn: suspend () -> UsagePackCredits) =
        object : WorkspaceSession by this {
            override suspend fun usagePackCredits() = fn()
        }

    private suspend fun WorkspaceSettingsCache.saveCredits(id: WorkspaceIdentity, amount: Double) =
        WorkspaceCreditSummary(amount, emptyList()).also {
            save(
                id,
                "workspace-credits-v2",
                WorkspaceCreditSummary.serializer(),
                ConfirmedSetting(it, 0L),
            )
        }

    private suspend fun WorkspaceSettingsCache.loadCredits(id: WorkspaceIdentity) =
        load(id, "workspace-credits-v2", WorkspaceCreditSummary.serializer())

    @Test
    fun failedRefreshRetainsConfirmedEmptyAccountsAndReportsOnlyForThisVisit() =
        withSettingsSession { api ->
            var fail = false
            var pendingRead: CompletableDeferred<Unit>? = null
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
                        pendingRead?.await()
                        if (fail) throw http(400)
                        return ModelAccountSubscriptions(emptyList())
                    }
                }
            val m = settings(api, service = service)
            showAndRun(m, Dest.ModelAccounts)
            assertEquals(emptyList<Any>(), m.accts.value)
            assertNull(m.accts.refreshFailure)
            fail = true
            m.reopen(Dest.ModelAccounts)
            runCurrent()
            val failed = m.accts
            assertEquals(emptyList<Any>(), failed.value)
            assertNotNull(failed.refreshFailure)
            assertFalse(failed.initialFailure)
            m.visible(null)
            assertNull(m.accts.refreshFailure)
            val release = gate()
            pendingRead = release
            showAndRun(m, Dest.ModelAccounts)
            assertEquals(emptyList<Any>(), m.accts.value)
            assertNull(m.accts.refreshFailure)
            release.complete(Unit)
            runCurrent()
            assertNotSame(failed.refreshFailure, checkNotNull(m.accts.refreshFailure))
        }

    @Test
    fun googleAiRemainsVisibleAndSwitchableWithoutPilotGate() =
        withSettingsApi({ googleAiLinked = true }) { api, fixture ->
            val m = settings(api)
            val primary = Acct.primaryGoogleAiAccount
            val alt = Acct.alternateGoogleAiAccount
            m.visible(Dest.ModelAccounts)
            val list =
                m.await { s -> s.accounts.value.orEmpty().any { it.id == primary } }
                    .accounts
                    .value
                    .orEmpty()
            val googleAi = list.single { it.id == primary }
            assertEquals("google-personal@example.com", googleAi.accountEmail)
            assertEquals("pro", googleAi.planType)
            assertEquals(
                listOf(QuotaPeriod.Short, QuotaPeriod.Week),
                googleAi.quotas().map { it.period },
            )
            m.activate(alt)
            assertEquals(alt, m.ui.switching[ModelAccountProvider.GoogleAi])
            val switched = m.await { s ->
                s.accounts.value.orEmpty().any { it.id == alt && it.isActive == true }
            }
            val active = switched.accounts.value.orEmpty().filter { it.isActive == true }
            assertEquals(
                setOf(Acct.primaryAccount, Acct.claudeAccount, alt),
                active.map { it.id }.toSet(),
            )
            assertEquals(SubType.ANTIGRAVITY, active.single { it.id == alt }.type)
            assertEquals(listOf(alt), fixture.activations.toList())
            assertEquals(0, fixture.featureSwitchReads.get())
        }

    @Test
    fun coldOpenWithOnlyGoogleAiNeverFlashesEmptyAccounts() =
        withSettingsApi({ onlyGoogleAi = true }) { api, fixture ->
            val m = settings(api)
            val observed = mutableListOf<List<String>?>()
            val collector =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    m.uiState.collect { observed += it.accounts.value?.map { a -> a.id } }
                }
            val loaded = m.openAccounts()
            runCurrent()
            collector.cancel()
            assertEquals(
                listOf(Acct.primaryGoogleAiAccount, Acct.alternateGoogleAiAccount),
                loaded.accounts.value?.map { it.id },
            )
            assertFalse(
                "Cold open with only Google AI must not emit an empty account list",
                observed.any { it != null && it.isEmpty() },
            )
            assertEquals(0, fixture.featureSwitchReads.get())
        }

    @Test
    fun ambiguousSwitchKeepsConfirmedAccountUntilNormalRefresh() = withSettingsApi { api, fixture ->
        val cache = settingsCache()
        val store = newStore()
        val m = settings(api, store = store, cache = cache)
        runCurrent()
        assertEquals(0, fixture.accountReads.get())
        val accounts = checkNotNull(m.openAccounts().accounts.value)
        val alt = accounts.single { it.id == Acct.alternateAccount }
        assertEquals(listOf(QuotaPeriod.Week), alt.quotas().map { it.period })
        val claude = accounts.single { it.provider == ModelAccountProvider.Claude }
        assertEquals(listOf(0.0, 0.0), claude.quotas().map { it.remaining })
        val usage = checkNotNull(claude.subscriptionUsage)
        val shortWindow = checkNotNull(usage.fiveHour)
        val invalidReset =
            claude
                .copy(
                    subscriptionUsage =
                        usage.copy(fiveHour = shortWindow.copy(resetAt = "unavailable")),
                )
                .quotas()
        assertNull(invalidReset[0].resetAt)
        assertEquals(claude.quotas()[1].resetAt, invalidReset[1].resetAt)
        assertEquals(0.0, invalidReset[0].remaining)
        val resetOnly =
            claude
                .copy(
                    subscriptionUsage = null,
                    subscriptionResetPeriod = "5-hour window",
                    subscriptionNextResetAt = shortWindow.resetAt,
                )
                .quotas()
                .single()
        assertEquals(QuotaPeriod.Short, resetOnly.period)
        assertNull(resetOnly.remaining)
        val credits = alt.subscriptionCredits
        check(credits is CanonicalOptional.Present)
        assertEquals(120.0, credits.value!!.balance!!, 0.0)
        assertEquals(CanonicalOptional.Present(null), accounts.first().subscriptionCredits)
        assertEquals(CanonicalOptional.Absent, claude.subscriptionCredits)
        fixture.activationStatus = 500
        fixture.activateBeforeError = true
        m.activate(Acct.alternateAccount)
        m.activate(Acct.alternateAccount)
        assertEquals(Acct.alternateAccount, m.ui.switching[ModelAccountProvider.ChatGPT])
        assertTrue(m.accts.value!!.first().isActive == true)
        val failed = m.await { it.actionFailures.isNotEmpty() }
        assertTrue(failed.switching.isEmpty())
        assertTrue(failed.accounts.value!!.first().isActive == true)
        assertNull(failed.accounts.refreshFailure)
        assertEquals(Notice.ModelAccountSwitchFailed, failed.actionFailures.single().value)
        assertEquals(1, fixture.accountReads.get())
        m.reopen(Dest.ModelAccounts)
        val confirmed = m.await { it.accounts.value?.get(1)?.isActive == true }
        assertEquals(accounts.map { it.id }, confirmed.accounts.value!!.map { it.id })
        assertTrue(confirmed.accounts.value!![1].isActive == true)
        assertTrue(confirmed.actionFailures.isEmpty())
        assertEquals(listOf(Acct.alternateAccount), fixture.activations)
        store.clear()
        assertEquals(
            confirmed.accounts.value,
            settings(api, cache = cache).openAccounts().accounts.value,
        )
    }

    @Test
    fun aRefreshRequestedDuringSwitchRunsAfterTheSwitchSettles() = withSettingsApi { api, fixture ->
        val activationStarted = gate()
        val continueActivation = gate()
        val rereadStarted = gate()
        val continueRead = gate()
        val service =
            object : WorkspaceSession by api.service {
                override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
                    if (fixture.accountReads.get() != 0) {
                        rereadStarted.complete(Unit)
                        continueRead.await()
                    }
                    return api.service.recoverySubscriptions()
                }

                override suspend fun activateModelAccount(
                    accountId: String,
                ): ModelAccountActivation {
                    activationStarted.complete(Unit)
                    continueActivation.await()
                    return api.service.activateModelAccount(accountId)
                }
            }
        val m = settings(api, service = service, nowMillis = { testScheduler.currentTime })
        val confirmed = m.openAccounts().accounts.value
        fixture.activationStatus = 500
        m.activate(Acct.alternateAccount)
        activationStarted.await()
        m.reopen(Dest.ModelAccounts)
        runCurrent()
        assertFalse(rereadStarted.isCompleted)
        continueActivation.complete(Unit)
        val failed = m.await { it.actionFailures.isNotEmpty() }
        val notice = failed.actionFailures.single()
        assertEquals(Notice.ModelAccountSwitchFailed, notice.value)
        assertTrue(failed.switching.isEmpty())
        assertEquals(confirmed, failed.accounts.value)
        assertNull(failed.accounts.refreshFailure)
        rereadStarted.await()
        advanceTimeBy(1)
        continueRead.complete(Unit)
        val reconciled = m.await { it.accounts.readAt != failed.accounts.readAt }
        assertEquals(confirmed, reconciled.accounts.value)
        assertEquals(listOf(notice), m.ui.actionFailures)
        assertEquals(listOf(Acct.alternateAccount), fixture.activations)
    }

    @Test
    fun accountSwitchResumesARefreshThatWasAlreadyInFlight() = withSettingsApi { api, fixture ->
        val confirmed = api.service.recoverySubscriptions()
        var reads = 0
        val service =
            object : WorkspaceSession by api.service {
                override suspend fun recoverySubscriptions() =
                    when (++reads) {
                        1 -> confirmed
                        2 -> awaitCancellation()
                        else ->
                            confirmed.copy(
                                subscriptions =
                                    confirmed.subscriptions.map { it.copy(planType = "plus") },
                            )
                    }
            }
        val m = settings(api, service = service)
        showAndRun(m, Dest.ModelAccounts)
        assertEquals("pro", m.accts.value?.first()?.planType)
        m.reopen(Dest.ModelAccounts)
        runCurrent()
        assertEquals(2, reads)
        fixture.activationStatus = 400
        m.activate(Acct.alternateAccount)
        val _ = m.await { it.actionFailures.isNotEmpty() }
        runCurrent()
        assertEquals("plus", m.accts.value?.first()?.planType)
        assertEquals(3, reads)
        assertEquals(listOf(Acct.alternateAccount), fixture.activations)
    }

    @Test
    fun rejectedAccountSwitchReportsOnceAndKeepsTheConfirmedAccount() =
        withSettingsApi { api, fixture ->
            val m = settings(api)
            val _ = m.openAccounts()
            fixture.activationStatus = 400
            m.activate(Acct.alternateAccount)
            val receipt = m.await { it.actionFailures.isNotEmpty() }.actionFailures.single()
            assertEquals(Notice.ModelAccountSwitchFailed, receipt.value)
            assertTrue(m.ui.switching.isEmpty())
            assertEquals(Acct.primaryAccount, m.accts.value!!.first { it.isActive == true }.id)
            m.activate(Acct.alternateAccount)
            val pending = m.await { it.actionFailures.size == 2 }.actionFailures
            val later = pending.last()
            assertSame(receipt, pending.first())
            assertTrue(receipt.order < later.order)
            m.dismissActionFailure(receipt)
            assertEquals(listOf(later), m.ui.actionFailures)
            m.visible(null)
            assertTrue(m.ui.actionFailures.isEmpty())
            assertEquals(List(2) { Acct.alternateAccount }, fixture.activations)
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
            val initial = m.await { it.usagePack.value != null && it.workspaceCredits.unavailable }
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
                m.await { it.workspaceCredits.value != null }.workspaceCredits.value!!.credits,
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
        val confirmed = m.await { it.usagePack.value != null && it.workspaceCredits.value != null }
        var previousFailure: SettingsRefreshFailure? = null
        repeat(2) { i ->
            val label = "iteration=$i"
            m.visible(null)
            assertNull(label, m.ui.creditRefreshFailure)
            fixture.usagePackStatus = 400
            fixture.billingStatus = 400
            val releaseRole = gate()
            pendingRole = releaseRole
            m.visible(Dest.CreditBalance)
            val personal =
                checkNotNull(m.await { it.creditRefreshFailure != null }.creditRefreshFailure)
            assertNotSame(label, previousFailure, personal)
            m.dismissRefreshFailure(personal)
            releaseRole.complete(Unit)
            val failed = m.await { it.usagePack.unavailable && it.workspaceCredits.unavailable }
            runCurrent()
            assertEquals(label, confirmed.usagePack.value, failed.usagePack.value)
            assertEquals(label, confirmed.workspaceCredits.value, failed.workspaceCredits.value)
            assertNull(label, m.ui.creditRefreshFailure)
            previousFailure = personal
            pendingRole = null
            fixture.usagePackStatus = 200
            fixture.billingStatus = 200
            m.reopen(Dest.CreditBalance)
            val _ = m.await { !it.usagePack.unavailable && !it.workspaceCredits.unavailable }
            assertNull(label, m.ui.creditRefreshFailure)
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
                val initial = m.await {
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
                val _ = m.await { it.workspaceCredits.initialFailure }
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
            writer.save(api.identity, "usage-pack-v2", ser, ConfirmedSetting(saved, 0))
            assertEquals(saved, writer.load(api.identity, "usage-pack-v2", ser)?.value)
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
            assertNull("identity=$id", cache.load(id, "usage-pack-v2", ser))
        }
        var time = 600_000L
        val reply = CompletableDeferred<UsagePackCredits>()
        val m = settings(api, cache = cache, service = api.service.onPack(reply::await)) { time }
        assertEquals(saved, m.openPack().usagePack.value)
        runCurrent()
        assertFalse(m.pack.refreshing)
        m.visible(null)
        runCurrent()
        time += 1
        m.visible(Dest.CreditBalance)
        assertEquals(saved, m.await { it.usagePack.refreshing }.usagePack.value)
        reply.complete(UsagePackCredits(200, 180, 20))
        val fresh = m.await { it.usagePack.value?.totalCredits == 200L }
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
                    if (available) confirmed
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
            val _ = m.await { it.usagePack.initialFailure && it.workspaceCredits.value != null }
            fixture.usagePackStatus = 200
            m.reopen(Dest.CreditBalance)
            val recovered = m.await { it.usagePack.value != null }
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
                val personal = m.await { it.usagePack.value != null }
                assertTrue(personal.showWorkspaceCredits)
                assertEquals(cached, personal.workspaceCredits.value)
                newRole.complete(false)
                val revoked = m.await { !it.showWorkspaceCredits }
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
            assertFalse(m.ui.showWorkspaceCredits)
            val startedAt = checkNotNull(m.credits.initialReadStartedAt)
            releaseRole.complete(Unit)
            val granted = m.await { it.showWorkspaceCredits }
            assertSame(startedAt, granted.workspaceCredits.initialReadStartedAt)
            assertNull(granted.workspaceCredits.value)
            releaseBalance.complete(Unit)
            val confirmed = m.await { it.workspaceCredits.value != null }
            assertTrue(confirmed.showWorkspaceCredits)
            unavailable = true
            m.reopen(Dest.CreditBalance)
            val failed = m.await { it.workspaceCredits.unavailable }
            assertEquals(4, roleReads)
            assertTrue(failed.showWorkspaceCredits)
            assertEquals(confirmed.workspaceCredits.value, failed.workspaceCredits.value)
            assertTrue(m.await { it.creditRefreshFailure != null }.showWorkspaceCredits)
            assertEquals(1, fixture.billingReads.get())
            unavailable = false
            m.reopen(Dest.CreditBalance)
            val recovered = m.await {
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
        val _ = m.await { it.workspaceCredits.value != null }
        assertEquals(1, roleChecks)
        assertEquals(listOf(0L, 3_000L, 6_000L), attempts)
        assertNotNull(cache.loadCredits(api.identity))
        reject403 = true
        m.reopen(Dest.CreditBalance)
        val _ = m.await { it.workspaceCredits.initialFailure }
        assertEquals(2, roleChecks)
        assertEquals(4, attempts.size)
        assertNull(m.credits.value)
        assertNull(cache.loadCredits(api.identity))
    }

    @Test
    fun orgMembersDirectoryUsesTenMinuteCacheAndClearsOnAdminRevocation() =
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
            val loaded = m.await { it.orgMembers.value?.size == 2 && it.usagePack.value != null }
            assertTrue(loaded.showMemberCreditBalances)
            assertEquals(1, fixture.orgMembersReads.get())

            // Leaving to Overview keeps displayed members intact for exit transitions, and
            // re-entering within 10 minutes restores fresh members without blanking.
            fixture.usagePackStatus = 400
            fixture.orgMembersStatus = 400
            m.visible(Dest.Overview)
            assertEquals(2, m.ui.orgMembers.value?.size)
            m.visible(Dest.CreditBalance)
            assertEquals(2, m.ui.orgMembers.value?.size)
            val balanceFailure =
                m.await { it.creditRefreshFailure != null && it.orgMembers.unavailable }
                    .creditRefreshFailure
            assertNotNull(balanceFailure)
            fixture.usagePackStatus = 200
            m.visible(Dest.MemberCreditBalances)
            val memberFailure = m.await {
                it.creditRefreshFailure != null && it.creditRefreshFailure !== balanceFailure
            }
            val memberNotice = memberFailure.creditRefreshFailure
            assertNotNull(memberNotice)
            assertEquals(2, m.ui.orgMembers.value?.size)

            // Pausing while staying on MemberCreditBalances past 10 minutes keeps already-shown
            // members on screen instead of blanking on resume.
            m.visible(null)
            nowMonotonic += 660_000L
            m.visible(Dest.MemberCreditBalances)
            assertEquals(2, m.ui.orgMembers.value?.size)
            val resumedFailure = m.await {
                it.creditRefreshFailure != null && it.creditRefreshFailure !== memberNotice
            }
            assertEquals(2, resumedFailure.orgMembers.value?.size)

            // Leaving settings and re-entering after the 10-minute memory cache expires treats
            // orgMembers as a cold first read rather than keeping the expired member list.
            m.leaveSettings()
            assertEquals(2, m.ui.orgMembers.value?.size)
            m.visible(Dest.MemberCreditBalances)
            assertNull(m.ui.orgMembers.value)
            val expiredFailure = m.await { it.orgMembers.initialFailure }
            assertNull(expiredFailure.orgMembers.value)
            assertFalse(expiredFailure.showMemberCreditBalances)
            assertNull(expiredFailure.creditRefreshFailure)

            // Recover fresh orgMembers, then verify revoking admin clears workspace credits, org
            // members, and hides member balances.
            fixture.orgMembersStatus = 200
            m.reopen(Dest.MemberCreditBalances)
            val recovered = m.await { it.orgMembers.value?.size == 2 }
            assertTrue(recovered.showMemberCreditBalances)
            isAdmin = false
            nowMonotonic += 660_000L
            m.reopen(Dest.MemberCreditBalances)
            val revoked = m.await { !it.showWorkspaceCredits }
            assertFalse(revoked.showMemberCreditBalances)
            assertNull(revoked.orgMembers.value)
            assertNull(revoked.usagePack.value?.memberCredits)

            // Restoring a previously cached admin usage-pack snapshot as a non-admin strips
            // memberCredits before publishing and updates disk cache.
            val cache = settingsCache()
            val adminPack =
                UsagePackCredits(
                    totalCredits = 860,
                    purchasedCredits = 800,
                    bonusCredits = 60,
                    memberCredits =
                        listOf(
                            UsagePackMemberCredits(
                                memberId = "user-2",
                                totalCredits = 200,
                                purchasedCredits = 200,
                                bonusCredits = 0,
                            ),
                        ),
                )
            cache.save(
                api.identity,
                "usage-pack-v2",
                UsagePackCredits.serializer(),
                ConfirmedSetting(adminPack, 1_000L),
            )
            fixture.usagePackStatus = 400
            val memberModel =
                settings(
                    api,
                    admin = false,
                    readWorkspaceAdmin = { false },
                    cache = cache,
                    monotonicMillis = { nowMonotonic },
                )
            memberModel.visible(Dest.CreditBalance)
            val restored = memberModel.await {
                it.usagePack.value != null && it.usagePack.unavailable
            }
            assertNull(restored.usagePack.value?.memberCredits)
            assertNull(
                cache
                    .load(api.identity, "usage-pack-v2", UsagePackCredits.serializer())
                    ?.value
                    ?.memberCredits,
            )

            // An admin with loaded orgMembers and a non-admin cached usagePack (memberCredits ==
            // null) must keep showMemberCreditBalances false until memberCredits are confirmed.
            var holdRetry = false
            val retryStarted = CompletableDeferred<Unit>()
            val releaseRetry = CompletableDeferred<Unit>()
            val retryService =
                api.service.onPack {
                    if (holdRetry) {
                        retryStarted.complete(Unit)
                        releaseRetry.await()
                    }
                    api.service.usagePackCredits()
                }
            val promotedAdmin =
                settings(
                    api,
                    service = retryService,
                    admin = true,
                    readWorkspaceAdmin = { true },
                    cache = cache,
                    monotonicMillis = { nowMonotonic },
                )
            try {
                promotedAdmin.visible(Dest.CreditBalance)
                val unconfirmedAdmin = promotedAdmin.await {
                    it.orgMembers.value?.size == 2 &&
                        it.usagePack.value != null &&
                        it.usagePack.unavailable
                }
                assertNull(unconfirmedAdmin.usagePack.value?.memberCredits)
                assertFalse(unconfirmedAdmin.showMemberCreditBalances)
                assertNotNull(unconfirmedAdmin.creditRefreshFailure)

                // On MemberCreditBalances itself, a failed usagePack read with memberCredits ==
                // null falls through to SettingsReadError() and must not also raise a cached
                // notice.
                val readsBeforeMembersPage = fixture.usagePackReads.get()
                promotedAdmin.visible(Dest.MemberCreditBalances)
                val unconfirmedMembersPage = promotedAdmin.await {
                    fixture.usagePackReads.get() > readsBeforeMembersPage &&
                        it.usagePack.unavailable &&
                        !it.usagePack.refreshing
                }
                assertNull(unconfirmedMembersPage.usagePack.value?.memberCredits)
                assertNull(unconfirmedMembersPage.creditRefreshFailure)

                // Reopening MemberCreditBalances clears usagePack.unavailable immediately while
                // the retry is in flight so the page transitions out of SettingsReadError().
                fixture.usagePackStatus = 200
                holdRetry = true
                promotedAdmin.reopen(Dest.MemberCreditBalances)
                retryStarted.await()
                assertFalse(promotedAdmin.ui.usagePack.unavailable)
                assertFalse(promotedAdmin.ui.usagePack.refreshing)
                assertNotNull(promotedAdmin.ui.usagePack.initialReadStartedAt)
                releaseRetry.complete(Unit)
                val recoveredMembersPage = promotedAdmin.await { it.showMemberCreditBalances }
                assertNotNull(recoveredMembersPage.usagePack.value?.memberCredits)
                assertFalse(recoveredMembersPage.usagePack.unavailable)
            } finally {
                releaseRetry.complete(Unit)
            }
        }
}

internal class WorkspaceSettingsRealtimeTest : WorkspaceSettingsModelTestFixture() {
    @Test
    fun billingRealtimeInvalidationRefreshesActiveCreditsUsagePackAndAccounts() =
        withSettingsSession { api ->
            SettingsApiFixture(api)
            val usagePackSecond = CompletableDeferred<Unit>()
            val billingSecond = CompletableDeferred<Unit>()
            val accountsSecond = CompletableDeferred<Unit>()
            var usagePackReads = 0
            var billingReads = 0
            var accountReads = 0
            val service =
                object : WorkspaceSession by api.service {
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
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
            val m =
                settings(
                    api,
                    admin = true,
                    service = service,
                    realtimeInvalidations = invalidations,
                )

            m.visible(Dest.CreditBalance)
            val _ =
                m.uiState.first {
                    it.usagePack.value != null && it.workspaceCredits.value != null
                }
            assertEquals(1, usagePackReads)
            assertEquals(1, billingReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            usagePackSecond.await()
            billingSecond.await()
            assertEquals(2, usagePackReads)
            assertEquals(2, billingReads)

            m.visible(Dest.ModelAccounts)
            val _ = m.uiState.first { it.accounts.value != null }
            assertEquals(1, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            accountsSecond.await()
            assertEquals(2, accountReads)
        }

    @Test
    fun runModelsAndResyncRefreshActiveDefaultModelAccountsAndModelUsageInPlace() =
        withSettingsSession { api ->
            SettingsApiFixture(api)
            DefaultModelApiFixture(api)
            val accountsSecond = CompletableDeferred<Unit>()
            val accountsThird = CompletableDeferred<Unit>()
            val usageSecond = CompletableDeferred<Unit>()
            val usageThird = CompletableDeferred<Unit>()
            val modelsSecond = CompletableDeferred<Unit>()
            val modelsThird = CompletableDeferred<Unit>()
            var accountReads = 0
            var usageReads = 0
            var modelReads = 0
            val service =
                object : WorkspaceSession by api.service {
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
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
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

            m.visible(Dest.ModelAccounts)
            val _ = m.uiState.first { it.accounts.value != null }
            assertEquals(1, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(runModels = true))
            accountsSecond.await()
            usageSecond.await()
            modelsSecond.await()
            assertEquals(2, accountReads)
            assertEquals(2, usageReads)
            assertEquals(2, modelReads)
            assertNotNull(m.defaultModel.state.value.options)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(resync = true))
            accountsThird.await()
            usageThird.await()
            modelsThird.await()
            assertEquals(3, accountReads)
            assertEquals(3, usageReads)
            assertEquals(3, modelReads)
        }

    @Test
    fun conversationRealtimeInvalidationUsesSingleModelsRead() = withSettingsSession { api ->
        DefaultModelApiFixture(api)
        var afterRealtimeRead: CompletableDeferred<Unit>? = null
        var modelReads = 0
        val service =
            object : WorkspaceSession by api.service {
                override suspend fun userModels() =
                    api.service.userModels().also {
                        modelReads++
                        afterRealtimeRead?.complete(Unit)
                    }
            }
        val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
        val m = settings(api, service = service, realtimeInvalidations = invalidations)

        m.defaultModel.foreground(true)
        m.defaultModel.showSettings(null)
        m.defaultModel.showConversation(true)
        val _ =
            m.defaultModel.state.first {
                it.options != null && it.record?.lastRefreshMillis != null
            }
        runCurrent()
        val readsAfterOpen = modelReads

        val refreshed = CompletableDeferred<Unit>()
        afterRealtimeRead = refreshed
        invalidations.emit(WorkspaceSettingsRealtimeInvalidation(runModels = true))
        refreshed.await()
        runCurrent()
        assertEquals(readsAfterOpen + 1, modelReads)
    }

    @Test
    fun activateAndResetCancelInFlightAccountsReadWithoutConcurrentRereadOnImmediateDispatcher() =
        withSettingsSession(immediateMain = true) { api ->
            SettingsApiFixture(api).apply { resetCreditsByAccount[Acct.primaryAccount] = 2L }
            var accountReads = 0
            val read2Started = CompletableDeferred<Unit>()
            val holdRead2 = CompletableDeferred<Unit>()
            val read3Completed = CompletableDeferred<Unit>()
            val read4Started = CompletableDeferred<Unit>()
            val holdRead4 = CompletableDeferred<Unit>()
            val read5Completed = CompletableDeferred<Unit>()
            val activateStarted = CompletableDeferred<Unit>()
            val holdActivate = CompletableDeferred<Unit>()
            val resetStarted = CompletableDeferred<Unit>()
            val holdReset = CompletableDeferred<Unit>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
                        val read = ++accountReads
                        if (read == 2) {
                            read2Started.complete(Unit)
                            holdRead2.await()
                        } else if (read == 4) {
                            read4Started.complete(Unit)
                            holdRead4.await()
                        }
                        return api.service.recoverySubscriptions().also {
                            if (read == 3) read3Completed.complete(Unit)
                            if (read == 5) read5Completed.complete(Unit)
                        }
                    }

                    override suspend fun activateModelAccount(
                        accountId: String,
                    ): ModelAccountActivation {
                        activateStarted.complete(Unit)
                        holdActivate.await()
                        return api.service.activateModelAccount(accountId)
                    }

                    override suspend fun resetSubscription(
                        accountId: String,
                        idempotencyKey: String,
                    ): SubscriptionResetResult {
                        resetStarted.complete(Unit)
                        holdReset.await()
                        return api.service.resetSubscription(accountId, idempotencyKey)
                    }
                }
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
            val m = settings(api, service = service, realtimeInvalidations = invalidations)

            m.visible(Dest.ModelAccounts)
            val _ = m.uiState.first { it.accounts.value != null }
            assertEquals(1, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            read2Started.await()
            assertEquals(2, accountReads)

            m.activate(Acct.alternateAccount)
            activateStarted.await()
            assertEquals(
                Acct.alternateAccount,
                m.uiState.value.switching[ModelAccountProvider.ChatGPT],
            )
            assertEquals(2, accountReads)

            holdActivate.complete(Unit)
            read3Completed.await()
            val _ = m.uiState.first { it.switching.isEmpty() }
            assertEquals(3, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            read4Started.await()
            assertEquals(4, accountReads)

            m.reset(Acct.primaryAccount)
            resetStarted.await()
            assertEquals(setOf(Acct.primaryAccount), m.uiState.value.resetting)
            assertEquals(4, accountReads)

            holdReset.complete(Unit)
            read5Completed.await()
            val afterReset =
                m.uiState.first { state ->
                    state.resetting.isEmpty() &&
                        state.accounts.value
                            ?.firstOrNull { it.id == Acct.primaryAccount }
                            ?.subscriptionResetCredits == 1L
                }
            assertTrue(afterReset.actionFailures.isEmpty())
            assertEquals(5, accountReads)
        }
}
