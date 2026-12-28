package ai.okou.android.connectors

import ai.okou.android.*
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.TextRange
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

private const val NAMING_CUSTOM_HTTP_ID = "77777777-7777-4777-8777-777777777771"
private const val NAMING_CUSTOM_MCP_ID = "77777777-7777-4777-8777-777777777772"

internal class ConnectorAccountNamingModelTest : ConnectorModelTestFixture() {
    @Test
    fun namingFormDisablesSaveWhenEmptyAndNeverShowsRequiredError() {
        assertForm("", expectedName = "", expectedCanSave = false)
        assertForm("   ", expectedName = "", expectedCanSave = false)
        assertForm("\uFEFF", expectedName = "", expectedCanSave = false)
        assertForm("\u001C", expectedName = "\u001C", expectedCanSave = true)
        assertForm("  Work  ", expectedName = "Work", expectedCanSave = true)
        val limitName = "a".repeat(254) + "🚀"
        assertForm("\uFEFF$limitName ", expectedName = limitName, expectedCanSave = true)
        assertForm(
            limitName + "x",
            expectedError = RenameFieldError.TooLong,
            expectedCanSave = false,
        )
        assertForm("  Work  ", confirmedDisplayName = "\uFEFFWork", expectedCanSave = false)
        assertForm("   ", confirmedDisplayName = "Work", expectedCanSave = false)
        assertForm("Work", enabled = false, expectedCanSave = false)
    }

    private fun assertForm(
        input: String,
        confirmedDisplayName: String? = null,
        enabled: Boolean = true,
        expectedName: String? = null,
        expectedError: RenameFieldError? = null,
        expectedCanSave: Boolean,
    ) {
        val form = connectorAccountNamingForm(input, confirmedDisplayName, enabled)
        if (expectedName != null) assertEquals(expectedName, form.name)
        assertEquals(expectedError, form.error)
        assertEquals(expectedCanSave, form.canSave)
    }

    @Test
    fun applyPresetFillsAndTogglesOffWhileKeepingCursorAtEnd() {
        val editor = newGmailEditor()
        assertTrue(editor.draft.canAdopt())

        editor.applyPreset("Work")
        assertEquals("Work", editor.draft.input.text.toString())
        assertEquals(TextRange(4), editor.focusedSelection)
        assertFalse(editor.draft.canAdopt())

        editor.applyPreset("Personal")
        assertEquals("Personal", editor.draft.input.text.toString())
        assertEquals(TextRange(8), editor.focusedSelection)

        editor.applyPreset("Personal")
        assertEquals("", editor.draft.input.text.toString())
        assertEquals(TextRange(0), editor.focusedSelection)
        assertTrue(editor.draft.canAdopt())

        editor.draft.input.setTextAndPlaceCursorAtEnd("\uFEFF Work  ")
        editor.applyPreset("Work")
        assertEquals("", editor.draft.input.text.toString())
        assertEquals(TextRange(0), editor.focusedSelection)
    }

    @Test
    fun receiveUsesSharedDraftForReadbacksSelectionRestorationAndReadOnlyUpdates() {
        val editor =
            ConnectorRenameEditor(
                target = ConnectorTarget.Builtin("gmail"),
                accountId = CONNECTOR_GMAIL_ACCOUNT,
                initialName = "Original",
            )
        editor.draft.input.edit { selection = TextRange(2, 5) }
        editor.focusedSelection = TextRange(0)

        // Pristine readback adopts the remote name and syncs focusedSelection.
        editor.receive("Remote", readOnly = false)
        assertEquals("Remote", editor.draft.input.text.toString())
        assertEquals(TextRange(2, 5), editor.draft.input.selection)
        assertEquals(TextRange(2, 5), editor.focusedSelection)
        assertTrue(editor.draft.canAdopt())

        // Read-only readback during save updates the confirmed baseline without replacing input.
        editor.focusedSelection = TextRange(1)
        editor.receive("During save", readOnly = true)
        assertEquals("Remote", editor.draft.input.text.toString())
        assertEquals(TextRange(2, 5), editor.draft.input.selection)
        assertEquals(TextRange(1), editor.focusedSelection)
        assertFalse(editor.draft.canAdopt())

        // Whitespace edits stay dirty for readback while submitted matching stays normalized.
        editor.draft.input.edit {
            replace(0, length, "  During save  ")
            selection = TextRange(2, 6)
        }
        editor.focusedSelection = TextRange(2, 6)
        editor.submitted = "During save"
        assertTrue(editor.matchesSubmitted)
        assertFalse(editor.draft.canAdopt())
        editor.receive("Other remote", readOnly = false)
        assertEquals("  During save  ", editor.draft.input.text.toString())
        assertEquals(TextRange(2, 6), editor.draft.input.selection)
        assertEquals(TextRange(2, 6), editor.focusedSelection)
        assertTrue(editor.matchesSubmitted)

        // Returning to the latest confirmed name restores adoption and selection sync.
        editor.draft.input.setTextAndPlaceCursorAtEnd("Other remote")
        editor.focusedSelection = TextRange(1, 3)
        assertTrue(editor.draft.canAdopt())
        assertFalse(editor.matchesSubmitted)
        editor.receive("Adopted", readOnly = false)
        assertEquals("Adopted", editor.draft.input.text.toString())
        assertEquals(TextRange(7), editor.draft.input.selection)
        assertEquals(TextRange(7), editor.focusedSelection)
    }

