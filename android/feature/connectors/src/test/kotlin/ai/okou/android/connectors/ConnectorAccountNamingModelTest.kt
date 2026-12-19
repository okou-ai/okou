package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.RenameFieldError
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.TextRange
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NAMING_CUSTOM_HTTP_ID = "77777777-7777-4777-8777-777777777771"
private const val NAMING_CUSTOM_MCP_ID = "77777777-7777-4777-8777-777777777772"

internal class ConnectorAccountNamingModelTest : ConnectorModelTestFixture() {
    @Test
    fun namingFormDisablesSaveWhenEmptyAndNeverShowsRequiredError() {
        val empty =
            connectorAccountNamingForm(
                input = "",
                confirmedDisplayName = null,
                enabled = true,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
            )
        assertEquals("", empty.name)
        assertNull(empty.error)
        assertFalse(empty.canSave)

        val blank =
            connectorAccountNamingForm(
                input = "   ",
                confirmedDisplayName = null,
                enabled = true,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
            )
        assertEquals("", blank.name)
        assertNull(blank.error)
        assertFalse(blank.canSave)

        val valid =
            connectorAccountNamingForm(
                input = "  Work  ",
                confirmedDisplayName = null,
                enabled = true,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
            )
        assertEquals("Work", valid.name)
        assertNull(valid.error)
        assertTrue(valid.canSave)

        val atLimit =
            connectorAccountNamingForm(
                input = "a".repeat(CONNECTOR_ACCOUNT_NAME_LIMIT),
                confirmedDisplayName = null,
                enabled = true,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
            )
        assertNull(atLimit.error)
        assertTrue(atLimit.canSave)

        val overLimit =
            connectorAccountNamingForm(
                input = "a".repeat(CONNECTOR_ACCOUNT_NAME_LIMIT + 1),
                confirmedDisplayName = null,
                enabled = true,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
            )
        assertEquals(RenameFieldError.TooLong, overLimit.error)
        assertFalse(overLimit.canSave)

        val sameAsRemote =
            connectorAccountNamingForm(
                input = "  Work  ",
                confirmedDisplayName = "Work",
                enabled = true,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
            )
        assertNull(sameAsRemote.error)
        assertFalse(sameAsRemote.canSave)

        val clearedAfterRemote =
            connectorAccountNamingForm(
                input = "   ",
                confirmedDisplayName = "Work",
                enabled = true,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
            )
        assertNull(clearedAfterRemote.error)
        assertFalse(clearedAfterRemote.canSave)

        val disabled =
            connectorAccountNamingForm(
                input = "Work",
                confirmedDisplayName = null,
                enabled = false,
                maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
            )
        assertNull(disabled.error)
        assertFalse(disabled.canSave)
    }

    @Test
    fun applyPresetFillsAndTogglesOffWhileKeepingCursorAtEnd() {
        val editor =
            ConnectorRenameEditor(
                target = ConnectorTarget.Builtin("gmail"),
                accountId = CONNECTOR_GMAIL_ACCOUNT,
                initialName = "",
                postConnect = true,
            )
        assertTrue(editor.isPristine)

        editor.applyPreset("Work")
        assertEquals("Work", editor.draft.input.text.toString())
        assertEquals(TextRange(4), editor.focusedSelection)
        assertFalse(editor.isPristine)

        editor.applyPreset("Personal")
        assertEquals("Personal", editor.draft.input.text.toString())
        assertEquals(TextRange(8), editor.focusedSelection)

        editor.applyPreset("Personal")
        assertEquals("", editor.draft.input.text.toString())
        assertEquals(TextRange(0), editor.focusedSelection)
        assertTrue(editor.isPristine)

        editor.draft.input.setTextAndPlaceCursorAtEnd("  Work  ")
        editor.applyPreset("Work")
        assertEquals("", editor.draft.input.text.toString())
        assertEquals(TextRange(0), editor.focusedSelection)
    }

