package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.preferences.MemberTheme
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test fun dark() = capture(MemberTheme.DARK)

    @Test fun light() = capture(MemberTheme.LIGHT)

    private fun capture(theme: MemberTheme) =
        runNativeCase("reply-failure.png", "reply-hierarchy.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ChatListApiFixture())
            ConversationUsageApiFixture(fixture)
            val release = CountDownLatch(1)
            fixture.interceptCommandPath("/api/chat-threads/$CHAT_PERSONAL/usage") {
                check(release.await(30, TimeUnit.SECONDS))
                """
                {"runs":[{"runId":"$HISTORY_RUN","usage":{"version":1,"totalCredits":14,
                "settledAt":"$CHAT_DATE","breakdown":[{"kind":"web-search","credits":14,
                "providers":[{"provider":"provider-a","credits":14}]}]}}]}
                """
                    .trimIndent()
                    .toJsonResponse()
            }
            replace(app::chatService, fixture.service)
            replace(app::initialPreferences, testPreferences().copy(theme = theme))
            auth.state.value = testAuthenticationState(user = "reply-$theme")
            launchMainAndTrackReadyJobs(releaseBeforeClose = release::countDown)
            val nav = CaptureNavigation(instrumentation)
            nav.await(app.pkgText("Personal chat")).click()
            nav.await(app.pkgText(USAGE_REPLY))
            val more = app.pkgDesc("More reply actions")
            val usage = app.pkgDesc("Credit usage")
            nav.await(app.pkgDesc("Bad response"))
            fun menuButton() =
                checkNotNull(nav.await(more).parent).also { check(it.isClickable && it.isEnabled) }

            fun captureRow(name: String) {
                val amount = nav.await(usage).visibleCenter
                val menu = menuButton().visibleCenter
                check(menu.x > amount.x && kotlin.math.abs(menu.y - amount.y) < 8)
                instrumentation.waitForIdleSync()
                ScreenCapture.takeScreenshot(name)
            }

            val pendingX = menuButton().visibleCenter.x
            if (theme == MemberTheme.DARK) ScreenCapture.takeScreenshot("pending.png")
            release.countDown()
            captureRow(if (theme == MemberTheme.DARK) "dark.png" else "light.png")
            check(menuButton().visibleCenter.x == pendingX)
            if (theme == MemberTheme.DARK) {
                menuButton().click()
                nav.await(app.pkgText("Fork from here"))
                instrumentation.waitForIdleSync()
                ScreenCapture.takeScreenshot("menu.png")
                device.pressBackKey()
                device.assertGone(app.pkgText("Fork from here"))
                withDisplayOverrides(size = "960x2160", density = 480, fontScale = "2.0") {
                    device.assertEventually {
                        val config = app.resources.configuration
                        config.screenWidthDp == 320 && config.fontScale == 2f
                    }
                    captureRow("narrow.png")
                }
            }
        }
}
