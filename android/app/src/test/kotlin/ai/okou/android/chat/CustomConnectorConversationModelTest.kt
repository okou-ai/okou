package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.TestChatComposerService
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.api.ApiClient
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorProblem
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.CustomConnectorAuthorizationStep
import ai.okou.android.historyEventWire
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CustomConnectorConversationModelTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val customId = "44444444-4444-4444-8444-444444444444"
    private val connectionId = "33333333-3333-4333-8333-333333333333"
    private val secondConnectionId = "55555555-5555-4555-8555-555555555555"

    @Test
    fun manualAddNormalizesValuesVerifiesReadbackSendsFollowupAndKeepsSecretsOutOfRecovery() =
        runCustomTest(CustomApi(authMode = "manual", iconDataUrl = VALID_ICON)) {
            val id = "custom-manual-add"
            val entry = openCustomAuth(id, connectRequest("Continue with CRM"))
            assertEquals("Internal CRM", entry.customConnector?.displayName)
            assertEquals(VALID_ICON, entry.customConnector?.iconDataUrl)

            model.customAuthorization.submitValues(
                mapOf(
                    "api_token" to "  sk-live \n 9876 \t ",
                    "base_url" to "  https://crm.internal.example  ",
                ),
            )
            awaitFollowup(id, FollowupState.Sent)

            val writeBody = parseJson(api.valuesWriteBodies.single())
            val writeAccount = writeBody.getValue("account").jsonObject
            assertEquals("add", writeAccount.getValue("intent").jsonPrimitive.content)
            assertNull(writeAccount["connectionId"])
            val submitted =
                writeBody.getValue("values").jsonArray.associate {
                    val obj = it.jsonObject
                    obj.getValue("key").jsonPrimitive.content to
                        (obj.getValue("kind").jsonPrimitive.content to
                            obj.getValue("value").jsonPrimitive.content)
                }
            assertEquals("secret" to "sk-live9876", submitted["api_token"])
            assertEquals("variable" to "https://crm.internal.example", submitted["base_url"])

            assertEquals("Continue with CRM", sent.single().prompt)
            assertEquals(id, sent.single().clientEventId)
            assertFalse(model.entries.value.toString().contains("sk-live9876"))
        }

    @Test
    fun noneAuthModeWithNoFieldsSubmitsEmptyValuesAndSettles() =
        runCustomTest(CustomApi(authMode = "none", fieldsJson = "[]")) {
            val id = "custom-none-add"
            openCustomAuth(id, connectRequest())
            model.customAuthorization.submitValues(emptyMap())
            awaitPhase(id, Phase.Applied)

            val writeBody = parseJson(api.valuesWriteBodies.single())
            assertEquals("add", accountIntent(writeBody))
            assertEquals(0, writeBody.getValue("values").jsonArray.size)
        }

    @Test
    fun oauthAuthorizationOmitsNativeCallbackHeaderRetries404CompletionAndCompletes() =
        runCustomTest(
            CustomApi(
                authMode = "oauth",
                fieldsJson = "[]",
                oauthStartResult = "authorization",
                oauthCompletion404Count = 1,
            ),
        ) {
            val id = "custom-oauth-add"
            openCustomAuth(id, connectRequest("Resume after OAuth"))
            model.customAuthorization.startOAuth()
            val browser =
                model.customAuthorization.state.first {
                    it?.step is CustomConnectorAuthorizationStep.Browser
                }
            assertTrue(browser?.step is CustomConnectorAuthorizationStep.Browser)
            assertEquals(listOf<String?>(null), api.oauthStartNativeCallbackHeaders.toList())
            assertEquals("add", accountIntent(parseJson(api.oauthStartBodies.single())))

            model.customAuthorization.openBrowser { true }
            model.customAuthorization.checkAuthorization()
            scope.runCurrent()
            scope.advanceTimeBy(750.milliseconds)
            scope.runCurrent()
            awaitFollowup(id, FollowupState.Sent)

            assertEquals(2, api.oauthCompletionRequests.get())
            assertEquals("Resume after OAuth", sent.single().prompt)
        }

    @Test
    fun automaticOAuthImmediateConnectedReconcilesWithoutOpeningBrowser() =
        runCustomTest(
            CustomApi(authMode = "automatic", fieldsJson = "[]", oauthStartResult = "connected"),
        ) {
            val id = "custom-auto-add"
            openCustomAuth(id, connectRequest("Continue automatic"))
            model.customAuthorization.startOAuth()
            awaitFollowup(id, FollowupState.Sent)

            assertEquals(0, api.oauthCompletionRequests.get())
            assertEquals("Continue automatic", sent.single().prompt)
        }

    @Test
    fun customConnectWithUnhealthyDefaultReauthorizesItAndSendsFollowup() =
        runCustomTest(
            CustomApi(
                authMode = "manual",
                initialAccounts =
                    mutableListOf(
                        CustomAccountFixture(
                            id = connectionId,
                            displayName = "Primary CRM",
                            connected = false,
                            missingRequiredFields = listOf("api_token"),
                            configuredFieldKeys = listOf("base_url"),
                        ),
                    ),
                defaultConnectionId = connectionId,
            ),
        ) {
            val id = "custom-unhealthy-default"
            val opened = openCustomState(id, connectRequest("Continue after default check"))
            assertEquals(connectionId, opened?.connectionId)
            assertEquals(listOf("api_token"), opened?.missingRequiredFields)
            assertEquals(listOf("base_url"), opened?.configuredFieldKeys)

            model.customAuthorization.submitValues(mapOf("api_token" to "refreshed-token"))
            val settled = awaitFollowup(id, FollowupState.Sent)
            assertEquals(Phase.Applied, settled.phase)
            assertEquals(listOf("Continue after default check"), sent.map { it.prompt })
        }

    @Test
    fun customReconnectTargetsExactConnectionIdWithMissingRequiredFields() =
        runCustomTest(
            CustomApi(
                authMode = "manual",
                initialAccounts =
                    mutableListOf(
                        CustomAccountFixture(
                            id = connectionId,
                            displayName = "Expired CRM",
                            connected = false,
                            missingRequiredFields = listOf("api_token"),
                            configuredFieldKeys = listOf("base_url"),
                        ),
                    ),
                defaultConnectionId = null,
            ),
        ) {
            val id = "custom-reconnect"
            val authState = openCustomState(id, reconnectRequest("Resume reconnect"))
            assertEquals(connectionId, authState?.connectionId)
            assertEquals("Expired CRM", authState?.accountLabel)
            assertEquals(listOf("api_token"), authState?.missingRequiredFields)
            assertEquals(listOf("base_url"), authState?.configuredFieldKeys)

            model.customAuthorization.submitValues(mapOf("api_token" to "new-secret"))
            awaitFollowup(id, FollowupState.Sent)

            val writeAccount =
                parseJson(api.valuesWriteBodies.single()).getValue("account").jsonObject
            assertEquals("reconnect", writeAccount.getValue("intent").jsonPrimitive.content)
            assertEquals(connectionId, writeAccount.getValue("connectionId").jsonPrimitive.content)
            assertEquals("Resume reconnect", sent.single().prompt)
        }

    @Test
    fun integrationManagedReconnectIsUnavailableAndConnectUsesManagedStatusOnly() =
        runCustomTest(
            CustomApi(
                authMode = "oauth",
                fieldsJson = "[]",
                providerAdapter = "feishu",
                managedConnected = false,
                oauthStartResult = "connected",
            ),
        ) {
            val reconnectId = "feishu-reconnect"
            model.activate(reconnectId, reconnectRequest("Reconnect Feishu"))
            awaitPhase(reconnectId, Phase.Unavailable)
            assertEquals(0, api.connectionsReadCount.get())

            val connectId = "feishu-connect"
            openReady(connectId, connectRequest("Continue with Feishu"))
            assertEquals(0, api.connectionsReadCount.get())
            model.authorizing.first { it?.custom == true }
            model.customAuthorization.startOAuth()
            awaitFollowup(connectId, FollowupState.Sent)

            assertEquals(0, api.connectionsReadCount.get())
            assertEquals("add", accountIntent(parseJson(api.oauthStartBodies.single())))
            assertEquals("Continue with Feishu", sent.single().prompt)

            // Already-connected integration-managed connector continues directly without sheet.
            val reuseId = "feishu-reuse"
            openReady(reuseId, connectRequest("Already connected"))
            awaitFollowup(reuseId, FollowupState.Sent)
            assertNull(model.authorizing.value)
            assertEquals(0, api.connectionsReadCount.get())
            assertEquals(2, sent.size)
        }

    @Test
    fun integrationManagedManualRespectsManagedMissingRequiredFields() =
        runCustomTest(
            CustomApi(
                authMode = "manual",
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","kind":"secret","required":true},{"key":"base_url","label":"Base URL","kind":"variable","required":true}]""",
                providerAdapter = "feishu",
                managedConnected = false,
                managedMissingRequiredFields = listOf("api_token"),
                managedConfiguredFieldKeys = listOf("base_url"),
            ),
        ) {
            val id = "feishu-manual-partial"
            val opened = openCustomState(id, connectRequest())
            assertNull(opened?.connectionId)
            assertEquals(listOf("api_token"), opened?.missingRequiredFields)
            assertEquals(listOf("base_url"), opened?.configuredFieldKeys)

            model.customAuthorization.submitValues(mapOf("api_token" to "managed-secret"))
            awaitPhase(id, Phase.Applied)

            assertEquals(0, api.connectionsReadCount.get())
            assertEquals(
                1,
                parseJson(api.valuesWriteBodies.single()).getValue("values").jsonArray.size,
            )
        }

    @Test
    fun uncertainValuesWritePreventsDuplicateSubmitAndTransientReadbackBlocksDismiss() =
        runCustomTest(CustomApi(authMode = "manual", failValuesWriteStatus = 500)) {
            val id = "uncertain-write"
            val entry = openCustomAuth(id, connectRequest())

            model.customAuthorization.submitValues(
                mapOf("api_token" to "secret-1", "base_url" to "https://crm.example"),
            )
            val unconfirmed =
                model.customAuthorization.state.first {
                    it?.problem == ConnectorProblem.AuthorizationUnconfirmed
                }
            assertEquals(ConnectorProblem.AuthorizationUnconfirmed, unconfirmed?.problem)
            model.customAuthorization.submitValues(
                mapOf("api_token" to "secret-1", "base_url" to "https://crm.example"),
            )
            scope.runCurrent()
            assertEquals(1, api.valuesWriteBodies.size)

            // Reopen and verify transient readback failure keeps sheet non-dismissible.
            model.closeAuthorization()
            api.failValuesWriteStatus = null
            model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
            model.authorizing.first { it?.custom == true }
            api.failConnectionsReadStatus = 503
            model.customAuthorization.submitValues(
                mapOf("api_token" to "secret-2", "base_url" to "https://crm.example"),
            )
            val reconciling =
                model.customAuthorization.state.first {
                    it?.step is CustomConnectorAuthorizationStep.Receipt && !it.busy
                }
            assertTrue(reconciling?.reconciling == true)
            assertFalse(model.customAuthorization.canDismiss)
            assertFalse(overlay.canDismiss)
            model.closeAuthorization()
            assertTrue(model.authorizing.value?.custom == true)

            api.failConnectionsReadStatus = null
            model.customAuthorization.checkAuthorization()
            awaitPhase(id, Phase.Applied)
            assertNull(model.authorizing.value)
            assertTrue(overlay.canDismiss)
        }

    @Test
    fun externalInvalidationsRefreshCustomCardsAndHistoryReceiptSettlesWithoutResending() {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
        val chat = customChat(threadId)
        val history = MutableStateFlow(ConversationUiState(thread = chat))
        runCustomTest(
            CustomApi(authMode = "manual"),
            send = { error("Must not send followup for rejected/revoked history receipt") },
            invalidations = changes,
            history = history,
        ) {
            val id = "custom-invalidation"
            model.activate(id, connectRequest("Continue"))
            model.entries.first { it[id]?.customConnector?.displayName == "Internal CRM" }

            api.displayName = "Renamed CRM"
            changes.emit(ChatChanges(connectorSlugs = setOf("_crm")))
            model.entries.first { it[id]?.customConnector?.displayName == "Renamed CRM" }

            api.displayName = "Updated By Custom ID"
            changes.emit(ChatChanges(connectorSlugs = setOf("custom:$customId")))
            model.entries.first { it[id]?.customConnector?.displayName == "Updated By Custom ID" }

            api.displayName = "Updated By Access Change"
            changes.emit(ChatChanges(connectorAccountAccess = true))
            model.entries.first {
                it[id]?.customConnector?.displayName == "Updated By Access Change"
            }

            val revokeEvent =
                HistoryEvent.decode(
                    historyEventWire(
                        seq = 2,
                        thread = threadId,
                        type = "control.revoke",
                        run = null,
                        payload = "null",
                        revoke = id,
                    ),
                )
            history.value =
                ConversationUiState(
                    thread = chat,
                    transcript =
                        projectHistory(
                            HistoryCheckpoint(
                                threadId,
                                listOf(revokeEvent),
                                HistoryCursor(revokeEvent.id, revokeEvent.seqId),
                            ),
                        ),
                )
            model.observeEntry(id).first { it?.followup == FollowupState.Revoked }
        }
    }

    @Test
    fun hiddenNonDismissibleCustomAuthorizationBlocksMailDraftUntilReleased() =
        runCustomTest(CustomApi(authMode = "manual")) {
            val id = "custom-blocks-mail"
            openReady(id, connectRequest())
            model.authorizing.first { it?.presented == true }

            api.failConnectionsReadStatus = 503
            model.customAuthorization.submitValues(
                mapOf("api_token" to "tok", "base_url" to "https://crm.example"),
            )
            model.customAuthorization.state.first {
                it?.step is CustomConnectorAuthorizationStep.Receipt && !it.busy
            }

            model.hideAuthorizationForNavigation()
            assertEquals(false, model.authorizing.value?.presented)
            assertFalse(overlay.canDismiss)
            assertFalse(overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))

            api.failConnectionsReadStatus = null
            model.customAuthorization.checkAuthorization()
            awaitPhase(id, Phase.Applied)
            assertNull(model.authorizing.value)
            assertTrue(overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))
        }

    @Test
    fun missingTargetsReturnUnavailableAndServerFailureReturnsReadFailed() =
        runCustomTest(CustomApi(authMode = "manual")) {
            model.activate("missing-slug", connectRequest(slug = "_unknown"))
            awaitPhase("missing-slug", Phase.Unavailable)

            model.activate("missing-account", reconnectRequest(accountId = secondConnectionId))
            awaitPhase("missing-account", Phase.Unavailable)

            api.failListStatus = 503
            model.activate("read-failed", connectRequest())
            awaitPhase("read-failed", Phase.ReadFailed)
        }

    @Test
    fun customMemberApprovalLoadsDisplayNameAndIconDataUrlFromCustomConnectors() =
        runCustomTest(
            CustomApi(
                authMode = "manual",
                iconDataUrl = VALID_ICON,
                initialAccounts =
                    mutableListOf(
                        CustomAccountFixture(
                            id = connectionId,
                            displayName = "Team CRM",
                            connected = true,
                        ),
                    ),
            ),
        ) {
            val policy = stores.policy
            val requestId = "30000000-0000-4000-8000-000000000042"
            policy.activate(requestId, memberApprovalRequest(requestId))
            val entry =
                policy.entries.first { it[requestId]?.phase == Phase.Ready }.getValue(requestId)
            assertEquals("Internal CRM", entry.branding?.label)
            assertEquals(VALID_ICON, entry.branding?.customIconDataUrl)
            assertEquals("Team CRM", entry.member?.label)
        }

    @Test
    fun completingCustomAuthorizationRefreshesSiblingVisibleCustomCards() =
        runCustomTest(
            CustomApi(
                authMode = "manual",
                initialAccounts =
                    mutableListOf(
                        CustomAccountFixture(
                            id = connectionId,
                            displayName = "Expired CRM",
                            connected = false,
                            missingRequiredFields = listOf("api_token"),
                        ),
                    ),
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
            model.openCustomAuthorization(connectId, primary.customConnector, primary.customAccount)
            model.customAuthorization.state.first { it != null }
            model.customAuthorization.submitValues(mapOf("api_token" to "fresh-secret"))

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
        runCustomTest(
            CustomApi(
                authMode = "manual",
                accountTargetConnectorId = "99999999-9999-4999-8999-999999999999",
            ),
        ) {
            openCustomState("custom-incompatible-readback", connectRequest("Continue"))
            assertReadbackMismatchClearsReconciling()

            val readsAfterFailure = api.connectionsReadCount.get()
            scope.advanceTimeBy(35.seconds)
            scope.runCurrent()
            assertEquals(readsAfterFailure, api.connectionsReadCount.get())

            model.closeAuthorization()
            assertNull(model.authorizing.value)
            assertNull(model.customAuthorization.state.value)
        }

    @Test
    fun integrationManagedReadbackAccountMismatchClearsReconcilingAndAllowsDismiss() =
        runCustomTest(
            CustomApi(
                authMode = "manual",
                providerAdapter = "feishu",
                managedConnected = false,
                managedConnectedAccountId = secondConnectionId,
            ),
        ) {
            openCustomState("feishu-mismatch-readback", connectRequest("Continue"))
            assertReadbackMismatchClearsReconciling()

            model.closeAuthorization()
            assertNull(model.authorizing.value)
        }

    private fun runCustomTest(
        apiFixture: CustomApi,
        send: ((SendRequestVariant1) -> AcceptedInput)? = null,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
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
            withCustomModel(apiFixture, sendHandler, invalidations, history) { stores, overlay ->
                CustomTestContext(this, apiFixture, stores, overlay, sent).verify()
            }
        }

    private inner class CustomTestContext(
        val scope: TestScope,
        val api: CustomApi,
        val stores: ConnectorCardStores,
        val overlay: ConversationConnectorAuthorization,
        val sent: CopyOnWriteArrayList<SendRequestVariant1>,
    ) {
        val model
            get() = stores.authorization

        fun connectRequest(prompt: String? = null, slug: String = "_crm") =
            ConnectorConversationRequest(
                threadId,
                prompt,
                ConnectorConversationAction.CustomConnect(slug),
            )

        fun reconnectRequest(prompt: String? = null, accountId: String = connectionId) =
            ConnectorConversationRequest(
                threadId,
                prompt,
                ConnectorConversationAction.CustomReconnect(customId, accountId),
            )

        fun memberApprovalRequest(requestId: String) =
            ConnectorConversationRequest(
                threadId,
                "Continue",
                ConnectorConversationAction.MemberApproval(
                    customId,
                    custom = true,
                    connectionId,
                    requestId,
                ),
            )

        suspend fun awaitPhase(id: String, phase: Phase) =
            model.entries.first { it[id]?.phase == phase }.getValue(id)

        suspend fun awaitFollowup(id: String, followup: FollowupState) =
            model.entries.first { it[id]?.followup == followup }.getValue(id)

        suspend fun openReady(id: String, request: ConnectorConversationRequest) =
            model.activate(id, request).let {
                val entry = awaitPhase(id, Phase.Ready)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                entry
            }

        suspend fun openCustomAuth(id: String, request: ConnectorConversationRequest) =
            openReady(id, request).also { model.authorizing.first { it?.custom == true } }

        suspend fun openCustomState(id: String, request: ConnectorConversationRequest) =
            openReady(id, request).let { model.customAuthorization.state.first { it != null } }

        suspend fun assertReadbackMismatchClearsReconciling() {
            model.customAuthorization.submitValues(mapOf("api_token" to "secret-value"))
            val settled =
                model.customAuthorization.state.first {
                    it != null && !it.busy && it.problem != null
                }
            assertNull(settled?.step)
            assertFalse(settled?.reconciling == true)
            assertEquals(ConnectorProblem.AuthorizationUnconfirmed, settled?.problem)
            assertTrue(model.customAuthorization.canDismiss)
            assertTrue(overlay.canDismiss)
        }
    }

    private fun parseJson(raw: String) = Json.parseToJsonElement(raw).jsonObject

    private fun accountIntent(body: kotlinx.serialization.json.JsonObject) =
        body.getValue("account").jsonObject.getValue("intent").jsonPrimitive.content

    private suspend fun TestScope.withCustomModel(
        apiFixture: CustomApi,
        send: (SendRequestVariant1) -> AcceptedInput = { AcceptedInput(threadId) },
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
        verify: suspend (ConnectorCardStores, ConversationConnectorAuthorization) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = TestModels()
        MockWebServer().use { server ->
            server.dispatcher = apiFixture
            server.start()
            val api =
                ApiClient(
                    server.url("/"),
                    { "fixture-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
            api.use {
                try {
                    val service = ConnectorService(api)
                    val auth =
                        ConnectorModel(
                            service,
                            authorized = { true },
                            sessionFailure = { throw it },
                        )
                    store.put("auth", auth)
                    val overlays = ConversationCardOverlaySlot()
                    val overlay = ConversationConnectorAuthorization(auth, overlays)
                    val composer =
                        object : ChatComposerService by TestChatComposerService() {
                            override suspend fun sendInput(request: SendRequestVariant1) =
                                send(request)
                        }
                    val cards =
                        ConversationActionCards.forTesting(invalidations, overlays) { scope ->
                            ConversationActionCardStores(
                                connectors =
                                    ConnectorCardStores(
                                        service,
                                        composer,
                                        overlay,
                                        {},
                                        { throw it },
                                        scope = scope,
                                        history = history,
                                        clock = Clock.System,
                                        monotonicClock = testTimeSource,
                                    ),
                            )
                        }
                    store.put("conversation", cards)
                    verify(checkNotNull(cards.connectors), overlay)
                } finally {
                    store.close()
                }
            }
        }
    }

    private class TestModels {
        private val store = ViewModelStore()
        private val jobs = mutableListOf<Job>()

        fun put(key: String, model: ViewModel) {
            store.put(key, model)
            jobs += model.viewModelScope.coroutineContext.job
        }

        suspend fun close() {
            try {
                store.clear()
                withContext(NonCancellable) { jobs.joinAll() }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private data class CustomAccountFixture(
        val id: String,
        val displayName: String,
        val connected: Boolean,
        val missingRequiredFields: List<String> = emptyList(),
        val configuredFieldKeys: List<String> = emptyList(),
    )

    private inner class CustomApi(
        private val authMode: String,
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
        private val oauthCompletion404Count: Int = 0,
        private val initialAccounts: MutableList<CustomAccountFixture> = mutableListOf(),
        @Volatile var defaultConnectionId: String? = null,
        @Volatile var failValuesWriteStatus: Int? = null,
        @Volatile var failConnectionsReadStatus: Int? = null,
        @Volatile var failListStatus: Int? = null,
    ) : Dispatcher() {
        @Volatile var displayName: String = "Internal CRM"
        val valuesWriteBodies = CopyOnWriteArrayList<String>()
        val oauthStartBodies = CopyOnWriteArrayList<String>()
        val oauthStartNativeCallbackHeaders = CopyOnWriteArrayList<String?>()
        val oauthCompletionRequests = AtomicInteger()
        val connectionsReadCount = AtomicInteger()

        private fun connectorObjectJson(extraFields: String = ""): String {
            val icon = iconDataUrl?.let { """"$it"""" } ?: "null"
            val oauthConfig =
                if (providerAdapter != null) """{"providerAdapter":"$providerAdapter"}"""
                else "null"
            val managedFields =
                if (providerAdapter != null) {
                    val accId = if (managedConnected) """"$managedConnectedAccountId"""" else "null"
                    val missing =
                        if (managedConnected) ""
                        else managedMissingRequiredFields.joinToString(",") { """"$it"""" }
                    val configured = managedConfiguredFieldKeys.joinToString(",") { """"$it"""" }
                    ""","connected":$managedConnected,"connectedAccountId":$accId,"missingRequiredFields":[$missing],"configuredFieldKeys":[$configured]"""
                } else ""
            return """{"id":"$customId","slug":"_crm","displayName":"$displayName","iconDataUrl":$icon,"authMode":"$authMode","oauthConfig":$oauthConfig,"fields":$fieldsJson$managedFields$extraFields}"""
        }

        @Synchronized
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = checkNotNull(request.requestUrl)
            val path = url.encodedPath
            return when {
                path == "/api/custom-connectors" && request.method == "GET" -> {
                    failListStatus?.let {
                        return MockResponse().setResponseCode(it)
                    }
                    json("""{"connectors":[${connectorObjectJson()}]}""")
                }
                path == "/api/connector-accounts/connections" && request.method == "GET" -> {
                    connectionsReadCount.incrementAndGet()
                    failConnectionsReadStatus?.let {
                        return MockResponse().setResponseCode(it)
                    }
                    val accountsJson = initialAccounts.joinToString(",") { accountJson(it) }
                    val defaultAccount =
                        defaultConnectionId?.let { id ->
                            initialAccounts.firstOrNull { it.id == id }
                        }
                    val defaultJson = defaultAccount?.let(::accountJson) ?: "null"
                    json(
                        """{"connections":[$accountsJson],"nextCursor":null,"defaultConnection":$defaultJson}""",
                    )
                }
                path.startsWith("/api/connector-accounts/") &&
                    !path.startsWith("/api/connector-accounts/oauth-completions/") &&
                    request.method == "GET" -> {
                    failConnectionsReadStatus?.let {
                        return MockResponse().setResponseCode(it)
                    }
                    val requestedId = path.removePrefix("/api/connector-accounts/")
                    val account =
                        initialAccounts.firstOrNull { it.id == requestedId }
                            ?: return MockResponse().setResponseCode(404)
                    json(accountJson(account))
                }
                path == "/api/custom-connectors/$customId/values" && request.method == "PUT" -> {
                    val body = request.body.readUtf8()
                    valuesWriteBodies += body
                    failValuesWriteStatus?.let {
                        return MockResponse().setResponseCode(it)
                    }
                    val parsed = parseJson(body)
                    val targetId =
                        parsed["account"]?.jsonObject?.get("connectionId")?.jsonPrimitive?.content
                            ?: connectionId
                    if (providerAdapter != null) {
                        managedConnected = true
                    } else {
                        upsertConnectedAccount(targetId)
                    }
                    json(connectorObjectJson(""","connectionId":"$targetId""""))
                }
                path == "/api/custom-connectors/$customId/oauth2/start" &&
                    request.method == "POST" -> {
                    oauthStartNativeCallbackHeaders +=
                        request.getHeader("x-okou-native-connector-callback")
                    val body = request.body.readUtf8()
                    oauthStartBodies += body
                    if (oauthStartResult == "connected") {
                        if (providerAdapter != null) {
                            managedConnected = true
                        } else {
                            upsertConnectedAccount(connectionId)
                        }
                        json(
                            """{"result":"connected","connector":${connectorObjectJson()},"connectionId":"$connectionId"}""",
                        )
                    } else {
                        json(
                            """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-123"}""",
                        )
                    }
                }
                path == "/api/connector-accounts/oauth-completions/attempt-123" &&
                    request.method == "GET" -> {
                    assertEquals("custom", url.queryParameter("kind"))
                    assertEquals(customId, url.queryParameter("customConnectorId"))
                    val count = oauthCompletionRequests.incrementAndGet()
                    if (count <= oauthCompletion404Count) {
                        MockResponse().setResponseCode(404)
                    } else {
                        upsertConnectedAccount(connectionId)
                        json("""{"connectionId":"$connectionId"}""")
                    }
                }
                path == "/api/connector-account-access/policies" && request.method == "GET" -> {
                    json(
                        """[{"connectionId":"$connectionId","allowed":false,"enabled":false,"expiresAt":null}]""",
                    )
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun upsertConnectedAccount(id: String) {
            val idx = initialAccounts.indexOfFirst { it.id == id }
            val updated =
                CustomAccountFixture(
                    id = id,
                    displayName =
                        if (idx >= 0) initialAccounts[idx].displayName else "Connected CRM",
                    connected = true,
                )
            if (idx >= 0) initialAccounts[idx] = updated else initialAccounts += updated
            if (defaultConnectionId == null) defaultConnectionId = id
        }

        private fun accountJson(account: CustomAccountFixture): String {
            val status = if (account.connected) "connected" else "reconnect-required"
            val missing = account.missingRequiredFields.joinToString(",") { """"$it"""" }
            val configured = account.configuredFieldKeys.joinToString(",") { """"$it"""" }
            return """{"id":"${account.id}","target":{"kind":"custom","customConnectorId":"$accountTargetConnectorId"},"authMethod":"$authMode","displayName":"${account.displayName}","isDefault":${account.id == defaultConnectionId},"externalId":null,"externalUsername":null,"externalEmail":null,"oauthScopes":null,"connectionStatus":"$status","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","missingRequiredFields":[$missing],"configuredFieldKeys":[$configured]}"""
        }

        private fun json(body: String) =
            MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }

    private fun customChat(id: String) =
        ConfirmedChat(
            id,
            title = "Custom connector chat",
            sortAt = CHAT_DATE,
            createdAt = CHAT_DATE,
            updatedAt = CHAT_DATE,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
        )

    companion object {
        private const val VALID_ICON = VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
    }
}