    @Test
    fun builtinAddEmitsAddedAccountAndAllowsNamingEqualToIdentity() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.authorizeGmail()
            model.checkAuthorization()
            val confirmed = model.awaitAuthorized()
            assertTrue(confirmed.action?.addedAccount == true)
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, confirmed.action?.target?.connectionId)

            model.dismissAction()
            assertTrue(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            val editor = checkNotNull(model.renameEditor)
            assertTrue(editor.postConnect)
            assertEquals("", editor.draft.input.text.toString())

            // Naming an unnamed account to its own identity still writes displayName.
            model.submitRename(editor, "gmail@example.com")
            val renamed = model.await { it.action?.result == ConnectorResult.Renamed }
            assertEquals(1, fixture.renameRequests.get())
            assertEquals(
                "gmail@example.com",
                renamed.account("gmail", CONNECTOR_GMAIL_ACCOUNT).displayName,
            )
        }

    @Test
    fun reauthorizationAndDeduplicatedNamedAccountsSkipPostConnectNaming() {
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.startBrowserAuth(accountId = CONNECTOR_CALENDAR_SECONDARY, open = true)
            fixture.reauthorizeCalendar()
            model.checkAuthorization()
            val reauthorized = model.awaitAuthorized()
            assertFalse(reauthorized.action?.addedAccount == true)
        }

        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.authorizeGmail(displayName = "Existing mailbox")
            model.checkAuthorization()
            val deduplicated = model.awaitAuthorized()
            assertTrue(deduplicated.action?.addedAccount == true)
            model.dismissAction()

            assertFalse(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            assertNull(model.renameEditor)
        }
    }

    @Test
    fun customAddEmitsAddedAccountForUnnamedAccountsAndSkipsReconnect() =
        withCustomModel(
            configure = { fixture ->
                fixture.defaultCustomAccountDisplayName = false
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = NAMING_CUSTOM_HTTP_ID,
                        slug = "_billing_api",
                        displayName = "Billing API",
                        kind = "http",
                        prefixTemplates = listOf("https://billing.internal/v1"),
                        authMode = "manual",
                        fields = listOf(FixtureCustomField("api_key", "API Key")),
                    ),
                )
                fixture.addCustomConnector(
                    FixtureCustomConnector(
                        id = NAMING_CUSTOM_MCP_ID,
                        slug = "_auto_mcp",
                        displayName = "Auto MCP",
                        kind = "mcp",
                        endpoint = "https://mcp.internal/mcp",
                        prefixTemplates = emptyList(),
                        authMode = "automatic",
                        fields = emptyList(),
                    ),
                )
            },
        ) { fixture, model ->
            val httpTarget = ConnectorTarget.Custom(NAMING_CUSTOM_HTTP_ID)
            model.select(httpTarget)
            model.await {
                it.target == httpTarget && it.detail.data != null && it.accounts.data != null
            }

            model.openCustomAuthorization(connectionId = null, addingAccount = false)
            model.customAuthorization.submitValues(mapOf("api_key" to "secret-1"))
            val addedHttp = model.awaitAuthorized()
            assertTrue(addedHttp.action?.addedAccount == true)
            val httpAccountId = checkNotNull(addedHttp.action?.target?.connectionId)
            model.dismissAction()

            assertTrue(model.openPostConnectNaming(httpAccountId))
            val editor = checkNotNull(model.renameEditor)
            model.submitRename(editor, "Company")
            val renamed = model.await { it.action?.result == ConnectorResult.Renamed }
            assertEquals("Company", renamed.accounts.data?.single()?.displayName)
            model.closeRename(editor)
            model.dismissAction()

            // Proactive reconnect on the saved account must not mark addedAccount.
            model.openCustomAuthorization(
                connectionId = httpAccountId,
                addingAccount = false,
                proactiveReconnect = true,
            )
            model.customAuthorization.submitValues(mapOf("api_key" to "secret-2"))
            val reconnected = model.awaitAuthorized()
            assertFalse(reconnected.action?.addedAccount == true)
            model.dismissAction()

            // Automatic OAuth custom connector add emits addedAccount and opens naming.
            val mcpTarget = ConnectorTarget.Custom(NAMING_CUSTOM_MCP_ID)
            model.select(mcpTarget)
            model.await {
                it.target == mcpTarget && it.detail.data != null && it.accounts.data != null
            }
            model.openCustomAuthorization(connectionId = null, addingAccount = false)
            model.customAuthorization.startOAuth()
            val addedMcp = model.awaitAuthorized()
            assertTrue(addedMcp.action?.addedAccount == true)
            val mcpAccountId = checkNotNull(addedMcp.action?.target?.connectionId)
            model.dismissAction()

            assertTrue(model.openPostConnectNaming(mcpAccountId))
            assertNotNull(model.renameEditor)
        }

    @Test
    fun renameNotFoundEvictsAccountClosesEditorAndClearsAction() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.authorizeGmail()
            model.checkAuthorization()
            model.awaitAuthorized()
            model.dismissAction()

            assertTrue(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            val editor = checkNotNull(model.renameEditor)
            fixture.removeAccount(CONNECTOR_GMAIL_ACCOUNT)

            model.submitRename(editor, "Work")
            val afterNotFound =
                model.await {
                    model.renameEditor == null &&
                        it.action == null &&
                        it.accounts.data?.none { saved -> saved.id == CONNECTOR_GMAIL_ACCOUNT } ==
                            true
                }
            assertNull(afterNotFound.action)
            assertNull(model.renameEditor)
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun openPostConnectNamingRejectsMissingAccountOrUnavailableDetail() =
        withModel("gmail") { fixture, model ->
            assertFalse(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            assertNull(model.renameEditor)

            fixture.authorizeGmail()
            model.resume()
            model.await {
                it.accounts.data?.any { saved -> saved.id == CONNECTOR_GMAIL_ACCOUNT } == true
            }
            fixture.unavailableCatalogSlugs = setOf("gmail")
            model.resume()
            model.await { it.detail.failure == ConnectorReadFailure.Unavailable }

            assertFalse(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            assertNull(model.renameEditor)
        }

    private fun withCustomModel(
        configure: (ConnectorApiFixture) -> Unit,
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            withMainModel(main = main, configure = configure) { fixture, model ->
                model.setOpen(true)
                model.await { it.customConnectors.data != null }
                exercise(fixture, model)
            }
        }
    }
}
