package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.chat.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)

    @Test
    fun outcomes() {
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val previousChat = app.chatService
        val previousComposer = app.composerService
        val previousPreferences = app.snapshotApiPreferences()
        val initial = app.initialPreferences
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val scale = device.executeShellCommand("settings get system font_scale").trim()
        try {
            capture("rejected", UserPreferencesTheme.LIGHT, "rejected.png")
            capture("revoked", UserPreferencesTheme.DARK, "revoked.png")
            capture("queued", UserPreferencesTheme.LIGHT, "queued.png")
            device.executeShellCommand("wm density 480")
            device.executeShellCommand("wm size 1080x1392")
            capture("revoked", UserPreferencesTheme.LIGHT, "sheet.png")
            device.executeShellCommand("wm size 960x3200")
            device.executeShellCommand("settings put system font_scale 2.0")
            capture("rejected", UserPreferencesTheme.DARK, "narrow.png")
        } catch (failure: Throwable) {
            runCatching {
                ScreenshotCapture.capture("failure.png")
                device.dumpWindowHierarchy(System.out)
            }
            throw failure
        } finally {
            device.executeShellCommand(
                "settings put system font_scale " + (scale.toFloatOrNull() ?: 1f),
            )
            device.executeShellCommand("wm density reset")
            device.executeShellCommand("wm size reset")
            app.chatService = previousChat
            app.composerService = previousComposer
            app.initialPreferences = initial
            auth.state.value = oldAuth
            app.restoreApiPreferences(previousPreferences)
            cache.restore()
        }
    }

    private fun capture(status: String, theme: UserPreferencesTheme, name: String) {
        BankingApiFixture(simulateHistory = false).use { api ->
            val auth = app.authentication as TestAuthentication
            api.status = bankingStatusFixture(granted = true)
            api.composer.chats.historyReply = bankingBlock.originalUrl
            val key = BankingCardKey.forCard(bankingRequest, "output/0", bankingBlock.originalUrl)
            api.composer.inputs[key.clientEventId] =
                JsonObject(mapOf("threadId" to JsonPrimitive(CHAT_PERSONAL)))
            if (status == "revoked") {
                // A cached queue acknowledgement precedes the persisted cancellation.
                api.composer.inputDisposition = "queued"
                api.composer.chats.setHistoryEvents(
                    CHAT_PERSONAL,
                    listOf(
                        historyEventWire(
                            "input",
                            17,
                            type = "input.prompt",
                            payload =
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello history"}]}}""",
                        ),
                        historyEventWire(
                            "output",
                            23,
                            payload = """{"content":${JsonPrimitive(bankingBlock.originalUrl)}}""",
                        ),
                        historyEventWire("end", 27, type = "run.completed", payload = "null"),
                        historyEventWire(
                            key.clientEventId,
                            30,
                            type = "input.prompt",
                            payload =
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Continue"}]}}""",
                            run = null,
                        ),
                        historyEventWire(
                            type = "control.revoke",
                            payload = "null",
                            run = null,
                            revoke = key.clientEventId,
                        ),
                    ),
                )
            } else {
                api.composer.inputDisposition = status
            }
            app.chatService = api.composer.service
            app.composerService = api.composer.service
            app.initialPreferences = testPreferences().copy(theme = theme)
            auth.state.value = testAuthenticationState(user = "followup-" + UUID.randomUUID())
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                device.awaitChatList(app)
                val row =
                    By.pkg(app.packageName).clickable(true).hasDescendant(By.text("Personal chat"))
                val item = By.pkg(app.packageName).clickable(true).text("Personal chat")
                navigation.await(By.pkg(app.packageName).text("Personal chat"))
                navigation
                    .reveal(
                        chatListRegion(app),
                        if (device.hasObject(item)) item else row,
                        requireFullAction = true,
                    )
                    .click()
                val outcome =
                    when (status) {
                        "rejected" -> "Follow-up rejected"
                        "revoked" -> "Follow-up revoked"
                        else -> "Follow-up sent"
                    }
                navigation.await(By.pkg(app.packageName).text(outcome))
                instrumentation.waitForIdleSync()
                check(!device.hasObject(By.pkg(app.packageName).text("Continue")))
                check(
                    api.composer.requests.none {
                        it.method == "POST" && it.requestUrl?.encodedPath == "/api/chat/events"
                    },
                )
                check(api.requests.all { it.method == "GET" })
                if (name == "sheet.png") {
                    navigation.await(By.pkg(app.packageName).text("Manage").enabled(true)).click()
                    navigation.await(By.pkg(app.packageName).text("Cancel"))
                    navigation.await(By.pkg(app.packageName).text(outcome))
                    device.pressKeyCode(android.view.KeyEvent.KEYCODE_TAB)
                    instrumentation.waitForIdleSync()
                    check(!device.hasObject(By.pkg(app.packageName).text("Continue")))
                }
                ScreenshotCapture.capture(name)
            } catch (failure: Throwable) {
                runCatching {
                    ScreenshotCapture.capture("diagnostic.png")
                    device.dumpWindowHierarchy(System.out)
                }
                throw failure
            } finally {
                scenario.close()
            }
        }
    }
}
