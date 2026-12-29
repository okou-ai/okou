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
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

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
            scope.expectCurrent { assertEquals(1, api.valuesWriteBodies.size) }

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
            assertAllFalse(customAuth.canDismiss, overlay.canDismiss)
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
            hideAfterUnconfirmedWrite(id)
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
            hideAfterUnconfirmedWrite(id)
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
            scope.expectCurrent { assertEquals(1, api.valuesWriteBodies.size) }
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
    fun incompatibleReadbackDuringReceiptClearsReconcilingAndAllowsDismiss() =
        runCustomTest(TestApi(accountTargetConnectorId = "99999999-9999-4999-8999-999999999999")) {
            openCustomState("custom-incompatible-readback", connectRequest("Continue"))
            assertReadbackMismatchClearsReconciling()

            val readsAfterFailure = api.connectionsReadCount.get()
            scope.advanceTimeBy(35.seconds)
            scope.expectCurrent { assertEquals(readsAfterFailure, api.connectionsReadCount.get()) }

            model.closeAuthorization()
            assertAllNull(model.authorizing.value, customAuth.state.value)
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

            suspend fun checkStatus(
                status: Int,
                expected: ConnectorProblem,
                verifySession: (() -> Unit)? = null,
            ) {
                api.failGetStatus = status
                assertTrue(model.openAuthorization(id, entry))
                customAuth.state.first { it != null }
                customAuth.submitValues(mapOf("api_token" to "secret-value"))
                val result = customAuth.state.first { it != null && !it.busy && it.problem != null }
                if (verifySession != null) scope.runCurrent()
                assertNull("HTTP $status", result?.step)
                assertEquals("HTTP $status", expected, result?.problem)
                verifySession?.invoke()
                assertEquals(listReadsAfterOpen, api.listReadCount.get())
                model.closeAuthorization()
                assertNull(model.authorizing.value)
            }

            api.getResponseIdOverride = null
            checkStatus(404, ConnectorProblem.AuthorizationIncomplete)
            checkStatus(403, ConnectorProblem.Failed) { assertTrue(sessionFailures.isEmpty()) }
            checkStatus(401, ConnectorProblem.Failed) {
                assertEquals(401, (sessionFailures.single() as? ApiFailure.Http)?.status)
            }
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
                    // MockWebServer uses real time. Keep the default monotonic deadline so
                    // runTest cannot expire the proof while a receipt request is in flight.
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

        suspend fun hideAfterUnconfirmedWrite(id: String) {
            openCustomAuth(id, connectRequest("Continue"))
            customAuth.pause()
            api.failConnectionsReadStatus = 503
            customAuth.submitValues(mapOf("api_token" to "tok"))
            awaitReceiptIdle()
            model.hideAuthorizationForNavigation()
            api.failConnectionsReadStatus = null
        }

        suspend fun assertReadbackMismatchClearsReconciling() {
            customAuth.submitValues(mapOf("api_token" to "secret-value"))
            val settled = customAuth.state.first { it != null && !it.busy && it.problem != null }
            assertNull(settled?.step)
            assertFalse(settled?.reconciling == true)
            assertEquals(ConnectorProblem.AuthorizationUnconfirmed, settled?.problem)
            assertAllTrue(customAuth.canDismiss, overlay.canDismiss)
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
