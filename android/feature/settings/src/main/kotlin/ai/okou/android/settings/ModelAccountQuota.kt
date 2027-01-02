package ai.okou.android.settings

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

enum class QuotaPeriod {
    Short,
    Week,
    Month,
    ModelWeek,
    Unknown,
}

data class ModelAccountQuota(
    val period: QuotaPeriod,
    val remaining: Double?,
    val resetAt: Instant?,
    val windowSeconds: Double? = null,
    val modelLabel: String? = null,
)

data class ParsedQuotaWindow(
    val remaining: Double?,
    val resetAt: Instant?,
    val rawResetAt: String?,
    val windowSeconds: Double?,
    val modelKey: String? = null,
    val modelLabel: String? = null,
) {
    val isExhausted: Boolean
        get() = remaining == 0.0
}

data class ParsedSubscriptionUsage(
    val fiveHour: ParsedQuotaWindow?,
    val weekly: ParsedQuotaWindow?,
    val monthly: ParsedQuotaWindow?,
    val modelWindows: List<ParsedQuotaWindow>,
) {
    fun modelWindow(family: String): ParsedQuotaWindow? {
        val target = family.trim().lowercase()
        if (target.isEmpty()) return null
        return modelWindows.singleOrNull {
            it.modelKey == target || it.modelLabel?.lowercase() == target
        }
    }
}

private fun remaining(available: Double?, used: Double?): Double? =
    (available ?: used?.let { 100 - it })?.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)

internal fun parseQuotaResetAt(value: String?): Instant? = value?.let { Instant.parseOrNull(it) }

private fun SubscriptionQuotaWindow.parse(): ParsedQuotaWindow {
    val parsedReset = parseQuotaResetAt(resetAt)
    return ParsedQuotaWindow(
        remaining = remaining(remainingPercent, usedPercent),
        resetAt = parsedReset,
        rawResetAt = resetAt?.takeIf { parsedReset != null },
        windowSeconds = windowSeconds,
    )
}

private fun SubscriptionModelWindow.parseOrNull(): ParsedQuotaWindow? {
    val trimmedLabel = label.trim().takeIf(String::isNotEmpty) ?: return null
    val parsedReset = parseQuotaResetAt(resetAt)
    return ParsedQuotaWindow(
        remaining = remaining(remainingPercent, usedPercent),
        resetAt = parsedReset,
        rawResetAt = resetAt?.takeIf { parsedReset != null },
        windowSeconds = windowSeconds,
        modelKey = key.trim().lowercase().takeIf(String::isNotEmpty),
        modelLabel = trimmedLabel,
    )
}

private fun SubscriptionUsage.parsed(): ParsedSubscriptionUsage =
    ParsedSubscriptionUsage(
        fiveHour = fiveHour?.parse(),
        weekly = weekly?.parse(),
        monthly = monthly?.parse(),
        modelWindows = modelWindows.orEmpty().mapNotNull { it.parseOrNull() },
    )

fun ModelAccountSubscription.parsedSubscriptionUsage(): ParsedSubscriptionUsage? =
    subscriptionUsage?.parsed()

internal enum class ResetEligibility {
    Eligible,
    Reconnect,
    Unsupported,
    UnknownCredits,
    NoCredit,
}

internal val ModelAccountSubscription.resetEligibility: ResetEligibility
    get() =
        when {
            needsReconnect -> ResetEligibility.Reconnect
            type != ModelAccountType.CODEX_OAUTH_TOKEN || subscriptionResetSupported != true ->
                ResetEligibility.Unsupported
            subscriptionResetCredits == null -> ResetEligibility.UnknownCredits
            subscriptionResetCredits <= 0 -> ResetEligibility.NoCredit
            else -> ResetEligibility.Eligible
        }

internal fun ModelAccountSubscription.availableResetCredits(): Long? =
    if (resetEligibility == ResetEligibility.Eligible) subscriptionResetCredits else null

private val resetCreditExpiringSoonWindow = 24.hours

fun ModelAccountSubscription.resetCreditExpiresAt(
    nowMillis: Long,
): Instant? =
    parseQuotaResetAt(subscriptionResetCreditsNextExpiresAt)?.takeIf {
        it.toEpochMilliseconds() > nowMillis
    }

fun Instant.isResetCreditExpiringSoon(nowMillis: Long): Boolean {
    val remaining = this - Instant.fromEpochMilliseconds(nowMillis)
    return remaining > Duration.ZERO && remaining <= resetCreditExpiringSoonWindow
}

fun ModelAccountSubscription.resetClockDeadlines(
    quotas: List<ModelAccountQuota> = quotas(),
): List<Instant> = buildList {
    quotas.mapNotNullTo(this) { it.resetAt }
    if (availableResetCredits() != null) {
        parseQuotaResetAt(subscriptionResetCreditsNextExpiresAt)?.let { expiresAt ->
            add(expiresAt - resetCreditExpiringSoonWindow)
            add(expiresAt)
        }
    }
}

internal fun ModelAccountSubscription.quotas(): List<ModelAccountQuota> {
    val usage = parsedSubscriptionUsage()
    val week = usage?.weekly
    val short = usage?.fiveHour
    val weekRemaining = week?.remaining
    val weekReset = week?.resetAt
    val quotas = buildList {
        if (short != null) {
            if (short.remaining != null || short.resetAt != null || weekRemaining == 0.0) {
                add(
                    ModelAccountQuota(
                        QuotaPeriod.Short,
                        if (weekRemaining == 0.0) 0.0 else short.remaining,
                        short.resetAt,
                        short.windowSeconds,
                    ),
                )
            }
        }
        if (week != null && (weekRemaining != null || weekReset != null)) {
            add(ModelAccountQuota(QuotaPeriod.Week, weekRemaining, weekReset, week.windowSeconds))
        }
        for (model in usage?.modelWindows.orEmpty()) {
            if (model.remaining != null || model.resetAt != null || weekRemaining == 0.0) {
                add(
                    ModelAccountQuota(
                        period = QuotaPeriod.ModelWeek,
                        remaining = if (weekRemaining == 0.0) 0.0 else model.remaining,
                        resetAt = model.resetAt,
                        windowSeconds = model.windowSeconds,
                        modelLabel = model.modelLabel,
                    ),
                )
            }
        }
        val month = usage?.monthly
        if (month != null && (month.remaining != null || month.resetAt != null)) {
            add(
                ModelAccountQuota(
                    QuotaPeriod.Month,
                    month.remaining,
                    month.resetAt,
                    month.windowSeconds,
                ),
            )
        }
    }
    if (quotas.isNotEmpty()) return quotas
    val reset = parseQuotaResetAt(subscriptionNextResetAt) ?: return emptyList()
    return listOf(
        when (subscriptionResetPeriod) {
            "weekly" -> ModelAccountQuota(QuotaPeriod.Week, null, reset)
            "monthly" -> ModelAccountQuota(QuotaPeriod.Month, null, reset)
            "5-hour window" -> ModelAccountQuota(QuotaPeriod.Short, null, reset, 18_000.0)
            "hourly" -> ModelAccountQuota(QuotaPeriod.Short, null, reset, 3_600.0)
            "daily" -> ModelAccountQuota(QuotaPeriod.Short, null, reset, 86_400.0)
            else -> ModelAccountQuota(QuotaPeriod.Unknown, null, reset)
        },
    )
}
