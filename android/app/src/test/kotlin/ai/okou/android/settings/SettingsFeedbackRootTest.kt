package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.inTag
import ai.okou.android.preferences.*
import ai.okou.android.pressSystemBack
import ai.okou.android.state.SettingsDestination
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasText
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = SettingsFeedbackApplication::class,
)
internal abstract class SettingsFeedbackRootFixture : SettingsRootFixture() {
    override val app: SettingsFeedbackApplication
        get() = ApplicationProvider.getApplicationContext()

    protected fun await(label: String) = waitExists(hasText(label))

    protected fun awaitShown(vararg labels: String) = labels.forEach {
        awaitLabel(it).assertIsDisplayed()
    }

    protected fun openSettings() {
        app.fixtureReady.signalAndAwait { waitDesc("Settings") }
        compose.openChatListSettings()
    }

    protected fun openSection(title: String) {
        compose.settingsRow(title).performClick()
    }

    protected fun sessionReady() = compose.activity.sessionModel().uiState.value.ready

    protected fun settingsModel() = compose.runOnIdle { checkNotNull(sessionReady()).settings }
}

internal class SettingsFeedbackRootTest : SettingsFeedbackRootFixture() {
    private fun awaitClick(label: String) {
        awaitLabel(label).performClick()
    }

    @Test
    @KeyboardInput
    fun backDuringChildEntryRestoresTheOriginatingSettingsRow() {
        openSettings()
        waitIdle("Workspace ready before pausing the clock") { sessionReady() != null }
        val row = compose.settingsRow("Open source licenses")
        row.focus(assertSuccess = false).assertIsFocused()
        compose.runWithManualClock {
            row.press(Key.Enter)
            advance(128)
            compose.pressSystemBack()
        }
        row.assertIsFocused()
    }

    @Test
    fun mailFailureStaysVisibleWhenContactSupportScrollsAway() {
        openSettings()
        withCheckedActivities(app) { compose.settingsRow("Contact support").performClick() }
        val failure = awaitLabel(str(UiR.string.mail_app_unavailable)).assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        text("Credit balance").assertIsDisplayed()
        text("Contact support").assertDoesNotExist()
        failure.assertIsDisplayed()
    }

    @Test
    fun failedCreditRefreshShowsTheLastLoadedBalance() {
        openSettings()
        openSection("Credit balance")
        awaitShown("860")
        clickBack()
        app.settings.usagePackStatus = 400
        openSection("Credit balance")
        awaitShown("Couldn’t refresh the balance. Showing the last loaded balance.")
        assertDisplayed("860")
    }

    @Test
    @Config(qualifiers = "en-rUS-w640dp-h360dp-land")
    fun shortWindowProfileDismissalReturnsToSettings() {
        openSettings()
        openSection("Account and security")
        awaitLabel("Close profile").assertDisplayedAndClick()
        assertDisplayed("Account and security")
    }

    @Test
    @KeyboardInput
    fun emailHelpOpensTheProfileAndRestoresKeyboardFocusOnDismissal() {
        app.settings.email.delivery = "no-email"
        openSettings()
        val row = compose.settingsRow("Email updates")
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        awaitClick("Check your account email")
        awaitLabel("Close profile").assertIsDisplayed().clickAndExpect {
            row.assertIsFocused()
            text("Account and security").assertIsNotFocused()
        }
    }

    @Test
    fun switchingAccountsInTheProfileRetiresThePreviousWorkspace() {
        openSettings()
        openSection("Account and security")
        awaitShown("Close profile")
        compose.runOnIdle {
            val auth = app.authentication as TestAuthentication
            auth.state.value = testAuthenticationState("user-b", "session-b", workspace = null)
        }
        awaitShown("Choose a workspace")
        assertMissing("Close profile", "Account and security")
    }

    @Test
    fun modelUsageRowIsHiddenWhenFeatureSwitchIsDisabled() {
        app.settings.enabledFeatureSwitches = emptyList()
        openSettings()
        val model = settingsModel()
        waitMainIdle("Settings receives model usage eligibility") {
            model.uiState.value.conversationOptions.value?.usageSubscriptionTokens == false
        }
        compose.settingsRow("Subscriptions")
        assertMissing("Model usage")
        assertTrue(app.settings.modelUsageReads.isEmpty())
    }

