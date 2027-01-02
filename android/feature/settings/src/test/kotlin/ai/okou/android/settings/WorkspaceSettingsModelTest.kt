@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.SettingsApiFixture.Companion as Acct
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.httpError
import ai.okou.android.settings.ModelAccountType as SubType
import ai.okou.android.settings.QuotaPeriod as Period
import ai.okou.android.settings.SettingsNotice as Notice
import ai.okou.android.state.SettingsDestination as Dest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

internal class WorkspaceSettingsModelTest : SettingsModelTestFixture() {
    private val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()

    private val WorkspaceSettingsModel.ui
        get() = uiState.value

    private val WorkspaceSettingsModel.accts
        get() = ui.accounts

    private suspend fun WorkspaceSettingsModel.await(p: (WorkspaceSettingsState) -> Boolean) =
        uiState.first(p)

    @Test
    fun failedRefreshRetainsConfirmedEmptyAccountsAndReportsOnlyForThisVisit() =
        withSettingsApi { api, _ ->
            var fail = false
            var pendingRead: CompletableDeferred<Unit>? = null
            val service =
                object : WorkspaceSettingsService by api.service {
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
    fun grokCodeSurvivesBrowserReturnButCannotFollowTheWorkspace() =
        withSettingsApi({ enabledFeatureSwitches = listOf("_grokSubscription") }) { api, fixture ->
            val start = "/api/model-providers/grok/device-auth/sessions"
            fixture.commands.interceptCommandPath(start) {
                """{"sessionToken":"session","expiresIn":120,"interval":5,"verificationCode":"TEST","browserUrl":"https://accounts.example/verify"}"""
                    .toJsonResponse()
            }
            val polls = java.util.concurrent.atomic.AtomicInteger()
            fixture.commands.interceptCommandPath("$start/complete") {
                polls.incrementAndGet()
                """{"status":"complete"}""".toJsonResponse()
            }
            val store = newStore()
            val model = settings(api, store = store)
            model.visible(Dest.ModelAccounts)
            model.await { it.canAdd(ModelAccountProvider.Grok) }
            model.accountAccess.connect(ModelAccountProvider.Grok, null)
            val waiting =
                model.accountAccess.prompt.first { it is AccountPrompt.Link && it.session != null }
            model.visible(Dest.ModelAccounts, foreground = false)
            advanceTimeBy(1_000)
            model.visible(Dest.ModelAccounts, foreground = true)
            assertSame(waiting, model.accountAccess.prompt.value)
            store.clear()
            val next = settings(api, identity = api.identity.copy(workspaceId = "other"))
            next.openAccounts()
            advanceTimeBy(120_000)
            assertNull(next.accountAccess.prompt.value)
            assertEquals(0, polls.get())
        }

    @Test
    fun grokSelectionAndCachedQuotaStayScopedToTheProvider() = withSettingsApi { api, fixture ->
        val monthly =
            """{"usedPercent":25,"remainingPercent":75,"resetAt":"2030-02-01T00:00:00Z","windowSeconds":null}"""
        fun account(id: String, active: Boolean, window: String) =
            """{"id":"$id","isActive":$active,"type":"grok","framework":"grok","accountLabel":"Member $id","planType":"SuperGrok","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-02-01T00:00:00Z","subscriptionUsage":{"fiveHour":null,"weekly":null,"monthly":$window},"subscriptionUsageCachedAt":"2026-02-01T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null}"""
        val codex =
            """{"id":"codex","isActive":true,"type":"codex-oauth-token","framework":"codex","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null}"""
        fixture.commands.interceptCommandPath("/api/me/model-providers") {
            """{"modelProviders":[$codex,${account("a",true,monthly)},${account("b",false,"null")}]}"""
                .toJsonResponse()
        }
        val cache = settingsCache()
        val store = newStore()
        val model = settings(api, store = store, cache = cache)
        val initial = model.openAccounts()
        val accounts = checkNotNull(initial.accounts.value)
        assertFalse(initial.canAdd(ModelAccountProvider.Grok))
        assertEquals("Member a", accounts[1].visibleName)
        assertEquals("SuperGrok", accounts[1].planType)
        val quota = accounts[1].quotas().single()
        assertEquals(Period.Month, quota.period)
        assertEquals(75.0, quota.remaining)
        assertEquals("2030-02-01T00:00:00Z", quota.resetAt.toString())
        assertTrue(accounts[2].quotas().isEmpty())
        assertNull(accounts[1].availableResetCredits())
        model.activate("b")
        val switched = model.await { it.accounts.value?.last()?.isActive == true }
        assertEquals(
            listOf("codex", "b"),
            switched.accounts.value.orEmpty().filter { it.isActive == true }.map { it.id },
        )
        assertEquals(listOf("b"), fixture.activations.toList())
        store.clear()
        assertCached(api, ModelAccountSubscriptions(emptyList()), cache, switched.accounts.value)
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
        runCurrent()
        assertEquals(0, fixture.accountReads.get())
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
        val expected = checkNotNull(confirmed.accounts.value)
        assertEquals(accounts.map { it.id }, expected.map { it.id })
        assertTrue(expected[1].isActive == true)
        assertTrue(confirmed.actionFailures.isEmpty())
        assertEquals(listOf(Acct.alternateAccount), fixture.activations)
        store.clear()
        assertEquals(expected, settings(api, cache = cache).openAccounts().accounts.value)
    }

    @Test
    fun aRefreshRequestedDuringSwitchRunsAfterTheSwitchSettles() = withSettingsApi { api, fixture ->
        val activationGate = SuspendGate()
        val rereadGate = SuspendGate()
        val service =
            object : WorkspaceSettingsService by api.service {
                override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
                    if (fixture.accountReads.get() != 0) rereadGate.hold()
                    return api.service.recoverySubscriptions()
                }

                override suspend fun activateModelAccount(accountId: String) {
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
            object : WorkspaceSettingsService by api.service {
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
    fun returningFromAccountsReflectsDisconnectionOnAnotherDevice() =
        withSettingsApi { api, settingsFixture ->
            val models = DefaultModelApiFixture(settingsFixture.commands)
            var disconnected = false
            val service =
                object : WorkspaceSettingsService by api.service {
                    override suspend fun recoverySubscriptions() =
                        if (disconnected) ModelAccountSubscriptions(emptyList())
                        else api.service.recoverySubscriptions()
                }
            val m = settings(api, service = service, realtimeInvalidations = invalidations)
            val defaults = m.defaultModel
            fun navigate(page: Dest?) {
                m.visible(page)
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
    fun conversationRealtimeInvalidationUsesSingleModelsRead() =
        withSettingsApi { api, settingsFixture ->
            // Waiting for HTTP inside runTest can advance virtual time to the next periodic sync.
            val fixture = DefaultModelApiFixture(settingsFixture.commands)
            var catalog = api.service.userModels()
            fixture.selectAutoElsewhere()
            val updated = api.service.userModels()
            var modelReads = 0
            val service =
                object : WorkspaceSettingsService by api.service {
                    override suspend fun userModels() = catalog.also { modelReads++ }
                }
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
            runStep { invalidations.emit(WorkspaceSettingsRealtimeInvalidation(runModels = true)) }
            assertEquals(2, modelReads)
            assertEquals("auto", m.defaultModel.state.value.selectedModel)
        }

    @Test
    fun returningToChatResumesAPreferenceReadCancelledByCreditBalance() =
        withSettingsApi { api, settingsFixture ->
            val fixture = DefaultModelApiFixture(settingsFixture.commands)
            val initial = api.service.userModels()
            fixture.selectAutoElsewhere()
            val updated = api.service.userModels()
            var reads = 0
            val service =
                object : WorkspaceSettingsService by api.service {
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
                object : WorkspaceSettingsService by api.service {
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

                    override suspend fun activateModelAccount(accountId: String) {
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
            val m = settings(api, service = service, realtimeInvalidations = invalidations)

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

            m.reset(m.reviewReset(Acct.primaryAccount))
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

    private fun SettingsTestApi.withAccountReads(
        read: suspend () -> ModelAccountSubscriptions,
    ): WorkspaceSettingsService =
        object : WorkspaceSettingsService by service {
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
            val model = settings(api, service = service, realtimeInvalidations = invalidations)
            showAndRun(model, Dest.ModelAccounts)

            suspend fun refresh(next: ModelAccountSubscription?) {
                accounts = listOfNotNull(next)
                invalidate(invalidations, billing)
                assertEquals(accounts, model.accts.value)
            }

            suspend fun rejectStaleClickAfter(next: ModelAccountSubscription?) {
                val reviewed = model.reviewReset(model.accts.value.orEmpty().single().id)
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
            val reviewed = model.reviewReset(unnamed.id)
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

    @Test
    fun restoredAccountCannotReuseAnOldResetConfirmation() =
        withSettingsApi({ resetCreditsByAccount[Acct.primaryAccount] = 2L }) { api, fixture ->
            val original =
                api.service.recoverySubscriptions().subscriptions.single {
                    it.id == Acct.primaryAccount
                }
            var accounts = listOf(original)
            var failure: Int? = null
            val service = api.withAccountReads {
                failure?.let { throw httpError(it) }
                ModelAccountSubscriptions(accounts)
            }
            val model = settings(api, service = service, realtimeInvalidations = invalidations)
            showAndRun(model, Dest.ModelAccounts)

            suspend fun refresh(next: ModelAccountSubscription?, status: Int? = null) {
                accounts = listOfNotNull(next)
                failure = status
                invalidate(invalidations, billing)
            }

            suspend fun rejectAfterRecovery(
                intermediate: ModelAccountSubscription?,
                status: Int? = null,
            ) {
                val reviewed = model.reviewReset(original.id)
                refresh(intermediate, status)
                assertNull(model.accountAccess.prompt.value)
                refresh(original)
                assertEquals(listOf(original), model.accts.value)
                runStep { model.reset(reviewed) }
                assertTrue(model.ui.resetting.isEmpty())
                assertTrue(fixture.resetRequests.isEmpty())
            }

            rejectAfterRecovery(original.copy(subscriptionResetCredits = 0L))
            rejectAfterRecovery(original.copy(accountEmail = "changed@example.test"))
            rejectAfterRecovery(null)
            rejectAfterRecovery(null, 403)

            val cancelled = model.reviewReset(original.id)
            assertTrue(model.accountAccess.dismissReset(cancelled))
            val fresh = model.reviewReset(original.id)
            refresh(original, 400)
            assertNotNull(model.accts.refreshFailure)
            refresh(original)
            assertFalse(model.accountAccess.dismissReset(cancelled))
            model.reset(cancelled)
            assertSame(fresh, model.accountAccess.prompt.value)
            model.reset(fresh)
            model.await { it.resetting.isEmpty() }
            runStep { model.reset(fresh) }
            assertTrue(model.ui.resetting.isEmpty())
            assertEquals(listOf(original.id), fixture.resetRequests.map { it.first })
        }

    private suspend fun TestScope.assertCached(
        api: SettingsTestApi,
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
                runCurrent()
                assertEquals(1, reads)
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
    fun queuedAccountInvalidationsSettleAtExhaustionAndALaterEventRecovers() =
        withSettingsApi { api, _ ->
            val seed = api.service.recoverySubscriptions()
            val recovered =
                ModelAccountSubscriptions(seed.subscriptions.map { it.copy(planType = "plus") })
            val last = SuspendGate()
            var reads = 0
            val service = api.withAccountReads {
                when (++reads) {
                    1 -> seed
                    2,
                    3 -> throw httpError(503)
                    4 -> {
                        last.hold()
                        throw httpError(503)
                    }
                    5 -> recovered
                    else -> error("Unexpected extra read #$reads")
                }
            }
            val m = settings(api, service = service, realtimeInvalidations = invalidations)
            showAndRun(m, Dest.ModelAccounts)

            completeOnExit(last.release) {
                invalidate(invalidations, billing)
                last.started.await()
                invalidate(invalidations, billing, runModels)
                assertNull(m.accts.refreshFailure)
            }
            runCurrent()
            assertEquals(4, reads)
            assertEquals(seed.subscriptions, m.accts.value)
            assertTrue(m.accts.unavailable)
            assertNotNull(m.accts.refreshFailure)
            assertAllFalse(m.accts.initialFailure, m.accts.refreshing)

            invalidate(invalidations, runModels)
            assertEquals(5, reads)
            assertEquals(recovered.subscriptions, m.accts.value)
            assertNull(m.accts.refreshFailure)
            assertAllFalse(m.accts.unavailable, m.accts.refreshing)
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

internal class WorkspaceSettingsResyncTest : SettingsModelTestFixture() {
    private val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()

    @Test
    fun resyncRecoversObservedSubscriptionsAndSwitchesAndLeavesHiddenPagesIdle() =
        withSettingsApi { api, _ ->
            var emailReads = 0
            var optionReads = 0
            var labReads = 0
            val service =
                object : WorkspaceSettingsService by api.service {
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
            val m = settings(api, service = service, realtimeInvalidations = invalidations)
            val resync = WorkspaceSettingsRealtimeInvalidation(resync = true)
            runStep {
                m.visible(null, conversationVisible = true)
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
    fun resyncRefreshesOpenProactiveSettings() = withSettingsApi { api, settingsFixture ->
        val fixture = settingsFixture.installProactiveSettings()
        val m = settings(api, realtimeInvalidations = invalidations)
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
