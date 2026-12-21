package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.jsonResponse
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal const val BANK_CHAT_ID = "0195c3f0-0000-7000-8000-000000000001"
internal const val BANK_ACCOUNT = "77777777-7777-4777-8777-777777777777"
internal const val BANK_REPAIR_ACCOUNT = "88888888-8888-4888-8888-888888888888"
internal const val BANK_CONNECTION = "99999999-9999-4999-8999-999999999999"
internal const val BANK_SESSION = "66666666-6666-4666-8666-666666666666"
internal const val BANK_REASON = "Review this month’s cash flow"
internal val bankingRequest =
    BankingAccessRequest(BANK_CHAT_ID, BANK_REASON, "Continue the cash flow review")
internal val bankingUrl =
    "/banking/access?reason=Review+this+month%E2%80%99s+cash+flow&threadId=$BANK_CHAT_ID&callbackPrompt=Continue+the+cash+flow+review"

internal fun bankingStatusFixture(
    connected: Boolean = true,
    granted: Boolean = false,
    repair: Boolean = false,
    pending: Boolean = false,
): BankingWorkspaceSnapshot =
    BankingWorkspaceSnapshot(
        connection =
            if (connected) {
                BankingConnection(
                    id = BANK_CONNECTION,
                    status =
                        if (repair) BankingConnectionStatus.REPAIR_REQUIRED
                        else BankingConnectionStatus.ACTIVE,
                    accounts =
                        listOf(
                            BankingAccount(
                                id = BANK_ACCOUNT,
                                name = "Business checking",
                                institutionName = "Example Bank",
                                type = "Checking",
                                last4 = "0123",
                                repairRequired = false,
                            ),
                        ) +
                            if (repair) {
                                listOf(
                                    BankingAccount(
                                        id = BANK_REPAIR_ACCOUNT,
                                        name = "Savings",
                                        institutionName = "Other Bank",
                                        type = "Savings",
                                        last4 = "4567",
                                        repairRequired = true,
                                    ),
                                )
                            } else {
                                emptyList()
                            },
                    repairInstitutions =
                        if (repair) {
                            listOf(
                                BankingRepairInstitution(
                                    institutionLoginId = "institution-login",
                                    institutionName = "Other Bank",
                                ),
                            )
                        } else {
                            emptyList()
                        },
                )
            } else {
                null
            },
        session =
            if (pending) {
                BankingSession(
                    id = BANK_SESSION,
                    mode = BankingSessionMode.CONNECT,
                    status = BankingSessionStatus.PENDING,
                    institutionLoginId = null,
                )
            } else {
                null
            },
        grant =
            if (granted) {
                BankingGrant(
                    status = BankingGrantStatus.ACTIVE,
                    accountIds = listOf(BANK_ACCOUNT),
                    purpose = BANK_REASON,
                    expiresAt = (Clock.System.now() + 1.days).toString(),
                )
            } else {
                null
            },
    )