    @Test
    fun accountRemovedWhileAwayClosesItsDisconnectConfirmationOnRefresh() {
        openSettings()
        openSection("Subscriptions")
        val more = hasContentDescription("More actions for ChatGPT, work@example.com")
        awaitMatch(more).scrollAndClick()
        awaitClick("Disconnect")
        val title = "Disconnect ChatGPT account?"
        awaitShown(title)
        app.settings.onlyGoogleAi = true
        recreate()
        await("google-personal@example.com")
        assertMissing(title, "work@example.com")
    }

    @Test
    fun recoveryCreditsOpensNativeBalanceAndReturnsToTheFailure() {
        openRecoveryFailure("insufficient_credits")
        await("Open Credit balance")
        await("2,400")
        text("Open Credit balance").clickAndExpect { await("Credit balance") }
        clickBackAndExpect { assertDisplayed("Out of Okou credits") }
    }

    @Test
    fun recoveryOpensSubscriptionsWithoutRestartingThePendingSwitchRead() {
        val switches = LatchGate()
        val reads = AtomicInteger()
        app.transport.interceptCommandPath("/api/feature-switches/enabled") {
            reads.incrementAndGet()
            switches.hold(10)
            """{"enabled":["_grokSubscription"]}""".toJsonResponse()
        }
        releaseLatches(switches.release) {
            openRecoveryFailure("reconnect_required")
            waitMainIdle("Chat requested feature switches") { switches.started.count == 0L }
            awaitClick("Open Subscriptions")
            await("work@example.com")
            assertMissing("Grok")
            switches.release.signalAndAwait { await("Grok") }
            assertEquals(1, reads.get())
        }
    }

    @Test
    fun recoveryNewChatReturnsToTheSourceDraft() {
        openRecoveryFailure("context_window_exceeded")
        await("This chat is too long")
        tag("message_input").performTextInput("Source draft")
        node(hasText("New chat") and inTag("conversation")).performClick()
        assertMissing("This chat is too long")
        recreate()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(tag("message_input"))
        back.commit()
        await("This chat is too long")
        tag("message_input").assertTextContains("Source draft")
    }

    private fun openRecoveryFailure(reason: String, selectedModel: String? = null) {
        val inputEvent = RecoveryApi.input(selectedModel = selectedModel)
        app.transport.setChatHistory(inputEvent, RecoveryApi.failure(reason))
        app.fixtureReady.countDown()
        awaitClick("Personal chat")
    }

    @Test
    fun rejectedAccountSwitchShowsOneNoticeUntilAnOrdinaryRefresh() {
        openSettings()
        openSection("Subscriptions")
        val account = "work@example.com"
        await(account)
        val settings = settingsModel()
        app.settings.activationStatus = 400
        app.failAccounts.set(true)
        text(account).assertEnabledAndClick()
        waitIdle("Account switch failure reaches the pane") {
            settings.uiState.value.actionFailures.isNotEmpty()
        }
        val rejected = str(SettingsR.string.settings_account_switch_failed)
        val refresh = str(SettingsR.string.settings_accounts_update_failed)
        assertDisplayed(rejected)
        assertMissing(refresh)
        advanceAndExpect(5_000) { assertMissing(rejected, refresh) }
        clickBack()
        openSection("Subscriptions")
        awaitShown(refresh)
        advanceAndExpect(5_000) { assertMissing(refresh) }
        assertDisplayed(account)
        clickBack()
        app.failAccounts.set(false)
        openSection("Subscriptions")
        assertDisplayed(account)
        assertMissing(refresh)
    }
}

