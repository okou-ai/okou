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
import ai.okou.android.auth.NativeAccount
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
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun accountEmailHelpReturnsKeyboardFocusAndScrollPosition() {
        val auth = app.authentication as TestAuthentication
        val previousSession = auth.state.value
        val previousAccount = auth.account.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val storedPreferences = app.snapshotApiPreferences()
        val user = "email-return-${UUID.randomUUID()}"
        val email = "account@example.com"
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            val fixture = SettingsApiFixture(api).apply { emailDelivery = "no-email" }
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                auth.account.value = NativeAccount(user, email)
                auth.state.value = testAuthenticationState(user = user)
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    device.openChatListSettings(app)
                    val title = app.getString(R.string.settings_email_updates)
                    if (!device.hasObject(label(title))) {
                        val scroll = checkNotNull(device.wait(
                            Until.findObject(By.pkg(app.packageName).scrollable(true)), 10_000,
                        ))
                        scroll.scrollUntil(Direction.DOWN, Until.findObject(label(title)))
                    }
                    await(title)
                    instrumentation.setInTouchMode(false)
                    focus(title)
                    val origin = await(title).visibleBounds
                    check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
                    await(app.getString(R.string.settings_email_unavailable))
                    val checkAddress = app.getString(R.string.settings_email_check_address)
                    await(checkAddress)
                    check(device.hasObject(By.pkg(app.packageName).checkable(true).enabled(false)))
                    ScreenshotCapture.capture("email-unavailable.png")
                    focus(checkAddress)
                    check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
                    await(email)
                    check(device.wait(Until.gone(label(checkAddress)), 10_000))
                    ScreenshotCapture.capture("account-email.png")
                    val back = By.pkg(app.packageName).desc(app.getString(R.string.back))
                    device.awaitKeyboardFocus(back)
                    check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
                    device.awaitKeyboardFocus(label(title))
                    val returned = await(title).visibleBounds
                    check(returned == origin) { "Expected email row at $origin, found $returned" }
                    check(!device.hasObject(label(checkAddress)))
                    check(fixture.emailWrites.isEmpty())
                    device.waitForIdle()
                    ScreenshotCapture.capture("email-focus-returned.png")
                }
            } finally {
                auth.state.value = previousSession
                auth.account.value = previousAccount
                app.chatService = previousChat
                app.recoveryService = previousRecovery
                app.initialPreferences = previousPreferences
                app.restoreApiPreferences(storedPreferences)
                instrumentation.resetInTouchMode()
            }
        }
    }

    private fun label(text: String) = By.pkg(app.packageName).text(text)

    private fun await(text: String) =
        checkNotNull(device.wait(Until.findObject(label(text)), 10_000)) { "Missing $text" }

    private fun focus(text: String) {
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.text?.toString() == text) {
                return generateSequence(node) { it.parent }.firstOrNull { it.isFocusable }
            }
            return (0 until node.childCount).firstNotNullOfOrNull { index ->
                node.getChild(index)?.let(::find)
            }
        }
        val node = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow?.let(::find)) {
            "Missing focus target for $text"
        }
        check(node.isFocused || node.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
        device.awaitKeyboardFocus(label(text))
        device.waitForIdle()
    }
}
