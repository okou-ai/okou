package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.jsonResponse
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.RecordedRequest

internal const val BANK_ACCOUNT = "77777777-7777-4777-8777-777777777777"
internal const val BANK_REPAIR_ACCOUNT = "88888888-8888-4888-8888-888888888888"
internal const val BANK_CONNECTION = "99999999-9999-4999-8999-999999999999"
internal const val BANK_SESSION = "66666666-6666-4666-8666-666666666666"
internal const val BANK_REASON = "Review this month’s cash flow"
internal val bankingRequest =
    BankingAccessRequest(CHAT_PERSONAL, BANK_REASON, "Continue the cash flow review")
internal val bankingBlock =
    ConversationActionBlock.Banking(
        "/banking/access?reason=Review+this+month%E2%80%99s+cash+flow&threadId=$CHAT_PERSONAL&callbackPrompt=Continue+the+cash+flow+review",
        bankingRequest,
    )

internal fun bankingStatusFixture(
    connected: Boolean = true,
    granted: Boolean = false,
    repair: Boolean = false,
    pending: Boolean = false,
): BankingWorkspaceSnapshot =
    BankingWorkspaceSnapshot(
        if (connected)
            BankingConnection(
                BANK_CONNECTION,
                if (repair) BankingConnectionStatus.REPAIR_REQUIRED
                else BankingConnectionStatus.ACTIVE,
                listOf(
                    BankingAccount(
                        BANK_ACCOUNT,
                        "Business checking",
                        "Example Bank",
                        "Checking",
                        "0123",
                        false,
                    ),
                ) +
                    if (repair)
                        listOf(
                            BankingAccount(
                                BANK_REPAIR_ACCOUNT,
                                "Savings",
                                "Other Bank",
                                "Savings",
                                "4567",
                                true,
                            ),
                        )
                    else emptyList(),
                if (repair)
                    listOf(
                        BankingRepairInstitution(
                            "institution-login",
                            "Other Bank",
                        ),
                    )
                else emptyList(),
            )
        else null,
        if (pending)
            BankingSession(
                BANK_SESSION,
                BankingSessionMode.CONNECT,
                BankingSessionStatus.PENDING,
                null,
            )
        else null,
        if (granted)
            BankingGrant(
                BankingGrantStatus.ACTIVE,
                listOf(BANK_ACCOUNT),
                BANK_REASON,
                (Clock.System.now() + 1.days).toString(),
            )
        else null,
    )

private fun BankingWorkspaceSnapshot.toWireJson(): String = buildJsonObject {
    val conn = connection
    if (conn == null) {
        put("connection", JsonNull)
    } else {
        putJsonObject("connection") {
            put("id", conn.id)
            put("status", conn.status.name.lowercase(Locale.ROOT))
            putJsonArray("accounts") {
                for (account in conn.accounts) {
                    addJsonObject {
                        put("id", account.id)
                        put("name", account.name)
                        put("institutionName", account.institutionName)
                        put("type", account.type)
                        put("last4", account.last4)
                        put("repairRequired", account.repairRequired)
                    }
                }
            }
            putJsonArray("repairInstitutions") {
                for (inst in conn.repairInstitutions) {
                    addJsonObject {
                        put("institutionLoginId", inst.institutionLoginId)
                        put("institutionName", inst.institutionName)
                    }
                }
            }
        }
    }
    val sess = session
    if (sess == null) {
        put("session", JsonNull)
    } else {
        putJsonObject("session") {
            put("id", sess.id)
            put("mode", sess.mode.name.lowercase(Locale.ROOT))
            put("status", sess.status.name.lowercase(Locale.ROOT))
            put("institutionLoginId", sess.institutionLoginId)
        }
    }
    val g = grant
    if (g == null) {
        put("grant", JsonNull)
    } else {
        putJsonObject("grant") {
            put("status", g.status.name.lowercase(Locale.ROOT))
            putJsonArray("accountIds") { g.accountIds.forEach(::add) }
            put("purpose", g.purpose)
            put("expiresAt", g.expiresAt)
        }
    }
}
    .toString()

