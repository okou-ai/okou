package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationUsageApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.pkgDesc
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.waitCondition
import android.app.UiModeManager
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun ratingColors() =
        runNativeCase("rating-colors-failure", "rating-colors-window") {
            val auth = preserveAuth()
            val previous = app.chatService
            onCleanup { app.chatService = previous }
            preserveAppState()
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            ConversationUsageApiFixture(fixture)
            val path = "/api/chat-threads/$CHAT_PERSONAL/response-feedback"
            val vote = """{"runId":"$HISTORY_RUN","rating":"up","reasons":[],"comment":""}"""
            fixture.interceptCommandPath("$path/$HISTORY_RUN", "PUT") { jsonResponse(vote) }
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "rating-${UUID.randomUUID()}")
            val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
            val original = mode.nightMode
            val automation = instrumentation.uiAutomation
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { mode.nightMode = original }
            mode.nightMode = UiModeManager.MODE_NIGHT_NO
            val nav = CaptureNavigation(instrumentation)
            launchMainAndTrackReadyJobs()
            val chat = app.pkgText("Personal chat")
            val up = app.pkgDesc(R.string.response_feedback_good)
            val down = app.pkgDesc(R.string.response_feedback_bad)
            fun snap(name: String) {
                device.waitForIdle()
                instrumentation.waitForIdleSync()
                ScreenCapture.takeScreenshot(name)
            }
            fun leave() {
                check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                device.awaitChatList(app)
                nav.await(chat)
            }
            fun visit(name: String, checked: Boolean) {
                val hit = CountDownLatch(1)
                val release = CountDownLatch(1)
                fixture.interceptCommandPath(path, "GET") {
                    hit.countDown()
                    check(release.await(25, TimeUnit.SECONDS))
                    jsonResponse(if (checked) """{"feedback":[$vote]}""" else """{"feedback":[]}""")
                }
                try {
                    nav.await(chat).click()
                    check(hit.await(12, TimeUnit.SECONDS))
                    nav.await(up) { !it.isEnabled && it.isChecked == checked }
                    nav.await(down) { !it.isEnabled && !it.isChecked }
                    nav.await(app.pkgText("148"))
                    snap("$name-wait.png")
                } finally {
                    release.countDown()
                }
                nav.await(up) { it.isEnabled && it.isChecked == checked }
                nav.await(down) { it.isEnabled && !it.isChecked }
                snap("$name-ready.png")
            }
            nav.await(chat)
            ScreenCapture.recordVideo("opening.mp4") {
                visit("cold", checked = false)
                nav.await(up) { it.isEnabled && !it.isChecked }.click()
                nav.await(up) { it.isChecked && it.isEnabled }
                leave()
                visit("warm", checked = true)
            }
            leave()
            mode.nightMode = UiModeManager.MODE_NIGHT_YES
            check(
                device.waitCondition {
                    (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                        Configuration.UI_MODE_NIGHT_YES
                },
            )
            device.awaitChatList(app)
            nav.await(chat).click()
            nav.await(up) { it.isEnabled && it.isChecked }
            leave()
            visit("dark", checked = true)
            leave()
            fixture.interceptCommandPath(path, "GET") { MockResponse().setResponseCode(400) }
            nav.await(chat).click()
            nav.await(app.pkgText(R.string.response_feedback_load_failed))
            nav.await(up) { !it.isEnabled && it.isChecked }
            nav.await(down) { !it.isEnabled && !it.isChecked }
            ScreenCapture.takeScreenshot("failed.png")
        }
}