internal class DeveloperOptionsRootTest : SettingsFeedbackRootFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w320dp-h680dp")
    fun developerOptionsShowsPrivacyWarningAndLocksAllDurationsUntilConfirmed() {
        app.settings.enabledFeatureSwitches = listOf("_debug")
        val gate = CompletableDeferred<Unit>()
        app.preferenceWrite = { update, save ->
            val expected = MemberPreferencesUpdate(debugRunDuration = DebugRunDuration.FiveMinutes)
            assertEquals(expected, update)
            gate.await()
            save().copy(debugRunUntil = Instant.parse("2030-01-02T12:05:37Z"))
        }
        openSettings()
        developerOptionsRow().performClick()
        await("Run debug logs")
        text(str(SettingsR.string.settings_debug_run_warning)).scrollAndAssertDisplayed()
        waitExists(hasText("5min") and isEnabled())
        try {
            text("5min").scrollAndClick()
            for (label in listOf("1min", "5min", "1h", "24h", "7d")) {
                text(label).scrollAndAssertDisplayed().assertIsNotEnabled()
            }
            text("No cutoff set").scrollAndAssertDisplayed()
        } finally {
            gate.complete(Unit)
        }
        val cutoff =
            hasText("Cutoff time:", substring = true) and hasText(":05:37", substring = true)
        awaitMatch(cutoff).scrollAndAssertDisplayed()
        text("5min").assertIsEnabled()
    }

    @Test
    @KeyboardInput
    fun debugSwitchEnabledOpensDeveloperOptionsRestoresFocusAndExitsWhenRevoked() {
        val commitSha =
            app.assets.open("build_commit_sha.txt").bufferedReader().use { it.readLine() }
        app.settings.enabledFeatureSwitches = listOf("_debug")

        openSettings()
        val model = settingsModel()
        val developerRow = hasText(str(SettingsR.string.settings_developer_options))
        developerOptionsRow().focus().assertIsFocused().press(Key.Enter)
        await(str(SettingsR.string.settings_developer_build_commit))
        assertDisplayed(commitSha)
        text("Push diagnostics").scrollAndAssertDisplayed()
        text("Registration result").scrollAndAssertDisplayed()
        text("Push handling").scrollAndAssertDisplayed()
        clickBackAndExpect { waitExists(developerRow and isFocused()) }
        node(developerRow).assertIsFocused().press(Key.Enter)
        await(commitSha)
        app.settings.enabledFeatureSwitches = emptyList()
        compose.runOnIdle {
            model.visible(null)
            model.visible(SettingsDestination.DeveloperOptions)
        }
        waitMainIdle("Revoked debug switch refreshes to disabled") {
            model.uiState.value.conversationOptions.value?.debug == false
        }
        waitExists(hasText("Account and security") and isFocused())
        compose.settingsRow("On this device")
        node(developerRow).assertDoesNotExist()
        compose.settingsRow(str(SettingsR.string.settings_default_model))
        assertMissing(commitSha)
        assertMissing("Run debug logs")
    }

    @Test
    fun failedSaveShowsTheSettingsSnackbarAndRestoresBothControls() {
        app.settings.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        openFeatureSwitches()
        app.settings.featureWriteStatus = 503
        val row = text("futureFeature").performScrollTo()
        row.assertIsOff().clickAndExpect { await("Couldn’t confirm the feature switch changes.") }
        row.assertIsOff().assertIsEnabled()
        desc("More actions").clickAndExpect { text("Reset all").assertIsEnabled() }
        assertEquals(listOf(mapOf("futureFeature" to true)), app.settings.featureWrites.toList())
    }

    @Test
    fun debugDisableRequiresConfirmationThenLeavesBothDeveloperDestinations() {
        app.settings.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        openFeatureSwitches()
        compose.settingsRow("_debug").performClick()
        assertDisplayed("Turn off Developer options?")
        assertDisplayed(
            "Developer options will disappear from Settings. You can’t turn them back on in the app.",
        )
        text("Cancel").performClick()
        assertEquals(emptyList<Map<String, Boolean>>(), app.settings.featureWrites.toList())
        compose.settingsRow("_debug").performClick()
        text("Turn off").clickAndExpect { await("Settings") }
        compose.settingsRow("On this device")
        assertMissing("Developer options")
        compose.settingsRow("Default model")
        assertEquals(listOf(mapOf("_debug" to false)), app.settings.featureWrites.toList())
    }

    private fun developerOptionsRow(): SemanticsNodeInteraction {
        val model = settingsModel()
        waitMainIdle("Debug option read enables Developer options") {
            model.uiState.value.conversationOptions.value?.debug == true
        }
        return compose.settingsRow(str(SettingsR.string.settings_developer_options))
    }

    private fun openFeatureSwitches() {
        openSettings()
        developerOptionsRow().performClick()
        await("Build commit")
        text("Feature switches").scrollAndClick()
        await("futureFeature")
    }
}
