package ai.okou.android.capture

import ai.okou.android.*
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.UiObject2
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun resetDialogs() {
        capture("light", UiModeManager.MODE_NIGHT_NO)
        capture("dark", UiModeManager.MODE_NIGHT_YES)
    }

    private fun capture(theme: String, mode: Int) =
        runNativeCase("reset-$theme-failure.png", "reset-$theme.xml") {
            val manager = requireNotNull(app.getSystemService(UiModeManager::class.java))
            val previous = manager.nightMode
            val automation = instrumentation.uiAutomation
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { manager.nightMode = previous }
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            manager.nightMode = mode
            preserveAppState(clearPreferences = true)
            preserveAuth().state.value = testAuthenticationState()
            val api = autoClose(ChatListApiFixture())
            val remote = RecoveryApiFixture(api)
            val account = remote.account
            val email = "alex@example.test"
            val item =
                """{"id":"$account","type":"codex-oauth-token","framework":"codex","isActive":true,"accountEmail":"$email","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":2,"subscriptionUsage":{"weekly":{"remainingPercent":62,"usedPercent":38,"resetAt":null,"windowSeconds":604800},"fiveHour":{"remainingPercent":0,"usedPercent":100,"resetAt":null,"windowSeconds":18000}}}"""
            remote.subscriptions = """{"subscriptions":[$item]}"""
            api.interceptCommandPath("/api/me/subscriptions/$account") { item.toJsonResponse() }
            val card = "Review subscription"
            val failed = "Continue research"
            val chats =
                ChatReplayFixture.eventsJson(
                    chatEventWire(title = failed)
                        .replace("\"selectedModel\":null", "\"selectedModel\":\"gpt-recovery\""),
                    chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 23,
                        thread = CHAT_IN_PROJECT,
                        title = card,
                    ),
                )
            api.events = {
                if (it.requestUrl?.queryParameter("sinceSeqId") == null) chats.toJsonResponse()
                else ChatReplayFixture.eventsJson().toJsonResponse()
            }
            api.indicators = { """{"threads":{},"unreadAt":{}}""".toJsonResponse() }
            val key = "33333333-3333-4333-8333-333333333333"
            val link = "[Reset usage](/subscriptions/$account/reset?idempotencyKey=$key)"
            api.setChatHistory(
                promptEventWire("input", 1, "Show my usage limits", thread = CHAT_IN_PROJECT),
                replyEventWire("output", 2, link, thread = CHAT_IN_PROJECT),
                completedEventWire(seq = 3, thread = CHAT_IN_PROJECT),
                thread = CHAT_IN_PROJECT,
            )
            api.setChatHistory(
                RecoveryApiFixture.input(selectedModel = "gpt-recovery"),
                RecoveryApiFixture.failure(),
            )
            api.historyRows = api::historyRowsResponse
            replace(app::chatService, api.service)
            replace(app::composerService, api.service)
            replace(app::recoveryService, api.service)
            replace(app::journalStore, createJournal("capture-reset-"))
            val scenario = launchMainAndTrackReadyJobs(readyJobs = ::composerJobs)
            val nav = CaptureNavigation(instrumentation)
            device.assertEventually("Apply $theme theme") {
                var matched = false
                scenario.onActivity {
                    val night =
                        it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                    matched = (night == Configuration.UI_MODE_NIGHT_YES) == (theme == "dark")
                }
                matched
            }

            fun action(label: String): UiObject2 {
                fun button(node: UiObject2) =
                    generateSequence(node) { it.parent }
                        .firstOrNull { it.isClickable && it.isEnabled }
                val text = nav.await(app.pkgText(label)) { button(it) != null }
                return requireNotNull(button(text))
            }
            fun confirmThenCancel(surface: String, label: String, message: String) {
                nav.await(app.pkgText(message))
                action(label)
                action("Cancel")
                ScreenCapture.takeScreenshot("$surface-$theme.png")
                action("Cancel").click()
                device.assertGone(app.pkgText(message))
                check(remote.resets.isEmpty() && remote.inputs.isEmpty())
            }
            fun setting(label: String) {
                device.revealSetting(scenario, app.pkgText(label), label)
                action(label).click()
            }

            device.openChatListSettings(app)
            nav.await(app.pkgText("Settings"))
            setting("Subscriptions")
            nav.await(app.pkgText(email))
            setting("Reset usage")
            confirmThenCancel(
                "settings",
                "Reset usage",
                "Use 1 reset credit to reset current usage windows for $email (2 remaining). This can’t be undone.",
            )
            device.pressBackKey()
            nav.await(app.pkgText("Settings"))
            device.pressBackKey()
            device.awaitChatList(app)
            val cost = "This uses one reset credit for $email."
            action(card).click()
            action("Reset subscription usage").click()
            action("Reset usage").click()
            confirmThenCancel("card", "Reset usage", cost)
            device.pressBackKey()
            device.awaitChatList(app)
            action(failed).click()
            action("Reset usage and continue").click()
            confirmThenCancel("recovery", "Reset usage and continue", cost)
            action("Reset usage and continue")
            check(remote.resets.isEmpty() && remote.inputs.isEmpty())
        }
}
