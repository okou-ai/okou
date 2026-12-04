package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitKeyboardFocus
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun spanishConnectorScopes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChat = app.chatService
        val previousConnector = app.connectorService
        val previousPreferences = app.initialPreferences
        val savedPreferences = app.snapshotApiPreferences()
        val originalSize = Regex("Override size: (\\d+x\\d+)").find(device.executeShellCommand("wm size"))?.groupValues?.get(1)
        val originalDensity = Regex("Override density: (\\d+)").find(device.executeShellCommand("wm density"))?.groupValues?.get(1)
        val originalFont = device.executeShellCommand("settings get system font_scale").trim()
        fun text(value: String) = By.pkg(app.packageName).text(value)
        fun await(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 15_000)) { "Missing $selector" }
        fun capture(file: String) {
            device.waitForIdle()
            ScreenshotCapture.capture(file)
        }

        ChatListApiFixture().use { chats ->
            ConnectorApiFixture().use { connectors ->
                try {
                    device.executeShellCommand("wm size 640x1600")
                    device.executeShellCommand("wm density 320")
                    device.executeShellCommand("settings put system font_scale 2.0")
                    app.chatService = chats.service
                    app.connectorService = connectors.service
                    app.initialPreferences = testPreferences().copy(
                        locale = UserPreferencesLocale.ES_ES,
                        theme = UserPreferencesTheme.DARK,
                    )
                    auth.state.value = testAuthenticationState(user = "filter-capture-${UUID.randomUUID()}")
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        await(By.pkg(app.packageName).desc("Conectores")).click()
                        await(By.pkg(app.packageName).desc("Buscar conectores"))
                        await(text("Google Calendar"))
                        await(text("Recomendados"))
                        scenario.onActivity {
                            check(it.resources.configuration.screenWidthDp == 320)
                            check(it.resources.configuration.fontScale == 2f)
                        }
                        val discover = text("Descubrir")
                        val connected = text("Conectados")
                        val category =
                            By.pkg(app.packageName).desc("Filtrar por categoría de servicio")
                        val focusedDiscover = By.copy(discover).focused(true)
                        val focusedParent = By.focused(true).hasChild(By.copy(discover))
                        instrumentation.setInTouchMode(false)
                        for (step in 0 until 6) {
                            if (device.hasObject(focusedDiscover) || device.hasObject(focusedParent)) break
                            check(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
                            device.waitForIdle()
                        }
                        device.awaitKeyboardFocus(discover)
                        check(device.pressDPadRight())
                        device.awaitKeyboardFocus(connected)
                        check(device.wait(Until.gone(text("Recomendados")), 10_000))
                        await(text("Google Calendar"))
                        capture("connected-keyboard.png")
                        check(device.pressDPadRight())
                        device.awaitKeyboardFocus(category)
                        check(!device.hasObject(text("Recomendados")))
                        capture("category-keyboard.png")
                        check(device.pressDPadCenter())
                        val anyCategory = text("Cualquier categoría")
                        await(anyCategory)
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        check(device.wait(Until.gone(anyCategory), 10_000))
                        device.awaitKeyboardFocus(category)
                        check(device.pressDPadLeft())
                        device.awaitKeyboardFocus(connected)
                        check(device.pressDPadLeft())
                        device.awaitKeyboardFocus(discover)
                        await(text("Recomendados"))
                    }
                } finally {
                    instrumentation.resetInTouchMode()
                    app.chatService = previousChat
                    app.connectorService = previousConnector
                    app.initialPreferences = previousPreferences
                    app.restoreApiPreferences(savedPreferences)
                    auth.state.value = previousAuth
                    if (originalFont.toFloatOrNull() == null) device.executeShellCommand("settings delete system font_scale")
                    else device.executeShellCommand("settings put system font_scale $originalFont")
                    device.executeShellCommand("wm size ${originalSize ?: "reset"}")
                    device.executeShellCommand("wm density ${originalDensity ?: "reset"}")
                }
            }
        }
    }
}
