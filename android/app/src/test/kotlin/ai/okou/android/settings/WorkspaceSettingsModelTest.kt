@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.SettingsApiFixture.Companion as Acct
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.httpError
import ai.okou.android.auth.*
import ai.okou.android.settings.ModelAccountActivation as Activation
import ai.okou.android.settings.ModelAccountType as SubType
import ai.okou.android.settings.QuotaPeriod as Period
import ai.okou.android.settings.SettingsNotice as Notice
import ai.okou.android.state.SettingsDestination as Dest
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

internal class WorkspaceSettingsModelTest : WorkspaceSettingsModelTestFixture() {
    private val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()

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
                        if (fail) throw httpError(400)
                        return ModelAccountSubscriptions(emptyList())
                    }
                }
            val m = settings(api, service = service)
            showAndRun(m, Dest.ModelAccounts)
            assertEquals(emptyList<Any>(), m.accts.value)
            assertNull(m.accts.refreshFailure)
            fail = true
            runStep { m.reopen(Dest.ModelAccounts) }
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
            runStep { release.complete(Unit) }
            assertNotSame(failed.refreshFailure, checkNotNull(m.accts.refreshFailure))
        }

    @Test
    fun linkedGoogleAiAccountsExposeTheirQuotasAndSupportSwitching() =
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
            assertEquals(listOf(Period.Short, Period.Week), googleAi.quotas().map { it.period })
            m.activate(alt)
            assertEquals(alt, m.ui.switching[ModelAccountProvider.GoogleAi])
            val switched = m.await { s ->
                s.accounts.value.orEmpty().any { it.id == alt && it.isActive == true }
            }
            val active = switched.accounts.value.orEmpty().filter { it.isActive == true }
            val expected = setOf(Acct.primaryAccount, Acct.claudeAccount, alt)
            assertEquals(expected, active.map { it.id }.toSet())
            assertEquals(SubType.ANTIGRAVITY, active.single { it.id == alt }.type)
            assertEquals(listOf(alt), fixture.activations.toList())
        }

    @Test
    fun coldOpenWithOnlyGoogleAiNeverFlashesEmptyAccounts() =
        withSettingsApi({ onlyGoogleAi = true }) { api, _ ->
            val m = settings(api)
            val observed = mutableListOf<List<String>?>()
            val collector =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    m.uiState.collect { observed += it.accounts.value?.map { a -> a.id } }
                }
            val loaded = m.openAccounts()
            runCurrent()
            collector.cancel()
            val expected = listOf(Acct.primaryGoogleAiAccount, Acct.alternateGoogleAiAccount)
            assertEquals(expected, loaded.accounts.value?.map { it.id })
            val diagnostic = "Cold open with only Google AI must not emit an empty account list"
            assertFalse(diagnostic, observed.any { it != null && it.isEmpty() })
        }

    @Test
    fun ambiguousSwitchKeepsConfirmedAccountUntilNormalRefresh() = withSettingsApi { api, fixture ->
        val cache = settingsCache()
        val store = newStore()
        val m = settings(api, store = store, cache = cache)
        expectCurrent { assertEquals(0, fixture.accountReads.get()) }
        val accounts = checkNotNull(m.openAccounts().accounts.value)
        val alt = accounts.single { it.id == Acct.alternateAccount }
        assertEquals(listOf(Period.Week), alt.quotas().map { it.period })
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
        assertEquals(Period.Short, resetOnly.period)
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
        val expected = confirmed.accounts.value
        assertEquals(expected, settings(api, cache = cache).openAccounts().accounts.value)
    }

    @Test
    fun aRefreshRequestedDuringSwitchRunsAfterTheSwitchSettles() = withSettingsApi { api, fixture ->
        val activationGate = SuspendGate()
        val rereadGate = SuspendGate()
        val service =
            object : WorkspaceSession by api.service {
                override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
                    if (fixture.accountReads.get() != 0) rereadGate.hold()
                    return api.service.recoverySubscriptions()
                }

                override suspend fun activateModelAccount(accountId: String): Activation {
                    activationGate.hold()
                    return api.service.activateModelAccount(accountId)
                }
            }
        val m = settings(api, service = service, nowMillis = { testScheduler.currentTime })
        val confirmed = m.openAccounts().accounts.value
        fixture.activationStatus = 500
        m.activate(Acct.alternateAccount)
        activationGate.started.await()
        runStep { m.reopen(Dest.ModelAccounts) }
        assertFalse(rereadGate.started.isCompleted)
        activationGate.release.complete(Unit)
        val failed = m.await { it.actionFailures.isNotEmpty() }
        val notice = failed.actionFailures.single()
        assertEquals(Notice.ModelAccountSwitchFailed, notice.value)
        assertTrue(failed.switching.isEmpty())
        assertEquals(confirmed, failed.accounts.value)
        assertNull(failed.accounts.refreshFailure)
        rereadGate.started.await()
        advanceTimeBy(1)
        rereadGate.release.complete(Unit)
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
        runStep { m.reopen(Dest.ModelAccounts) }
        assertEquals(2, reads)
        fixture.activationStatus = 400
        m.activate(Acct.alternateAccount)
        val _ = m.await { it.actionFailures.isNotEmpty() }
        expectCurrent { assertEquals("plus", m.accts.value?.first()?.planType) }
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
            val nextBillingGate = SuspendGate()
            var packReads = 0
            var billingReads = 0
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun usagePackCredits(): UsagePackCreditsResponse {
                        if (++packReads == 3) {
                            nextPackStarted.complete(Unit)
                            nextBillingGate.release.await()
                        }
                        return api.service.usagePackCredits()
                    }

                    override suspend fun recoveryBilling(): WorkspaceBillingSummary {
                        when (++billingReads) {
                            2 -> releaseOldBilling.await()
                            3 -> {
                                nextBillingGate.hold()
                            }
                        }
                        return api.service.recoveryBilling()
                    }
                }
            val model = realtimeSettings(api, service, invalidations, admin = true)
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
            releaseOldBilling.signalAndAwait { nextBillingGate.started.await() }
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
            val m = realtimeSettings(api, service, invalidations, admin = true)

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
            val m = realtimeSettings(api, service, invalidations, admin = true)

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

    @Test
    fun returningFromAccountsReflectsDisconnectionOnAnotherDevice() = withSettingsSession { api ->
        SettingsApiFixture(api)
        val models = DefaultModelApiFixture(api)
        var disconnected = false
        val service =
            object : WorkspaceSession by api.service {
                override suspend fun recoverySubscriptions() =
                    if (disconnected) ModelAccountSubscriptions(emptyList())
                    else api.service.recoverySubscriptions()
            }
        val m = realtimeSettings(api, service, invalidations)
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
        val m = realtimeSettings(api, service, invalidations)

        m.defaultModel.foreground(true)
        m.defaultModel.showSettings(null)
        m.defaultModel.showConversation(true)
        val _ =
            m.defaultModel.state.first {
                it.options != null && it.record?.lastRefreshMillis != null
            }
        expectCurrent { assertEquals(1, modelReads) }
        assertEquals("gpt-test", m.defaultModel.state.value.selectedModel)

        catalog = updated
        runStep { invalidations.emit(WorkspaceSettingsRealtimeInvalidation(runModels = true)) }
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
            val defaults = realtimeSettings(api, service, notices).defaultModel
            defaults.foreground(true)
            defaults.showSettings(null)
            defaults.showConversation(true)
            assertEquals("gpt-test", defaults.state.first { it.options != null }.selectedModel)
            notices.emit(WorkspaceSettingsRealtimeInvalidation(defaultModel = true))
            expectCurrent { assertEquals(2, reads) }

            defaults.showConversation(false)
            runStep { defaults.showSettings(Dest.CreditBalance) }
            assertEquals(2, reads)
            defaults.showSettings(null)
            runStep { defaults.showConversation(true) }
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
            val read2Gate = SuspendGate()
            val read3Completed = gate()
            val read4Gate = SuspendGate()
            val read5Completed = gate()
            val activateGate = SuspendGate()
            val resetGate = SuspendGate()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
                        val read = ++accountReads
                        if (read == 2) {
                            read2Gate.hold()
                        } else if (read == 4) read4Gate.hold()
                        return api.service.recoverySubscriptions().also {
                            if (read == 3) read3Completed.complete(Unit)
                            if (read == 5) read5Completed.complete(Unit)
                        }
                    }

                    override suspend fun activateModelAccount(accountId: String): Activation {
                        activateGate.hold()
                        return api.service.activateModelAccount(accountId)
                    }

                    override suspend fun resetSubscription(
                        accountId: String,
                        idempotencyKey: String,
                    ): SubscriptionResetResult {
                        resetGate.hold()
                        return api.service.resetSubscription(accountId, idempotencyKey)
                    }
                }
            val m = realtimeSettings(api, service, invalidations)

            val _ = m.openAccounts()
            assertEquals(1, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            read2Gate.started.await()
            assertEquals(2, accountReads)

            m.activate(Acct.alternateAccount)
            activateGate.started.await()
            assertEquals(Acct.alternateAccount, m.ui.switching[ModelAccountProvider.ChatGPT])
            assertEquals(2, accountReads)

            activateGate.release.signalAndAwait { read3Completed.await() }
            val _ = m.await { it.switching.isEmpty() }
            assertEquals(3, accountReads)

            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            read4Gate.started.await()
            assertEquals(4, accountReads)

            m.reset(m.accts.value.orEmpty().single { it.id == Acct.primaryAccount })
            resetGate.started.await()
            assertEquals(setOf(Acct.primaryAccount), m.ui.resetting)
            assertEquals(4, accountReads)

            resetGate.release.signalAndAwait { read5Completed.await() }
            val afterReset = m.await { state ->
                state.resetting.isEmpty() &&
                    state.accounts.value
                        ?.firstOrNull { it.id == Acct.primaryAccount }
                        ?.subscriptionResetCredits == 1L
            }
            assertTrue(afterReset.actionFailures.isEmpty())
            assertEquals(5, accountReads)
        }

    private val billing = WorkspaceSettingsRealtimeInvalidation(billing = true)
    private val runModels = WorkspaceSettingsRealtimeInvalidation(runModels = true)

    private suspend fun TestScope.invalidate(
        flow: MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>,
        vararg events: WorkspaceSettingsRealtimeInvalidation,
    ) = runStep { for (event in events) flow.emit(event) }

    private fun ChatListApiFixture.withAccountReads(
        read: suspend () -> ModelAccountSubscriptions,
    ): WorkspaceSession =
        object : WorkspaceSession by service {
            override suspend fun recoverySubscriptions() = read()
        }

    @Test
    fun resetRejectsStaleClicksAfterAccountRefreshAndAcceptsMatchingUnnamedAccount() =
        withSettingsApi({ resetCreditsByAccount[Acct.primaryAccount] = 2L }) { api, fixture ->
            val original =
                api.service.recoverySubscriptions().subscriptions.single {
                    it.id == Acct.primaryAccount
                }
            val unnamed = original.copy(accountEmail = null)
            val workspace = unnamed.copy(workspaceName = "Personal")
            var accounts = listOf(original)
            val service = api.withAccountReads { ModelAccountSubscriptions(accounts) }
            val model = realtimeSettings(api, service, invalidations)
            showAndRun(model, Dest.ModelAccounts)

            suspend fun refresh(next: ModelAccountSubscription?) {
                accounts = listOfNotNull(next)
                invalidate(invalidations, billing)
                assertEquals(accounts, model.accts.value)
            }

            suspend fun rejectStaleClickAfter(next: ModelAccountSubscription?) {
                val reviewed = model.accts.value.orEmpty().single()
                refresh(next)
                // The model has published the refresh before the old dialog handles the click.
                runStep { model.reset(reviewed) }
                assertTrue(model.ui.resetting.isEmpty())
            }

            rejectStaleClickAfter(original.copy(accountEmail = "changed@example.test"))
            rejectStaleClickAfter(unnamed)
            rejectStaleClickAfter(workspace)
            val renamed = workspace.copy(workspaceName = "Work")
            rejectStaleClickAfter(renamed)
            rejectStaleClickAfter(renamed.copy(id = Acct.alternateAccount))
            rejectStaleClickAfter(null)
            refresh(original)
            rejectStaleClickAfter(original.copy(needsReconnect = true))
            assertTrue(fixture.resetRequests.isEmpty())

            refresh(unnamed)
            val reviewed = model.accts.value.orEmpty().single()
            fixture.resetCreditsByAccount[original.id] = 1L
            refresh(unnamed.copy(subscriptionResetCredits = 1L))
            model.reset(reviewed)
            // Leave before readback so the model's local debit must use the refreshed balance.
            model.visible(null)
            val settled = model.await { it.resetting.isEmpty() }
            assertTrue(settled.actionFailures.isEmpty())
            assertEquals(0L, settled.accounts.value.orEmpty().single().subscriptionResetCredits)
            assertEquals(listOf(original.id), fixture.resetRequests.map { it.first })
            assertEquals(0L, fixture.resetCreditsByAccount[original.id])
        }

    private suspend fun TestScope.assertCached(
        api: ChatListApiFixture,
        seed: ModelAccountSubscriptions,
        cache: WorkspaceSettingsCache,
        expected: List<ModelAccountSubscription>?,
    ) {
        val readGate = SuspendGate()
        val blockedService = api.withAccountReads {
            readGate.hold()
            seed
        }
        val reopenedStore = newStore()
        val reopened = settings(api, store = reopenedStore, cache = cache, service = blockedService)
        completeOnExit(readGate.release) {
            reopened.visible(Dest.ModelAccounts)
            readGate.started.await()
            assertEquals(expected, reopened.accts.value)
        }
        reopenedStore.clear()
    }

    @Test
    fun invalidationBurstCoalescesAcrossRetryBackoffAndPreservesOneFollowUpAfterRetryStarts() =
        withSettingsApi { api, _ ->
            val seed = api.service.recoverySubscriptions()
            val initialOrder = seed.subscriptions.map { it.id }

            fun accountsWithPlan(
                plan: String,
                reversed: Boolean = false,
            ): ModelAccountSubscriptions {
                val items = seed.subscriptions.map { it.copy(planType = plan) }
                return ModelAccountSubscriptions(if (reversed) items.reversed() else items)
            }

            suspend fun checkBurst(duringRetry: Boolean) {
                val cache = settingsCache()
                val store = newStore()
                val retry = SuspendGate()
                val followUp = SuspendGate()
                var reads = 0
                val service = api.withAccountReads {
                    when (++reads) {
                        1 -> seed
                        2 -> throw httpError(503)
                        3 -> {
                            retry.hold()
                            accountsWithPlan("plus", reversed = !duringRetry)
                        }
                        4 -> {
                            check(duringRetry) { "Unexpected follow-up after backoff" }
                            followUp.hold()
                            accountsWithPlan("team", reversed = true)
                        }
                        else -> error("Unexpected extra read #$reads")
                    }
                }
                val changes = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
                val model =
                    settings(
                        api,
                        store = store,
                        cache = cache,
                        service = service,
                        realtimeInvalidations = changes,
                    )
                val _ = model.openAccounts()
                expectCurrent { assertEquals(1, reads) }
                invalidate(changes, billing)
                assertEquals(2, reads)
                if (!duringRetry) {
                    assertFalse(retry.started.isCompleted)
                    assertNull(model.accts.refreshFailure)
                    invalidate(changes, billing, runModels, billing)
                    assertEquals(2, reads)
                }
                completeOnExit(retry.release, followUp.release) {
                    expectAfter(3_000L) { assertTrue(retry.started.isCompleted) }
                    assertEquals(3, reads)
                    if (duringRetry) {
                        invalidate(changes, billing, runModels, billing)
                        assertEquals(3, reads)
                    }
                    runStep { retry.release.complete(Unit) }
                    if (duringRetry) {
                        assertTrue(followUp.started.isCompleted)
                        assertEquals(4, reads)
                        assertTrue(checkNotNull(model.accts.value).all { it.planType == "plus" })
                        runStep { followUp.release.complete(Unit) }
                    }
                }
                advanceAndRun(3_000L)
                val expected = if (duringRetry) "team" else "plus"
                assertEquals(expected, if (duringRetry) 4 else 3, reads)
                val updated = checkNotNull(model.accts.value)
                assertEquals(initialOrder, updated.map { it.id })
                assertTrue(expected, updated.all { it.planType == expected })
                assertNull(model.accts.refreshFailure)
                assertAllFalse(model.accts.unavailable, model.accts.refreshing)
                store.clear()
                assertCached(api, seed, cache, updated)
            }

            checkBurst(duringRetry = false)
            checkBurst(duringRetry = true)
        }

    @Test
    fun deferredTemporaryFailureSuppressesIntermediateNoticeUntilQueuedRefreshSettles() =
        withSettingsApi { api, _ ->
            val seed = api.service.recoverySubscriptions()
            val recovered =
                ModelAccountSubscriptions(seed.subscriptions.map { it.copy(planType = "plus") })
            val firstFinalAttemptGate = SuspendGate()
            val recoveryFollowUpGate = SuspendGate()
            val secondFinalAttemptGate = SuspendGate()
            val failingFollowUpGate = SuspendGate()
            var reads = 0
            val service = api.withAccountReads {
                when (++reads) {
                    1 -> seed
                    2,
                    3 -> throw httpError(503)
                    4 -> {
                        firstFinalAttemptGate.hold()
                        throw httpError(503)
                    }
                    5 -> {
                        recoveryFollowUpGate.hold()
                        recovered
                    }
                    6,
                    7 -> throw httpError(503)
                    8 -> {
                        secondFinalAttemptGate.hold()
                        throw httpError(503)
                    }
                    9 -> {
                        failingFollowUpGate.hold()
                        throw httpError(503)
                    }
                    10,
                    11 -> throw httpError(503)
                    else -> error("Unexpected extra read #$reads")
                }
            }
            val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
            val m = realtimeSettings(api, service, invalidations)
            showAndRun(m, Dest.ModelAccounts)
            assertEquals(1, reads)

            val observedFailures = mutableListOf<Pair<Boolean, SettingsRefreshFailure?>>()

            fun hasFailure(): Boolean = observedFailures.any { (unavailable, notice) ->
                unavailable || notice != null
            }

            val collector =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    m.uiState.collect { state ->
                        observedFailures +=
                            state.accounts.unavailable to state.accounts.refreshFailure
                    }
                }
            try {
                // Three failed attempts followed by a queued recovery never expose a failure.
                completeOnExit(firstFinalAttemptGate.release, recoveryFollowUpGate.release) {
                    invalidate(invalidations, billing)
                    assertEquals(2, reads)
                    advanceAndRun(3_000L)
                    assertEquals(3, reads)
                    advanceAndRun(3_000L)
                    assertTrue(firstFinalAttemptGate.started.isCompleted)
                    assertEquals(4, reads)

                    invalidate(invalidations, billing, runModels)
                    runStep { firstFinalAttemptGate.release.complete(Unit) }
                    assertTrue(recoveryFollowUpGate.started.isCompleted)
                    assertEquals(5, reads)
                    assertFalse(hasFailure())
                    assertEquals(seed.subscriptions, m.accts.value)

                    runStep { recoveryFollowUpGate.release.complete(Unit) }
                }
                assertEquals(5, reads)
                assertTrue(checkNotNull(m.accts.value).all { it.planType == "plus" })
                assertFalse(hasFailure())

                // A queued follow-up that also exhausts retries surfaces failure once settled.
                observedFailures.clear()
                completeOnExit(secondFinalAttemptGate.release, failingFollowUpGate.release) {
                    invalidate(invalidations, runModels)
                    assertEquals(6, reads)
                    advanceAndRun(3_000L)
                    assertEquals(7, reads)
                    advanceAndRun(3_000L)
                    assertTrue(secondFinalAttemptGate.started.isCompleted)
                    assertEquals(8, reads)

                    invalidate(invalidations, billing)
                    runStep { secondFinalAttemptGate.release.complete(Unit) }
                    assertTrue(failingFollowUpGate.started.isCompleted)
                    assertEquals(9, reads)
                    assertFalse(hasFailure())

                    runStep { failingFollowUpGate.release.complete(Unit) }
                }
                expectAfter(3_000L) { assertEquals(10, reads) }
                assertNull(m.accts.refreshFailure)
                expectAfter(3_000L) { assertEquals(11, reads) }
                assertTrue(m.accts.unavailable)
                assertNotNull(m.accts.refreshFailure)
                assertAllFalse(m.accts.initialFailure, m.accts.refreshing)
                assertTrue(checkNotNull(m.accts.value).all { it.planType == "plus" })
            } finally {
                collector.cancel()
            }
        }

    @Test
    fun accessLossDuringAccountsRefreshStopsQueuedInvalidationsAndClearsCache() =
        withSettingsApi { api, _ ->
            val seed = api.service.recoverySubscriptions()

            suspend fun checkAccessLoss(status: Int) {
                val sessionLost = status == 401
                val cache = if (sessionLost) null else settingsCache()
                val store = newStore()
                val held = SuspendGate()
                var reads = 0
                val service = api.withAccountReads {
                    when (++reads) {
                        1 -> seed
                        2 -> {
                            held.hold()
                            throw httpError(status)
                        }
                        else -> error("Unexpected read #$reads after $status")
                    }
                }
                var isAuthorized = true
                var sessionFailure: Exception? = null
                val changes = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
                val model =
                    settings(
                        api,
                        store = store,
                        cache = cache,
                        service = service,
                        realtimeInvalidations = changes,
                        authorized = { isAuthorized },
                        onSessionFailure = {
                            if (!sessionLost) throw it
                            sessionFailure = it
                            isAuthorized = false
                        },
                    )
                if (sessionLost) showAndRun(model, Dest.ModelAccounts)
                else {
                    val _ = model.openAccounts()
                    runCurrent()
                }
                assertEquals(1, reads)
                completeOnExit(held.release) {
                    invalidate(changes, billing)
                    assertTrue(held.started.isCompleted)
                    assertEquals(2, reads)
                    if (sessionLost) invalidate(changes, runModels)
                    else invalidate(changes, billing, runModels)
                    runStep { held.release.complete(Unit) }
                }
                assertEquals("HTTP $status", 2, reads)
                assertNull(model.accts.refreshFailure)
                assertFalse(model.accts.refreshing)
                if (sessionLost) {
                    assertEquals(401, (sessionFailure as ApiFailure.Http).status)
                    assertNull(model.accts.initialReadStartedAt)
                } else {
                    assertNull(model.accts.value)
                    assertTrue(model.accts.initialFailure)
                    store.clear()
                    assertCached(api, seed, checkNotNull(cache), null)
                }
            }

            checkAccessLoss(403)
            checkAccessLoss(401)
        }
}

