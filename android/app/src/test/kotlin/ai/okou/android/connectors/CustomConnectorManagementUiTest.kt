package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.BuildConfig
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.assertTextColor
import ai.okou.android.connectors.ConnectorTarget as Target
import android.view.WindowManager
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import androidx.core.net.toUri
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*
import org.junit.Assert.*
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

@Config(qualifiers = "en-rUS-w412dp-h892dp")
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
    @KeyboardInput
    fun closingAccountAndDeleteWaitsForTheDetailWindowBeforeReturningFocus() {
        var hostFocused by mutableStateOf(true)
        compose.withConnectorHub(
            configure = ::seedOwnerPairFixture,
            container = { content ->
                val window = LocalWindowInfo.current
                CompositionLocalProvider(
                    LocalWindowInfo provides
                        object : WindowInfo by window {
                            override val isWindowFocused: Boolean
                                get() = hostFocused
                        },
                    content = content,
                )
            },
        ) { fixture, _ ->
            openCustomRow(MGMT_OWNER_HTTP_ID)
            val account = compose.awaitNode(hasTestTag("connector-account-$MGMT_OWNER_ACCOUNT_ID"))
            val more = tag("connector-more-actions")
            // Open each modal while the other control has keyboard focus.
            more.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            account.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            compose.waitTag("connector-sheet")
            onIdle { hostFocused = false }
            account.assertIsNotFocused()
            pressDialogBack()
            compose.waitGoneTag("connector-sheet")
            account.assertIsNotFocused()
            onIdle { hostFocused = true }
            account.assertIsFocused()

            more.assertIsNotFocused().performSemanticsAction(SemanticsActions.OnClick)
            compose.popupItem("Delete").performClick()
            val cancel = compose.dialogButton("Cancel").assertIsDisplayed()
            onIdle { hostFocused = false }
            more.assertIsNotFocused()
            cancel.performClick()
            cancel.assertDoesNotExist()
            more.assertIsNotFocused()
            onIdle { hostFocused = true }
            more.assertIsFocused()
            assertTrue(fixture.customDeleteRequests.isEmpty())
        }
    }

    @Test
    @KeyboardInput
    fun shareSheetShowsRevokeWarningRetriesFailureUpdatesAccessAndRestoresFocus() {
        compose.withConnectorHub(configure = ::seedOwnerPairFixture) { fixture, model ->
            val target = Target.Custom(MGMT_OWNER_HTTP_ID)
            fun deliverAccessMode(wireMode: String, expected: CustomConnectorAccessMode) {
                fixture.updateCustomConnector(MGMT_OWNER_HTTP_ID) {
                    it.copy(accessMode = wireMode)
                }
                compose.runOnIdle {
                    model.invalidateRealtime(
                        setOf(target),
                        accountAccessChanged = false,
                        resync = false,
                    )
                }
                waitIdle {
                    val state = model.uiState.value
                    state.detail.data?.customDefinition?.access?.mode == expected &&
                        state.userCustomByTarget?.get(target)?.access?.mode == expected
                }
            }

            openCustomRow(MGMT_OWNER_HTTP_ID)
            compose.waitText("Workspace · Can view")
            openMoreMenu()
            compose.popupItem("Share").performClick()

            val onSheet = inTag("connector-share-sheet")
            val revokeNotice = "Other members will lose access. Their workflows may stop working."
            compose.waitText("Share Billing API")
            val description = "Share the connector settings. Everyone connects their own account."
            node(hasText(description) and onSheet).assertIsDisplayed()
            val onlyMe = node(hasText("Only me") and onSheet)
            val canView = node(hasText("Workspace · Can view") and onSheet)
            val canEdit = node(hasText("Workspace · Can edit") and onSheet)
            val saveButton = node(hasText("Save") and hasClickAction() and onSheet)
            canView.assertIsSelected()
            saveButton.assertIsNotEnabled()
            assertMissing(node(hasText(revokeNotice) and onSheet))

            // Save can receive a tap before a new choice or a reset is rendered.
            onlyMe.clickAndExpect { onlyMe.assertIsSelected() }
            node(hasText(revokeNotice) and onSheet).assertIsDisplayed()
            saveButton.assertIsEnabled()
            clickBeforeNextFrame(canEdit, saveButton)
            canEdit.assertIsSelected()
            saveButton.assertIsEnabled()
            clickBeforeNextFrame(canView, saveButton)
            canView.assertIsSelected()
            assertMissing(node(hasText(revokeNotice) and onSheet))
            saveButton.assertIsNotEnabled()
            assertTrue(fixture.customShareWrites.isEmpty())
            deliverAccessMode("editor", CustomConnectorAccessMode.Editor)
            canEdit.assertIsSelected()
            canView.assertIsNotSelected()
            assertMissing(node(hasText(revokeNotice) and onSheet))
            saveButton.assertIsNotEnabled()
            assertTrue(fixture.customShareWrites.isEmpty())

            // Sequence 2: select Only me, receive Only me, then receive Can edit.
            deliverAccessMode("viewer", CustomConnectorAccessMode.Viewer)
            canView.assertIsSelected()
            saveButton.assertIsNotEnabled()
            onlyMe.clickAndExpect { onlyMe.assertIsSelected() }
            node(hasText(revokeNotice) and onSheet).assertIsDisplayed()
            saveButton.assertIsEnabled()
            deliverAccessMode("private", CustomConnectorAccessMode.Private)
            onlyMe.assertIsSelected()
            assertMissing(node(hasText(revokeNotice) and onSheet))
            saveButton.assertIsNotEnabled()
            deliverAccessMode("editor", CustomConnectorAccessMode.Editor)
            canEdit.assertIsSelected()
            onlyMe.assertIsNotSelected()
            assertMissing(node(hasText(revokeNotice) and onSheet))
            saveButton.assertIsNotEnabled()
            assertTrue(fixture.customShareWrites.isEmpty())

            // Sequence 3: from Can view, select Only me, receive Can edit directly, keep edit.
            deliverAccessMode("viewer", CustomConnectorAccessMode.Viewer)
            canView.assertIsSelected()
            onlyMe.clickAndExpect { onlyMe.assertIsSelected() }
            node(hasText(revokeNotice) and onSheet).assertIsDisplayed()
            saveButton.assertIsEnabled()
            deliverAccessMode("editor", CustomConnectorAccessMode.Editor)
            onlyMe.assertIsSelected()
            canEdit.assertIsNotSelected()
            node(hasText(revokeNotice) and onSheet).assertIsDisplayed()
            saveButton.assertIsEnabled()
            assertTrue(fixture.customShareWrites.isEmpty())

            // Transient failure shows inline error and keeps draft selection for retry.
            fixture.customShareStatus = 503
            val restingSave = saveButton.bounds()
            saveButton.performClick()
            waitAny(hasText("Couldn’t save access. Try again.") and onSheet)
            onlyMe.assertIsSelected()
            node(hasText(revokeNotice) and onSheet).assertIsDisplayed()
            saveButton.assertIsEnabled()
            assertEquals(restingSave, saveButton.bounds())

            // Retrying succeeds, closes sheet, updates access label, and restores More focus.
            fixture.customShareStatus = null
            saveButton.clickAndExpect { compose.waitGoneTag("connector-share-sheet") }
            compose.waitText("Only me")
            val expected = listOf(MGMT_OWNER_HTTP_ID to "private", MGMT_OWNER_HTTP_ID to "private")
            assertEquals(expected, fixture.customShareWrites.toList())
            tag("connector-more-actions").assertIsFocused()
        }
    }

    @Test
    @KeyboardInput
    fun phoneDeleteRemovesConnectorFromDirectoryAndAllSearchAndRestoresSurvivingRowFocus() {
        compose.withConnectorHub(configure = ::seedOwnerPairFixture) { fixture, _ ->
            val billingTag = Target.Custom(MGMT_OWNER_HTTP_ID).rowKey
            val docsTag = Target.Custom(MGMT_OWNER_MCP_ID).rowKey
            val confirmDelete = openCustomDeleteDialog(billingTag, waitVisibleTag = docsTag)
            val inDialog = hasAnyAncestor(isDialog())
            waitAny(hasText("Delete Billing API?") and inDialog)
            // Failure keeps confirmation dialog open with inline error.
            fixture.customDeleteStatus = 503
            confirmDelete.performClick()
            waitAny(hasText("Couldn’t delete this custom connector. Try again.") and inDialog)
            // Confirmed deletion closes detail, removes Billing API, and focuses Docs MCP.
            fixture.customDeleteStatus = null
            confirmDelete.clickAndExpect { compose.waitGoneTag("connector-detail") }
            compose.waitGoneTag(billingTag)
            tag(docsTag).assertDisplayedAndFocused()
            val expected = listOf(MGMT_OWNER_HTTP_ID, MGMT_OWNER_HTTP_ID)
            assertEquals(expected, fixture.customDeleteRequests.toList())
            // Deleted connector also disappears from All search.
            clickTag("search_type_All")
            tag("chat_search_query").performTextReplacement("Billing")
            assertMissing("Billing API")
        }
    }

    @Test
    @KeyboardInput
    fun phoneDeleteLastCustomConnectorRestoresFallbackFocusInEmptyCustomScope() {
        compose.withConnectorHub(
            configure = { it.addCustomConnector(docsMcpConnector(MGMT_OWNER_MCP_ID)) },
        ) { _, _ ->
            openCustomDeleteDialog(Target.Custom(MGMT_OWNER_MCP_ID).rowKey).performClick()
            compose.waitText("No custom connectors yet")
            tag("search_type_Connectors").assertIsFocused()
        }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun wideTwoPaneShowsHeaderMoreMenuDeletesClearsSelectionAndRestoresDirectoryFocus() {
        compose.withConnectorHub(listWidth = 360, configure = ::seedOwnerPairFixture) { _, _ ->
            val billingTag = Target.Custom(MGMT_OWNER_HTTP_ID).rowKey
            val docsTag = Target.Custom(MGMT_OWNER_MCP_ID).rowKey
            openCustomDeleteDialog(billingTag, waitVisibleTag = docsTag).performClick()
            compose.waitText("Select a connector to see details")
            compose.waitGoneTag(billingTag)
            tag(docsTag).assertDisplayedAndFocused()
        }
    }

    @Test
    fun connectorsDirectoryShowsCustomSectionCustomScopeAndHidesIntegrationManaged() =
        compose.withConnectorHub(configure = ::seedCustomFixture) { _, _ ->
            val httpTag = Target.Custom(UI_CUSTOM_HTTP_ID).rowKey
            val mcpTag = Target.Custom(UI_CUSTOM_MCP_ID).rowKey
            val feishuTag = Target.Custom(UI_CUSTOM_FEISHU_ID).rowKey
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
            tag("connector_filter").assert(stateDesc("Custom"))
            assertDisplayed(tag(httpTag), tag(mcpTag))
            assertMissing(text("Google Calendar"), tag(feishuTag))
            // Switching filter to Connected only keeps connected custom and built-in connectors.
            compose.selectPopupOption("connector_filter", "Connected only")
            assertDisplayed(tag(httpTag), text("Google Calendar"))
            assertMissing(tag(mcpTag), tag(feishuTag))
        }

    @Test
    fun connectedCategoryShowsBuiltinsWhileTheCustomCatalogIsPendingOrDenied() {
        val custom = CountDownLatch(1)
        compose.withConnectorHub({
            seedCustomFixture(it)
            it.customConnectorsReplyGate = custom
            it.rejectCustomConnectorsStatus = 403
        }) { _, model ->
            releaseLatches(custom) {
                waitIdle {
                    val state = model.uiState.value
                    state.browse.data != null &&
                        state.connected.data?.containsKey(Target.Custom(UI_CUSTOM_HTTP_ID)) == true
                }
                compose.selectPopupOption("connector_filter", "Connected only")
                compose.selectPopupOption("connector_filter", "Meetings")
                tag("chat_search_query").performTextReplacement("Google")
                compose.waitText("Google Calendar")
                text("Google Calendar").assertIsDisplayed()

                custom.countDown()
                waitIdle {
                    model.uiState.value.customConnectors.failure == ConnectorReadFailure.Unavailable
                }

                text("Google Calendar").assertIsDisplayed()
                tag("connector-new-custom").assertIsNotEnabled()

                compose.selectPopupOption("connector_filter", "Any category")
                text("Google Calendar").assertIsDisplayed()

                tag("chat_search_query").performTextReplacement("Billing")
                compose.waitText("Couldn’t load connectors.")
                text("No matching connectors").assertDoesNotExist()
                tag("connector-new-custom").assertIsNotEnabled()

                compose.selectPopupOption("connector_filter", "Meetings")
                compose.waitText("No matching connectors")
                text("No matching connectors").assertIsDisplayed()
                text("Couldn’t load connectors.").assertDoesNotExist()
            }
        }
    }

    @Test
    fun customSearchNeedsAccountsForAnEmptyResultButNotForCreation() =
        compose.withConnectorHub({
            seedCustomFixture(it)
            it.rejectOverviewStatus = 403
        }) { _, _ ->
            val billing = Target.Custom(UI_CUSTOM_HTTP_ID).rowKey
            compose.waitTag(billing)
            compose.selectPopupOption("connector_filter", "Custom")
            tag("chat_search_query").performTextReplacement("Prod Billing")
            compose.waitText("Couldn’t load connectors.")
            text("No matching connectors").assertDoesNotExist()
            tag("connector-new-custom").assertIsEnabled()

            tag("chat_search_query").replaceTextAndExpect("Billing") { compose.waitTag(billing) }
            assertDisplayedWithout(tag(billing), text("Couldn’t load connectors."))
        }

    @Test
    fun emptyCustomScopeShowsEmptyStateAndRecoversToAllConnectors() =
        compose.withConnectorHub({ fixture ->
            // Only an integration-managed Feishu connector exists; user custom list is empty.
            val customConnector =
                FixtureCustomConnector(
                    id = UI_CUSTOM_FEISHU_ID,
                    slug = "_feishu",
                    displayName = "Feishu Sync",
                    authMode = "oauth",
                    providerAdapter = "feishu",
                )
            fixture.addCustomConnector(customConnector)
        }) { _, _ ->
            compose.waitText("Google Calendar")
            compose.selectPopupOption("connector_filter", "Custom")
            compose.waitText("No custom connectors yet")
            text("Discover connectors").clickAndExpect { compose.waitText("Google Calendar") }
        }

    @Test
    fun customDetailDisplaysMetadataAccessOmittedPermissionsAndProactiveBasicAuthReconnect() =
        compose.withConnectorHub(configure = ::seedCustomFixture) { fixture, _ ->
            openCustomRow(UI_CUSTOM_HTTP_ID)
            compose.waitText("HTTP · billing.internal/v1")
            assertDisplayedWithout("Workspace · Can view", "Permissions")
            clickTag("connector-account-$UI_CUSTOM_HTTP_ACCOUNT")
            val onSheet = inTag("connector-sheet")
            val reconnect = hasText("Reconnect") and onSheet
            // The overview can show a healthy account before the account list enables changes.
            waitAny(reconnect and isEnabled())
            node(reconnect).assertIsDisplayed().assertEnabledAndClick()
            compose.waitText("Reconnect · Billing API")
            partialText("Configured").assertIsDisplayed()
            clickTag("connector-basic-auth-toggle-api_key")
            editorField("connector-basic-auth-username-api_key").performTextReplacement("ops")
            editorField("connector-basic-auth-password-api_key").performTextReplacement("pw123")
            authorizationAction("Reconnect").assertEnabledAndClick()
            // Reconnect succeeds and returns to the account sheet.
            waitAny(hasText("Rename") and onSheet)
            val (_, payload) = fixture.customValuesWrites.single()
            val actual = payload["account"]?.jsonObject?.get("intent")?.jsonPrimitive?.content
            assertEquals("reconnect", actual)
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
            text("Docs MCP").scrollAndClick()
            compose.waitTag("connector-detail")
            assertDisplayedWithout("Only me", "Permissions")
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
                if (uri.toString().endsWith("icon-1.png"))
                    CustomConnectorIconResult.Failure(CustomConnectorIconError.Type)
                else CustomConnectorIconResult.Success(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL)
            },
        ) { fixture, _ ->
            // Switch to empty Custom scope and verify + New remains reachable.
            compose.waitTag("connector-new-custom")
            compose.selectPopupOption("connector_filter", "Custom")
            compose.waitText("No custom connectors yet")
            tag("connector-new-custom").assertIsDisplayed().assertEnabledAndClick()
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
            createButton.assertEnabledAndClick()
            // 400 Invalid prefix URL surfaces inline on the prefixes field, focuses it, and clears
            // on edit.
            compose.waitText("Enter valid HTTPS URL prefixes, one per line.")
            editorField("custom-connector-prefixes").assertIsFocused()
            replaceEditorField("custom-connector-prefixes", "https://billing.example.com/v1")
            waitGone(hasText("Enter valid HTTPS URL prefixes, one per line."))
            createButton.assertEnabledAndClick()
            // Lands on the new custom connector's detail screen and appears in Custom list on Back.
            compose.waitTag("connector-detail")
            assertDisplayed("Billing API", "HTTP · billing.example.com/v1")
            assertEquals(2, fixture.customCreateWrites.size)
            val createdPayload = fixture.customCreateWrites.last()
            val actual = singleArrayField(createdPayload, "headerInjections", "valueTemplate")
            assertEquals("Bearer {{secrets.secret}}", actual)
            assertEquals("env", singleArrayField(createdPayload, "queryInjections", "name"))
            clickBackAndExpect { compose.waitText("Billing API") }
        }
    }

    @Test
    fun createMcpAutomaticAndEditToCustomOAuthWithBreakingDisconnectConfirmation() =
        compose.withConnectorHub { fixture, _ ->
            compose.waitTag("connector-new-custom")
            // Start with an active search keyword that matches Gmail; creating Docs MCP clears the
            // stale query so the created connector remains visible in the catalog.
            tag("chat_search_query").replaceTextAndExpect("Gmail") { waitGone(hasText("Slack")) }
            openNewCustomEditor()
            // Switch type to MCP -> Automatic authentication defaults automatically.
            compose.selectPopupOption("custom-connector-kind", "MCP · Streamable HTTP")
            assertDisplayed("Automatic")
            replaceEditorField("custom-connector-name", "Docs MCP")
            replaceEditorField("custom-connector-mcp-endpoint", "https://mcp.example.com/mcp")
            editorButton("Create").assertEnabledAndClick()
            compose.waitTag("connector-detail")
            assertDisplayed("MCP · mcp.example.com/mcp")
            // Edit via More -> Edit and switch to Custom OAuth app.
            compose.selectPopupOption("connector-more-actions", "Edit")
            compose.waitTag("custom-connector-editor")
            assertMissing(tag("custom-connector-kind"))
            chooseField("auth-mode", "Custom OAuth app")
            val address = "https://auth.example.com/authorize"
            replaceEditorField("custom-connector-oauth-auth-url", address)
            replaceEditorField("custom-connector-oauth-token-url", "https://auth.example.com/token")
            replaceEditorField("custom-connector-oauth-client-id", "client-id-1")
            replaceEditorField("custom-connector-oauth-client-secret", "super-secret")
            clickTag("custom-connector-oauth-secret-toggle", scroll = true)
            replaceEditorField("custom-connector-oauth-scopes", "read")
            val expectedRedirect =
                "${BuildConfig.WEB_ORIGIN.trimEnd('/')}/connectors/custom/callback"
            tag("custom-connector-oauth-redirect-url").scrollAndAssertDisplayed()
            text(expectedRedirect).assertIsDisplayed()
            clickTag("custom-connector-oauth-redirect-copy", scroll = true)
            clickTag("custom-connector-oauth-options-toggle", scroll = true)
            replaceEditorField("custom-connector-oauth-resource", "https://mcp.example.com")
            val saveButton = editorButton("Save")
            saveButton.assertEnabledAndClick()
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
            saveButton.assertEnabledAndClick()
            confirmDisconnectOAuthDialog()
            compose.waitGoneTag("custom-connector-editor")
            assertEquals(2, fixture.customUpdateWrites.size)
            // Returning to the catalog shows the created connector (stale search query cleared).
            clickBackAndExpect { compose.waitText("Docs MCP") }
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
                            listOf(FixtureCustomInjection("X-Api-Key", "{{secrets.api_key}}")),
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
            val otherTag = Target.Custom(EDITOR_OTHER_ID).rowKey
            openCustomEdit(EDITOR_ADVANCED_ID)
            text(
                    "To keep advanced credential fields and injection rules, leave API authentication selected when you save.",
                )
                .scrollAndAssertDisplayed()
            // Dirty the form, then attempt switching to another connector in the left pane.
            val name = editorField("custom-connector-name")
            name.performScrollTo().performClick().performTextReplacement("Advanced API Edited")
            val selection = TextRange(3, 7)
            name.performTextInputSelection(selection)
            clickTag(otherTag, scroll = true)
            confirmDiscardDialog(action = "Keep editing")
            name.assertIsFocused()
            assertEquals(selection, name.selectionRange())
            // Attempt again and confirm Discard -> switches cleanly to Other API.
            clickTag(otherTag, scroll = true)
            confirmDiscardDialog()
            compose.waitGoneTag("custom-connector-editor")
            compose.waitText("HTTP · other.example.com/v1")
        }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp")
    fun matchingReadbackCancelsThePendingSwitchEvenBeforeDiscardRecomposes() =
        compose.withConnectorHub(listWidth = 360, configure = ::seedOwnerPairFixture) {
            fixture,
            model ->
            val edited = "Updated Billing API"
            openCustomEdit(MGMT_OWNER_HTTP_ID)
            replaceEditorField("custom-connector-name", edited)
            clickTag(Target.Custom(MGMT_OWNER_MCP_ID).rowKey, scroll = true)
            val discard = compose.dialogButton("Discard").clickAction()

            fixture.updateCustomConnector(MGMT_OWNER_HTTP_ID) { it.copy(displayName = edited) }
            compose.runWithManualClock {
                onIdle {
                    model.invalidateRealtime(
                        setOf(Target.Custom(MGMT_OWNER_HTTP_ID)),
                        accountAccessChanged = false,
                        resync = false,
                    )
                }
                waitMainIdle { model.uiState.value.customEditor?.session?.isDirty == false }
                onIdle { assertTrue(discard()) }
            }

            assertMissing("Discard unsaved changes?")
            editorField("custom-connector-name").assertTextContains(edited)
            editorButton("Save").assertIsNotEnabled()
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun compactWidthAt200PercentFontScaleAndDarkThemeKeepsEditorActionsAndDirtyBackUsable() =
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
    fun editorSurfacesBlurValidationMissingSecretOAuthReentryAndKeptSaveErrors() =
        compose.withConnectorHub({ fixture ->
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
                        ),
                ),
            )
        }) { fixture, model ->
            openNewCustomEditor()
            // Edited-then-cleared required field shows inline error on blur.
            replaceEditorField("custom-connector-name", "Temp")
            replaceEditorField("custom-connector-name", "")
            editorField("custom-connector-prefixes").scrollAndClick()
            compose.waitText("This field is required.")
            // Removing {{secret}} surfaces inline error immediately and disables Create.
            replaceEditorField("custom-connector-name", "Manual API")
            replaceEditorField("custom-connector-prefixes", "https://manual.example.com/v1")
            chooseField("auth-mode", "API authentication")
            replaceEditorField("custom-connector-injection-value-0", "Bearer static-only")
            compose.waitTag("custom-connector-injection-secret-error")
            text("Include {{secret}} in at least one header or query parameter.")
                .scrollAndAssertDisplayed()
            val createButton = editorButton("Create")
            createButton.assertIsNotEnabled()
            // Restoring {{secret}} clears the error; failed create keeps draft.
            replaceEditorField("custom-connector-injection-value-0", "Bearer {{secret}}")
            compose.waitGoneTag("custom-connector-injection-secret-error")
            fixture.customCreateStatus = 500
            val restingCreate = createButton.bounds()
            createButton.assertEnabledAndClick()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, false)
            val createNotice = "Couldn’t create this custom connector. Your draft is kept."
            compose.waitText(createNotice)
            unmergedText(createNotice).assertTextColor(colors.onSurfaceVariant)
            assertEquals(restingCreate, createButton.bounds())
            // A rejected retry keeps the same message but changes its color.
            fixture.customCreateStatus = 400
            createButton.assertEnabledAndClick()
            waitIdle {
                model.uiState.value.customEditor?.problem == CustomConnectorSaveProblem.Failed
            }
            unmergedText(createNotice).assertTextColor(colors.error)
            assertEquals(restingCreate, createButton.bounds())
            // Discard create draft and open OAuth edit to verify re-entry hint, toggle target, and
            // kept edit error copy.
            clickBack()
            confirmDiscardDialog()
            compose.waitGoneTag("custom-connector-editor")
            openCustomEdit(EDITOR_OTHER_ID)
            text("Leave blank to keep the saved client secret.").scrollAndAssertDisplayed()
            replaceEditorField("custom-connector-oauth-client-id", "client-next")
            text("Enter the client secret to save these OAuth changes.").scrollAndAssertDisplayed()
            val saveButton = editorButton("Save")
            saveButton.assertIsNotEnabled()
            val optionsToggle = tag("custom-connector-oauth-options-toggle")
            val toggleBounds = optionsToggle.performScrollTo().displayedBounds()
            assertAllTrue(toggleBounds.width >= 48.dp, toggleBounds.height >= 48.dp)
            // Over-limit optional OAuth param error persists across collapsing/re-expanding.
            optionsToggle.performClick()
            replaceEditorField("custom-connector-oauth-resource", "x".repeat(2049))
            editorField("custom-connector-oauth-audience").scrollAndClick()
            compose.waitText("Must be 2048 characters or fewer.")
            optionsToggle.scrollAndClick()
            compose.waitGoneTag("custom-connector-oauth-resource")
            optionsToggle.scrollAndClick()
            compose.waitText("Must be 2048 characters or fewer.")
            replaceEditorField("custom-connector-oauth-resource", "")
            waitGone(hasText("Must be 2048 characters or fewer."))
            replaceEditorField("custom-connector-oauth-client-secret", "new-secret")
            fixture.customUpdateStatus = 500
            saveButton.assertEnabledAndClick()
            confirmDisconnectOAuthDialog()
            val unconfirmed = "Couldn’t save. Your changes are kept."
            compose.waitText(unconfirmed)
            unmergedText(unconfirmed).assertTextColor(colors.onSurfaceVariant)
        }

    @Test
    fun automaticOAuthErrorDisplaysActionableCopyAndRemainsRetryableInSheet() =
        compose.withConnectorHub({ fixture ->
            fixture.addCustomConnector(
                automaticMcpConnector(
                    EDITOR_OTHER_ID,
                    "_mcp_auto_ui",
                    "https://mcp.example.com/mcp",
                ),
            )
        }) { fixture, _ ->
            openCustomRow(EDITOR_OTHER_ID)
            compose.waitTag("connector-detail")
            compose.waitText("Connect")
            text("Connect").clickAndExpect { compose.waitTag("connector-sheet") }
            val continueButton = authorizationAction("Continue to provider")
            fixture.customOAuthStartError = 502 to "MCP_OAUTH_PROVIDER_UNAVAILABLE"
            continueButton.assertEnabledAndClick()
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
        val rowTag = Target.Custom(id).rowKey
        compose.waitTag(rowTag)
        clickTag(rowTag, scroll = scroll)
    }

    private fun authorizationAction(label: String) =
        node(hasText(label) and hasClickAction() and inTag("connector-authorization-actions"))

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
        node(hasText(label) and hasClickAction() and inTag("custom-connector-editor"))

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
            id,
            "_${displayName.lowercase().replace(' ', '_')}",
            displayName,
            prefixTemplates = listOf(prefix),
            authMode = authMode,
            accessMode = accessMode,
            accessOwner = accessOwner,
            fields = fields,
            headerInjections = headerInjections,
            oauthConfig = oauthConfig,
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
        fixture.addCustomConnector(docsMcpConnector(MGMT_OWNER_MCP_ID))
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
                    listOf(FixtureCustomInjection("Authorization", "Basic {{secrets.api_key}}")),
            ),
        )
        fixture.addCustomAccount(
            connectionId = UI_CUSTOM_HTTP_ACCOUNT,
            customConnectorId = UI_CUSTOM_HTTP_ID,
            name = "Prod Billing",
            email = "billing@internal.example",
            configuredFieldKeys = listOf("api_key"),
        )
        fixture.addCustomConnector(docsMcpConnector(UI_CUSTOM_MCP_ID))
        val customConnector =
            FixtureCustomConnector(
                id = UI_CUSTOM_FEISHU_ID,
                slug = "_feishu",
                displayName = "Feishu Sync",
                authMode = "oauth",
                providerAdapter = "feishu",
                managedConnected = true,
                managedAccountId = UI_CUSTOM_FEISHU_ACCOUNT,
            )
        fixture.addCustomConnector(customConnector)
        fixture.addCustomAccount(
            connectionId = UI_CUSTOM_FEISHU_ACCOUNT,
            customConnectorId = UI_CUSTOM_FEISHU_ID,
            name = "Feishu Workspace",
            email = "feishu@example.com",
            authMethod = "oauth",
        )
    }
}