internal fun BankingWorkspaceSnapshot.toWireJson(): String = buildJsonObject {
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

internal data class SavedGrantPayload(
    val accountIds: List<String>,
    val duration: BankingGrantDuration,
    val purpose: String,
)

internal data class SentFollowup(
    val threadId: String,
    val actionId: String,
    val prompt: String,
    val sortEventId: String,
)

internal class FakeBankingContinuation : ConversationActionContinuation {
    private val receipts = MutableStateFlow<Map<Pair<String, String>, FollowupDelivery>>(emptyMap())
    val sent = CopyOnWriteArrayList<SentFollowup>()
    val attempts = AtomicInteger()

    @Volatile var failWith: ApiFailure? = null
    @Volatile var onSend: (suspend () -> Unit)? = null

    val inputs: Map<String, SentFollowup>
        get() = sent.associateBy { it.actionId }

    fun record(threadId: String, actionId: String, delivery: FollowupDelivery) {
        receipts.update { it + ((threadId to actionId) to delivery) }
    }

    fun clearRecorded() {
        receipts.value = emptyMap()
    }

    fun failWithUnavailable() {
        failWith =
            ApiFailure.Http(
                status = 503,
                code = "SERVICE_UNAVAILABLE",
                serverMessage = "Unavailable",
                retryAfterSeconds = null,
            )
    }

    override fun recorded(threadId: String, actionId: String): FollowupDelivery? =
        receipts.value[threadId to actionId]

    override fun observeRecorded(threadId: String, actionId: String): Flow<FollowupDelivery?> =
        receipts.map { it[threadId to actionId] }.distinctUntilChanged()

    override suspend fun send(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String,
    ): FollowupDelivery {
        recorded(threadId, actionId)?.let {
            return it
        }
        attempts.incrementAndGet()
        onSend?.invoke()
        failWith?.let { throw it }
        sent += SentFollowup(threadId, actionId, prompt, sortEventId)
        return recorded(threadId, actionId) ?: FollowupDelivery.Sent
    }
}

internal class BankingTestServer(
    reverify: suspend () -> Unit = {},
) : Closeable {
    private val server = MockWebServer()
    private val transport: ApiTransport
    val service: BankingActionService
    val continuation = FakeBankingContinuation()

    @Volatile var status = bankingStatusFixture()
    @Volatile var readStatus = 200
    @Volatile var readErrorCode = "FORBIDDEN"
    @Volatile var mutationStatus = 200
    @Volatile var applyBeforeFailure = false
    @Volatile var connectUrl = "https://connect.finicity.com/fixture"
    @Volatile var beforeRead: () -> Unit = {}
    @Volatile var beforeWrite: () -> Unit = {}
    val requests = CopyOnWriteArrayList<RecordedRequest>()

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (!path.startsWith("/api/banking/")) {
                        return MockResponse().setResponseCode(404)
                    }
                    requests += request
                    if (request.method == "GET") {
                        beforeRead()
                        if (readStatus != 200) {
                            return jsonResponse(
                                    """{"error":{"code":"$readErrorCode","message":"Unavailable"}}""",
                                )
                                .setResponseCode(readStatus)
                        }
                        return jsonResponse(status.toWireJson())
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
                                val parsed = parseSavedGrant(request.body.clone().readUtf8())
                                val lifetime =
                                    when (parsed.duration) {
                                        BankingGrantDuration.VALUE_1H -> 1.hours
                                        BankingGrantDuration.VALUE_24H -> 24.hours
                                        BankingGrantDuration.VALUE_7D -> 7.days
                                        BankingGrantDuration.VALUE_30D -> 30.days
                                    }
                                status =
                                    status.copy(
                                        grant =
                                            BankingGrant(
                                                status = BankingGrantStatus.ACTIVE,
                                                accountIds = parsed.accountIds,
                                                purpose = parsed.purpose,
                                                expiresAt =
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
                                                    id = BANK_CONNECTION,
                                                    status = BankingConnectionStatus.ACTIVE,
                                                    accounts = emptyList(),
                                                    repairInstitutions = emptyList(),
                                                ),
                                        session = bankingStatusFixture(pending = true).session,
                                    )
                        }
                    }
                    if (mutationStatus != 200) {
                        return jsonResponse(
                                if (mutationStatus == 403)
                                    """{"error":{"code":"FORBIDDEN","message":"Banking is not enabled"}}"""
                                else
                                    """{"error":{"code":"REQUEST_FAILED","message":"Request failed"}}""",
                            )
                            .setResponseCode(mutationStatus)
                    }
                    return if (path.endsWith("/connect-sessions")) {
                        jsonResponse(
                            buildJsonObject {
                                put("sessionId", BANK_SESSION)
                                put("url", connectUrl)
                            }
                                .toString(),
                        )
                    } else {
                        jsonResponse(status.toWireJson())
                    }
                }
            }
        server.start()
        transport =
            ApiTransport(
                server.url("/"),
                WorkspaceTokenProvider { "test-token" },
                version = "0.1.0",
                allowLoopbackCleartext = true,
            )
        service = CanonicalBankingActionService(transport, reverify)
    }

    fun addSecondAccount(name: String) {
        val connection = checkNotNull(status.connection)
        val extra = connection.accounts.first().copy(id = BANK_REPAIR_ACCOUNT, name = name)
        status = status.copy(connection = connection.copy(accounts = connection.accounts + extra))
    }

    fun savedGrant(): SavedGrantPayload =
        parseSavedGrant(
            requests.single { it.path == "/api/banking/workspace/grant" }.body.clone().readUtf8(),
        )

    override fun close() {
        val transportResult = runCatching { transport.close() }
        val serverResult = runCatching { server.close() }
        transportResult.getOrThrow()
        serverResult.getOrThrow()
    }
}

private fun parseSavedGrant(raw: String): SavedGrantPayload {
    val obj = Json.parseToJsonElement(raw).jsonObject
    val accountIds = obj.getValue("accountIds").jsonArray.map { it.jsonPrimitive.content }
    val duration =
        when (val wire = obj.getValue("duration").jsonPrimitive.content) {
            "1h" -> BankingGrantDuration.VALUE_1H
            "24h" -> BankingGrantDuration.VALUE_24H
            "7d" -> BankingGrantDuration.VALUE_7D
            "30d" -> BankingGrantDuration.VALUE_30D
            else -> error("Unexpected duration: $wire")
        }
    val purpose = obj.getValue("purpose").jsonPrimitive.content
    return SavedGrantPayload(accountIds, duration, purpose)
}

internal class BankingTestGate(count: Int = 1, private val timeoutSeconds: Long = 5) {
    private val remaining = AtomicInteger(count)
    private val entered = CompletableDeferred<Unit>()
    private val enteredLatch = CountDownLatch(count)
    private val release = CountDownLatch(1)

    fun hold() {
        enteredLatch.countDown()
        if (remaining.decrementAndGet() <= 0) entered.complete(Unit)
        assertTrue(
            "Gate was not released before timeout",
            release.await(timeoutSeconds, TimeUnit.SECONDS),
        )
    }

    suspend fun awaitEntered() = entered.await()

    fun awaitEnteredBlocking() {
        assertTrue(enteredLatch.await(5, TimeUnit.SECONDS))
    }

    fun isEntered(): Boolean = enteredLatch.count == 0L

    fun open() = release.countDown()
}

internal suspend fun withBankingGate(
    count: Int = 1,
    block: suspend (BankingTestGate) -> Unit,
) {
    val gate = BankingTestGate(count)
    try {
        block(gate)
    } finally {
        gate.open()
    }
}

internal fun SemanticsNodeInteraction.assertTextColor(expected: Color) {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    val layout = layouts.single().layoutInput
    assertEquals(layout.text.text, expected, layout.style.color)
}

internal inline fun withTouchModeDisabled(block: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.setInTouchMode(false)
    try {
        block()
    } finally {
        instrumentation.resetInTouchMode()
    }
}

internal inline fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withKeyboardInput(
    recreate: Boolean = true,
    block: () -> Unit,
) = withTouchModeDisabled {
    if (recreate) activityRule.scenario.recreate()
    block()
}
