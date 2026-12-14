package ai.okou.android.settings

import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

internal enum class QuotaPeriod {
    Short,
    Week,
    ModelWeek,
    Unknown,
}

internal data class ModelAccountQuota(
    val period: QuotaPeriod,
    val remaining: Double?,
    val resetAt: Instant?,
    val windowSeconds: Double? = null,
    val modelKey: String? = null,
    val modelLabel: String? = null,
)

private fun remaining(available: Double?, used: Double?): Double? =
    (available ?: used?.let { 100 - it })?.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)

private fun parseReset(value: String?): Instant? = value?.let {
    runCatching { Instant.parse(it) }.getOrNull()
}

internal fun RecoverySubscriptionsSubscriptionsItem.availableResetCredits(): Long? =
    subscriptionResetCredits?.takeIf {
        subscriptionResetSupported == true && !needsReconnect && it > 0L
    }

private val resetCreditExpiringSoonWindow = 24.hours

internal fun RecoverySubscriptionsSubscriptionsItem.resetCreditExpiresAt(
    nowMillis: Long,
): Instant? =
    parseReset(subscriptionResetCreditsNextExpiresAt)?.takeIf {
        it.toEpochMilliseconds() > nowMillis
    }

internal fun Instant.isResetCreditExpiringSoon(nowMillis: Long): Boolean {
    val remaining = this - Instant.fromEpochMilliseconds(nowMillis)
    return remaining > Duration.ZERO && remaining <= resetCreditExpiringSoonWindow
}

internal fun RecoverySubscriptionsSubscriptionsItem.quotas(): List<ModelAccountQuota> {
    val week = subscriptionUsage?.weekly
    val short = subscriptionUsage?.fiveHour
    val weekRemaining = remaining(week?.remainingPercent, week?.usedPercent)
    val weekReset = parseReset(week?.resetAt)
    val quotas = buildList {
        if (short != null) {
            val remaining = remaining(short.remainingPercent, short.usedPercent)
            val reset = parseReset(short.resetAt)
            if (remaining != null || reset != null || weekRemaining == 0.0) {
                add(
                    ModelAccountQuota(
                        QuotaPeriod.Short,
                        if (weekRemaining == 0.0) 0.0 else remaining,
                        reset,
                        short.windowSeconds,
                    ),
                )
            }
        }
        if (week != null && (weekRemaining != null || weekReset != null)) {
            add(ModelAccountQuota(QuotaPeriod.Week, weekRemaining, weekReset, week.windowSeconds))
        }
        for (model in subscriptionUsage?.modelWindows.orEmpty()) {
            val label = model.label.trim().takeIf(String::isNotEmpty) ?: continue
            val remaining = remaining(model.remainingPercent, model.usedPercent)
            val reset = parseReset(model.resetAt)
            if (remaining != null || reset != null || weekRemaining == 0.0) {
                add(
                    ModelAccountQuota(
                        period = QuotaPeriod.ModelWeek,
                        remaining = if (weekRemaining == 0.0) 0.0 else remaining,
                        resetAt = reset,
                        windowSeconds = model.windowSeconds,
                        modelKey = model.key.trim().takeIf(String::isNotEmpty),
                        modelLabel = label,
                    ),
                )
            }
        }
    }
    if (quotas.isNotEmpty()) return quotas
    val reset = parseReset(subscriptionNextResetAt) ?: return emptyList()
    return listOf(
        when (subscriptionResetPeriod) {
            "weekly" -> ModelAccountQuota(QuotaPeriod.Week, null, reset)
            "5-hour window" -> ModelAccountQuota(QuotaPeriod.Short, null, reset, 18_000.0)
            "hourly" -> ModelAccountQuota(QuotaPeriod.Short, null, reset, 3_600.0)
            "daily" -> ModelAccountQuota(QuotaPeriod.Short, null, reset, 86_400.0)
            else -> ModelAccountQuota(QuotaPeriod.Unknown, null, reset)
        },
    )
}
