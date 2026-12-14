package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.api.generated.*
import ai.okou.android.jsonResponse
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
): BankingWorkspaceStatus =
    BankingWorkspaceStatus(
        if (connected)
            BankingWorkspaceStatusConnection(
                BANK_CONNECTION,
                if (repair) BankingWorkspaceStatusConnectionStatus.REPAIR_REQUIRED
                else BankingWorkspaceStatusConnectionStatus.ACTIVE,
                listOf(
                    BankingWorkspaceStatusConnectionAccountsItem(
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
                            BankingWorkspaceStatusConnectionAccountsItem(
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
                        BankingWorkspaceStatusConnectionRepairInstitutionsItem(
                            "institution-login",
                            "Other Bank",
                        ),
                    )
                else emptyList(),
            )
        else null,
        if (pending)
            BankingWorkspaceStatusSession(
                BANK_SESSION,
                BankingWorkspaceStatusSessionMode.CONNECT,
                BankingWorkspaceStatusSessionStatus.PENDING,
                null,
            )
        else null,
        if (granted)
            BankingWorkspaceStatusGrant(
                BankingWorkspaceStatusGrantStatus.ACTIVE,
                listOf(BANK_ACCOUNT),
                BANK_REASON,
                (Clock.System.now() + 1.days).toString(),
            )
        else null,
    )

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
    private val json = Json { ignoreUnknownKeys = true }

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
                return@response jsonResponse(json.encodeToString(status))
            }
            beforeWrite()
            if (mutationStatus == 200 || applyBeforeFailure) {
                when {
                    path.endsWith("/revoke") ->
                        status =
                            status.copy(
                                grant =
                                    status.grant?.copy(
                                        status = BankingWorkspaceStatusGrantStatus.REVOKED,
                                    ),
                            )
                    path.endsWith("/grant") -> {
                        val body =
                            json.decodeFromString<SaveBankingGrantRequest>(
                                request.body.clone().readUtf8(),
                            )
                        val lifetime =
                            when (body.duration) {
                                SaveBankingGrantRequestDuration.VALUE_1H -> 1.hours
                                SaveBankingGrantRequestDuration.VALUE_24H -> 24.hours
                                SaveBankingGrantRequestDuration.VALUE_7D -> 7.days
                                SaveBankingGrantRequestDuration.VALUE_30D -> 30.days
                            }
                        status =
                            status.copy(
                                grant =
                                    BankingWorkspaceStatusGrant(
                                        BankingWorkspaceStatusGrantStatus.ACTIVE,
                                        body.accountIds,
                                        body.purpose,
                                        (Clock.System.now() + lifetime).toString(),
                                    ),
                            )
                    }
                    path.endsWith("/connect-sessions") ->
                        status =
                            status.copy(
                                connection =
                                    status.connection
                                        ?: BankingWorkspaceStatusConnection(
                                            BANK_CONNECTION,
                                            BankingWorkspaceStatusConnectionStatus.ACTIVE,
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
                jsonResponse(json.encodeToString(BankingConnectSession(BANK_SESSION, connectUrl)))
            else jsonResponse(json.encodeToString(status))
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
