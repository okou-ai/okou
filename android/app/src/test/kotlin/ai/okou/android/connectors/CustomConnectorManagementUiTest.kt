package ai.okou.android.connectors

import ai.okou.android.BuildConfig
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.FixtureCustomHeaderInjection
import ai.okou.android.FixtureCustomOAuthConfig
import ai.okou.android.TestOkouApplication
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.withKeyboardInput
import android.view.WindowManager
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
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.net.toUri
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
private const val EDITOR_ADVANCED_ID = "91111111-1111-4111-8111-111111111111"
private const val EDITOR_OTHER_ID = "91111111-1111-4111-8111-111111111112"
private const val EDITOR_OAUTH_ACCOUNT_ID = "92222222-2222-4222-8222-222222222221"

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
            compose.waitText("Workspace · Can view")
            compose.onNodeWithTag("connector-more-actions").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").performClick()

            // Non-owner editor sees More menu with Edit only (no Share or Delete).
            openRow(editorTag)
            compose.waitText("Workspace · Can edit")
            openMoreMenu()
            compose.popupItem("Edit").assertIsDisplayed()
            compose.popupItem("Share").assertDoesNotExist()
            compose.popupItem("Delete").assertDoesNotExist()
            compose.activityRule.scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
            }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Back").performClick()

            // Owner sees More menu with Edit, Share, and Delete actions.
            openRow(ownerTag)
            openMoreMenu()
            compose.popupItem("Edit").assertIsDisplayed()
            compose.popupItem("Share").assertIsDisplayed()
            compose.popupItem("Delete").assertIsDisplayed()
        }

    @Test
    fun shareSheetShowsRevokeWarningRetriesFailureUpdatesAccessAndRestoresFocus() =
        compose.withKeyboardInput {
            compose.withConnectorHub(configure = ::seedOwnerPairFixture) { fixture, model ->
                val ownerTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey
                compose.waitTag(ownerTag)
                compose.onNodeWithTag(ownerTag).performClick()
                compose.waitText("Workspace · Can view")

                openMoreMenu()
                compose.popupItem("Share").performClick()

                val onSheet = hasAnyAncestor(hasTestTag("connector-share-sheet"))
                val revokeNotice =
                    "Other members will lose access. Their workflows may stop working."
                compose.waitText("Share Billing API")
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
                val restingSave = saveButton.getUnclippedBoundsInRoot()
                saveButton.performClick()
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t save access. Try again.") and onSheet,
                    10_000,
                )
                saveButton.assertIsEnabled()
                assertEquals(restingSave, saveButton.getUnclippedBoundsInRoot())

                // Retrying succeeds, closes sheet, updates access label, and restores More focus.
                fixture.customShareStatus = null
                saveButton.performClick()
                compose.waitGoneTag("connector-share-sheet")
                compose.waitText("Only me")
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
                compose.waitGoneTag("connector-detail")
                compose.waitGoneTag(billingTag)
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
            compose.withConnectorHub(
                configure = { it.addCustomConnector(mcpConnector(MGMT_OWNER_MCP_ID)) },
            ) { _, _ ->
                openCustomDeleteDialog(ConnectorTarget.Custom(MGMT_OWNER_MCP_ID).rowKey)
                    .performClick()

                compose.waitText("No custom connectors yet")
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

                compose.waitText("Select a connector to see details")
                compose.waitGoneTag(billingTag)
                compose.onNodeWithTag(docsTag).assertIsDisplayed().assertIsFocused()
            }
        }

    @Test
    fun connectorsDirectoryShowsCustomSectionCustomScopeAndHidesIntegrationManaged() =
        compose.withConnectorHub(configure = ::seedCustomFixture) { _, _ ->
            val httpTag = ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID).rowKey
            val mcpTag = ConnectorTarget.Custom(UI_CUSTOM_MCP_ID).rowKey
            val feishuTag = ConnectorTarget.Custom(UI_CUSTOM_FEISHU_ID).rowKey

            compose.waitTag(httpTag)
            compose.onNodeWithText("Connected").assertIsDisplayed()
            compose.onNodeWithText("Custom").assertIsDisplayed()
            compose.onNodeWithTag(httpTag).assertIsDisplayed()
            compose.onNodeWithTag(mcpTag).assertIsDisplayed()
            compose.onNodeWithText("MCP · mcp.internal/sse").assertIsDisplayed()
            compose.onNodeWithTag(feishuTag).assertDoesNotExist()
            compose.onNodeWithText("Feishu Sync").assertDoesNotExist()

            // Switching filter to Custom shows both connected and unconnected custom connectors.
            compose.selectPopupOption("connector_filter", "Custom")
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
            compose.selectPopupOption("connector_filter", "Connected only")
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
            compose.waitText("Google Calendar")
            compose.selectPopupOption("connector_filter", "Custom")
            compose.waitText("No custom connectors yet")
            compose.onNodeWithText("Discover connectors").performClick()
            compose.waitText("Google Calendar")
        }

    @Test
    fun customDetailDisplaysMetadataAccessOmittedPermissionsAndProactiveBasicAuthReconnect() =
        compose.withConnectorHub(configure = ::seedCustomFixture) { fixture, _ ->
            val httpTag = ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID).rowKey
            compose.waitTag(httpTag)
            compose.onNodeWithTag(httpTag).performClick()

            compose.waitText("HTTP · billing.internal/v1")
            compose.onNodeWithText("Workspace · Can view").assertIsDisplayed()
            compose.onNodeWithText("Permissions").assertDoesNotExist()

            compose.onNodeWithTag("connector-account-$UI_CUSTOM_HTTP_ACCOUNT").performClick()
            val onSheet = hasAnyAncestor(hasTestTag("connector-sheet"))
            val reconnect = hasText("Reconnect") and onSheet
            // The overview can show a healthy account before the account list enables changes.
            compose.waitUntilAtLeastOneExists(reconnect and isEnabled(), 10_000)
            compose.onNode(reconnect).assertIsDisplayed().assertIsEnabled().performClick()

            compose.waitText("Reconnect · Billing API")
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
            compose.waitText("Docs MCP")
            compose.onNodeWithText("MCP · mcp.internal/sse").assertIsDisplayed()
            compose.onNodeWithText("Docs MCP").performScrollTo().performClick()
            compose.waitTag("connector-detail")
            compose.onNodeWithText("Only me").assertIsDisplayed()
            compose.onNodeWithText("Permissions").assertDoesNotExist()
        }

    @Test
    fun createHttpManualConnectorFromEmptyCustomScopeWithIconRecoveryAndInlinePrefixError() {
        val pickCount = AtomicInteger(0)
        compose.withConnectorHub(
            onPickCustomIcon = { deliver ->
                val attempt = pickCount.incrementAndGet()
                deliver("content://fixture/icon-$attempt.png".toUri())
            },
            normalizeCustomIcon = { uri ->
                if (uri.toString().endsWith("icon-1.png")) {
                    CustomConnectorIconResult.Failure(CustomConnectorIconError.Type)
                } else {
                    CustomConnectorIconResult.Success(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL)
                }
            },
        ) { fixture, _ ->
            // Switch to empty Custom scope and verify + New remains reachable.
            compose.waitTag("connector-new-custom")
            compose.selectPopupOption("connector_filter", "Custom")
            compose.waitText("No custom connectors yet")
            compose
                .onNodeWithTag("connector-new-custom")
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()

            compose.waitTag("custom-connector-editor")
            compose.onNodeWithText("New custom connector").assertIsDisplayed()

            // First icon pick fails validation; second succeeds and renders remove button.
            compose.onNodeWithTag("custom-connector-icon-pick").performClick()
            compose.waitTag("custom-connector-icon-error")
            compose.onNodeWithText("Use a PNG, JPEG, or WebP image.").assertIsDisplayed()

            compose.onNodeWithTag("custom-connector-icon-pick").performClick()
            compose.waitTag("custom-connector-icon-remove")
            compose.onNodeWithTag("custom-connector-icon-error").assertDoesNotExist()

            // Enter display name, invalid HTTP prefix, and API authentication with extra query
            // param.
            replaceEditorField("custom-connector-name", "Billing API")
            replaceEditorField("custom-connector-prefixes", "http://insecure.example.com/v1")
            compose.selectPopupOption(
                "custom-connector-auth-mode",
                "API authentication",
                scroll = true,
            )

            compose.onNodeWithTag("custom-connector-injection-add").performScrollTo().performClick()
            compose.selectPopupOption(
                "custom-connector-injection-target-1",
                "Query parameter",
                scroll = true,
            )
            replaceEditorField("custom-connector-injection-name-1", "env")
            replaceEditorField("custom-connector-injection-value-1", "prod")

            val createButton = editorButton("Create")
            createButton.assertIsEnabled().performClick()

            // 400 Invalid prefix URL surfaces inline on the prefixes field, focuses it, and clears
            // on edit.
            compose.waitText("Enter valid HTTPS URL prefixes, one per line.")
            compose.waitForIdle()
            editorField("custom-connector-prefixes").assertIsFocused()
            replaceEditorField("custom-connector-prefixes", "https://billing.example.com/v1")
            compose.waitUntilDoesNotExist(
                hasText("Enter valid HTTPS URL prefixes, one per line."),
                10_000,
            )

            createButton.assertIsEnabled().performClick()

            // Lands on the new custom connector's detail screen and appears in Custom list on Back.
            compose.waitTag("connector-detail")
            compose.onNodeWithText("Billing API").assertIsDisplayed()
            compose.onNodeWithText("HTTP · billing.example.com/v1").assertIsDisplayed()

            assertEquals(2, fixture.customCreateWrites.size)
            val createdPayload = fixture.customCreateWrites.last()
            assertEquals(
                "Bearer {{secrets.secret}}",
                createdPayload["headerInjections"]
                    ?.jsonArray
                    ?.single()
                    ?.jsonObject
                    ?.get("valueTemplate")
                    ?.jsonPrimitive
                    ?.content,
            )
            assertEquals(
                "env",
                createdPayload["queryInjections"]
                    ?.jsonArray
                    ?.single()
                    ?.jsonObject
                    ?.get("name")
                    ?.jsonPrimitive
                    ?.content,
            )

            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitText("Billing API")
        }
    }

    @Test
    fun createMcpAutomaticAndEditToCustomOAuthWithBreakingDisconnectConfirmation() {
        compose.withConnectorHub { fixture, _ ->
            compose.waitTag("connector-new-custom")
            // Start with an active search keyword that matches Gmail; creating Docs MCP clears the
            // stale query so the created connector remains visible in the catalog.
            compose.onNodeWithTag("chat_search_query").performTextReplacement("Gmail")
            compose.waitUntilDoesNotExist(hasText("Slack"), 10_000)
            openNewCustomEditor()

            // Switch type to MCP -> Automatic authentication defaults automatically.
            compose.selectPopupOption("custom-connector-kind", "MCP · Streamable HTTP")
            compose.onNodeWithText("Automatic").assertIsDisplayed()

            replaceEditorField("custom-connector-name", "Docs MCP")
            replaceEditorField("custom-connector-mcp-endpoint", "https://mcp.example.com/mcp")

            editorButton("Create").assertIsEnabled().performClick()

            compose.waitTag("connector-detail")
            compose.onNodeWithText("MCP · mcp.example.com/mcp").assertIsDisplayed()

            // Edit via More -> Edit and switch to Custom OAuth app.
            compose.selectPopupOption("connector-more-actions", "Edit")
            compose.waitTag("custom-connector-editor")
            compose.onNodeWithTag("custom-connector-kind").assertDoesNotExist()

            compose.selectPopupOption(
                "custom-connector-auth-mode",
                "Custom OAuth app",
                scroll = true,
            )

            replaceEditorField(
                "custom-connector-oauth-auth-url",
                "https://auth.example.com/authorize",
            )
            replaceEditorField(
                "custom-connector-oauth-token-url",
                "https://auth.example.com/token",
            )
            replaceEditorField("custom-connector-oauth-client-id", "client-id-1")
            replaceEditorField("custom-connector-oauth-client-secret", "super-secret")
            compose
                .onNodeWithTag("custom-connector-oauth-secret-toggle")
                .performScrollTo()
                .performClick()
            replaceEditorField("custom-connector-oauth-scopes", "read")

            val expectedRedirect =
                "${BuildConfig.WEB_ORIGIN.trimEnd('/')}/connectors/custom/callback"
            compose
                .onNodeWithTag("custom-connector-oauth-redirect-url")
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNodeWithText(expectedRedirect).assertIsDisplayed()
            compose
                .onNodeWithTag("custom-connector-oauth-redirect-copy")
                .performScrollTo()
                .performClick()

            compose
                .onNodeWithTag("custom-connector-oauth-options-toggle")
                .performScrollTo()
                .performClick()
            replaceEditorField("custom-connector-oauth-resource", "https://mcp.example.com")

            val saveButton = editorButton("Save")
            saveButton.assertIsEnabled().performClick()
            compose.waitGoneTag("custom-connector-editor")

            // Seed a connected OAuth account, then perform a breaking OAuth edit -> triggers
            // confirm dialog.
            val createdId = fixture.customUpdateWrites.single().first
            fixture.addCustomAccount(
                connectionId = EDITOR_OAUTH_ACCOUNT_ID,
                customConnectorId = createdId,
                name = "Docs OAuth Account",
                authMethod = "oauth",
            )
            compose.selectPopupOption("connector-more-actions", "Edit")
            compose.waitTag("custom-connector-editor")

            replaceEditorField("custom-connector-oauth-scopes", "read write")
            saveButton.assertIsEnabled().performClick()

            confirmDisconnectOAuthDialog()
            compose.waitGoneTag("custom-connector-editor")
            assertEquals(2, fixture.customUpdateWrites.size)

            // Returning to the catalog shows the created connector (stale search query cleared).
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitText("Docs MCP")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp")
    fun advancedManualDefinitionAndWideHubNavigationGuardDirtyEditsWithDiscardDialog() {
        compose.withConnectorHub(
            listWidth = 360,
            configure = { fixture ->
                fixture.addCustomConnector(
                    httpConnector(
                        id = EDITOR_ADVANCED_ID,
                        slug = "_advanced_api",
                        displayName = "Advanced API",
                        prefix = "https://advanced.example.com/v1",
                        authMode = "manual",
                        accessMode = "editor",
                        accessOwner = false,
                        fields =
                            listOf(
                                FixtureCustomField("api_key", "API Key", kind = "secret"),
                                FixtureCustomField("tenant", "Tenant", kind = "variable"),
                            ),
                        headerInjections =
                            listOf(
                                FixtureCustomHeaderInjection(
                                    "X-Api-Key",
                                    "{{secrets.api_key}}",
                                ),
                            ),
                    ),
                )
                fixture.addCustomConnector(
                    httpConnector(
                        id = EDITOR_OTHER_ID,
                        slug = "_other_api",
                        displayName = "Other API",
                        prefix = "https://other.example.com/v1",
                    ),
                )
            },
        ) { _, _ ->
            val otherTag = ConnectorTarget.Custom(EDITOR_OTHER_ID).rowKey
            openCustomEdit(EDITOR_ADVANCED_ID)
            compose
                .onNodeWithText(
                    "To keep advanced credential fields and injection rules, leave API authentication selected when you save.",
                )
                .performScrollTo()
                .assertIsDisplayed()

            // Dirty the form, then attempt switching to another connector in the left pane.
            replaceEditorField("custom-connector-name", "Advanced API Edited")
            compose.onNodeWithTag(otherTag).performScrollTo().performClick()

            confirmDiscardDialog(action = "Keep editing")
            compose.onNodeWithTag("custom-connector-editor").assertIsDisplayed()

            // Attempt again and confirm Discard -> switches cleanly to Other API.
            compose.onNodeWithTag(otherTag).performScrollTo().performClick()
            confirmDiscardDialog()
            compose.waitGoneTag("custom-connector-editor")
            compose.waitText("HTTP · other.example.com/v1")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun compactWidthAt200PercentFontScaleAndDarkThemeKeepsEditorActionsAndDirtyBackUsable() {
        compose.withConnectorHub(dark = true, fontScale = 2f) { _, _ ->
            openNewCustomEditor()

            val createButton = editorButton("Create")
            createButton.assertIsDisplayed().assertIsNotEnabled()

            compose.selectPopupOption(
                "custom-connector-kind",
                "MCP · Streamable HTTP",
                scroll = true,
            )
            replaceEditorField("custom-connector-name", "Compact MCP")
            replaceEditorField("custom-connector-mcp-endpoint", "https://compact.example.com/mcp")
            createButton.assertIsEnabled()

            // System Back while dirty opens discard confirmation; confirming returns to catalog.
            compose.activityRule.scenario.onActivity {
                it.onBackPressedDispatcher.onBackPressed()
            }
            confirmDiscardDialog()
            compose.waitGoneTag("custom-connector-editor")
            compose.waitTag("connector-new-custom")
        }
    }

    @Test
    fun confidentialOAuthEditorSetsFlagSecureAndRestoresOnPublicAndExit() {
        compose.withConnectorHub { _, _ ->
            fun hasFlagSecure(): Boolean = compose.runOnIdle {
                (compose.activity.window.attributes.flags and
                    WindowManager.LayoutParams.FLAG_SECURE) != 0
            }

            compose.waitTag("connector-new-custom")
            assertFalse(hasFlagSecure())

            openNewCustomEditor()
            assertFalse(hasFlagSecure())

            // Confidential OAuth sets FLAG_SECURE on the activity window.
            compose.selectPopupOption(
                "custom-connector-auth-mode",
                "Custom OAuth app",
                scroll = true,
            )
            compose.waitTag("custom-connector-oauth-client-secret")
            assertTrue(hasFlagSecure())

            // Switching to public client clears FLAG_SECURE.
            compose.selectPopupOption(
                "custom-connector-oauth-client-auth",
                "None (public client)",
                scroll = true,
            )
            compose.waitGoneTag("custom-connector-oauth-client-secret")
            assertFalse(hasFlagSecure())

            // Restoring confidential client auth re-enables FLAG_SECURE; exiting clears it.
            compose.selectPopupOption(
                "custom-connector-oauth-client-auth",
                "Client secret in request body",
                scroll = true,
            )
            compose.waitTag("custom-connector-oauth-client-secret")
            assertTrue(hasFlagSecure())

            editorButton("Cancel").performClick()
            confirmDiscardDialog(beforeAction = { assertTrue(hasFlagSecure()) })
            compose.waitGoneTag("custom-connector-editor")
            assertFalse(hasFlagSecure())
        }
    }

    @Test
    fun editorSurfacesBlurValidationMissingSecretOAuthReentryAndKeptSaveErrors() {
        compose.withConnectorHub(
            configure = { fixture ->
                fixture.addCustomConnector(
                    httpConnector(
                        id = EDITOR_OTHER_ID,
                        slug = "_oauth_edit",
                        displayName = "OAuth Edit",
                        prefix = "https://oauth.example.com/v1",
                        authMode = "oauth",
                        oauthConfig =
                            FixtureCustomOAuthConfig(
                                clientId = "client-orig",
                                authorizationUrl = "https://auth.example.com/authorize",
                                tokenUrl = "https://auth.example.com/token",
                                scopes = listOf("read"),
                            ),
                    ),
                )
            },
        ) { fixture, _ ->
            openNewCustomEditor()

            // Edited-then-cleared required field shows inline error on blur.
            replaceEditorField("custom-connector-name", "Temp")
            replaceEditorField("custom-connector-name", "")
            editorField("custom-connector-prefixes").performScrollTo().performClick()
            compose.waitText("This field is required.")

            // Removing {{secret}} surfaces inline error immediately and disables Create.
            replaceEditorField("custom-connector-name", "Manual API")
            replaceEditorField("custom-connector-prefixes", "https://manual.example.com/v1")
            compose.selectPopupOption(
                "custom-connector-auth-mode",
                "API authentication",
                scroll = true,
            )
            replaceEditorField("custom-connector-injection-value-0", "Bearer static-only")
            compose.waitTag("custom-connector-injection-secret-error")
            compose
                .onNodeWithText("Include {{secret}} in at least one header or query parameter.")
                .performScrollTo()
                .assertIsDisplayed()
            val createButton = editorButton("Create")
            createButton.assertIsNotEnabled()

            // Restoring {{secret}} clears the error; failed create keeps draft.
            replaceEditorField("custom-connector-injection-value-0", "Bearer {{secret}}")
            compose.waitGoneTag("custom-connector-injection-secret-error")
            fixture.customCreateStatus = 500
            val restingCreate = createButton.getUnclippedBoundsInRoot()
            createButton.assertIsEnabled().performClick()
            compose.waitText("Couldn’t create this custom connector. Your draft is kept.")
            assertEquals(restingCreate, createButton.getUnclippedBoundsInRoot())

            // Discard create draft and open OAuth edit to verify re-entry hint, toggle target, and
            // kept edit error copy.
            compose.onNodeWithContentDescription("Back").performClick()
            confirmDiscardDialog()
            compose.waitGoneTag("custom-connector-editor")

            openCustomEdit(EDITOR_OTHER_ID)

            compose
                .onNodeWithText("Leave blank to keep the saved client secret.")
                .performScrollTo()
                .assertIsDisplayed()
            replaceEditorField("custom-connector-oauth-client-id", "client-next")
            compose
                .onNodeWithText("Enter the client secret to save these OAuth changes.")
                .performScrollTo()
                .assertIsDisplayed()
            val saveButton = editorButton("Save")
            saveButton.assertIsNotEnabled()

            val optionsToggle = compose.onNodeWithTag("custom-connector-oauth-options-toggle")
            val toggleBounds =
                optionsToggle.performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(toggleBounds.width >= 48.dp)
            assertTrue(toggleBounds.height >= 48.dp)

            // Over-limit optional OAuth param error persists across collapsing/re-expanding.
            optionsToggle.performClick()
            replaceEditorField("custom-connector-oauth-resource", "x".repeat(2049))
            editorField("custom-connector-oauth-audience").performScrollTo().performClick()
            compose.waitText("Must be 2048 characters or fewer.")
            optionsToggle.performScrollTo().performClick()
            compose.waitGoneTag("custom-connector-oauth-resource")
            optionsToggle.performScrollTo().performClick()
            compose.waitText("Must be 2048 characters or fewer.")
            replaceEditorField("custom-connector-oauth-resource", "")
            compose.waitUntilDoesNotExist(hasText("Must be 2048 characters or fewer."), 10_000)

            replaceEditorField("custom-connector-oauth-client-secret", "new-secret")
            fixture.customUpdateStatus = 500
            saveButton.assertIsEnabled().performClick()
            confirmDisconnectOAuthDialog()
            compose.waitText("Couldn’t save. Your changes are kept.")
        }
    }

    @Test
    fun automaticOAuthErrorDisplaysActionableCopyAndRemainsRetryableInSheet() {
        compose.withConnectorHub(
            configure = { fixture ->
                fixture.addCustomConnector(
                    mcpConnector(
                        id = EDITOR_OTHER_ID,
                        slug = "_mcp_auto_ui",
                        displayName = "Auto MCP",
                        endpoint = "https://mcp.example.com/mcp",
                        authMode = "automatic",
                    ),
                )
            },
        ) { fixture, _ ->
            val rowTag = ConnectorTarget.Custom(EDITOR_OTHER_ID).rowKey
            compose.waitTag(rowTag)
            compose.onNodeWithTag(rowTag).performClick()
            compose.waitTag("connector-detail")
            compose.waitText("Connect account")
            compose.onNodeWithText("Connect account").performClick()
            compose.waitTag("connector-sheet")

            val continueButton =
                compose.onNode(
                    hasText("Continue to provider") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("connector-authorization-actions")),
                )
            fixture.customOAuthStartError = 502 to "MCP_OAUTH_PROVIDER_UNAVAILABLE"
            continueButton.assertIsEnabled().performClick()
            compose.waitText(
                "The MCP OAuth provider is temporarily unavailable or rate-limited. Try again later.",
            )
            continueButton.assertIsEnabled()

            fixture.customOAuthStartError = 400 to "MCP_OAUTH_CLIENT_REGISTRATION_UNAVAILABLE"
            continueButton.performClick()
            compose.waitText(
                "This OAuth provider doesn’t support automatic client registration. Use Custom OAuth app if you have client credentials.",
            )
            continueButton.assertIsEnabled()
        }
    }

    private fun openRow(tag: String) {
        compose.waitTag(tag)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun openMoreMenu() {
        compose.waitTag("connector-more-actions")
        compose.onNodeWithTag("connector-more-actions").performClick()
    }

    private fun openNewCustomEditor() {
        compose.waitTag("connector-new-custom")
        compose.onNodeWithTag("connector-new-custom").performClick()
        compose.waitTag("custom-connector-editor")
    }

    private fun openCustomEdit(id: String) {
        val tag = ConnectorTarget.Custom(id).rowKey
        compose.waitTag(tag)
        compose.onNodeWithTag(tag).performClick()
        compose.waitTag("connector-more-actions")
        compose.selectPopupOption("connector-more-actions", "Edit")
        compose.waitTag("custom-connector-editor")
    }

    private fun confirmDiscardDialog(action: String = "Discard", beforeAction: () -> Unit = {}) {
        val onDialog = hasAnyAncestor(isDialog())
        compose.waitUntilAtLeastOneExists(hasText("Discard unsaved changes?") and onDialog, 10_000)
        beforeAction()
        compose.onNode(hasText(action) and onDialog).performClick()
    }

    private fun confirmDisconnectOAuthDialog() {
        val onDialog = hasAnyAncestor(isDialog())
        compose.waitUntilAtLeastOneExists(
            hasText("Disconnect existing OAuth connections?") and onDialog,
            10_000,
        )
        compose.onNode(hasText("Save and disconnect") and onDialog).performClick()
    }

    private fun editorField(tag: String) = compose.onNode(hasTestTag(tag) and hasSetTextAction())

    private fun replaceEditorField(tag: String, value: String) {
        editorField(tag).performScrollTo().performTextReplacement(value)
    }

    private fun editorButton(label: String) =
        compose.onNode(
            hasText(label) and
                hasClickAction() and
                hasAnyAncestor(hasTestTag("custom-connector-editor")),
        )

    private fun openCustomDeleteDialog(
        targetTag: String,
        waitVisibleTag: String = targetTag,
    ): SemanticsNodeInteraction {
        compose.waitTag(targetTag)
        compose.selectPopupOption("connector_filter", "Custom")
        if (waitVisibleTag != targetTag) compose.waitTag(waitVisibleTag)

        val row = compose.onNodeWithTag(targetTag).assertIsDisplayed()
        row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        row.performKeyInput { pressKey(Key.Enter) }
        openMoreMenu()
        compose.popupItem("Delete").performClick()
        return compose.dialogButton("Delete")
    }

    private fun httpConnector(
        id: String,
        slug: String,
        displayName: String,
        prefix: String,
        authMode: String = "none",
        accessMode: String = "private",
        accessOwner: Boolean = true,
        fields: List<FixtureCustomField> =
            if (authMode == "manual") listOf(FixtureCustomField("api_key", "API Key"))
            else emptyList(),
        headerInjections: List<FixtureCustomHeaderInjection> = emptyList(),
        oauthConfig: FixtureCustomOAuthConfig? = null,
    ) =
        FixtureCustomConnector(
            id = id,
            slug = slug,
            displayName = displayName,
            kind = "http",
            prefixTemplates = listOf(prefix),
            authMode = authMode,
            providerAdapter = if (authMode == "oauth") "standard" else null,
            accessMode = accessMode,
            accessOwner = accessOwner,
            fields = fields,
            headerInjections = headerInjections,
            oauthConfig = oauthConfig,
        )

    private fun mcpConnector(
        id: String,
        slug: String = "_docs_mcp",
        displayName: String = "Docs MCP",
        endpoint: String = "https://mcp.internal/sse",
        authMode: String = "none",
    ) =
        FixtureCustomConnector(
            id = id,
            slug = slug,
            displayName = displayName,
            kind = "mcp",
            endpoint = endpoint,
            prefixTemplates = emptyList(),
            authMode = authMode,
            accessMode = "private",
            accessOwner = true,
            fields = emptyList(),
        )

    private fun seedOwnershipFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            httpConnector(
                MGMT_OWNER_HTTP_ID,
                "_billing",
                "Billing API",
                "https://billing.internal/v1",
            ),
        )
        fixture.addCustomConnector(
            httpConnector(
                MGMT_VIEWER_ID,
                "_viewer_api",
                "Viewer API",
                "https://viewer.internal/v1",
                accessMode = "viewer",
                accessOwner = false,
            ),
        )
        fixture.addCustomConnector(
            httpConnector(
                MGMT_EDITOR_ID,
                "_editor_api",
                "Editor API",
                "https://editor.internal/v1",
                accessMode = "editor",
                accessOwner = false,
            ),
        )
    }

    private fun seedOwnerPairFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            httpConnector(
                MGMT_OWNER_HTTP_ID,
                "_billing",
                "Billing API",
                "https://billing.internal/v1",
                authMode = "manual",
                accessMode = "viewer",
            ),
        )
        fixture.addCustomAccount(
            connectionId = MGMT_OWNER_ACCOUNT_ID,
            customConnectorId = MGMT_OWNER_HTTP_ID,
            name = "Prod Billing",
            email = "billing@internal.example",
        )
        fixture.addCustomConnector(mcpConnector(MGMT_OWNER_MCP_ID))
    }

    private fun seedCustomFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            httpConnector(
                id = UI_CUSTOM_HTTP_ID,
                slug = "_billing",
                displayName = "Billing API",
                prefix = "https://billing.internal/v1",
                authMode = "manual",
                accessMode = "viewer",
                accessOwner = false,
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
        fixture.addCustomConnector(mcpConnector(UI_CUSTOM_MCP_ID))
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
