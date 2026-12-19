package ai.okou.android.settings

import ai.okou.android.api.generated.CanonicalOptional
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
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

enum class ModelProvider {
    BUILT_IN,
    CLAUDE,
    CODEX,
    ANTIGRAVITY,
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

data class ModelAccountActivation(val id: String, val isActive: Boolean? = null)

@Serializable
enum class ModelAccountType {
    @SerialName("claude-code-oauth-token") CLAUDE_CODE_OAUTH_TOKEN,
    @SerialName("openrouter-codex") OPENROUTER_CODEX,
    @SerialName("codex-oauth-token") CODEX_OAUTH_TOKEN,
    @SerialName("antigravity") ANTIGRAVITY,
    @SerialName("built-in") BUILT_IN,
}

@Serializable
enum class ModelAccountFramework {
    @SerialName("claude-code") CLAUDE_CODE,
    @SerialName("codex") CODEX,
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
)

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

data class WorkspaceBillingSummary(
    val credits: Double,
    val creditBreakdown: List<WorkspaceCreditBreakdownItem> = emptyList(),
    val planKey: String? = null,
    val tier: String = "",
    val restrictedBuiltInModels: Boolean = false,
)

@Serializable
data class UsagePackCredits(
    val totalCredits: Long,
    val purchasedCredits: Long,
    val bonusCredits: Long,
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
