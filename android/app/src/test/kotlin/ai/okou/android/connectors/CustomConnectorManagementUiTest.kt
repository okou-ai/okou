package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.chat.assertTextColor
import ai.okou.android.connectors.ConnectorTarget as Target
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private const val MGMT_OWNER_HTTP_ID = "88888888-8888-4888-8888-888888888881"
private const val MGMT_OWNER_MCP_ID = "88888888-8888-4888-8888-888888888882"
private const val MGMT_OWNER_ACCOUNT_ID = "99999999-9999-4999-8999-999999999991"
private const val UI_CUSTOM_HTTP_ID = "66666666-6666-4666-8666-666666666661"
private const val UI_CUSTOM_MCP_ID = "66666666-6666-4666-8666-666666666662"
private const val UI_CUSTOM_FEISHU_ID = "66666666-6666-4666-8666-666666666663"
private const val UI_CUSTOM_HTTP_ACCOUNT = "77777777-7777-4777-8777-777777777771"
private const val UI_CUSTOM_FEISHU_ACCOUNT = "77777777-7777-4777-8777-777777777772"
private const val EDITOR_OTHER_ID = "91111111-1111-4111-8111-111111111112"

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class CustomConnectorManagementUiTest : ActivityComposeFixture() {
    private fun chooseField(field: String, value: String) =
        compose.selectPopupOption("custom-connector-$field", value, scroll = true)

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
    fun connectorDeletionKeepsTheReviewedNameUntilRenameOrLossOfOwnership() {
        compose.withConnectorHub(configure = ::seedOwnerPairFixture) { fixture, model ->
            val target = Target.Custom(MGMT_OWNER_HTTP_ID)
            fun refresh(name: String, owner: Boolean) {
                fixture.updateCustomConnector(MGMT_OWNER_HTTP_ID) {
                    it.copy(displayName = name, accessMode = "editor", accessOwner = owner)
                }
                compose.runOnIdle {
                    model.invalidateRealtime(
                        setOf(target),
                        accountAccessChanged = false,
                        resync = false,
                    )
                }
                waitIdle {
                    val ui = model.uiState.value
                    val current = ui.detail.data?.customDefinition
                    current?.displayName == name &&
                        current.access ==
                            CustomConnectorAccess(CustomConnectorAccessMode.Editor, owner) &&
                        ui.detail.startedAt == null &&
                        ui.customConnectors.startedAt == null
                }
            }
            fun openDelete(name: String) {
                openMoreMenu()
                compose.popupItem("Delete").performClick()
                compose.waitText("Delete $name?")
            }
            openCustomRow(MGMT_OWNER_HTTP_ID)
            compose.waitText("Workspace · Can view")
            openDelete("Billing API")
            refresh("Billing API", owner = true)
            text("Delete").assertIsEnabled()
            refresh("Payroll API", owner = true)
            assertMissing("Delete", "Delete Payroll API?")
            openDelete("Payroll API")
            refresh("Payroll API", owner = false)
            assertMissing("Delete")
            refresh("Payroll API", owner = true)
            assertMissing("Delete")
            assertTrue(fixture.customDeleteRequests.isEmpty())
            openDelete("Payroll API")
            text("Delete").performClick()
            waitGone(hasText("Delete Payroll API?"))
            assertEquals(listOf(MGMT_OWNER_HTTP_ID), fixture.customDeleteRequests.toList())
        }
    }

    @Test
    fun equallyNamedConnectedServicesFollowTheRefreshedOverviewOrder() =
        compose.withConnectorHub({ fixture ->
            fixture.addCustomConnector(
                FixtureCustomConnector(MGMT_OWNER_HTTP_ID, "_one", "Billing"),
            )
            fixture.addCustomConnector(FixtureCustomConnector(UI_CUSTOM_HTTP_ID, "_two", "Billing"))
            fixture.addCustomAccount(MGMT_OWNER_ACCOUNT_ID, MGMT_OWNER_HTTP_ID)
            fixture.addCustomAccount(UI_CUSTOM_HTTP_ACCOUNT, UI_CUSTOM_HTTP_ID)
        }) { fixture, model ->
            val first = Target.Custom(MGMT_OWNER_HTTP_ID)
            val second = Target.Custom(UI_CUSTOM_HTTP_ID)
            compose.waitTag(second.rowKey)
            assertTrue(tag(first.rowKey).bounds().top < tag(second.rowKey).bounds().top)

            fixture.removeAccount(MGMT_OWNER_ACCOUNT_ID)
            fixture.addCustomAccount(MGMT_OWNER_ACCOUNT_ID, MGMT_OWNER_HTTP_ID)
            compose.runOnIdle {
                model.invalidateRealtime(setOf(first), accountAccessChanged = false, resync = false)
            }
            waitIdle {
                model.uiState.value.connected.data?.keys?.filterIsInstance<Target.Custom>() ==
                    listOf(second, first)
            }
            assertTrue(tag(second.rowKey).bounds().top < tag(first.rowKey).bounds().top)
            openCustomRow(UI_CUSTOM_HTTP_ID)
            waitIdle { model.uiState.value.target == second }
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
            val accounts = CountDownLatch(1)
            releaseLatches(accounts) {
                fixture.accountsReplyGate = accounts
                openCustomRow(EDITOR_OTHER_ID)
                compose.waitTag("connector-detail")
                // The directory knows the service is empty before it can authorize an edit.
                val connect = hasText("Connect")
                compose.awaitNode(connect).assertIsNotEnabled()
                fixture.customOAuthStartError = 502 to "MCP_OAUTH_PROVIDER_UNAVAILABLE"
                accounts
                    .signalAndAwait { compose.awaitNode(connect and isEnabled()) }
                    .clickAndExpect { compose.waitTag("connector-sheet") }
            }
            val continueButton = authorizationAction("Continue to provider")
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

    private fun clickTag(name: String, scroll: Boolean = false) {
        val target = tag(name)
        if (scroll) target.performScrollTo()
        target.performClick()
    }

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
