package ai.okou.android.settings

import ai.okou.android.OkouCategoricalPalette
import ai.okou.android.designsystem.components.identity.okouAvatarInitial
import androidx.compose.ui.graphics.Color
import kotlin.time.Instant

private const val NEVER_EXPIRES_THRESHOLD_MILLIS = 100L * 365L * 24L * 60L * 60L * 1000L

enum class CreditUsageManagedLabel {
    AppName,
    Avatar,
    DataSearch,
    ImageRecognition,
    Translation,
    Unspecified,
}

sealed interface CreditUsageDisplayLabel {
    data class Managed(val label: CreditUsageManagedLabel) : CreditUsageDisplayLabel

    data class Name(val value: String) : CreditUsageDisplayLabel
}

data class CreditUsageDisplayEntry(
    val kind: String,
    val provider: String,
    val displayName: String? = null,
    val credits: Double,
)

data class CreditUsageDisplayRow(
    val key: String,
    val label: CreditUsageDisplayLabel,
    val credits: Double,
)

data class CreditUsageBarSegment(val kind: CreditUsageKind, val credits: Double)

data class CreditUsageDisplaySegment(
    val kind: CreditUsageKind,
    val credits: Double,
    val rows: List<CreditUsageDisplayRow>,
)

data class MemberCreditBalanceEntry(
    val memberId: String,
    val displayName: String,
    val secondaryEmail: String?,
    val totalCredits: Long,
    val purchasedCredits: Long,
    val bonusCredits: Long,
    val creditGrants: List<UsagePackCreditGrant>,
)

fun creditBalanceCategoryColor(
    category: WorkspaceBillingCategory,
    tier: String?,
    dark: Boolean,
): Color {
    val index =
        when (category) {
            WorkspaceBillingCategory.PLAN ->
                when (tier?.lowercase()) {
                    "team" -> 0
                    "pro" -> 1
                    else -> 1
                }
            WorkspaceBillingCategory.FREE -> 2
            WorkspaceBillingCategory.PROMOTIONAL -> 3
            WorkspaceBillingCategory.PAYASYOUGO -> 6
        }
    return OkouCategoricalPalette.colorForIndex(index, dark)
}

fun usagePackCategoryColor(grantType: UsagePackGrantType, dark: Boolean): Color {
    val index =
        when (grantType) {
            UsagePackGrantType.PURCHASED -> 1
            UsagePackGrantType.BONUS -> 3
        }
    return OkouCategoricalPalette.colorForIndex(index, dark)
}

fun creditUsageKindColor(kind: CreditUsageKind, dark: Boolean): Color {
    val index =
        when (kind) {
            CreditUsageKind.MODEL -> 0
            CreditUsageKind.IMAGE -> 4
            CreditUsageKind.VIDEO -> 2
            CreditUsageKind.CONNECTOR -> 5
            CreditUsageKind.OTHER -> 6
        }
    return OkouCategoricalPalette.colorForIndex(index, dark)
}

fun isCreditGrantNeverExpires(source: String?, expiresAt: String, nowMillis: Long): Boolean {
    if (source == "auto_recharge") return true
    val expires = Instant.parseOrNull(expiresAt) ?: return false
    return expires.toEpochMilliseconds() - nowMillis > NEVER_EXPIRES_THRESHOLD_MILLIS
}

fun earliestUsagePackExpiry(
    grants: List<UsagePackCreditGrant>,
    grantType: UsagePackGrantType,
    nowMillis: Long,
): Instant? =
    grants
        .asSequence()
        .filter { it.grantType == grantType && it.remaining > 0L }
        .filterNot {
            isCreditGrantNeverExpires(
                source = null,
                expiresAt = it.expiresAt,
                nowMillis = nowMillis,
            )
        }
        .mapNotNull { Instant.parseOrNull(it.expiresAt) }
        .minOrNull()

