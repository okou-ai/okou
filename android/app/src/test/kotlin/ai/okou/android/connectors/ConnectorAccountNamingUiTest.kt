@file:OptIn(ExperimentalTestApi::class)

package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.withKeyboardInput
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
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
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val NAMING_UI_CUSTOM_ID = "66666666-6666-4666-8666-666666666661"
private const val NAMING_UI_SHEET_TAG = "connector-sheet"
private const val NAMING_UI_INPUT_TAG = "connector-input"
private const val NAMING_UI_PRESETS_TAG = "connector-name-presets"
private const val NAMING_UI_NET_FAIL = "Couldn’t reach Okou. Check your connection and try again."

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
class ConnectorAccountNamingUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val onSheet = hasAnyAncestor(hasTestTag(NAMING_UI_SHEET_TAG))

    @Test
    fun builtinAddTransitionsInPlaceToNamingShowsIdentityPresetsAndSaves() = withHub { fixture, _ ->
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

        waitGoneTag(NAMING_UI_SHEET_TAG)
        waitText("Personal")
        assertEquals(1, fixture.renameRequests.get())
    }

    @Test
    fun customAddWithoutIdentityOmitsIdentityAndSavesCustomName() =
        withHub(configure = ::seedUnnamedCustomConnector) { fixture, _ ->
            connectCustomToNaming()

            sheetText("Name your Billing API account").assertIsDisplayed()
            sheetText("Optional. You can rename it anytime.").assertIsDisplayed()
            compose.onNode(hasText("gmail@example.com") and onSheet).assertDoesNotExist()

            val save = sheetButton("Save").assertIsNotEnabled()
            namingInput().performTextReplacement("  Production  ")
            save.assertIsEnabled().performClick()

            waitGoneTag(NAMING_UI_SHEET_TAG)
            waitText("Production")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun skipAndEscapeDismissNamingWithoutRequestsAndReturnFocusToNewAccount() =
        compose.withKeyboardInput {
            withHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
                connectGmailToNaming(fixture)

                sheetButton("Skip").performClick()
                waitGoneTag(NAMING_UI_SHEET_TAG)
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
                waitGoneTag(NAMING_UI_SHEET_TAG)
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
            withHub { fixture, _ ->
                // Manual Account -> Rename stays free of preset chips and optional Skip framing.
                openConnectorRow("connector-$CONNECTOR_CALENDAR")
                waitText("工作日历")
                compose.onNodeWithText("工作日历").performClick()
                waitText("Rename")
                compose.onNodeWithText("Rename").performClick()
                waitText("Rename account")
                compose.onNodeWithTag(NAMING_UI_PRESETS_TAG).assertDoesNotExist()
                compose.onNodeWithText("Skip").assertDoesNotExist()
                compose.onNodeWithText("Cancel").performClick()

                // Reauthorizing an existing account returns to the Account sheet, never naming.
                dismissAccountSheet()
                compose
                    .onNodeWithTag("connector-account-$CONNECTOR_CALENDAR_SECONDARY")
                    .performClick()
                waitText("Update permissions")
                compose.onNodeWithText("Update permissions").performClick()
                waitText("Continue to provider")
                compose.onNodeWithText("Continue to provider").performClick()
                waitText("Check authorization")
                fixture.reauthorizeCalendar()
                compose.onNodeWithText("Check authorization").performClick()
                waitText("Rename")
                compose.onNodeWithTag(NAMING_UI_PRESETS_TAG).assertDoesNotExist()
                compose.onNodeWithText("Skip").assertDoesNotExist()

                // Deduplicated OAuth hitting an already-named account skips naming cleanly.
                dismissAccountSheet()
                compose.onNodeWithContentDescription("Back").performClick()
                openConnectorRow("connector-gmail")
                waitText("Connect account")
                compose.onNodeWithText("Connect account").performScrollTo().performClick()
                waitText("Continue to provider")
                compose.onNodeWithText("Continue to provider").performClick()
                waitText("Check authorization")
                fixture.authorizeGmail(displayName = "Saved Inbox")
                compose.onNodeWithText("Check authorization").performClick()

                waitGoneTag(NAMING_UI_SHEET_TAG)
                waitText("Saved Inbox")
                compose.onNodeWithText("Name your Gmail account").assertDoesNotExist()
                assertEquals(0, fixture.renameRequests.get())
            }
        }

    @Test
    fun lengthValidationAndSaveFailureRetainDraftAndSupportRetry() = withHub { fixture, _ ->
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
        waitText(NAMING_UI_NET_FAIL)
        compose.onAllNodes(hasText(NAMING_UI_NET_FAIL)).assertCountEquals(1)
        workChip.assertIsSelected()
        input.assertTextContains("Work")
        save.assertIsEnabled()

        fixture.rejectConnection = false
        save.performClick()
        waitGoneTag(NAMING_UI_SHEET_TAG)
        waitText("Work")
        assertEquals(1, fixture.renameRequests.get())
    }

    @Test
    fun concurrentRemoteRenameClosesPristinePromptAndPreservesDirtyDraft() =
        withHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
            // Pristine prompt auto-closes silently when another client names the account.
            connectGmailToNaming(fixture)
            fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox")
            pauseAndResume(model)
            waitGoneTag(NAMING_UI_SHEET_TAG)
            waitText("Remote Inbox")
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
            pauseAndResume(model)
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    model.uiState.value.accounts.data?.singleOrNull()?.displayName ==
                        "Remote Billing"
                }
            }
            sheetText("Name your Billing API account").assertIsDisplayed()
            input.assertTextContains("Work")
            save.assertIsEnabled()

            // Matching the confirmed remote name disables Save; changing it re-enables Save.
            input.performTextReplacement("Remote Billing")
            save.assertIsNotEnabled()
            input.performTextReplacement("Team Billing")
            save.assertIsEnabled().performClick()

            waitGoneTag(NAMING_UI_SHEET_TAG)
            waitText("Team Billing")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun concurrentRemoteDeletionOnRefreshAndNotFoundClosesPromptCleanly() =
        withHub(configure = ::seedUnnamedCustomConnector) { fixture, model ->
            // Remote deletion detected on refresh closes naming without an unavailable error modal.
            connectGmailToNaming(fixture)
            fixture.removeAccount(CONNECTOR_GMAIL_ACCOUNT)
            pauseAndResume(model)
            waitGoneTag(NAMING_UI_SHEET_TAG)
            waitText("Connect account")
            compose.onNodeWithText("This account is no longer available.").assertDoesNotExist()

            // Remote deletion returning HTTP 404 on Save closes naming with no leaked error banner.
            compose.onNodeWithContentDescription("Back").performClick()
            connectCustomToNaming()
            val customAccountId =
                checkNotNull(compose.runOnIdle { model.uiState.value.accounts.data?.single()?.id })
            compose.onNodeWithTag("connector-name-preset-work").performClick()
            fixture.removeAccount(customAccountId)
            sheetButton("Save").performClick()

            waitGoneTag(NAMING_UI_SHEET_TAG)
            waitText("Connect account")
            compose.onNodeWithText("This account is no longer available.").assertDoesNotExist()
            compose
                .onNodeWithText("Couldn’t complete this action. Check the account and try again.")
                .assertDoesNotExist()
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun stateRestorationRetainsNamingDraftAndSelectedPreset() {
        val restoration = StateRestorationTester(compose)
        withHub(restoration = restoration) { fixture, _ ->
            connectGmailToNaming(fixture)
            compose.onNodeWithTag("connector-name-preset-customer").performClick()
            compose.onNodeWithTag("connector-name-preset-customer").assertIsSelected()

            val restoreAccountsGate = CountDownLatch(1)
            fixture.accountsReplyGate = restoreAccountsGate
            try {
                restoration.emulateSavedInstanceStateRestore()

                waitText("Name your Gmail account")
                sheetText("gmail@example.com").assertIsDisplayed()
                compose.onNodeWithTag("connector-name-preset-customer").assertIsSelected()
                namingInput().assertTextContains("Customer")
                sheetButton("Save").assertIsNotEnabled()
            } finally {
                fixture.accountsReplyGate = null
                restoreAccountsGate.countDown()
            }

            val save = hasText("Save") and hasClickAction() and onSheet
            compose.waitUntilAtLeastOneExists(save and isEnabled(), 10_000)
            compose.onNode(save).performClick()

            waitGoneTag(NAMING_UI_SHEET_TAG)
            waitText("Customer")
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    fun stateRestorationPreservesRemoteRenameBaselineAcrossClearedDraft() {
        val restoration = StateRestorationTester(compose)
        withHub(restoration = restoration) { fixture, model ->
            connectGmailToNaming(fixture)
            compose.onNodeWithTag("connector-name-preset-customer").performClick()
            sheetButton("Save").assertIsEnabled()

            fixture.setAccountName(CONNECTOR_GMAIL_ACCOUNT, "Remote Inbox")
            pauseAndResume(model)
            waitAccountDisplayName(model, "Remote Inbox")

            namingInput().performTextReplacement("")
            sheetButton("Save").assertIsNotEnabled()

            val restoreAccountsGate = CountDownLatch(1)
            fixture.accountsReplyGate = restoreAccountsGate
            try {
                restoration.emulateSavedInstanceStateRestore()

                waitText("Name your Gmail account")
                sheetText("gmail@example.com").assertIsDisplayed()
                sheetButton("Save").assertIsNotEnabled()
            } finally {
                fixture.accountsReplyGate = null
                restoreAccountsGate.countDown()
            }

            waitAccountDisplayName(model, "Remote Inbox")
            sheetText("Name your Gmail account").assertIsDisplayed()
            sheetText("gmail@example.com").assertIsDisplayed()

            namingInput().performTextReplacement("Remote Inbox")
            sheetButton("Save").assertIsNotEnabled()

            namingInput().performTextReplacement("Team Inbox")
            sheetButton("Save").assertIsEnabled().performClick()

            waitGoneTag(NAMING_UI_SHEET_TAG)
            waitText("Team Inbox")
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun narrowScreenAtDoubleFontScaleKeepsNamingPromptAndPinnedActionsReachable() =
        withHub(fontScale = 2f) { fixture, _ ->
            connectGmailToNaming(fixture)

            sheetText("Name your Gmail account").assertIsDisplayed()
            sheetButton("Skip").assertIsDisplayed().assertIsEnabled()
            sheetButton("Save").assertIsDisplayed().assertIsNotEnabled()

            compose
                .onNodeWithTag("connector-name-preset-company")
                .performScrollTo()
                .assertIsDisplayed()
            compose
                .onNodeWithTag("connector-name-preset-primary")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()

            sheetButton("Save").assertIsEnabled().performClick()
            waitGoneTag(NAMING_UI_SHEET_TAG)
            waitText("Primary")
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h440dp")
    fun compactHeightWindowKeepsNamingSheetScrollableWithPinnedActions() = withHub { fixture, _ ->
        connectGmailToNaming(fixture)

        sheetText("Name your Gmail account").assertIsDisplayed()
        sheetButton("Skip").assertIsDisplayed().assertIsEnabled()
        sheetButton("Save").assertIsDisplayed().assertIsNotEnabled()

        compose
            .onNodeWithTag("connector-name-preset-work")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        sheetButton("Save").assertIsEnabled().performClick()
        waitGoneTag(NAMING_UI_SHEET_TAG)
        waitText("Work")
        assertEquals(1, fixture.renameRequests.get())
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
        waitText("Google Calendar")
        compose.onNodeWithTag("connector-directory").performScrollToKey(rowKey)
        waitTag(rowKey)
        compose.onNodeWithTag(rowKey).performClick()
    }

    private fun dismissAccountSheet() {
        compose
            .onNode(hasText("Rename") and hasClickAction() and onSheet)
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.Escape) }
        waitGoneTag(NAMING_UI_SHEET_TAG)
    }

    private fun connectGmailToNaming(fixture: ConnectorApiFixture) {
        openConnectorRow("connector-gmail")
        waitText("Connect account")
        compose.onNodeWithText("Connect account").performScrollTo().performClick()
        waitText("Continue to provider")
        compose.onNodeWithText("Continue to provider").performClick()
        waitText("Check authorization")
        fixture.authorizeGmail()
        compose.onNodeWithText("Check authorization").performClick()
        waitText("Name your Gmail account")
    }

    private fun connectCustomToNaming() {
        openConnectorRow(ConnectorTarget.Custom(NAMING_UI_CUSTOM_ID).rowKey)
        waitText("Connect account")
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
        waitText("Name your Billing API account")
    }

    private fun namingInput() =
        compose.onNode(hasTestTag(NAMING_UI_INPUT_TAG) and hasSetTextAction() and onSheet)

    private fun sheetText(label: String) = compose.onNode(hasText(label) and onSheet)

    private fun sheetButton(label: String) =
        compose.onNode(hasText(label) and hasClickAction() and onSheet)

    private fun waitText(label: String) = compose.waitUntilAtLeastOneExists(hasText(label), 10_000)

    private fun waitTag(tag: String) = compose.waitUntilAtLeastOneExists(hasTestTag(tag), 10_000)

    private fun waitGoneTag(tag: String) = compose.waitUntilDoesNotExist(hasTestTag(tag), 10_000)

    private fun waitAccountDisplayName(model: ConnectorModel, expected: String) {
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                model.uiState.value.accounts.data?.singleOrNull()?.displayName == expected
            }
        }
    }

    private fun pauseAndResume(model: ConnectorModel) {
        compose.runOnIdle {
            model.pause()
            model.resume()
        }
    }

    private fun withHub(
        restoration: StateRestorationTester? = null,
        fontScale: Float = 1f,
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
                val content: @Composable () -> Unit = {
                    val baseDensity = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                    ) {
                        OkouTheme(dark = false) {
                            WorkspaceHubStandalone(
                                initialType = WorkspaceSearchType.Connectors,
                                connectors = model,
                                listWidth = null,
                                onClose = {},
                            )
                        }
                    }
                }
                if (restoration == null) compose.setContent(content)
                else restoration.setContent(content)
                exercise(fixture, model)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    try {
                        compose.runOnUiThread { store.clear() }
                    } finally {
                        compose.waitUntil(10_000) {
                            shadowOf(Looper.getMainLooper()).idle()
                            modelJob.isCompleted
                        }
                    }
                }
            }
        }
    }
}
