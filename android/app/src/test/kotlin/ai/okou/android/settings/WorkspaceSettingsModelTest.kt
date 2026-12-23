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
import ai.okou.android.cancelAndJoinFixtureJobs
import ai.okou.android.settings.ModelAccountType as SubType
import ai.okou.android.settings.SettingsNotice as Notice
import ai.okou.android.state.SettingsDestination as Dest
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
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

internal suspend fun TestScope.withSettingsOwner(
    releases: Array<out CompletableDeferred<Unit>>,
    block: suspend (ChatListApiFixture, CoroutineScope) -> Unit,
) {
    ChatListApiFixture().use { api ->
        val job = SupervisorJob(backgroundScope.coroutineContext.job)
        try {
            block(api, backgroundScope + job)
        } finally {
            releases.forEach { it.complete(Unit) }
            cancelAndJoinFixtureJobs(listOf(job))
        }
    }
}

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
            ChatListApiFixture().use { api ->
                try {
                    block(api)
                } finally {
                    try {
                        stores.forEach { it.clear() }
                    } finally {
                        cancelAndJoinFixtureJobs(presentationJobs)
                    }
                }
            }
        } finally {
            stores.clear()
            presentationJobs.clear()
            Dispatchers.resetMain()
        }
    }

    internal fun gate() = CompletableDeferred<Unit>()

    internal fun http(code: Int, retryAfter: Long? = null) =
        ApiFailure.Http(code, null, null, retryAfter)

    internal fun withSettingsApi(
        configure: SettingsApiFixture.() -> Unit = {},
        immediateMain: Boolean = false,
        block: suspend TestScope.(ChatListApiFixture, SettingsApiFixture) -> Unit,
    ) =
        withSettingsSession(immediateMain = immediateMain) { api ->
            block(api, SettingsApiFixture(api).apply(configure))
        }

    internal fun TestScope.showAndRun(model: WorkspaceSettingsModel, page: Dest) {
        model.visible(page)
        runCurrent()
    }

    internal fun WorkspaceSettingsModel.reopen(page: Dest) {
        visible(null)
        visible(page)
    }

    internal suspend fun WorkspaceSettingsModel.openAccounts(): WorkspaceSettingsState {
        visible(Dest.ModelAccounts)
        return uiState.first { it.accounts.value != null }
    }

    internal fun settingsFile(name: String = "workspace-settings.preferences_pb"): File =
        temporary.newFolder().resolve(name)

    internal fun TestScope.settingsCache(file: File = settingsFile()): WorkspaceSettingsCache =
        WorkspaceSettingsCache.create(backgroundScope) { file }

    internal fun TestScope.defaultModelStore(
        fileName: String = "default-model.preferences_pb",
    ): DefaultModelStore =
        DefaultModelStore(
            PreferenceDataStoreFactory.create(scope = backgroundScope) { settingsFile(fileName) },
            backgroundScope,
        )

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
        defaultModelStore: DefaultModelStore? = null,
        nowMillis: () -> Long = System::currentTimeMillis,
    ): WorkspaceSettingsModel =
        ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkspaceSettingsModel(
                            service,
                            identity,
                            defaultModelStore ?: defaultModelStore(),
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

    private val WorkspaceSettingsModel.accts
        get() = ui.accounts

    private suspend fun WorkspaceSettingsModel.await(p: (WorkspaceSettingsState) -> Boolean) =
        uiState.first(p)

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
    fun lateAdminAndQueuedWorkspaceReadsHonorTheDismissedBalanceNotice() =
        withSettingsApi { api, fixture ->
            val grantAdmin = CompletableDeferred<Boolean>()
            val releaseBilling = gate()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun recoveryBilling() =
                        api.service.recoveryBilling().also {
                            fixture.billingStatus = 400
                            releaseBilling.await()
                        }
                }
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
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
            invalidations.emit(billing)
            val next =
                checkNotNull(balance.state.first { it.refreshFailure != null }.refreshFailure)
            assertNotSame(notice, next)
            balance.dismissRefreshFailure(next)
            releaseBilling.complete(Unit)
            val queued = balance.state.first { it.workspaceCredits.unavailable }
            assertTrue(queued.memberCredits.initialFailure)
            assertNotNull(queued.usagePack.value)
            assertNotNull(queued.workspaceCredits.value)
            assertNull(queued.refreshFailure)
        }

    @Test
    fun aLateBalanceFailureStaysDismissedWhileTheNextBillingRefreshStarts() =
        withSettingsApi { api, fixture ->
            val releaseOldBilling = gate()
            val nextPackStarted = gate()
            val nextBillingStarted = gate()
            val releaseNextRefresh = gate()
            var packReads = 0
            var billingReads = 0
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun usagePackCredits(): UsagePackCreditsResponse {
                        if (++packReads == 3) {
                            nextPackStarted.complete(Unit)
                            releaseNextRefresh.await()
                        }
                        return api.service.usagePackCredits()
                    }

                    override suspend fun recoveryBilling(): WorkspaceBillingSummary {
                        when (++billingReads) {
                            2 -> releaseOldBilling.await()
                            3 -> {
                                nextBillingStarted.complete(Unit)
                                releaseNextRefresh.await()
                            }
                        }
                        return api.service.recoveryBilling()
                    }
                }
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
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

            // The personal read can start immediately. The workspace read is still queued
            // behind the other half of the dismissed refresh; its non-terminal failure is
            // suppressed while the queued billing refresh takes over.
            invalidations.emit(billing)
            nextPackStarted.await()
            releaseOldBilling.complete(Unit)
            nextBillingStarted.await()
            assertNull(balance.state.value.refreshFailure)
            assertFalse(balance.state.value.workspaceCredits.unavailable)

            releaseNextRefresh.complete(Unit)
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
                m.creditBalance.state.first {
                    it.usagePack.value != null && it.workspaceCredits.value != null
                }
            assertEquals(1, usagePackReads)
            assertEquals(1, billingReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            usagePackSecond.await()
            billingSecond.await()
            assertEquals(2, usagePackReads)
            assertEquals(2, billingReads)

            val _ = m.openAccounts()
            assertEquals(1, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            accountsSecond.await()
            assertEquals(2, accountReads)
        }

    @Test
    fun runModelsAndResyncRefreshActiveDefaultModelAccountsAndModelUsageInPlace() =
        withSettingsApi { api, _ ->
            DefaultModelApiFixture(api)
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

            val _ = m.openAccounts()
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
    fun returningFromAccountsReflectsDisconnectionOnAnotherDevice() = withSettingsSession { api ->
        SettingsApiFixture(api)
        val models = DefaultModelApiFixture(api)
        val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
        var disconnected = false
        val service =
            object : WorkspaceSession by api.service {
                override suspend fun recoverySubscriptions() =
                    if (disconnected) ModelAccountSubscriptions(emptyList())
                    else api.service.recoverySubscriptions()
            }
        val m = settings(api, service = service, realtimeInvalidations = invalidations)
        val defaults = m.defaultModel
        fun navigate(page: Dest?) {
            m.visible(page, fromSettings = true)
            defaults.showSettings(page)
        }

        defaults.foreground(true)
        navigate(null)
        val _ = defaults.state.first { it.record?.lastRefreshMillis != null }
        navigate(Dest.Overview)
        assertEquals("gpt-test", defaults.state.first { it.options != null }.selectedModel)
        navigate(Dest.ModelAccounts)
        val _ = m.uiState.first { !it.accounts.value.isNullOrEmpty() }

        // The account notice can precede the server's default selection repair.
        disconnected = true
        models.onlyAuto = true
        invalidations.emit(WorkspaceSettingsRealtimeInvalidation(runModels = true))
        val _ = m.uiState.first { it.accounts.value?.isEmpty() == true }
        models.selectAutoElsewhere()
        navigate(Dest.Overview)
        val refreshed = defaults.state.first { it.options?.choices?.isEmpty() == true }
        assertEquals("auto", refreshed.selectedModel)
    }

    @Test
    fun conversationRealtimeInvalidationUsesSingleModelsRead() = withSettingsSession { api ->
        // Waiting for HTTP inside runTest can advance virtual time to the next periodic sync.
        val fixture = DefaultModelApiFixture(api)
        var catalog = api.service.userModels()
        fixture.selectAutoElsewhere()
        val updated = api.service.userModels()
        var modelReads = 0
        val service =
            object : WorkspaceSession by api.service {
                override suspend fun userModels() = catalog.also { modelReads++ }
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
        assertEquals(1, modelReads)
        assertEquals("gpt-test", m.defaultModel.state.value.selectedModel)

        catalog = updated
        invalidations.emit(WorkspaceSettingsRealtimeInvalidation(runModels = true))
        runCurrent()
        assertEquals(2, modelReads)
        assertEquals("auto", m.defaultModel.state.value.selectedModel)
    }

    @Test
    fun returningToChatResumesAPreferenceReadCancelledByCreditBalance() =
        withSettingsSession { api ->
            val fixture = DefaultModelApiFixture(api)
            val initial = api.service.userModels()
            fixture.selectAutoElsewhere()
            val updated = api.service.userModels()
            var reads = 0
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun userModels(): UserModelCatalog =
                        when (++reads) {
                            1 -> initial
                            2 -> awaitCancellation()
                            else -> updated
                        }
                }
            val notices = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
            val defaults =
                settings(api, service = service, realtimeInvalidations = notices).defaultModel
            defaults.foreground(true)
            defaults.showSettings(null)
            defaults.showConversation(true)
            assertEquals("gpt-test", defaults.state.first { it.options != null }.selectedModel)
            notices.emit(WorkspaceSettingsRealtimeInvalidation(defaultModel = true))
            runCurrent()
            assertEquals(2, reads)

            defaults.showConversation(false)
            defaults.showSettings(Dest.CreditBalance)
            runCurrent()
            assertEquals(2, reads)
            defaults.showSettings(null)
            defaults.showConversation(true)
            runCurrent()
            assertEquals("auto", defaults.state.value.selectedModel)
            assertEquals(3, reads)
        }

    @Test
    fun activateAndResetCancelInFlightAccountsReadWithoutConcurrentRereadOnImmediateDispatcher() =
        withSettingsApi(
            immediateMain = true,
            configure = { resetCreditsByAccount[Acct.primaryAccount] = 2L },
        ) { api, _ ->
            var accountReads = 0
            val read2Started = gate()
            val holdRead2 = gate()
            val read3Completed = gate()
            val read4Started = gate()
            val holdRead4 = gate()
            val read5Completed = gate()
            val activateStarted = gate()
            val holdActivate = gate()
            val resetStarted = gate()
            val holdReset = gate()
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

            val _ = m.openAccounts()
            assertEquals(1, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            read2Started.await()
            assertEquals(2, accountReads)

            m.activate(Acct.alternateAccount)
            activateStarted.await()
            assertEquals(
                Acct.alternateAccount,
                m.ui.switching[ModelAccountProvider.ChatGPT],
            )
            assertEquals(2, accountReads)

            holdActivate.complete(Unit)
            read3Completed.await()
            val _ = m.await { it.switching.isEmpty() }
            assertEquals(3, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            read4Started.await()
            assertEquals(4, accountReads)

            m.reset(Acct.primaryAccount)
            resetStarted.await()
            assertEquals(setOf(Acct.primaryAccount), m.ui.resetting)
            assertEquals(4, accountReads)

            holdReset.complete(Unit)
            read5Completed.await()
            val afterReset = m.await { state ->
                state.resetting.isEmpty() &&
                    state.accounts.value
                        ?.firstOrNull { it.id == Acct.primaryAccount }
                        ?.subscriptionResetCredits == 1L
            }
            assertTrue(afterReset.actionFailures.isEmpty())
            assertEquals(5, accountReads)
        }
}
