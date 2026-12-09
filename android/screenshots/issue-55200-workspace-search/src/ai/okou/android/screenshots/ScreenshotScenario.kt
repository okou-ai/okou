package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Rect
import android.view.WindowInsets
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val nav = ScreenshotNavigation(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test fun phone() = capture("phone", width = 400, font = 1f, dark = false)

    @Test fun wide() = capture("wide", width = 1120, font = 1f, dark = false)

    @Test
    fun compactLargeText() = capture("compact-large-text", width = 320, font = 2f, dark = true)

    private fun capture(name: String, width: Int, font: Float, dark: Boolean) {
        val auth = app.authentication as TestAuthentication
        val savedAuth = auth.state.value
        val savedService = app.chatService
        val savedPreferences = app.initialPreferences
        val savedApiPreferences = app.snapshotApiPreferences()
        val savedSize = overrideValue("wm size")
        val savedDensity = overrideValue("wm density")
        val savedFont = device.executeShellCommand("settings get system font_scale").trim()
        val density = if (width >= 1000) 1 else 2
        try {
            device.executeShellCommand("wm size ${width * density}x${800 * density}")
            device.executeShellCommand("wm density ${160 * density}")
            device.executeShellCommand("settings put system font_scale $font")
            app.restoreApiPreferences(emptyMap())
            app.initialPreferences =
                testPreferences()
                    .copy(
                        theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                    )
            ChatListApiFixture().use { fixture ->
                app.chatService = fixture.service
                auth.state.value =
                    testAuthenticationState(user = "search-capture-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        device.awaitChatList(app)
                        nav.await(By.pkg(app.packageName).text("Research"))
                        awaitLayout(scenario, width, font)
                        val search =
                            By.pkg(app.packageName)
                                .desc(app.getString(R.string.chat_search_workspace))
                        val closed = Rect(nav.await(search) { it.isClickable }.visibleBounds)
                        if (name == "phone") ScreenshotCapture.capture("phone-home.png")
                        nav.await(search) { it.isClickable }.click()
                        val editor = By.pkg(app.packageName).clazz("android.widget.EditText")
                        val searchInputLeft =
                            nav.await(editor.desc(app.getString(R.string.chat_search_workspace))) {
                                    it.visibleBounds.width() > closed.width()
                                }
                                .visibleBounds
                                .left
                        awaitIme(scenario, visible = true)
                        if (name == "phone") ScreenshotCapture.capture("phone-search-ime.png")
                        check(device.pressBack())
                        awaitIme(scenario, visible = false)
                        nav.await(By.pkg(app.packageName).text("Chats")).click()
                        val chatsInput =
                            nav.await(
                                By.pkg(app.packageName)
                                    .clazz("android.widget.EditText")
                                    .desc(app.getString(R.string.chat_search_chats)),
                            )
                        check(chatsInput.visibleBounds.left == searchInputLeft)
                        chatsInput.text = "personal"
                        nav.await(By.pkg(app.packageName).text("Personal chat"))
                        ScreenshotCapture.capture(
                            if (name == "phone") "phone-results.png" else "$name-search.png",
                        )
                        val back = By.pkg(app.packageName).desc(app.getString(R.string.back))
                        nav.await(back) { it.isClickable }.click()
                        device.awaitChatList(app)
                        nav.await(search) { it.isClickable && it.visibleBounds == closed }
                        if (name == "phone") ScreenshotCapture.capture("phone-returned.png")
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("$name-failure.png") }
                            .onFailure(failure::addSuppressed)
                        runCatching {
                                TestStorage().openOutputFile("$name-failure.xml").use {
                                    device.dumpWindowHierarchy(it)
                                }
                            }
                            .onFailure(failure::addSuppressed)
                        throw failure
                    }
                }
            }
        } finally {
            auth.state.value = savedAuth
            app.chatService = savedService
            app.initialPreferences = savedPreferences
            app.restoreApiPreferences(savedApiPreferences)
            device.executeShellCommand(
                if (savedFont.toFloatOrNull() == null) "settings delete system font_scale"
                else "settings put system font_scale $savedFont",
            )
            device.executeShellCommand("wm size ${savedSize ?: "reset"}")
            device.executeShellCommand("wm density ${savedDensity ?: "reset"}")
        }
    }

    private fun awaitLayout(scenario: ActivityScenario<MainActivity>, width: Int, font: Float) {
        awaitActivity(scenario) {
            resources.configuration.fontScale == font &&
                resources.configuration.screenWidthDp in (width - 24)..width
        }
    }

    private fun awaitIme(scenario: ActivityScenario<MainActivity>, visible: Boolean) {
        awaitActivity(scenario) {
            window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == visible
        }
    }

    private fun awaitActivity(
        scenario: ActivityScenario<MainActivity>,
        matches: MainActivity.() -> Boolean,
    ) {
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(value: UiDevice): Boolean {
                        var matched = false
                        scenario.onActivity { matched = it.matches() }
                        return matched
                    }
                },
                10_000,
            ),
        )
    }

    private fun overrideValue(command: String) =
        device
            .executeShellCommand(command)
            .lineSequence()
            .firstOrNull { it.startsWith("Override") }
            ?.substringAfter(": ")
            ?.trim()
}
