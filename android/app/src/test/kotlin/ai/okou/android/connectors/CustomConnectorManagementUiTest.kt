package ai.okou.android.connectors

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.BuildConfig
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.FixtureCustomInjection
import ai.okou.android.FixtureCustomOAuthConfig
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.bounds
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.assertSearchCount
import ai.okou.android.focus
import ai.okou.android.inTag
import ai.okou.android.press
import ai.okou.android.releaseLatches
import ai.okou.android.stateDesc
import ai.okou.android.withKeyboardInput
import android.view.WindowManager
import androidx.compose.ui.input.key.Key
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
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.net.toUri
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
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

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class CustomConnectorManagementUiTest : ActivityComposeFixture() {
    private fun chooseField(field: String, value: String) =
        compose.selectPopupOption("custom-connector-$field", value, scroll = true)

    @Test
    fun ownersSeeEditShareDeleteEditorsSeeEditOnlyAndViewersSeeNoMoreMenu() =
        compose.withConnectorHub(configure = ::seedOwnershipFixture) { _, _ ->
            // Non-owner viewer does not see More menu.
            openCustomRow(MGMT_VIEWER_ID, scroll = true)
            compose.waitText("Workspace · Can view")
            assertMissing(tag("connector-more-actions"))
            clickBack()
            // Non-owner editor sees More menu with Edit only (no Share or Delete).
            openCustomRow(MGMT_EDITOR_ID, scroll = true)
            compose.waitText("Workspace · Can edit")
            openMoreMenu()
            compose.popupItem("Edit").assertIsDisplayed()
            assertMissing(compose.popupItem("Share"), compose.popupItem("Delete"))
            pressBack()
            compose.waitForIdle()
            clickBack()
            // Owner sees More menu with Edit, Share, and Delete actions.
            openCustomRow(MGMT_OWNER_HTTP_ID, scroll = true)
            openMoreMenu()
            assertDisplayed(
                compose.popupItem("Edit"),
                compose.popupItem("Share"),
                compose.popupItem("Delete"),
            )
        }

    @Test
    fun shareSheetShowsRevokeWarningRetriesFailureUpdatesAccessAndRestoresFocus() =
        compose.withKeyboardInput {
            compose.withConnectorHub(configure = ::seedOwnerPairFixture) { fixture, model ->
                openCustomRow(MGMT_OWNER_HTTP_ID)
                compose.waitText("Workspace · Can view")
                openMoreMenu()
                compose.popupItem("Share").performClick()

                val onSheet = inTag("connector-share-sheet")
                val revokeNotice =
                    "Other members will lose access. Their workflows may stop working."
                compose.waitText("Share Billing API")
                node(
                        hasText(
                            "Share the connector settings. Everyone connects their own account.",
                        ) and onSheet,
                    )
                    .assertIsDisplayed()
                val saveButton = node(hasText("Save") and hasClickAction() and onSheet)
                saveButton.assertIsNotEnabled()
                assertMissing(node(hasText(revokeNotice) and onSheet))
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
                waitAny(hasText("Workspace · Can edit") and isSelected() and onSheet)
                saveButton.assertIsNotEnabled()
                assertMissing(node(hasText(revokeNotice) and onSheet))
                // Switching from shared to Only me displays the revoke notice and enables Save.
                node(hasText("Only me") and onSheet).performClick()
                node(hasText(revokeNotice) and onSheet).assertIsDisplayed()
                saveButton.assertIsEnabled()
                // Transient failure shows inline error and keeps draft selection for retry.
                fixture.customShareStatus = 503
                val restingSave = saveButton.bounds()
                saveButton.performClick()
                waitAny(hasText("Couldn’t save access. Try again.") and onSheet)
                saveButton.assertIsEnabled()
                assertEquals(restingSave, saveButton.bounds())
                // Retrying succeeds, closes sheet, updates access label, and restores More focus.
                fixture.customShareStatus = null
                saveButton.performClick()
                compose.waitGoneTag("connector-share-sheet")
                compose.waitText("Only me")
                assertEquals(
                    listOf(MGMT_OWNER_HTTP_ID to "private", MGMT_OWNER_HTTP_ID to "private"),
                    fixture.customShareWrites.toList(),
                )
                tag("connector-more-actions").assertIsFocused()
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
                waitAny(hasText("Delete Billing API?") and inDialog)
                // Failure keeps confirmation dialog open with inline error.
                fixture.customDeleteStatus = 503
                confirmDelete.performClick()
                waitAny(hasText("Couldn’t delete this custom connector. Try again.") and inDialog)
                // Confirmed deletion closes detail, removes Billing API, and focuses Docs MCP.
                fixture.customDeleteStatus = null
                confirmDelete.performClick()
                compose.waitGoneTag("connector-detail")
                compose.waitGoneTag(billingTag)
                tag(docsTag).assertIsDisplayed().assertIsFocused()
                assertEquals(
                    listOf(MGMT_OWNER_HTTP_ID, MGMT_OWNER_HTTP_ID),
                    fixture.customDeleteRequests.toList(),
                )
                // Deleted connector also disappears from All search.
                clickTag("search_type_All")
                tag("chat_search_query").performTextReplacement("Billing")
                assertMissing("Billing API")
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
                tag("search_type_Connectors").assertIsFocused()
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun wideTwoPaneShowsHeaderMoreMenuDeletesClearsSelectionAndRestoresDirectoryFocus() =
        compose.withKeyboardInput {
            compose.withConnectorHub(listWidth = 360, configure = ::seedOwnerPairFixture) { _, _ ->
                val billingTag = ConnectorTarget.Custom(MGMT_OWNER_HTTP_ID).rowKey
                val docsTag = ConnectorTarget.Custom(MGMT_OWNER_MCP_ID).rowKey
                openCustomDeleteDialog(billingTag, waitVisibleTag = docsTag).performClick()
                compose.waitText("Select a connector to see details")
                compose.waitGoneTag(billingTag)
                tag(docsTag).assertIsDisplayed().assertIsFocused()
            }
        }

    @Test
    fun connectorsDirectoryShowsCustomSectionCustomScopeAndHidesIntegrationManaged() =
        compose.withConnectorHub(configure = ::seedCustomFixture) { _, _ ->
            val httpTag = ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID).rowKey
            val mcpTag = ConnectorTarget.Custom(UI_CUSTOM_MCP_ID).rowKey
            val feishuTag = ConnectorTarget.Custom(UI_CUSTOM_FEISHU_ID).rowKey
            compose.waitTag(httpTag)
            assertDisplayed(
                text("Connected"),
                text("Custom"),
                tag(httpTag),
                tag(mcpTag),
                text("MCP · mcp.internal/sse"),
            )
            assertMissing(tag(feishuTag), text("Feishu Sync"))
            // Switching filter to Custom shows both connected and unconnected custom connectors.
            compose.selectPopupOption("connector_filter", "Custom")
            tag("connector_filter")
                .assert(
                    stateDesc("Custom"),
                )
            assertDisplayed(tag(httpTag), tag(mcpTag))
            assertMissing(text("Google Calendar"), tag(feishuTag))
            // Switching filter to Connected only keeps connected custom and built-in connectors.
            compose.selectPopupOption("connector_filter", "Connected only")
            assertDisplayed(tag(httpTag), text("Google Calendar"))
            assertMissing(tag(mcpTag), tag(feishuTag))
        }

    @Test
    fun connectedCategoryCountsBuiltinsWhileTheCustomCatalogIsPendingOrDenied() {
        val custom = CountDownLatch(1)
        compose.withConnectorHub(
            configure = {
                seedCustomFixture(it)
                it.customConnectorsReplyGate = custom
                it.rejectCustomConnectorsStatus = 403
            },
        ) { _, model ->
            releaseLatches(custom) {
                waitIdle {
                    val state = model.uiState.value
                    state.browse.data != null &&
                        state.connected.data?.containsKey(
                            ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID),
                        ) == true
                }
                compose.selectPopupOption("connector_filter", "Connected only")
                compose.selectPopupOption("connector_filter", "Meetings and scheduling")
                tag("chat_search_query").performTextReplacement("Google")
                assertSearchCount("Connectors", 1)
                text("Google Calendar").assertIsDisplayed()

                custom.countDown()
                waitIdle {
                    model.uiState.value.customConnectors.failure == ConnectorReadFailure.Unavailable
                }
                assertSearchCount("Connectors", 1)
                text("Google Calendar").assertIsDisplayed()
                tag("connector-new-custom").assertIsNotEnabled()

                compose.selectPopupOption("connector_filter", "Any category")
                text("Google Calendar").assertIsDisplayed()
                assertSearchCount("Connectors", null)

                tag("chat_search_query").performTextReplacement("Billing")
                compose.waitText("Couldn’t load connectors.")
                text("No matching connectors").assertDoesNotExist()
                assertSearchCount("Connectors", null)
                tag("connector-new-custom").assertIsNotEnabled()

                compose.selectPopupOption("connector_filter", "Meetings and scheduling")
                assertSearchCount("Connectors", 0)
                text("No matching connectors").assertIsDisplayed()
                text("Couldn’t load connectors.").assertDoesNotExist()
            }
        }
    }

    @Test
    fun customSearchNeedsAccountsForAnEmptyResultButNotForCreation() =
        compose.withConnectorHub(
            configure = {
                seedCustomFixture(it)
                it.rejectOverviewStatus = 403
            },
        ) { _, _ ->
            val billing = ConnectorTarget.Custom(UI_CUSTOM_HTTP_ID).rowKey
            compose.waitTag(billing)
            compose.selectPopupOption("connector_filter", "Custom")
            tag("chat_search_query").performTextReplacement("Prod Billing")
            compose.waitText("Couldn’t load connectors.")
            text("No matching connectors").assertDoesNotExist()
            assertSearchCount("Connectors", null)
            tag("connector-new-custom").assertIsEnabled()

            tag("chat_search_query").performTextReplacement("Billing")
            compose.waitTag(billing)
            tag(billing).assertIsDisplayed()
            text("Couldn’t load connectors.").assertDoesNotExist()
            assertSearchCount("Connectors", null)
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
            text("Discover connectors").performClick()
            compose.waitText("Google Calendar")
        }

    @Test
    fun customDetailDisplaysMetadataAccessOmittedPermissionsAndProactiveBasicAuthReconnect() =
        compose.withConnectorHub(configure = ::seedCustomFixture) { fixture, _ ->
            openCustomRow(UI_CUSTOM_HTTP_ID)
            compose.waitText("HTTP · billing.internal/v1")
            assertDisplayed("Workspace · Can view")
            assertMissing("Permissions")
            clickTag("connector-account-$UI_CUSTOM_HTTP_ACCOUNT")
            val onSheet = inTag("connector-sheet")
            val reconnect = hasText("Reconnect") and onSheet
            // The overview can show a healthy account before the account list enables changes.
            waitAny(reconnect and isEnabled())
            node(reconnect).assertIsDisplayed().assertIsEnabled().performClick()
            compose.waitText("Reconnect · Billing API")
            partialText("Configured").assertIsDisplayed()
            clickTag("connector-basic-auth-toggle-api_key")
            editorField("connector-basic-auth-username-api_key").performTextReplacement("ops")
            editorField("connector-basic-auth-password-api_key").performTextReplacement("pw123")
            authorizationAction("Reconnect").assertIsEnabled().performClick()
            // Reconnect succeeds and returns to the account sheet.
            waitAny(hasText("Rename") and onSheet)
            val (_, payload) = fixture.customValuesWrites.single()
            assertEquals(
                "reconnect",
                payload["account"]?.jsonObject?.get("intent")?.jsonPrimitive?.content,
            )
            assertEquals("b3BzOnB3MTIz", singleArrayField(payload, "values", "value"))
        }

    @Test
    fun allSearchFindsCustomConnectorByTargetAndOpensCustomDetail() =
        compose.withConnectorHub(
            initialType = WorkspaceSearchType.All,
            configure = ::seedCustomFixture,
        ) { _, _ ->
            tag("chat_search_query").performTextReplacement("mcp.internal")
            compose.waitText("Docs MCP")
            assertDisplayed("MCP · mcp.internal/sse")
            text("Docs MCP").performScrollTo().performClick()
            compose.waitTag("connector-detail")
            assertDisplayed("Only me")
            assertMissing("Permissions")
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
            tag("connector-new-custom").assertIsDisplayed().assertIsEnabled().performClick()
            compose.waitTag("custom-connector-editor")
            assertDisplayed("New custom connector")
            // First icon pick fails validation; second succeeds and renders remove button.
            clickTag("custom-connector-icon-pick")
            compose.waitTag("custom-connector-icon-error")
            assertDisplayed("Use a PNG, JPEG, or WebP image.")
            clickTag("custom-connector-icon-pick")
            compose.waitTag("custom-connector-icon-remove")
            assertMissing(tag("custom-connector-icon-error"))
            // Enter display name, invalid HTTP prefix, and API authentication with extra query
            // param.
            replaceEditorField("custom-connector-name", "Billing API")
            replaceEditorField("custom-connector-prefixes", "http://insecure.example.com/v1")
            chooseField("auth-mode", "API authentication")
            clickTag("custom-connector-injection-add", scroll = true)
            chooseField("injection-target-1", "Query parameter")
            replaceEditorField("custom-connector-injection-name-1", "env")
            replaceEditorField("custom-connector-injection-value-1", "prod")
            val createButton = editorButton("Create")
            createButton.assertIsEnabled().performClick()
            // 400 Invalid prefix URL surfaces inline on the prefixes field, focuses it, and clears
            // on edit.
            compose.waitText("Enter valid HTTPS URL prefixes, one per line.")
            editorField("custom-connector-prefixes").assertIsFocused()
            replaceEditorField("custom-connector-prefixes", "https://billing.example.com/v1")
            waitGone(hasText("Enter valid HTTPS URL prefixes, one per line."))
            createButton.assertIsEnabled().performClick()
            // Lands on the new custom connector's detail screen and appears in Custom list on Back.
            compose.waitTag("connector-detail")
            assertDisplayed("Billing API", "HTTP · billing.example.com/v1")
            assertEquals(2, fixture.customCreateWrites.size)
            val createdPayload = fixture.customCreateWrites.last()
            assertEquals(
                "Bearer {{secrets.secret}}",
                singleArrayField(createdPayload, "headerInjections", "valueTemplate"),
            )
            assertEquals("env", singleArrayField(createdPayload, "queryInjections", "name"))
            clickBack()
            compose.waitText("Billing API")
        }
    }

    @Test
    fun createMcpAutomaticAndEditToCustomOAuthWithBreakingDisconnectConfirmation() {
        compose.withConnectorHub { fixture, _ ->
            compose.waitTag("connector-new-custom")
            // Start with an active search keyword that matches Gmail; creating Docs MCP clears the
            // stale query so the created connector remains visible in the catalog.
            tag("chat_search_query").performTextReplacement("Gmail")
            waitGone(hasText("Slack"))
            openNewCustomEditor()
            // Switch type to MCP -> Automatic authentication defaults automatically.
            compose.selectPopupOption("custom-connector-kind", "MCP · Streamable HTTP")
            assertDisplayed("Automatic")
            replaceEditorField("custom-connector-name", "Docs MCP")
            replaceEditorField("custom-connector-mcp-endpoint", "https://mcp.example.com/mcp")
            editorButton("Create").assertIsEnabled().performClick()
            compose.waitTag("connector-detail")
            assertDisplayed("MCP · mcp.example.com/mcp")
            // Edit via More -> Edit and switch to Custom OAuth app.
            compose.selectPopupOption("connector-more-actions", "Edit")
            compose.waitTag("custom-connector-editor")
            assertMissing(tag("custom-connector-kind"))
            chooseField("auth-mode", "Custom OAuth app")
            replaceEditorField(
                "custom-connector-oauth-auth-url",
                "https://auth.example.com/authorize",
            )
            replaceEditorField("custom-connector-oauth-token-url", "https://auth.example.com/token")
            replaceEditorField("custom-connector-oauth-client-id", "client-id-1")
            replaceEditorField("custom-connector-oauth-client-secret", "super-secret")
            clickTag("custom-connector-oauth-secret-toggle", scroll = true)
            replaceEditorField("custom-connector-oauth-scopes", "read")
            val expectedRedirect =
                "${BuildConfig.WEB_ORIGIN.trimEnd('/')}/connectors/custom/callback"
            tag("custom-connector-oauth-redirect-url").performScrollTo().assertIsDisplayed()
            text(expectedRedirect).assertIsDisplayed()
            clickTag("custom-connector-oauth-redirect-copy", scroll = true)
            clickTag("custom-connector-oauth-options-toggle", scroll = true)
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
            clickBack()
            compose.waitText("Docs MCP")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp")
    fun advancedManualDefinitionAndWideHubNavigationGuardDirtyEditsWithDiscardDialog() =
        compose.withConnectorHub(
            listWidth = 360,
            configure = { fixture ->
                fixture.addCustomConnector(
                    httpConnector(
                        id = EDITOR_ADVANCED_ID,
                        displayName = "Advanced API",
                        prefix = "https://advanced.example.com/v1",
                        authMode = "manual",
                        accessMode = "editor",
                        accessOwner = false,
                        fields =
                            listOf(
                                FixtureCustomField("api_key", "API Key"),
                                FixtureCustomField("tenant", "Tenant", kind = "variable"),
                            ),
                        headerInjections =
                            listOf(
                                FixtureCustomInjection(
                                    "X-Api-Key",
                                    "{{secrets.api_key}}",
                                ),
                            ),
                    ),
                )
                fixture.addCustomConnector(
                    httpConnector(
                        id = EDITOR_OTHER_ID,
                        displayName = "Other API",
                        prefix = "https://other.example.com/v1",
                    ),
                )
            },
        ) { _, _ ->
            val otherTag = ConnectorTarget.Custom(EDITOR_OTHER_ID).rowKey
            openCustomEdit(EDITOR_ADVANCED_ID)
            text(
                    "To keep advanced credential fields and injection rules, leave API authentication selected when you save.",
                )
                .performScrollTo()
                .assertIsDisplayed()
            // Dirty the form, then attempt switching to another connector in the left pane.
            replaceEditorField("custom-connector-name", "Advanced API Edited")
            clickTag(otherTag, scroll = true)
            confirmDiscardDialog(action = "Keep editing")
            tag("custom-connector-editor").assertIsDisplayed()
            // Attempt again and confirm Discard -> switches cleanly to Other API.
            clickTag(otherTag, scroll = true)
            confirmDiscardDialog()
            compose.waitGoneTag("custom-connector-editor")
            compose.waitText("HTTP · other.example.com/v1")
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun compactWidthAt200PercentFontScaleAndDarkThemeKeepsEditorActionsAndDirtyBackUsable() {
        compose.withConnectorHub(dark = true, fontScale = 2f) { _, _ ->
            openNewCustomEditor()
            val createButton = editorButton("Create")
            createButton.assertIsDisplayed().assertIsNotEnabled()

            chooseField("kind", "MCP · Streamable HTTP")
            replaceEditorField("custom-connector-name", "Compact MCP")
            replaceEditorField("custom-connector-mcp-endpoint", "https://compact.example.com/mcp")
            createButton.assertIsEnabled()
            // System Back while dirty opens discard confirmation; confirming returns to catalog.
            pressBack()
            confirmDiscardDialog()
            compose.waitGoneTag("custom-connector-editor")
            compose.waitTag("connector-new-custom")
        }
    }

    @Test
    fun confidentialOAuthEditorSetsFlagSecureAndRestoresOnPublicAndExit() =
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
            chooseField("auth-mode", "Custom OAuth app")
            compose.waitTag("custom-connector-oauth-client-secret")
            assertTrue(hasFlagSecure())
            // Switching to public client clears FLAG_SECURE.
            chooseField("oauth-client-auth", "None (public client)")
            compose.waitGoneTag("custom-connector-oauth-client-secret")
            assertFalse(hasFlagSecure())
            // Restoring confidential client auth re-enables FLAG_SECURE; exiting clears it.
            chooseField("oauth-client-auth", "Client secret in request body")
            compose.waitTag("custom-connector-oauth-client-secret")
            assertTrue(hasFlagSecure())
            editorButton("Cancel").performClick()
            confirmDiscardDialog(beforeAction = { assertTrue(hasFlagSecure()) })
            compose.waitGoneTag("custom-connector-editor")
            assertFalse(hasFlagSecure())
        }

    @Test
    fun editorSurfacesBlurValidationMissingSecretOAuthReentryAndKeptSaveErrors() {
        compose.withConnectorHub(
            configure = { fixture ->
                fixture.addCustomConnector(
                    httpConnector(
                        id = EDITOR_OTHER_ID,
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
            chooseField("auth-mode", "API authentication")
            replaceEditorField("custom-connector-injection-value-0", "Bearer static-only")
            compose.waitTag("custom-connector-injection-secret-error")
            text("Include {{secret}} in at least one header or query parameter.")
                .performScrollTo()
                .assertIsDisplayed()
            val createButton = editorButton("Create")
            createButton.assertIsNotEnabled()
            // Restoring {{secret}} clears the error; failed create keeps draft.
            replaceEditorField("custom-connector-injection-value-0", "Bearer {{secret}}")
            compose.waitGoneTag("custom-connector-injection-secret-error")
            fixture.customCreateStatus = 500
            val restingCreate = createButton.bounds()
            createButton.assertIsEnabled().performClick()
            compose.waitText("Couldn’t create this custom connector. Your draft is kept.")
            assertEquals(restingCreate, createButton.bounds())
            // Discard create draft and open OAuth edit to verify re-entry hint, toggle target, and
            // kept edit error copy.
            clickBack()
            confirmDiscardDialog()
            compose.waitGoneTag("custom-connector-editor")
            openCustomEdit(EDITOR_OTHER_ID)
            text("Leave blank to keep the saved client secret.")
                .performScrollTo()
                .assertIsDisplayed()
            replaceEditorField("custom-connector-oauth-client-id", "client-next")
            text("Enter the client secret to save these OAuth changes.")
                .performScrollTo()
                .assertIsDisplayed()
            val saveButton = editorButton("Save")
            saveButton.assertIsNotEnabled()
            val optionsToggle = tag("custom-connector-oauth-options-toggle")
            val toggleBounds = optionsToggle.performScrollTo().assertIsDisplayed().bounds()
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
            waitGone(hasText("Must be 2048 characters or fewer."))
            replaceEditorField("custom-connector-oauth-client-secret", "new-secret")
            fixture.customUpdateStatus = 500
            saveButton.assertIsEnabled().performClick()
            confirmDisconnectOAuthDialog()
            compose.waitText("Couldn’t save. Your changes are kept.")
        }
    }

    @Test
    fun automaticOAuthErrorDisplaysActionableCopyAndRemainsRetryableInSheet() =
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
            openCustomRow(EDITOR_OTHER_ID)
            compose.waitTag("connector-detail")
            compose.waitText("Connect")
            text("Connect").performClick()
            compose.waitTag("connector-sheet")
            val continueButton = authorizationAction("Continue to provider")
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

    private fun singleArrayField(payload: JsonObject, arrayKey: String, fieldKey: String): String? =
        payload[arrayKey]?.jsonArray?.single()?.jsonObject?.get(fieldKey)?.jsonPrimitive?.content

    private fun clickTag(name: String, scroll: Boolean = false) {
        val target = tag(name)
        if (scroll) target.performScrollTo()
        target.performClick()
    }

    private fun pressBack() =
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

    private fun openCustomRow(id: String, scroll: Boolean = false) {
        val rowTag = ConnectorTarget.Custom(id).rowKey
        compose.waitTag(rowTag)
        clickTag(rowTag, scroll = scroll)
    }

    private fun authorizationAction(label: String) =
        node(
            hasText(label) and hasClickAction() and inTag("connector-authorization-actions"),
        )

    private fun openMoreMenu() {
        compose.waitTag("connector-more-actions")
        clickTag("connector-more-actions")
    }

    private fun openNewCustomEditor() {
        compose.waitTag("connector-new-custom")
        clickTag("connector-new-custom")
        compose.waitTag("custom-connector-editor")
    }

    private fun openCustomEdit(id: String) {
        openCustomRow(id)
        compose.waitTag("connector-more-actions")
        compose.selectPopupOption("connector-more-actions", "Edit")
        compose.waitTag("custom-connector-editor")
    }

    private fun confirmDiscardDialog(action: String = "Discard", beforeAction: () -> Unit = {}) {
        val onDialog = hasAnyAncestor(isDialog())
        waitAny(hasText("Discard unsaved changes?") and onDialog)
        beforeAction()
        node(hasText(action) and onDialog).performClick()
    }

    private fun confirmDisconnectOAuthDialog() {
        val onDialog = hasAnyAncestor(isDialog())
        waitAny(hasText("Disconnect existing OAuth connections?") and onDialog)
        node(hasText("Save and disconnect") and onDialog).performClick()
    }

    private fun editorField(tag: String) = node(hasTestTag(tag) and hasSetTextAction())

    private fun replaceEditorField(tag: String, value: String) {
        editorField(tag).performScrollTo().performTextReplacement(value)
    }

    private fun editorButton(label: String) =
        node(
            hasText(label) and hasClickAction() and inTag("custom-connector-editor"),
        )

    private fun openCustomDeleteDialog(
        targetTag: String,
        waitVisibleTag: String = targetTag,
    ): SemanticsNodeInteraction {
        compose.waitTag(targetTag)
        compose.selectPopupOption("connector_filter", "Custom")
        if (waitVisibleTag != targetTag) compose.waitTag(waitVisibleTag)
        val row = tag(targetTag).assertIsDisplayed()
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        openMoreMenu()
        compose.popupItem("Delete").performClick()
        return compose.dialogButton("Delete")
    }

    private fun httpConnector(
        id: String,
        displayName: String,
        slug: String = "_${displayName.lowercase().replace(' ', '_')}",
        prefix: String = "https://${displayName.substringBefore(' ').lowercase()}.internal/v1",
        authMode: String = "none",
        accessMode: String = "private",
        accessOwner: Boolean = true,
        fields: List<FixtureCustomField> =
            if (authMode == "manual") listOf(FixtureCustomField("api_key", "API Key"))
            else emptyList(),
        headerInjections: List<FixtureCustomInjection> = emptyList(),
        oauthConfig: FixtureCustomOAuthConfig? = null,
    ) =
        FixtureCustomConnector(
            id = id,
            slug = slug,
            displayName = displayName,
            prefixTemplates = listOf(prefix),
            authMode = authMode,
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
            fields = emptyList(),
        )

    private fun seedOwnershipFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(httpConnector(MGMT_OWNER_HTTP_ID, "Billing API"))
        fixture.addCustomConnector(
            httpConnector(MGMT_VIEWER_ID, "Viewer API", accessMode = "viewer", accessOwner = false),
        )
        fixture.addCustomConnector(
            httpConnector(MGMT_EDITOR_ID, "Editor API", accessMode = "editor", accessOwner = false),
        )
    }

    private fun seedOwnerPairFixture(fixture: ConnectorApiFixture) {
        fixture.addCustomConnector(
            httpConnector(
                MGMT_OWNER_HTTP_ID,
                "Billing API",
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
                displayName = "Billing API",
                authMode = "manual",
                accessMode = "viewer",
                accessOwner = false,
                headerInjections =
                    listOf(
                        FixtureCustomInjection(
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
