package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ChatChanges
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.UiModeManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun archivedAndSearchResultsWithNativeKeyboardAndLargeText() =
        withFixture(dark = false) { _, _ ->
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                device.awaitChatList(app)
                description(R.string.chat_filter).click()
                text(R.string.chat_archived).click()
                text(R.string.chat_empty_archived)
                text(R.string.chat_back_to_inbox)
                ScreenshotCapture.capture("01-archived-light.png")

                text(R.string.chat_back_to_inbox).click()
                openMessageSearch("Unmatched keyword")
                awaitIme(scenario)
                text(R.string.chat_search_no_messages)
                text(R.string.chat_search_all_types)
                ScreenshotCapture.capture("02-search-keyboard.png")

                device.executeShellCommand("settings put system font_scale 2.0")
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice): Boolean =
                                app.resources.configuration.fontScale == 2f
                        },
                        12_000,
                    ),
                )
                editor().click()
                awaitIme(scenario)
                text(R.string.chat_search_no_messages)
                text(R.string.chat_search_all_types)
                ScreenshotCapture.capture("03-search-large-text.png")

                device.executeShellCommand("wm size 412x660")
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) =
                                app.resources.configuration.screenHeightDp in 1..660
                        },
                        12_000,
                    ),
                )
                editor().click()
                awaitIme(scenario)
                text(R.string.chat_search_no_messages)
                val recovery =
                    By.pkg(app.packageName).text(app.getString(R.string.chat_search_all_types))
                item(recovery)
                check(device.findObjects(recovery).size == 1)
                ScreenshotCapture.capture("10-search-short-text-only.png")
                item(recovery).click()
                text(R.string.chat_search_no_results)
            }
        }

    @Test
    fun resourcesUseAWholePageIllustrationOnlyWhenEachSectionIsEmpty() =
        withFixture(dark = true) { fixture, realtime ->
            val artifacts = ArtifactApiFixture(fixture)
            artifacts.removedCatalogIds = artifacts.allItems.map { it.id }.toSet()
            artifacts.install()
            val respond = fixture.commandResponse
            fixture.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/chat-threads/$CHAT_PERSONAL/relations/children",
                    "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                        jsonResponse("""{"items":[]}""")
                    else -> respond(request)
                }
            }
            val id = UUID.randomUUID().toString()
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        id = id,
                        seq = 1,
                        type = "usage.recorded",
                        payload = "null",
                        run = null,
                    ),
                ),
            )
            ActivityScenario.launch(MainActivity::class.java).use {
                device.awaitChatList(app)
                item(By.pkg(app.packageName).text(artifacts.sourceTitle)).click()
                text(R.string.history_empty)
                ScreenshotCapture.capture("07-history-dark.png")
                description(R.string.chat_actions).click()
                text(R.string.chat_resources).click()
                text(R.string.chat_resources_empty)
                ScreenshotCapture.capture("04-resources-dark.png")

                val source =
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 2,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"source","kind":"slack"},{"type":"text","text":"Review the release"}]}}""",
                    )
                val previous =
                    historyEventWire(
                        id = id,
                        seq = 1,
                        type = "usage.recorded",
                        payload = "null",
                        run = null,
                    )
                fixture.setHistoryEvents(CHAT_PERSONAL, listOf(previous, source))
                realtime.invalidate(ChatChanges(messageThreads = setOf(CHAT_PERSONAL)))
                item(By.pkg(app.packageName).text("Slack"))
                text(R.string.artifact_empty)
                check(
                    device.wait(
                        Until.gone(
                            By.pkg(app.packageName)
                                .text(app.getString(R.string.chat_resources_empty)),
                        ),
                        12_000,
                    ),
                )
                ScreenshotCapture.capture("05-resources-mixed.png")
            }
        }

    @Test
    fun coldFailedSearchUsesTheReadFailureArtworkInDarkMode() =
        withFixture(dark = true) { fixture, _ ->
            fixture.searchMessages = { MockResponse().setResponseCode(400) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                device.awaitChatList(app)
                openMessageSearch("Unmatched keyword")
                awaitIme(scenario)
                device.pressBack()
                text(R.string.chat_list_first_load_failed)
                ScreenshotCapture.capture("06-search-failure-dark.png")
            }
        }

    private fun openMessageSearch(query: String) {
        description(R.string.chat_search_workspace).click()
        text(R.string.chat_search_messages).click()
        editor().click()
        editor().text = query
    }

    @Test
    fun emptyConnectorPanelKeepsItsManageAction() =
        withFixture(dark = false) { _, _ ->
            ConnectorApiFixture().use { connectors ->
                connectors.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
                connectors.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                connectors.removeAccount(CONNECTOR_SLACK_ACCOUNT)
                val previous = app.connectorService
                app.connectorService = connectors.service
                try {
                    ActivityScenario.launch(MainActivity::class.java).use {
                        device.awaitChatList(app)
                        text(R.string.composer_new).click()
                        description(R.string.chat_options_title).click()
                        text(R.string.connector_title).click()
                        text(R.string.connector_empty_connected)
                        text(R.string.chat_connector_manage)
                        ScreenshotCapture.capture("08-chat-connectors.png")
                    }
                } finally {
                    app.connectorService = previous
                }
            }
        }

    @Test
    fun modelAccountsKeepTheWorkspaceScopeAndConnectAction() =
        withFixture(dark = false) { fixture, _ ->
            fixture.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions")
                    jsonResponse("""{"subscriptions":[]}""")
                else null
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                device.awaitChatList(app)
                device.openChatListSettings(app)
                text(R.string.settings_model_accounts).click()
                text(R.string.settings_accounts_empty)
                text(R.string.settings_accounts_web_connect)
                ScreenshotCapture.capture("09-model-accounts.png")
            }
        }

    private fun awaitIme(scenario: ActivityScenario<MainActivity>) {
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean {
                        var visible = false
                        scenario.onActivity { activity ->
                            visible =
                                ViewCompat.getRootWindowInsets(activity.window.decorView)
                                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                        }
                        return visible
                    }
                },
                12_000,
            ),
        ) {
            "Keyboard did not become visible"
        }
    }

    private fun item(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 12_000)) { "Missing $selector" }

    private fun text(id: Int) = item(By.pkg(app.packageName).text(app.getString(id)))

    private fun description(id: Int) = item(By.pkg(app.packageName).desc(app.getString(id)))

    private fun editor() = item(By.pkg(app.packageName).clazz("android.widget.EditText"))

    private fun restoreSetting(namespace: String, name: String, value: String) {
        val command =
            if (value == "null") "settings delete $namespace $name"
            else "settings put $namespace $name $value"
        device.executeShellCommand(command)
    }

    private fun displayOverride(kind: String) =
        device
            .executeShellCommand("wm $kind")
            .lineSequence()
            .firstOrNull { it.startsWith("Override") }
            ?.substringAfter(": ")
            ?.trim() ?: "reset"

    private fun withFixture(
        dark: Boolean,
        test: (ChatListApiFixture, TestRealtimeService) -> Unit,
    ) {
        val size = displayOverride("size")
        val density = displayOverride("density")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val keyboard =
            device.executeShellCommand("settings get secure show_ime_with_hard_keyboard").trim()
        val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val night = mode.nightMode
        val auth = app.authentication as TestAuthentication
        val identity = auth.state.value
        val previousChat = app.chatService
        val previousComposer = app.composerService
        val previousControls = app.controlService
        val previousRealtime = app.realtimeService
        val previousSearch = app.searchService
        val previousRecovery = app.recoveryService
        val previousInitial = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        ChatListApiFixture().use { fixture ->
            val realtime = TestRealtimeService()
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.controlService = fixture.service
            app.realtimeService = realtime
            app.searchService = fixture.service
            app.recoveryService = fixture.service
            app.initialPreferences =
                testPreferences()
                    .copy(
                        theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                    )
            auth.state.value = testAuthenticationState(user = "content-empty-${UUID.randomUUID()}")
            try {
                mode.nightMode =
                    if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
                device.executeShellCommand("wm size 412x892")
                device.executeShellCommand("wm density 160")
                restoreSetting("system", "font_scale", "1.0")
                restoreSetting("secure", "show_ime_with_hard_keyboard", "1")
                test(fixture, realtime)
            } catch (error: Throwable) {
                runCatching { ScreenshotCapture.capture("diagnostic-content-empty.png") }
                throw error
            } finally {
                val restorations =
                    listOf(
                        runCatching { auth.state.value = identity },
                        runCatching { cache.restore() },
                        runCatching {
                            app.chatService = previousChat
                            app.composerService = previousComposer
                            app.controlService = previousControls
                            app.realtimeService = previousRealtime
                            app.searchService = previousSearch
                            app.recoveryService = previousRecovery
                            app.initialPreferences = previousInitial
                            app.restoreApiPreferences(preferences)
                        },
                        runCatching { mode.nightMode = night },
                        runCatching { device.executeShellCommand("wm size $size") },
                        runCatching { device.executeShellCommand("wm density $density") },
                        runCatching { restoreSetting("system", "font_scale", font) },
                        runCatching {
                            restoreSetting("secure", "show_ime_with_hard_keyboard", keyboard)
                        },
                    )
                restorations.forEach { it.getOrThrow() }
            }
        }
    }
}
