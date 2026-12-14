package ai.okou.android

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse

internal class SettingsApiFixture(api: ChatListApiFixture) {
    @Volatile var labReadStatus = 200
    @Volatile var featureWriteStatus = 200
    @Volatile var applyFeatureSwitchBeforeError = false
    val labReads = AtomicInteger()
    val featureWrites = CopyOnWriteArrayList<Map<String, Boolean>>()
    val featureResets = AtomicInteger()
    var labItems =
        listOf(
            ai.okou.android.api.generated.LabFeatureSwitchesItemsItem(
                "_debug",
                false,
                "ethan@okou.ai",
                "Show developer diagnostics and debug controls.",
                ai.okou.android.api.generated.LabFeatureSwitchesItemsItemRolloutStage.INTERNAL,
            ),
            ai.okou.android.api.generated.LabFeatureSwitchesItemsItem(
                "mcpFormElicitation",
                false,
                "liangyou@okou.ai",
                "Answer MCP tool forms in chat or on a standalone page.",
                ai.okou.android.api.generated.LabFeatureSwitchesItemsItemRolloutStage.BETA,
            ),
            ai.okou.android.api.generated.LabFeatureSwitchesItemsItem(
                "futureFeature",
                false,
                "liangyou@okou.ai",
                "A server-added feature with a long description that wraps without losing its original content.",
                ai.okou.android.api.generated.LabFeatureSwitchesItemsItemRolloutStage.ALPHA,
            ),
            ai.okou.android.api.generated.LabFeatureSwitchesItemsItem(
                "remoteDevices",
                true,
                "liangyou@okou.ai",
                "Manage remote connections and access at the device level.",
                ai.okou.android.api.generated.LabFeatureSwitchesItemsItemRolloutStage.RELEASED,
            ),
        )
    @Volatile var activeAccount = primaryAccount
    @Volatile var activeGoogleAiAccount = primaryGoogleAiAccount
    @Volatile var googleAiLinked = false
    @Volatile var onlyGoogleAi = false
    @Volatile var activationStatus = 200
    @Volatile var activateBeforeError = false
    @Volatile var resetStatus = 200
    @Volatile var resetOutcome = "reset"
    @Volatile var resetBeforeError = false
    val resetCreditsByAccount = java.util.concurrent.ConcurrentHashMap<String, Long>()
    val resetExpiryByAccount = java.util.concurrent.ConcurrentHashMap<String, String>()
    val resetRemainingShortByAccount = java.util.concurrent.ConcurrentHashMap<String, Int>()
    val resetRemainingWeekByAccount = java.util.concurrent.ConcurrentHashMap<String, Int>()
    val modelWindowsByAccount =
        java.util.concurrent.ConcurrentHashMap<String, List<ModelWindowFixture>>()
    val resetRequests = CopyOnWriteArrayList<Pair<String, String>>()
    private val redeemedResetKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile var billingStatus = 200
    @Volatile var usagePackStatus = 200
    @Volatile var modelUsageStatus = 200
    @Volatile var modelUsageEmptyBillingPeriod = false
    @Volatile
    var modelUsageResponse:
        ((range: String, tz: String) -> ai.okou.android.api.generated.UsageSubscriptionTokens)? =
        null
    val modelUsageReads = CopyOnWriteArrayList<Pair<String, String>>()
    @Volatile var emailSubscribed = false
    @Volatile var emailDelivery = "available"
    @Volatile var emailReadStatus = 200
    @Volatile var emailWriteStatus = 200
    @Volatile var applySubscriptionBeforeError = false
    @Volatile var enabledFeatureSwitches: List<String> = emptyList()
    val emailReads = AtomicInteger()
    val emailWrites = CopyOnWriteArrayList<Boolean>()
    val activations = CopyOnWriteArrayList<String>()
    val accountReads = AtomicInteger()
    val featureSwitchReads = AtomicInteger()
    val billingReads = AtomicInteger()
    val usagePackReads = AtomicInteger()
    private val now = Clock.System.now()

