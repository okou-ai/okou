package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConversationConnectorAuthorization as Authorization
import ai.okou.android.chat.ConversationUiState as UiState
import ai.okou.android.chat.ExternalConversationActionBlock as Block
import ai.okou.android.chat.FollowupState as Followup
import ai.okou.android.connectors.*
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*

internal fun AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>
    .withConnectorApi(
    includeGrantExamples: Boolean = false,
    block: ConnectorConversationFixture.(ConnectorApiFixture) -> Unit,
): Unit =
    ConnectorApiFixture(includeGrantExamples = includeGrantExamples).use { api ->
        withViewModels("connector conversation") { models ->
            ConnectorConversationFixture(this, models, api.service).block(api)
        }
    }

internal fun AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>
    .withConnectorServer(dispatcher: Dispatcher, block: ConnectorConversationFixture.() -> Unit) {
    withMockConnectorService({ it.dispatcher = dispatcher }) { _, service ->
        withViewModels("connector conversation") { models ->
            ConnectorConversationFixture(this, models, service).block()
        }
    }
}

internal fun calendarCard(threadId: String, connectionId: String? = null): Block.Connector {
    val path = if (connectionId == null) "connect" else "reconnect/$connectionId"
    val action = ConnectorConversationAction.Authorize(CONNECTOR_CALENDAR, connectionId)
    val originalUrl = "/connectors/$CONNECTOR_CALENDAR/$path?threadId=$threadId"
    return Block.Connector(originalUrl, ConnectorConversationRequest(threadId, null, action))
}

internal class ConnectorConversationFixture(
    private val rule:
        AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>,
    private val models: ComposeTestModels,
    private val service: ConnectorService,
) {
    fun renderConversation(
        send: (SendRequestVariant1) -> AcceptedInput = { error("No callback") },
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<UiState>? = null,
        dark: Boolean = false,
        lifecycleOwner: LifecycleOwner = rule.activity,
        content: @Composable () -> Unit,
    ) {
        val composer = TestChatComposerService(onSend = send)
        val auth =
            models.create("authorization") {
                ConnectorModel(service, authorized = { true }, sessionFailure = { throw it })
            }
        val cards =
            models.create("cards") {
                val overlays = ConversationCardOverlaySlot()
                val overlay = Authorization(auth, overlays)
                ConversationActionCards.forTesting(invalidations, overlays) { scope ->
                    val continuation = ChatActionContinuation(composer, history)
                    val connectorCardStores =
                        ConnectorCardStores(service, continuation, overlay, {}, { throw it }, scope)
                    ConversationActionCardStores(connectors = connectorCardStores)
                }
            }
        rule.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides lifecycleOwner,
                *conversationActionCardLocals(cards),
            ) {
                OkouTheme(dark = dark) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }

    fun renderCard(
        block: Block.Connector,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<UiState>? = null,
        dark: Boolean = false,
        send: (SendRequestVariant1) -> AcceptedInput = { error("No callback") },
    ) {
        renderConversation(send, invalidations, history, dark) {
            ConnectorConversationCard(block, "assistant-message", Modifier)
        }
    }
}

// Dispatch on test Main without advancing the sign-in deadline while real HTTP is in flight.
private object GmailSignInDispatcher : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) =
        Dispatchers.Main.dispatch(context, block)
}

internal class ConnectorModelEnv(val stores: ConnectorCardStores, val overlay: Authorization) {
    suspend fun authorizeGmail(reconnectId: String?) =
        withContext(GmailSignInDispatcher) { overlay.authorizeGmail(reconnectId) }

    val policy: ConnectorPolicyApprovalStore
        get() = stores.policy

    val auth: ConnectorAuthorizationCardStore
        get() = stores.authorization
}