    @Test
    fun renameRejectsUnchangedAndInvalidInputAndTrimsBeforeSending() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val id = CONNECTOR_CALENDAR_PRIMARY
            val limitName = "a".repeat(254) + "🚀"
            assertFalse(model.rename(id, "\uFEFF"))
            assertFalse(model.rename(id, "\uFEFF工作日历\u3000"))
            assertFalse(model.rename(id, limitName + "x"))

            model.openRename(id, "Account")
            val editor = checkNotNull(model.renameEditor)
            val raw = " \uFEFF$limitName\u00A0"
            editor.draft.input.setTextAndPlaceCursorAtEnd(raw)
            val form = editor.draft.form("工作日历", true, CONNECTOR_ACCOUNT_NAME_LIMIT)
            editor.applyPreset("Work")
            model.submitRename(editor, form, "Account")
            assertNull(editor.submitted)
            assertEquals("Work", editor.draft.input.text.toString())

            editor.draft.input.setTextAndPlaceCursorAtEnd(raw)
            model.submitRename(editor, form, "Account")
            val saved = model.await { it.action?.result == ConnectorResult.Renamed }
            assertEquals(limitName, saved.account(CONNECTOR_CALENDAR, id).displayName)
            assertEquals(limitName, editor.submitted)
            assertTrue(editor.matchesSubmitted)
            assertEquals(TextRange(raw.length), editor.draft.input.selection)
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun manualRenameRechecksTheLocalizedLabelAfterTheSavedNameIsCleared() {
        val id = "30000000-0000-4000-8000-000000000001"
        val target = ConnectorTarget.Custom(NAMING_CUSTOM_HTTP_ID)
        val fallback = "Cuenta"
        withCustomModel(
            configure = { fixture ->
                fixture.addCustomConnector(billingConnector(NAMING_CUSTOM_HTTP_ID))
                fixture.addCustomAccount(id, NAMING_CUSTOM_HTTP_ID, name = "Finance", email = "")
            },
        ) { fixture, model ->
            model.select(target)
            model.await { it.accounts.data?.singleOrNull()?.displayName == "Finance" }
            model.openRename(id, fallback)
            val editor = checkNotNull(model.renameEditor)
            val raw = "\uFEFFCuenta "
            editor.draft.input.setTextAndPlaceCursorAtEnd(raw)
            val form = editor.draft.form("Finance", true, CONNECTOR_ACCOUNT_NAME_LIMIT)
            assertTrue(form.canSave)

            fixture.addCustomAccount(id, NAMING_CUSTOM_HTTP_ID, name = null, email = "")
            model.invalidateExternalChange(target, id)
            model.await { it.accounts.data?.any { it.id == id && it.displayName == null } == true }
            assertSame(editor, model.renameEditor)
            model.submitRename(editor, form, fallback)
            assertNull(editor.submitted)
            assertEquals(raw, editor.draft.input.text.toString())
            assertEquals(0, fixture.renameRequests.get())

            editor.draft.input.setTextAndPlaceCursorAtEnd("Work")
            val next = editor.draft.form(fallback, true, CONNECTOR_ACCOUNT_NAME_LIMIT)
            model.submitRename(editor, next, fallback)
            model.await { it.accounts.data?.singleOrNull()?.displayName == "Work" }
            assertEquals(1, fixture.renameRequests.get())
        }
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

            editor.applyPreset("Work")
            val preset = editor.namingForm()
            editor.applyPreset("Work")
            model.submitRename(editor, preset, "Account")
            assertNull(editor.submitted)
            assertEquals("", editor.draft.input.text.toString())

            // Naming an unnamed account to its own identity still writes displayName.
            editor.draft.input.setTextAndPlaceCursorAtEnd("\uFEFFgmail@example.com ")
            model.submitRename(editor, editor.namingForm(), "Account")
            val renamed = model.await { it.action?.result == ConnectorResult.Renamed }
            assertEquals(1, fixture.renameRequests.get())
            val actual = renamed.account("gmail", CONNECTOR_GMAIL_ACCOUNT).displayName
            assertEquals("gmail@example.com", actual)
        }

