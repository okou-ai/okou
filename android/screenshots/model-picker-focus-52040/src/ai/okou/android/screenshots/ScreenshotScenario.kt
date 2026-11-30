package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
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
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val target = "Claude Sonnet 5"
    private val modelLabel = "GPT 6.2 Sol"

    @Test
    fun settingsKeepsKeyboardFocusWhenTheModelPickerBecomesCentered() {
        withModelFixture { models ->
            device.openChatListSettings(app)
            clickEnabled(text(app.getString(R.string.settings_default_model)))
            verifyResize(
                "settings",
                app.getString(R.string.settings_default_model),
                selected = modelLabel,
            ) {
                focusSelectedModel(modelLabel)
                check(device.pressDPadDown()) { "Could not inject Down from the selected model" }
                device.awaitKeyboardFocus(text(target))
            }
            check(models.writes.isEmpty()) { "Moving focus changed the saved default model" }
        }
    }

    @Test
    fun chatKeepsKeyboardFocusWhenTheModelPickerBecomesCentered() {
        withModelFixture {
            await(text("Personal chat")).click()
            await(By.pkg(app.packageName).desc(app.getString(R.string.chat_options_title))).click()
            clickEnabled(text(app.getString(R.string.chat_options_model)))
            verifyResize(
                "chat",
                app.getString(R.string.chat_options_model),
                selected = app.getString(R.string.settings_auto_model),
            ) {
                focusThroughTabOrder(target)
            }
        }
    }

    private fun verifyResize(prefix: String, title: String, selected: String, moveFocus: () -> Unit) {
        try {
            assertChoice(selected, checked = true)
            assertChoice(target, checked = false)
            instrumentation.setInTouchMode(false)
            moveFocus()
            assertChoice(target, checked = false)
            assertChoice(selected, checked = true)
            ScreenshotCapture.capture("$prefix-model-phone.png")

            device.executeShellCommand("wm size 2400x1600")
            waitFor("the centered model picker") {
                val width = device.displayWidth
                width >= 2300 &&
                    device.findObjects(text(title)).any { it.visibleBounds.left > width / 5 }
            }
            device.awaitKeyboardFocus(text(target))
            assertChoice(target, checked = false)
            assertChoice(selected, checked = true)
            ScreenshotCapture.capture("$prefix-model-wide.png")
        } catch (failure: Throwable) {
            try {
                ScreenshotCapture.capture("$prefix-model-failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
            throw failure
        }
    }

    private fun withModelFixture(test: (DefaultModelApiFixture) -> Unit) {
        val auth = app.authentication as TestAuthentication
        val previousSession = auth.state.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val storedPreferences = app.snapshotApiPreferences()
        val previousSize =
            Regex("Override size: (\\d+x\\d+)").find(device.executeShellCommand("wm size"))
                ?.groupValues?.get(1) ?: "reset"
        ChatListApiFixture().use { api ->
            val model = DefaultModelApiFixture(api, gptModel = "gpt-6.2-sol", gptLabel = modelLabel)
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                auth.state.value = testAuthenticationState(user = "model-focus-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    test(model)
                }
            } finally {
                auth.state.value = previousSession
                app.chatService = previousChat
                app.recoveryService = previousRecovery
                app.initialPreferences = previousPreferences
                try {
                    app.restoreApiPreferences(storedPreferences)
                } finally {
                    try {
                        instrumentation.resetInTouchMode()
                    } finally {
                        device.executeShellCommand("wm size $previousSize")
                    }
                }
            }
        }
    }

    private fun focusThroughTabOrder(label: String) {
        val selector = text(label)
        val focused = By.copy(selector).focused(true)
        val focusedParent = By.focused(true).hasChild(By.copy(selector))
        repeat(7) {
            if (device.hasObject(focused) || device.hasObject(focusedParent)) return
            check(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
            device.waitForIdle()
        }
        device.awaitKeyboardFocus(selector)
    }

    private fun focusSelectedModel(label: String) {
        var row: AccessibilityNodeInfo? = null
        waitFor("an enabled, selected radio row for $label") {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            row =
                root?.findAccessibilityNodeInfosByText(label)?.firstNotNullOfOrNull { node ->
                    if (node.text?.toString() != label || !node.isVisibleToUser) null
                    else generateSequence(node) { it.parent }.firstOrNull {
                        it.isCheckable && it.isChecked && it.isEnabled && it.isFocusable
                    }
                }
            row != null
        }
        val selected = checkNotNull(row)
        check(selected.isFocused || selected.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            "Could not give input focus to the selected model $label"
        }
        device.awaitKeyboardFocus(text(label))
    }

    private fun assertChoice(label: String, checked: Boolean) {
        waitFor("$label checked=$checked") {
            device.findObjects(text(label)).any { node ->
                generateSequence(node) { it.parent }.any { it.isCheckable && it.isChecked == checked }
            }
        }
    }

    private fun clickEnabled(selector: BySelector) {
        var target: UiObject2? = null
        waitFor("an enabled row matching $selector") {
            target = device.findObjects(selector).firstNotNullOfOrNull { node ->
                generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
            }
            target != null
        }
        checkNotNull(target).click()
    }

    private fun text(label: String) = By.pkg(app.packageName).text(label)

    private fun await(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Expected $selector" }

    private fun waitFor(reason: String, predicate: () -> Boolean) {
        val condition = object : Condition<UiDevice, Boolean> {
            override fun apply(value: UiDevice) =
                try {
                    predicate()
                } catch (_: StaleObjectException) {
                    // The entering or resizing panel can replace its accessibility nodes.
                    false
                }
        }
        check(device.wait(condition, 10_000) == true) { "Expected $reason" }
    }
}
