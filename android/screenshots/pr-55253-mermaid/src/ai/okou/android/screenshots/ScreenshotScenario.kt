package ai.okou.android.screenshots

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.chatListRegion
import ai.okou.android.conversationMermaidExamples
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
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
    fun capturesNewDiagramsFromSavedRepliesInBothAppearances() {
        val originalService = app.chatService
        val originalPreferences = app.snapshotApiPreferences()
        val originalLocales = AppCompatDelegate.getApplicationLocales()
        val auth = app.authentication as TestAuthentication
        val originalAuth = auth.state.value
        val originalSize = overrideValue("size")
        val originalDensity = overrideValue("density")
        val originalFontScale = device.executeShellCommand("settings get system font_scale").trim()
        val originalNight =
            device.executeShellCommand("cmd uimode night").substringAfter(": ").trim()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)

        ChatListApiFixture().use { fixture ->
            try {
                device.executeShellCommand("wm size 412x892")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 1.0")
                app.chatService = fixture.service
                for (dark in listOf(false, true)) {
                    device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
                    for (family in listOf("er", "xy", "pie", "gantt")) {
                        val user = "mermaid-${UUID.randomUUID()}"
                        val preferences =
                            testPreferences()
                                .copy(
                                    locale = UserPreferencesLocale.ZH_HANS,
                                    theme =
                                        if (dark) UserPreferencesTheme.DARK
                                        else UserPreferencesTheme.LIGHT,
                                )
                        val scope = Triple(BuildConfig.API_ORIGIN, user, "org-a")
                        app.restoreApiPreferences(originalPreferences + (scope to preferences))
                        auth.state.value = testAuthenticationState(user = user)
                        fixture.setHistoryEvents(CHAT_PERSONAL, history(family))
                        val image = "${if (dark) "dark" else "light"}-$family"
                        ActivityScenario.launch(MainActivity::class.java).use { activity ->
                            try {
                                capture(activity, image, dark)
                            } catch (error: Exception) {
                                runCatching { ScreenshotCapture.capture("diagnostic-$image.png") }
                                    .exceptionOrNull()
                                    ?.let(error::addSuppressed)
                                runCatching {
                                        TestStorage().openOutputFile("diagnostic-$image.xml").use {
                                            device.dumpWindowHierarchy(it)
                                        }
                                    }
                                    .exceptionOrNull()
                                    ?.let(error::addSuppressed)
                                throw error
                            }
                        }
                    }
                }
            } finally {
                auth.state.value = originalAuth
                app.chatService = originalService
                app.restoreApiPreferences(originalPreferences)
                instrumentation.runOnMainSync {
                    AppCompatDelegate.setApplicationLocales(originalLocales)
                }
                device.executeShellCommand("cmd uimode night $originalNight")
                device.executeShellCommand("wm size ${originalSize ?: "reset"}")
                device.executeShellCommand("wm density ${originalDensity ?: "reset"}")
                device.executeShellCommand(
                    if (originalFontScale == "null") "settings delete system font_scale"
                    else "settings put system font_scale $originalFontScale",
                )
                cache.restore()
            }
        }
    }

    private fun capture(activity: ActivityScenario<MainActivity>, image: String, dark: Boolean) {
        device.awaitChatList(app)
        val chatTitle = By.text("Personal chat")
        val chatRow = By.pkg(app.packageName).clickable(true).hasDescendant(chatTitle)
        navigation.reveal(chatListRegion(app), chatRow, requireFullAction = true).click()
        val diagram = By.pkg(app.packageName).desc("Mermaid 图表")
        val chartButton = By.pkg(app.packageName).clickable(true).hasDescendant(By.copy(diagram))
        val sourceToggle = By.pkg(app.packageName).text("查看源码")
        navigation.await(sourceToggle)
        val chart = navigation.await(chartButton) { it.isEnabled }
        check(!device.hasObject(By.pkg(app.packageName).text("暂时无法渲染此图表")))
        check(chart.visibleBounds.height() in 48..240) {
            "Unexpected preview height ${chart.visibleBounds}"
        }
        val night = AtomicInteger()
        activity.onActivity {
            night.set(it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        }
        val expected = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        check(night.get() == expected) { "Unexpected appearance for $image" }
        ScreenshotCapture.capture("$image.png")
        if (image == "dark-pie") {
            chart.click()
            navigation.await(diagram) {
                !device.hasObject(chartButton) && !device.hasObject(sourceToggle)
            }
            ScreenshotCapture.capture("dark-pie-viewer.png")
            device.pressBack()
            navigation.await(By.copy(chartButton).focused(true))
        }
    }

    private fun history(family: String): List<String> {
        val prompt = "展示一张中文图表。"
        val markdown = "```mermaid\n${conversationMermaidExamples.getValue(family)}\n```"
        return listOf(
            historyEventWire(
                "55253000-0000-4000-8000-000000000001",
                1,
                type = "input.prompt",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(prompt)}}]}}""",
                createdAt = Instant.now().toString(),
            ),
            historyEventWire(
                "55253000-0000-4000-8000-000000000002",
                2,
                payload = """{"content":${JsonPrimitive(markdown)}}""",
            ),
            historyEventWire(
                "55253000-0000-4000-8000-000000000003",
                3,
                type = "run.completed",
                payload = "null",
            ),
        )
    }

    private fun overrideValue(setting: String): String? =
        device
            .executeShellCommand("wm $setting")
            .lineSequence()
            .firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")
            ?.trim()
}
