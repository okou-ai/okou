package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ConnectorConversationAction as ConversationAction
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.politeLiveRegion
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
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
        action: ConversationAction.CustomAuthorization,
        callbackPrompt: String?,
        encodedCallback: String?,
    ): ExternalConversationActionBlock.Connector {
        val suffix = encodedCallback?.let { "&callbackPrompt=$it" }.orEmpty()
        return ExternalConversationActionBlock.Connector(
            "/connectors/$path?threadId=$threadId$suffix",
            ConnectorConversationRequest(threadId, callbackPrompt, action),
        )
    }

    private fun connectBlock(callbackPrompt: String? = null, encodedCallback: String? = null) =
        customCard(
            "_crm/connect",
            ConversationAction.CustomConnect("_crm"),
            callbackPrompt,
            encodedCallback,
        )

    private fun reconnectBlock(callbackPrompt: String? = null, encodedCallback: String? = null) =
        customCard(
            "custom:$customId/reconnect/$connectionId",
            ConversationAction.CustomReconnect(customId, connectionId),
            callbackPrompt,
            encodedCallback,
        )

    @Test
    fun customReconnectDoesNotDisplayRawConnectorIdWhenReadFails() =
        compose.withConnectorServer(customApi(failGetStatus = 500)) {
            renderCard(reconnectBlock())
            val failedText =
                compose.activity.getString(CardsR.string.conversation_action_check_failed)
            waitAny(hasText(failedText, substring = true))
            assertFalse(hasAny(hasText(customId, substring = true)))
        }

    @Test
    fun noneAuthModeWithNoFieldsConnectsWithOneClick() =
        compose.withConnectorServer(customApi(authMode = "none", fieldsJson = "[]")) {
            renderCard(connectBlock())
            awaitAnyMatch(connectButton).performClick()
            waitAny(hasText("Connected", substring = true))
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
            node(connectButton).clickAndExpect { waitAny(tokenInput) }
            node(connectButton and onSheet).assertIsNotEnabled()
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
            renderCard(calendarCard(threadId, CONNECTOR_CALENDAR_PRIMARY))
            waitAny(hasText("Reconnect required", substring = true))
            tag("connector-conversation-card")
                .assertIsDisplayed()
                .assert(hasText("工作日历", substring = true))
                .assert(politeLiveRegion)
        }

    private fun customApi(
        authMode: String = "manual",
        iconDataUrl: String? = null,
        fieldsJson: String =
            """[{"key":"api_token","label":"API Token","kind":"secret","required":true}]""",
        providerAdapter: String? = null,
        includeSecondConnectorWithBadIcon: Boolean = false,
        initialConnected: Boolean = false,
        initialAccountExists: Boolean = false,
        missingRequiredFields: List<String> = emptyList(),
        configuredFieldKeys: List<String> = emptyList(),
        failGetStatus: Int? = null,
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
            if (includeSecondConnectorWithBadIcon)
                accounts +=
                    CustomAccountFixture(
                        id = secondConnectionId,
                        displayName = "Team CRM",
                        connected = initialConnected,
                        connectorId = secondCustomId,
                    )
        }
        return CustomConnectorTestApi(
            authMode = authMode,
            fieldsJson = fieldsJson,
            iconDataUrl = iconDataUrl,
            providerAdapter = providerAdapter,
            oauthAttemptId = "attempt-ui",
            includeSecondConnectorWithBadIcon = includeSecondConnectorWithBadIcon,
            initialAccounts = accounts,
            defaultConnectionId = connectionId.takeIf { initialAccountExists },
            failGetStatus = failGetStatus,
            failGetRetryAfter = "0",
        )
    }

    companion object {
        private const val VALID_ICON = VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
    }
}
