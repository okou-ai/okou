package ai.okou.android.connectors

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.FixtureCustomHeaderInjection
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.job
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val UI_CUSTOM_HTTP_ID = "66666666-6666-4666-8666-666666666661"
private const val UI_CUSTOM_MCP_ID = "66666666-6666-4666-8666-666666666662"
private const val UI_CUSTOM_FEISHU_ID = "66666666-6666-4666-8666-666666666663"
private const val UI_CUSTOM_HTTP_ACCOUNT = "77777777-7777-4777-8777-777777777771"
private const val UI_CUSTOM_FEISHU_ACCOUNT = "77777777-7777-4777-8777-777777777772"

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class CustomConnectorDirectoryUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun connectorsDirectoryShowsCustomSectionCustomScopeAndHidesIntegrationManaged() =
        withHub(
            initialType = WorkspaceSearchType.Connectors,
            configure = ::seedCustomFixture,
        ) { _, _ ->
            val httpTag = ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID).rowKey
            val mcpTag = ConnectorTarget.Custom(UI_CUSTOM_MCP_ID).rowKey
            val feishuTag = ConnectorTarget.Custom(UI_CUSTOM_FEISHU_ID).rowKey

            compose.waitUntilAtLeastOneExists(hasTestTag(httpTag), 10_000)
            compose.onNodeWithText("Connected").assertIsDisplayed()
            compose.onNodeWithText("Custom").assertIsDisplayed()
            compose.onNodeWithTag(httpTag).assertIsDisplayed()
            compose.onNodeWithTag(mcpTag).assertIsDisplayed()
            compose.onNodeWithText("MCP · mcp.internal/sse").assertIsDisplayed()
            compose.onNodeWithTag(feishuTag).assertDoesNotExist()
            compose.onNodeWithText("Feishu Sync").assertDoesNotExist()

            // Switching filter to Custom shows both connected and unconnected custom connectors.
            val filter = compose.onNodeWithTag("connector_filter")
            filter.performClick()
            compose.onNode(hasText("Custom") and hasAnyAncestor(isPopup())).performClick()
            filter.assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Custom"),
            )
            compose.onNodeWithTag(httpTag).assertIsDisplayed()
            compose.onNodeWithTag(mcpTag).assertIsDisplayed()
            compose.onNodeWithText("Google Calendar").assertDoesNotExist()
            compose.onNodeWithTag(feishuTag).assertDoesNotExist()

            // Switching filter to Connected only keeps connected custom and built-in connectors.
            filter.performClick()
            compose.onNode(hasText("Connected only") and hasAnyAncestor(isPopup())).performClick()
            compose.onNodeWithTag(httpTag).assertIsDisplayed()
            compose.onNodeWithText("Google Calendar").assertIsDisplayed()
            compose.onNodeWithTag(mcpTag).assertDoesNotExist()
            compose.onNodeWithTag(feishuTag).assertDoesNotExist()
        }

    @Test
    fun emptyCustomScopeShowsEmptyStateAndRecoversToAllConnectors() =
        withHub(
            initialType = WorkspaceSearchType.Connectors,
            configure = { fixture ->
                // Only an integration-managed Feishu connector exists; user custom list is empty.
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = UI_CUSTOM_FEISHU_ID,
                        slug = "_feishu",
                        displayName = "Feishu Sync",
                        authMode = "oauth",
                        providerAdapter = "feishu",
                    ),
                )
            },
        ) { _, _ ->
            compose.waitUntilAtLeastOneExists(hasText("Google Calendar"), 10_000)
            compose.onNodeWithTag("connector_filter").performClick()
            compose.onNode(hasText("Custom") and hasAnyAncestor(isPopup())).performClick()
            compose.waitUntilAtLeastOneExists(hasText("No custom connectors yet"), 10_000)
            compose.onNodeWithText("Discover connectors").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Google Calendar"), 10_000)
        }

    @Test
    fun customDetailDisplaysMetadataAccessOmittedPermissionsAndProactiveBasicAuthReconnect() =
        withHub(
            initialType = WorkspaceSearchType.Connectors,
            configure = ::seedCustomFixture,
        ) { fixture, _ ->
            val httpTag = ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID).rowKey
            compose.waitUntilAtLeastOneExists(hasTestTag(httpTag), 10_000)
            compose.onNodeWithTag(httpTag).performClick()

            compose.waitUntilAtLeastOneExists(hasText("HTTP · billing.internal/v1"), 10_000)
            compose.onNodeWithText("Workspace · Can view").assertIsDisplayed()
            compose.onNodeWithText("Permissions").assertDoesNotExist()

            // Open healthy account sheet and trigger proactive Reconnect using Basic auth helper.
            compose.onNodeWithTag("connector-account-$UI_CUSTOM_HTTP_ACCOUNT").performClick()
            val onSheet = hasAnyAncestor(hasTestTag("connector-sheet"))
            val reconnect = compose.onNode(hasText("Reconnect") and onSheet)
            reconnect.assertIsDisplayed().assertIsEnabled().performClick()

            compose.waitUntilAtLeastOneExists(hasText("Reconnect · Billing API"), 10_000)
            compose.onNodeWithText("Configured", substring = true).assertIsDisplayed()
            compose.onNodeWithTag("connector-basic-auth-toggle-api_key").performClick()
            compose
                .onNode(hasTestTag("connector-basic-auth-username-api_key") and hasSetTextAction())
                .performTextReplacement("ops")
            compose
                .onNode(hasTestTag("connector-basic-auth-password-api_key") and hasSetTextAction())
                .performTextReplacement("pw123")
            val submit =
                compose.onNode(
                    hasText("Reconnect") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("connector-authorization-actions")),
                )
            submit.assertIsEnabled().performClick()

            // Reconnect succeeds and returns to the account sheet.
            compose.waitUntilAtLeastOneExists(hasText("Rename") and onSheet, 10_000)
            assertEquals(1, fixture.customValuesWrites.size)
            val (_, payload) = fixture.customValuesWrites.single()
            assertEquals(
                "reconnect",
                payload["account"]?.jsonObject?.get("intent")?.jsonPrimitive?.content,
            )
            assertEquals(
                "b3BzOnB3MTIz",
                payload["values"]
                    ?.jsonArray
                    ?.single()
                    ?.jsonObject
                    ?.get("value")
                    ?.jsonPrimitive
                    ?.content,
            )
        }

    @Test
    fun allSearchFindsCustomConnectorByTargetAndOpensCustomDetail() =
        withHub(
            initialType = WorkspaceSearchType.All,
            configure = ::seedCustomFixture,
        ) { _, _ ->
            compose.onNodeWithTag("chat_search_query").performTextReplacement("mcp.internal")
            compose.waitUntilAtLeastOneExists(hasText("Docs MCP"), 10_000)
            compose.onNodeWithText("MCP · mcp.internal/sse").assertIsDisplayed()
            compose.onNodeWithText("Docs MCP").performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("connector-detail"), 10_000)
            compose.onNodeWithText("Only me").assertIsDisplayed()
            compose.onNodeWithText("Permissions").assertDoesNotExist()
        }

    private fun seedCustomFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = UI_CUSTOM_HTTP_ID,
                slug = "_billing",
                displayName = "Billing API",
                kind = "http",
                prefixTemplates = listOf("https://billing.internal/v1"),
                authMode = "manual",
                accessMode = "viewer",
                accessOwner = false,
                fields = listOf(FixtureCustomField("api_key", "API Key")),
                headerInjections =
                    listOf(
                        FixtureCustomHeaderInjection(
                            name = "Authorization",
                            valueTemplate = "Basic {{secrets.api_key}}",
                        ),
                    ),
            ),
        )
        fixture.addCustomAccount(
            connectionId = UI_CUSTOM_HTTP_ACCOUNT,
            customConnectorId = UI_CUSTOM_HTTP_ID,
            name = "Prod Billing",
            email = "billing@internal.example",
            configuredFieldKeys = listOf("api_key"),
        )
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = UI_CUSTOM_MCP_ID,
                slug = "_docs_mcp",
                displayName = "Docs MCP",
                kind = "mcp",
                endpoint = "https://mcp.internal/sse",
                prefixTemplates = emptyList(),
                authMode = "none",
                accessMode = "private",
                accessOwner = true,
                fields = emptyList(),
            ),
        )
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = UI_CUSTOM_FEISHU_ID,
                slug = "_feishu",
                displayName = "Feishu Sync",
                authMode = "oauth",
                providerAdapter = "feishu",
                managedConnected = true,
                managedAccountId = UI_CUSTOM_FEISHU_ACCOUNT,
            ),
        )
        fixture.addCustomAccount(
            connectionId = UI_CUSTOM_FEISHU_ACCOUNT,
            customConnectorId = UI_CUSTOM_FEISHU_ID,
            name = "Feishu Workspace",
            email = "feishu@example.com",
            authMethod = "oauth",
        )
    }

    private fun withHub(
        initialType: WorkspaceSearchType,
        configure: (ConnectorApiFixture) -> Unit = {},
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture().use { fixture ->
            configure(fixture)
            val store = ViewModelStore()
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        store,
                        viewModelFactory {
                            initializer {
                                ConnectorModel(fixture.service, { true }) { error ->
                                    throw AssertionError("Unexpected session failure", error)
                                }
                            }
                        },
                    )[ConnectorModel::class]
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            try {
                compose.setContent {
                    OkouTheme(dark = false) {
                        WorkspaceHubStandalone(
                            initialType = initialType,
                            connectors = model,
                        )
                    }
                }
                exercise(fixture, model)
            } finally {
                compose.activityRule.scenario.close()
                compose.runOnUiThread { store.clear() }
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    modelJob.isCompleted
                }
            }
        }
    }
}
