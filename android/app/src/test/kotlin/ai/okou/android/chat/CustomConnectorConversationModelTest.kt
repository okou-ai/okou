package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL as VALID_ICON
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction as CardAction
import ai.okou.android.chat.ConnectorConversationRequest as CardRequest
import ai.okou.android.chat.CustomConnectorTestApi as TestApi
import ai.okou.android.connectors.*
import ai.okou.android.connectors.CustomConnectorAuthorizationStep as AuthorizationStep
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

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
        return """{"id":"$idOverride","slug":"_crm","displayName":"$displayName","kind":"http","prefixTemplates":["https://api.example.com"],"iconDataUrl":$icon,"authMode":"$authMode","oauthConfig":$oauthConfig,"fields":$fieldsJson,"headerInjections":[],"queryInjections":[]$managedFields$extraFields}"""
    }

    private fun secondConnectorObjectJson(): String =
        """{"id":"$secondCustomId","slug":"_fallback","displayName":"Fallback CRM","kind":"http","prefixTemplates":["https://api.example.com"],"iconDataUrl":"data:image/png;base64,not-a-png","authMode":"manual","fields":[],"headerInjections":[],"queryInjections":[]}"""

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

@OptIn(ExperimentalCoroutinesApi::class)
class CustomConnectorConversationModelTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val customId = CUSTOM_TEST_CONNECTOR_ID
    private val connectionId = CUSTOM_TEST_CONNECTION_ID
    private val secondConnectionId = CUSTOM_TEST_SECOND_CONNECTION_ID

    @Test
    fun manualAddNormalizesValuesVerifiesReadbackSendsFollowupAndKeepsSecretsOutOfRecovery() =
        runCustomTest(TestApi(iconDataUrl = VALID_ICON)) {
            val id = "custom-manual-add"
            val entry = openCustomAuth(id, connectRequest("Continue with CRM"))
            assertEquals("Internal CRM", entry.customConnector?.displayName)
            assertEquals(VALID_ICON, entry.customConnector?.iconDataUrl)

            customAuth.submitValues(
                mapOf(
                    "api_token" to "\n  Bearer sk-live 9876 \t ",
                    "base_url" to "  https://crm.internal.example  ",
                ),
            )
            awaitFollowup(id, FollowupState.Sent)

            val writeBody = parseJsonObject(api.valuesWriteBodies.single())
            val writeAccount = writeBody.getValue("account").jsonObject
            assertEquals("add", writeAccount.str("intent"))
            assertNull(writeAccount["connectionId"])
            val submitted =
                writeBody.getValue("values").jsonArray.associate {
                    val obj = it.jsonObject
                    obj.str("key") to (obj.str("kind") to obj.str("value"))
                }
            assertEquals("secret" to "Bearer sk-live 9876", submitted["api_token"])
            assertEquals("variable" to "https://crm.internal.example", submitted["base_url"])

            assertEquals("Continue with CRM", sent.single().prompt)
            assertEquals(id, sent.single().clientEventId)
            assertFalse(model.entries.value.toString().contains("Bearer sk-live 9876"))
        }

    @Test
    fun noneAuthModeWithNoFieldsSubmitsEmptyValuesAndSettles() =
        runCustomTest(TestApi(authMode = "none", fieldsJson = "[]")) {
            val id = "custom-none-add"
            openCustomAuth(id, connectRequest())
            customAuth.submitValues(emptyMap())
            awaitPhase(id, Phase.Applied)

            val writeBody = parseJsonObject(api.valuesWriteBodies.single())
            assertEquals("add", accountIntent(writeBody))
            assertEquals(0, writeBody.getValue("values").jsonArray.size)
        }

    @Test
    fun oauthAuthorizationSendsAndroidNativeCallbackHeaderRetries404CompletionAndCompletes() =
        runCustomTest(TestApi(authMode = "oauth", fieldsJson = "[]", oauthCompletion404Count = 1)) {
            val id = "custom-oauth-add"
            openCustomAuth(id, connectRequest("Resume after OAuth"))
            customAuth.startOAuth()
            val browser = customAuth.state.first { it?.step is AuthorizationStep.Browser }
            assertTrue(browser?.step is AuthorizationStep.Browser)
            val expected = listOf<String?>("android-https")
            assertEquals(expected, api.oauthStartNativeCallbackHeaders.toList())
            assertEquals("add", accountIntent(parseJsonObject(api.oauthStartBodies.single())))

            customAuth.openBrowser { true }
            assertFalse(
                customAuth.onNativeAuthorizationReturn("00000000-0000-4000-8000-000000000000"),
            )
            assertTrue(customAuth.onNativeAuthorizationReturn("attempt-123"))
            scope.runCurrent()
            scope.advanceTimeBy(750.milliseconds)
            scope.runCurrent()
            awaitFollowup(id, FollowupState.Sent)

            assertEquals(2, api.oauthCompletionRequests.get())
            assertEquals("Resume after OAuth", sent.single().prompt)
        }

    @Test
    fun nativeAuthorizationReturnDuringInFlight404CheckTriggersImmediateFollowupCheck() {
        val firstCheckGate = CountDownLatch(1)
        runCustomTest(
            TestApi(
                authMode = "oauth",
                fieldsJson = "[]",
                oauthCompletion404Count = 2,
                firstOauthCompletionGate = firstCheckGate,
            ),
        ) {
            releaseLatches(firstCheckGate) {
                val id = "custom-oauth-in-flight-return"
                openCustomAuth(id, connectRequest("Resume after in-flight return"))
                customAuth.startOAuth()
                customAuth.state.first { it?.step is AuthorizationStep.Browser }
                customAuth.openBrowser { true }

                customAuth.checkAuthorization()
                scope.runCurrent()
                withContext(Dispatchers.IO) {
                    assertTrue(api.firstOauthCompletionStarted.await(10, TimeUnit.SECONDS))
                }
                assertTrue(customAuth.state.value?.busy == true)
                assertEquals(1, api.oauthCompletionRequests.get())

                assertTrue(customAuth.onNativeAuthorizationReturn("ATTEMPT-123"))
            }
            awaitFollowup("custom-oauth-in-flight-return", FollowupState.Sent)

            assertEquals(3, api.oauthCompletionRequests.get())
            assertEquals("Resume after in-flight return", sent.single().prompt)
        }
    }

    @Test
    fun automaticOAuthImmediateConnectedReconcilesWithoutOpeningBrowser() =
        runCustomTest(
            TestApi(authMode = "automatic", fieldsJson = "[]", oauthStartResult = "connected"),
        ) {
            val id = "custom-auto-add"
            openCustomAuth(id, connectRequest("Continue automatic"))
            customAuth.startOAuth()
            awaitFollowup(id, FollowupState.Sent)

            assertEquals(0, api.oauthCompletionRequests.get())
            assertEquals("Continue automatic", sent.single().prompt)
        }

    @Test
    fun customConnectWithUnhealthyDefaultReauthorizesItAndSendsFollowup() =
        runCustomTest(
            TestApi(
                initialAccounts = unhealthyAccounts("Primary CRM"),
                defaultConnectionId = connectionId,
            ),
        ) {
            val id = "custom-unhealthy-default"
            val opened = openCustomState(id, connectRequest("Continue after default check"))
            assertEquals(connectionId, opened?.connectionId)
            assertEquals(listOf("api_token"), opened?.missingRequiredFields)
            assertEquals(listOf("base_url"), opened?.configuredFieldKeys)

            customAuth.submitValues(mapOf("api_token" to "refreshed-token"))
            assertEquals(Phase.Applied, awaitFollowup(id, FollowupState.Sent).phase)
            assertEquals(listOf("Continue after default check"), sent.map { it.prompt })
        }

    @Test
    fun customReconnectTargetsExactConnectionIdWithMissingRequiredFields() =
        runCustomTest(
            TestApi(
                includeSecondConnectorWithBadIcon = true,
                initialAccounts = unhealthyAccounts("Expired CRM"),
            ),
        ) {
            val id = "custom-reconnect"
            val authState = openCustomState(id, reconnectRequest("Resume reconnect"))
            assertEquals(connectionId, authState?.connectionId)
            assertEquals("Expired CRM", authState?.accountLabel)
            assertEquals(listOf("api_token"), authState?.missingRequiredFields)
            assertEquals(listOf("base_url"), authState?.configuredFieldKeys)
            assertEquals(0, api.listReadCount.get())
            assertEquals(listOf("/api/custom-connectors/$customId"), api.getReadPaths.toList())

            customAuth.submitValues(mapOf("api_token" to "new-secret"))
            awaitFollowup(id, FollowupState.Sent)

            val writeAccount =
                parseJsonObject(api.valuesWriteBodies.single()).getValue("account").jsonObject
            assertEquals("reconnect", writeAccount.str("intent"))
            assertEquals(connectionId, writeAccount.str("connectionId"))
            assertEquals("Resume reconnect", sent.single().prompt)
            assertEquals(0, api.listReadCount.get())
            assertEquals(
                listOf("/api/custom-connectors/$customId", "/api/custom-connectors/$customId"),
                api.getReadPaths.toList(),
            )
        }

    @Test
    fun retryUsesTheVerifiedReconnectTargetWithoutResubmittingValues() {
        val attempts = mutableListOf<String>()
        runCustomTest(
            TestApi(initialAccounts = unhealthyAccounts("Expired CRM")),
            send = { request ->
                attempts += checkNotNull(request.clientEventId)
                if (attempts.size == 1) throw ApiFailure.Http(503, null, null, null)
                AcceptedInput(threadId)
            },
        ) {
            val id = "custom-reconnect-retry"
            openCustomState(id, reconnectRequest("Continue"))
            customAuth.submitValues(mapOf("api_token" to "new-secret"))
            awaitFollowup(id, FollowupState.Failed)
            api.defaultConnectionId = null
            model.retryFollowup(id)
            assertEquals(connectionId, awaitFollowup(id, FollowupState.Sent).customAccount?.id)
            assertEquals(listOf(id, id), attempts)
            assertEquals(1, api.valuesWriteBodies.size)
            assertNull(model.authorizing.value)
        }
    }

    @Test
    fun integrationManagedReconnectIsUnavailableAndConnectUsesManagedStatusOnly() =
        runCustomTest(
            TestApi(
                authMode = "oauth",
                fieldsJson = "[]",
                providerAdapter = "feishu",
                oauthStartResult = "connected",
                includeSecondConnectorWithBadIcon = true,
            ),
        ) {
            val reconnectId = "feishu-reconnect"
            model.activate(reconnectId, reconnectRequest("Reconnect Feishu"))
            awaitPhase(reconnectId, Phase.Unavailable)
            model.deactivate(reconnectId)
            assertEquals(0, api.connectionsReadCount.get())
            assertEquals(0, api.listReadCount.get())
            assertEquals(listOf("/api/custom-connectors/$customId"), api.getReadPaths.toList())

            val connectId = "feishu-connect"
            openReady(connectId, connectRequest("Continue with Feishu"))
            assertEquals(0, api.connectionsReadCount.get())
            assertEquals(1, api.listReadCount.get())
            model.authorizing.first { it?.custom == true }
            customAuth.startOAuth()
            awaitFollowup(connectId, FollowupState.Sent)

            assertEquals(0, api.connectionsReadCount.get())
            assertEquals(2, api.listReadCount.get())
            assertEquals(
                listOf("/api/custom-connectors/$customId", "/api/custom-connectors/$customId"),
                api.getReadPaths.toList(),
            )
            assertEquals("add", accountIntent(parseJsonObject(api.oauthStartBodies.single())))
            assertEquals("Continue with Feishu", sent.single().prompt)

            // Already-connected integration-managed connector continues directly without sheet.
            val reuseId = "feishu-reuse"
            model.activate(reuseId, connectRequest("Already connected"))
            model.continueWithAccount(reuseId, awaitPhase(reuseId, Phase.Ready))
            awaitFollowup(reuseId, FollowupState.Sent)
            assertNull(model.authorizing.value)
            assertEquals(0, api.connectionsReadCount.get())
            assertEquals(2, sent.size)
        }

    @Test
    fun integrationManagedManualRespectsManagedMissingRequiredFields() =
        runCustomTest(
            TestApi(
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","kind":"secret","required":true},{"key":"base_url","label":"Base URL","kind":"variable","required":true}]""",
                providerAdapter = "feishu",
                managedMissingRequiredFields = listOf("api_token"),
                managedConfiguredFieldKeys = listOf("base_url"),
            ),
        ) {
            val id = "feishu-manual-partial"
            val opened = openCustomState(id, connectRequest())
            assertNull(opened?.connectionId)
            assertEquals(listOf("api_token"), opened?.missingRequiredFields)
            assertEquals(listOf("base_url"), opened?.configuredFieldKeys)

            customAuth.submitValues(mapOf("api_token" to "managed-secret"))
            awaitPhase(id, Phase.Applied)

            assertEquals(0, api.connectionsReadCount.get())
            val actual =
                parseJsonObject(api.valuesWriteBodies.single()).getValue("values").jsonArray.size
            assertEquals(1, actual)
        }

    @Test
    fun uncertainValuesWritePreventsDuplicateSubmitAndTransientReadbackBlocksDismiss() =
        runCustomTest(TestApi(failValuesWriteStatus = 500)) {
            val id = "uncertain-write"
            val entry = openCustomAuth(id, connectRequest())

            val rawValues = mapOf("api_token" to "secret-1", "base_url" to "https://crm.example")
            customAuth.submitValues(rawValues)
            val unconfirmed =
                customAuth.state.first { it?.problem == ConnectorProblem.AuthorizationUnconfirmed }
            assertEquals(ConnectorProblem.AuthorizationUnconfirmed, unconfirmed?.problem)
            customAuth.submitValues(
                mapOf("api_token" to "secret-1", "base_url" to "https://crm.example"),
            )
            scope.runCurrent()
            assertEquals(1, api.valuesWriteBodies.size)

            // Reopen and verify transient readback failure keeps sheet non-dismissible.
            model.closeAuthorization()
            api.failValuesWriteStatus = null
            model.openAuthorization(id, entry)
            model.authorizing.first { it?.custom == true }
            api.failConnectionsReadStatus = 503
            customAuth.submitValues(
                mapOf("api_token" to "secret-2", "base_url" to "https://crm.example"),
            )
            val reconciling = awaitReceiptIdle()
            assertTrue(reconciling?.reconciling == true)
            assertFalse(customAuth.canDismiss)
            assertFalse(overlay.canDismiss)
            model.closeAuthorization()
            assertTrue(model.authorizing.value?.custom == true)

            api.failConnectionsReadStatus = null
            customAuth.checkAuthorization()
            awaitPhase(id, Phase.Applied)
            assertNull(model.authorizing.value)
            assertTrue(overlay.canDismiss)
        }

    @Test
    fun externalInvalidationsRefreshCustomCardsAndHistoryReceiptSettlesWithoutResending() {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
        val chat = testConfirmedChat(threadId, title = "Custom connector chat")
        val history = MutableStateFlow(ConversationUiState(thread = chat))
        runCustomTest(
            TestApi(),
            send = { error("Must not send followup for rejected/revoked history receipt") },
            invalidations = changes,
            history = history,
        ) {
            val id = "custom-invalidation"
            val request = connectRequest("Continue")
            model.activate(id, request)
            model.entries.first { it[id]?.customConnector?.displayName == "Internal CRM" }

            suspend fun emitAndAwaitName(name: String, change: ChatChanges) {
                api.displayName = name
                changes.emit(change)
                model.entries.first { it[id]?.customConnector?.displayName == name }
            }
            emitAndAwaitName("Renamed CRM", ChatChanges(connectorSlugs = setOf("_crm")))
            val chatChanges = ChatChanges(connectorSlugs = setOf("custom:$customId"))
            emitAndAwaitName("Updated By Custom ID", chatChanges)
            emitAndAwaitName("Updated By Access Change", ChatChanges(connectorAccountAccess = true))

            history.value =
                ConversationUiState(
                    thread = chat,
                    transcript =
                        projectEvents(revokedInputHistoryEvent(id, threadId), threadId = threadId),
                )
            model.observeEntry(id, request).first { it?.followup == FollowupState.Revoked }
        }
    }

    @Test
    fun hiddenNonDismissibleCustomAuthorizationBlocksMailDraftUntilReleased() =
        runCustomTest(TestApi()) {
            val id = "custom-blocks-mail"
            val request = connectRequest()
            openReady(id, request)
            model.authorizing.first { it?.presented == true }

            customAuth.pause()
            api.failConnectionsReadStatus = 503
            val rawValues = mapOf("api_token" to "tok", "base_url" to "https://crm.example")
            customAuth.submitValues(rawValues)
            awaitReceiptIdle()

            model.hideAuthorizationForNavigation()
            assertEquals(false, model.authorizing.value?.presented)
            assertFalse(overlay.canDismiss)
            assertFalse(overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))

            model.deactivate(id)
            api.failConnectionsReadStatus = null
            model.activate(id, request)
            val refreshed = awaitPhase(id, Phase.Ready)
            assertTrue(refreshed.customAccount?.connected == true)
            assertFalse(model.currentCard(id).reuseAccount)
            assertTrue(model.openAuthorization(id, refreshed))
            assertTrue(model.authorizing.value?.presented == true)
            model.hideAuthorizationForNavigation()
            customAuth.checkAuthorization()
            awaitPhase(id, Phase.Applied)
            assertEquals(1, api.valuesWriteBodies.size)
            assertNull(model.authorizing.value)
            assertTrue(overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))
        }

    @Test
    fun lateCustomVerificationCannotApproveADifferentUnhealthyDefault() =
        runCustomTest(
            TestApi(
                initialAccounts =
                    unhealthyAccounts("Original").apply {
                        add(CustomAccountFixture(secondConnectionId, "Other", connected = false))
                    },
                defaultConnectionId = connectionId,
            ),
        ) {
            val id = "custom-default-changed"
            openCustomAuth(id, connectRequest("Continue"))
            customAuth.pause()
            api.failConnectionsReadStatus = 503
            customAuth.submitValues(mapOf("api_token" to "tok"))
            awaitReceiptIdle()
            model.hideAuthorizationForNavigation()

            api.failConnectionsReadStatus = null
            api.defaultConnectionId = secondConnectionId
            model.onChatChanges(ChatChanges(connectorSlugs = setOf("_crm")))
            assertEquals(secondConnectionId, awaitPhase(id, Phase.Ready).customAccount?.id)
            customAuth.checkAuthorization()
            model.authorizing.first { it == null }
            assertEquals(secondConnectionId, awaitPhase(id, Phase.Ready).customAccount?.id)
            assertTrue(sent.isEmpty())
            assertEquals(1, api.valuesWriteBodies.size)
            assertNull(overlay.owner.value)
            assertFalse(model.currentCard(id).reuseAccount)
            assertTrue(model.openAuthorization(id, model.currentEntry(id)))
            assertEquals(secondConnectionId, customAuth.state.value?.connectionId)
            model.closeAuthorization()
            assertEquals(1, api.valuesWriteBodies.size)
        }

    @Test
    fun deniedVerificationCannotReuseADefaultSeenDuringAuthorization() =
        runCustomTest(TestApi()) {
            val id = "custom-verification-denied"
            openCustomAuth(id, connectRequest("Continue"))
            customAuth.pause()
            api.failConnectionsReadStatus = 503
            customAuth.submitValues(mapOf("api_token" to "tok"))
            awaitReceiptIdle()
            model.hideAuthorizationForNavigation()

            api.failConnectionsReadStatus = null
            model.onChatChanges(ChatChanges(connectorSlugs = setOf("_crm")))
            val refreshed = awaitPhase(id, Phase.Ready)
            assertTrue(refreshed.customAccount?.connected == true)

            api.failConnectionsReadStatus = 403
            customAuth.checkAuthorization()
            model.authorizing.first { it == null }
            val settled = model.entries.awaitConnectorEntry(id) { it.phase != Phase.Reading }
            assertEquals(Phase.Unavailable, settled.phase)
            assertFalse(model.currentCard(id).reuseAccount)
            assertFalse(model.openAuthorization(id, refreshed))
            scope.runCurrent()
            assertEquals(1, api.valuesWriteBodies.size)
            assertTrue(sent.isEmpty())
            assertNull(overlay.owner.value)
        }

    @Test
    fun missingTargetsReturnUnavailableAndServerFailureReturnsReadFailed() {
        val sessionFailures = CopyOnWriteArrayList<Throwable>()
        runCustomTest(
            TestApi(includeSecondConnectorWithBadIcon = true),
            onError = { sessionFailures += it },
        ) {
            val missingCustomId = "77777777-7777-4777-8777-777777777777"
            model.activate("missing-custom-id", reconnectRequest(connectorId = missingCustomId))
            awaitPhase("missing-custom-id", Phase.Unavailable)
            assertEquals(0, api.listReadCount.get())
            assertEquals(
                listOf("/api/custom-connectors/$missingCustomId"),
                api.getReadPaths.toList(),
            )

            api.failGetStatus = 403
            model.activate("denied-custom-id", reconnectRequest())
            awaitPhase("denied-custom-id", Phase.Unavailable)
            assertEquals(0, api.listReadCount.get())

            api.failGetStatus = 503
            model.activate("get-read-failed", reconnectRequest())
            awaitPhase("get-read-failed", Phase.ReadFailed)
            assertEquals(0, api.listReadCount.get())

            api.failGetStatus = null
            api.getResponseIdOverride = CUSTOM_TEST_SECOND_CONNECTOR_ID
            model.activate("mismatched-custom-id", reconnectRequest())
            awaitPhase("mismatched-custom-id", Phase.ReadFailed)
            assertEquals(0, api.listReadCount.get())

            api.getResponseIdOverride = null
            api.failGetStatus = 401
            model.activate("session-failed-custom-id", reconnectRequest())
            awaitPhase("session-failed-custom-id", Phase.ReadFailed)
            scope.runCurrent()
            assertEquals(401, (sessionFailures.single() as? ApiFailure.Http)?.status)
            assertEquals(0, api.listReadCount.get())

            api.failGetStatus = null
            model.activate("missing-account", reconnectRequest(accountId = secondConnectionId))
            awaitPhase("missing-account", Phase.Unavailable)
            assertEquals(0, api.listReadCount.get())

            model.activate("missing-slug", connectRequest(slug = "_unknown"))
            awaitPhase("missing-slug", Phase.Unavailable)
            assertEquals(1, api.listReadCount.get())

            api.failListStatus = 503
            model.activate("read-failed", connectRequest())
            awaitPhase("read-failed", Phase.ReadFailed)
        }
    }

    @Test
    fun customMemberApprovalLoadsDisplayNameAndIconDataUrlFromCustomConnectors() {
        val sessionFailures = CopyOnWriteArrayList<Throwable>()
        runCustomTest(
            TestApi(
                iconDataUrl = VALID_ICON,
                includeSecondConnectorWithBadIcon = true,
                initialAccounts =
                    mutableListOf(CustomAccountFixture(connectionId, "Team CRM", true)),
            ),
            onError = { sessionFailures += it },
        ) {
            val policy = stores.policy
            val requestId = "30000000-0000-4000-8000-000000000042"
            policy.activate(requestId, memberApprovalRequest(requestId))
            val entry =
                policy.entries.first { it[requestId]?.phase == Phase.Ready }.getValue(requestId)
            assertEquals("Internal CRM", entry.branding?.label)
            assertEquals(VALID_ICON, entry.branding?.customIconDataUrl)
            assertEquals("Team CRM", entry.member?.label)
            assertEquals(0, api.listReadCount.get())
            assertEquals(listOf("/api/custom-connectors/$customId"), api.getReadPaths.toList())

            // Optional branding failures leave authoritative account and policy reads Ready.
            val optionalFailures =
                listOf<() -> Unit>(
                    { api.failGetStatus = 404 },
                    { api.failGetStatus = 403 },
                    { api.failGetStatus = 503 },
                    {
                        api.failGetStatus = null
                        api.getResponseIdOverride = CUSTOM_TEST_SECOND_CONNECTOR_ID
                    },
                )
            for ((index, configureFailure) in optionalFailures.withIndex()) {
                configureFailure()
                val fallbackId = "30000000-0000-4000-8000-00000000004${index + 3}"
                policy.activate(fallbackId, memberApprovalRequest(fallbackId))
                val ready =
                    policy.entries
                        .first { it[fallbackId]?.phase == Phase.Ready }
                        .getValue(fallbackId)
                assertNull(ready.branding)
                assertEquals("Team CRM", ready.member?.label)
            }
            assertEquals(0, api.listReadCount.get())
            assertTrue(sessionFailures.isEmpty())

            // Stronger session failures on branding propagate instead of being swallowed.
            api.getResponseIdOverride = null
            api.failGetStatus = 401
            val sessionId = "30000000-0000-4000-8000-000000000049"
            policy.activate(sessionId, memberApprovalRequest(sessionId))
            policy.entries.first { it[sessionId]?.phase == Phase.ReadFailed }
            scope.runCurrent()
            assertEquals(401, (sessionFailures.single() as? ApiFailure.Http)?.status)
            assertEquals(0, api.listReadCount.get())
        }
    }

    @Test
    fun completingCustomAuthorizationRefreshesSiblingVisibleCustomCards() =
        runCustomTest(
            TestApi(
                initialAccounts = unhealthyAccounts("Expired CRM", configured = emptyList()),
                defaultConnectionId = connectionId,
            ),
        ) {
            val memberId = "30000000-0000-4000-8000-000000000043"
            val policy = stores.policy
            policy.activate(memberId, memberApprovalRequest(memberId))
            val before = policy.entries.first { it[memberId]?.phase == Phase.Ready }
            assertEquals(true, before.getValue(memberId).member?.reconnectRequired)

            val connectId = "custom-connect-primary"
            val siblingConnectId = "custom-connect-sibling"
            val siblingReconnectId = "custom-reconnect-sibling"
            model.activate(connectId, connectRequest())
            model.activate(siblingConnectId, connectRequest("Continue with sibling"))
            model.activate(siblingReconnectId, reconnectRequest("Reconnect sibling"))
            val ready =
                model.entries.first {
                    it[connectId]?.phase == Phase.Ready &&
                        it[siblingConnectId]?.phase == Phase.Ready &&
                        it[siblingReconnectId]?.phase == Phase.Ready
                }
            assertFalse(ready.getValue(siblingConnectId).customAccount?.connected == true)
            assertFalse(ready.getValue(siblingReconnectId).customAccount?.connected == true)

            val primary = ready.getValue(connectId)
            model.openAuthorization(connectId, primary)
            customAuth.state.first { it != null }
            customAuth.submitValues(mapOf("api_token" to "fresh-secret"))

            val refreshed =
                model.entries.first {
                    it[connectId]?.phase == Phase.Applied &&
                        it[siblingConnectId]?.phase == Phase.Ready &&
                        it[siblingConnectId]?.customAccount?.connected == true &&
                        it[siblingReconnectId]?.phase == Phase.Ready &&
                        it[siblingReconnectId]?.customAccount?.connected == true
                }
            assertEquals(connectionId, refreshed.getValue(siblingConnectId).customAccount?.id)
            assertEquals(connectionId, refreshed.getValue(siblingReconnectId).customAccount?.id)
            val after = policy.entries.first { it[memberId]?.member?.reconnectRequired == false }
            assertEquals("Expired CRM", after.getValue(memberId).member?.label)
        }

    @Test
    fun incompatibleReadbackDuringReceiptClearsReconcilingAndAllowsDismiss() =
        runCustomTest(TestApi(accountTargetConnectorId = "99999999-9999-4999-8999-999999999999")) {
            openCustomState("custom-incompatible-readback", connectRequest("Continue"))
            assertReadbackMismatchClearsReconciling()

            val readsAfterFailure = api.connectionsReadCount.get()
            scope.advanceTimeBy(35.seconds)
            scope.runCurrent()
            assertEquals(readsAfterFailure, api.connectionsReadCount.get())

            model.closeAuthorization()
            assertNull(model.authorizing.value)
            assertNull(customAuth.state.value)
        }

    @Test
    fun integrationManagedReadbackAccountMismatchClearsReconcilingAndAllowsDismiss() {
        val sessionFailures = CopyOnWriteArrayList<Throwable>()
        runCustomTest(
            TestApi(
                providerAdapter = "feishu",
                managedConnectedAccountId = secondConnectionId,
                includeSecondConnectorWithBadIcon = true,
            ),
            onError = { sessionFailures += it },
        ) {
            val id = "feishu-mismatch-readback"
            val entry = openReady(id, connectRequest("Continue"))
            customAuth.state.first { it != null }
            val listReadsAfterOpen = api.listReadCount.get()
            assertEquals(1, listReadsAfterOpen)
            assertTrue(api.getReadPaths.isEmpty())

            // Mismatched connectedAccountId rejects receipt via scoped ID read without list read.
            assertReadbackMismatchClearsReconciling()
            assertEquals(listReadsAfterOpen, api.listReadCount.get())
            assertEquals(listOf("/api/custom-connectors/$customId"), api.getReadPaths.toList())
            model.closeAuthorization()
            assertNull(model.authorizing.value)

            // Mismatched connector ID in scoped response clears reconciling as unconfirmed.
            api.managedConnectedAccountId = connectionId
            api.getResponseIdOverride = CUSTOM_TEST_SECOND_CONNECTOR_ID
            assertTrue(model.openAuthorization(id, entry))
            customAuth.state.first { it != null }
            assertReadbackMismatchClearsReconciling()
            assertEquals(listReadsAfterOpen, api.listReadCount.get())
            model.closeAuthorization()
            assertNull(model.authorizing.value)

            // Missing target (404) during managed verification settles as AuthorizationIncomplete.
            api.getResponseIdOverride = null
            api.failGetStatus = 404
            assertTrue(model.openAuthorization(id, entry))
            customAuth.state.first { it != null }
            customAuth.submitValues(mapOf("api_token" to "secret-value"))
            val incomplete = customAuth.state.first { it != null && !it.busy && it.problem != null }
            assertNull(incomplete?.step)
            assertEquals(ConnectorProblem.AuthorizationIncomplete, incomplete?.problem)
            assertEquals(listReadsAfterOpen, api.listReadCount.get())
            model.closeAuthorization()
            assertNull(model.authorizing.value)

            // Denied target (403) clears reconciling as Failed without reporting session failure.
            api.failGetStatus = 403
            assertTrue(model.openAuthorization(id, entry))
            customAuth.state.first { it != null }
            customAuth.submitValues(mapOf("api_token" to "secret-value"))
            val denied = customAuth.state.first { it != null && !it.busy && it.problem != null }
            scope.runCurrent()
            assertNull(denied?.step)
            assertEquals(ConnectorProblem.Failed, denied?.problem)
            assertTrue(sessionFailures.isEmpty())
            assertEquals(listReadsAfterOpen, api.listReadCount.get())
            model.closeAuthorization()
            assertNull(model.authorizing.value)

            // Stronger session failure (401) during managed verification reports session failure.
            api.failGetStatus = 401
            assertTrue(model.openAuthorization(id, entry))
            customAuth.state.first { it != null }
            customAuth.submitValues(mapOf("api_token" to "secret-value"))
            val failed = customAuth.state.first { it != null && !it.busy && it.problem != null }
            scope.runCurrent()
            assertNull(failed?.step)
            assertEquals(ConnectorProblem.Failed, failed?.problem)
            assertEquals(401, (sessionFailures.single() as? ApiFailure.Http)?.status)
            assertEquals(listReadsAfterOpen, api.listReadCount.get())
            model.closeAuthorization()
            assertNull(model.authorizing.value)
        }
    }

    private fun runCustomTest(
        apiFixture: TestApi,
        send: ((SendRequestVariant1) -> AcceptedInput)? = null,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
        onError: (Throwable) -> Unit = { throw it },
        verify: suspend CustomTestContext.() -> Unit,
    ) =
        runTest(timeout = 10.seconds) {
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            val sendHandler =
                send
                    ?: { request ->
                        sent += request
                        AcceptedInput(threadId)
                    }
            val composer = TestChatComposerService(onSend = sendHandler)
            withMockConnectorService({ it.dispatcher = apiFixture }) { _, service ->
                withConnectorModelEnv(
                    service,
                    composer,
                    monotonicClock = testTimeSource,
                    invalidations = invalidations,
                    history = history,
                    onError = onError,
                ) { env ->
                    CustomTestContext(this, apiFixture, env.stores, env.overlay, sent).verify()
                }
            }
        }

    private inner class CustomTestContext(
        val scope: TestScope,
        val api: TestApi,
        val stores: ConnectorCardStores,
        val overlay: ConversationConnectorAuthorization,
        val sent: CopyOnWriteArrayList<SendRequestVariant1>,
    ) {
        val model
            get() = stores.authorization

        val customAuth
            get() = model.customAuthorization

        fun connectRequest(prompt: String? = null, slug: String = "_crm") =
            CardRequest(threadId, prompt, CardAction.CustomConnect(slug))

        fun reconnectRequest(
            prompt: String? = null,
            accountId: String = connectionId,
            connectorId: String = customId,
        ) = CardRequest(threadId, prompt, CardAction.CustomReconnect(connectorId, accountId))

        fun memberApprovalRequest(requestId: String) =
            CardRequest(
                threadId,
                "Continue",
                CardAction.MemberApproval(customId, custom = true, connectionId, requestId),
            )

        suspend fun awaitPhase(id: String, phase: Phase) =
            model.entries.awaitConnectorPhase(id, phase)

        suspend fun awaitFollowup(id: String, followup: FollowupState) =
            model.entries.awaitConnectorFollowup(id, followup)

        suspend fun awaitReceiptIdle() =
            customAuth.state.first { it?.step is AuthorizationStep.Receipt && !it.busy }

        suspend fun openReady(id: String, request: CardRequest) =
            model.activate(id, request).let {
                val entry = awaitPhase(id, Phase.Ready)
                model.openAuthorization(id, entry)
                entry
            }

        suspend fun openCustomAuth(id: String, request: CardRequest) =
            openReady(id, request).also { model.authorizing.first { it?.custom == true } }

        suspend fun openCustomState(id: String, request: CardRequest) =
            openReady(id, request).let { customAuth.state.first { it != null } }

        suspend fun assertReadbackMismatchClearsReconciling() {
            customAuth.submitValues(mapOf("api_token" to "secret-value"))
            val settled = customAuth.state.first { it != null && !it.busy && it.problem != null }
            assertNull(settled?.step)
            assertFalse(settled?.reconciling == true)
            assertEquals(ConnectorProblem.AuthorizationUnconfirmed, settled?.problem)
            assertTrue(customAuth.canDismiss)
            assertTrue(overlay.canDismiss)
        }
    }

    private fun accountIntent(body: JsonObject) = body.getValue("account").jsonObject.str("intent")

    private fun unhealthyAccounts(
        displayName: String,
        configured: List<String> = listOf("base_url"),
    ) =
        mutableListOf(
            CustomAccountFixture(
                connectionId,
                displayName,
                connected = false,
                missingRequiredFields = listOf("api_token"),
                configuredFieldKeys = configured,
            ),
        )
}
