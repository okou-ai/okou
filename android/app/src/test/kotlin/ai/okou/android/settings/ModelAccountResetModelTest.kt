package ai.okou.android.settings

import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.*
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.settings.QuotaPeriod as Period
import ai.okou.android.settings.SettingsNotice as Notice
import ai.okou.android.state.SettingsDestination
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ModelAccountResetModelTest : WorkspaceSettingsModelTestFixture() {
    private val primary = SettingsApiFixture.primaryAccount
    private val alternate = SettingsApiFixture.alternateAccount
    private val shortReset = "2026-12-14T15:00:00Z"
    private val weekReset = "2026-12-18T00:00:00Z"
    private val fableReset = "2026-12-19T12:00:00Z"
    private val sonnetReset = "2026-12-20T06:00:00Z"

    private fun WorkspaceSettingsState.account(id: String) =
        accounts.value.orEmpty().single { it.id == id }

    private fun WorkspaceSettingsModel.resetCurrentAccount(id: String) =
        reset(uiState.value.account(id))

    private fun WorkspaceSession.withRefreshFailure(shouldFail: () -> Boolean) =
        object : WorkspaceSession by this {
            override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
                if (shouldFail()) throw httpError(400)
                return this@withRefreshFailure.recoverySubscriptions()
            }
        }

    private suspend fun WorkspaceSettingsModel.awaitAndDismissNotice(
        expected: Notice,
        dismiss: Boolean = true,
    ): WorkspaceSettingsState {
        val state = uiState.first { it.resetting.isEmpty() && it.actionFailures.isNotEmpty() }
        val receipt = state.actionFailures.single()
        assertEquals(expected, receipt.value)
        if (dismiss) dismissActionFailure(receipt)
        return state
    }

    @Test
    fun resetsActiveAndStandbyCodexAccountsPersistsCacheAndRefreshesWithoutSuccessNotice() =
        withSettingsApi({
            resetCreditsByAccount[primary] = 2L
            resetCreditsByAccount[alternate] = 1L
            resetExpiryByAccount[primary] = "2030-12-12T20:00:00Z"
            resetExpiryByAccount[alternate] = "2030-12-10T10:00:00Z"
        }) { api, fixture ->
            val resetStarted = gate()
            val continueReset = gate()
            var holdFirstReset = true
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun resetSubscription(
                        accountId: String,
                        idempotencyKey: String,
                    ): SubscriptionResetResult {
                        if (holdFirstReset) {
                            holdFirstReset = false
                            resetStarted.complete(Unit)
                            continueReset.await()
                        }
                        return api.service.resetSubscription(accountId, idempotencyKey)
                    }
                }

            val cache = settingsCache()
            val store = newStore()
            val model = settings(api, store = store, cache = cache, service = service)
            model.openAccounts()

            // Reset inactive standby account without switching active account.
            model.resetCurrentAccount(alternate)
            model.resetCurrentAccount(alternate)
            resetStarted.await()
            assertEquals(setOf(alternate), model.uiState.value.resetting)
            continueReset.complete(Unit)

            val afterStandby =
                model.uiState.first { state ->
                    val standby = state.account(alternate)
                    state.resetting.isEmpty() &&
                        standby.subscriptionUsage?.weekly?.remainingPercent == 100.0
                }
            val standby = afterStandby.account(alternate)
            assertEquals(0L, standby.subscriptionResetCredits)
            assertNull(standby.subscriptionResetCreditsNextExpiresAt)
            assertFalse(standby.isActive == true)
            assertTrue(afterStandby.account(primary).isActive == true)
            assertTrue(afterStandby.actionFailures.isEmpty())
            assertEquals(1, fixture.resetRequests.size)
            assertTrue(fixture.activations.isEmpty())

            // Reset active primary account as well (2 -> 1).
            model.resetCurrentAccount(primary)
            val afterPrimary =
                model.uiState.first { state ->
                    val acct = state.account(primary)
                    state.resetting.isEmpty() &&
                        acct.subscriptionResetCredits == 1L &&
                        acct.subscriptionUsage?.fiveHour?.remainingPercent == 100.0
                }
            assertTrue(afterPrimary.actionFailures.isEmpty())
            assertEquals(2, fixture.resetRequests.size)

            store.clear()
            val restored = settings(api, cache = cache).openAccounts()
            assertEquals(1L, restored.account(primary).subscriptionResetCredits)
            assertEquals(0L, restored.account(alternate).subscriptionResetCredits)
        }

    @Test
    fun failedRefreshAfterConfirmedResetReportsRefreshFailureNotResetFailure() =
        withSettingsApi({ resetCreditsByAccount[primary] = 2L }) { api, fixture ->
            var failRefresh = false
            val model = settings(api, service = api.service.withRefreshFailure { failRefresh })
            model.openAccounts()

            failRefresh = true
            model.resetCurrentAccount(primary)
            val settled =
                model.uiState.first { it.resetting.isEmpty() && it.accounts.refreshFailure != null }
            assertEquals(1L, settled.account(primary).subscriptionResetCredits)
            assertTrue(settled.actionFailures.isEmpty())

            // Next explicit reset uses a fresh idempotency key since the first settled.
            failRefresh = false
            model.resetCurrentAccount(primary)
            val second =
                model.uiState.first {
                    it.resetting.isEmpty() && it.account(primary).subscriptionResetCredits == 0L
                }
            assertTrue(second.actionFailures.isEmpty())
            assertEquals(2, fixture.resetRequests.size)
            assertNotEquals(fixture.resetRequests[0].second, fixture.resetRequests[1].second)
        }

    @Test
    fun uncertainResetFailureRetainsIdempotencyKeyAndRetryConvergesOnAlreadyRedeemed() =
        withSettingsApi({
            resetCreditsByAccount[primary] = 2L
            resetStatus = 500
            resetBeforeError = true
        }) { api, fixture ->
            var failRefresh = false
            val model = settings(api, service = api.service.withRefreshFailure { failRefresh })
            model.openAccounts()

            model.resetCurrentAccount(primary)
            val failed = model.awaitAndDismissNotice(Notice.ModelAccountResetFailed)
            assertEquals(2L, failed.account(primary).subscriptionResetCredits)
            assertEquals(1, fixture.accountReads.get())

            // Retrying reuses the exact same idempotencyKey and immediately reconciles the
            // spent credit on alreadyRedeemed even if the follow-up refresh fails.
            fixture.resetStatus = 200
            failRefresh = true
            model.resetCurrentAccount(primary)
            val reconciled =
                model.uiState.first { it.resetting.isEmpty() && it.accounts.refreshFailure != null }
            assertTrue(reconciled.actionFailures.isEmpty())
            assertEquals(1L, reconciled.account(primary).subscriptionResetCredits)
            assertEquals(2, fixture.resetRequests.size)
            assertEquals(fixture.resetRequests[0].second, fixture.resetRequests[1].second)
            failRefresh = false

            // If another uncertain failure actually consumes a credit and a subsequent refresh
            // observes the lower credit count, the next explicit reset gets a fresh key.
            fixture.resetCreditsByAccount[primary] = 2L
            model.reopen(SettingsDestination.ModelAccounts)
            model.uiState.first { it.account(primary).subscriptionResetCredits == 2L }
            fixture.resetStatus = 500
            fixture.resetBeforeError = true
            model.resetCurrentAccount(primary)
            model.awaitAndDismissNotice(Notice.ModelAccountResetFailed)

            fixture.resetStatus = 200
            model.reopen(SettingsDestination.ModelAccounts)
            model.uiState.first { it.account(primary).subscriptionResetCredits == 1L }

            model.resetCurrentAccount(primary)
            model.uiState.first {
                it.resetting.isEmpty() && it.account(primary).subscriptionResetCredits == 0L
            }
            assertEquals(4, fixture.resetRequests.size)
            assertNotEquals(fixture.resetRequests[2].second, fixture.resetRequests[3].second)
        }

    @Test
    fun retryAfterCreditIncreaseSpendsOneOfTheRefreshedCreditsAndCachesTheRest() =
        checkRetryAfterCreditIncrease(spentBeforeRefresh = false, expectedCredits = 2L)

    @Test
    fun replayAfterCreditIncreaseKeepsTheRefreshedCreditsAndExpiryInCache() =
        checkRetryAfterCreditIncrease(spentBeforeRefresh = true, expectedCredits = 3L)

    private fun checkRetryAfterCreditIncrease(spentBeforeRefresh: Boolean, expectedCredits: Long) =
        withSettingsApi({
            resetCreditsByAccount[primary] = 1L
            resetStatus = 500
            resetBeforeError = spentBeforeRefresh
        }) { api, fixture ->
            val cache = settingsCache()
            val store = newStore()
            var failRefresh = false
            val service = api.service.withRefreshFailure { failRefresh }
            val model = settings(api, store = store, cache = cache, service = service)
            model.openAccounts()
            model.resetCurrentAccount(primary)
            model.awaitAndDismissNotice(Notice.ModelAccountResetFailed)
            assertEquals(if (spentBeforeRefresh) 0L else 1L, fixture.resetCreditsByAccount[primary])

            val expiry = "2030-12-12T20:00:00Z"
            fixture.resetCreditsByAccount[primary] = 3L
            fixture.resetExpiryByAccount[primary] = expiry
            model.reopen(SettingsDestination.ModelAccounts)
            model.uiState.first { it.account(primary).subscriptionResetCredits == 3L }

            fixture.resetStatus = 200
            failRefresh = true
            model.resetCurrentAccount(primary)
            val settled =
                model.uiState.first { it.resetting.isEmpty() && it.accounts.refreshFailure != null }
            assertEquals(2, fixture.resetRequests.size)
            assertEquals(fixture.resetRequests[0], fixture.resetRequests[1])
            assertEquals(expectedCredits, fixture.resetCreditsByAccount[primary])
            assertEquals(expectedCredits, settled.account(primary).availableResetCredits())
            assertEquals(expiry, settled.account(primary).subscriptionResetCreditsNextExpiresAt)

            store.clear()
            val restored = settings(api, cache = cache, service = service)
            val cached = restored.openAccounts().account(primary)
            assertEquals(expectedCredits, cached.availableResetCredits())
            assertEquals(expiry, cached.subscriptionResetCreditsNextExpiresAt)

            fixture.resetCreditsByAccount[primary] = 1L
            failRefresh = false
            restored.reopen(SettingsDestination.ModelAccounts)
            restored.uiState.first { it.account(primary).subscriptionResetCredits == 1L }
        }

    @Test
    fun replayReconcilesACreditSpentByAnUncertainRetryAfterReplenishment() =
        withSettingsApi({ resetCreditsByAccount[primary] = 1L }) { api, fixture ->
            var failRefresh = false
            val model = settings(api, service = api.service.withRefreshFailure { failRefresh })
            model.spendReplenishedCreditBeforeError(fixture)

            failRefresh = true
            model.resetCurrentAccount(primary)
            val settled =
                model.uiState.first { it.resetting.isEmpty() && it.accounts.refreshFailure != null }
            assertEquals(3, fixture.resetRequests.size)
            assertEquals(fixture.resetRequests[1], fixture.resetRequests[2])
            assertEquals(2L, fixture.resetCreditsByAccount[primary])
            assertEquals(2L, settled.account(primary).availableResetCredits())
        }

    @Test
    fun readObservingTheSpendFromAnUncertainRetryRetiresItsKey() =
        withSettingsApi({ resetCreditsByAccount[primary] = 1L }) { api, fixture ->
            val model = settings(api)
            model.spendReplenishedCreditBeforeError(fixture)

            model.reopen(SettingsDestination.ModelAccounts)
            model.uiState.first { it.account(primary).subscriptionResetCredits == 2L }
            model.resetCurrentAccount(primary)
            model.uiState.first { it.resetting.isEmpty() }
            assertEquals(3, fixture.resetRequests.size)
            assertNotEquals(fixture.resetRequests[1].second, fixture.resetRequests[2].second)
            assertEquals(1L, fixture.resetCreditsByAccount[primary])
        }

    private suspend fun WorkspaceSettingsModel.spendReplenishedCreditBeforeError(
        fixture: SettingsApiFixture,
    ) {
        openAccounts()
        fixture.resetStatus = 500
        resetCurrentAccount(primary)
        awaitAndDismissNotice(Notice.ModelAccountResetFailed)
        assertEquals(1L, fixture.resetCreditsByAccount[primary])

        fixture.resetCreditsByAccount[primary] = 3L
        reopen(SettingsDestination.ModelAccounts)
        uiState.first { it.account(primary).subscriptionResetCredits == 3L }
        fixture.resetBeforeError = true
        resetCurrentAccount(primary)
        awaitAndDismissNotice(Notice.ModelAccountResetFailed)
        assertEquals(fixture.resetRequests[0], fixture.resetRequests[1])
        assertEquals(2L, fixture.resetCreditsByAccount[primary])
        fixture.resetStatus = 200
    }

    @Test
    fun nothingToResetAndNoCreditOutcomesShowExpectedNoticesAndUpdateCache() =
        withSettingsApi({
            resetCreditsByAccount[primary] = 2L
            resetExpiryByAccount[primary] = "2030-12-12T20:00:00Z"
        }) { api, fixture ->
            val model = settings(api)
            model.openAccounts()

            fixture.resetOutcome = "nothingToReset"
            model.resetCurrentAccount(primary)
            val nothing = model.awaitAndDismissNotice(Notice.ModelAccountResetNothingToReset)
            assertEquals(2L, nothing.account(primary).subscriptionResetCredits)

            fixture.resetOutcome = "noCredit"
            fixture.resetCreditsByAccount[primary] = 0L
            fixture.resetExpiryByAccount.remove(primary)
            model.resetCurrentAccount(primary)
            val noCredit =
                model.awaitAndDismissNotice(Notice.ModelAccountResetNoCredit, dismiss = false)
            val updated = noCredit.account(primary)
            assertEquals(0L, updated.subscriptionResetCredits)
            assertNull(updated.subscriptionResetCreditsNextExpiresAt)
            assertNotEquals(fixture.resetRequests[0].second, fixture.resetRequests[1].second)
        }

    @Test
    fun notFoundClearsIdempotencyKeyAndUnauthorizedNotifiesSessionFailure() =
        withSettingsApi({ resetCreditsByAccount[primary] = 2L }) { api, fixture ->
            var sessionFailure: Exception? = null
            val model = settings(api, onSessionFailure = { sessionFailure = it })
            model.openAccounts()

            fixture.resetStatus = 404
            model.resetCurrentAccount(primary)
            model.awaitAndDismissNotice(Notice.ModelAccountResetFailed)

            // A later attempt gets a fresh key because 404 cleared the unsettled key.
            fixture.resetStatus = 200
            model.resetCurrentAccount(primary)
            model.uiState.first {
                it.resetting.isEmpty() && it.account(primary).subscriptionResetCredits == 1L
            }
            assertEquals(2, fixture.resetRequests.size)
            assertNotEquals(fixture.resetRequests[0].second, fixture.resetRequests[1].second)

            fixture.resetStatus = 401
            model.resetCurrentAccount(primary)
            model.uiState.first { it.resetting.isEmpty() && sessionFailure != null }
            assertEquals(401, (sessionFailure as ApiFailure.Http).status)
        }

    @Test
    fun resetDefersConcurrentRefreshAndIgnoresIneligibleAccountsAndPastExpiry() =
        withSettingsApi({
            googleAiLinked = true
            resetCreditsByAccount[primary] = 2L
            resetCreditsByAccount[alternate] = 0L
        }) { api, fixture ->
            val resetStarted = gate()
            val continueReset = gate()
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

                    override suspend fun resetSubscription(
                        accountId: String,
                        idempotencyKey: String,
                    ): SubscriptionResetResult {
                        resetStarted.complete(Unit)
                        continueReset.await()
                        return api.service.resetSubscription(accountId, idempotencyKey)
                    }
                }

            val model = settings(api, service = service, nowMillis = { testScheduler.currentTime })
            model.openAccounts()

            // Ineligible accounts are ignored without issuing reset requests.
            model.resetCurrentAccount(alternate) // 0 credits
            model.resetCurrentAccount(SettingsApiFixture.claudeAccount) // unsupported provider
            model.resetCurrentAccount(
                SettingsApiFixture.primaryGoogleAiAccount,
            ) // unsupported provider
            runCurrent()
            assertTrue(fixture.resetRequests.isEmpty())

            // Refresh triggered while reset is in flight waits until reset settles.
            model.resetCurrentAccount(primary)
            resetStarted.await()
            model.reopen(SettingsDestination.ModelAccounts)
            runCurrent()
            assertFalse(rereadStarted.isCompleted)

            continueReset.complete(Unit)
            rereadStarted.await()
            advanceTimeBy(1)
            continueRead.complete(Unit)
            model.uiState.first { state ->
                val acct = state.account(primary)
                state.resetting.isEmpty() &&
                    acct.subscriptionUsage?.fiveHour?.remainingPercent == 100.0
            }
            assertEquals(1, fixture.resetRequests.size)

            // Pure helper checks for expiry filtering and eligibility.
            val now = 1_700_000_000_000L
            val base = resetAccount("2023-11-15T00:00:00Z")
            assertEquals(1L, base.availableResetCredits())
            assertNotNull(base.resetCreditExpiresAt(now))
            assertNull(
                base
                    .copy(subscriptionResetCreditsNextExpiresAt = "2023-11-14T22:13:20Z")
                    .resetCreditExpiresAt(now),
            )
            assertNull(
                base
                    .copy(subscriptionResetCreditsNextExpiresAt = "not-an-instant")
                    .resetCreditExpiresAt(now),
            )
            assertNull(base.copy(needsReconnect = true).availableResetCredits())
            assertNull(base.copy(subscriptionResetSupported = false).availableResetCredits())
            assertNull(base.copy(subscriptionResetCredits = 0L).availableResetCredits())
            assertNull(base.copy(subscriptionResetCredits = null).availableResetCredits())
        }

    private fun resetAccount(expiresAt: String) =
        ModelAccountSubscription(
            id = "acct",
            isActive = true,
            type = ModelAccountType.CODEX_OAUTH_TOKEN,
            framework = ModelAccountFramework.CODEX,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            needsReconnect = false,
            lastRefreshErrorCode = null,
            subscriptionResetSupported = true,
            subscriptionResetCredits = 1L,
            subscriptionResetCreditsNextExpiresAt = expiresAt,
        )

    @Test
    fun resetCreditExpiringSoonUses24HourDurationThreshold() {
        val now = 1_700_000_000_000L // 2023-11-14T22:13:20Z
        val nowInstant = Instant.fromEpochMilliseconds(now)
        assertFalse((nowInstant - 1.milliseconds).isResetCreditExpiringSoon(now))
        assertFalse(nowInstant.isResetCreditExpiringSoon(now))
        assertTrue((nowInstant + 1.milliseconds).isResetCreditExpiringSoon(now))
        // Cross-midnight UTC (22:13:20Z -> 00:00:00Z next day) is within 24 hours.
        assertTrue(Instant.parse("2023-11-15T00:00:00Z").isResetCreditExpiringSoon(now))
        assertTrue((nowInstant + 24.hours).isResetCreditExpiringSoon(now))
        assertFalse((nowInstant + 24.hours + 1.milliseconds).isResetCreditExpiringSoon(now))
        assertFalse(Instant.DISTANT_PAST.isResetCreditExpiringSoon(now))
        assertFalse(Instant.DISTANT_FUTURE.isResetCreditExpiringSoon(now))
    }

    @Test
    fun resetClockDeadlinesIncludeWarningAndCreditExpiryOnlyWhenResetEligible() {
        val creditExpiry = Instant.parse("2026-12-20T12:00:00Z")
        val warningBoundary = creditExpiry - 24.hours
        val base = resetAccount(creditExpiry.toString())
        assertEquals(listOf(warningBoundary, creditExpiry), base.resetClockDeadlines())

        val withEarlierQuota =
            base.copy(
                subscriptionUsage =
                    SubscriptionUsage(
                        fiveHour = SubscriptionQuotaWindow(null, 80.0, shortReset, 18_000.0),
                        weekly = null,
                    ),
            )
        assertEquals(
            listOf(Instant.parse(shortReset), warningBoundary, creditExpiry),
            withEarlierQuota.resetClockDeadlines(),
        )

        assertTrue(base.copy(subscriptionResetCredits = 0L).resetClockDeadlines().isEmpty())
        assertTrue(base.copy(subscriptionResetSupported = false).resetClockDeadlines().isEmpty())
        assertTrue(base.copy(needsReconnect = true).resetClockDeadlines().isEmpty())
        val missingExpiry = base.copy(subscriptionResetCreditsNextExpiresAt = null)
        val invalidExpiry = base.copy(subscriptionResetCreditsNextExpiresAt = "not-an-instant")
        assertTrue(missingExpiry.resetClockDeadlines().isEmpty())
        assertTrue(invalidExpiry.resetClockDeadlines().isEmpty())
    }

    @Test
    fun modelWindowsAppearAfterOverallWindowsWithRemainingAndResetAt() {
        val quotas =
            claudeQuotas(
                fiveHour = 80.0,
                weekly = 60.0,
                modelWindow("Fable", remaining = 45.0, resetAt = fableReset),
                modelWindow("Sonnet", used = 30.0, resetAt = sonnetReset),
            )

        val expected =
            listOf(
                expectedQuota(Period.Short, 80.0, shortReset, 18_000.0),
                expectedQuota(Period.Week, 60.0, weekReset),
                expectedQuota(Period.ModelWeek, 45.0, fableReset, modelLabel = "Fable"),
                expectedQuota(Period.ModelWeek, 70.0, sonnetReset, modelLabel = "Sonnet"),
            )
        assertEquals(expected, quotas)
    }

    @Test
    fun exhaustedWeeklyClampsFiveHourAndModelWindowsToZero() {
        val quotas =
            claudeQuotas(
                fiveHour = 75.0,
                weekly = 0.0,
                modelWindow("Fable", remaining = 55.0, resetAt = fableReset),
                modelWindow("Opus"),
            )

        val expected = listOf(Period.Short, Period.Week, Period.ModelWeek, Period.ModelWeek)
        assertEquals(expected, quotas.map { it.period })
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), quotas.map { it.remaining })
        assertEquals(Instant.parse(fableReset), quotas[2].resetAt)
        assertNull(quotas[3].resetAt)
    }

    @Test
    fun exhaustedModelWindowDoesNotClampOverallFiveHourOrWeekly() {
        val quotas =
            claudeQuotas(
                fiveHour = 80.0,
                weekly = 60.0,
                modelWindow("Fable", remaining = 0.0, resetAt = fableReset),
                modelWindow("Sonnet", remaining = 40.0, resetAt = sonnetReset),
            )

        assertEquals(listOf(80.0, 60.0, 0.0, 40.0), quotas.map { it.remaining })
    }

    @Test
    fun modelWindowPreservesOwnResetAtAndCoercesInvalidPercentages() {
        val models =
            claudeQuotas(
                    weekly = 50.0,
                    models =
                        arrayOf(
                            modelWindow("Fable", remaining = 120.0, resetAt = "unavailable"),
                            modelWindow("Sonnet", remaining = -5.0),
                            modelWindow("Opus", used = Double.NaN, resetAt = sonnetReset),
                        ),
                )
                .drop(1)

        assertEquals(listOf(100.0, 0.0, null), models.map { it.remaining })
        assertEquals(listOf(null, null, Instant.parse(sonnetReset)), models.map { it.resetAt })
    }

    @Test
    fun blankLabelsAndEmptyModelWindowsAreSkippedWhenWeeklyIsNotExhausted() {
        val quotas =
            claudeQuotas(
                fiveHour = 80.0,
                weekly = 50.0,
                modelWindow("   ", remaining = 40.0, key = "blank"),
                modelWindow("Empty"),
                modelWindow("  Fable  ", remaining = 65.0, resetAt = fableReset, key = " fable "),
            )

        assertEquals(listOf(Period.Short, Period.Week, Period.ModelWeek), quotas.map { it.period })
        assertEquals("Fable", quotas[2].modelLabel)
        assertEquals(65.0, quotas[2].remaining)
    }

    @Test
    fun modelWindowsOnlyAccountDoesNotFallBackToLegacyResetAt() {
        val models = arrayOf(modelWindow("Fable", remaining = 45.0, resetAt = fableReset))
        val quota =
            claudeQuotas(models = models, resetPeriod = "weekly", nextResetAt = weekReset).single()

        assertEquals(Period.ModelWeek, quota.period)
        assertEquals("Fable", quota.modelLabel)
        assertEquals(45.0, quota.remaining)
        assertEquals(Instant.parse(fableReset), quota.resetAt)
    }

    @Test
    fun fixtureDeserializesModelWindowsWhileOmittedAccountsStayUnchanged() =
        withSettingsApi({
            resetRemainingWeekByAccount[SettingsApiFixture.claudeAccount] = 55
            modelWindowsByAccount[SettingsApiFixture.claudeAccount] =
                listOf(
                    SettingsApiFixture.ModelWindowFixture(
                        key = "fable",
                        label = "Fable",
                        remainingPercent = 35,
                        usedPercent = 65,
                        resetAt = Instant.parse(fableReset),
                    ),
                )
        }) { api, _ ->
            val subscriptions = api.service.recoverySubscriptions().subscriptions
            val claude = subscriptions.single { it.id == SettingsApiFixture.claudeAccount }
            val codex = subscriptions.single { it.id == primary }

            val expected = listOf(Period.Short, Period.Week, Period.ModelWeek)
            assertEquals(expected, claude.quotas().map { it.period })
            assertEquals("Fable", claude.quotas()[2].modelLabel)
            assertEquals(35.0, claude.quotas()[2].remaining)
            assertEquals(Instant.parse(fableReset), claude.quotas()[2].resetAt)

            assertNull(codex.subscriptionUsage?.modelWindows)
            assertEquals(listOf(Period.Short, Period.Week), codex.quotas().map { it.period })
        }

    @Test
    fun parsedSubscriptionUsageMatchesModelWindowsRejectsInvalidTimesAndPreservesRawExhaustion() {
        val account =
            claudeAccount(
                fiveHour = 80.0,
                weekly = 0.0,
                modelWindow("Sonnet", remaining = 40.0, resetAt = sonnetReset, key = " sonnet "),
                modelWindow("Opus", remaining = 0.0, resetAt = fableReset, key = "OPUS"),
                modelWindow("Haiku", remaining = 0.0, resetAt = sonnetReset, key = "claude-haiku"),
                modelWindow("Invalid", remaining = 0.0, resetAt = "unavailable", key = "invalid"),
                modelWindow("   ", remaining = 0.0, resetAt = fableReset, key = "blank"),
            )
        val parsed = checkNotNull(account.parsedSubscriptionUsage())

        val fiveHour = checkNotNull(parsed.fiveHour)
        assertFalse(fiveHour.isExhausted)
        assertEquals(shortReset, fiveHour.rawResetAt)
        val weekly = checkNotNull(parsed.weekly)
        assertTrue(weekly.isExhausted)
        assertEquals(weekReset, weekly.rawResetAt)
        assertEquals(fableReset, parsed.modelWindow("opus")?.rawResetAt)
        assertEquals(Instant.parse(fableReset), parsed.modelWindow("opus")?.resetAt)
        assertEquals(sonnetReset, parsed.modelWindow("sonnet")?.rawResetAt)
        assertEquals(sonnetReset, parsed.modelWindow("haiku")?.rawResetAt)
        assertNull(parsed.modelWindow("invalid")?.rawResetAt)
        assertNull(parsed.modelWindow("invalid")?.resetAt)
        assertNull(parsed.modelWindow("blank"))
        assertNull(parsed.modelWindow("missing"))
        assertNull(parsed.modelWindow("   "))

        val duplicate =
            claudeAccount(
                    models =
                        arrayOf(
                            modelWindow("Opus", remaining = 0.0, resetAt = fableReset),
                            modelWindow("Opus", remaining = 0.0, resetAt = sonnetReset),
                        ),
                )
                .parsedSubscriptionUsage()
        assertNull(checkNotNull(duplicate).modelWindow("opus"))
    }

    private fun claudeQuotas(
        fiveHour: Double? = null,
        weekly: Double? = null,
        vararg models: SubscriptionModelWindow,
        resetPeriod: String? = null,
        nextResetAt: String? = null,
    ): List<ModelAccountQuota> =
        claudeAccount(
                fiveHour = fiveHour,
                weekly = weekly,
                models = models,
                resetPeriod = resetPeriod,
                nextResetAt = nextResetAt,
            )
            .quotas()

    private fun claudeAccount(
        fiveHour: Double? = null,
        weekly: Double? = null,
        vararg models: SubscriptionModelWindow,
        resetPeriod: String? = null,
        nextResetAt: String? = null,
    ): ModelAccountSubscription =
        ModelAccountSubscription(
            id = "claude-1",
            isActive = true,
            type = ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN,
            framework = ModelAccountFramework.CLAUDE_CODE,
            createdAt = "2026-12-01T00:00:00Z",
            updatedAt = "2026-12-01T00:00:00Z",
            accountEmail = "claude@example.test",
            planType = "max",
            subscriptionResetPeriod = resetPeriod,
            subscriptionNextResetAt = nextResetAt,
            subscriptionUsage =
                SubscriptionUsage(
                    fiveHour =
                        fiveHour?.let {
                            SubscriptionQuotaWindow(
                                usedPercent = null,
                                remainingPercent = it,
                                resetAt = shortReset,
                                windowSeconds = 18_000.0,
                            )
                        },
                    weekly =
                        weekly?.let {
                            SubscriptionQuotaWindow(
                                usedPercent = null,
                                remainingPercent = it,
                                resetAt = weekReset,
                                windowSeconds = 604_800.0,
                            )
                        },
                    modelWindows = models.toList(),
                ),
            needsReconnect = false,
            lastRefreshErrorCode = null,
        )

    private fun modelWindow(
        label: String,
        remaining: Double? = null,
        used: Double? = null,
        resetAt: String? = null,
        key: String = label.lowercase(),
    ) =
        SubscriptionModelWindow(
            usedPercent = used,
            remainingPercent = remaining,
            resetAt = resetAt,
            windowSeconds = 604_800.0,
            key = key,
            label = label,
        )

    private fun expectedQuota(
        period: Period,
        remaining: Double,
        resetAt: String,
        windowSeconds: Double = 604_800.0,
        modelLabel: String? = null,
    ) = ModelAccountQuota(period, remaining, Instant.parse(resetAt), windowSeconds, modelLabel)
}
