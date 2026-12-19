package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL as VALID_ICON
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorProblem
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.CustomConnectorAuthorizationStep
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CustomConnectorConversationModelTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val customId = "44444444-4444-4444-8444-444444444444"
    private val connectionId = "33333333-3333-4333-8333-333333333333"
    private val secondConnectionId = "55555555-5555-4555-8555-555555555555"

    @Test
    fun manualAddNormalizesValuesVerifiesReadbackSendsFollowupAndKeepsSecretsOutOfRecovery() =
        runCustomTest(CustomApi(iconDataUrl = VALID_ICON)) {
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

            val writeBody = parseJson(api.valuesWriteBodies.single())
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
        runCustomTest(CustomApi(authMode = "none", fieldsJson = "[]")) {
            val id = "custom-none-add"
            openCustomAuth(id, connectRequest())
            customAuth.submitValues(emptyMap())
            awaitPhase(id, Phase.Applied)

            val writeBody = parseJson(api.valuesWriteBodies.single())
            assertEquals("add", accountIntent(writeBody))
            assertEquals(0, writeBody.getValue("values").jsonArray.size)
        }

    @Test
    fun oauthAuthorizationSendsAndroidNativeCallbackHeaderRetries404CompletionAndCompletes() =
        runCustomTest(
            CustomApi(authMode = "oauth", fieldsJson = "[]", oauthCompletion404Count = 1),
        ) {
            val id = "custom-oauth-add"
            openCustomAuth(id, connectRequest("Resume after OAuth"))
            customAuth.startOAuth()
            val browser =
                customAuth.state.first { it?.step is CustomConnectorAuthorizationStep.Browser }
            assertTrue(browser?.step is CustomConnectorAuthorizationStep.Browser)
            assertEquals(
                listOf<String?>("android-https"),
                api.oauthStartNativeCallbackHeaders.toList(),
            )
            assertEquals("add", accountIntent(parseJson(api.oauthStartBodies.single())))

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
            CustomApi(
                authMode = "oauth",
                fieldsJson = "[]",
                oauthCompletion404Count = 2,
                firstOauthCompletionGate = firstCheckGate,
            ),
        ) {
            try {
                val id = "custom-oauth-in-flight-return"
                openCustomAuth(id, connectRequest("Resume after in-flight return"))
                customAuth.startOAuth()
                customAuth.state.first { it?.step is CustomConnectorAuthorizationStep.Browser }
                customAuth.openBrowser { true }

                customAuth.checkAuthorization()
                scope.runCurrent()
                withContext(Dispatchers.IO) {
                    assertTrue(api.firstOauthCompletionStarted.await(10, TimeUnit.SECONDS))
                }
                assertTrue(customAuth.state.value?.busy == true)
                assertEquals(1, api.oauthCompletionRequests.get())

                assertTrue(customAuth.onNativeAuthorizationReturn("ATTEMPT-123"))
            } finally {
                firstCheckGate.countDown()
            }
            awaitFollowup("custom-oauth-in-flight-return", FollowupState.Sent)

            assertEquals(3, api.oauthCompletionRequests.get())
            assertEquals("Resume after in-flight return", sent.single().prompt)
        }
    }

    @Test
    fun automaticOAuthImmediateConnectedReconcilesWithoutOpeningBrowser() =
        runCustomTest(
            CustomApi(authMode = "automatic", fieldsJson = "[]", oauthStartResult = "connected"),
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
            CustomApi(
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
        runCustomTest(CustomApi(initialAccounts = unhealthyAccounts("Expired CRM"))) {
            val id = "custom-reconnect"
            val authState = openCustomState(id, reconnectRequest("Resume reconnect"))
            assertEquals(connectionId, authState?.connectionId)
            assertEquals("Expired CRM", authState?.accountLabel)
            assertEquals(listOf("api_token"), authState?.missingRequiredFields)
            assertEquals(listOf("base_url"), authState?.configuredFieldKeys)

            customAuth.submitValues(mapOf("api_token" to "new-secret"))
            awaitFollowup(id, FollowupState.Sent)

            val writeAccount =
                parseJson(api.valuesWriteBodies.single()).getValue("account").jsonObject
            assertEquals("reconnect", writeAccount.str("intent"))
            assertEquals(connectionId, writeAccount.str("connectionId"))
            assertEquals("Resume reconnect", sent.single().prompt)
        }

    @Test
    fun integrationManagedReconnectIsUnavailableAndConnectUsesManagedStatusOnly() =
        runCustomTest(
            CustomApi(
                authMode = "oauth",
                fieldsJson = "[]",
                providerAdapter = "feishu",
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
            customAuth.startOAuth()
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
            assertEquals(
                1,
                parseJson(api.valuesWriteBodies.single()).getValue("values").jsonArray.size,
            )
        }

    @Test
    fun uncertainValuesWritePreventsDuplicateSubmitAndTransientReadbackBlocksDismiss() =
        runCustomTest(CustomApi(failValuesWriteStatus = 500)) {
            val id = "uncertain-write"
            val entry = openCustomAuth(id, connectRequest())

            customAuth.submitValues(
                mapOf("api_token" to "secret-1", "base_url" to "https://crm.example"),
            )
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
            model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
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
        val chat =
            ConfirmedChat(
                threadId,
                title = "Custom connector chat",
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val history = MutableStateFlow(ConversationUiState(thread = chat))
        runCustomTest(
            CustomApi(),
            send = { error("Must not send followup for rejected/revoked history receipt") },
            invalidations = changes,
            history = history,
        ) {
            val id = "custom-invalidation"
            model.activate(id, connectRequest("Continue"))
            model.entries.first { it[id]?.customConnector?.displayName == "Internal CRM" }

            suspend fun emitAndAwaitName(name: String, change: ChatChanges) {
                api.displayName = name
                changes.emit(change)
                model.entries.first { it[id]?.customConnector?.displayName == name }
            }
            emitAndAwaitName("Renamed CRM", ChatChanges(connectorSlugs = setOf("_crm")))
            emitAndAwaitName(
                "Updated By Custom ID",
                ChatChanges(connectorSlugs = setOf("custom:$customId")),
            )
            emitAndAwaitName(
                "Updated By Access Change",
                ChatChanges(connectorAccountAccess = true),
            )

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
        runCustomTest(CustomApi()) {
            val id = "custom-blocks-mail"
            openReady(id, connectRequest())
            model.authorizing.first { it?.presented == true }

            api.failConnectionsReadStatus = 503
            customAuth.submitValues(
                mapOf("api_token" to "tok", "base_url" to "https://crm.example"),
            )
            awaitReceiptIdle()

            model.hideAuthorizationForNavigation()
            assertEquals(false, model.authorizing.value?.presented)
            assertFalse(overlay.canDismiss)
            assertFalse(overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))

            api.failConnectionsReadStatus = null
            customAuth.checkAuthorization()
            awaitPhase(id, Phase.Applied)
            assertNull(model.authorizing.value)
            assertTrue(overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))
        }

    @Test
    fun missingTargetsReturnUnavailableAndServerFailureReturnsReadFailed() =
        runCustomTest(CustomApi()) {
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
                iconDataUrl = VALID_ICON,
                initialAccounts =
                    mutableListOf(CustomAccountFixture(connectionId, "Team CRM", true)),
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
            model.openCustomAuthorization(connectId, primary.customConnector, primary.customAccount)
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
        runCustomTest(
            CustomApi(accountTargetConnectorId = "99999999-9999-4999-8999-999999999999"),
        ) {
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
    fun integrationManagedReadbackAccountMismatchClearsReconcilingAndAllowsDismiss() =
        runCustomTest(
            CustomApi(providerAdapter = "feishu", managedConnectedAccountId = secondConnectionId),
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
            MockWebServer().use { server ->
                server.dispatcher = apiFixture
                server.start()
                ApiTransport(
                        server.url("/"),
                        { "fixture-token" },
                        version = "1.0.0",
                        allowLoopbackCleartext = true,
                    )
                    .use { transport ->
                        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                        val store = ViewModelStore()
                        val jobs = mutableListOf<Job>()
                        try {
                            val service = ConnectorService(transport) {}
                            val auth =
                                ConnectorModel(service, { true }, sessionFailure = { throw it })
                            store.put("auth", auth)
                            jobs += auth.viewModelScope.coroutineContext.job
                            val overlays = ConversationCardOverlaySlot()
                            val overlay = ConversationConnectorAuthorization(auth, overlays)
                            val composer =
                                object : ChatComposerService by TestChatComposerService() {
                                    override suspend fun sendInput(request: SendRequestVariant1) =
                                        sendHandler(request)
                                }
                            val cards =
                                ConversationActionCards.forTesting(invalidations, overlays) { scope
                                    ->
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
                            jobs += cards.viewModelScope.coroutineContext.job
                            CustomTestContext(
                                    this,
                                    apiFixture,
                                    checkNotNull(cards.connectors),
                                    overlay,
                                    sent,
                                )
                                .verify()
                        } finally {
                            try {
                                store.clear()
                                withContext(NonCancellable) { jobs.joinAll() }
                            } finally {
                                Dispatchers.resetMain()
                            }
                        }
                    }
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

        val customAuth
            get() = model.customAuthorization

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

        suspend fun awaitReceiptIdle() =
            customAuth.state.first {
                it?.step is CustomConnectorAuthorizationStep.Receipt && !it.busy
            }

        suspend fun openReady(id: String, request: ConnectorConversationRequest) =
            model.activate(id, request).let {
                val entry = awaitPhase(id, Phase.Ready)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                entry
            }

        suspend fun openCustomAuth(id: String, request: ConnectorConversationRequest) =
            openReady(id, request).also { model.authorizing.first { it?.custom == true } }

        suspend fun openCustomState(id: String, request: ConnectorConversationRequest) =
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

    private fun parseJson(raw: String) = Json.parseToJsonElement(raw).jsonObject

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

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

    private data class CustomAccountFixture(
        val id: String,
        val displayName: String,
        val connected: Boolean,
        val missingRequiredFields: List<String> = emptyList(),
        val configuredFieldKeys: List<String> = emptyList(),
    )

    private inner class CustomApi(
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
        private val oauthCompletion404Count: Int = 0,
        private val firstOauthCompletionGate: CountDownLatch? = null,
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
        val firstOauthCompletionStarted = CountDownLatch(1)
        val connectionsReadCount = AtomicInteger()

        private fun List<String>.jsonStrings() = joinToString(",") { """"$it"""" }

        private fun status(code: Int) = MockResponse().setResponseCode(code)

        private fun markConnected(id: String) {
            if (providerAdapter != null) managedConnected = true else upsertConnectedAccount(id)
        }

        private fun connectorObjectJson(extraFields: String = ""): String {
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
            return """{"id":"$customId","slug":"_crm","displayName":"$displayName","kind":"http","prefixTemplates":["https://api.example.com"],"iconDataUrl":$icon,"authMode":"$authMode","oauthConfig":$oauthConfig,"fields":$fieldsJson,"headerInjections":[],"queryInjections":[]$managedFields$extraFields}"""
        }

        @Synchronized
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = checkNotNull(request.requestUrl)
            val path = url.encodedPath
            return when {
                path == "/api/custom-connectors" && request.method == "GET" ->
                    failListStatus?.let(::status)
                        ?: jsonResponse("""{"connectors":[${connectorObjectJson()}]}""")
                path == "/api/connector-accounts/connections" && request.method == "GET" -> {
                    connectionsReadCount.incrementAndGet()
                    failConnectionsReadStatus?.let(::status)
                        ?: run {
                            val accountsJson = initialAccounts.joinToString(",") { accountJson(it) }
                            val defaultJson =
                                defaultConnectionId
                                    ?.let { id -> initialAccounts.firstOrNull { it.id == id } }
                                    ?.let(::accountJson) ?: "null"
                            jsonResponse(
                                """{"connections":[$accountsJson],"nextCursor":null,"defaultConnection":$defaultJson}""",
                            )
                        }
                }
                path.startsWith("/api/connector-accounts/") &&
                    !path.startsWith("/api/connector-accounts/oauth-completions/") &&
                    request.method == "GET" ->
                    failConnectionsReadStatus?.let(::status)
                        ?: initialAccounts
                            .firstOrNull { it.id == path.removePrefix("/api/connector-accounts/") }
                            ?.let { jsonResponse(accountJson(it)) }
                        ?: status(404)
                path == "/api/custom-connectors/$customId/values" && request.method == "PUT" -> {
                    val body = request.body.readUtf8()
                    valuesWriteBodies += body
                    failValuesWriteStatus?.let(::status)
                        ?: run {
                            val targetId =
                                parseJson(body)["account"]
                                    ?.jsonObject
                                    ?.get("connectionId")
                                    ?.jsonPrimitive
                                    ?.content ?: connectionId
                            markConnected(targetId)
                            jsonResponse(connectorObjectJson(""","connectionId":"$targetId""""))
                        }
                }
                path == "/api/custom-connectors/$customId/oauth2/start" &&
                    request.method == "POST" -> {
                    oauthStartNativeCallbackHeaders +=
                        request.getHeader("x-okou-native-connector-callback")
                    oauthStartBodies += request.body.readUtf8()
                    if (oauthStartResult == "connected") {
                        markConnected(connectionId)
                        jsonResponse(
                            """{"result":"connected","connector":${connectorObjectJson()},"connectionId":"$connectionId"}""",
                        )
                    } else {
                        jsonResponse(
                            """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-123"}""",
                        )
                    }
                }
                path == "/api/connector-accounts/oauth-completions/attempt-123" &&
                    request.method == "GET" -> {
                    assertEquals("custom", url.queryParameter("kind"))
                    assertEquals(customId, url.queryParameter("customConnectorId"))
                    val attempt = oauthCompletionRequests.incrementAndGet()
                    if (attempt == 1) {
                        firstOauthCompletionStarted.countDown()
                        firstOauthCompletionGate?.await()
                    }
                    if (attempt <= oauthCompletion404Count) {
                        status(404)
                    } else {
                        upsertConnectedAccount(connectionId)
                        jsonResponse("""{"connectionId":"$connectionId"}""")
                    }
                }
                path == "/api/connector-account-access/policies" && request.method == "GET" ->
                    jsonResponse(
                        """[{"connectionId":"$connectionId","allowed":false,"enabled":false,"expiresAt":null}]""",
                    )
                else -> status(404)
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
            val missing = account.missingRequiredFields.jsonStrings()
            val configured = account.configuredFieldKeys.jsonStrings()
            return """{"id":"${account.id}","target":{"kind":"custom","customConnectorId":"$accountTargetConnectorId"},"authMethod":"$authMode","displayName":"${account.displayName}","isDefault":${account.id == defaultConnectionId},"externalId":null,"externalUsername":null,"externalEmail":null,"oauthScopes":null,"connectionStatus":"$status","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","missingRequiredFields":[$missing],"configuredFieldKeys":[$configured]}"""
        }
    }
}