    @Test
    fun reauthorizationAndDeduplicatedNamedAccountsSkipPostConnectNaming() {
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.startBrowserAuth(accountId = CONNECTOR_CALENDAR_SECONDARY, open = true)
            fixture.reauthorizeCalendar()
            model.checkAuthorization()
            assertFalse(model.awaitAuthorized().action?.addedAccount == true)
        }

        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.authorizeGmail(displayName = "Existing mailbox")
            model.checkAuthorization()
            assertTrue(model.awaitAuthorized().action?.addedAccount == true)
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
                fixture.addCustomConnector(billingConnector(NAMING_CUSTOM_HTTP_ID))
                fixture.addCustomConnector(
                    automaticMcpConnector(
                        NAMING_CUSTOM_MCP_ID,
                        "_auto_mcp",
                        "https://mcp.internal/mcp",
                    ),
                )
            },
        ) { fixture, model ->
            val httpTarget = ConnectorTarget.Custom(NAMING_CUSTOM_HTTP_ID)
            model.select(httpTarget)
            model.await {
                it.target == httpTarget && it.detail.data != null && it.accounts.data != null
            }

            model.openCustomAuthorization(connectionId = null)
            model.customAuthorization.submitValues(mapOf("api_key" to "secret-1"))
            val addedHttp = model.awaitAuthorized()
            assertTrue(addedHttp.action?.addedAccount == true)
            val httpAccountId = checkNotNull(addedHttp.action?.target?.connectionId)
            model.dismissAction()

            assertTrue(model.openPostConnectNaming(httpAccountId))
            val editor = checkNotNull(model.renameEditor)
            editor.applyPreset("Company")
            model.submitRename(editor, editor.namingForm(), "Account")
            val renamed = model.await { it.action?.result == ConnectorResult.Renamed }
            assertEquals("Company", renamed.accounts.data?.single()?.displayName)
            model.closeRename(editor)
            model.dismissAction()

            // Proactive reconnect on the saved account must not mark addedAccount.
            model.openCustomAuthorization(httpAccountId, proactiveReconnect = true)
            model.customAuthorization.submitValues(mapOf("api_key" to "secret-2"))
            assertFalse(model.awaitAuthorized().action?.addedAccount == true)
            model.dismissAction()

            // Automatic OAuth custom connector add emits addedAccount and opens naming.
            val mcpTarget = ConnectorTarget.Custom(NAMING_CUSTOM_MCP_ID)
            model.select(mcpTarget)
            model.await {
                it.target == mcpTarget && it.detail.data != null && it.accounts.data != null
            }
            model.openCustomAuthorization(connectionId = null)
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

            editor.applyPreset("Work")
            model.submitRename(editor, editor.namingForm(), "Account")
            val afterNotFound = model.await {
                model.renameEditor == null &&
                    it.action == null &&
                    it.accounts.data?.none { saved -> saved.id == CONNECTOR_GMAIL_ACCOUNT } == true
            }
            assertAllNull(afterNotFound.action, model.renameEditor)
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun openPostConnectNamingRejectsMissingAccountOrUnavailableDetail() =
        withModel("gmail") { fixture, model ->
            assertFalse(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            assertNull(model.renameEditor)

            fixture.authorizeGmail()
            model.pauseAndResume()
            model.await {
                it.accounts.data?.any { saved -> saved.id == CONNECTOR_GMAIL_ACCOUNT } == true
            }
            fixture.unavailableCatalogSlugs = setOf("gmail")
            model.pauseAndResume()
            model.await { it.detail.failure == ConnectorReadFailure.Unavailable }

            assertFalse(model.openPostConnectNaming(CONNECTOR_GMAIL_ACCOUNT))
            assertNull(model.renameEditor)
        }

    private fun ConnectorRenameEditor.namingForm() =
        connectorAccountNamingForm(draft.input.text, confirmedDisplayName = "", enabled = true)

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

internal fun newGmailEditor() =
    ConnectorRenameEditor(
        target = ConnectorTarget.Builtin("gmail"),
        accountId = CONNECTOR_GMAIL_ACCOUNT,
        initialName = "",
        postConnect = true,
    )
