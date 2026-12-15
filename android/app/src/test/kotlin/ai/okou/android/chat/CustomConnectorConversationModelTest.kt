package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiClient
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorProblem
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.CustomConnectorAuthorizationStep
import ai.okou.android.connectors.CustomConnectorIconTest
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
        runTest(timeout = 10.seconds) {
            val api = CustomApi(authMode = "manual", iconDataUrl = VALID_ICON)
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            withCustomModel(
                api,
                send = {
                    sent += it
                    AcceptedInput(threadId)
                },
            ) { stores, _ ->
                val model = stores.authorization
                val id = "custom-manual-add"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Continue with CRM",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                assertEquals("Internal CRM", entry.customConnector?.displayName)
                assertEquals(VALID_ICON, entry.customConnector?.iconDataUrl)

                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                model.authorizing.first { it?.custom == true }
                model.customAuthorization.submitValues(
                    mapOf(
                        "api_token" to "  sk-live \n 9876 \t ",
                        "base_url" to "  https://crm.internal.example  ",
                    ),
                )
                model.entries.first { it[id]?.followup == FollowupState.Sent }

                val writeBody = Json.parseToJsonElement(api.valuesWriteBodies.single()).jsonObject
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
        }

    @Test
    fun noneAuthModeWithNoFieldsSubmitsEmptyValuesAndSettles() =
        runTest(timeout = 10.seconds) {
            val api = CustomApi(authMode = "none", fieldsJson = "[]")
            withCustomModel(api) { stores, _ ->
                val model = stores.authorization
                val id = "custom-none-add"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                model.authorizing.first { it?.custom == true }
                model.customAuthorization.submitValues(emptyMap())
                model.entries.first { it[id]?.phase == Phase.Applied }

                val writeBody = Json.parseToJsonElement(api.valuesWriteBodies.single()).jsonObject
                assertEquals(
                    "add",
                    writeBody
                        .getValue("account")
                        .jsonObject
                        .getValue("intent")
                        .jsonPrimitive
                        .content,
                )
                assertEquals(0, writeBody.getValue("values").jsonArray.size)
            }
        }

    @Test
    fun oauthAuthorizationOmitsNativeCallbackHeaderRetries404CompletionAndCompletes() =
        runTest(timeout = 10.seconds) {
            val api =
                CustomApi(
                    authMode = "oauth",
                    fieldsJson = "[]",
                    oauthStartResult = "authorization",
                    oauthCompletion404Count = 1,
                )
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            withCustomModel(
                api,
                send = {
                    sent += it
                    AcceptedInput(threadId)
                },
            ) { stores, _ ->
                val model = stores.authorization
                val id = "custom-oauth-add"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Resume after OAuth",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                model.authorizing.first { it?.custom == true }
                model.customAuthorization.startOAuth()
                val browser =
                    model.customAuthorization.state.first {
                        it?.step is CustomConnectorAuthorizationStep.Browser
                    }
                assertTrue(browser?.step is CustomConnectorAuthorizationStep.Browser)
                assertEquals(listOf<String?>(null), api.oauthStartNativeCallbackHeaders.toList())
                val startBody = Json.parseToJsonElement(api.oauthStartBodies.single()).jsonObject
                assertEquals(
                    "add",
                    startBody
                        .getValue("account")
                        .jsonObject
                        .getValue("intent")
                        .jsonPrimitive
                        .content,
                )

                model.customAuthorization.openBrowser { true }
                model.customAuthorization.checkAuthorization()
                runCurrent()
                advanceTimeBy(750.milliseconds)
                runCurrent()
                model.entries.first { it[id]?.followup == FollowupState.Sent }

                assertEquals(2, api.oauthCompletionRequests.get())
                assertEquals("Resume after OAuth", sent.single().prompt)
            }
        }

    @Test
    fun automaticOAuthImmediateConnectedReconcilesWithoutOpeningBrowser() =
        runTest(timeout = 10.seconds) {
            val api =
                CustomApi(
                    authMode = "automatic",
                    fieldsJson = "[]",
                    oauthStartResult = "connected",
                )
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            withCustomModel(
                api,
                send = {
                    sent += it
                    AcceptedInput(threadId)
                },
            ) { stores, _ ->
                val model = stores.authorization
                val id = "custom-auto-add"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Continue automatic",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                model.authorizing.first { it?.custom == true }
                model.customAuthorization.startOAuth()
                model.entries.first { it[id]?.followup == FollowupState.Sent }

                assertEquals(0, api.oauthCompletionRequests.get())
                assertEquals("Continue automatic", sent.single().prompt)
            }
        }

    @Test
    fun customConnectWithUnhealthyDefaultReauthorizesItAndDetectsDefaultChangeBeforeFollowup() =
        runTest(timeout = 10.seconds) {
            val api =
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
                    switchDefaultOnFollowupVerifyTo =
                        CustomAccountFixture(
                            id = secondConnectionId,
                            displayName = "Secondary CRM",
                            connected = true,
                        ),
                )
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            withCustomModel(
                api,
                send = {
                    sent += it
                    AcceptedInput(threadId)
                },
            ) { stores, _ ->
                val model = stores.authorization
                val id = "custom-unhealthy-default"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Continue after default check",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                val opened = model.customAuthorization.state.first { it != null }
                assertEquals(connectionId, opened?.connectionId)
                assertEquals(listOf("api_token"), opened?.missingRequiredFields)
                assertEquals(listOf("base_url"), opened?.configuredFieldKeys)

                model.customAuthorization.submitValues(mapOf("api_token" to "refreshed-token"))
                val mismatch = model.entries.first { it[id]?.defaultAccountMismatch == true }
                assertEquals(Phase.Ready, mismatch.getValue(id).phase)
                assertEquals(FollowupState.Idle, mismatch.getValue(id).followup)
                assertEquals(secondConnectionId, mismatch.getValue(id).customAccount?.id)
                assertTrue(sent.isEmpty())
            }
        }

    @Test
    fun customReconnectTargetsExactConnectionIdWithMissingRequiredFields() =
        runTest(timeout = 10.seconds) {
            val api =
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
                )
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            withCustomModel(
                api,
                send = {
                    sent += it
                    AcceptedInput(threadId)
                },
            ) { stores, _ ->
                val model = stores.authorization
                val id = "custom-reconnect"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Resume reconnect",
                        ConnectorConversationAction.CustomReconnect(customId, connectionId),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                val authState = model.customAuthorization.state.first { it != null }
                assertEquals(connectionId, authState?.connectionId)
                assertEquals("Expired CRM", authState?.accountLabel)
                assertEquals(listOf("api_token"), authState?.missingRequiredFields)
                assertEquals(listOf("base_url"), authState?.configuredFieldKeys)

                model.customAuthorization.submitValues(mapOf("api_token" to "new-secret"))
                model.entries.first { it[id]?.followup == FollowupState.Sent }

                val writeBody = Json.parseToJsonElement(api.valuesWriteBodies.single()).jsonObject
                val writeAccount = writeBody.getValue("account").jsonObject
                assertEquals("reconnect", writeAccount.getValue("intent").jsonPrimitive.content)
                assertEquals(
                    connectionId,
                    writeAccount.getValue("connectionId").jsonPrimitive.content,
                )
                assertEquals("Resume reconnect", sent.single().prompt)
            }
        }

    @Test
    fun integrationManagedReconnectIsUnavailableAndConnectUsesManagedStatusOnly() =
        runTest(timeout = 10.seconds) {
            val api =
                CustomApi(
                    authMode = "oauth",
                    fieldsJson = "[]",
                    providerAdapter = "feishu",
                    managedConnected = false,
                    oauthStartResult = "connected",
                )
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            withCustomModel(
                api,
                send = {
                    sent += it
                    AcceptedInput(threadId)
                },
            ) { stores, _ ->
                val model = stores.authorization
                val reconnectId = "feishu-reconnect"
                model.activate(
                    reconnectId,
                    ConnectorConversationRequest(
                        threadId,
                        "Reconnect Feishu",
                        ConnectorConversationAction.CustomReconnect(customId, connectionId),
                    ),
                )
                model.entries.first { it[reconnectId]?.phase == Phase.Unavailable }
                assertEquals(0, api.connectionsReadCount.get())

                val connectId = "feishu-connect"
                val connectRequest =
                    ConnectorConversationRequest(
                        threadId,
                        "Continue with Feishu",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(connectId, connectRequest)
                val ready = model.entries.first { it[connectId]?.phase == Phase.Ready }
                val entry = ready.getValue(connectId)
                assertEquals(0, api.connectionsReadCount.get())

                model.openCustomAuthorization(connectId, entry.customConnector, entry.customAccount)
                model.authorizing.first { it?.custom == true }
                model.customAuthorization.startOAuth()
                model.entries.first { it[connectId]?.followup == FollowupState.Sent }

                assertEquals(0, api.connectionsReadCount.get())
                val startBody = Json.parseToJsonElement(api.oauthStartBodies.single()).jsonObject
                assertEquals(
                    "add",
                    startBody
                        .getValue("account")
                        .jsonObject
                        .getValue("intent")
                        .jsonPrimitive
                        .content,
                )
                assertEquals("Continue with Feishu", sent.single().prompt)

                // Already-connected integration-managed connector continues directly without sheet.
                val reuseId = "feishu-reuse"
                model.activate(
                    reuseId,
                    ConnectorConversationRequest(
                        threadId,
                        "Already connected",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    ),
                )
                val reuseReady = model.entries.first { it[reuseId]?.phase == Phase.Ready }
                val reuseEntry = reuseReady.getValue(reuseId)
                model.openCustomAuthorization(
                    reuseId,
                    reuseEntry.customConnector,
                    reuseEntry.customAccount,
                )
                model.entries.first { it[reuseId]?.followup == FollowupState.Sent }
                assertNull(model.authorizing.value)
                assertEquals(0, api.connectionsReadCount.get())
                assertEquals(2, sent.size)
            }
        }

    @Test
    fun integrationManagedManualRespectsManagedMissingRequiredFields() =
        runTest(timeout = 10.seconds) {
            val api =
                CustomApi(
                    authMode = "manual",
                    fieldsJson =
                        """[{"key":"api_token","label":"API Token","kind":"secret","required":true},{"key":"base_url","label":"Base URL","kind":"variable","required":true}]""",
                    providerAdapter = "feishu",
                    managedConnected = false,
                    managedMissingRequiredFields = listOf("api_token"),
                    managedConfiguredFieldKeys = listOf("base_url"),
                )
            withCustomModel(api) { stores, _ ->
                val model = stores.authorization
                val id = "feishu-manual-partial"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                val opened = model.customAuthorization.state.first { it != null }
                assertNull(opened?.connectionId)
                assertEquals(listOf("api_token"), opened?.missingRequiredFields)
                assertEquals(listOf("base_url"), opened?.configuredFieldKeys)

                model.customAuthorization.submitValues(mapOf("api_token" to "managed-secret"))
                model.entries.first { it[id]?.phase == Phase.Applied }

                assertEquals(0, api.connectionsReadCount.get())
                val writeBody = Json.parseToJsonElement(api.valuesWriteBodies.single()).jsonObject
                assertEquals(1, writeBody.getValue("values").jsonArray.size)
            }
        }

    @Test
    fun uncertainValuesWritePreventsDuplicateSubmitAndTransientReadbackBlocksDismiss() =
        runTest(timeout = 10.seconds) {
            val api = CustomApi(authMode = "manual", failValuesWriteStatus = 500)
            withCustomModel(api) { stores, overlay ->
                val model = stores.authorization
                val id = "uncertain-write"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                model.authorizing.first { it?.custom == true }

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
                runCurrent()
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
                model.entries.first { it[id]?.phase == Phase.Applied }
                assertNull(model.authorizing.value)
                assertTrue(overlay.canDismiss)
            }
        }

    @Test
    fun externalInvalidationsRefreshCustomCardsAndHistoryReceiptSettlesWithoutResending() =
        runTest(timeout = 10.seconds) {
            val api = CustomApi(authMode = "manual")
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
            val chat = customChat(threadId)
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            withCustomModel(
                api,
                send = { error("Must not send followup for rejected/revoked history receipt") },
                invalidations = changes,
                history = history,
            ) { stores, _ ->
                val model = stores.authorization
                val id = "custom-invalidation"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        "Continue",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                model.entries.first { it[id]?.customConnector?.displayName == "Internal CRM" }

                api.displayName = "Renamed CRM"
                changes.emit(ChatChanges(connectorSlugs = setOf("_crm")))
                model.entries.first { it[id]?.customConnector?.displayName == "Renamed CRM" }

                api.displayName = "Updated By Custom ID"
                changes.emit(ChatChanges(connectorSlugs = setOf("custom:$customId")))
                model.entries.first {
                    it[id]?.customConnector?.displayName == "Updated By Custom ID"
                }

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
                model.entries.first { it[id]?.followup == FollowupState.Revoked }
            }
        }

    @Test
    fun hiddenNonDismissibleCustomAuthorizationBlocksMailDraftUntilReleased() =
        runTest(timeout = 10.seconds) {
            val api = CustomApi(authMode = "manual")
            withCustomModel(api) { stores, overlay ->
                val model = stores.authorization
                val id = "custom-blocks-mail"
                val request =
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.CustomConnect("_crm"),
                    )
                model.activate(id, request)
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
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
                model.entries.first { it[id]?.phase == Phase.Applied }
                assertNull(model.authorizing.value)
                assertTrue(overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, "gmail"))
            }
        }

    @Test
    fun missingTargetsReturnUnavailableAndServerFailureReturnsReadFailed() =
        runTest(timeout = 10.seconds) {
            val api = CustomApi(authMode = "manual")
            withCustomModel(api) { stores, _ ->
                val model = stores.authorization
                model.activate(
                    "missing-slug",
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.CustomConnect("_unknown"),
                    ),
                )
                model.entries.first { it["missing-slug"]?.phase == Phase.Unavailable }

                model.activate(
                    "missing-account",
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.CustomReconnect(customId, secondConnectionId),
                    ),
                )
                model.entries.first { it["missing-account"]?.phase == Phase.Unavailable }

                api.failListStatus = 503
                model.activate(
                    "read-failed",
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.CustomConnect("_crm"),
                    ),
                )
                model.entries.first { it["read-failed"]?.phase == Phase.ReadFailed }
            }
        }

    @Test
    fun customMemberApprovalLoadsDisplayNameAndIconDataUrlFromCustomConnectors() =
        runTest(timeout = 10.seconds) {
            val api =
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
                )
            withCustomModel(api) { stores, _ ->
                val model = stores.policy
                val requestId = "30000000-0000-4000-8000-000000000042"
                val request =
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
                model.activate(requestId, request)
                val ready = model.entries.first { it[requestId]?.phase == Phase.Ready }
                val entry = ready.getValue(requestId)
                assertEquals("Internal CRM", entry.branding?.label)
                assertEquals(VALID_ICON, entry.branding?.customIconDataUrl)
                assertEquals("Team CRM", entry.member?.label)
            }
        }

    @Test
    fun completingCustomAuthorizationRefreshesSiblingVisibleCustomCards() =
        runTest(timeout = 10.seconds) {
            val api =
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
                )
            withCustomModel(api) { stores, _ ->
                val model = stores.authorization
                val memberId = "30000000-0000-4000-8000-000000000043"
                val policy = stores.policy
                policy.activate(
                    memberId,
                    ConnectorConversationRequest(
                        threadId,
                        "Continue",
                        ConnectorConversationAction.MemberApproval(
                            customId,
                            true,
                            connectionId,
                            memberId,
                        ),
                    ),
                )
                val before = policy.entries.first { it[memberId]?.phase == Phase.Ready }
                assertEquals(true, before.getValue(memberId).member?.reconnectRequired)

                val connectId = "custom-connect-primary"
                val siblingConnectId = "custom-connect-sibling"
                val siblingReconnectId = "custom-reconnect-sibling"
                model.activate(
                    connectId,
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.CustomConnect("_crm"),
                    ),
                )
                model.activate(
                    siblingConnectId,
                    ConnectorConversationRequest(
                        threadId,
                        "Continue with sibling",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    ),
                )
                model.activate(
                    siblingReconnectId,
                    ConnectorConversationRequest(
                        threadId,
                        "Reconnect sibling",
                        ConnectorConversationAction.CustomReconnect(customId, connectionId),
                    ),
                )
                val ready =
                    model.entries.first {
                        it[connectId]?.phase == Phase.Ready &&
                            it[siblingConnectId]?.phase == Phase.Ready &&
                            it[siblingReconnectId]?.phase == Phase.Ready
                    }
                assertFalse(
                    ready.getValue(siblingConnectId).customAccount?.connected == true,
                )
                assertFalse(
                    ready.getValue(siblingReconnectId).customAccount?.connected == true,
                )

                val primary = ready.getValue(connectId)
                model.openCustomAuthorization(
                    connectId,
                    primary.customConnector,
                    primary.customAccount,
                )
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
                assertEquals(
                    connectionId,
                    refreshed.getValue(siblingConnectId).customAccount?.id,
                )
                assertEquals(
                    connectionId,
                    refreshed.getValue(siblingReconnectId).customAccount?.id,
                )
                val after =
                    policy.entries.first { it[memberId]?.member?.reconnectRequired == false }
                assertEquals("Expired CRM", after.getValue(memberId).member?.label)
            }
        }

    @Test
    fun incompatibleReadbackDuringReceiptClearsReconcilingAndAllowsDismiss() =
        runTest(timeout = 10.seconds) {
            val api =
                CustomApi(
                    authMode = "manual",
                    accountTargetConnectorId = "99999999-9999-4999-8999-999999999999",
                )
            withCustomModel(api) { stores, overlay ->
                val model = stores.authorization
                val id = "custom-incompatible-readback"
                model.activate(
                    id,
                    ConnectorConversationRequest(
                        threadId,
                        "Continue",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    ),
                )
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                model.customAuthorization.state.first { it != null }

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

                val readsAfterFailure = api.connectionsReadCount.get()
                advanceTimeBy(35.seconds)
                runCurrent()
                assertEquals(readsAfterFailure, api.connectionsReadCount.get())

                model.closeAuthorization()
                assertNull(model.authorizing.value)
                assertNull(model.customAuthorization.state.value)
            }
        }

    @Test
    fun integrationManagedReadbackAccountMismatchClearsReconcilingAndAllowsDismiss() =
        runTest(timeout = 10.seconds) {
            val api =
                CustomApi(
                    authMode = "manual",
                    providerAdapter = "feishu",
                    managedConnected = false,
                    managedConnectedAccountId = secondConnectionId,
                )
            withCustomModel(api) { stores, overlay ->
                val model = stores.authorization
                val id = "feishu-mismatch-readback"
                model.activate(
                    id,
                    ConnectorConversationRequest(
                        threadId,
                        "Continue",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    ),
                )
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                model.customAuthorization.state.first { it != null }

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

                model.closeAuthorization()
                assertNull(model.authorizing.value)
            }
        }

    @Test
    fun integrationManagedDefaultAccountMismatchSurvivesRefreshWhileConnectedAndClearsWhenDisconnected() =
        runTest(timeout = 10.seconds) {
            val api =
                CustomApi(
                    authMode = "manual",
                    providerAdapter = "feishu",
                    managedConnected = false,
                    managedConnectedAccountId = connectionId,
                    switchManagedAccountOnListCount = 3 to secondConnectionId,
                )
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            withCustomModel(
                api,
                send = {
                    sent += it
                    AcceptedInput(threadId)
                },
                invalidations = changes,
            ) { stores, _ ->
                val model = stores.authorization
                val id = "feishu-followup-mismatch"
                model.activate(
                    id,
                    ConnectorConversationRequest(
                        threadId,
                        "Continue",
                        ConnectorConversationAction.CustomConnect("_crm"),
                    ),
                )
                val ready = model.entries.first { it[id]?.phase == Phase.Ready }
                val entry = ready.getValue(id)
                model.openCustomAuthorization(id, entry.customConnector, entry.customAccount)
                model.customAuthorization.state.first { it != null }
                model.customAuthorization.submitValues(mapOf("api_token" to "secret-value"))

                val mismatched =
                    model.entries.first {
                        val current = it[id]
                        current?.phase == Phase.Ready &&
                            current.followup == FollowupState.Idle &&
                            current.defaultAccountMismatch
                    }
                assertTrue(mismatched.getValue(id).defaultAccountMismatch)
                assertTrue(sent.isEmpty())

                val readsBeforeConnectedRefresh = api.listReadCount.get()
                changes.tryEmit(ChatChanges(connectorSlugs = setOf("_crm")))
                val afterConnectedRefresh =
                    model.entries.first {
                        api.listReadCount.get() > readsBeforeConnectedRefresh &&
                            it[id]?.phase == Phase.Ready
                    }
                assertTrue(afterConnectedRefresh.getValue(id).defaultAccountMismatch)

                val readsBeforeDisconnectRefresh = api.listReadCount.get()
                api.managedConnected = false
                changes.tryEmit(ChatChanges(connectorSlugs = setOf("_crm")))
                val afterDisconnectedRefresh =
                    model.entries.first {
                        api.listReadCount.get() > readsBeforeDisconnectRefresh &&
                            it[id]?.phase == Phase.Ready
                    }
                assertFalse(afterDisconnectedRefresh.getValue(id).defaultAccountMismatch)
            }
        }

    private suspend fun kotlinx.coroutines.test.TestScope.withCustomModel(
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
                    val overlay = ConversationConnectorAuthorization(auth)
                    val composer =
                        object : ChatComposerService by TestChatComposerService() {
                            override suspend fun observeInput(threadId: String, eventId: String) =
                                InputObservation(threadId, eventId, null)

                            override suspend fun sendInput(request: SendRequestVariant1) =
                                send(request)
                        }
                    val cards =
                        ConversationActionCards.forTesting(invalidations) { scope ->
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
        private val switchManagedAccountOnListCount: Pair<Int, String>? = null,
        private val managedMissingRequiredFields: List<String> = emptyList(),
        private val managedConfiguredFieldKeys: List<String> = emptyList(),
        private val accountTargetConnectorId: String = customId,
        private val oauthStartResult: String = "authorization",
        private val oauthCompletion404Count: Int = 0,
        private val initialAccounts: MutableList<CustomAccountFixture> = mutableListOf(),
        @Volatile var defaultConnectionId: String? = null,
        private val switchDefaultOnFollowupVerifyTo: CustomAccountFixture? = null,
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
        val listReadCount = AtomicInteger()
        private var valuesWritten = false
        private var readAfterWriteCount = 0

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
                    val count = listReadCount.incrementAndGet()
                    switchManagedAccountOnListCount?.let { (threshold, switchedId) ->
                        if (count > threshold) managedConnectedAccountId = switchedId
                    }
                    json("""{"connectors":[${connectorObjectJson()}]}""")
                }
                path == "/api/connector-accounts/connections" && request.method == "GET" -> {
                    connectionsReadCount.incrementAndGet()
                    failConnectionsReadStatus?.let {
                        return MockResponse().setResponseCode(it)
                    }
                    if (valuesWritten && switchDefaultOnFollowupVerifyTo != null) {
                        readAfterWriteCount++
                        if (readAfterWriteCount >= 1) {
                            if (
                                initialAccounts.none { it.id == switchDefaultOnFollowupVerifyTo.id }
                            ) {
                                initialAccounts += switchDefaultOnFollowupVerifyTo
                            }
                            defaultConnectionId = switchDefaultOnFollowupVerifyTo.id
                        }
                    }
                    val accountsJson = initialAccounts.joinToString(",") { accountJson(it) }
                    val defaultAccount = defaultConnectionId?.let { id ->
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
                    val parsed = Json.parseToJsonElement(body).jsonObject
                    val targetId =
                        parsed["account"]?.jsonObject?.get("connectionId")?.jsonPrimitive?.content
                            ?: connectionId
                    if (providerAdapter != null) {
                        managedConnected = true
                    } else {
                        upsertConnectedAccount(targetId)
                    }
                    valuesWritten = true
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
        private const val VALID_ICON = CustomConnectorIconTest.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
    }
}