internal inline fun withMockConnectorService(
    configure: (MockWebServer) -> Unit,
    block: (MockWebServer, ConnectorService) -> Unit,
): Unit =
    MockWebServer().use { server ->
        configure(server)
        server.start()
        server
            .testApiTransport("1.0.0") { "fixture-token" }
            .use { transport -> block(server, ConnectorService(transport) {}) }
    }

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.withConnectorModelEnv(
    service: ConnectorService,
    composer: ChatComposerService = TestChatComposerService(),
    clock: Clock = Clock.System,
    monotonicClock: TimeSource = TimeSource.Monotonic,
    invalidations: Flow<ChatChanges> = emptyFlow(),
    history: MutableStateFlow<UiState>? = null,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    onPermissionsChanged: (String) -> Unit = {},
    onError: (Throwable) -> Unit = { throw it },
    verify: suspend (ConnectorModelEnv) -> Unit,
) =
    withTestMain(StandardTestDispatcher(testScheduler)) {
        val store = ViewModelStore()
        val jobs = mutableListOf<Job>()
        try {
            val auth =
                ConnectorModel(
                    service,
                    authorized = { true },
                    snapshotClock = TimeSource.Monotonic,
                    sessionFailure = { throw it },
                )
            store.put("auth", auth)
            jobs += auth.viewModelScope.coroutineContext.job
            val overlays = ConversationCardOverlaySlot()
            val overlay = Authorization(auth, overlays)
            val cards =
                ConversationActionCards.forTesting(invalidations, overlays) { scope ->
                    val connectorCardStores =
                        ConnectorCardStores(
                            service,
                            ChatActionContinuation(composer, history),
                            overlay,
                            {},
                            onError,
                            scope = scope,
                            clock = clock,
                            monotonicClock = monotonicClock,
                            permissionInvalidations = permissionInvalidations,
                            onPermissionsChanged = onPermissionsChanged,
                        )
                    ConversationActionCardStores(connectors = connectorCardStores)
                }
            store.put("conversation", cards)
            jobs += cards.viewModelScope.coroutineContext.job
            verify(ConnectorModelEnv(checkNotNull(cards.connectors), overlay))
        } finally {
            try {
                store.clear()
            } finally {
                cancelAndJoinFixtureJobs(jobs)
            }
        }
    }

internal suspend fun <T> StateFlow<Map<String, T>>.awaitConnectorEntry(
    id: String,
    predicate: (T) -> Boolean,
): T = first { it[id]?.let(predicate) == true }.getValue(id)

internal suspend fun <T : ConnectorCardEntry> StateFlow<Map<String, T>>.awaitConnectorPhase(
    id: String,
    phase: Phase,
): T = awaitConnectorEntry(id) { it.phase == phase }

internal suspend fun <T : ConnectorCardEntry> StateFlow<Map<String, T>>.awaitConnectorFollowup(
    id: String,
    followup: Followup,
): T = awaitConnectorEntry(id) { it.followup == followup }

internal const val CUSTOM_TEST_CONNECTOR_ID = "44444444-4444-4444-8444-444444444444"
internal const val CUSTOM_TEST_SECOND_CONNECTOR_ID = "66666666-6666-4666-8666-666666666666"
internal const val CUSTOM_TEST_CONNECTION_ID = "33333333-3333-4333-8333-333333333333"
internal const val CUSTOM_TEST_SECOND_CONNECTION_ID = "55555555-5555-4555-8555-555555555555"

internal data class CustomAccountFixture(
    val id: String,
    val displayName: String,
    val connected: Boolean,
    val missingRequiredFields: List<String> = emptyList(),
    val configuredFieldKeys: List<String> = emptyList(),
    val externalEmail: String? = null,
    val connectorId: String? = null,
)

