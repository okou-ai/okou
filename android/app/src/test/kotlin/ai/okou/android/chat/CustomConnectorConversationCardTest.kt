package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.politeLiveRegion
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class CustomConnectorConversationCardTest : ActivityComposeFixture() {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val customId = CUSTOM_TEST_CONNECTOR_ID
    private val secondCustomId = CUSTOM_TEST_SECOND_CONNECTOR_ID
    private val connectionId = CUSTOM_TEST_CONNECTION_ID
    private val secondConnectionId = CUSTOM_TEST_SECOND_CONNECTION_ID
    private val onSheet = inTag("connector-sheet")
    private val card = hasTestTag("connector-conversation-card") and hasClickAction()
    private val connectButton = hasText("Connect account") and hasClickAction()
    private val tokenInput =
        hasTestTag("connector-input") and
            hasContentDescription("API Token (required)") and
            hasSetTextAction()

    private fun customCard(
        path: String,
        action: ConnectorConversationAction.CustomAuthorization,
        callbackPrompt: String?,
        encodedCallback: String?,
    ): ConversationActionBlock.Connector {
        val suffix = encodedCallback?.let { "&callbackPrompt=$it" }.orEmpty()
        return ConversationActionBlock.Connector(
            "/connectors/$path?threadId=$threadId$suffix",
            ConnectorConversationRequest(threadId, callbackPrompt, action),
        )
    }

    private fun connectBlock(callbackPrompt: String? = null, encodedCallback: String? = null) =
        customCard(
            "_crm/connect",
            ConnectorConversationAction.CustomConnect("_crm"),
            callbackPrompt,
            encodedCallback,
        )

    private fun reconnectBlock(callbackPrompt: String? = null, encodedCallback: String? = null) =
        customCard(
            "custom:$customId/reconnect/$connectionId",
            ConnectorConversationAction.CustomReconnect(customId, connectionId),
            callbackPrompt,
            encodedCallback,
        )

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

    private fun recordSends(
        sent: CopyOnWriteArrayList<SendRequestVariant1>,
    ): (SendRequestVariant1) -> AcceptedInput = {
        sent += it
        AcceptedInput(threadId)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customConnectManualCardSubmitsRequiredFields() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        compose.withConnectorServer(
            customApi(
                iconDataUrl = VALID_ICON,
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","description":"From your dashboard","kind":"secret","required":true},{"key":"base_url","label":"Base URL","kind":"variable","required":false}]""",
            ),
        ) {
            renderConversation(send = recordSends(sent)) {
                val link =
                    "/connectors/_crm/connect?threadId=$threadId&callbackPrompt=Continue%20with%20CRM"
                ActionCardMarkdown("[Connect CRM]($link)", ConversationActionContext(threadId))
            }
            awaitAnyMatch(connectButton).performClick()
            waitAny(hasText("Connect account · Internal CRM") and onSheet)
            node(hasText("From your dashboard") and onSheet).assertIsDisplayed()
            val sheetSubmit = connectButton and onSheet
            node(sheetSubmit).assertIsNotEnabled()
            node(tokenInput).performTextReplacement("secret-value")
            node(sheetSubmit).assertIsEnabled().performClick()
            waitAny(hasText("Follow-up sent", substring = true))
            assertEquals("Continue with CRM", sent.single().prompt)
        }
    }

    @Test
    fun customReconnectCardShowsConfiguredHintAndSubmitsMissingField() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        compose.withConnectorServer(
            customApi(
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","kind":"secret","required":true},{"key":"base_url","label":"Base URL","description":"Service endpoint","kind":"variable","required":true}]""",
                initialAccountExists = true,
                missingRequiredFields = listOf("api_token"),
                configuredFieldKeys = listOf("base_url"),
            ),
        ) {
            renderCard(
                reconnectBlock("Resume reconnect", "Resume%20reconnect"),
                send = recordSends(sent),
            )
            waitAny(card and hasText("Reconnect", substring = true))
            node(card and hasText("Team CRM", substring = true)).assertIsDisplayed()
            node(card).performClick()
            waitAny(hasText("Configured · Service endpoint") and onSheet)
            val sheetSubmit = hasText("Reconnect") and hasClickAction() and onSheet
            node(sheetSubmit).assertIsNotEnabled()
            node(tokenInput).performTextReplacement("new-secret")
            node(sheetSubmit).assertIsEnabled().performClick()
            waitAny(hasText("Follow-up sent", substring = true))
            assertEquals("Resume reconnect", sent.single().prompt)
        }
    }

    @Test
    fun customReconnectDoesNotDisplayRawConnectorIdWhenReadFails() =
        compose.withConnectorServer(customApi(failListStatus = 500)) {
            renderCard(reconnectBlock())
            val failedText = compose.activity.getString(UiR.string.conversation_action_check_failed)
            waitAny(hasText(failedText, substring = true))
            assertFalse(hasAny(hasText(customId, substring = true)))
        }

    @Test
    fun noneAuthModeWithNoFieldsEnablesConnectImmediatelyAndSettlesConnected() =
        compose.withConnectorServer(customApi(authMode = "none", fieldsJson = "[]")) {
            renderCard(connectBlock())
            awaitAnyMatch(connectButton).performClick()
            awaitAnyMatch(connectButton and onSheet).assertIsEnabled().performClick()
            waitAny(hasText("Connected", substring = true))
        }

    @Test
    fun oauthCustomConnectorShowsBrowserActionsAndCompletesOnCheck() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        compose.withConnectorServer(
            customApi(authMode = "oauth", fieldsJson = "[]", oauthStartResult = "authorization"),
        ) {
            renderCard(connectBlock("Continue OAuth", "Continue%20OAuth"), send = recordSends(sent))
            awaitAnyMatch(connectButton).performClick()

            awaitAnyMatch(hasText("Continue to provider") and hasClickAction()).performClick()
            val check = hasText("Check authorization") and hasClickAction()
            waitAny(check)
            text("Open provider page").assertIsDisplayed().assertIsEnabled()
            node(check).performClick()
            waitAny(hasText("Follow-up sent", substring = true))
            assertEquals("Continue OAuth", sent.single().prompt)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customMemberApprovalNamesItsConnectorAndApproves() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        compose.withConnectorServer(
            customApi(
                iconDataUrl = VALID_ICON,
                includeSecondConnectorWithBadIcon = true,
                initialConnected = true,
                initialAccountExists = true,
            ),
        ) {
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
            renderConversation(send = recordSends(sent)) {
                Column {
                    ConnectorConversationCard(firstBlock, "msg-1", Modifier)
                    ConnectorConversationCard(secondBlock, "msg-2", Modifier)
                }
            }
            compose.waitUntilNodeCount(card, 2, 10_000)
            compose.onAllNodes(card)[1].performClick()
            waitAny(hasText("Fallback CRM") and inApprovalSheet)
            compose.closeApproval()
            compose.onAllNodes(card)[0].performClick()
            waitAny(hasText("Internal CRM") and inApprovalSheet)
            assertMissing("Allow for 1 hour")
            node(hasText("Allow") and hasClickAction() and inApprovalSheet).performClick()
            waitAny(hasText("Follow-up sent", substring = true))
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
    fun integrationManagedCustomReconnectRendersUnavailableActionCard() =
        compose.withConnectorServer(
            customApi(authMode = "oauth", fieldsJson = "[]", providerAdapter = "feishu"),
        ) {
            renderCard(reconnectBlock())
            waitAny(hasText("Action unavailable"))
        }

    @Test
    fun cancellingManualSheetClearsSecretInputOnReopen() =
        compose.withConnectorServer(customApi()) {
            renderCard(connectBlock())
            awaitAnyMatch(connectButton).performClick()
            awaitAnyMatch(tokenInput).performTextReplacement("temporary-secret")
            node(connectButton and onSheet).assertIsEnabled()
            node(hasText("Cancel") and onSheet).performClick()
            waitGone(hasTestTag("connector-sheet"), 5_000)
            node(connectButton).performClick()
            waitAny(tokenInput)
            node(connectButton and onSheet).assertIsNotEnabled()
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", fontScale = 2f)
    fun narrowHighFontScaleDarkThemeKeepsCardAndSheetActionsReachable() =
        compose.withConnectorServer(customApi(iconDataUrl = VALID_ICON)) {
            renderCard(connectBlock(), dark = true)
            awaitAnyMatch(connectButton).performClick()
            val cancelBounds = awaitAnyMatch(hasText("Cancel") and onSheet).bounds()
            val submitBounds = node(connectButton and onSheet).getUnclippedBoundsInRoot()
            assertTrue(cancelBounds.width.value > 0f && cancelBounds.height.value > 0f)
            assertTrue(submitBounds.width.value > 0f && submitBounds.height.value > 0f)
        }

    @Test
    fun unhealthyCustomReconnectNamesTheAccountAndReconnectRequired() =
        compose.withConnectorServer(
            customApi(initialAccountExists = true, externalEmail = "crm@example.com"),
        ) {
            renderCard(reconnectBlock())
            waitAny(hasText("Reconnect required", substring = true))
            tag("connector-conversation-card")
                .assertIsDisplayed()
                .assert(hasText("Team CRM", substring = true))
        }

    @Test
    fun unhealthyBuiltinAuthorizationNamesTheAccountAndReconnectRequired() =
        compose.withConnectorApi { fixture ->
            fixture.expiredExactAccountId = CONNECTOR_CALENDAR_PRIMARY
            val block = calendarCard(threadId, CONNECTOR_CALENDAR_PRIMARY)
            renderCard(block)
            waitAny(hasText("Reconnect required", substring = true))
            tag("connector-conversation-card")
                .assertIsDisplayed()
                .assert(hasText("工作日历", substring = true))
                .assert(politeLiveRegion)
        }

    @Test
    fun reuseAccountRefreshShowsCheckingRequestWithoutStackingConnected() =
        compose.withConnectorApi { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val block = calendarCard(threadId)
            renderCard(block, invalidations = changes)
            waitAny(hasText("Connected", substring = true))
            val gate = CountDownLatch(1)
            fixture.accountsReplyGate = gate
            releaseLatches(gate) {
                onIdle {
                    check(changes.tryEmit(ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR))))
                }
                waitAny(hasText("Checking request…", substring = true))
                partialText("Connected").assertDoesNotExist()
                gate.countDown()
                waitAny(hasText("Connected", substring = true))
                partialText("Checking request…").assertDoesNotExist()
            }
        }

    private fun customApi(
        authMode: String = "manual",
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
