package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsage
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelAccountQuotaTest {
    private val shortReset = "2026-12-14T15:00:00Z"
    private val weekReset = "2026-12-18T00:00:00Z"
    private val fableReset = "2026-12-19T12:00:00Z"
    private val sonnetReset = "2026-12-20T06:00:00Z"

    @Test
    fun modelWindowsAppearAfterOverallWindowsWithRemainingAndResetAt() {
        val quotas =
            claudeQuotas(
                fiveHour = 80.0,
                weekly = 60.0,
                modelWindow("Fable", remaining = 45.0, resetAt = fableReset),
                modelWindow("Sonnet", used = 30.0, resetAt = sonnetReset),
            )

        assertEquals(
            listOf(
                expectedQuota(QuotaPeriod.Short, 80.0, shortReset, 18_000.0),
                expectedQuota(QuotaPeriod.Week, 60.0, weekReset),
                expectedQuota(QuotaPeriod.ModelWeek, 45.0, fableReset, modelLabel = "Fable"),
                expectedQuota(QuotaPeriod.ModelWeek, 70.0, sonnetReset, modelLabel = "Sonnet"),
            ),
            quotas,
        )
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

        assertEquals(
            listOf(
                QuotaPeriod.Short,
                QuotaPeriod.Week,
                QuotaPeriod.ModelWeek,
                QuotaPeriod.ModelWeek,
            ),
            quotas.map { it.period },
        )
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

        assertEquals(
            listOf(QuotaPeriod.Short, QuotaPeriod.Week, QuotaPeriod.ModelWeek),
            quotas.map { it.period },
        )
        assertEquals("Fable", quotas[2].modelLabel)
        assertEquals(65.0, quotas[2].remaining)
    }

    @Test
    fun modelWindowsOnlyAccountDoesNotFallBackToLegacyResetAt() {
        val quota =
            claudeQuotas(
                    models = arrayOf(modelWindow("Fable", remaining = 45.0, resetAt = fableReset)),
                    resetPeriod = "weekly",
                    nextResetAt = weekReset,
                )
                .single()

        assertEquals(QuotaPeriod.ModelWeek, quota.period)
        assertEquals("Fable", quota.modelLabel)
        assertEquals(45.0, quota.remaining)
        assertEquals(Instant.parse(fableReset), quota.resetAt)
    }

    @Test
    fun fixtureDeserializesModelWindowsWhileOmittedAccountsStayUnchanged() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            fixture.resetRemainingWeekByAccount[SettingsApiFixture.claudeAccount] = 55
            fixture.modelWindowsByAccount[SettingsApiFixture.claudeAccount] =
                listOf(
                    SettingsApiFixture.ModelWindowFixture(
                        key = "fable",
                        label = "Fable",
                        remainingPercent = 35,
                        usedPercent = 65,
                        resetAt = Instant.parse(fableReset),
                    ),
                )

            val subscriptions = api.service.recoverySubscriptions().subscriptions
            val claude = subscriptions.single { it.id == SettingsApiFixture.claudeAccount }
            val codex = subscriptions.single { it.id == SettingsApiFixture.primaryAccount }

            assertEquals(
                listOf(QuotaPeriod.Short, QuotaPeriod.Week, QuotaPeriod.ModelWeek),
                claude.quotas().map { it.period },
            )
            assertEquals("Fable", claude.quotas()[2].modelLabel)
            assertEquals(35.0, claude.quotas()[2].remaining)
            assertEquals(Instant.parse(fableReset), claude.quotas()[2].resetAt)

            assertNull(codex.subscriptionUsage?.modelWindows)
            assertEquals(
                listOf(QuotaPeriod.Short, QuotaPeriod.Week),
                codex.quotas().map { it.period },
            )
        }
    }

    private fun claudeQuotas(
        fiveHour: Double? = null,
        weekly: Double? = null,
        vararg models: RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem,
        resetPeriod: String? = null,
        nextResetAt: String? = null,
    ): List<ModelAccountQuota> =
        RecoverySubscriptionsSubscriptionsItem(
                id = "claude-1",
                isActive = true,
                type = RecoverySubscriptionsSubscriptionsItemType.CLAUDE_CODE_OAUTH_TOKEN,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CLAUDE_CODE,
                createdAt = "2026-12-01T00:00:00Z",
                updatedAt = "2026-12-01T00:00:00Z",
                accountEmail = "claude@example.test",
                planType = "max",
                subscriptionResetPeriod = resetPeriod,
                subscriptionNextResetAt = nextResetAt,
                subscriptionUsage =
                    RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                        fiveHour =
                            fiveHour?.let {
                                RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
                                    usedPercent = null,
                                    remainingPercent = it,
                                    resetAt = shortReset,
                                    windowSeconds = 18_000.0,
                                )
                            },
                        weekly =
                            weekly?.let {
                                RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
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
            .quotas()

    private fun modelWindow(
        label: String,
        remaining: Double? = null,
        used: Double? = null,
        resetAt: String? = null,
        key: String = label.lowercase(),
    ) =
        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem(
            usedPercent = used,
            remainingPercent = remaining,
            resetAt = resetAt,
            windowSeconds = 604_800.0,
            key = key,
            label = label,
        )

    private fun expectedQuota(
        period: QuotaPeriod,
        remaining: Double,
        resetAt: String,
        windowSeconds: Double = 604_800.0,
        modelLabel: String? = null,
    ) =
        ModelAccountQuota(
            period = period,
            remaining = remaining,
            resetAt = Instant.parse(resetAt),
            windowSeconds = windowSeconds,
            modelLabel = modelLabel,
        )
}
