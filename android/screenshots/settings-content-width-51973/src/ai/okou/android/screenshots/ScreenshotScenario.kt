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
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val app = InstrumentationRegistry.getInstrumentation()
        .targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Test
    fun regularSettingsUseInlineValuesAndQuotaWindows() = verifyLayout("regular", stacked = false)

    @Test
    fun narrowSettingsWithLargeTextStackValuesAndQuotaWindows() {
        val originalSize = device.executeShellCommand("wm size")
            .lineSequence().firstOrNull { it.startsWith("Override size:") }
            ?.substringAfter(':')?.trim()
        val fontScale = device.executeShellCommand("settings get system font_scale").trim()
        try {
            device.executeShellCommand("wm size 900x1920")
            device.executeShellCommand("settings put system font_scale 1.4")
            verifyLayout("narrow", stacked = true)
        } finally {
            try {
                device.executeShellCommand(
                    if (fontScale.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $fontScale",
                )
            } finally {
                device.executeShellCommand("wm size ${originalSize ?: "reset"}")
            }
        }
    }

    private fun verifyLayout(name: String, stacked: Boolean) {
        val auth = app.authentication as TestAuthentication
        val previousState = auth.state.value
        val previousAccount = auth.account.value
        val previousChat = app.chatService
        val previousRecovery = app.recoveryService
        val previousPreferences = app.initialPreferences
        val previousStoredPreferences = app.snapshotApiPreferences()
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            SettingsApiFixture(api)
            val user = "settings-layout-${UUID.randomUUID()}"
            try {
                app.chatService = api.service
                app.recoveryService = api.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                auth.account.value = NativeAccount(user, "account@example.com")
                auth.state.value = testAuthenticationState(user = user)
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    device.openChatListSettings(app)
                    reveal(text(R.string.settings_model_accounts)).click()

                    val firstQuota = By.pkg(app.packageName).text("5-hour quota")
                    val secondQuota = text(R.string.settings_weekly_quota)
                    val first = await(firstQuota).visibleBounds
                    val second = await(secondQuota).visibleBounds
                    check(if (stacked) second.top >= first.bottom else second.left > first.left) {
                        "Expected quota layout for $name"
                    }
                    device.waitForIdle()
                    ScreenshotCapture.capture("$name-model-accounts.png")

                    device.pressBack()
                    val languageLabel = text(R.string.preference_language)
                    val languageValue = text(R.string.language_en_us)
                    val value = reveal(languageValue, languageLabel).visibleBounds
                    val language = await(languageLabel).visibleBounds
                    check(if (stacked) value.top >= language.bottom else value.left >= language.right) {
                        "Expected Settings value layout for $name"
                    }
                    device.waitForIdle()
                    ScreenshotCapture.capture("$name-settings.png")
                }
            } finally {
                auth.state.value = previousState
                auth.account.value = previousAccount
                app.chatService = previousChat
                app.recoveryService = previousRecovery
                app.initialPreferences = previousPreferences
                app.restoreApiPreferences(previousStoredPreferences)
            }
        }
    }

    private fun text(resource: Int) = By.pkg(app.packageName).text(app.getString(resource))

    private fun await(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 12_000)) { "Expected $selector" }

    private fun reveal(selector: BySelector, vararg alsoVisible: BySelector): UiObject2 {
        fun hasTargets() = device.hasObject(selector) && alsoVisible.all { device.hasObject(it) }
        if (!hasTargets()) {
            val scroller = await(By.pkg(app.packageName).scrollable(true))
            val visible = object : Condition<UiObject2, Boolean> {
                override fun apply(view: UiObject2) = hasTargets()
            }
            if (scroller.scrollUntil(Direction.DOWN, visible) != true) {
                scroller.scrollUntil(Direction.UP, visible)
            }
        }
        return await(selector)
    }
}
