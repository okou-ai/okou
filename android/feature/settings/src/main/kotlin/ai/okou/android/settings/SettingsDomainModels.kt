package ai.okou.android.settings

import ai.okou.android.api.generated.CanonicalOptional
import kotlin.time.Instant
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

@Serializable
enum class ModelEffort {
    @SerialName("low") LOW,
    @SerialName("medium") MEDIUM,
    @SerialName("high") HIGH,
    @SerialName("xhigh") XHIGH,
    @SerialName("max") MAX,
    @SerialName("ultra") ULTRA,
    @SerialName("extra") EXTRA,
    @SerialName("ultracode") ULTRACODE,
}

@Serializable
enum class ModelServiceTier {
    @SerialName("priority") PRIORITY,
}

enum class ModelProvider(val key: String) {
    BUILT_IN("built-in"),
    CODEX("codex"),
    CLAUDE("claude"),
    ANTIGRAVITY("antigravity"),
    GROK("grok"),
}

enum class ModelAvailability {
    AVAILABLE,
    RECONNECT_REQUIRED,
    PLAN_RESTRICTED,
}

enum class ModelTier {
    PRIORITY,
    ULTRAFAST,
}

@Serializable data class ModelSetting(val effort: ModelEffort? = null)

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class DefaultModelPreference(
    val selectedModel: String?,
    val serviceTier: ModelServiceTier?,
    val modelSettings: Map<String, ModelSetting>,
    val selectedImageModel: String? = null,
    val selectedExpandedImageModel: String? = null,
    @Transient val updatedAt: Instant? = null,
)

data class ModelSettingsPatch(val model: String, val effort: ModelEffort)

data class DefaultModelPreferenceUpdate(
    val selectedModel: String?,
    val serviceTier: ModelServiceTier?,
    val modelSettingsPatch: ModelSettingsPatch? = null,
)

data class ModelCatalogItem(
    val id: String,
    val name: String,
    val provider: ModelProvider,
    val shortName: String,
    val availability: ModelAvailability? = null,
    val efforts: List<ModelEffort>? = null,
    val defaultEffort: ModelEffort? = null,
    val tiers: List<ModelTier>? = null,
    val fastMultiplier: Double? = null,
)

data class UserModelCatalog(
    val preference: DefaultModelPreference,
    val models: List<ModelCatalogItem>,
    val providerLabels: Map<String, String> = emptyMap(),
)

@Serializable
enum class EmailDeliveryStatus {
    @SerialName("available") AVAILABLE,
    @SerialName("suppressed") SUPPRESSED,
    @SerialName("no-email") NO_EMAIL,
}

@Serializable
data class EmailSubscription(
    val subscribed: Boolean,
    val email: String?,
    val deliveryStatus: EmailDeliveryStatus,
)

data class EmailSubscriptionUpdate(val subscribed: Boolean)

enum class FeatureSwitchRolloutStage {
    RELEASED,
    BETA,
    ALPHA,
    INTERNAL,
}

data class LabFeatureSwitch(
    val key: String,
    val enabled: Boolean,
    val maintainer: String,
    val description: String,
    val rolloutStage: FeatureSwitchRolloutStage,
)

data class LabFeatureSwitchCatalog(val items: List<LabFeatureSwitch>)

data class EffectiveFeatureSwitches(val effectiveSwitches: Map<String, Boolean>)

data class EnabledFeatureSwitches(val enabled: List<String>)

@Serializable
enum class SubscriptionResetOutcome {
    @SerialName("reset") RESET,
    @SerialName("nothingToReset") NOTHINGTORESET,
    @SerialName("noCredit") NOCREDIT,
    @SerialName("alreadyRedeemed") ALREADYREDEEMED,
}

data class SubscriptionResetResult(val outcome: SubscriptionResetOutcome)

@Serializable
enum class ModelAccountType {
    @SerialName("claude-code-oauth-token") CLAUDE_CODE_OAUTH_TOKEN,
    @SerialName("openrouter-codex") OPENROUTER_CODEX,
    @SerialName("codex-oauth-token") CODEX_OAUTH_TOKEN,
    @SerialName("antigravity") ANTIGRAVITY,
    @SerialName("grok") GROK,
    @SerialName("built-in") BUILT_IN,
}

