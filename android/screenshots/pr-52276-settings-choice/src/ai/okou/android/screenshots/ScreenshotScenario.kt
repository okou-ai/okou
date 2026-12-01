package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.awaitKeyboardFocus
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun defaultModelSeparatesFocusFromActivation() = settings { fixture, _ ->
        openPicker(R.string.settings_default_model)
        val saved = "GPT 5.6 Sol"
        val auto = app.getString(R.string.settings_auto_model)
        device.awaitKeyboardFocus(label(saved))
        ScreenshotCapture.capture("model-selected.png")
        check(device.pressDPadUp())
        device.awaitKeyboardFocus(label(auto))
        check(fixture.writes.isEmpty())
        ScreenshotCapture.capture("model-browse.png")
        check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
        check(device.wait(object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice) = fixture.writes.isNotEmpty()
        }, 10_000))
        check(fixture.writes.single()["selectedModel"] == JsonNull)
        device.awaitKeyboardFocus(label(auto))
    }

    @Test
    fun displayModeReturnsFocusAfterActivation() = settings { _, writes ->
        val title = app.getString(R.string.appearance)
        val light = app.getString(R.string.appearance_light)
        val dark = app.getString(R.string.appearance_dark)
        openPicker(R.string.appearance)
        device.awaitKeyboardFocus(label(light))
        ScreenshotCapture.capture("appearance-selected.png")
        check(device.pressDPadDown())
        device.awaitKeyboardFocus(label(dark))
        check(writes.get() == 0)
        ScreenshotCapture.capture("appearance-browse.png")
        check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
        device.awaitKeyboardFocus(label(title))
        check(device.wait(object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice) = writes.get() > 0
        }, 10_000))
        check(writes.get() == 1)
    }

    private fun label(text: String) = By.pkg(app.packageName).text(text)

    private fun openPicker(resource: Int) {
        val title = app.getString(resource)
        val selector = label(title)
        if (!device.hasObject(selector)) {
            val scroll = checkNotNull(device.wait(
                Until.findObject(By.pkg(app.packageName).scrollable(true)), 10_000
            ))
            scroll.scrollUntil(Direction.DOWN, Until.findObject(selector))
        }
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing picker $title" }
        instrumentation.setInTouchMode(false)
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.text?.toString() == title) {
                return generateSequence(node) { it.parent }.firstOrNull { it.isFocusable }
            }
            return (0 until node.childCount).firstNotNullOfOrNull { index ->
                node.getChild(index)?.let(::find)
            }
        }
        val node = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow?.let(::find)) {
            "Missing focus target for $title"
        }
        check(node.isFocused || node.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
        device.awaitKeyboardFocus(selector)
        check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
    }

    private fun settings(content: (DefaultModelApiFixture, AtomicInteger) -> Unit) {
        val auth = app.authentication as TestAuthentication
        val previousSession = auth.state.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val previousWrite = app.preferenceWrite
        val storedPreferences = app.snapshotApiPreferences()
        ChatListApiFixture().use { api ->
            val fixture = DefaultModelApiFixture(api)
            SettingsApiFixture(api)
            val writes = AtomicInteger()
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                app.preferenceWrite = { _, save ->
                    save().also { writes.incrementAndGet() }
                }
                auth.state.value = testAuthenticationState(user = "settings-choice-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    device.openChatListSettings(app)
                    content(fixture, writes)
                }
            } finally {
                auth.state.value = previousSession
                app.chatService = previousChat
                app.recoveryService = previousRecovery
                app.initialPreferences = previousPreferences
                app.preferenceWrite = previousWrite
                app.restoreApiPreferences(storedPreferences)
                instrumentation.resetInTouchMode()
            }
        }
    }
}
