package ai.okou.android.connectors

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.FixtureCustomHeaderInjection
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val MGMT_OWNER_HTTP_ID = "88888888-8888-4888-8888-888888888881"
private const val MGMT_OWNER_MCP_ID = "88888888-8888-4888-8888-888888888882"
private const val MGMT_VIEWER_ID = "88888888-8888-4888-8888-888888888883"
private const val MGMT_EDITOR_ID = "88888888-8888-4888-8888-888888888884"
private const val MGMT_OWNER_ACCOUNT_ID = "99999999-9999-4999-8999-999999999991"
private const val UI_CUSTOM_HTTP_ID = "66666666-6666-4666-8666-666666666661"
private const val UI_CUSTOM_MCP_ID = "66666666-6666-4666-8666-666666666662"
private const val UI_CUSTOM_FEISHU_ID = "66666666-6666-4666-8666-666666666663"
private const val UI_CUSTOM_HTTP_ACCOUNT = "77777777-7777-4777-8777-777777777771"
private const val UI_CUSTOM_FEISHU_ACCOUNT = "77777777-7777-4777-8777-777777777772"

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class CustomConnectorManagementUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun ownersSeeEditShareDeleteEditorsSeeEditOnlyAndViewersSeeNoMoreMenu() =
        compose.withConnectorHub(configure = ::seedOwnershipFixture) { _, _ ->
            val viewerTag = ConnectorTarget.Custom(MGMT_VIEWER_ID).rowKey
            val editorTag = ConnectorTarget.Custom(MGMT_EDITOR_ID).rowKey
            val ownerTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey

            // Non-owner viewer does not see More menu.
            openRow(viewerTag)
            waitText("Workspace · Can view")
            compose.onNodeWithTag("connector-more-actions").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").performClick()

            // Non-owner editor sees More menu with Edit only (no Share or Delete).
            openRow(editorTag)
            waitText("Workspace · Can edit")
            openMoreMenu()
            popupItem("Edit").assertIsDisplayed()
            popupItem("Share").assertDoesNotExist()
            popupItem("Delete").assertDoesNotExist()
            compose.activityRule.scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
            }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Back").performClick()

            // Owner sees More menu with Edit, Share, and Delete actions.
            openRow(ownerTag)
            openMoreMenu()
            popupItem("Edit").assertIsDisplayed()
            popupItem("Share").assertIsDisplayed()
            popupItem("Delete").assertIsDisplayed()
        }

    @Test
    fun shareSheetShowsRevokeWarningRetriesFailureUpdatesAccessAndRestoresFocus() =
        compose.withKeyboardInput {
            compose.withConnectorHub(configure = ::seedOwnerPairFixture) { fixture, model ->
                val ownerTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey
                waitTag(ownerTag)
                compose.onNodeWithTag(ownerTag).performClick()
                waitText("Workspace · Can view")

                openMoreMenu()
                popupItem("Share").performClick()

                val onSheet = hasAnyAncestor(hasTestTag("connector-share-sheet"))
                val revokeNotice =
                    "Other members will lose access. Their workflows may stop working."
                waitText("Share Billing API")
                compose
                    .onNode(
                        hasText(
                            "Share the connector settings. Everyone connects their own account.",
                        ) and onSheet,
                    )
                    .assertIsDisplayed()
                val saveButton = compose.onNode(hasText("Save") and hasClickAction() and onSheet)
                saveButton.assertIsNotEnabled()
                compose.onNode(hasText(revokeNotice) and onSheet).assertDoesNotExist()

                // Realtime updates before user selection sync radio state without enabling Save.
                fixture.updateCustomConnector(MGMT_OWNER_HTTP_ID) {
                    it.copy(accessMode = "editor")
                }
                compose.runOnIdle {
                    model.invalidateRealtime(
                        targets = setOf(ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID)),
                        accountAccessChanged = false,
                        resync = false,
                    )
                }
                compose.waitUntilAtLeastOneExists(
                    hasText("Workspace · Can edit") and isSelected() and onSheet,
                    10_000,
                )
                saveButton.assertIsNotEnabled()
                compose.onNode(hasText(revokeNotice) and onSheet).assertDoesNotExist()

                // Switching from shared to Only me displays the revoke notice and enables Save.
                compose.onNode(hasText("Only me") and onSheet).performClick()
                compose.onNode(hasText(revokeNotice) and onSheet).assertIsDisplayed()
                saveButton.assertIsEnabled()

                // Transient failure shows inline error and keeps draft selection for retry.
                fixture.customShareStatus = 503
                saveButton.performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t save access. Try again.") and onSheet,
                    10_000,
                )
                saveButton.assertIsEnabled()

                // Retrying succeeds, closes sheet, updates access label, and restores More focus.
                fixture.customShareStatus = null
                saveButton.performClick()
                waitGoneTag("connector-share-sheet")
                waitText("Only me")
                assertEquals(
                    listOf(MGMT_OWNER_HTTP_ID to "private", MGMT_OWNER_HTTP_ID to "private"),
                    fixture.customShareWrites.toList(),
                )
                compose.onNodeWithTag("connector-more-actions").assertIsFocused()
            }
        }

    @Test
    fun phoneDeleteRemovesConnectorFromDirectoryAndAllSearchAndRestoresSurvivingRowFocus() =
        compose.withKeyboardInput {
            compose.withConnectorHub(configure = ::seedOwnerPairFixture) { fixture, _ ->
                val billingTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey
                val docsTag = ConnectorTarget.Custom(MGMT_OWNER_MCP_ID).rowKey
                val confirmDelete = openCustomDeleteDialog(billingTag, waitVisibleTag = docsTag)

                val inDialog = hasAnyAncestor(isDialog())
                compose.waitUntilAtLeastOneExists(
                    hasText("Delete Billing API?") and inDialog,
                    10_000,
                )

                // Failure keeps confirmation dialog open with inline error.
                fixture.customDeleteStatus = 503
                confirmDelete.performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t delete this custom connector. Try again.") and inDialog,
                    10_000,
                )

                // Confirmed deletion closes detail, removes Billing API, and focuses Docs MCP.
                fixture.customDeleteStatus = null
                confirmDelete.performClick()
                waitGoneTag("connector-detail")
                waitGoneTag(billingTag)
                compose.onNodeWithTag(docsTag).assertIsDisplayed().assertIsFocused()
                assertEquals(
                    listOf(MGMT_OWNER_HTTP_ID, MGMT_OWNER_HTTP_ID),
                    fixture.customDeleteRequests.toList(),
                )

                // Deleted connector also disappears from All search.
                compose.onNodeWithTag("search_type_All").performClick()
                compose.onNodeWithTag("chat_search_query").performTextReplacement("Billing")
                compose.waitForIdle()
                compose.onNodeWithText("Billing API").assertDoesNotExist()
            }
        }

    @Test
    fun phoneDeleteLastCustomConnectorRestoresFallbackFocusInEmptyCustomScope() =
        compose.withKeyboardInput {
            compose.withConnectorHub(configure = { it.addCustomConnector(ownerMcpConnector()) }) {
                _,
                _ ->
                openCustomDeleteDialog(ConnectorTarget.Custom(MGMT_OWNER_MCP_ID).rowKey)
                    .performClick()

                waitText("No custom connectors yet")
                compose.onNodeWithTag("search_type_Connectors").assertIsFocused()
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun wideTwoPaneShowsHeaderMoreMenuDeletesClearsSelectionAndRestoresDirectoryFocus() =
        compose.withKeyboardInput {
            compose.withConnectorHub(
                listWidth = 360,
                configure = ::seedOwnerPairFixture,
            ) { _, _ ->
                val billingTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey
                val docsTag = ConnectorTarget.Custom(MGMT_OWNER_MCP_ID).rowKey
                openCustomDeleteDialog(billingTag, waitVisibleTag = docsTag).performClick()

                waitText("Select a connector to see details")
                waitGoneTag(billingTag)
                compose.onNodeWithTag(docsTag).assertIsDisplayed().assertIsFocused()
            }
        }

    @Test
    fun connectorsDirectoryShowsCustomSectionCustomScopeAndHidesIntegrationManaged() =
        compose.withConnectorHub(configure = ::seedCustomFixture) { _, _ ->
            val httpTag = ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID).rowKey
            val mcpTag = ConnectorTarget.Custom(UI_CUSTOM_MCP_ID).rowKey
            val feishuTag = ConnectorTarget.Custom(UI_CUSTOM_FEISHU_ID).rowKey

            waitTag(httpTag)
            compose.onNodeWithText("Connected").assertIsDisplayed()
            compose.onNodeWithText("Custom").assertIsDisplayed()
            compose.onNodeWithTag(httpTag).assertIsDisplayed()
            compose.onNodeWithTag(mcpTag).assertIsDisplayed()
            compose.onNodeWithText("MCP · mcp.internal/sse").assertIsDisplayed()
            compose.onNodeWithTag(feishuTag).assertDoesNotExist()
            compose.onNodeWithText("Feishu Sync").assertDoesNotExist()

            // Switching filter to Custom shows both connected and unconnected custom connectors.
            selectFilter("Custom")
            compose
                .onNodeWithTag("connector_filter")
                .assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Custom"),
                )
            compose.onNodeWithTag(httpTag).assertIsDisplayed()
            compose.onNodeWithTag(mcpTag).assertIsDisplayed()
            compose.onNodeWithText("Google Calendar").assertDoesNotExist()
            compose.onNodeWithTag(feishuTag).assertDoesNotExist()

            // Switching filter to Connected only keeps connected custom and built-in connectors.
            selectFilter("Connected only")
            compose.onNodeWithTag(httpTag).assertIsDisplayed()
            compose.onNodeWithText("Google Calendar").assertIsDisplayed()
            compose.onNodeWithTag(mcpTag).assertDoesNotExist()
            compose.onNodeWithTag(feishuTag).assertDoesNotExist()
        }

    @Test
    fun emptyCustomScopeShowsEmptyStateAndRecoversToAllConnectors() =
        compose.withConnectorHub(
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
            waitText("Google Calendar")
            selectFilter("Custom")
            waitText("No custom connectors yet")
            compose.onNodeWithText("Discover connectors").performClick()
            waitText("Google Calendar")
        }

    @Test
    fun customDetailDisplaysMetadataAccessOmittedPermissionsAndProactiveBasicAuthReconnect() =
        compose.withConnectorHub(configure = ::seedCustomFixture) { fixture, _ ->
            val httpTag = ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID).rowKey
            waitTag(httpTag)
            compose.onNodeWithTag(httpTag).performClick()

            waitText("HTTP · billing.internal/v1")
            compose.onNodeWithText("Workspace · Can view").assertIsDisplayed()
            compose.onNodeWithText("Permissions").assertDoesNotExist()

            compose.onNodeWithTag("connector-account-$UI_CUSTOM_HTTP_ACCOUNT").performClick()
            val onSheet = hasAnyAncestor(hasTestTag("connector-sheet"))
            val reconnect = hasText("Reconnect") and onSheet
            // The overview can show a healthy account before the account list enables changes.
            compose.waitUntilAtLeastOneExists(reconnect and isEnabled(), 10_000)
            compose.onNode(reconnect).assertIsDisplayed().assertIsEnabled().performClick()

            waitText("Reconnect · Billing API")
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
        compose.withConnectorHub(
            initialType = WorkspaceSearchType.All,
            configure = ::seedCustomFixture,
        ) { _, _ ->
            compose.onNodeWithTag("chat_search_query").performTextReplacement("mcp.internal")
            waitText("Docs MCP")
            compose.onNodeWithText("MCP · mcp.internal/sse").assertIsDisplayed()
            compose.onNodeWithText("Docs MCP").performScrollTo().performClick()
            waitTag("connector-detail")
            compose.onNodeWithText("Only me").assertIsDisplayed()
            compose.onNodeWithText("Permissions").assertDoesNotExist()
        }

    private fun waitTag(tag: String) = compose.waitUntilAtLeastOneExists(hasTestTag(tag), 10_000)

    private fun waitText(text: String) = compose.waitUntilAtLeastOneExists(hasText(text), 10_000)

    private fun waitGoneTag(tag: String) = compose.waitUntilDoesNotExist(hasTestTag(tag), 10_000)

    private fun popupItem(label: String) =
        compose.onNode(hasText(label) and hasAnyAncestor(isPopup()))

    private fun dialogButton(label: String) =
        compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))

    private fun openRow(tag: String) {
        waitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun openMoreMenu() {
        waitTag("connector-more-actions")
        compose.onNodeWithTag("connector-more-actions").performClick()
    }

    private fun selectFilter(label: String) {
        compose.onNodeWithTag("connector_filter").performClick()
        popupItem(label).performClick()
    }

    private fun openCustomDeleteDialog(
        targetTag: String,
        waitVisibleTag: String = targetTag,
    ): SemanticsNodeInteraction {
        waitTag(targetTag)
        selectFilter("Custom")
        if (waitVisibleTag != targetTag) waitTag(waitVisibleTag)

        val row = compose.onNodeWithTag(targetTag).assertIsDisplayed()
        row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        row.performKeyInput { pressKey(Key.Enter) }
        openMoreMenu()
        popupItem("Delete").performClick()
        return dialogButton("Delete")
    }

    private fun ownerMcpConnector() =
        FixtureCustomConnector(
            id = MGMT_OWNER_MCP_ID,
            slug = "_docs_mcp",
            displayName = "Docs MCP",
            kind = "mcp",
            endpoint = "https://mcp.internal/sse",
            prefixTemplates = emptyList(),
            authMode = "none",
            accessMode = "private",
            accessOwner = true,
            fields = emptyList(),
        )

    private fun seedOwnershipFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_OWNER_HTTP_ID,
                slug = "_billing",
                displayName = "Billing API",
                kind = "http",
                prefixTemplates = listOf("https://billing.internal/v1"),
                authMode = "none",
                accessMode = "private",
                accessOwner = true,
                fields = emptyList(),
            ),
        )
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_VIEWER_ID,
                slug = "_viewer_api",
                displayName = "Viewer API",
                kind = "http",
                prefixTemplates = listOf("https://viewer.internal/v1"),
                authMode = "none",
                accessMode = "viewer",
                accessOwner = false,
                fields = emptyList(),
            ),
        )
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_EDITOR_ID,
                slug = "_editor_api",
                displayName = "Editor API",
                kind = "http",
                prefixTemplates = listOf("https://editor.internal/v1"),
                authMode = "none",
                accessMode = "editor",
                accessOwner = false,
                fields = emptyList(),
            ),
        )
    }

    private fun seedOwnerPairFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = MGMT_OWNER_HTTP_ID,
                slug = "_billing",
                displayName = "Billing API",
                kind = "http",
                prefixTemplates = listOf("https://billing.internal/v1"),
                authMode = "manual",
                accessMode = "viewer",
                accessOwner = true,
            ),
        )
        fixture.addCustomAccount(
            connectionId = MGMT_OWNER_ACCOUNT_ID,
            customConnectorId = MGMT_OWNER_HTTP_ID,
            name = "Prod Billing",
            email = "billing@internal.example",
        )
        fixture.addCustomConnector(ownerMcpConnector())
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
}
