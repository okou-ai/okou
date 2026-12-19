package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.resolvePalette
import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class CustomConnectorConversationCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val customId = "44444444-4444-4444-8444-444444444444"
    private val secondCustomId = "66666666-6666-4666-8666-666666666666"
    private val connectionId = "33333333-3333-4333-8333-333333333333"
    private val secondConnectionId = "55555555-5555-4555-8555-555555555555"

    private val onSheet = hasAnyAncestor(hasTestTag("connector-sheet"))
    private val connectButton = hasText("Connect account") and hasClickAction()
    private val tokenInput =
        hasTestTag("connector-input") and
            hasContentDescription("API Token (required)") and
            hasSetTextAction()

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntilAtLeastOneExists(matcher, 10_000)
    }

    private fun connectBlock(
        callbackPrompt: String? = null,
        encodedCallback: String? = null,
    ): ConversationActionBlock.Connector {
        val suffix = encodedCallback?.let { "&callbackPrompt=$it" }.orEmpty()
        return ConversationActionBlock.Connector(
            "/connectors/_crm/connect?threadId=$threadId$suffix",
            ConnectorConversationRequest(
                threadId,
                callbackPrompt,
                ConnectorConversationAction.CustomConnect("_crm"),
            ),
        )
    }

    private fun reconnectBlock(
        callbackPrompt: String? = null,
        encodedCallback: String? = null,
    ): ConversationActionBlock.Connector {
        val suffix = encodedCallback?.let { "&callbackPrompt=$it" }.orEmpty()
        return ConversationActionBlock.Connector(
            "/connectors/custom:$customId/reconnect/$connectionId?threadId=$threadId$suffix",
            ConnectorConversationRequest(
                threadId,
                callbackPrompt,
                ConnectorConversationAction.CustomReconnect(customId, connectionId),
            ),
        )
    }

    private fun approvalBlock(
        connectorId: String,
        accountId: String,
        requestId: String,
        prompt: String,
    ) =
        ConversationActionBlock.Connector(
            "/connectors/accounts/$accountId/member-approval",
            ConnectorConversationRequest(
                threadId,
                prompt,
                ConnectorConversationAction.MemberApproval(
                    connectorId,
                    custom = true,
                    accountId,
                    requestId,
                ),
            ),
        )

    private fun renderCard(
        service: ConnectorService,
        block: ConversationActionBlock.Connector,
        dark: Boolean = false,
        send: (SendRequestVariant1) -> AcceptedInput = { error("No callback") },
    ) {
        renderUi(service, dark = dark, send = send) {
            ConnectorConversationCard(block, "assistant-message", Modifier)
        }
    }

    private fun recordSends(
        sent: CopyOnWriteArrayList<SendRequestVariant1>,
    ): (SendRequestVariant1) -> AcceptedInput = {
        sent += it
        AcceptedInput(threadId)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customConnectManualCardRendersValidPngIconAndSubmitsRequiredFields() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        withCustomServer(
            CustomUiApi(
                authMode = "manual",
                iconDataUrl = VALID_ICON,
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","description":"From your dashboard","kind":"secret","required":true},{"key":"base_url","label":"Base URL","kind":"variable","required":false}]""",
            ),
        ) { service ->
            renderUi(service, send = recordSends(sent)) {
                val link =
                    "/connectors/_crm/connect?threadId=$threadId&callbackPrompt=Continue%20with%20CRM"
                HistoryMarkdown(
                    source = "[Connect CRM]($link)",
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "assistant-message",
                    artifactTurnKey = "assistant-message",
                    actionContext = ConversationActionContext(threadId),
                )
            }
            await(connectButton)
            await(hasTestTag("custom-connector-icon-image"))
            compose.onNode(connectButton).performClick()

            await(hasText("Connect account · Internal CRM") and onSheet)
            compose.onNode(hasText("From your dashboard") and onSheet).assertIsDisplayed()
            val sheetSubmit = connectButton and onSheet
            compose.onNode(sheetSubmit).assertIsNotEnabled()

            compose.onNode(tokenInput).performTextReplacement("secret-value")
            compose.onNode(sheetSubmit).assertIsEnabled().performClick()
            await(hasText("Follow-up sent"))
            assertEquals("Continue with CRM", sent.single().prompt)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun customReconnectCardShowsMonogramConfiguredHintAndSubmitsMissingField() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        withCustomServer(
            CustomUiApi(
                authMode = "manual",
                iconDataUrl = null,
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","kind":"secret","required":true},{"key":"base_url","label":"Base URL","description":"Service endpoint","kind":"variable","required":true}]""",
                initialConnected = false,
                initialAccountExists = true,
                missingRequiredFields = listOf("api_token"),
                configuredFieldKeys = listOf("base_url"),
            ),
        ) { service ->
            renderCard(
                service,
                reconnectBlock("Resume reconnect", "Resume%20reconnect"),
                send = recordSends(sent),
            )
            val reauthorize = hasText("Reauthorize") and hasClickAction()
            await(reauthorize)
            compose.onNode(hasTestTag("custom-connector-icon-monogram")).assertIsDisplayed()
            compose.onNodeWithText("Team CRM").assertIsDisplayed()
            compose.onNode(reauthorize).performClick()

            await(hasText("Configured · Service endpoint") and onSheet)
            val sheetSubmit = reauthorize and onSheet
            compose.onNode(sheetSubmit).assertIsNotEnabled()
            compose.onNode(tokenInput).performTextReplacement("new-secret")
            compose.onNode(sheetSubmit).assertIsEnabled().performClick()
            await(hasText("Follow-up sent"))
            assertEquals("Resume reconnect", sent.single().prompt)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun customReconnectDoesNotDisplayRawConnectorIdWhenReadFails() {
        withCustomServer(CustomUiApi(authMode = "manual", failListStatus = 500)) { service ->
            renderCard(service, reconnectBlock())
            val failedText = compose.activity.getString(UiR.string.conversation_action_check_failed)
            await(hasText(failedText))
            assertTrue(
                compose
                    .onAllNodes(hasText(customId, substring = true))
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
            assertTrue(
                compose
                    .onAllNodes(hasTestTag("custom-connector-icon-monogram"))
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun noneAuthModeWithNoFieldsEnablesConnectImmediatelyAndSettlesConnected() {
        withCustomServer(CustomUiApi(authMode = "none", fieldsJson = "[]")) { service ->
            renderCard(service, connectBlock())
            await(connectButton)
            compose.onNode(connectButton).performClick()

            val sheetSubmit = connectButton and onSheet
            await(sheetSubmit)
            compose.onNode(sheetSubmit).assertIsEnabled().performClick()
            await(hasText("Connected"))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun oauthCustomConnectorShowsBrowserActionsAndCompletesOnCheck() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        withCustomServer(
            CustomUiApi(authMode = "oauth", fieldsJson = "[]", oauthStartResult = "authorization"),
        ) { service ->
            renderCard(
                service,
                connectBlock("Continue OAuth", "Continue%20OAuth"),
                send = recordSends(sent),
            )
            await(connectButton)
            compose.onNode(connectButton).performClick()

            val continueToProvider = hasText("Continue to provider") and hasClickAction()
            await(continueToProvider)
            compose.onNode(continueToProvider).performClick()

            val check = hasText("Check authorization") and hasClickAction()
            await(check)
            compose.onNodeWithText("Open provider page").assertIsDisplayed().assertIsEnabled()
            compose.onNode(check).performClick()
            await(hasText("Follow-up sent"))
            assertEquals("Continue OAuth", sent.single().prompt)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customMemberApprovalRendersPngIconAndMonogramFallbackAndApproves() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        withCustomServer(
            CustomUiApi(
                authMode = "manual",
                iconDataUrl = VALID_ICON,
                includeSecondConnectorWithBadIcon = true,
                initialConnected = true,
                initialAccountExists = true,
            ),
        ) { service ->
            val firstBlock =
                approvalBlock(
                    customId,
                    connectionId,
                    "30000000-0000-4000-8000-000000000051",
                    "Proceed with custom CRM",
                )
            val secondBlock =
                approvalBlock(
                    secondCustomId,
                    secondConnectionId,
                    "30000000-0000-4000-8000-000000000052",
                    "Proceed with broken icon CRM",
                )
            renderUi(service, send = recordSends(sent)) {
                Column {
                    ConnectorConversationCard(firstBlock, "msg-1", Modifier)
                    ConnectorConversationCard(secondBlock, "msg-2", Modifier)
                }
            }
            await(hasTestTag("custom-connector-icon-image"))
            await(hasTestTag("custom-connector-icon-monogram"))
            compose.onNodeWithText("Internal CRM").assertIsDisplayed()
            compose.onNodeWithText("Fallback CRM").assertIsDisplayed()

            compose.onNodeWithText("Allow for 1 hour").assertDoesNotExist()
            compose.onAllNodes(hasText("Allow") and hasClickAction())[0].performClick()
            await(hasText("Follow-up sent"))
            assertTrue(
                sent
                    .single()
                    .prompt
                    .orEmpty()
                    .contains("switch custom:$customId --connection-id $connectionId"),
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun integrationManagedCustomReconnectRendersUnavailableActionCard() {
        withCustomServer(
            CustomUiApi(authMode = "oauth", fieldsJson = "[]", providerAdapter = "feishu"),
        ) { service ->
            renderCard(service, reconnectBlock())
            await(hasText("Action unavailable"))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun cancellingManualSheetClearsSecretInputOnReopen() {
        withCustomServer(CustomUiApi(authMode = "manual")) { service ->
            renderCard(service, connectBlock())
            await(connectButton)
            compose.onNode(connectButton).performClick()

            await(tokenInput)
            compose.onNode(tokenInput).performTextReplacement("temporary-secret")
            compose.onNode(connectButton and onSheet).assertIsEnabled()
            compose.onNode(hasText("Cancel") and onSheet).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("connector-sheet")).fetchSemanticsNodes().isEmpty()
            }

            compose.onNode(connectButton).performClick()
            await(tokenInput)
            compose.onNode(connectButton and onSheet).assertIsNotEnabled()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", fontScale = 2f)
    fun narrowHighFontScaleDarkThemeKeepsCardAndSheetActionsReachable() {
        withCustomServer(CustomUiApi(authMode = "manual", iconDataUrl = VALID_ICON)) { service ->
            renderCard(service, connectBlock(), dark = true)
            await(connectButton)
            compose.onNode(connectButton).performClick()

            await(hasText("Cancel") and onSheet)
            val cancelBounds =
                compose.onNode(hasText("Cancel") and onSheet).getUnclippedBoundsInRoot()
            val submitBounds = compose.onNode(connectButton and onSheet).getUnclippedBoundsInRoot()
            assertTrue(cancelBounds.width.value > 0f && cancelBounds.height.value > 0f)
            assertTrue(submitBounds.width.value > 0f && submitBounds.height.value > 0f)
        }
    }

    @Test
    fun connectorFieldConfiguredIsLocalizedAcrossAllSupportedLocales() {
        val english = localizedString("en-US", ConnectorsR.string.connector_field_configured)
        assertEquals("Configured", english)
        val otherLocales =
            listOf(
                "zh-CN",
                "zh-TW",
                "ja-JP",
                "ko-KR",
                "de-DE",
                "es-ES",
                "fr-FR",
                "it-IT",
                "pt-BR",
                "id-ID",
                "hi-IN",
            )
        for (tag in otherLocales) {
            val translated = localizedString(tag, ConnectorsR.string.connector_field_configured)
            assertTrue("Blank translation for $tag", translated.isNotBlank())
            assertNotEquals("Missing localization for $tag", english, translated)
        }
    }

    private fun localizedString(languageTag: String, resId: Int): String {
        val base = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration(base.resources.configuration)
        config.setLocales(LocaleList(Locale.forLanguageTag(languageTag)))
        return base.createConfigurationContext(config).resources.getString(resId)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun unhealthyCustomReconnectShowsDistinctEmailAndReauthorizationRequired() {
        withCustomServer(
            CustomUiApi(
                authMode = "manual",
                initialConnected = false,
                initialAccountExists = true,
                externalEmail = "crm@example.com",
            ),
        ) { service ->
            renderCard(service, reconnectBlock())
            await(hasText("Reauthorization required"))
            compose.onNodeWithText("Team CRM").assertIsDisplayed()
            compose.onNodeWithText("crm@example.com").assertIsDisplayed()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Reauthorization required")
                .assertIsDisplayed()
                .assertTextColor(colors.error)
        }
    }

    private fun withCustomServer(apiFixture: CustomUiApi, verify: (ConnectorService) -> Unit) {
        MockWebServer().use { server ->
            server.dispatcher = apiFixture
            server.start()
            val transport =
                ApiTransport(
                    server.url("/"),
                    { "workspace-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
            transport.use { verify(ConnectorService(transport) {}) }
        }
    }

    private fun renderUi(
        service: ConnectorService,
        dark: Boolean = false,
        send: (SendRequestVariant1) -> AcceptedInput,
        content: @Composable () -> Unit,
    ) {
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1) = send(request)
            }
        compose.setContent {
            val auth = viewModel {
                ConnectorModel(service, authorized = { true }, sessionFailure = { throw it })
            }
            val cards = viewModel {
                val overlays = ConversationCardOverlaySlot()
                val overlay = ConversationConnectorAuthorization(auth, overlays)
                ConversationActionCards.forTesting(overlays = overlays) { scope ->
                    ConversationActionCardStores(
                        connectors =
                            ConnectorCardStores(
                                service,
                                composer,
                                overlay,
                                {},
                                { throw it },
                                scope,
                            ),
                    )
                }
            }
            val model = checkNotNull(cards.connectors?.authorization)
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                OkouTheme(dark = dark) {
                    content()
                    ConnectorConversationAuthorizationHost(model)
                }
            }
        }
    }

    private inner class CustomUiApi(
        private val authMode: String,
        private val iconDataUrl: String? = null,
        private val fieldsJson: String =
            """[{"key":"api_token","label":"API Token","kind":"secret","required":true}]""",
        private val providerAdapter: String? = null,
        private val oauthStartResult: String = "authorization",
        private val includeSecondConnectorWithBadIcon: Boolean = false,
        initialConnected: Boolean = false,
        initialAccountExists: Boolean = false,
        private val missingRequiredFields: List<String> = emptyList(),
        private val configuredFieldKeys: List<String> = emptyList(),
        private val failListStatus: Int? = null,
        private val externalEmail: String? = null,
    ) : Dispatcher() {
        @Volatile private var connected = initialConnected
        @Volatile private var accountExists = initialAccountExists

        private fun firstConnectorJson(extraFields: String = ""): String {
            val icon = iconDataUrl?.let { """"$it"""" } ?: "null"
            val oauthConfig =
                if (providerAdapter != null)
                    """{"providerAdapter":"$providerAdapter","clientId":"client-id","authorizationUrl":"https://provider.example/oauth/authorize","tokenUrl":"https://provider.example/oauth/token","tokenEndpointAuthMethod":"client_secret_post","pkceMethod":"S256","scopes":["read"],"authorizationParams":{}}"""
                else "null"
            val managedFields =
                if (providerAdapter != null) {
                    ""","connected":$connected,"connectedAccountId":null,"missingRequiredFields":[],"configuredFieldKeys":[]"""
                } else ""
            return """{"id":"$customId","slug":"_crm","displayName":"Internal CRM","kind":"http","prefixTemplates":["https://api.example.com"],"iconDataUrl":$icon,"authMode":"$authMode","oauthConfig":$oauthConfig,"fields":$fieldsJson,"headerInjections":[],"queryInjections":[]$managedFields$extraFields}"""
        }

        @Synchronized
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = checkNotNull(request.requestUrl)
            val path = url.encodedPath
            return when {
                path == "/api/custom-connectors" && request.method == "GET" -> {
                    failListStatus?.let {
                        return MockResponse().setResponseCode(it).setHeader("Retry-After", "0")
                    }
                    val first = firstConnectorJson()
                    val list =
                        if (includeSecondConnectorWithBadIcon) {
                            val second =
                                """{"id":"$secondCustomId","slug":"_fallback","displayName":"Fallback CRM","kind":"http","prefixTemplates":["https://api.example.com"],"iconDataUrl":"data:image/png;base64,not-a-png","authMode":"manual","fields":[],"headerInjections":[],"queryInjections":[]}"""
                            "$first,$second"
                        } else first
                    json("""{"connectors":[$list]}""")
                }
                path == "/api/connector-accounts/connections" && request.method == "GET" -> {
                    if (!accountExists) {
                        json("""{"connections":[],"nextCursor":null,"defaultConnection":null}""")
                    } else {
                        val account = accountJson(connectionId, customId, connected)
                        json(
                            """{"connections":[$account],"nextCursor":null,"defaultConnection":$account}""",
                        )
                    }
                }
                path == "/api/custom-connectors/$customId/values" && request.method == "PUT" -> {
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    val targetId =
                        body["account"]?.jsonObject?.get("connectionId")?.jsonPrimitive?.content
                            ?: connectionId
                    accountExists = true
                    connected = true
                    json(firstConnectorJson(""","connectionId":"$targetId""""))
                }
                path == "/api/custom-connectors/$customId/oauth2/start" &&
                    request.method == "POST" -> {
                    if (oauthStartResult == "connected") {
                        accountExists = true
                        connected = true
                        json(
                            """{"result":"connected","connector":${firstConnectorJson()},"connectionId":"$connectionId"}""",
                        )
                    } else {
                        json(
                            """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-ui"}""",
                        )
                    }
                }
                path == "/api/connector-accounts/oauth-completions/attempt-ui" &&
                    request.method == "GET" -> {
                    accountExists = true
                    connected = true
                    json("""{"connectionId":"$connectionId"}""")
                }
                path == "/api/connector-accounts/$connectionId" && request.method == "GET" ->
                    json(accountJson(connectionId, customId, connected))
                path == "/api/connector-accounts/$secondConnectionId" && request.method == "GET" ->
                    json(accountJson(secondConnectionId, secondCustomId, connected))
                path == "/api/connector-account-access/policies" && request.method == "GET" -> {
                    val target =
                        if (url.queryParameter("customConnectorId") == secondCustomId)
                            secondConnectionId
                        else connectionId
                    json(
                        """[{"connectionId":"$target","allowed":false,"enabled":false,"expiresAt":null}]""",
                    )
                }
                path == "/api/connector-account-access/$connectionId/approve" &&
                    request.method == "POST" ->
                    json(
                        """{"connectionId":"$connectionId","allowed":true,"enabled":true,"expiresAt":"2099-01-01T00:00:00Z"}""",
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun accountJson(id: String, connectorId: String, isConnected: Boolean): String {
            val status = if (isConnected) "connected" else "reconnect-required"
            val missing =
                if (isConnected) "" else missingRequiredFields.joinToString(",") { """"$it"""" }
            val configured = configuredFieldKeys.joinToString(",") { """"$it"""" }
            val emailJson = externalEmail?.let { """"$it"""" } ?: "null"
            return """{"id":"$id","target":{"kind":"custom","customConnectorId":"$connectorId"},"authMethod":"$authMode","displayName":"Team CRM","isDefault":true,"externalId":null,"externalUsername":null,"externalEmail":$emailJson,"oauthScopes":null,"connectionStatus":"$status","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","missingRequiredFields":[$missing],"configuredFieldKeys":[$configured]}"""
        }

        private fun json(body: String) =
            MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }

    companion object {
        private const val VALID_ICON = VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
    }
}
