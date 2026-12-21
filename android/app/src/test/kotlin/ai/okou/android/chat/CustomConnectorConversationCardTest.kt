package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.TestOkouApplication
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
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
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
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
    private val customId = CUSTOM_TEST_CONNECTOR_ID
    private val secondCustomId = CUSTOM_TEST_SECOND_CONNECTOR_ID
    private val connectionId = CUSTOM_TEST_CONNECTION_ID
    private val secondConnectionId = CUSTOM_TEST_SECOND_CONNECTION_ID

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
    ) = compose.renderConnectorActionCard(service, block, dark = dark, send = send)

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
            customApi(
                authMode = "manual",
                iconDataUrl = VALID_ICON,
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","description":"From your dashboard","kind":"secret","required":true},{"key":"base_url","label":"Base URL","kind":"variable","required":false}]""",
            ),
        ) { service ->
            compose.renderConnectorConversation(service, send = recordSends(sent)) {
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
            customApi(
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
        withCustomServer(customApi(authMode = "manual", failListStatus = 500)) { service ->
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
        withCustomServer(customApi(authMode = "none", fieldsJson = "[]")) { service ->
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
            customApi(authMode = "oauth", fieldsJson = "[]", oauthStartResult = "authorization"),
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
            customApi(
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
            compose.renderConnectorConversation(service, send = recordSends(sent)) {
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
            customApi(authMode = "oauth", fieldsJson = "[]", providerAdapter = "feishu"),
        ) { service ->
            renderCard(service, reconnectBlock())
            await(hasText("Action unavailable"))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun cancellingManualSheetClearsSecretInputOnReopen() {
        withCustomServer(customApi(authMode = "manual")) { service ->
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
        withCustomServer(customApi(authMode = "manual", iconDataUrl = VALID_ICON)) { service ->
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
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun unhealthyCustomReconnectShowsDistinctEmailAndReauthorizationRequired() {
        withCustomServer(
            customApi(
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

    private fun withCustomServer(
        apiFixture: CustomConnectorTestApi,
        verify: (ConnectorService) -> Unit,
    ) = withMockConnectorService({ it.dispatcher = apiFixture }) { _, service -> verify(service) }

    private fun customApi(
        authMode: String,
        iconDataUrl: String? = null,
        fieldsJson: String =
            """[{"key":"api_token","label":"API Token","kind":"secret","required":true}]""",
        providerAdapter: String? = null,
        oauthStartResult: String = "authorization",
        includeSecondConnectorWithBadIcon: Boolean = false,
        initialConnected: Boolean = false,
        initialAccountExists: Boolean = false,
        missingRequiredFields: List<String> = emptyList(),
        configuredFieldKeys: List<String> = emptyList(),
        failListStatus: Int? = null,
        externalEmail: String? = null,
    ): CustomConnectorTestApi {
        val accounts = mutableListOf<CustomAccountFixture>()
        if (initialAccountExists) {
            accounts +=
                CustomAccountFixture(
                    id = connectionId,
                    displayName = "Team CRM",
                    connected = initialConnected,
                    missingRequiredFields = missingRequiredFields,
                    configuredFieldKeys = configuredFieldKeys,
                    externalEmail = externalEmail,
                )
            if (includeSecondConnectorWithBadIcon) {
                accounts +=
                    CustomAccountFixture(
                        id = secondConnectionId,
                        displayName = "Team CRM",
                        connected = initialConnected,
                        connectorId = secondCustomId,
                    )
            }
        }
        return CustomConnectorTestApi(
            authMode = authMode,
            fieldsJson = fieldsJson,
            iconDataUrl = iconDataUrl,
            providerAdapter = providerAdapter,
            oauthStartResult = oauthStartResult,
            oauthAttemptId = "attempt-ui",
            includeSecondConnectorWithBadIcon = includeSecondConnectorWithBadIcon,
            initialAccounts = accounts,
            defaultConnectionId = connectionId.takeIf { initialAccountExists },
            failListStatus = failListStatus,
            failListRetryAfter = "0",
        )
    }

    companion object {
        private const val VALID_ICON = VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
    }
}