fun mergeWorkspaceBreakdownItems(
    items: List<WorkspaceCreditBreakdownItem>,
): List<WorkspaceCreditBreakdownItem> {
    if (items.isEmpty()) return emptyList()
    val merged =
        LinkedHashMap<Pair<WorkspaceBillingCategory, String?>, WorkspaceCreditBreakdownItem>()
    for (item in items) {
        if (item.credits <= 0.0) continue
        val normalizedTier = item.tier?.lowercase()?.takeIf { it.isNotEmpty() }
        val key = item.category to normalizedTier
        val existing = merged[key]
        merged[key] =
            if (existing == null) {
                item.copy(tier = normalizedTier)
            } else {
                existing.copy(credits = existing.credits + item.credits)
            }
    }
    return merged.values.toList()
}

fun formatMemberDisplayName(member: WorkspaceMemberProfile): String {
    val fullName =
        listOfNotNull(
                member.firstName?.trim()?.takeIf(String::isNotEmpty),
                member.lastName?.trim()?.takeIf(String::isNotEmpty),
            )
            .joinToString(" ")
    return fullName.ifEmpty { member.email.trim().ifEmpty { member.userId } }
}

fun formatMemberSecondaryEmail(displayName: String, email: String): String? {
    val normalized = email.trim()
    return normalized.takeIf {
        it.isNotEmpty() && !it.equals(displayName.trim(), ignoreCase = true)
    }
}

fun memberMonogramInitial(displayName: String, email: String): String =
    okouAvatarInitial(displayName) ?: okouAvatarInitial(email) ?: "?"

fun mergeMemberCreditBalances(
    members: List<WorkspaceMemberProfile>,
    memberCredits: List<UsagePackMemberCredits>,
): List<MemberCreditBalanceEntry> {
    val creditsByMember = memberCredits.associateBy { it.memberId }
    val seen = HashSet<String>(members.size)
    val rows = ArrayList<MemberCreditBalanceEntry>(members.size)
    for (member in members) {
        if (!seen.add(member.userId)) continue
        val credit = creditsByMember[member.userId]
        val displayName = formatMemberDisplayName(member)
        rows.add(
            MemberCreditBalanceEntry(
                memberId = member.userId,
                displayName = displayName,
                secondaryEmail = formatMemberSecondaryEmail(displayName, member.email),
                totalCredits = credit?.totalCredits ?: 0L,
                purchasedCredits = credit?.purchasedCredits ?: 0L,
                bonusCredits = credit?.bonusCredits ?: 0L,
                creditGrants = credit?.creditGrants.orEmpty(),
            ),
        )
    }
    return rows
}

/** Match the Web credit usage row grouping and provider display naming across chat and settings. */
fun buildCreditUsageDisplayRows(
    entries: List<CreditUsageDisplayEntry>,
): List<CreditUsageDisplayRow> {
    val rows = LinkedHashMap<String, CreditUsageDisplayRow>()
    for (entry in entries) {
        val (displayKind, recordedProvider) = usageIdentity(entry.kind, entry.provider)
        val provider = recordedProvider.trim()
        val base = displayKind.substringBefore('/')
        val managed = managedUsageLabel(base)
        val displayName = entry.displayName?.takeIf { it.isNotBlank() }
        val auto = base == "model" && provider.isAutoUsageModel()
        val identity =
            if (base == "model") {
                if (auto) "auto" else displayName ?: provider
            } else recordedProvider
        val key = if (managed != null) "kind:$managed" else "$displayKind:$identity"
        val label =
            when {
                managed != null -> CreditUsageDisplayLabel.Managed(managed)
                provider.isEmpty() || provider == "unknown" -> usageName(displayKind)
                base in ModelKinds -> modelUsageLabel(base, provider, displayName, auto)
                else -> usageName(provider)
            }
        val existing = rows[key]
        rows[key] =
            CreditUsageDisplayRow(
                key = key,
                label = label,
                credits = (existing?.credits ?: 0.0) + entry.credits,
            )
    }
    return rows.values.toList()
}

/**
 * Aggregate display-kind totals for row bars, applying the same Other -> Connector transfer for
 * data-search usage without grouping or naming provider breakdown rows.
 */
