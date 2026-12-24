package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.jsonResponse
import java.io.Closeable
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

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
        null,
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

internal class BankingApiFixture : Closeable {
    val composer = ComposerApiFixture()

    fun actionModel(scope: CoroutineScope, history: StateFlow<ConversationUiState>? = null) =
        BankingActionModel(
            checkNotNull(composer.service.bankingActions),
            ChatActionContinuation(composer.service, history),
            {},
            { throw it },
            scope,
        )

    @Volatile var status = bankingStatusFixture()
    @Volatile var connectUrl = "https://connect.finicity.com/fixture"

    init {
        composer.chats.interceptCommandPath("/api/banking/access-requests/current", "GET") {
            jsonResponse(status.toWireJson())
        }
        composer.chats.interceptCommandPath("/api/banking/workspace/connect-sessions", "POST") {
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
                    session =
                        BankingSession(
                            BANK_SESSION,
                            BankingSessionMode.CONNECT,
                            BankingSessionStatus.PENDING,
                            null,
                        ),
                )
            jsonResponse(
                buildJsonObject {
                    put("sessionId", BANK_SESSION)
                    put("url", connectUrl)
                }
                    .toString(),
            )
        }
    }

    override fun close() = composer.close()
}