internal class CustomConnectorTestApi(
    private val customId: String = CUSTOM_TEST_CONNECTOR_ID,
    private val secondCustomId: String = CUSTOM_TEST_SECOND_CONNECTOR_ID,
    private val connectionId: String = CUSTOM_TEST_CONNECTION_ID,
    private val secondConnectionId: String = CUSTOM_TEST_SECOND_CONNECTION_ID,
    private val authMode: String = "manual",
    private val fieldsJson: String =
        """[{"key":"api_token","label":"API Token","kind":"secret","required":true},{"key":"base_url","label":"Base URL","kind":"variable","required":false}]""",
    private val iconDataUrl: String? = null,
    private val providerAdapter: String? = null,
    @Volatile var managedConnected: Boolean = false,
    @Volatile var managedConnectedAccountId: String = connectionId,
    private val managedMissingRequiredFields: List<String> = emptyList(),
    private val managedConfiguredFieldKeys: List<String> = emptyList(),
    private val accountTargetConnectorId: String = customId,
    private val oauthStartResult: String = "authorization",
    private val oauthAttemptId: String = "attempt-123",
    private val oauthCompletion404Count: Int = 0,
    private val firstOauthCompletionGate: CountDownLatch? = null,
    private val includeSecondConnectorWithBadIcon: Boolean = false,
    private val initialAccounts: MutableList<CustomAccountFixture> = mutableListOf(),
    @Volatile var defaultConnectionId: String? = null,
    @Volatile var failValuesWriteStatus: Int? = null,
    @Volatile var failConnectionsReadStatus: Int? = null,
    @Volatile var failListStatus: Int? = null,
    private val failListRetryAfter: String? = null,
    @Volatile var failGetStatus: Int? = null,
    private val failGetRetryAfter: String? = null,
    @Volatile var getResponseIdOverride: String? = null,
) : Dispatcher() {
    @Volatile var displayName: String = "Internal CRM"
    val valuesWriteBodies = CopyOnWriteArrayList<String>()
    val oauthStartBodies = CopyOnWriteArrayList<String>()
    val oauthStartNativeCallbackHeaders = CopyOnWriteArrayList<String?>()
    val oauthCompletionRequests = AtomicInteger()
    val firstOauthCompletionStarted = CountDownLatch(1)
    val connectionsReadCount = AtomicInteger()
    val listReadCount = AtomicInteger()
    val getReadPaths = CopyOnWriteArrayList<String>()

    private fun List<String>.jsonStrings() = joinToString(",") { """"$it"""" }

    private fun markConnected(id: String) {
        if (providerAdapter != null) managedConnected = true else upsertConnectedAccount(id)
    }

    private fun connectorObjectJson(
        extraFields: String = "",
        idOverride: String = customId,
    ): String {
        val icon = iconDataUrl?.let { """"$it"""" } ?: "null"
        val oauthConfig =
            if (providerAdapter != null)
                """{"providerAdapter":"$providerAdapter","clientId":"client-id","authorizationUrl":"https://provider.example/oauth/authorize","tokenUrl":"https://provider.example/oauth/token","tokenEndpointAuthMethod":"client_secret_post","pkceMethod":"S256","scopes":["read"],"authorizationParams":{}}"""
            else "null"
        val managedFields =
            if (providerAdapter != null) {
                val accId = if (managedConnected) """"$managedConnectedAccountId"""" else "null"
                val missing =
                    if (managedConnected) "" else managedMissingRequiredFields.jsonStrings()
                val configured = managedConfiguredFieldKeys.jsonStrings()
                ""","connected":$managedConnected,"connectedAccountId":$accId,"missingRequiredFields":[$missing],"configuredFieldKeys":[$configured]"""
            } else ""
        return """{"id":"$idOverride","updatedAt":"2026-12-14T00:00:00.000Z","slug":"_crm","displayName":"$displayName","kind":"http","prefixTemplates":["https://api.example.com"],"iconDataUrl":$icon,"authMode":"$authMode","oauthConfig":$oauthConfig,"fields":$fieldsJson,"headerInjections":[],"queryInjections":[]$managedFields$extraFields}"""
    }

    private fun secondConnectorObjectJson(): String =
        """{"id":"$secondCustomId","updatedAt":"2026-12-14T00:00:00.000Z","slug":"_fallback","displayName":"Fallback CRM","kind":"http","prefixTemplates":["https://api.example.com"],"iconDataUrl":"data:image/png;base64,not-a-png","authMode":"manual","fields":[],"headerInjections":[],"queryInjections":[]}"""

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = checkNotNull(request.requestUrl)
        val path = url.encodedPath
        return when {
            path == "/api/custom-connectors" && request.method == "GET" -> {
                listReadCount.incrementAndGet()
                failListStatus?.let { httpStatusResponse(it, failListRetryAfter) }
                    ?: run {
                        val first = connectorObjectJson()
                        val list =
                            if (includeSecondConnectorWithBadIcon) {
                                "$first,${secondConnectorObjectJson()}"
                            } else first
                        """{"connectors":[$list]}""".toJsonResponse()
                    }
            }
            path == "/api/custom-connectors/$customId" && request.method == "GET" -> {
                getReadPaths += path
                failGetStatus?.let { httpStatusResponse(it, failGetRetryAfter) }
                    ?: connectorObjectJson(idOverride = getResponseIdOverride ?: customId)
                        .toJsonResponse()
            }
            path == "/api/custom-connectors/$secondCustomId" && request.method == "GET" -> {
                getReadPaths += path
                failGetStatus?.let { httpStatusResponse(it, failGetRetryAfter) }
                    ?: if (includeSecondConnectorWithBadIcon) {
                        secondConnectorObjectJson().toJsonResponse()
                    } else {
                        httpStatusResponse(404)
                    }
            }
            path.startsWith("/api/custom-connectors/") &&
                path.count { it == '/' } == 3 &&
                request.method == "GET" -> {
                getReadPaths += path
                failGetStatus?.let { httpStatusResponse(it, failGetRetryAfter) }
                    ?: httpStatusResponse(404)
            }
            path == "/api/connector-accounts/connections" && request.method == "GET" -> {
                connectionsReadCount.incrementAndGet()
                failConnectionsReadStatus?.let { httpStatusResponse(it) }
                    ?: run {
                        val accountsJson = initialAccounts.joinToString(",") { accountJson(it) }
                        val defaultJson =
                            defaultConnectionId
                                ?.let { id -> initialAccounts.firstOrNull { it.id == id } }
                                ?.let(::accountJson) ?: "null"
                        """{"connections":[$accountsJson],"nextCursor":null,"defaultConnection":$defaultJson}"""
                            .toJsonResponse()
                    }
            }
            path.startsWith("/api/connector-accounts/") &&
                !path.startsWith("/api/connector-accounts/oauth-completions/") &&
                request.method == "GET" ->
                failConnectionsReadStatus?.let { httpStatusResponse(it) }
                    ?: initialAccounts
                        .firstOrNull { it.id == path.removePrefix("/api/connector-accounts/") }
                        ?.let { accountJson(it).toJsonResponse() }
                    ?: httpStatusResponse(404)
            path == "/api/custom-connectors/$customId/values" && request.method == "PUT" -> {
                val body = request.body.readUtf8()
                valuesWriteBodies += body
                failValuesWriteStatus?.let { httpStatusResponse(it) }
                    ?: run {
                        val account = parseJsonObject(body)["account"]?.jsonObject
                        val targetId =
                            account?.get("connectionId")?.jsonPrimitive?.content ?: connectionId
                        markConnected(targetId)
                        connectorObjectJson(""","connectionId":"$targetId"""").toJsonResponse()
                    }
            }
            path == "/api/custom-connectors/$customId/oauth2/start" && request.method == "POST" -> {
                oauthStartNativeCallbackHeaders +=
                    request.getHeader("x-okou-native-connector-callback")
                oauthStartBodies += request.body.readUtf8()
                if (oauthStartResult == "connected") {
                    markConnected(connectionId)
                    """{"result":"connected","connector":${connectorObjectJson()},"connectionId":"$connectionId"}"""
                        .toJsonResponse()
                } else {
                    """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"$oauthAttemptId"}"""
                        .toJsonResponse()
                }
            }
            path == "/api/connector-accounts/oauth-completions/$oauthAttemptId" &&
                request.method == "GET" -> {
                assertEquals("custom", url.queryParameter("kind"))
                assertEquals(customId, url.queryParameter("customConnectorId"))
                val attempt = oauthCompletionRequests.incrementAndGet()
                if (attempt == 1) {
                    firstOauthCompletionStarted.countDown()
                    firstOauthCompletionGate?.await()
                }
                if (attempt <= oauthCompletion404Count) {
                    httpStatusResponse(404)
                } else {
                    upsertConnectedAccount(connectionId)
                    """{"connectionId":"$connectionId"}""".toJsonResponse()
                }
            }
            path == "/api/connector-account-access/policies" && request.method == "GET" -> {
                val target =
                    if (url.queryParameter("customConnectorId") == secondCustomId)
                        secondConnectionId
                    else connectionId
                """[{"connectionId":"$target","allowed":false,"enabled":false,"expiresAt":null}]"""
                    .toJsonResponse()
            }
            path == "/api/connector-account-access/$connectionId/approve" &&
                request.method == "POST" ->
                """{"connectionId":"$connectionId","allowed":true,"enabled":true,"expiresAt":"2099-01-01T00:00:00Z"}"""
                    .toJsonResponse()
            else -> httpStatusResponse(404)
        }
    }

    private fun upsertConnectedAccount(id: String) {
        val idx = initialAccounts.indexOfFirst { it.id == id }
        val updated =
            CustomAccountFixture(
                id,
                if (idx >= 0) initialAccounts[idx].displayName else "Connected CRM",
                connected = true,
            )
        if (idx >= 0) initialAccounts[idx] = updated else initialAccounts += updated
        if (defaultConnectionId == null) defaultConnectionId = id
    }

    private fun accountJson(account: CustomAccountFixture): String {
        val status = if (account.connected) "connected" else "reconnect-required"
        val missing = if (account.connected) "" else account.missingRequiredFields.jsonStrings()
        val configured = account.configuredFieldKeys.jsonStrings()
        val emailJson = account.externalEmail?.let { """"$it"""" } ?: "null"
        val targetConnectorId = account.connectorId ?: accountTargetConnectorId
        return """{"id":"${account.id}","target":{"kind":"custom","customConnectorId":"$targetConnectorId"},"authMethod":"$authMode","displayName":"${account.displayName}","isDefault":${account.id == defaultConnectionId},"externalId":null,"externalUsername":null,"externalEmail":$emailJson,"oauthScopes":null,"connectionStatus":"$status","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","missingRequiredFields":[$missing],"configuredFieldKeys":[$configured]}"""
    }
}
