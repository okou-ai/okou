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
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun settingsRowsAndSwitchesShowFocusAndKeepItDuringAccountActivation() = settings { api, fixture ->
        val release = CountDownLatch(1)
        val previousResponse = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath?.endsWith("/activate") == true) {
                check(release.await(10, TimeUnit.SECONDS))
            }
            previousResponse(request)
        }
        try {
            val accounts = app.getString(R.string.settings_model_accounts)
            await(accounts)
            ScreenshotCapture.capture("overview.png")
            instrumentation.setInTouchMode(false)
            val cloudBrowser = app.getString(R.string.settings_cloud_browser)
            await(cloudBrowser)
            focus(cloudBrowser)
            ScreenshotCapture.capture("switch-focus.png")
            focus(accounts)
            ScreenshotCapture.capture("overview-focus.png")
            check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))

            val target = "work@example.com"
            await(target)
            focus(target)
            val original = await(target).visibleBounds
            check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
            await(app.getString(R.string.settings_account_switching))
            device.awaitKeyboardFocus(text(target))
            check(await(target).visibleBounds == original)
            ScreenshotCapture.capture("accounts-switching.png")
            check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
            release.countDown()
            val switching = text(app.getString(R.string.settings_account_switching))
            check(device.wait(Until.gone(switching), 10_000))
            await(app.getString(R.string.settings_account_current))
            device.awaitKeyboardFocus(text(target))
            check(fixture.activations == listOf(SettingsApiFixture.alternateAccount))
            check(fixture.activeAccount == SettingsApiFixture.alternateAccount)
            check(await(target).visibleBounds == original)
            ScreenshotCapture.capture("accounts-confirmed.png")
        } finally {
            release.countDown()
            api.commandResponse = previousResponse
        }
    }

    @Test
    fun closingUpdateDetailsRestoresFocusToTheSettingsRow() = settings { _, _ ->
        val label = app.getString(R.string.updates_title)
        val update = text(label)
        if (!device.hasObject(update)) {
            val scroll = checkNotNull(
                device.wait(Until.findObject(By.pkg(app.packageName).scrollable(true)), 10_000),
            )
            scroll.scrollUntil(Direction.DOWN, Until.findObject(update))
        }
        await(label)
        device.waitForIdle()
        ScreenshotCapture.capture("update-row.png")
        instrumentation.setInTouchMode(false)
        focus(label)
        val original = await(label).visibleBounds
        check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
        val close = app.getString(R.string.updates_close)
        await(close)
        check(device.pressBack())
        check(device.wait(Until.gone(text(close)), 10_000))
        device.awaitKeyboardFocus(update)
        check(await(label).visibleBounds == original)
        device.waitForIdle()
        ScreenshotCapture.capture("update-focus-restored.png")
    }

    private fun settings(content: (ChatListApiFixture, SettingsApiFixture) -> Unit) {
        val auth = app.authentication as TestAuthentication
        val previousSession = auth.state.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val storedPreferences = app.snapshotApiPreferences()
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            val settings = SettingsApiFixture(api)
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                auth.state.value = testAuthenticationState(user = "settings-focus-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    device.openChatListSettings(app)
                    content(api, settings)
                }
            } finally {
                auth.state.value = previousSession
                app.chatService = previousChat
                app.recoveryService = previousRecovery
                app.initialPreferences = previousPreferences
                app.restoreApiPreferences(storedPreferences)
                instrumentation.resetInTouchMode()
            }
        }
    }

    private fun text(label: String) = By.pkg(app.packageName).text(label)

    private fun await(label: String) =
        checkNotNull(device.wait(Until.findObject(text(label)), 10_000)) { "Expected $label" }

    private fun focus(label: String) {
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.text?.toString() == label) {
                return generateSequence(node) { it.parent }.firstOrNull { it.isFocusable }
            }
            return (0 until node.childCount).firstNotNullOfOrNull { index ->
                node.getChild(index)?.let(::find)
            }
        }
        val row = checkNotNull(instrumentation.uiAutomation.rootInActiveWindow?.let(::find)) {
            "Expected native focus target for $label"
        }
        check(row.isFocused || row.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
        device.awaitKeyboardFocus(text(label))
        device.waitForIdle()
    }
}
