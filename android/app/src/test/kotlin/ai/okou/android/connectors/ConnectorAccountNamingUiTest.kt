package ai.okou.android.connectors

import ai.okou.android.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.*
import java.util.concurrent.CountDownLatch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private const val NAMING_UI_CUSTOM_ID = "66666666-6666-4666-8666-666666666661"
private const val NAMING_UI_SHEET_TAG = "connector-sheet"
private const val NAMING_UI_INPUT_TAG = "connector-input"
private const val NAMING_UI_PRESETS_TAG = "connector-name-presets"
private const val NAMING_UI_NET_FAIL = "Couldn’t reach Okou. Check your connection and try again."
private const val POLICY_ERROR = "Couldn’t save the access policy change."
private const val POLICY_UNCONFIRMED = "Couldn’t confirm the access policy change."

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorAccountNamingUiTest : ActivityComposeFixture() {

    private val onSheet = inTag(NAMING_UI_SHEET_TAG)

    @Test
    fun builtinAddTransitionsInPlaceToNamingShowsIdentityPresetsAndSaves() =
        compose.withConnectorHub { fixture, _ ->
            connectGmail(fixture)
            assertDisplayed(
                tag(NAMING_UI_SHEET_TAG),
                sheetText("Name your Gmail account"),
                sheetText("gmail@example.com"),
                sheetText("Optional. You can rename it anytime."),
                tag(NAMING_UI_PRESETS_TAG),
            )
            assertMissing("Enter an account name.")
            val save = sheetButton("Save").assertIsNotEnabled()
            sheetButton("Skip").assertIsEnabled()
            val expectedPresets =
                listOf(
                    "primary" to "Primary",
                    "secondary" to "Secondary",
                    "personal" to "Personal",
                    "work" to "Work",
                    "customer" to "Customer",
                    "company" to "Company",
                )
            for ((key, label) in expectedPresets) {
                presetChip(key).assertIsDisplayed().assertTextContains(label).assertIsNotSelected()
            }
            val input = namingInput()
            val workChip = presetChip("work")
            workChip.performClick().assertIsSelected()
            input.assertTextContains("Work")
            save.assertIsEnabled()
            // Tapping the active preset clears the field and disables Save without an error.
            workChip.performClick().assertIsNotSelected()
            save.assertIsNotEnabled()
            assertMissing("Enter an account name.")
            presetChip("personal").performClick()
            save.assertEnabledAndClick()
            assertSavedName(fixture, "Personal")
        }

    @Test
    fun customAddWithoutIdentityOmitsIdentityAndSavesCustomName() =
        compose.withConnectorHub(configure = ::seedUnnamedCustomConnector) { fixture, _ ->
            connectCustomToNaming()
            assertDisplayed(
                sheetText("Name your Billing API account"),
                sheetText("Optional. You can rename it anytime."),
            )
            assertMissing(sheetText("gmail@example.com"))
            val save = sheetButton("Save").assertIsNotEnabled()
            namingInput().performTextReplacement("  Production  ")
            save.assertEnabledAndClick()
            assertSavedName(fixture, "Production")
        }

    @Test
    fun skipAndEscapeDismissNamingWithoutRequestsAndReturnFocusToNewAccount() =
        compose.withKeyboardInput {
            compose.withConnectorHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
                connectGmail(fixture)
                sheetButton("Skip").performClick()
                compose.waitGoneTag(NAMING_UI_SHEET_TAG)
                assertEquals(0, fixture.renameRequests.get())
                tag("connector-account-$CONNECTOR_GMAIL_ACCOUNT").assertDisplayedAndFocused()
                val customAccountId = openSecondCustomNaming(model)
                namingInput().assertIsFocused().press(Key.Escape)
                compose.waitGoneTag(NAMING_UI_SHEET_TAG)
                assertEquals(0, fixture.renameRequests.get())
                tag("connector-account-$customAccountId").assertDisplayedAndFocused()
            }
        }

    @Test
    fun reauthorizationDeduplicatedAddAndManualRenameDoNotShowNamingPromptOrPresets() =
        compose.withKeyboardInput {
            compose.withConnectorHub { fixture, _ ->
                // Manual Account -> Rename stays free of preset chips and optional Skip framing.
                openConnectorRow("connector-$CONNECTOR_CALENDAR")
                waitAndClick("工作日历")
                waitAndClick("Rename")
                compose.waitText("Rename account")
                assertNoNamingPrompt()
                text("Cancel").performClick()
                // Reauthorizing an existing account returns to the Account sheet, never naming.
                dismissAccountSheet()
                tag("connector-account-$CONNECTOR_CALENDAR_SECONDARY").performClick()
                waitAndClick("Update permissions")
                waitAndClick("Continue to provider")
                compose.waitText("Check authorization")
                fixture.reauthorizeCalendar()
                text("Check authorization").performClick()
                compose.waitText("Rename")
                assertNoNamingPrompt()
                // Deduplicated OAuth hitting an already-named account skips naming cleanly.
                dismissAccountSheet()
                clickBack()
                connectGmail(fixture, displayName = "Saved Inbox")
                assertSavedName(fixture, "Saved Inbox", expectedRequests = 0)
                assertMissing("Name your Gmail account")
            }
        }

    @Test
    fun lengthValidationAndSaveFailureRetainDraftAndSupportRetry() =
        compose.withConnectorHub { fixture, _ ->
            connectGmail(fixture)
            val input = namingInput()
            val save = sheetButton("Save")
            input.performTextReplacement("x".repeat(256))
            save.assertIsNotEnabled()
            sheetText("The account name exceeds the character limit of 255.").assertIsDisplayed()
            input.performTextReplacement("")
            save.assertIsNotEnabled()
            assertMissing(
                "The account name exceeds the character limit of 255.",
                "Enter an account name.",
            )
            val workChip = presetChip("work")
            workChip.performClick().assertIsSelected()
            save.assertIsEnabled()
            fixture.rejectConnection = true
            save.performClick()
            compose.waitText(NAMING_UI_NET_FAIL)
            compose.onAllNodes(hasText(NAMING_UI_NET_FAIL)).assertCountEquals(1)
            workChip.assertIsSelected()
            input.assertTextContains("Work")
            save.assertIsEnabled()
            fixture.rejectConnection = false
            save.performClick()
            assertSavedName(fixture, "Work")
        }

    @Test
    fun concurrentRemoteRenameClosesPristinePromptAndPreservesDirtyDraft() =
        compose.withConnectorHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
            // Pristine prompt auto-closes silently when another client names the account.
            connectGmail(fixture)
            fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox")
            compose.pauseAndResume(model)
            assertSavedName(fixture, "Remote Inbox", expectedRequests = 0)
            // Dirty prompt preserves user input and updates the Save comparison baseline.
            val customAccountId = openSecondCustomNaming(model)
            val input = namingInput()
            val save = sheetButton("Save")
            presetChip("work").performClick()
            save.assertIsEnabled()
            fixture.setAccountName(customAccountId, "Remote Billing")
            compose.pauseAndResume(model)
            waitAccountDisplayName(model, "Remote Billing")
            sheetText("Name your Billing API account").assertIsDisplayed()
            input.assertTextContains("Work")
            save.assertIsEnabled()
            // Matching the confirmed remote name disables Save; changing it re-enables Save.
            input.performTextReplacement("Remote Billing")
            save.assertIsNotEnabled()
            input.performTextReplacement("Team Billing")
            save.assertEnabledAndClick()
            assertSavedName(fixture, "Team Billing")
        }

    @Test
    fun remoteNameDuringSaveKeepsEditedNamingSheetOpenUntilReturnedToConfirmed() {
        val releaseRename = CountDownLatch(1)
        releaseLatches(releaseRename) {
            compose.withConnectorHub(
                configure = {
                    it.rejectRename = true
                    it.renameReplyGate = releaseRename
                },
            ) { fixture, model ->
                connectGmail(fixture)
                val input = namingInput()
                val save = sheetButton("Save")
                presetChip("work").performClick()
                save.assertEnabledAndClick()
                compose.waitUntil(10_000) { fixture.renameRequests.get() == 1 }
                sheetButton("Saving…").assertIsNotEnabled()

                // A remote rename arriving while Save is in flight must not overwrite or dismiss.
                fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox")
                compose.pauseAndResume(model)
                waitAccountDisplayName(model, "Remote Inbox")
                sheetText("Name your Gmail account").assertIsDisplayed()
                input.assertTextContains("Work")

                // After Save fails, the edited draft remains open and survives unrelated updates.
                releaseRename.countDown()
                compose.waitText("Couldn’t save. Your changes are kept.")
                input.assertTextContains("Work")
                save.assertIsEnabled()

                fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox 2")
                compose.pauseAndResume(model)
                waitAccountDisplayName(model, "Remote Inbox 2")
                sheetText("Name your Gmail account").assertIsDisplayed()
                input.assertTextContains("Work")
                save.assertIsEnabled()

                // Whitespace around the confirmed name disables Save but does not restore adoption.
                input.performTextReplacement("  Remote Inbox 2  ")
                save.assertIsNotEnabled()
                fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox 3")
                compose.pauseAndResume(model)
                waitAccountDisplayName(model, "Remote Inbox 3")
                sheetText("Name your Gmail account").assertIsDisplayed()
                input.assertTextContains("  Remote Inbox 2  ")
                save.assertIsEnabled()

                // Returning to the exact confirmed name restores pristine remote dismissal.
                input.performTextReplacement("Remote Inbox 3")
                save.assertIsNotEnabled()
                fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox 4")
                compose.pauseAndResume(model)
                assertSavedName(fixture, "Remote Inbox 4")
            }
        }
    }

    @Test
    fun composingTextOnNamingSheetSurvivesRemoteReadbackUntilCommitted() {
        val ime = TestImeController()
        compose.withConnectorHub(
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { fixture, model ->
            connectGmail(fixture)
            val input = namingInput().performTouchInput { click() }.assertIsFocused()
            val save = sheetButton("Save")
            compose.waitUntil(5_000) { ime.connection != null }

            // Active IME composition from an untouched field must prevent remote auto-dismissal.
            ime.runConnection { setComposingText("Wo", 1) }
            input.assertTextContains("Wo")
            fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox")
            compose.pauseAndResume(model)
            waitAccountDisplayName(model, "Remote Inbox")
            sheetText("Name your Gmail account").assertIsDisplayed()
            input.assertTextContains("Wo")
            save.assertIsEnabled()

            // Active composition matching the confirmed name still blocks remote dismissal.
            ime.runConnection { setComposingText("Remote Inbox", 1) }
            input.assertTextContains("Remote Inbox")
            save.assertIsNotEnabled()
            fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox 2")
            compose.pauseAndResume(model)
            waitAccountDisplayName(model, "Remote Inbox 2")
            sheetText("Name your Gmail account").assertIsDisplayed()
            input.assertTextContains("Remote Inbox")
            save.assertIsEnabled()

            // Committing the latest confirmed name restores pristine remote dismissal.
            ime.runConnection { setComposingText("Remote Inbox 2", 1) && finishComposingText() }
            input.assertTextContains("Remote Inbox 2")
            save.assertIsNotEnabled()
            fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox 3")
            compose.pauseAndResume(model)
            assertSavedName(fixture, "Remote Inbox 3", expectedRequests = 0)
        }
    }

    @Test
    fun concurrentRemoteDeletionOnRefreshAndNotFoundClosesPromptCleanly() =
        compose.withConnectorHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
            // Remote deletion detected on refresh closes naming without an unavailable error modal.
            connectGmail(fixture)
            fixture.removeAccount(CONNECTOR_GMAIL_ACCOUNT)
            compose.pauseAndResume(model)
            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Connect")
            assertMissing("This account is no longer available.")

            // Remote deletion returning HTTP 404 on Save closes naming with no leaked error banner.
            val customAccountId = openSecondCustomNaming(model)
            presetChip("work").performClick()
            fixture.removeAccount(customAccountId)
            sheetButton("Save").performClick()
            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Connect")
            assertMissing(
                "This account is no longer available.",
                "Couldn’t complete this action. Check the account and try again.",
            )
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun stateRestorationRetainsNamingDraftAndSelectedPreset() {
        val restoration = StateRestorationTester(compose)
        compose.withConnectorHub(restoration = restoration) { fixture, _ ->
            connectGmail(fixture)
            presetChip("customer").performClick().assertIsSelected()
            restoreWithAccountsGate(restoration, fixture) {
                compose.waitText("Name your Gmail account")
                sheetText("gmail@example.com").assertIsDisplayed()
                presetChip("customer").assertIsSelected()
                namingInput().assertTextContains("Customer")
                sheetButton("Save").assertIsNotEnabled()
            }
            val save = hasText("Save") and hasClickAction() and onSheet
            waitAny(save and isEnabled())
            node(save).performClick()
            assertSavedName(fixture, "Customer")
        }
    }

    @Test
    fun stateRestorationPreservesRemoteRenameBaselineAcrossClearedDraft() {
        val restoration = StateRestorationTester(compose)
        compose.withConnectorHub(restoration = restoration) { fixture, model ->
            connectGmail(fixture)
            presetChip("customer").performClick()
            sheetButton("Save").assertIsEnabled()
            fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox")
            compose.pauseAndResume(model)
            waitAccountDisplayName(model, "Remote Inbox")
            namingInput().performTextReplacement("")
            sheetButton("Save").assertIsNotEnabled()
            restoreWithAccountsGate(restoration, fixture) {
                compose.waitText("Name your Gmail account")
                sheetText("gmail@example.com").assertIsDisplayed()
                sheetButton("Save").assertIsNotEnabled()
            }
            waitAccountDisplayName(model, "Remote Inbox")
            assertDisplayed(sheetText("Name your Gmail account"), sheetText("gmail@example.com"))
            namingInput().performTextReplacement("Remote Inbox")
            sheetButton("Save").assertIsNotEnabled()
            namingInput().performTextReplacement("Team Inbox")
            sheetButton("Save").assertEnabledAndClick()
            assertSavedName(fixture, "Team Inbox")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun narrowScreenAtDoubleFontScaleKeepsNamingPromptAndPinnedActionsReachable() =
        assertCompactNamingFlow(presetKey = "primary", expectedName = "Primary", fontScale = 2f) {
            presetChip("company").scrollAndAssertDisplayed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h440dp")
    fun compactHeightWindowKeepsNamingSheetScrollableWithPinnedActions() =
        assertCompactNamingFlow(presetKey = "work", expectedName = "Work")

    @Test
    fun serverConfirmedExpiryOverridesDeviceClock() {
        val expiresAt = Clock.System.now() + 1.hours
        val policy = ConnectorMemberPolicy(allowed = true, enabled = false, expiresAt = expiresAt)
        compose.setOkouContent {
            ConnectorAccountPolicyRow("Access policy", policy, enabled = true, update = {})
        }
        policyNode("Access expired").assertIsDisplayed().assertEnabledAndClick()
        val choices =
            listOf("Allow for 1 hour", "Allow for 24 hours", "Allow for 7 days", "Allow always")
        val positions = choices.map { text(it).bounds().top }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
    }

    @Test
    fun accountPanelShowsOptimisticTimedPolicyAndRollsBackWithPanelSnackbarOnFailure() =
        withCalendarAccount { fixture, _ ->
            policyNode("Allow always").assertIsDisplayed()
            val renameBounds = text("Rename").bounds()
            val disconnectBounds = text("Disconnect account").bounds()
            fixture.rejectPolicyWrite = 400
            withPolicyGate(fixture) {
                policyNode("Allow always").performClick()
                node(hasText("Allow always") and inTag("workspace_popup")).assertIsSelected()
                text("Allow for 1 hour").performClick()
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                policyNode("Allowed · 1 hour remaining").assertDisplayedAndEnabled()
                assertMissing("Submitting…")
                text("Rename").assertIsEnabled()
                text("Disconnect account").assertIsEnabled()
                assertRenameDisconnectBoundsUnchanged(renameBounds, disconnectBounds)
            }
            waitPopupText(POLICY_ERROR)
            policyNode("Allow always").assertDisplayedAndEnabled()
            assertRenameDisconnectBoundsUnchanged(renameBounds, disconnectBounds)
            // Closing the account panel while the Snackbar is displayed must not replay it on
            // detail.
            dismissSheet()
            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            assertMissing(POLICY_ERROR)
        }

    @Test
    fun closingAccountPanelBeforeFailureShowsSnackbarOnServiceDetail() =
        withCalendarAccount { fixture, _ ->
            fixture.losePolicyReply = true
            withPolicyGate(fixture) {
                selectPolicy("Allow always", "Deny")
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                policyNode("Deny").assertIsDisplayed()
                dismissSheet()
                compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            }

            compose.awaitNode(hasText(POLICY_UNCONFIRMED)).assertIsDisplayed()
            text("工作日历").performClick()
            waitAny(policyRow("Deny"))
            policyNode("Deny").assertIsDisplayed()
            // Opening the account panel after the detail Snackbar appeared must not replay it.
            assertMissing(policyNode("Allow always"), text(POLICY_UNCONFIRMED))
        }

    @Test
    fun policyFailureStaysAheadOfLaterRefreshErrorAndClearsOnNextSelection() =
        withCalendarAccount(allowSessionFailures = true) { fixture, model ->
            val refreshError = "Couldn’t refresh. Showing the last loaded connectors."
            fixture.rejectPolicyWrite = 400
            selectPolicy("Allow always", "Deny")
            waitPopupText(POLICY_ERROR)
            // A later warm refresh failure must queue behind the active policy failure, not preempt
            // or drop it.
            fixture.accountRetryAfterSeconds = 0
            fixture.failAccountReads = true
            compose.pauseAndResume(model)
            waitIdle { model.uiState.value.accounts.failureRound != null }
            text(POLICY_ERROR).assertIsDisplayed()
            assertMissing(refreshError)
            // Starting a new selection on the same account clears its stale policy failure and
            // advances the queued refresh notice.
            fixture.rejectPolicyWrite = null
            withPolicyGate(fixture) {
                selectPolicy("Allow always", "Allow for 1 hour")
                waitGone(hasText(POLICY_ERROR))
                waitPopupText(refreshError)
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun compactConnectorsDirectoryRevealsOffscreenRowAfterViewportShrink() =
        compose.withKeyboardInput {
            val targetTag = "connector-communication-collaboration-2"
            var viewportHeight by mutableStateOf(800.dp)
            withDirectory(height = { viewportHeight }) { _, _ ->
                compose.waitText("Google Calendar")
                tag("chat_search_query").performTextInput("Service")
                compose.waitText("Service 0–0")
                tag("connector-directory").performScrollToKey(targetTag)
                val row = focusAndOpenRow(targetTag)
                compose.runOnIdle { viewportHeight = 280.dp }
                clickBack()
                row.assertDisplayedAndFocused()
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun connectedDirectoryFallsBackToNearestVisibleConnectorWhenOpeningRowDisappears() =
        compose.withKeyboardInput {
            withDirectory { fixture, model ->
                compose.waitText("Google Calendar")
                compose.selectPopupOption("connector_filter", "Connected only")
                focusAndOpenRow("connector-slack")
                waitIdle { model.uiState.value.connected.startedAt == null }
                fixture.removeAccount(CONNECTOR_SLACK_ACCOUNT)
                compose.runOnIdle { model.resume() }
                clickBack()
                compose.waitGoneTag("connector-slack")
                tag("connector-$CONNECTOR_CALENDAR").assertDisplayedAndFocused()
            }
        }

    private fun presetChip(key: String) = tag("connector-name-preset-$key")

    private fun waitAndClick(label: String, scroll: Boolean = false) {
        val target = compose.awaitNode(hasText(label))
        if (scroll) target.performScrollTo()
        target.performClick()
    }

    private fun waitPopupText(message: String) =
        waitAny(hasText(message) and hasAnyAncestor(isPopup()))

    private fun assertNoNamingPrompt() = assertMissing(tag(NAMING_UI_PRESETS_TAG), text("Skip"))

    private fun assertSavedName(
        fixture: ConnectorApiFixture,
        expectedName: String,
        expectedRequests: Int = 1,
    ) {
        compose.waitGoneTag(NAMING_UI_SHEET_TAG)
        compose.waitText(expectedName)
        assertEquals(expectedRequests, fixture.renameRequests.get())
    }

    private fun assertRenameDisconnectBoundsUnchanged(
        renameBounds: DpRect,
        disconnectBounds: DpRect,
    ) {
        assertEquals(renameBounds, text("Rename").bounds())
        assertEquals(disconnectBounds, text("Disconnect account").bounds())
    }

    private fun focusAndOpenRow(rowTag: String): SemanticsNodeInteraction {
        val row = tag(rowTag).assertIsDisplayed()
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        compose.waitTag("connector-detail")
        return row
    }

    private fun openSecondCustomNaming(model: ConnectorModel): String {
        clickBack()
        connectCustomToNaming()
        return checkNotNull(compose.runOnIdle { model.uiState.value.accounts.data?.single()?.id })
    }

    private fun assertCompactNamingFlow(
        presetKey: String,
        expectedName: String,
        fontScale: Float? = null,
        verifyExtra: () -> Unit = {},
    ) =
        compose.withConnectorHub(fontScale = fontScale) { fixture, _ ->
            connectGmail(fixture)
            sheetText("Name your Gmail account").assertIsDisplayed()
            sheetButton("Skip").assertDisplayedAndEnabled()
            sheetButton("Save").assertIsDisplayed().assertIsNotEnabled()
            verifyExtra()
            presetChip(presetKey).scrollAndAssertDisplayed().performClick()
            sheetButton("Save").assertEnabledAndClick()
            assertSavedName(fixture, expectedName)
        }

    private fun restoreWithAccountsGate(
        restoration: StateRestorationTester,
        fixture: ConnectorApiFixture,
        whileGated: () -> Unit,
    ) =
        withAccountsGate(fixture) {
            restoration.emulateSavedInstanceStateRestore()
            whileGated()
        }

    private fun seedUnnamedCustomConnector(fixture: ConnectorApiFixture) {
        fixture.defaultCustomAccountDisplayName = false
        fixture.addCustomConnector(
            FixtureCustomConnector(
                id = NAMING_UI_CUSTOM_ID,
                slug = "_billing_api",
                displayName = "Billing API",
                kind = "http",
                prefixTemplates = listOf("https://billing.internal/v1"),
                authMode = "manual",
                fields = listOf(FixtureCustomField("api_key", "API Key")),
            ),
        )
    }

    private fun openConnectorRow(rowKey: String) {
        compose.waitText("Google Calendar")
        tag("connector-directory").performScrollToKey(rowKey)
        compose.awaitNode(hasTestTag(rowKey)).performClick()
    }

    private fun dismissAccountSheet() {
        sheetButton("Rename").focus(assertSuccess = false).press(Key.Escape)
        compose.waitGoneTag(NAMING_UI_SHEET_TAG)
    }

    private fun connectGmail(fixture: ConnectorApiFixture, displayName: String? = null) {
        openConnectorRow("connector-gmail")
        waitAndClick("Connect", scroll = true)
        waitAndClick("Continue to provider")
        compose.waitText("Check authorization")
        fixture.authorizeGmail(displayName = displayName)
        text("Check authorization").performClick()
        if (displayName == null) compose.waitText("Name your Gmail account")
    }

    private fun connectCustomToNaming() {
        openConnectorRow(ConnectorTarget.Custom(NAMING_UI_CUSTOM_ID).rowKey)
        waitAndClick("Connect", scroll = true)
        val input = hasTestTag(NAMING_UI_INPUT_TAG) and hasSetTextAction()
        awaitAnyMatch(input).performTextReplacement("secret-key")
        node(
                hasText("Connect account") and
                    hasClickAction() and
                    inTag("connector-authorization-actions"),
            )
            .assertEnabledAndClick()
        compose.waitText("Name your Billing API account")
    }

    private fun namingInput() = node(hasTestTag(NAMING_UI_INPUT_TAG) and onSheet)

    private fun sheetText(label: String) = node(hasText(label) and onSheet)

    private fun sheetButton(label: String) = node(hasText(label) and hasClickAction() and onSheet)

    private fun waitAccountDisplayName(model: ConnectorModel, expected: String) = waitIdle {
        model.uiState.value.accounts.data?.singleOrNull()?.displayName == expected
    }

    private fun policyRow(summary: String) = hasText("Access policy") and hasText(summary)

    private fun policyNode(summary: String) = node(policyRow(summary))

    private fun selectPolicy(currentSummary: String, choice: String) {
        policyNode(currentSummary).performClick()
        text(choice).performClick()
    }

    private fun withPolicyGate(fixture: ConnectorApiFixture, block: () -> Unit) {
        val gate = CountDownLatch(1)
        fixture.policyWriteReplyGate = gate
        releaseLatches(gate, block = block)
    }

    private fun dismissSheet() {
        node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and !hasAnyAncestor(isPopup()))
            .performSemanticsAction(SemanticsActions.Dismiss)
    }

    private fun withCalendarAccount(
        allowSessionFailures: Boolean = false,
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        compose.withConnectorHub(allowSessionFailures = allowSessionFailures) { fixture, model ->
            compose.waitText("Google Calendar")
            tag("connector-$CONNECTOR_CALENDAR").performClick()
            compose.waitText("Permission update required")
            text("工作日历").performClick()
            exercise(fixture, model)
        }

    private fun withDirectory(
        height: () -> Dp = { 800.dp },
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        compose.withConnectorHub(
            container = { content -> Box(Modifier.width(412.dp).height(height())) { content() } },
            exercise = exercise,
        )
}
