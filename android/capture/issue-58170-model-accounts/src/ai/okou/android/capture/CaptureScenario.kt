package ai.okou.android.capture

import ai.okou.android.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun modelAccounts() =
        runNativeCase("model-accounts-failure", "model-accounts-failure.xml") {
            val auth = preserveAuth()
            preserveAppState()
            val api = ChatListApiFixture()
            onCleanup { api.close() }
            val originalChats = app.chatService
            val originalRecovery = app.recoveryService
            onCleanup {
                app.chatService = originalChats
                app.recoveryService = originalRecovery
            }
            SettingsApiFixture(api)
            val count = AtomicInteger(0)
            api.interceptCommandPath("/api/me/3rd-party-subscriptions") {
                val n = count.get()
                val accounts =
                    (1..n).joinToString(",") { i ->
                        val id = "10000000-0000-4000-8000-" + i.toString().padStart(12, '0')
                        val name = if (n == 1) "personal" else "work$i"
                        """{"id":"$id","type":"codex-oauth-token","framework":"codex","isActive":${i == 1},"accountEmail":"$name@example.test","planType":"plus","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionUsage":{"fiveHour":{"usedPercent":28,"remainingPercent":72,"resetAt":null,"windowSeconds":18000},"weekly":null}}"""
                    }
                jsonResponse("""{"subscriptions":[$accounts]}""")
            }
            val route = "/api/model-providers/claude-code/device-auth/sessions"
            api.interceptCommandPath(route) {
                jsonResponse(
                    """{"sessionToken":"capture","type":"claude-code","status":"pending","scope":"personal","browserUrl":"https://claude.example/approve","expiresIn":300}""",
                )
            }
            api.interceptCommandPath("$route/cancel") { jsonResponse("""{"status":"cancelled"}""") }
            app.chatService = api.service
            app.recoveryService = api.service
            auth.state.value = testAuthenticationState(user = "model-account-preview")
            val scenario = launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            val scroll = app.pkgSelector().scrollable(true)
            device.openChatListSettings(app)
            val modelAccounts =
                app.pkgSelector().clickable(true).hasDescendant(app.pkgText("Model accounts"))
            nav.reveal(scroll, modelAccounts, requireFullAction = true).click()
            nav.await(app.pkgText("No model accounts connected"))
            nav.await(app.pkgText("Connect account"))
            device.waitForIdle()
            ScreenCapture.takeScreenshot("empty.png")

            count.set(1)
            scenario.recreate()
            fun connectionRow(provider: String) =
                app.pkgSelector()
                    .clickable(true)
                    .hasDescendant(app.pkgDesc("Connect account · $provider"))
            val chatGpt = connectionRow("ChatGPT")
            val claude = connectionRow("Claude")
            nav.await(chatGpt) { it.isEnabled }
            nav.await(claude) { it.isEnabled }
            device.waitForIdle()
            ScreenCapture.takeScreenshot("connected.png")

            count.set(10)
            scenario.recreate()
            nav.await(app.pkgSelector().textContains("work1@example.test"))
            device.waitForIdle()
            nav.scrollToEnd(scroll)
            nav.await(chatGpt) { !it.isEnabled }
            nav.await(app.pkgText("You’ve reached the 10-account limit."))
            nav.await(claude) { it.isEnabled }
            device.waitForIdle()
            ScreenCapture.takeScreenshot("limit.png")
            val target = nav.reveal(scroll, claude, requireFullAction = true).visibleBounds
            check(device.click(target.right - target.width() / 12, target.centerY()))
            nav.await(app.pkgText("Open Claude"))
        }
}