fun buildCreditUsageBarSegments(
    breakdown: List<CreditUsageKindBreakdown>,
): List<CreditUsageBarSegment> {
    if (breakdown.isEmpty()) return emptyList()
    val totals = LinkedHashMap<CreditUsageKind, Double>()
    for (source in breakdown) {
        totals[source.kind] = (totals[source.kind] ?: 0.0) + source.credits
        if (source.kind == CreditUsageKind.OTHER) {
            for (provider in source.providers) {
                for (usageKind in provider.usageKinds) {
                    if (isDataSearchUsageKind(usageKind.kind)) {
                        totals[source.kind] = (totals[source.kind] ?: 0.0) - usageKind.credits
                        totals[CreditUsageKind.CONNECTOR] =
                            (totals[CreditUsageKind.CONNECTOR] ?: 0.0) + usageKind.credits
                    }
                }
            }
        }
    }
    return totals.entries.mapNotNull { (kind, credits) ->
        if (credits > 0.0) CreditUsageBarSegment(kind, credits) else null
    }
}

/**
 * Group usage breakdown by display kind, moving data-search entries from Other into Connectors
 * exactly once to match Web's usage breakdown bar and detail view.
 */
fun buildCreditUsageDisplaySegments(
    breakdown: List<CreditUsageKindBreakdown>,
): List<CreditUsageDisplaySegment> {
    class MutableSegment(
        val kind: CreditUsageKind,
        var credits: Double = 0.0,
        val entries: MutableList<CreditUsageDisplayEntry> = mutableListOf(),
    )

    val segments = LinkedHashMap<CreditUsageKind, MutableSegment>()
    fun getSegment(kind: CreditUsageKind): MutableSegment =
        segments.getOrPut(kind) { MutableSegment(kind) }

    for (source in breakdown) {
        val segment = getSegment(source.kind)
        segment.credits += source.credits
        for (provider in source.providers) {
            val usageKinds =
                if (provider.usageKinds.isNotEmpty()) {
                    provider.usageKinds
                } else {
                    listOf(CreditUsageKindCount(source.kind.wireName, provider.credits))
                }
            for (usageKind in usageKinds) {
                val entry =
                    CreditUsageDisplayEntry(
                        kind = usageKind.kind,
                        provider = provider.provider,
                        displayName = provider.displayName,
                        credits = usageKind.credits,
                    )
                val movedToConnector =
                    source.kind == CreditUsageKind.OTHER && isDataSearchUsageKind(usageKind.kind)
                val target =
                    if (movedToConnector) getSegment(CreditUsageKind.CONNECTOR) else segment
                if (target !== segment) {
                    segment.credits -= entry.credits
                    target.credits += entry.credits
                }
                target.entries.add(entry)
            }
        }
    }

    return segments.values
        .filter { it.credits > 0.0 }
        .map { segment ->
            CreditUsageDisplaySegment(
                kind = segment.kind,
                credits = segment.credits,
                rows = buildCreditUsageDisplayRows(segment.entries),
            )
        }
}

private fun isDataSearchUsageKind(kind: String): Boolean =
    kind.substringBefore('/') in DataSearchUsageKinds

private val CreditUsageKind.wireName: String
    get() =
        when (this) {
            CreditUsageKind.MODEL -> "model"
            CreditUsageKind.IMAGE -> "image"
            CreditUsageKind.VIDEO -> "video"
            CreditUsageKind.CONNECTOR -> "connector"
            CreditUsageKind.OTHER -> "other"
        }

/** Newer ledger kinds encode the full provider identity before a usage category. */
private fun usageIdentity(kind: String, provider: String): Pair<String, String> {
    val base = kind.substringBefore('/')
    if (base !in ModelKinds || base == kind) return kind to provider
    val parts = kind.substringAfter('/').split('/')
    val end =
        (1 until parts.size).firstOrNull {
            parts[it].startsWith("tokens.") || parts[it].startsWith("output_")
        } ?: parts.size
    val embedded = parts.take(end).joinToString("/")
    return if (embedded.isEmpty()) kind to provider else base to embedded
}

private fun managedUsageLabel(kind: String): CreditUsageManagedLabel? =
    when (kind) {
        in DataSearchUsageKinds -> CreditUsageManagedLabel.DataSearch
        "image-recognition" -> CreditUsageManagedLabel.ImageRecognition
        "translation" -> CreditUsageManagedLabel.Translation
        else -> null
    }

