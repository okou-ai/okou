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
import ai.okou.android.waitCondition
import ai.okou.android.waitGone
import android.app.LocaleManager
import android.view.Choreographer
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.waitForStableInActiveWindow
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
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
            val failRead = AtomicBoolean(false)
            replace(app::beforePreferenceRead) { if (failRead.get()) throw IOException("offline") }
            val sent = CountDownLatch(1)
            val reply = CompletableDeferred<Unit>()
            onCleanup { reply.complete(Unit) }
            replace(app::preferenceWrite) { update, save ->
                if (update.debugRunDuration == DebugRunDuration.OneMinute)
                    throw IOException("lost reply")
                if (update.debugRunDuration == DebugRunDuration.OneHour) {
                    val saved = save().copy(debugRunUntil = Clock.System.now() + 1.hours)
                    sent.countDown()
                    reply.await()
                    saved
                } else {
                    check(
                        update ==
                            MemberPreferencesUpdate(
                                debugRunDuration = DebugRunDuration.FiveMinutes,
                            ),
                    )
                    save().copy(debugRunUntil = Clock.System.now() + 5.minutes)
                }
            }
            auth.state.value = testAuthenticationState(user = "capture-regular")
            val nav = CaptureNavigation(instrumentation)
            val scroll = app.pkgSelector().scrollable(true)
            fun stable() {
                device.waitForStableInActiveWindow(stableTimeoutMs = 1000L).screenshot?.recycle()
            }
            fun open(checkRefresh: Boolean = false) {
                val settings = app.pkgSelector().desc("设置").enabled(true)
                // On cold boot the emulator can show an ANR for System UI over the workspace.
                val systemDialog =
                    By.res("android", "alertTitle").text("System UI isn't responding")
                check(device.waitCondition { hasObject(systemDialog) || hasObject(settings) }) {
                    "Expected the Settings action or the emulator's System UI dialog"
                }
                if (device.hasObject(systemDialog)) {
                    nav.await(By.res("android", "aerr_wait").text("Wait")).click()
                    check(device.waitGone(systemDialog))
                }
                nav.await(settings)
                stable()
                nav.await(settings).click()
                nav.await(app.pkgText("设置"))
                stable()
                val row = app.pkgSelector().clickable(true).hasDescendant(app.pkgText("开发者选项"))
                if (checkRefresh) {
                    failRead.set(true)
                    nav.reveal(scroll, row, requireFullAction = true).click()
                    val refresh = app.pkgText("同步失败，正在显示上次确认的设置。")
                    nav.await(refresh)
                    stable()
                    nav.await(refresh)
                    ScreenCapture.takeScreenshot("refresh.png")
                    failRead.set(false)
                    device.pressBack()
                    nav.await(row)
                    check(device.waitGone(refresh))
                }
                nav.reveal(scroll, row, requireFullAction = true).click()
                nav.await(app.pkgText("构建提交"))
            }
            val cutoff = app.pkgSelector().textStartsWith("截止时间为")
            val normal = ActivityScenario.launch(MainActivity::class.java)
            onCleanup { normal.close() }
            open(checkRefresh = true)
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
            nav.await(app.pkgText("1h")).click()
            check(sent.await(10, TimeUnit.SECONDS))
            normal.moveToState(Lifecycle.State.STARTED)
            val renewed = Clock.System.now() + 7.days
            val pausedFrame = CountDownLatch(1)
            instrumentation.runOnMainSync {
                val updated =
                    app.snapshotApiPreferences().mapValues {
                        it.value.copy(debugRunUntil = renewed)
                    }
                app.restoreApiPreferences(updated)
                // Allow Compose to observe the pause without querying an inactive window.
                Choreographer.getInstance().postFrameCallback { pausedFrame.countDown() }
            }
            check(pausedFrame.await(10, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            normal.moveToState(Lifecycle.State.RESUMED)
            nav.await(cutoff)
            stable()
            ScreenCapture.takeScreenshot("pending.png")
            reply.complete(Unit)
            val day =
                SimpleDateFormat("yyyy年M月d日", Locale.CHINA)
                    .apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
                    .format(Date(renewed.toEpochMilliseconds()))
            nav.await(app.pkgSelector().textStartsWith("截止时间为 $day"))
            stable()
            ScreenCapture.takeScreenshot("resumed.png")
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
