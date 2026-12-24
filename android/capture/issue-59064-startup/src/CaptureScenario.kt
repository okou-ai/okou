package ai.okou.android.capture

import ai.okou.android.ChatListApiFixture
import ai.okou.android.ScreenCapture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.openChatListSettings
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.waitForStableInActiveWindow
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun openSettings() =
        runNativeCase("startup-failure", "startup.xml") {
            val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
            val original = locales.applicationLocales
            onCleanup { locales.applicationLocales = original }
            preserveAppState(clearPreferences = true)
            val auth = preserveAuth()
            val fixture = autoClose(ChatListApiFixture())
            SettingsApiFixture(fixture).enabledFeatureSwitches = listOf("_debug")
            replace(app::chatService, fixture.service)
            val initial =
                testPreferences().copy(locale = MemberLocale.ZH_HANS, theme = MemberTheme.LIGHT)
            replace(app::initialPreferences, initial)
            auth.state.value = testAuthenticationState(user = "capture-startup")
            launchMainAndTrackReadyJobs()
            device.openChatListSettings(app)
            text("设置")
            device.waitForStableInActiveWindow(stableTimeoutMs = 1000L).screenshot?.recycle()
            ScreenCapture.takeScreenshot("settings.png")
        }
}