@Serializable
enum class ModelAccountFramework {
    @SerialName("claude-code") CLAUDE_CODE,
    @SerialName("codex") CODEX,
    @SerialName("grok") GROK,
}

@Serializable
data class SubscriptionQuotaWindow(
    val usedPercent: Double?,
    val remainingPercent: Double?,
    val resetAt: String?,
    val windowSeconds: Double?,
)

@Serializable
data class SubscriptionModelWindow(
    val usedPercent: Double?,
    val remainingPercent: Double?,
    val resetAt: String?,
    val windowSeconds: Double?,
    val key: String,
    val label: String,
)

@Serializable
data class SubscriptionUsage(
    val fiveHour: SubscriptionQuotaWindow?,
    val weekly: SubscriptionQuotaWindow?,
    val modelWindows: List<SubscriptionModelWindow>? = null,
    val monthly: SubscriptionQuotaWindow? = null,
)

@Serializable data class SubscriptionCredits(val balance: Double?, val unlimited: Boolean)

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class ModelAccountSubscription(
    val id: String,
    val modelProviderId: String? = null,
    val isActive: Boolean? = null,
    val type: ModelAccountType,
    val framework: ModelAccountFramework,
    val createdAt: String,
    val updatedAt: String,
    val accountEmail: String? = null,
    val accountLabel: String? = null,
    val workspaceName: String? = null,
    val planType: String? = null,
    val subscriptionResetPeriod: String? = null,
    val subscriptionNextResetAt: String? = null,
    val subscriptionUsage: SubscriptionUsage? = null,
    val subscriptionUsageCachedAt: String? = null,
    val subscriptionCredits: CanonicalOptional<SubscriptionCredits?> = CanonicalOptional.Absent,
    val subscriptionResetSupported: Boolean? = null,
    val subscriptionResetCredits: Long? = null,
    val subscriptionResetCreditsNextExpiresAt: String? = null,
    val needsReconnect: Boolean,
    val lastRefreshErrorCode: String?,
) {
    val visibleName: String?
        get() =
            accountEmail?.takeIf(String::isNotBlank)
                ?: accountLabel?.takeIf(String::isNotBlank)
                ?: workspaceName?.takeIf(String::isNotBlank)

    fun matchesReviewedAccount(reviewed: ModelAccountSubscription): Boolean =
        id == reviewed.id && visibleName == reviewed.visibleName
}

data class ModelAccountSubscriptions(val subscriptions: List<ModelAccountSubscription>)

@Serializable
enum class WorkspaceBillingCategory {
    @SerialName("plan") PLAN,
    @SerialName("free") FREE,
    @SerialName("promotional") PROMOTIONAL,
    @SerialName("payAsYouGo") PAYASYOUGO,
}

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class WorkspaceCreditBreakdownItem(
    val category: WorkspaceBillingCategory,
    val label: String,
    val credits: Double,
    val tier: String? = null,
)