/** HTTP fixture shared by host interaction tests and temporary native acceptance recipes. */
internal class BankingApiFixture(simulateHistory: Boolean = true) : Closeable {
    val composer = ComposerApiFixture(simulateHistory)
    val service
        get() = checkNotNull(composer.service.bankingActions)

    @Volatile var status = bankingStatusFixture()
    @Volatile var readStatus = 200
    @Volatile var mutationStatus = 200
    @Volatile var applyBeforeFailure = false
    @Volatile var connectUrl = "https://connect.finicity.com/fixture"
    @Volatile var beforeRead: () -> Unit = {}
    @Volatile var beforeWrite: () -> Unit = {}
    val requests = CopyOnWriteArrayList<RecordedRequest>()

    init {
        val previous = composer.chats.commandResponse
        composer.chats.commandResponse = response@{ request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            if (!path.startsWith("/api/banking/")) return@response previous(request)
            requests += request
            if (request.method == "GET") {
                beforeRead()
                if (readStatus != 200)
                    return@response jsonResponse(
                            """{"error":{"code":"FORBIDDEN","message":"Unavailable"}}""",
                        )
                        .setResponseCode(readStatus)
                return@response jsonResponse(status.toWireJson())
            }
            beforeWrite()
            if (mutationStatus == 200 || applyBeforeFailure) {
                when {
                    path.endsWith("/revoke") ->
                        status =
                            status.copy(
                                grant =
                                    status.grant?.copy(
                                        status = BankingGrantStatus.REVOKED,
                                    ),
                            )
                    path.endsWith("/grant") -> {
                        val body =
                            Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                        val accountIds =
                            body.getValue("accountIds").jsonArray.map { it.jsonPrimitive.content }
                        val purpose = body.getValue("purpose").jsonPrimitive.content
                        val lifetime =
                            when (val duration = body.getValue("duration").jsonPrimitive.content) {
                                "1h" -> 1.hours
                                "24h" -> 24.hours
                                "7d" -> 7.days
                                "30d" -> 30.days
                                else -> error("Unexpected duration: $duration")
                            }
                        status =
                            status.copy(
                                grant =
                                    BankingGrant(
                                        BankingGrantStatus.ACTIVE,
                                        accountIds,
                                        purpose,
                                        (Clock.System.now() + lifetime).toString(),
                                    ),
                            )
                    }
                    path.endsWith("/connect-sessions") ->
                        status =
                            status.copy(
                                connection =
                                    status.connection
                                        ?: BankingConnection(
                                            BANK_CONNECTION,
                                            BankingConnectionStatus.ACTIVE,
                                            emptyList(),
                                            emptyList(),
                                        ),
                                session = bankingStatusFixture(pending = true).session,
                            )
                }
            }
            if (mutationStatus != 200)
                return@response jsonResponse(
                        if (mutationStatus == 403)
                            """{"error":{"code":"FORBIDDEN","message":"Banking is not enabled"}}"""
                        else """{"error":{"code":"REQUEST_FAILED","message":"Request failed"}}""",
                    )
                    .setResponseCode(mutationStatus)
            if (path.endsWith("/connect-sessions"))
                jsonResponse(
                    buildJsonObject {
                        put("sessionId", BANK_SESSION)
                        put("url", connectUrl)
                    }
                        .toString(),
                )
            else jsonResponse(status.toWireJson())
        }
    }

    /** A service failure leaves the input uncertain, unlike an explicit 400 rejection. */
    fun failFollowupWithUnavailable() {
        val previous = composer.chats.commandResponse
        composer.chats.commandResponse = { request ->
            if (request.method == "POST" && request.requestUrl?.encodedPath == "/api/chat/events") {
                composer.requests += request
                jsonResponse("""{"error":{"code":"SERVICE_UNAVAILABLE","message":"Unavailable"}}""")
                    .setResponseCode(503)
            } else previous(request)
        }
    }

    override fun close() = composer.close()
}
