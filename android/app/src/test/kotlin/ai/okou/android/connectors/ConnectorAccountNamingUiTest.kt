@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.releaseLatches
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.concurrent.CountDownLatch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val NAMING_UI_CUSTOM_ID = "66666666-6666-4666-8666-666666666661"
private const val NAMING_UI_SHEET_TAG = "connector-sheet"
private const val NAMING_UI_INPUT_TAG = "connector-input"
private const val NAMING_UI_PRESETS_TAG = "connector-name-presets"
private const val NAMING_UI_NET_FAIL = "Couldn’t reach Okou. Check your connection and try again."
private const val POLICY_ERROR = "Couldn’t confirm the access policy change."

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class ConnectorAccountNamingUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val onSheet = hasAnyAncestor(hasTestTag(NAMING_UI_SHEET_TAG))

    @Test
    fun builtinAddTransitionsInPlaceToNamingShowsIdentityPresetsAndSaves() =
        compose.withConnectorHub { fixture, _ ->
            connectGmailToNaming(fixture)

            compose.onNodeWithTag(NAMING_UI_SHEET_TAG).assertIsDisplayed()
            sheetText("Name your Gmail account").assertIsDisplayed()
            sheetText("gmail@example.com").assertIsDisplayed()
            sheetText("Optional. You can rename it anytime.").assertIsDisplayed()
            compose.onNodeWithText("Enter an account name.").assertDoesNotExist()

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
            compose.onNodeWithTag(NAMING_UI_PRESETS_TAG).assertIsDisplayed()
            for ((key, label) in expectedPresets) {
                compose
                    .onNodeWithTag("connector-name-preset-$key")
                    .assertIsDisplayed()
                    .assertTextContains(label)
                    .assertIsNotSelected()
            }

            val input = namingInput()
            val workChip = compose.onNodeWithTag("connector-name-preset-work")
            workChip.performClick()
            workChip.assertIsSelected()
            input.assertTextContains("Work")
            save.assertIsEnabled()

            // Tapping the active preset clears the field and disables Save without an error.
            workChip.performClick()
            workChip.assertIsNotSelected()
            save.assertIsNotEnabled()
            compose.onNodeWithText("Enter an account name.").assertDoesNotExist()

            compose.onNodeWithTag("connector-name-preset-personal").performClick()
            save.assertIsEnabled().performClick()

            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Personal")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun customAddWithoutIdentityOmitsIdentityAndSavesCustomName() =
        compose.withConnectorHub(configure = ::seedUnnamedCustomConnector) { fixture, _ ->
            connectCustomToNaming()

            sheetText("Name your Billing API account").assertIsDisplayed()
            sheetText("Optional. You can rename it anytime.").assertIsDisplayed()
            compose.onNode(hasText("gmail@example.com") and onSheet).assertDoesNotExist()

            val save = sheetButton("Save").assertIsNotEnabled()
            namingInput().performTextReplacement("  Production  ")
            save.assertIsEnabled().performClick()

            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Production")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun skipAndEscapeDismissNamingWithoutRequestsAndReturnFocusToNewAccount() =
        compose.withKeyboardInput {
            compose.withConnectorHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
                connectGmailToNaming(fixture)

                sheetButton("Skip").performClick()
                compose.waitGoneTag(NAMING_UI_SHEET_TAG)
                assertEquals(0, fixture.renameRequests.get())
                compose
                    .onNodeWithTag("connector-account-$CONNECTOR_GMAIL_ACCOUNT")
                    .assertIsDisplayed()
                    .assertIsFocused()

                compose.onNodeWithContentDescription("Back").performClick()
                connectCustomToNaming()
                val customAccountId =
                    checkNotNull(
                        compose.runOnIdle { model.uiState.value.accounts.data?.single()?.id },
                    )

                namingInput().assertIsFocused().performKeyInput { pressKey(Key.Escape) }
                compose.waitGoneTag(NAMING_UI_SHEET_TAG)
                assertEquals(0, fixture.renameRequests.get())
                compose
                    .onNodeWithTag("connector-account-$customAccountId")
                    .assertIsDisplayed()
                    .assertIsFocused()
            }
        }

    @Test
    fun reauthorizationDeduplicatedAddAndManualRenameDoNotShowNamingPromptOrPresets() =
        compose.withKeyboardInput {
            compose.withConnectorHub { fixture, _ ->
                // Manual Account -> Rename stays free of preset chips and optional Skip framing.
                openConnectorRow("connector-$CONNECTOR_CALENDAR")
                compose.waitText("工作日历")
                compose.onNodeWithText("工作日历").performClick()
                compose.waitText("Rename")
                compose.onNodeWithText("Rename").performClick()
                compose.waitText("Rename account")
                compose.onNodeWithTag(NAMING_UI_PRESETS_TAG).assertDoesNotExist()
                compose.onNodeWithText("Skip").assertDoesNotExist()
                compose.onNodeWithText("Cancel").performClick()

                // Reauthorizing an existing account returns to the Account sheet, never naming.
                dismissAccountSheet()
                compose
                    .onNodeWithTag("connector-account-$CONNECTOR_CALENDAR_SECONDARY")
                    .performClick()
                compose.waitText("Update permissions")
                compose.onNodeWithText("Update permissions").performClick()
                compose.waitText("Continue to provider")
                compose.onNodeWithText("Continue to provider").performClick()
                compose.waitText("Check authorization")
                fixture.reauthorizeCalendar()
                compose.onNodeWithText("Check authorization").performClick()
                compose.waitText("Rename")
                compose.onNodeWithTag(NAMING_UI_PRESETS_TAG).assertDoesNotExist()
                compose.onNodeWithText("Skip").assertDoesNotExist()

                // Deduplicated OAuth hitting an already-named account skips naming cleanly.
                dismissAccountSheet()
                compose.onNodeWithContentDescription("Back").performClick()
                openConnectorRow("connector-gmail")
                compose.waitText("Connect account")
                compose.onNodeWithText("Connect account").performScrollTo().performClick()
                compose.waitText("Continue to provider")
                compose.onNodeWithText("Continue to provider").performClick()
                compose.waitText("Check authorization")
                fixture.authorizeGmail(displayName = "Saved Inbox")
                compose.onNodeWithText("Check authorization").performClick()

                compose.waitGoneTag(NAMING_UI_SHEET_TAG)
                compose.waitText("Saved Inbox")
                compose.onNodeWithText("Name your Gmail account").assertDoesNotExist()
                assertEquals(0, fixture.renameRequests.get())
            }
        }

    @Test
    fun lengthValidationAndSaveFailureRetainDraftAndSupportRetry() =
        compose.withConnectorHub { fixture, _ ->
            connectGmailToNaming(fixture)

            val input = namingInput()
            val save = sheetButton("Save")

            input.performTextReplacement("x".repeat(256))
            save.assertIsNotEnabled()
            sheetText("The account name exceeds the character limit of 255.").assertIsDisplayed()

            input.performTextReplacement("")
            save.assertIsNotEnabled()
            compose
                .onNodeWithText("The account name exceeds the character limit of 255.")
                .assertDoesNotExist()
            compose.onNodeWithText("Enter an account name.").assertDoesNotExist()

            val workChip = compose.onNodeWithTag("connector-name-preset-work")
            workChip.performClick()
            workChip.assertIsSelected()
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
            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Work")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun concurrentRemoteRenameClosesPristinePromptAndPreservesDirtyDraft() =
        compose.withConnectorHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
            // Pristine prompt auto-closes silently when another client names the account.
            connectGmailToNaming(fixture)
            fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox")
            compose.pauseAndResume(model)
            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Remote Inbox")
            assertEquals(0, fixture.renameRequests.get())

            // Dirty prompt preserves user input and updates the Save comparison baseline.
            compose.onNodeWithContentDescription("Back").performClick()
            connectCustomToNaming()
            val customAccountId =
                checkNotNull(compose.runOnIdle { model.uiState.value.accounts.data?.single()?.id })
            val input = namingInput()
            val save = sheetButton("Save")

            compose.onNodeWithTag("connector-name-preset-work").performClick()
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
            save.assertIsEnabled().performClick()

            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Team Billing")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun concurrentRemoteDeletionOnRefreshAndNotFoundClosesPromptCleanly() =
        compose.withConnectorHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
            // Remote deletion detected on refresh closes naming without an unavailable error modal.
            connectGmailToNaming(fixture)
            fixture.removeAccount(CONNECTOR_GMAIL_ACCOUNT)
            compose.pauseAndResume(model)
            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Connect account")
            compose.onNodeWithText("This account is no longer available.").assertDoesNotExist()

            // Remote deletion returning HTTP 404 on Save closes naming with no leaked error banner.
            compose.onNodeWithContentDescription("Back").performClick()
            connectCustomToNaming()
            val customAccountId =
                checkNotNull(compose.runOnIdle { model.uiState.value.accounts.data?.single()?.id })
            compose.onNodeWithTag("connector-name-preset-work").performClick()
            fixture.removeAccount(customAccountId)
            sheetButton("Save").performClick()

            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Connect account")
            compose.onNodeWithText("This account is no longer available.").assertDoesNotExist()
            compose
                .onNodeWithText("Couldn’t complete this action. Check the account and try again.")
                .assertDoesNotExist()
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun stateRestorationRetainsNamingDraftAndSelectedPreset() {
        val restoration = StateRestorationTester(compose)
        compose.withConnectorHub(restoration = restoration) { fixture, _ ->
            connectGmailToNaming(fixture)
            compose.onNodeWithTag("connector-name-preset-customer").performClick()
            compose.onNodeWithTag("connector-name-preset-customer").assertIsSelected()

            restoreWithAccountsGate(restoration, fixture) {
                compose.waitText("Name your Gmail account")
                sheetText("gmail@example.com").assertIsDisplayed()
                compose.onNodeWithTag("connector-name-preset-customer").assertIsSelected()
                namingInput().assertTextContains("Customer")
                sheetButton("Save").assertIsNotEnabled()
            }

            val save = hasText("Save") and hasClickAction() and onSheet
            compose.waitUntilAtLeastOneExists(save and isEnabled(), 10_000)
            compose.onNode(save).performClick()

            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Customer")
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    fun stateRestorationPreservesRemoteRenameBaselineAcrossClearedDraft() {
        val restoration = StateRestorationTester(compose)
        compose.withConnectorHub(restoration = restoration) { fixture, model ->
            connectGmailToNaming(fixture)
            compose.onNodeWithTag("connector-name-preset-customer").performClick()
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
            sheetText("Name your Gmail account").assertIsDisplayed()
            sheetText("gmail@example.com").assertIsDisplayed()

            namingInput().performTextReplacement("Remote Inbox")
            sheetButton("Save").assertIsNotEnabled()

            namingInput().performTextReplacement("Team Inbox")
            sheetButton("Save").assertIsEnabled().performClick()

            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText("Team Inbox")
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun narrowScreenAtDoubleFontScaleKeepsNamingPromptAndPinnedActionsReachable() =
        assertCompactNamingFlow(presetKey = "primary", expectedName = "Primary", fontScale = 2f) {
            compose
                .onNodeWithTag("connector-name-preset-company")
                .performScrollTo()
                .assertIsDisplayed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h440dp")
    fun compactHeightWindowKeepsNamingSheetScrollableWithPinnedActions() =
        assertCompactNamingFlow(presetKey = "work", expectedName = "Work")

    @Test
    fun serverConfirmedExpiryOverridesDeviceClock() {
        val policy =
            ConnectorMemberPolicy(
                allowed = true,
                enabled = false,
                expiresAt = Clock.System.now() + 1.hours,
            )
        compose.setContent {
            OkouTheme(false) {
                ConnectorAccountPolicyRow(
                    title = "Access policy",
                    policy = policy,
                    enabled = true,
                    update = {},
                )
            }
        }

        policyNode("Access expired").assertIsDisplayed().assertIsEnabled().performClick()
        val choices =
            listOf("Allow for 1 hour", "Allow for 24 hours", "Allow for 7 days", "Allow always")
        val positions = choices.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot().top }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
    }

    @Test
    fun accountPanelShowsOptimisticTimedPolicyAndRollsBackWithPanelSnackbarOnFailure() =
        withCalendarAccount { fixture, _ ->
            policyNode("Allow always").assertIsDisplayed()
            val renameBounds = compose.onNodeWithText("Rename").getUnclippedBoundsInRoot()
            val disconnectBounds =
                compose.onNodeWithText("Disconnect account").getUnclippedBoundsInRoot()

            fixture.rejectPolicyWrite = 400
            withPolicyGate(fixture) {
                policyNode("Allow always").performClick()
                compose
                    .onNode(
                        hasText("Allow always") and hasAnyAncestor(hasTestTag("workspace_popup")),
                    )
                    .assertIsSelected()
                compose.onNodeWithText("Allow for 1 hour").performClick()
                compose.waitUntil(10_000) { fixture.policyWriteReplyStarted.count == 0L }
                policyNode("Allowed · 1 hour remaining").assertIsDisplayed().assertIsEnabled()
                compose.onNodeWithText("Submitting…").assertDoesNotExist()
                compose.onNodeWithText("Rename").assertIsEnabled()
                compose.onNodeWithText("Disconnect account").assertIsEnabled()
                assertEquals(
                    renameBounds,
                    compose.onNodeWithText("Rename").getUnclippedBoundsInRoot(),
                )
                assertEquals(
                    disconnectBounds,
                    compose.onNodeWithText("Disconnect account").getUnclippedBoundsInRoot(),
                )
            }

            compose.waitUntilAtLeastOneExists(
                hasText(POLICY_ERROR) and hasAnyAncestor(isPopup()),
                10_000,
            )
            policyNode("Allow always").assertIsDisplayed().assertIsEnabled()
            assertEquals(renameBounds, compose.onNodeWithText("Rename").getUnclippedBoundsInRoot())
            assertEquals(
                disconnectBounds,
                compose.onNodeWithText("Disconnect account").getUnclippedBoundsInRoot(),
            )

            // Closing the account panel while the Snackbar is displayed must not replay it on
            // detail.
            dismissSheet()
            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.onNodeWithText(POLICY_ERROR).assertDoesNotExist()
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

            compose.waitText(POLICY_ERROR)
            compose.onNodeWithText(POLICY_ERROR).assertIsDisplayed()
            compose.onNodeWithText("工作日历").performClick()
            compose.waitUntilAtLeastOneExists(policyRow("Deny"), 10_000)
            policyNode("Deny").assertIsDisplayed()
            policyNode("Allow always").assertDoesNotExist()
            // Opening the account panel after the detail Snackbar appeared must not replay it.
            compose.onNodeWithText(POLICY_ERROR).assertDoesNotExist()
        }

    @Test
    fun policyFailureStaysAheadOfLaterRefreshErrorAndClearsOnNextSelection() =
        withCalendarAccount(allowSessionFailures = true) { fixture, model ->
            val refreshError = "Couldn’t refresh. Showing the last loaded connectors."

            fixture.rejectPolicyWrite = 400
            selectPolicy("Allow always", "Deny")
            compose.waitUntilAtLeastOneExists(
                hasText(POLICY_ERROR) and hasAnyAncestor(isPopup()),
                10_000,
            )

            // A later warm refresh failure must queue behind the active policy failure, not preempt
            // or drop it.
            fixture.accountRetryAfterSeconds = 0
            fixture.failAccountReads = true
            compose.pauseAndResume(model)
            compose.waitUntil(10_000) {
                compose.runOnIdle { model.uiState.value.accounts.failureRound != null }
            }
            compose.onNodeWithText(POLICY_ERROR).assertIsDisplayed()
            compose.onNodeWithText(refreshError).assertDoesNotExist()

            // Starting a new selection on the same account clears its stale policy failure and
            // advances the queued refresh notice.
            fixture.rejectPolicyWrite = null
            withPolicyGate(fixture) {
                selectPolicy("Allow always", "Allow for 1 hour")
                compose.waitUntilDoesNotExist(hasText(POLICY_ERROR), 10_000)
                compose.waitUntilAtLeastOneExists(
                    hasText(refreshError) and hasAnyAncestor(isPopup()),
                    10_000,
                )
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun compactConnectorsDirectoryRevealsOffscreenRowAfterViewportShrink() =
        compose.withKeyboardInput {
            val targetSlug = "communication-collaboration-2"
            val targetTag = "connector-$targetSlug"
            var viewportHeight by mutableStateOf(800.dp)
            withDirectory(height = { viewportHeight }) { _, _ ->
                compose.waitText("Google Calendar")
                compose.onNodeWithTag("chat_search_query").performTextInput("Service")
                compose.waitText("Service 0–0")
                compose.onNodeWithTag("connector-directory").performScrollToKey(targetTag)
                val row = compose.onNodeWithTag(targetTag).assertIsDisplayed()
                row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                row.performKeyInput { pressKey(Key.Enter) }
                compose.waitTag("connector-detail")

                compose.runOnIdle { viewportHeight = 280.dp }
                compose.onNodeWithContentDescription("Back").performClick()

                row.assertIsDisplayed().assertIsFocused()
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h840dp")
    fun connectedDirectoryFallsBackToNearestVisibleConnectorWhenOpeningRowDisappears() =
        compose.withKeyboardInput {
            withDirectory { fixture, model ->
                compose.waitText("Google Calendar")
                compose.selectPopupOption("connector_filter", "Connected only")
                val slack = compose.onNodeWithTag("connector-slack").assertIsDisplayed()
                slack.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                slack.performKeyInput { pressKey(Key.Enter) }
                compose.waitTag("connector-detail")
                compose.waitUntil(10_000) {
                    compose.runOnIdle { model.uiState.value.connected.startedAt == null }
                }

                fixture.removeAccount(CONNECTOR_SLACK_ACCOUNT)
                compose.runOnIdle { model.resume() }
                compose.onNodeWithContentDescription("Back").performClick()

                compose.waitGoneTag("connector-slack")
                compose
                    .onNodeWithTag("connector-$CONNECTOR_CALENDAR")
                    .assertIsDisplayed()
                    .assertIsFocused()
            }
        }

    private fun assertCompactNamingFlow(
        presetKey: String,
        expectedName: String,
        fontScale: Float? = null,
        verifyExtra: () -> Unit = {},
    ) =
        compose.withConnectorHub(fontScale = fontScale) { fixture, _ ->
            connectGmailToNaming(fixture)

            sheetText("Name your Gmail account").assertIsDisplayed()
            sheetButton("Skip").assertIsDisplayed().assertIsEnabled()
            sheetButton("Save").assertIsDisplayed().assertIsNotEnabled()

            verifyExtra()
            compose
                .onNodeWithTag("connector-name-preset-$presetKey")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()

            sheetButton("Save").assertIsEnabled().performClick()
            compose.waitGoneTag(NAMING_UI_SHEET_TAG)
            compose.waitText(expectedName)
            assertEquals(1, fixture.renameRequests.get())
        }

    private fun restoreWithAccountsGate(
        restoration: StateRestorationTester,
        fixture: ConnectorApiFixture,
        whileGated: () -> Unit,
    ) {
        val gate = CountDownLatch(1)
        fixture.accountsReplyGate = gate
        try {
            restoration.emulateSavedInstanceStateRestore()
            whileGated()
        } finally {
            fixture.accountsReplyGate = null
            gate.countDown()
        }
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
        compose.onNodeWithTag("connector-directory").performScrollToKey(rowKey)
        compose.waitTag(rowKey)
        compose.onNodeWithTag(rowKey).performClick()
    }

    private fun dismissAccountSheet() {
        compose
            .onNode(hasText("Rename") and hasClickAction() and onSheet)
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.Escape) }
        compose.waitGoneTag(NAMING_UI_SHEET_TAG)
    }

    private fun connectGmailToNaming(fixture: ConnectorApiFixture) {
        openConnectorRow("connector-gmail")
        compose.waitText("Connect account")
        compose.onNodeWithText("Connect account").performScrollTo().performClick()
        compose.waitText("Continue to provider")
        compose.onNodeWithText("Continue to provider").performClick()
        compose.waitText("Check authorization")
        fixture.authorizeGmail()
        compose.onNodeWithText("Check authorization").performClick()
        compose.waitText("Name your Gmail account")
    }

    private fun connectCustomToNaming() {
        openConnectorRow(ConnectorTarget.Custom(NAMING_UI_CUSTOM_ID).rowKey)
        compose.waitText("Connect account")
        compose.onNodeWithText("Connect account").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(
            hasTestTag(NAMING_UI_INPUT_TAG) and hasSetTextAction(),
            10_000,
        )
        compose
            .onNode(hasTestTag(NAMING_UI_INPUT_TAG) and hasSetTextAction())
            .performTextReplacement("secret-key")
        compose
            .onNode(
                hasText("Connect account") and
                    hasClickAction() and
                    hasAnyAncestor(hasTestTag("connector-authorization-actions")),
            )
            .assertIsEnabled()
            .performClick()
        compose.waitText("Name your Billing API account")
    }

    private fun namingInput() = compose.onNode(hasTestTag(NAMING_UI_INPUT_TAG) and onSheet)

    private fun sheetText(label: String) = compose.onNode(hasText(label) and onSheet)

    private fun sheetButton(label: String) =
        compose.onNode(hasText(label) and hasClickAction() and onSheet)

    private fun waitAccountDisplayName(model: ConnectorModel, expected: String) {
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                model.uiState.value.accounts.data?.singleOrNull()?.displayName == expected
            }
        }
    }

    private fun policyRow(summary: String) = hasText("Access policy") and hasText(summary)

    private fun policyNode(summary: String) = compose.onNode(policyRow(summary))

    private fun selectPolicy(currentSummary: String, choice: String) {
        policyNode(currentSummary).performClick()
        compose.onNodeWithText(choice).performClick()
    }

    private fun withPolicyGate(fixture: ConnectorApiFixture, block: () -> Unit) {
        val gate = CountDownLatch(1)
        fixture.policyWriteReplyGate = gate
        releaseLatches(gate, block = block)
    }

    private fun dismissSheet() {
        compose
            .onNode(
                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                    !hasAnyAncestor(isPopup()),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
    }

    private fun withCalendarAccount(
        allowSessionFailures: Boolean = false,
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        compose.withConnectorHub(allowSessionFailures = allowSessionFailures) { fixture, model ->
            compose.waitText("Google Calendar")
            compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR").performClick()
            compose.waitText("Permission update required")
            compose.onNodeWithText("工作日历").performClick()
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
