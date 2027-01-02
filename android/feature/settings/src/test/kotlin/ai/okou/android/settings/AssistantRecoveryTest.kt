package ai.okou.android.settings

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AssistantRecoveryTest {
    private val codex =
        ModelAccountSubscription(
            id = "codex",
            type = ModelAccountType.CODEX_OAUTH_TOKEN,
            framework = ModelAccountFramework.CODEX,
            createdAt = "2026-12-01T00:00:00Z",
            updatedAt = "2026-12-01T00:00:00Z",
            subscriptionResetCredits = 1,
            needsReconnect = false,
            lastRefreshErrorCode = null,
        )
    private val claude =
        codex.copy(
            id = "claude",
            type = ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN,
            framework = ModelAccountFramework.CLAUDE_CODE,
        )
    private val google = codex.copy(id = "google", type = ModelAccountType.ANTIGRAVITY)
    private val grok =
        codex.copy(
            id = "grok",
            type = ModelAccountType.GROK,
            framework = ModelAccountFramework.GROK,
        )
    private val shortReset = "2026-12-02T12:00:00.000+08:00"
    private val weekReset = "2026-12-08T00:00:00Z"
    private val opusReset = "2026-12-09T01:00:00Z"
    private val usage =
        SubscriptionUsage(
            fiveHour = SubscriptionQuotaWindow(null, 80.0, shortReset, 18000.0),
            weekly = SubscriptionQuotaWindow(100.0, null, weekReset, 604800.0),
            modelWindows =
                listOf(
                    SubscriptionModelWindow(null, 0.0, opusReset, null, "opus", "Opus"),
                ),
        )

    private fun catalog(
        provider: ModelProvider,
        availability: ModelAvailability? = null,
    ) =
        UserModelCatalog(
            DefaultModelPreference(null, null, emptyMap()),
            listOf(ModelCatalogItem("selected", "Selected", provider, "Selected", availability)),
        )

    private class Service(vararg accounts: ModelAccountSubscription) : AssistantRecoveryService {
        private val subscriptions = ModelAccountSubscriptions(accounts.toList())
        var reads = 0

        override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
            reads++
            return subscriptions
        }

        override suspend fun userModels(): UserModelCatalog = error("Unexpected catalog read")

        override suspend fun recoveryBilling(): WorkspaceBillingSummary =
            error("Unexpected billing read")

        override suspend fun resetSubscription(
            accountId: String,
            idempotencyKey: String,
        ): SubscriptionResetResult = error("Unexpected reset")
    }

    @Test
    fun automaticReplacementsAndPriorityHaveDifferentCatalogRules() {
        val catalog = catalog(ModelProvider.BUILT_IN)
        for (id in listOf(null, "auto", "okou-1.0")) {
            val model = catalog.recoveryModel(id)
            assertTrue(catalog.isRecoveryReplacement(id))
            assertEquals(id == "auto", model.supportsPriority)
            assertNull(model.provider)
        }
        val missing = catalog.recoveryModel("missing")
        assertFalse(catalog.isRecoveryReplacement("missing"))
        assertFalse(missing.supportsPriority)
        val builtIn = catalog.recoveryModel("selected")
        assertNull(builtIn.provider)
        assertTrue(catalog.isRecoveryReplacement("selected"))
        assertTrue(builtIn.supportsPriority)
    }

    @Test
    fun explicitReplacementsRejectReconnectAndPlanRestrictions() {
        for (availability in listOf(null) + ModelAvailability.entries) {
            val catalog = catalog(ModelProvider.CODEX, availability)
            val selected = catalog.recoveryModel("selected")
            assertEquals(ModelProvider.CODEX, selected.provider)
            assertTrue(selected.supportsPriority)
            assertEquals(
                availability == null || availability == ModelAvailability.AVAILABLE,
                catalog.isRecoveryReplacement("selected"),
            )
        }
    }

    @Test
    fun missingOrMismatchedPersonalProvidersNeverReadSubscriptions() = runTest {
        val service = Service(codex, claude)
        val catalog = catalog(ModelProvider.CODEX)
        val selected = catalog.recoveryModel("selected")
        val missing = catalog.recoveryModel("missing")
        val builtIn = catalog(ModelProvider.BUILT_IN).recoveryModel("selected")
        for (model in listOf(selected, missing, builtIn)) {
            assertNull(
                service.recoveryUsage(model, ModelProvider.CLAUDE, QuotaPeriod.Week, null).account,
            )
            assertNull(service.recoveryUsage(model, null, QuotaPeriod.Unknown, null).resetAccount)
        }
        assertEquals(0, service.reads)
    }

    @Test
    fun firstConnectedMatchingAccountWinsWhenActiveOrUnspecified() = runTest {
        for ((provider, account) in
            listOf(
                ModelProvider.CODEX to codex,
                ModelProvider.CLAUDE to claude,
                ModelProvider.ANTIGRAVITY to google,
                ModelProvider.GROK to grok,
            )) {
            val model = catalog(provider).recoveryModel("selected")
            val other = if (account == codex) claude else codex
            val active = account.copy(id = "active", isActive = true)
            val invalid =
                listOf(
                    other,
                    account.copy(type = ModelAccountType.OPENROUTER_CODEX),
                    account.copy(isActive = false),
                    account.copy(needsReconnect = true),
                )
            for (first in listOf(account, active)) {
                val service = Service(*invalid.toTypedArray(), first, active.copy(id = "later"))
                val result = service.recoveryUsage(model, provider, QuotaPeriod.Unknown, null)
                assertEquals(first, result.account)
                assertTrue(result.resetTimes.isEmpty())
                assertEquals(first.takeIf { provider == ModelProvider.CODEX }, result.resetAccount)
                assertEquals(1, service.reads)
            }
        }
    }

    @Test
    fun oauthAccountsMustMatchTheFrameworkWhileAntigravityUsesItsType() = runTest {
        val service =
            Service(
                codex.copy(framework = claude.framework),
                claude.copy(framework = codex.framework),
                google.copy(framework = claude.framework),
                grok.copy(framework = codex.framework),
            )
        for (provider in
            listOf(
                ModelProvider.CODEX,
                ModelProvider.CLAUDE,
                ModelProvider.ANTIGRAVITY,
                ModelProvider.GROK,
            )) {
            val model = catalog(provider).recoveryModel("selected")
            val result = service.recoveryUsage(model, provider, QuotaPeriod.Week, null)
            assertEquals(
                if (provider == ModelProvider.ANTIGRAVITY) google.id else null,
                result.account?.id,
            )
            assertNull(result.resetAccount)
        }
    }

    private suspend fun resolve(
        period: QuotaPeriod?,
        windows: SubscriptionUsage? = usage,
        family: String? = null,
        credits: Long? = 1,
    ) =
        Service(codex.copy(subscriptionUsage = windows, subscriptionResetCredits = credits))
            .recoveryUsage(
                catalog(ModelProvider.CODEX).recoveryModel("selected"),
                ModelProvider.CODEX,
                period,
                family,
            )

    @Test
    fun knownLimitsKeepTheExactWindowAndOriginalTimestamp() = runTest {
        assertEquals(listOf(shortReset), resolve(QuotaPeriod.Short).resetTimes)
        assertEquals(listOf(weekReset), resolve(QuotaPeriod.Week).resetTimes)
        assertTrue(resolve(null).resetTimes.isEmpty())
        assertTrue(resolve(QuotaPeriod.Week, null).resetTimes.isEmpty())
        val model = resolve(QuotaPeriod.ModelWeek, family = "Opus")
        assertEquals(listOf(opusReset), model.resetTimes)
        assertFalse(model.canResetAccount)
        assertNull(model.resetAccount)
        for (family in listOf(null, "sonnet")) {
            val unresolved = resolve(QuotaPeriod.ModelWeek, family = family)
            assertTrue(unresolved.resetTimes.isEmpty())
            assertNull(unresolved.resetAccount)
        }
    }

    @Test
    fun unknownLimitsOnlyUseExhaustedGeneralWindowsInOrder() = runTest {
        assertEquals(listOf(weekReset), resolve(QuotaPeriod.Unknown).resetTimes)
        val short = checkNotNull(usage.fiveHour).copy(remainingPercent = 0.0)
        val both = usage.copy(fiveHour = short)
        assertEquals(listOf(shortReset, weekReset), resolve(QuotaPeriod.Unknown, both).resetTimes)
        val missing = usage.copy(fiveHour = short.copy(resetAt = "invalid"), weekly = null)
        assertTrue(resolve(QuotaPeriod.Unknown, missing).resetTimes.isEmpty())
    }

    @Test
    fun aFreshResetNeedsPositiveCreditsButCheckingTheSameRequestDoesNot() = runTest {
        val available = resolve(QuotaPeriod.Unknown)
        assertEquals(codex.id, available.resetAccount?.id)
        for (credits in listOf(null, 0L, -1L)) {
            val limited = resolve(QuotaPeriod.Unknown, credits = credits)
            assertEquals(codex.id, limited.account?.id)
            assertTrue(limited.canResetAccount)
            assertNull(limited.resetAccount)
        }
    }
}
