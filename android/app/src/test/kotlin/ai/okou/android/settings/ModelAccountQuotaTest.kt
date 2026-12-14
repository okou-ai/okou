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
        val account =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour = fiveHour(remainingPercent = 80.0, resetAt = shortReset),
                    weekly = weekly(remainingPercent = 60.0, resetAt = weekReset),
                    modelWindows =
                        listOf(
                            modelWindow(
                                key = "fable",
                                label = "Fable",
                                remainingPercent = 45.0,
                                resetAt = fableReset,
                            ),
                            modelWindow(
                                key = "sonnet",
                                label = "Sonnet",
                                usedPercent = 30.0,
                                remainingPercent = null,
                                resetAt = sonnetReset,
                            ),
                        ),
                ),
            )

        assertEquals(
            listOf(
                ModelAccountQuota(
                    period = QuotaPeriod.Short,
                    remaining = 80.0,
                    resetAt = Instant.parse(shortReset),
                    windowSeconds = 18_000.0,
                ),
                ModelAccountQuota(
                    period = QuotaPeriod.Week,
                    remaining = 60.0,
                    resetAt = Instant.parse(weekReset),
                    windowSeconds = 604_800.0,
                ),
                ModelAccountQuota(
                    period = QuotaPeriod.ModelWeek,
                    remaining = 45.0,
                    resetAt = Instant.parse(fableReset),
                    windowSeconds = 604_800.0,
                    modelKey = "fable",
                    modelLabel = "Fable",
                ),
                ModelAccountQuota(
                    period = QuotaPeriod.ModelWeek,
                    remaining = 70.0,
                    resetAt = Instant.parse(sonnetReset),
                    windowSeconds = 604_800.0,
                    modelKey = "sonnet",
                    modelLabel = "Sonnet",
                ),
            ),
            account.quotas(),
        )
    }

    @Test
    fun exhaustedWeeklyClampsFiveHourAndModelWindowsToZero() {
        val account =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour = fiveHour(remainingPercent = 75.0, resetAt = shortReset),
                    weekly = weekly(remainingPercent = 0.0, resetAt = weekReset),
                    modelWindows =
                        listOf(
                            modelWindow(
                                key = "fable",
                                label = "Fable",
                                remainingPercent = 55.0,
                                resetAt = fableReset,
                            ),
                            modelWindow(
                                key = "opus",
                                label = "Opus",
                                usedPercent = null,
                                remainingPercent = null,
                                resetAt = null,
                            ),
                        ),
                ),
            )

        val quotas = account.quotas()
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
        val account =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour = fiveHour(remainingPercent = 80.0, resetAt = shortReset),
                    weekly = weekly(remainingPercent = 60.0, resetAt = weekReset),
                    modelWindows =
                        listOf(
                            modelWindow(
                                key = "fable",
                                label = "Fable",
                                remainingPercent = 0.0,
                                resetAt = fableReset,
                            ),
                            modelWindow(
                                key = "sonnet",
                                label = "Sonnet",
                                remainingPercent = 40.0,
                                resetAt = sonnetReset,
                            ),
                        ),
                ),
            )

        assertEquals(listOf(80.0, 60.0, 0.0, 40.0), account.quotas().map { it.remaining })
    }

    @Test
    fun modelWindowPreservesOwnResetAtAndCoercesInvalidPercentages() {
        val account =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour = null,
                    weekly = weekly(remainingPercent = 50.0, resetAt = weekReset),
                    modelWindows =
                        listOf(
                            modelWindow(
                                key = "fable",
                                label = "Fable",
                                remainingPercent = 120.0,
                                resetAt = "unavailable",
                            ),
                            modelWindow(
                                key = "sonnet",
                                label = "Sonnet",
                                remainingPercent = -5.0,
                                resetAt = null,
                            ),
                            modelWindow(
                                key = "opus",
                                label = "Opus",
                                usedPercent = Double.NaN,
                                remainingPercent = null,
                                resetAt = sonnetReset,
                            ),
                        ),
                ),
            )

        val models = account.quotas().drop(1)
        assertEquals(listOf(100.0, 0.0, null), models.map { it.remaining })
        assertEquals(listOf(null, null, Instant.parse(sonnetReset)), models.map { it.resetAt })
    }

    @Test
    fun blankLabelsAndEmptyModelWindowsAreSkippedWhenWeeklyIsNotExhausted() {
        val account =
            claudeAccount(
                RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                    fiveHour = fiveHour(remainingPercent = 80.0, resetAt = shortReset),
                    weekly = weekly(remainingPercent = 50.0, resetAt = weekReset),
                    modelWindows =
                        listOf(
                            modelWindow(key = "blank", label = "   ", remainingPercent = 40.0),
                            modelWindow(
                                key = "empty",
                                label = "Empty",
                                usedPercent = null,
                                remainingPercent = null,
                                resetAt = null,
                            ),
                            modelWindow(
                                key = " fable ",
                                label = "  Fable  ",
                                remainingPercent = 65.0,
                                resetAt = fableReset,
                            ),
                        ),
                ),
            )

        val quotas = account.quotas()
        assertEquals(
            listOf(QuotaPeriod.Short, QuotaPeriod.Week, QuotaPeriod.ModelWeek),
            quotas.map { it.period },
        )
        assertEquals("fable", quotas[2].modelKey)
        assertEquals("Fable", quotas[2].modelLabel)
        assertEquals(65.0, quotas[2].remaining)
    }

    @Test
    fun modelWindowsOnlyAccountDoesNotFallBackToLegacyResetAt() {
        val account =
            claudeAccount(
                usage =
                    RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                        fiveHour = null,
                        weekly = null,
                        modelWindows =
                            listOf(
                                modelWindow(
                                    key = "fable",
                                    label = "Fable",
                                    remainingPercent = 45.0,
                                    resetAt = fableReset,
                                ),
                            ),
                    ),
                resetPeriod = "weekly",
                nextResetAt = weekReset,
            )

        val quota = account.quotas().single()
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

    private fun claudeAccount(
        usage: RecoverySubscriptionsSubscriptionsItemSubscriptionUsage?,
        resetPeriod: String? = null,
        nextResetAt: String? = null,
    ) =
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
            subscriptionUsage = usage,
            needsReconnect = false,
            lastRefreshErrorCode = null,
        )

    private fun fiveHour(
        remainingPercent: Double? = null,
        usedPercent: Double? = null,
        resetAt: String? = null,
    ) =
        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
            usedPercent = usedPercent,
            remainingPercent = remainingPercent,
            resetAt = resetAt,
            windowSeconds = 18_000.0,
        )

    private fun weekly(
        remainingPercent: Double? = null,
        usedPercent: Double? = null,
        resetAt: String? = null,
    ) =
        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
            usedPercent = usedPercent,
            remainingPercent = remainingPercent,
            resetAt = resetAt,
            windowSeconds = 604_800.0,
        )

    private fun modelWindow(
        key: String,
        label: String,
        remainingPercent: Double? = null,
        usedPercent: Double? = null,
        resetAt: String? = null,
        windowSeconds: Double? = 604_800.0,
    ) =
        RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem(
            usedPercent = usedPercent,
            remainingPercent = remainingPercent,
            resetAt = resetAt,
            windowSeconds = windowSeconds,
            key = key,
            label = label,
        )
}