internal class WorkspaceSettingsResyncTest : WorkspaceSettingsModelTestFixture() {
    private val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()

    @Test
    fun resyncRecoversObservedSubscriptionsAndSwitchesAndLeavesHiddenPagesIdle() =
        withSettingsSession { api ->
            var emailReads = 0
            var optionReads = 0
            var labReads = 0
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription(): EmailSubscription {
                        if (++emailReads == 1) throw httpError(400)
                        return EmailSubscription(
                            true,
                            EmailSubscriptionApiFixture.emailAddress,
                            EmailDeliveryStatus.AVAILABLE,
                        )
                    }

                    override suspend fun featureSwitches(): EnabledFeatureSwitches {
                        if (++optionReads == 1) throw httpError(400)
                        return EnabledFeatureSwitches(listOf("_debug"))
                    }

                    override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog {
                        if (++labReads == 1) throw httpError(400)
                        return LabFeatureSwitchCatalog(emptyList())
                    }
                }
            val m = realtimeSettings(api, service, invalidations)
            val resync = WorkspaceSettingsRealtimeInvalidation(resync = true)
            runStep {
                m.showConversation(true)
                m.emailSubscription.visible(true)
            }
            assertTrue(m.uiState.value.conversationOptions.initialFailure)
            assertTrue(m.emailSubscription.state.value.read.initialFailure)
            runStep { invalidations.emit(resync) }
            assertEquals(true, m.uiState.value.conversationOptions.value?.debug)
            assertEquals(true, m.emailSubscription.state.value.checked)
            assertEquals(0, labReads)

            runStep {
                m.emailSubscription.visible(false)
                m.visible(Dest.FeatureSwitches)
                m.featureSwitches.show()
            }
            assertTrue(m.featureSwitches.state.value.catalog.initialFailure)
            runStep { invalidations.emit(resync) }
            assertNotNull(m.featureSwitches.state.value.catalog.value)
            assertEquals(false, m.uiState.value.conversationOptions.value?.debug)
            assertEachCount(2, emailReads, optionReads, labReads)
        }

    @Test
    fun resyncRefreshesOpenProactiveSettings() = withSettingsSession { api ->
        val fixture = api.installProactiveSettings()
        val m = realtimeSettings(api, api.service, invalidations)
        val proactive = checkNotNull(m.proactive)
        proactive.show()
        val morning = proactive.morningBrief.state
        val _ = morning.first { it.confirmed?.enabled == false }
        fixture.morningEnabled = true
        invalidations.emit(WorkspaceSettingsRealtimeInvalidation(resync = true))
        val _ = morning.first { it.confirmed?.enabled == true }
        assertEquals(2, fixture.reads.count { it == "morning-brief" })
    }
}
