package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun captureModelAccounts() {
        val auth = app.authentication as TestAuthentication
        val previousSession = auth.state.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val storedPreferences = app.snapshotApiPreferences()
        val uiMode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val previousNight = uiMode.nightMode
        val previousSize = overrideValue("wm size", "Override size:")
        val previousDensity = overrideValue("wm density", "Override density:")
        val previousScale = device.executeShellCommand("settings get system font_scale").trim()
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2
            fixture.resetExpiryByAccount[SettingsApiFixture.primaryAccount] =
                (Clock.System.now() + 3.days).toString()
            fixture.resetCreditsByAccount[SettingsApiFixture.alternateAccount] = 1
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.SYSTEM)
                val login = "model-accounts-${UUID.randomUUID()}"
                auth.state.value = testAuthenticationState(user = login, session = login)
                uiMode.nightMode = UiModeManager.MODE_NIGHT_NO
                capture("model-accounts-light.png", Configuration.UI_MODE_NIGHT_NO)
                uiMode.nightMode = UiModeManager.MODE_NIGHT_YES
                capture("model-accounts-dark.png", Configuration.UI_MODE_NIGHT_YES)
                device.executeShellCommand("wm size 320x1200")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 2.0")
                capture(
                    "model-accounts-large-text.png",
                    Configuration.UI_MODE_NIGHT_YES,
                    compact = true,
                )
            } finally {
                auth.state.value = previousSession
                app.chatService = previousChat
                app.recoveryService = previousRecovery
                app.initialPreferences = previousPreferences
                app.restoreApiPreferences(storedPreferences)
                uiMode.nightMode = previousNight
                instrumentation.uiAutomation.dropShellPermissionIdentity()
                device.executeShellCommand("wm size $previousSize")
                device.executeShellCommand("wm density $previousDensity")
                if (previousScale.toFloatOrNull() == null) {
                    device.executeShellCommand("settings delete system font_scale")
                } else {
                    device.executeShellCommand("settings put system font_scale $previousScale")
                }
            }
        }
    }

    private fun overrideValue(command: String, prefix: String): String =
        device.executeShellCommand(command).substringAfter(prefix, "reset").trim()

    private fun capture(filename: String, night: Int, compact: Boolean = false) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            device.awaitChatList(app)
            device.openChatListSettings(app)
            val modelAccounts =
                By.pkg(app.packageName)
                    .text(app.getString(R.string.settings_model_accounts))
                    .enabled(true)
            if (!device.hasObject(modelAccounts)) {
                checkNotNull(
                        device.wait(
                            Until.findObject(By.pkg(app.packageName).scrollable(true)),
                            10_000,
                        ),
                    )
                    .scrollUntil(Direction.DOWN, Until.findObject(modelAccounts))
            }
            checkNotNull(device.wait(Until.findObject(modelAccounts), 10_000)).click()
            awaitText("personal@example.com")
            awaitText(app.getString(R.string.settings_account_current))
            scenario.onActivity {
                val configuration = it.resources.configuration
                check(configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == night)
                if (compact) {
                    check(configuration.screenWidthDp == 320 && configuration.fontScale == 2f)
                }
            }
            val resetUsage = app.getString(R.string.settings_account_reset_action)
            if (compact) {
                try {
                    revealText(resetUsage)
                } catch (failure: IllegalStateException) {
                    ScreenshotCapture.capture("model-accounts-large-text-diagnostic.png")
                    throw failure
                }
            } else {
                awaitText(resetUsage)
                awaitText("work@example.com")
            }
            device.waitForIdle()
            ScreenshotCapture.capture(filename)
        }
    }

    private fun revealText(text: String) {
        val selector = By.pkg(app.packageName).textContains(text)
        if (!device.hasObject(selector)) {
            val scroll = checkNotNull(device.findObject(By.pkg(app.packageName).scrollable(true)))
            scroll.scrollUntil(Direction.DOWN, Until.findObject(selector))
        }
        awaitText(text)
    }

    private fun awaitText(text: String) {
        val selector = By.pkg(app.packageName).textContains(text)
        check(device.wait(Until.hasObject(selector), 10_000)) { "Expected $text to be visible" }
    }
}
