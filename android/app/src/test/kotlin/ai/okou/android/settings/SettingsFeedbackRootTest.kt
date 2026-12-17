package ai.okou.android.settings

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.PredictiveBackGesture
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.chatEventWire
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.jsonResponse
import ai.okou.android.openChatListSettings
import android.content.Intent
import android.os.Looper
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class SettingsFeedbackApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val settings = SettingsApiFixture(transport)
    internal val failAccounts = AtomicBoolean(false)

    override fun onCreate() {
        val original = transport.commandResponse
        transport.commandResponse = { request ->
            if (
                failAccounts.get() &&
                    request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions"
            )
                jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Unavailable"}}""")
                    .setResponseCode(400)
            else original(request)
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
class SettingsFeedbackRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @After
    fun closeTransport() {
        val app = compose.activity.application as SettingsFeedbackApplication
        compose.activityRule.scenario.close()
        app.transport.close()
    }

    @Test
    fun backDuringChildEntryRestoresTheOriginatingSettingsRow() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
            compose.openChatListSettings()
            val row = compose.onNodeWithText("Account and security").performScrollTo()
            row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            compose.mainClock.autoAdvance = false
            row.performKeyInput { pressKey(Key.Enter) }
            compose.mainClock.advanceTimeBy(128)
            compose.onNodeWithText("Manage account on Web").assertExists()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.mainClock.autoAdvance = true
            row.assertIsFocused()
        } finally {
            compose.mainClock.autoAdvance = true
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun failedCreditRefreshShowsTheLastLoadedBalance() {
        val app = compose.activity.application as SettingsFeedbackApplication
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        val creditEntry = compose.onNodeWithText("Credit balance")
        creditEntry.performScrollTo().performClick()
        val balance = hasText("860")
        compose.waitUntilExactlyOneExists(balance, 10_000)
        compose.onNode(balance).assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        app.settings.usagePackStatus = 400
        creditEntry.performScrollTo().performClick()

        val failure = hasText("Couldn’t refresh the balance. Showing the last loaded balance.")
        compose.waitUntilExactlyOneExists(failure, 10_000)
        compose.onNode(failure).assertIsDisplayed()
        compose.onNode(balance).assertIsDisplayed()
    }

    @Test
    fun settingsWebActionsUseCustomTabsAndShowFailureInTheirChildPages() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        val pages =
            listOf(
                Triple("Model accounts", "Manage model accounts on Web", "model"),
                Triple("Credit balance", "View credit details on Web", "usage"),
                Triple("Account and security", "Manage account on Web", "preference"),
            )
        val activity = shadowOf(compose.activity)
        val application = shadowOf(compose.activity.application)
        val error = compose.onNodeWithText("Couldn’t open a browser.")
        for ((page, action, section) in pages) {
            compose.onNodeWithText(page).performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText(action), 10_000)
            val open = compose.onNodeWithText(action).performScrollTo()
            open.performClick()
            val intent = checkNotNull(activity.nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(
                BuildConfig.WEB_ORIGIN.toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("settings", section)
                    .build()
                    .toString(),
                intent.dataString,
            )
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
            error.assertDoesNotExist()

            compose.runOnIdle { application.checkActivities(true) }
            try {
                open.performClick()
                error.assertIsDisplayed()
                open.assertIsEnabled()
            } finally {
                compose.runOnIdle { application.checkActivities(false) }
            }
            compose.onNodeWithContentDescription("Back").performClick()
            error.assertDoesNotExist()
        }
    }

    @Test
    fun recoveryCreditsOpensNativeBalanceAndReturnsToTheFailure() {
        openRecoveryFailure("insufficient_credits")
        compose.waitUntilExactlyOneExists(hasText("Open Credits"), 10_000)
        compose.waitUntilExactlyOneExists(hasText("2,400"), 10_000)
        compose.onNodeWithText("Open Credits").performClick()
        compose.waitUntilExactlyOneExists(hasText("Credit balance"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Out of Okou credits").assertIsDisplayed()
    }

    @Test
    fun recoveryNewChatReturnsToTheSourceDraft() {
        openRecoveryFailure("context_window_exceeded")
        compose.waitUntilExactlyOneExists(hasText("This chat is too long"), 10_000)
        compose.onNodeWithTag("message_input").performTextInput("Source draft")
        compose
            .onNode(hasText("New chat") and hasAnyAncestor(hasTestTag("conversation")))
            .performClick()
        compose.onNodeWithText("This chat is too long").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        val back = PredictiveBackGesture(compose)
        back.assertSlides(compose.onNodeWithTag("message_input"))
        back.commit()
        compose.waitUntilExactlyOneExists(hasText("This chat is too long"), 10_000)
        compose.onNodeWithTag("message_input").assertTextContains("Source draft")
    }

    @Test
    fun unavailableModelOpensTheSharedPickerAndWaitsForAnEligibleSave() {
        val app = compose.activity.application as SettingsFeedbackApplication
        val saving = CountDownLatch(1)
        val release = CountDownLatch(1)
        val previous = app.transport.commandResponse
        app.transport.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/v2/models" ->
                    jsonResponse(
                        """{"preference":{"selectedModel":null,"serviceTier":null,"modelSettings":{},"selectedImageModel":null},"models":[{"id":"recovery-replacement","name":"Replacement model","shortName":"Replacement model","provider":"codex"}]}""",
                    )
                "/api/chat-threads/$CHAT_PERSONAL/model-selection" -> {
                    saving.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(204)
                }
                else -> previous(request)
            }
        }
        val retry = hasText("Retry", ignoreCase = false)
        try {
            openRecoveryFailure("unsupported_model", selectedModel = "auto")
            compose.waitUntilExactlyOneExists(hasText("Change model"), 10_000)
            compose.onNode(retry).assertDoesNotExist()
            compose.onNodeWithText("Change model").performClick()
            compose.onNodeWithTag("model-picker").assertIsDisplayed()
            compose.waitUntilExactlyOneExists(hasText("Replacement model"), 10_000)
            compose.onNodeWithText("Replacement model").performClick()
            compose.waitUntil("Model selection request started", 10_000) { saving.count == 0L }
            compose
                .onNode(
                    hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")),
                )
                .performClick()
            compose.onNodeWithTag("model-picker").assertDoesNotExist()
            compose.onNode(retry).assertDoesNotExist()
            release.countDown()
            compose.waitUntilExactlyOneExists(retry, 10_000)
            compose.onNode(retry).assertIsEnabled()
        } finally {
            release.countDown()
        }
    }

    private fun openRecoveryFailure(reason: String, selectedModel: String? = null) {
        val app = compose.activity.application as SettingsFeedbackApplication
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                RecoveryApiFixture.input(selectedModel = selectedModel),
                RecoveryApiFixture.failure(reason),
            ),
        )
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
    }

    @Test
    fun claudeTermsActionOpensClaudeAndReportsBrowserFailureInTheConversation() {
        val app = compose.activity.application as SettingsFeedbackApplication
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                RecoveryApiFixture.input(),
                RecoveryApiFixture.failure("terms_acceptance_required"),
            ),
        )
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntilExactlyOneExists(hasText("Open Claude"), 10_000)
        val open = compose.onNodeWithText("Open Claude")
        open.performClick()
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://claude.ai", intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))

        val application = shadowOf(app)
        compose.runOnIdle { application.checkActivities(true) }
        try {
            open.performClick()
            compose.onNodeWithText("Couldn’t open a browser.").assertIsDisplayed()
            open.assertIsEnabled()
        } finally {
            compose.runOnIdle { application.checkActivities(false) }
        }
    }

    @Test
    fun rejectedAccountSwitchShowsOneNoticeUntilAnOrdinaryRefresh() {
        val app = compose.activity.application as SettingsFeedbackApplication
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.onNodeWithText("Model accounts").performScrollTo().performClick()
        val account = hasText("work@example.com")
        compose.waitUntilExactlyOneExists(account, 10_000)
        val settings = compose.runOnIdle {
            checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready,
                )
                .settings
        }
        app.settings.activationStatus = 400
        app.failAccounts.set(true)
        compose.onNode(account).assertIsEnabled().performClick()
        compose.waitUntil("Account switch failure reaches the pane", 10_000) {
            compose.runOnIdle { settings.uiState.value.actionFailures.isNotEmpty() }
        }

        val rejected =
            compose.onNodeWithText(app.getString(SettingsR.string.settings_account_switch_failed))
        val refresh =
            compose.onNodeWithText(app.getString(SettingsR.string.settings_accounts_update_failed))
        rejected.assertIsDisplayed()
        refresh.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_000)
        rejected.assertDoesNotExist()
        refresh.assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Model accounts").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(
            hasText(app.getString(SettingsR.string.settings_accounts_update_failed)),
            10_000,
        )
        refresh.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_000)
        refresh.assertDoesNotExist()
        compose.onNode(account).assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        app.failAccounts.set(false)
        compose.onNodeWithText("Model accounts").performScrollTo().performClick()
        compose.onNode(account).assertIsDisplayed()
        refresh.assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun openModelAccountsFromReconnectFailureCardReturnsDirectlyWithDraftIntact() {
        val app = compose.activity.application as SettingsFeedbackApplication
        app.settings.onlyGoogleAi = true
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                RecoveryApiFixture.input(),
                RecoveryApiFixture.failure("reconnect_required"),
            ),
        )
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
            compose.onNodeWithText("Personal chat").performClick()
            compose.waitUntilExactlyOneExists(hasText("Open Model accounts"), 10_000)
            val settingsModel = compose.runOnIdle {
                checkNotNull(
                        ViewModelProvider(compose.activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready,
                    )
                    .settings
            }
            compose.waitUntil("Conversation debug switch read settles", 10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                app.settings.featureSwitchReads.get() > 0 &&
                    settingsModel.uiState.value.conversationOptions.value?.debug == false
            }
            val readsBeforeModelAccounts = app.settings.featureSwitchReads.get()
            compose.onNodeWithTag("message_input").performTextInput("Draft to preserve")

            compose.onNodeWithText("Open Model accounts").performClick()
            compose.waitUntilExactlyOneExists(hasText("google-personal@example.com"), 10_000)
            compose.onNodeWithText("No model accounts connected").assertDoesNotExist()
            compose.onNodeWithText("Google AI").assertIsDisplayed()
            assertEquals(readsBeforeModelAccounts, app.settings.featureSwitchReads.get())

            compose.onNodeWithContentDescription("Back").performClick()
            val openAction =
                compose
                    .onNodeWithText("Open Model accounts")
                    .assertIsDisplayed()
                    .assertIsNotFocused()
            compose.onNodeWithText("Draft to preserve").assertIsDisplayed()
            compose.onNodeWithText("Default model").assertDoesNotExist()

            openAction.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            openAction.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilExactlyOneExists(hasText("google-personal@example.com"), 10_000)
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntilExactlyOneExists(
                hasText("Open Model accounts") and isFocused(),
                10_000,
            )
            compose.onNodeWithText("Draft to preserve").assertIsDisplayed()

            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
            compose.openChatListSettings()
            compose.onNodeWithText("Model accounts").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("google-personal@example.com"), 10_000)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Default model").assertIsDisplayed()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun switchingModelAccountInSettingsRefreshesUsageLimitCardOnBack() {
        val app = compose.activity.application as SettingsFeedbackApplication
        app.settings.onlyGoogleAi = true
        app.settings.resetRemainingWeekByAccount[SettingsApiFixture.primaryGoogleAiAccount] = 0
        app.settings.resetRemainingWeekByAccount[SettingsApiFixture.alternateGoogleAiAccount] = 0
        val selectedPersonal =
            chatEventWire()
                .replace(
                    """"selectedModel":null""",
                    """"selectedModel":"gemini-4-neon"""",
                )
        val modelSelectedEvent =
            chatEventWire(
                    id = "88888888-8888-4888-8888-888888888888",
                    seq = 24,
                    kind = "model_selection_updated",
                )
                .replace(
                    """"selectedModel":null""",
                    """"selectedModel":"gemini-4-neon"""",
                )
        app.transport.events = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong()
            when {
                since == null -> jsonResponse("""{"events":[$selectedPersonal],"hasMore":false}""")
                since < 24L -> jsonResponse("""{"events":[$modelSelectedEvent],"hasMore":false}""")
                else -> jsonResponse("""{"events":[],"hasMore":false}""")
            }
        }
        val previousCommand = app.transport.commandResponse
        app.transport.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/v2/models") {
                jsonResponse(
                    """{"preference":{"selectedModel":null,"serviceTier":null,"modelSettings":{},"selectedImageModel":null},"models":[{"id":"gemini-4-neon","name":"Gemini 4 Neon","shortName":"Gemini 4 Neon","provider":"antigravity"}]}""",
                )
            } else previousCommand(request)
        }
        app.transport.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                RecoveryApiFixture.input(),
                RecoveryApiFixture.failure("usage_limit"),
            ),
        )
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.runOnIdle {
            ViewModelProvider(compose.activity)[SessionModel::class.java]
                .uiState
                .value
                .ready
                ?.chats
                ?.refresh()
        }
        compose.waitUntil("Selected model synced on Personal chat", 10_000) {
            compose.runOnIdle {
                ViewModelProvider(compose.activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.chats
                    ?.uiState
                    ?.value
                    ?.threads
                    ?.firstOrNull { it.id == CHAT_PERSONAL }
                    ?.selectedModel == "gemini-4-neon"
            }
        }
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntilExactlyOneExists(hasText("google-personal@example.com"), 10_000)
        compose.onNodeWithText("google-work@example.com").assertDoesNotExist()

        compose.openChatListSettings()
        compose.onNodeWithText("Model accounts").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("google-work@example.com"), 10_000)
        compose.onNodeWithText("google-work@example.com").assertIsEnabled().performClick()
        compose.waitUntil("Google AI account switch confirmed", 10_000) {
            compose.runOnIdle {
                app.settings.activeGoogleAiAccount == SettingsApiFixture.alternateGoogleAiAccount
            }
        }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("google-work@example.com"), 10_000)
        compose.onNodeWithText("google-personal@example.com").assertDoesNotExist()
    }
}