@Serializable
enum class WorkspaceAutoRechargeDisabledReason {
    @SerialName("consecutive_failures") CONSECUTIVE_FAILURES,
}

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class WorkspaceAutoRechargeSummary(
    val enabled: Boolean,
    val threshold: Double? = null,
    val amount: Double? = null,
    val disabledReason: WorkspaceAutoRechargeDisabledReason? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class WorkspaceCreditGrant(
    val id: String,
    val source: String,
    val label: String,
    val amount: Double,
    val remaining: Double,
    val overdraftApplied: Long? = null,
    val createdAt: String,
    val expiresAt: String,
)

data class WorkspaceBillingSummary(
    val credits: Double,
    val creditBreakdown: List<WorkspaceCreditBreakdownItem> = emptyList(),
    val planKey: String? = null,
    val tier: String = "",
    val restrictedBuiltInModels: Boolean = false,
    val autoRecharge: WorkspaceAutoRechargeSummary? = null,
    val creditGrants: List<WorkspaceCreditGrant> = emptyList(),
)

@Serializable
enum class UsagePackGrantType {
    @SerialName("purchased") PURCHASED,
    @SerialName("bonus") BONUS,
}

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class UsagePackCreditGrant(
    val id: String,
    val grantType: UsagePackGrantType,
    val amount: Long,
    val remaining: Long,
    val createdAt: String,
    val expiresAt: String,
)

data class UsagePackMemberCredits(
    val memberId: String,
    val totalCredits: Long,
    val purchasedCredits: Long,
    val bonusCredits: Long,
    val creditGrants: List<UsagePackCreditGrant> = emptyList(),
)

/** Personal usage-pack balance persisted to disk (never includes admin member balances). */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class UsagePackCredits(
    val totalCredits: Long,
    val purchasedCredits: Long,
    val bonusCredits: Long,
    val creditGrants: List<UsagePackCreditGrant> = emptyList(),
    val hasUsagePack: Boolean? = null,
)

/** In-memory API response separating personal credits from admin-only member balances. */
data class UsagePackCreditsResponse(
    val personal: UsagePackCredits,
    val memberCredits: List<UsagePackMemberCredits>? = null,
)

data class WorkspaceMemberProfile(
    val userId: String,
    val email: String,
    val firstName: String? = null,
    val lastName: String? = null,
    val imageUrl: String? = null,
)

enum class CreditUsageTab {
    Mine,
    Team,
}

enum class CreditUsageKind {
    MODEL,
    IMAGE,
    VIDEO,
    CONNECTOR,
    OTHER,
}

data class CreditUsageKindCount(val kind: String, val credits: Double)

data class CreditUsageProviderBreakdown(
    val provider: String,
    val displayName: String? = null,
    val credits: Double,
    val usageKinds: List<CreditUsageKindCount> = emptyList(),
)

data class CreditUsageKindBreakdown(
    val kind: CreditUsageKind,
    val credits: Double,
    val providers: List<CreditUsageProviderBreakdown>,
)

data class CreditUsageRecordRow(
    val threadId: String?,
    val title: String?,
    val credits: Double,
    val tokens: Double,
    val breakdown: List<CreditUsageKindBreakdown>,
    val lastActivityAt: String,
)

data class CreditUsagePagination(
    val page: Int,
    val pageSize: Int,
    val total: Int,
) {
    val hasMore: Boolean
        get() = page * pageSize < total
}

data class CreditUsageRecordPage(
    val period: ModelUsagePeriod?,
    val rows: List<CreditUsageRecordRow>,
    val totalCredits: Double,
    val pagination: CreditUsagePagination,
    val hasMore: Boolean = rows.size < pagination.total && pagination.hasMore,
)

data class TeamMemberUsageItem(
    val userId: String,
    val email: String,
    val creditsCharged: Double,
    val breakdown: List<CreditUsageKindBreakdown>,
)

data class TeamUsageSnapshot(
    val period: ModelUsagePeriod?,
    val members: List<TeamMemberUsageItem>,
)

enum class ModelUsageGranularity {
    HOUR,
    DAY,
}

data class ModelUsagePeriod(val start: String, val end: String)

data class ModelUsageTotals(
    val totalTokens: Double,
    val inputTokens: Double,
    val outputTokens: Double,
    val cacheReadTokens: Double,
    val cacheWriteTokens: Double,
    val requests: Double,
)

data class ModelUsageModelSummary(
    val modelKey: String,
    val label: String,
    val totalTokens: Double,
    val inputTokens: Double,
    val outputTokens: Double,
    val cacheReadTokens: Double,
    val cacheWriteTokens: Double,
    val requests: Double,
)

data class ModelUsageBucketModel(
    val modelKey: String,
    val totalTokens: Double,
    val inputTokens: Double,
    val outputTokens: Double,
    val cacheReadTokens: Double,
    val cacheWriteTokens: Double,
    val requests: Double,
)

data class ModelUsageBucket(
    val bucketStart: String,
    val bucketKey: String,
    val label: String,
    val totalTokens: Double,
    val requests: Double,
    val byModel: List<ModelUsageBucketModel>,
)

data class ModelUsageSnapshot(
    val period: ModelUsagePeriod?,
    val granularity: ModelUsageGranularity,
    val timezone: String,
    val totals: ModelUsageTotals,
    val models: List<ModelUsageModelSummary>,
    val buckets: List<ModelUsageBucket>,
)