    init {
        val previous = api.commandResponse
        api.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                path == emailPath -> {
                    check(request.getHeader("Authorization") == "Bearer fixture-token")
                    when (request.method) {
                        "GET" -> {
                            emailReads.incrementAndGet()
                            val address =
                                if (emailDelivery == "no-email") "null" else "\"$emailAddress\""
                            if (emailReadStatus != 200) failed(emailReadStatus)
                            else
                                jsonResponse(
                                    """{"subscribed":$emailSubscribed,"email":$address,"deliveryStatus":"$emailDelivery"}""",
                                )
                        }
                        "PUT" -> {
                            val subscribed =
                                Json.parseToJsonElement(request.body.readUtf8())
                                    .jsonObject
                                    .getValue("subscribed")
                                    .jsonPrimitive
                                    .boolean
                            emailWrites += subscribed
                            if (emailWriteStatus == 200 || applySubscriptionBeforeError) {
                                emailSubscribed = subscribed
                            }
                            if (emailWriteStatus != 200) failed(emailWriteStatus)
                            else jsonResponse("""{"subscribed":$subscribed}""")
                        }
                        else -> error("Unexpected email subscription method: ${request.method}")
                    }
                }
                path == "/api/me/3rd-party-subscriptions" -> {
                    accountReads.incrementAndGet()
                    jsonResponse("""{"subscriptions":${accounts()}}""")
                }
                path == "/api/feature-switches/enabled" -> {
                    featureSwitchReads.incrementAndGet()
                    jsonResponse(Json.encodeToString(mapOf("enabled" to enabledFeatureSwitches)))
                }
                path == "/api/feature-switches/lab" -> {
                    labReads.incrementAndGet()
                    if (labReadStatus != 200) failed(labReadStatus)
                    else
                        jsonResponse(
                            Json.encodeToString(
                                ai.okou.android.api.generated.LabFeatureSwitches(
                                    labItems.map {
                                        it.copy(enabled = it.key in enabledFeatureSwitches)
                                    },
                                ),
                            ),
                        )
                }
                path == "/api/feature-switches" && request.method == "POST" -> {
                    val patch =
                        Json.decodeFromString<
                                ai.okou.android.api.generated.UpdateFeatureSwitchesRequest,
                            >(
                                request.body.readUtf8(),
                            )
                            .switches
                    featureWrites += patch
                    if (featureWriteStatus == 200 || applyFeatureSwitchBeforeError) {
                        enabledFeatureSwitches =
                            (enabledFeatureSwitches.toSet() + patch.filterValues { it }.keys -
                                    patch.filterValues { !it }.keys)
                                .toList()
                    }
                    if (featureWriteStatus != 200) failed(featureWriteStatus)
                    else
                        jsonResponse(
                            Json.encodeToString(
                                mapOf(
                                    "switches" to patch,
                                    "effectiveSwitches" to
                                        labItems.associate {
                                            it.key to (it.key in enabledFeatureSwitches)
                                        },
                                ),
                            ),
                        )
                }
                path == "/api/feature-switches" && request.method == "DELETE" -> {
                    featureResets.incrementAndGet()
                    if (featureWriteStatus == 200 || applyFeatureSwitchBeforeError)
                        enabledFeatureSwitches = listOf("remoteDevices")
                    if (featureWriteStatus != 200) failed(featureWriteStatus)
                    else jsonResponse("""{"deleted":true}""")
                }
                path.endsWith("/activate") && request.method == "POST" -> {
                    val id = request.requestUrl!!.pathSegments[3]
                    check(request.body.readUtf8() == "{}")
                    activations += id
                    if (activationStatus == 200 || activateBeforeError) {
                        if (id in googleAiAccounts) activeGoogleAiAccount = id
                        else activeAccount = id
                    }
                    if (activationStatus == 200) jsonResponse(account(id).toString())
                    else failed(activationStatus)
                }
                path.endsWith("/subscription-reset") && request.method == "POST" -> {
                    val id = request.requestUrl!!.pathSegments[3]
                    val key =
                        Json.parseToJsonElement(request.body.readUtf8())
                            .jsonObject
                            .getValue("idempotencyKey")
                            .jsonPrimitive
                            .content
                    resetRequests += id to key
                    val redeemKey = "$id:$key"
                    val alreadyRedeemed = redeemKey in redeemedResetKeys
                    val outcome =
                        when {
                            alreadyRedeemed -> "alreadyRedeemed"
                            resetOutcome == "reset" -> {
                                val current = resetCreditsByAccount[id] ?: 0L
                                if (current <= 0L) "noCredit" else "reset"
                            }
                            else -> resetOutcome
                        }
                    if (outcome == "reset" && (resetStatus == 200 || resetBeforeError)) {
                        redeemedResetKeys += redeemKey
                        val remaining = ((resetCreditsByAccount[id] ?: 1L) - 1L).coerceAtLeast(0L)
                        resetCreditsByAccount[id] = remaining
                        if (remaining == 0L) resetExpiryByAccount.remove(id)
                        resetRemainingShortByAccount[id] = 100
                        resetRemainingWeekByAccount[id] = 100
                    }
                    if (resetStatus == 200) jsonResponse("""{"outcome":"$outcome"}""")
                    else failed(resetStatus)
                }
                path == "/api/billing/usage-pack-credits" -> {
                    usagePackReads.incrementAndGet()
                    if (usagePackStatus != 200) failed(usagePackStatus)
                    else
                        jsonResponse(
                            """{"totalCredits":860,"purchasedCredits":800,"bonusCredits":60,"creditGrants":[]}""",
                        )
                }
                path == "/api/usage/subscription-tokens" -> {
                    val range = request.requestUrl?.queryParameter("range").orEmpty()
                    val tz = request.requestUrl?.queryParameter("tz").orEmpty()
                    modelUsageReads += range to tz
                    if (modelUsageStatus != 200) failed(modelUsageStatus)
                    else {
                        val payload =
                            modelUsageResponse?.invoke(range, tz) ?: defaultModelUsage(range, tz)
                        jsonResponse(
                            Json.encodeToString(
                                ai.okou.android.api.generated.UsageSubscriptionTokens.serializer(),
                                payload,
                            ),
                        )
                    }
                }
                path == "/api/billing/status" -> {
                    billingReads.incrementAndGet()
                    if (billingStatus != 200) failed(billingStatus)
                    else {
                        val previous =
                            Json.parseToJsonElement(RecoveryApiFixture.billing).jsonObject
                        val breakdown =
                            Json.parseToJsonElement(
                                """[{"category":"plan","label":"Team","credits":2000,"tier":"team"},{"category":"payAsYouGo","label":"Top-up","credits":400}]""",
                            )
                        jsonResponse(
                            JsonObject(
                                    previous +
                                        mapOf(
                                            "credits" to JsonPrimitive(2400),
                                            "creditBreakdown" to breakdown,
                                        ),
                                )
                                .toString(),
                        )
                    }
                }
                else -> previous(request)
            }
        }
    }

    private fun accounts() =
        (if (onlyGoogleAi) googleAiAccounts
            else
                listOf(primaryAccount, alternateAccount).sortedBy { it != activeAccount } +
                    claudeAccount +
                    googleAiAccounts.takeIf { googleAiLinked }.orEmpty())
            .joinToString(",", "[", "]") {
                account(it).toString()
            }

    private fun account(id: String): JsonObject {
        val claude = id == claudeAccount
        val provider =
            when {
                claude -> "claude-code-oauth-token"
                id in googleAiAccounts -> "antigravity"
                else -> "codex-oauth-token"
            }
        val framework = if (claude) "claude-code" else "codex"
        val active = claude || id == activeAccount || id == activeGoogleAiAccount
        val email =
            when (id) {
                primaryAccount -> "personal@example.com"
                alternateAccount -> "work@example.com"
                primaryGoogleAiAccount -> "google-personal@example.com"
                alternateGoogleAiAccount -> "google-work@example.com"
                else -> "claude@example.com"
            }
        val shortRemaining = resetRemainingShortByAccount[id] ?: 72
        val weekRemaining =
            resetRemainingWeekByAccount[id]
                ?: if (claude) 0 else if (id == primaryAccount) 42 else 84
        val shortWindow =
            if (id == alternateAccount && !resetRemainingShortByAccount.containsKey(id)) "null"
            else window(shortRemaining, 18_000, now + 3.hours)
        val week = window(weekRemaining, 604_800, now + 3.days)
        val credits =
            when (id) {
                alternateAccount -> ""","subscriptionCredits":{"balance":120,"unlimited":false}"""
                primaryAccount -> ""","subscriptionCredits":null"""
                else -> ""
            }
        val resetSupport = if (provider == "codex-oauth-token") "true" else "false"
        val resetCreditsField =
            resetCreditsByAccount[id]?.let { ""","subscriptionResetCredits":$it""" }.orEmpty()
        val resetExpiryField =
            resetExpiryByAccount[id]
                ?.let { ""","subscriptionResetCreditsNextExpiresAt":"$it"""" }
                .orEmpty()
        val modelWindowsField =
            modelWindowsByAccount[id]
                ?.let { windows ->
                    val items = windows.joinToString(",", transform = ::modelWindowJson)
                    ""","modelWindows":[$items]"""
                }
                .orEmpty()
        return Json.parseToJsonElement(
                """{"id":"$id","type":"$provider","framework":"$framework","isActive":$active,"accountEmail":"$email","planType":"pro","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":$resetSupport$resetCreditsField$resetExpiryField,"subscriptionUsage":{"fiveHour":$shortWindow,"weekly":$week$modelWindowsField}$credits}""",
            )
            .jsonObject
    }

    private fun modelWindowJson(item: ModelWindowFixture): String {
        val key = JsonPrimitive(item.key)
        val label = JsonPrimitive(item.label)
        val used = item.usedPercent?.toString() ?: "null"
        val rem = item.remainingPercent?.toString() ?: "null"
        val reset = item.resetAt?.let { JsonPrimitive(it.toString()).toString() } ?: "null"
        val seconds = item.windowSeconds?.toString() ?: "null"
        return """{"key":$key,"label":$label,"usedPercent":$used,"remainingPercent":$rem,"resetAt":$reset,"windowSeconds":$seconds}"""
    }

    internal data class ModelWindowFixture(
        val key: String,
        val label: String,
        val remainingPercent: Int? = null,
        val usedPercent: Int? = null,
        val resetAt: Instant? = null,
        val windowSeconds: Int? = 604_800,
    )

    private fun window(remaining: Int, seconds: Int, reset: Instant) =
        """{"usedPercent":${100 - remaining},"remainingPercent":$remaining,"windowSeconds":$seconds,"resetAt":"$reset"}"""

    private fun defaultModelUsage(
        range: String,
        tz: String,
    ): ai.okou.android.api.generated.UsageSubscriptionTokens {
        val granularity =
            if (range in setOf("7d", "billingPeriod")) {
                ai.okou.android.api.generated.UsageSubscriptionTokensGranularity.DAY
            } else {
                ai.okou.android.api.generated.UsageSubscriptionTokensGranularity.HOUR
            }
        if (range == "billingPeriod" && modelUsageEmptyBillingPeriod) {
            return ai.okou.android.api.generated.UsageSubscriptionTokens(
                period = null,
                granularity = granularity,
                timezone = tz,
                totals =
                    ai.okou.android.api.generated.UsageSubscriptionTokensTotals(
                        totalTokens = 0.0,
                        inputTokens = 0.0,
                        outputTokens = 0.0,
                        cacheReadTokens = 0.0,
                        cacheWriteTokens = 0.0,
                        requests = 0.0,
                    ),
                models = emptyList(),
                buckets = emptyList(),
            )
        }
        val period =
            ai.okou.android.api.generated.UsageSubscriptionTokensPeriod(
                start = "2026-12-13T00:00:00.000Z",
                end = "2026-12-13T23:59:59.000Z",
            )
        val models =
            listOf(
                ai.okou.android.api.generated.UsageSubscriptionTokensModelsItem(
                    modelKey = "claude-sonnet-4",
                    label = "Claude Sonnet 4",
                    totalTokens = 125_000.0,
                    inputTokens = 20_000.0,
                    outputTokens = 15_000.0,
                    cacheReadTokens = 80_000.0,
                    cacheWriteTokens = 10_000.0,
                    requests = 12.0,
                ),
                ai.okou.android.api.generated.UsageSubscriptionTokensModelsItem(
                    modelKey = "gpt-5.4",
                    label = "GPT-5.4",
                    totalTokens = 45_000.0,
                    inputTokens = 15_000.0,
                    outputTokens = 10_000.0,
                    cacheReadTokens = 15_000.0,
                    cacheWriteTokens = 5_000.0,
                    requests = 6.0,
                ),
            )
        val labels =
            if (
                granularity == ai.okou.android.api.generated.UsageSubscriptionTokensGranularity.DAY
            ) {
                listOf("Dec 11", "Dec 12", "Dec 13")
            } else {
                listOf("09:00", "10:00", "11:00")
            }
        val buckets =
            listOf(
                ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItem(
                    bucketStart = "2026-12-13T09:00:00.000Z",
                    bucketKey = "b0",
                    label = labels[0],
                    totalTokens = 90_000.0,
                    requests = 10.0,
                    byModel =
                        listOf(
                            ai.okou.android.api.generated
                                .UsageSubscriptionTokensBucketsItemByModelItem(
                                    modelKey = "claude-sonnet-4",
                                    totalTokens = 65_000.0,
                                    inputTokens = 10_000.0,
                                    outputTokens = 10_000.0,
                                    cacheReadTokens = 40_000.0,
                                    cacheWriteTokens = 5_000.0,
                                    requests = 7.0,
                                ),
                            ai.okou.android.api.generated
                                .UsageSubscriptionTokensBucketsItemByModelItem(
                                    modelKey = "gpt-5.4",
                                    totalTokens = 25_000.0,
                                    inputTokens = 10_000.0,
                                    outputTokens = 5_000.0,
                                    cacheReadTokens = 7_500.0,
                                    cacheWriteTokens = 2_500.0,
                                    requests = 3.0,
                                ),
                        ),
                ),
                ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItem(
                    bucketStart = "2026-12-13T10:00:00.000Z",
                    bucketKey = "b1",
                    label = labels[1],
                    totalTokens = 0.0,
                    requests = 0.0,
                    byModel = emptyList(),
                ),
                ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItem(
                    bucketStart = "2026-12-13T11:00:00.000Z",
                    bucketKey = "b2",
                    label = labels[2],
                    totalTokens = 80_000.0,
                    requests = 8.0,
                    byModel =
                        listOf(
                            ai.okou.android.api.generated
                                .UsageSubscriptionTokensBucketsItemByModelItem(
                                    modelKey = "claude-sonnet-4",
                                    totalTokens = 60_000.0,
                                    inputTokens = 10_000.0,
                                    outputTokens = 5_000.0,
                                    cacheReadTokens = 40_000.0,
                                    cacheWriteTokens = 5_000.0,
                                    requests = 5.0,
                                ),
                            ai.okou.android.api.generated
                                .UsageSubscriptionTokensBucketsItemByModelItem(
                                    modelKey = "gpt-5.4",
                                    totalTokens = 20_000.0,
                                    inputTokens = 5_000.0,
                                    outputTokens = 5_000.0,
                                    cacheReadTokens = 7_500.0,
                                    cacheWriteTokens = 2_500.0,
                                    requests = 3.0,
                                ),
                        ),
                ),
            )
        return ai.okou.android.api.generated.UsageSubscriptionTokens(
            period = period,
            granularity = granularity,
            timezone = tz,
            totals =
                ai.okou.android.api.generated.UsageSubscriptionTokensTotals(
                    totalTokens = 170_000.0,
                    inputTokens = 35_000.0,
                    outputTokens = 25_000.0,
                    cacheReadTokens = 95_000.0,
                    cacheWriteTokens = 15_000.0,
                    requests = 18.0,
                ),
            models = models,
            buckets = buckets,
        )
    }

    private fun failed(status: Int): MockResponse =
        jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Unavailable"}}""")
            .setResponseCode(status)

    companion object {
        const val emailPath = "/api/preferences/email-subscription"
        const val emailAddress = "hello@example.com"
        const val primaryAccount = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        const val alternateAccount = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        const val claudeAccount = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        const val primaryGoogleAiAccount = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        const val alternateGoogleAiAccount = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        private val googleAiAccounts = listOf(primaryGoogleAiAccount, alternateGoogleAiAccount)
    }
}
