package ai.okou.android

import ai.okou.android.chat.HistoryEvent
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse

/** Real canonical HTTPS codecs with controllable provider outcomes. No business owner is mocked. */
class RecoveryApiFixture(api: ChatListApiFixture) {
    val rows = AtomicReference<List<HistoryEvent>>(emptyList())
    val inputs = CopyOnWriteArrayList<JsonObject>()
    val resets = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val featureSwitchReads = AtomicInteger()
    @Volatile var account = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    @Volatile var credits = 2
    @Volatile var provider = "codex-oauth-token"
    @Volatile var subscriptions: String? = null
    @Volatile var model: String? = "gpt-recovery"
    @Volatile var readStatus = 200
    @Volatile var reset: (JsonObject) -> MockResponse = { jsonResponse("""{"outcome":"reset"}""") }
    @Volatile
    var send: (JsonObject) -> MockResponse = {
        jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
            .setResponseCode(201)
    }

    fun set(vararg values: String) {
        rows.set(values.map(HistoryEvent::decode))
    }

    init {
        api.interceptCommand { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                path == "/api/v2/models" -> {
                    val v2Provider =
                        when (provider) {
                            "codex-oauth-token" -> "codex"
                            "claude-code-oauth-token" -> "claude"
                            "antigravity" -> "antigravity"
                            else -> "built-in"
                        }
                    val modelItem =
                        model?.let {
                            """{"id":"$it","name":"Recovery model","shortName":"Recovery model","provider":"$v2Provider"}"""
                        }
                            ?: """{"id":"auto","name":"Okou","shortName":"Okou","provider":"built-in"}"""
                    read(
                        """{"preference":{"selectedModel":null,"serviceTier":null,"modelSettings":{},"selectedImageModel":null},"models":[$modelItem]}""",
                    )
                }
                path == "/api/feature-switches/enabled" -> {
                    featureSwitchReads.incrementAndGet()
                    read(Json.encodeToString(mapOf("enabled" to emptyList<String>())))
                }
                path == "/api/billing/status" -> read(billing)
                path == "/api/me/3rd-party-subscriptions" ->
                    read(
                        subscriptions
                            ?: """{"subscriptions":[{"id":"$account","type":"codex-oauth-token","framework":"codex","isActive":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","accountEmail":"fixture@example.test","subscriptionResetCredits":$credits,"subscriptionUsage":{"fiveHour":{"usedPercent":100,"remainingPercent":0,"resetAt":"2026-11-18T00:00:00.000Z","windowSeconds":18000},"weekly":null},"needsReconnect":false,"lastRefreshErrorCode":null}]}""",
                    )
                path.endsWith("/subscription-reset") -> {
                    val body = request.jsonBody()
                    resets += request.requestUrl!!.pathSegments[3] to body
                    reset(body)
                }
                path == "/api/chat/events" && request.method == "POST" -> {
                    val body = request.jsonBody()
                    inputs += body
                    send(body)
                }
                path.contains("/inputs/") && path.endsWith("/status") -> {
                    val id = request.requestUrl!!.pathSegments[4]
                    jsonResponse(
                        """{"threadId":"$CHAT_PERSONAL","eventId":"$id","input":null,"replacement":null,"status":"unavailable","runId":null,"terminal":null}""",
                    )
                }
                else -> null
            }
        }
        api.historyRows = { request ->
            val url = request.requestUrl!!
            val since = url.queryParameter("sinceSeqId")!!.toLong()
            val selected = rows.get().filter { it.threadId == url.pathSegments[2] }
            val tail = selected.filter { it.seqId > since }
            val last = selected.lastOrNull()
            val rawRows = tail.joinToString(",", "[", "]") { it.archiveJson() }
            jsonResponse(
                """{"rows":$rawRows,"cursor":{"lastEventId":${last?.let { JsonPrimitive(it.id) } ?: JsonNull},"lastSeqId":${last?.seqId ?: 0}},"hasMore":false}""",
            )
        }
    }

    private fun read(body: String) =
        if (readStatus == 200) jsonResponse(body)
        else errorResponse("UNAVAILABLE", "Unavailable", readStatus)

    companion object {
        const val FAILURE = "ffffffff-ffff-4fff-8fff-ffffffffffff"
        val billing =
            """{"orgId":"org-fixture","planKey":null,"tier":"free","status":"active","canBuyConcurrency":false,"concurrencyPurchaseReviewAvailable":false,"canBuyCredits":false,"showUsagePack":false,"autoRechargeAllowed":false,"restrictedBuiltInModels":true,"workflowWebhookAutomationAllowed":false,"credits":0,"onboardingPaymentPending":false,"subscriptionStatus":null,"currentPeriodEnd":null,"cancelAtPeriodEnd":false,"scheduledChange":null,"canRestorePlan":false,"hasSubscription":false,"autoRecharge":{"enabled":false,"threshold":null,"amount":null},"creditExpiry":{"expiringNextCycle":0,"nextExpiryDate":null},"creditBreakdown":[],"creditGrants":[],"proPlanConcurrencyLimit":3,"concurrencyLimit":1,"concurrencySubscriptions":[]}"""

        fun input(
            seq: Long = 1,
            revoke: String? = null,
            run: String = HISTORY_RUN,
            selectedModel: String? = null,
        ): String {
            val modelPart =
                selectedModel
                    ?.let { """,{"type":"model","selectedModel":${JsonPrimitive(it)}}""" }
                    .orEmpty()
            return historyEventWire(
                UUID.randomUUID().toString(),
                seq,
                type = "input.prompt",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Original input"}$modelPart]}}""",
                revoke = revoke,
                run = run,
            )
        }

        fun queuedAutomation(id: String = "33333333-3333-4333-8333-333333333333") =
            historyEventWire(
                id,
                3,
                type = "input.automation",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Queued work"}]}}""",
                run = null,
            )

        fun failure(
            reason: String = "usage_limit",
            seq: Long = 2,
            id: String = FAILURE,
            run: String = HISTORY_RUN,
        ): String {
            val row =
                Json.parseToJsonElement(
                        historyEventWire(
                            id,
                            seq,
                            type = "run.failed",
                            payload = """{"error":"Provider diagnostic"}""",
                            run = run,
                        ),
                    )
                    .jsonObject
            return JsonObject(row + ("failureReason" to JsonPrimitive(reason))).toString()
        }
    }
}
