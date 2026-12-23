package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenCapture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.preferences.DebugRunDuration
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberPreferencesUpdate
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.waitForStableInActiveWindow
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun runLogs() =
        runNativeCase("run-logs-failure", "run-logs.xml") {
            val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
            val original = locales.applicationLocales
            onCleanup { locales.applicationLocales = original }
            preserveAppState(clearPreferences = true)
            val auth = preserveAuth()
            val fixture = autoClose(ChatListApiFixture())
            SettingsApiFixture(fixture).enabledFeatureSwitches = listOf("_debug")
            replace(app::chatService, fixture.service)
            val initial =
                testPreferences()
                    .copy(
                        timezone = "Asia/Shanghai",
                        locale = MemberLocale.ZH_HANS,
                        theme = MemberTheme.LIGHT,
                    )
            replace(app::initialPreferences, initial)
            replace(app::preferenceWrite) { update, save ->
                if (update.debugRunDuration == DebugRunDuration.OneMinute)
                    throw IOException("lost reply")
                check(
                    update ==
                        MemberPreferencesUpdate(debugRunDuration = DebugRunDuration.FiveMinutes),
                )
                save().copy(debugRunUntil = Clock.System.now() + 5.minutes)
            }
            auth.state.value = testAuthenticationState(user = "capture-regular")
            val nav = CaptureNavigation(instrumentation)
            val scroll = app.pkgSelector().scrollable(true)
            fun stable() {
                device.waitForStableInActiveWindow(stableTimeoutMs = 1000L).screenshot?.recycle()
            }
            fun open() {
                nav.await(app.pkgSelector().desc("设置").enabled(true))
                stable()
                nav.await(app.pkgSelector().desc("设置").enabled(true)).click()
                nav.await(app.pkgText("设置"))
                stable()
                val row = app.pkgSelector().clickable(true).hasDescendant(app.pkgText("开发者选项"))
                nav.reveal(scroll, row, requireFullAction = true).click()
                nav.await(app.pkgText("构建提交"))
            }
            val cutoff = app.pkgSelector().textStartsWith("截止时间为")
            val normal = ActivityScenario.launch(MainActivity::class.java)
            onCleanup { normal.close() }
            open()
            nav.reveal(scroll, app.pkgText("未设置截止时间"))
            stable()
            nav.await(app.pkgText("运行调试日志"))
            nav.await(app.pkgText("5min"))
            ScreenCapture.takeScreenshot("before.png")
            nav.await(app.pkgText("1min")).click()
            val notice = app.pkgText("无法确认运行调试日志的截止时间。")
            nav.await(notice)
            stable()
            nav.await(notice)
            nav.await(app.pkgText("未设置截止时间"))
            ScreenCapture.takeScreenshot("unconfirmed.png")
            nav.await(app.pkgText("5min")).click()
            nav.reveal(scroll, cutoff)
            stable()
            nav.await(cutoff)
            ScreenCapture.takeScreenshot("after.png")
            normal.close()

            auth.state.value = testAuthenticationState(user = "capture-large")
            replace(
                app::initialPreferences,
                initial.copy(
                    theme = MemberTheme.DARK,
                    debugRunUntil = Clock.System.now() + 5.minutes,
                ),
            )
            withDisplayOverrides(size = "800x2400", density = 400, fontScale = "2.0") {
                val large = ActivityScenario.launch(MainActivity::class.java)
                onCleanup { large.close() }
                open()
                nav.reveal(scroll, cutoff)
                stable()
                nav.await(app.pkgText("1min"))
                nav.await(app.pkgText("7d"))
                ScreenCapture.takeScreenshot("large-dark.png")
                large.close()
            }
        }
}