private fun modelUsageLabel(
    kind: String,
    provider: String,
    displayName: String?,
    auto: Boolean,
): CreditUsageDisplayLabel {
    when (provider) {
        "heygen-avatar-iii",
        "joggai-talking-avatar" ->
            return CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.Avatar)
        "google/gemini-3.5-flash" ->
            return CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.ImageRecognition)
    }
    if (kind == "model") {
        return if (auto) CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.AppName)
        else CreditUsageDisplayLabel.Name(displayName ?: provider)
    }
    val stripped = stripUsageProviderPrefix(provider)
    val name = generationModelName(provider) ?: generationModelName(stripped)
    return if (name != null) CreditUsageDisplayLabel.Name(name) else usageName(stripped)
}

private fun stripUsageProviderPrefix(provider: String): String =
    when {
        provider.startsWith("fal-ai/") -> provider.removePrefix("fal-ai/")
        provider.startsWith("bytedance/") -> provider.removePrefix("bytedance/")
        provider.startsWith("dreamina-") -> provider.removePrefix("dreamina-")
        else -> provider
    }

private fun String.isAutoUsageModel() =
    this == "auto" || this == "okou-1.0" || startsWith("@preset/") && length in 9..255

private fun generationModelName(provider: String): String? =
    VideoUsageNames[provider] ?: imageToolTitle(ImageUsageAliases[provider] ?: provider)

private fun usageName(raw: String): CreditUsageDisplayLabel {
    val tokens = raw.trim().split('/', '.', '_', '-').filter { it.isNotEmpty() }
    if (tokens.isEmpty()) {
        return CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.Unspecified)
    }
    return CreditUsageDisplayLabel.Name(
        tokens.joinToString(" ") {
            val upper = it.uppercase()
            if (upper in UsageAcronyms) upper else it.replaceFirstChar(Char::uppercase)
        },
    )
}

private val DataSearchUsageKinds =
    setOf(
        "finance",
        "maps",
        "weather",
        "seo",
        "social",
        "commerce",
        "scrape",
        "web-search",
        "people-search",
        "data-search",
    )

private val ModelKinds = setOf("model", "image", "video")
private val UsageAcronyms = setOf("AI", "API", "GLM", "GPT", "ID", "SQL", "URL")

private val ImageUsageAliases =
    mapOf(
        "recraft-v4.1-vector" to "recraft/recraft-v4.1-vector",
        "seedream-5.5" to "bytedance-seed/seedream-5-5",
        "krea-2-large" to "krea/krea-2-large",
        "nano-banana-2.1" to "google/gemini-nano-banana-2.1",
        "nano-banana-3" to "google/gemini-nano-banana-3",
        "flux-3.1-image" to "black-forest-labs/flux-3-1-image",
        "gpt-image-2.6-sunburst" to "openai/gpt-image-2.6-sunburst",
        "flux-pro-1.1" to "fal-ai/flux-pro/v1.1",
        "flux-pro-1.1-ultra" to "fal-ai/flux-pro/v1.1-ultra",
        "flux-2-pro" to "fal-ai/flux-2-pro",
        "qwen-image-3" to "alibaba/qwen-image-3/text-to-image",
        "qwen-image-3.5" to "alibaba/qwen-image-3.5",
        "ideogram-4" to "ideogram/v4",
        "seedream4" to "fal-ai/bytedance/seedream/v4/text-to-image",
        "nano-banana-2" to "fal-ai/nano-banana-2",
        "nano-banana2" to "fal-ai/nano-banana-2",
        "nano-banana-2-lite" to "google/nano-banana-2-lite",
        "nano-banana2-lite" to "google/nano-banana-2-lite",
    )

private val VideoUsageNames =
    mapOf(
        "seedance-2-5-260628" to "Seedance 2.5",
        "seedance-2-0-260128" to "Seedance 2.0",
        "seedance-2-0-fast-260128" to "Seedance 2.0 Fast",
        "seedance-2-0-mini-260615" to "Seedance 2.0 Mini",
        "seedance-1-5-pro-251215" to "Seedance 1.5 Pro",
        "MiniMax-H3" to "MiniMax H3",
        "fal-ai/veo3.1" to "Veo 3.1",
        "fal-ai/veo3.1/fast" to "Veo 3.1 Fast",
        "fal-ai/kling-video/o3/standard/text-to-video" to "Kling O3 Standard",
        "fal-ai/kling-video/v3/4k/text-to-video" to "Kling 3 4K",
    )
