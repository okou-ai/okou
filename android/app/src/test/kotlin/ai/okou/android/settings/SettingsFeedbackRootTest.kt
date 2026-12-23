package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.isAutoDefaultModel
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.state.SettingsDestination
import android.content.Intent
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal val testAccountProfile: @Composable (onDismiss: () -> Unit) -> Unit = { onDismiss ->
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Button(onClick = onDismiss) { Text("Close profile") }
    }
}

class SettingsFeedbackApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val settings = SettingsApiFixture(transport)
    internal val failAccounts = AtomicBoolean(false)
    internal val fixtureReady = CountDownLatch(1)
    override val accountProfile = testAccountProfile

    override fun onCreate() {
        // MainActivity can warm default history and read settings before the test method runs.
        transport.beforeResponse = { check(fixtureReady.await(10, TimeUnit.SECONDS)) }
        transport.interceptCommand { request ->
            if (
                failAccounts.get() &&
                    request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions"
            )
                jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Unavailable"}}""")
                    .setResponseCode(400)
            else null
        }
        chatService = transport.service
        recoveryService = transport.service
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = SettingsFeedbackApplication::class,
)
internal class SettingsFeedbackRootTest : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()
    private val app: SettingsFeedbackApplication
        get() = ApplicationProvider.getApplicationContext()

    private fun shown(vararg labels: String) = labels.forEach { text(it).assertIsDisplayed() }

    private fun absent(vararg labels: String) = labels.forEach { text(it).assertDoesNotExist() }

    private fun await(label: String) = waitExists(hasText(label))

    private fun awaitShown(vararg labels: String) = labels.forEach {
        await(it)
        text(it).assertIsDisplayed()
    }

    private fun awaitClick(label: String) {
        await(label)
        text(label).performClick()
    }

    private fun awaitMainIdle(msg: String, p: () -> Boolean) =
        compose.waitUntil(msg, 10_000) {
            // Cache reads resume on Android's main looper, outside the Compose test clock.
            shadowOf(Looper.getMainLooper()).idle()
            p()
        }

    private fun interceptCommands(handler: (RecordedRequest) -> MockResponse?) =
        app.transport.interceptCommand(handler)

    private fun clickBack(times: Int = 1) = repeat(times) { desc("Back").performClick() }

    private fun openSection(title: String) {
        text(title).performScrollTo().performClick()
    }

    private fun pressBack() = compose.runOnIdle {
        compose.activity.onBackPressedDispatcher.onBackPressed()
    }

    private fun sessionReady() =
        ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready

    private fun settingsModel() = compose.runOnIdle { checkNotNull(sessionReady()).settings }

    private fun modelCatalog(
        id: String,
        name: String,
        provider: String,
        selected: Boolean = false,
    ) =
        """{"preference":{"selectedModel":${if (selected) "\"$id\"" else "null"},"serviceTier":null,"modelSettings":{},"selectedImageModel":null},"models":[{"id":"$id","name":"$name","shortName":"$name","provider":"$provider"}]}"""

    private fun assertCustomTabAndBrowserError(
        trigger: SemanticsNodeInteraction,
        expectedUrl: String,
    ) {
        val error = text("Couldn’t open a browser.")
        trigger.performClick()
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(expectedUrl, intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        error.assertDoesNotExist()
        withCheckedActivities(compose.activity.application) {
            trigger.performClick()
            error.assertIsDisplayed()
            trigger.assertIsEnabled()
        }
    }

    @After
    fun closeTransport() {
        val application = app
        application.fixtureReady.countDown()
        application.transport.use { compose.activityRule.scenario.close() }
    }

    @Test
    fun backDuringChildEntryRestoresTheOriginatingSettingsRow() = compose.withKeyboardInput {
        openSettings()
        waitIdle("Workspace ready before pausing the clock") { sessionReady() != null }
        val row = text("Open source licenses").performScrollTo()
        row.focus(assertSuccess = false).assertIsFocused()
        compose.runWithManualClock {
            row.press(Key.Enter)
            advance(128)
            pressBack()
        }
        row.assertIsFocused()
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
        shown("860")
    }

    @Test
    @Config(qualifiers = "en-rUS-w640dp-h360dp-land")
    fun shortWindowProfileDismissalReturnsToSettings() {
        openSettings()
        openSection("Account and security")
        await("Close profile")
        text("Close profile").assertIsDisplayed().performClick()
        text("Account and security").assertIsDisplayed()
    }

    @Test
    fun emailHelpOpensTheProfileAndRestoresKeyboardFocusOnDismissal() = compose.withKeyboardInput {
        app.settings.emailDelivery = "no-email"
        openSettings()
        val row = text("Email updates").performScrollTo()
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        awaitClick("Check your account email")
        await("Close profile")
        text("Close profile").assertIsDisplayed().performClick()
        row.assertIsFocused()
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
        absent("Close profile", "Account and security")
    }

    @Test
    fun modelAccountPickerReceivesThePendingSettingsSwitchRead() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.settings.enabledFeatureSwitches = listOf("_geminiAntigravity")
        interceptCommands { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/feature-switches/enabled" -> {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    null
                }
                "/api/me/3rd-party-subscriptions" -> jsonResponse("""{"subscriptions":[]}""")
                else -> null
            }
        }
        releaseLatches(release) {
            openSettings()
            val model = settingsModel()
            awaitMainIdle("Settings starts the switch read") { started.count == 0L }
            openSection("Subscriptions")
            awaitClick("Connect account")
            awaitShown("ChatGPT", "Claude")
            absent("Google AI")
            release.countDown()
            awaitMainIdle("Settings receives Google AI eligibility") {
                model.uiState.value.conversationOptions.value?.googleAi == true
            }
            awaitShown("Google AI")
            assertEquals(1, app.settings.featureSwitchReads.get())
        }
    }

    @Test
    fun accountRemovedWhileAwayClosesItsDisconnectConfirmationOnRefresh() {
        openSettings()
        openSection("Subscriptions")
        val more = hasContentDescription("More actions for ChatGPT, work@example.com")
        waitExists(more)
        node(more).performScrollTo().performClick()
        awaitClick("Disconnect")
        val title = "Disconnect ChatGPT account?"
        awaitShown(title)
        app.settings.onlyGoogleAi = true
        recreate()
        await("google-personal@example.com")
        absent(title, "work@example.com")
    }

    @Test
    fun connectInBrowserThenDisconnectTheOnlyModelAccount() {
        val linked = AtomicBoolean(false)
        val rejected = AtomicBoolean(false)
        val failNextCatalog = AtomicBoolean(false)
        val route = "/api/model-providers/claude-code/device-auth/sessions"
        fun authUrl(token: String) = "https://claude.example/approve?state=$token"
        val id = SettingsApiFixture.claudeAccount
        val claude = modelCatalog("claude-test", "Claude Test", "claude", selected = true)
        val auto = modelCatalog("auto", "Okou", "built-in")
        val item =
            """{"id":"$id","type":"claude-code-oauth-token","framework":"claude-code","isActive":true,"accountEmail":"claude@example.com","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null}"""
        interceptCommands { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/v2/models" ->
                    if (failNextCatalog.getAndSet(false)) {
                        jsonResponse("""{"error":{"code":"BAD_REQUEST","message":"Unavailable"}}""")
                            .setResponseCode(400)
                    } else jsonResponse(if (linked.get()) claude else auto)
                "/api/me/3rd-party-subscriptions" ->
                    jsonResponse("""{"subscriptions":[${if (linked.get()) item else ""}]}""")
                route -> {
                    val token = if (rejected.get()) "new-attempt" else "original"
                    jsonResponse(
                        """{"sessionToken":"$token","type":"claude-code","status":"pending","scope":"personal","browserUrl":"${authUrl(token)}","expiresIn":300}""",
                    )
                }
                "$route/cancel" -> jsonResponse("""{"status":"cancelled"}""")
                "$route/complete" -> {
                    val body = request.body.readUtf8()
                    if (!rejected.getAndSet(true)) {
                        check(body.contains("original") && body.contains("spent-code"))
                        jsonResponse(
                                """{"error":{"code":"BAD_REQUEST","message":"Invalid grant"}}""",
                            )
                            .setResponseCode(400)
                    } else {
                        check(body.contains("new-attempt") && body.contains("pasted-code"))
                        linked.set(true)
                        jsonResponse("""{"status":"complete","provider":$item,"created":true}""")
                    }
                }
                "/api/me/model-provider-accounts/$id" -> {
                    check(request.method == "DELETE")
                    linked.set(false)
                    failNextCatalog.set(true)
                    MockResponse().setResponseCode(204)
                }
                else -> null
            }
        }
        openSettings()
        openSection("Subscriptions")
        awaitClick("Connect account")
        awaitShown("ChatGPT", "Claude")
        absent("Google AI")
        text("Claude").performClick()
        awaitShown("Open Claude")
        assertCustomTabAndBrowserError(text("Open Claude"), authUrl("original"))
        text("Connect").assertIsNotEnabled()
        node(hasSetTextAction()).performTextInput("spent-code")
        text("Connect").performClick()
        await("Restart sign-in")
        node(hasSetTextAction()).assertIsFocused()
        text("Connect").assertIsEnabled()
        text("Restart sign-in").performScrollTo().performClick()
        awaitClick("Open Claude")
        assertEquals(
            authUrl("new-attempt"),
            shadowOf(compose.activity).nextStartedActivity?.dataString,
        )
        text("Connect").assertIsNotEnabled()
        node(hasSetTextAction()).performTextInput("pasted-code")
        text("Connect").assertIsEnabled().performClick()
        await("claude@example.com")
        val models = settingsModel().defaultModel
        waitIdle("Connected subscription updates the workspace model") {
            models.state.value.selectedModel == "claude-test"
        }
        val more = hasContentDescription("More actions for Claude, claude@example.com")
        node(more).performScrollTo().performClick()
        awaitClick("Disconnect")
        awaitShown("Disconnect Claude account?")
        assertTrue(linked.get())
        node(hasText("Disconnect") and hasAnyAncestor(isDialog())).performClick()
        await("No subscriptions connected")
        assertFalse(linked.get())
        waitIdle("The failed catalog refresh keeps the last confirmed model") {
            val current = models.state.value
            current.catalogUnavailable && current.selectedModel == "claude-test"
        }
        clickBack()
        waitIdle("Returning to Settings recovers the server selection after disconnect") {
            val current = models.state.value
            !current.catalogUnavailable &&
                isAutoDefaultModel(current.selectedModel) &&
                current.options?.choices?.isEmpty() == true
        }
    }

    @Test
    fun recoveryCreditsOpensNativeBalanceAndReturnsToTheFailure() {
        openRecoveryFailure("insufficient_credits")
        await("Open Credit balance")
        await("2,400")
        text("Open Credit balance").performClick()
        await("Credit balance")
        clickBack()
        shown("Out of Okou credits")
    }

    @Test
    fun recoveryNewChatReturnsToTheSourceDraft() {
        openRecoveryFailure("context_window_exceeded")
        await("This chat is too long")
        tag("message_input").performTextInput("Source draft")
        node(hasText("New chat") and hasAnyAncestor(hasTestTag("conversation"))).performClick()
        absent("This chat is too long")
        recreate()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(tag("message_input"))
        back.commit()
        await("This chat is too long")
        tag("message_input").assertTextContains("Source draft")
    }

    @Test
    fun unavailableModelOpensTheSharedPickerAndWaitsForAnEligibleSave() {
        val saving = CountDownLatch(1)
        val release = CountDownLatch(1)
        val catalog = modelCatalog("recovery-replacement", "Replacement model", "codex")
        interceptCommands { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/v2/models" -> jsonResponse(catalog)
                "/api/chat-threads/$CHAT_PERSONAL/model-selection" -> {
                    saving.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(204)
                }
                else -> null
            }
        }
        val retry = hasText("Try again", ignoreCase = false)
        releaseLatches(release) {
            openRecoveryFailure("unsupported_model", selectedModel = "auto")
            await("Switch model")
            node(retry).assertDoesNotExist()
            text("Switch model").performClick()
            tag("model-picker").assertIsDisplayed()
            tag("chat-model-list").performClick()
            awaitClick("Replacement model")
            compose.waitUntil("Model selection request started", 10_000) { saving.count == 0L }
            node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")))
                .performClick()
            tag("model-picker").assertDoesNotExist()
            node(retry).assertDoesNotExist()
            release.countDown()
            waitExists(retry)
            node(retry).assertIsEnabled()
        }
    }

    private fun openSettings() {
        app.fixtureReady.countDown()
        waitDesc("Settings")
        compose.openChatListSettings()
    }

    private fun openRecoveryFailure(reason: String, selectedModel: String? = null) {
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                RecoveryApiFixture.input(selectedModel = selectedModel),
                RecoveryApiFixture.failure(reason),
            ),
        )
        app.fixtureReady.countDown()
        awaitClick("Personal chat")
    }

    @Test
    fun claudeTermsActionOpensClaudeAndReportsBrowserFailureInTheConversation() {
        openRecoveryFailure("terms_acceptance_required")
        await("Open Claude")
        assertCustomTabAndBrowserError(text("Open Claude"), "https://claude.ai")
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
        text(account).assertIsEnabled().performClick()
        waitIdle("Account switch failure reaches the pane") {
            settings.uiState.value.actionFailures.isNotEmpty()
        }
        val rejected = str(SettingsR.string.settings_account_switch_failed)
        val refresh = str(SettingsR.string.settings_accounts_update_failed)
        shown(rejected)
        absent(refresh)
        advance(5_000)
        absent(rejected, refresh)
        clickBack()
        openSection("Subscriptions")
        awaitShown(refresh)
        advance(5_000)
        absent(refresh)
        shown(account)
        clickBack()
        app.failAccounts.set(false)
        openSection("Subscriptions")
        shown(account)
        absent(refresh)
    }

    @Test
    fun openModelAccountsFromReconnectFailureCardReturnsDirectlyWithDraftIntact() {
        app.settings.onlyGoogleAi = true
        compose.withKeyboardInput {
            openRecoveryFailure("reconnect_required")
            await("Open Subscriptions")
            val settingsModel = settingsModel()
            awaitMainIdle("Conversation debug switch read settles") {
                app.settings.featureSwitchReads.get() > 0 &&
                    settingsModel.uiState.value.conversationOptions.value?.debug == false
            }
            val readsBefore = app.settings.featureSwitchReads.get()
            tag("message_input").performTextInput("Draft to preserve")
            text("Open Subscriptions").performClick()
            await("google-personal@example.com")
            absent("No subscriptions connected")
            shown("Google AI")
            assertEquals(readsBefore, app.settings.featureSwitchReads.get())
            clickBack()
            val openAction = text("Open Subscriptions").assertIsDisplayed().assertIsNotFocused()
            shown("Draft to preserve")
            absent("Default model")
            openAction.focus().assertIsFocused().press(Key.Enter)
            await("google-personal@example.com")
            pressBack()
            waitExists(hasText("Open Subscriptions") and isFocused())
            shown("Draft to preserve")
            clickBack()
            waitDesc("Settings")
            compose.openChatListSettings()
            openSection("Subscriptions")
            await("google-personal@example.com")
            clickBack()
            shown("Default model")
            absent(str(SettingsR.string.settings_developer_options))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun switchingModelAccountInSettingsRefreshesUsageLimitCardOnBack() {
        app.settings.onlyGoogleAi = true
        app.settings.resetRemainingWeekByAccount[SettingsApiFixture.primaryGoogleAiAccount] = 0
        app.settings.resetRemainingWeekByAccount[SettingsApiFixture.alternateGoogleAiAccount] = 0
        fun withNeon(wire: String) =
            wire.replace(""""selectedModel":null""", """"selectedModel":"gemini-4-neon"""")
        val selectedPersonal = withNeon(chatEventWire())
        val modelSelectedEvent =
            withNeon(
                chatEventWire(
                    id = "88888888-8888-4888-8888-888888888888",
                    seq = 24,
                    kind = "model_selection_updated",
                ),
            )
        app.transport.events = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong()
            when {
                since == null -> jsonResponse("""{"events":[$selectedPersonal],"hasMore":false}""")
                since < 24L -> jsonResponse("""{"events":[$modelSelectedEvent],"hasMore":false}""")
                else -> jsonResponse("""{"events":[],"hasMore":false}""")
            }
        }
        val neonCatalog = modelCatalog("gemini-4-neon", "Gemini 4 Neon", "antigravity")
        interceptCommands { request ->
            if (request.requestUrl?.encodedPath == "/api/v2/models") jsonResponse(neonCatalog)
            else null
        }
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(RecoveryApiFixture.input(), RecoveryApiFixture.failure("usage_limit")),
        )
        app.fixtureReady.countDown()
        await("Personal chat")
        compose.runOnIdle {
            val chats = sessionReady()?.chats
            if (chats != null) chats.refresh()
        }
        waitIdle("Selected model synced on Personal chat") {
            sessionReady()
                ?.chats
                ?.uiState
                ?.value
                ?.threads
                ?.firstOrNull { it.id == CHAT_PERSONAL }
                ?.selectedModel == "gemini-4-neon"
        }
        text("Personal chat").performClick()
        await("google-personal@example.com")
        absent("google-work@example.com")
        compose.openChatListSettings()
        openSection("Subscriptions")
        await("google-work@example.com")
        // One card per account puts the second Google AI account below the fold.
        text("google-work@example.com").performScrollTo().assertIsEnabled().performClick()
        waitIdle("Google AI account switch confirmed") {
            app.settings.activeGoogleAiAccount == SettingsApiFixture.alternateGoogleAiAccount
        }
        clickBack(2)
        await("google-work@example.com")
        absent("google-personal@example.com")
    }

    @Test
    fun debugSwitchEnabledOpensDeveloperOptionsRestoresFocusAndExitsWhenRevoked() {
        val commitSha =
            app.assets.open("build_commit_sha.txt").bufferedReader().use { it.readLine() }
        app.settings.enabledFeatureSwitches = listOf("_debug")
        compose.withKeyboardInput {
            openSettings()
            val model = settingsModel()
            awaitMainIdle("Debug option read enables Developer options") {
                model.uiState.value.conversationOptions.value?.debug == true
            }
            val developerRow = hasText(str(SettingsR.string.settings_developer_options))
            waitExists(developerRow)
            node(developerRow).performScrollTo().focus().assertIsFocused().press(Key.Enter)
            await(str(SettingsR.string.settings_developer_build_commit))
            shown(commitSha)
            text("Push diagnostics").performScrollTo().assertIsDisplayed()
            text("Registration result").performScrollTo().assertIsDisplayed()
            text("Push handling").performScrollTo().assertIsDisplayed()
            clickBack()
            waitExists(developerRow and isFocused())
            node(developerRow).assertIsFocused().press(Key.Enter)
            await(commitSha)
            app.settings.enabledFeatureSwitches = emptyList()
            compose.runOnIdle {
                model.visible(null)
                model.visible(SettingsDestination.DeveloperOptions)
            }
            awaitMainIdle("Revoked debug switch refreshes to disabled") {
                model.uiState.value.conversationOptions.value?.debug == false
            }
            await(str(SettingsR.string.settings_default_model))
            node(developerRow).assertDoesNotExist()
            absent(commitSha)
        }
    }

    @Test
    fun searchFiltersDynamicCatalogAndResetCancellationKeepsServerSettings() {
        app.settings.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        compose.withKeyboardInput {
            openFeatureSwitches(keyboard = true)
            desc("Search feature switches").performTextInput("future")
            text("futureFeature").assertExists()
            absent("_debug")
            desc("Clear search").performClick()
            desc("Search feature switches").assertIsFocused()
            text("_debug").assertExists()
            text("Maintainer: All maintainers").performScrollTo().performClick()
            text("liangyou@okou.ai").performClick()
            absent("_debug")
            text("futureFeature").assertExists()
            desc("More actions").performClick()
            text("Reset all").performClick()
            shown("Reset all feature switches?")
            text("Cancel").performClick()
            assertEquals(0, app.settings.featureResets.get())
            clickBack()
            text("Build commit").assertExists()
            text("Push diagnostics").assertExists()
            waitExists(hasText("Feature switches") and isFocused())
            clickBack()
            waitExists(hasText("Developer options") and isFocused())
        }
    }

    @Test
    fun failedSaveShowsTheSettingsSnackbarAndRestoresBothControls() {
        app.settings.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        openFeatureSwitches()
        app.settings.featureWriteStatus = 503
        val row = text("futureFeature").performScrollTo()
        row.assertIsOff().performClick()
        await("Couldn’t confirm the feature switch changes.")
        row.assertIsOff().assertIsEnabled()
        desc("More actions").performClick()
        text("Reset all").assertIsEnabled()
        assertEquals(listOf(mapOf("futureFeature" to true)), app.settings.featureWrites.toList())
    }

    @Test
    fun debugDisableRequiresConfirmationThenLeavesBothDeveloperDestinations() {
        app.settings.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
        openFeatureSwitches()
        text("_debug").performScrollTo().performClick()
        shown("Turn off Developer options?")
        shown(
            "Developer options will disappear from Settings. You can’t turn them back on in the app.",
        )
        text("Cancel").performClick()
        assertEquals(emptyList<Map<String, Boolean>>(), app.settings.featureWrites.toList())
        text("_debug").performScrollTo().performClick()
        text("Turn off").performClick()
        await("Default model")
        absent("Developer options")
        assertEquals(listOf(mapOf("_debug" to false)), app.settings.featureWrites.toList())
    }

    private fun openFeatureSwitches(keyboard: Boolean = false) {
        fun activate(label: String) {
            val row = text(label).performScrollTo()
            if (keyboard) row.focus().assertIsFocused().press(Key.Enter) else row.performClick()
        }
        openSettings()
        await("Developer options")
        activate("Developer options")
        await("Build commit")
        activate("Feature switches")
        await("futureFeature")
    }
}
