package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationUsageApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.awaitChatList
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.jsonResponse
import ai.okou.android.pkgDesc
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.waitCondition
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityWindowInfo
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
    fun feedback() =
        runNativeCase("reply-feedback-failure", "reply-feedback-window") {
            val auth = preserveAuth()
            val previous = app.chatService
            onCleanup { app.chatService = previous }
            preserveAppState()
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            ConversationUsageApiFixture(fixture)
            val path = "/api/chat-threads/$CHAT_PERSONAL/response-feedback"
            fixture.interceptCommandPath("$path/$HISTORY_RUN", "PUT") {
                MockResponse().setResponseCode(400)
            }
            val removing = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.interceptCommandPath("$path/$HISTORY_RUN", "DELETE") {
                removing.countDown()
                check(release.await(25, TimeUnit.SECONDS))
                MockResponse().setResponseCode(204)
            }
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "feedback-${UUID.randomUUID()}")
            val nav = CaptureNavigation(instrumentation)
            val scenario = launchMainAndTrackReadyJobs()
            fun snap(name: String) {
                device.waitForIdle()
                instrumentation.waitForIdleSync()
                ScreenCapture.takeScreenshot(name)
            }
            val up = app.pkgDesc(R.string.response_feedback_good)
            val error = app.pkgText(R.string.response_feedback_save_failed)
            val loading = CountDownLatch(1)
            val finishFirstRead = CountDownLatch(1)
            fixture.interceptCommandPath(path, "GET") {
                loading.countDown()
                check(finishFirstRead.await(25, TimeUnit.SECONDS))
                jsonResponse(
                    """{"feedback":[{"runId":"$HISTORY_RUN","rating":"up","reasons":[],"comment":""}]}""",
                )
            }
            try {
                nav.await(app.pkgText("Personal chat")).click()
                check(loading.await(10, TimeUnit.SECONDS))
                nav.await(up) { !it.isEnabled && !it.isChecked }
                nav.await(app.pkgText("148"))
                snap("loading.png")
                check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                device.awaitChatList(app)
                fixture.interceptCommandPath(path, "GET") { jsonResponse("""{"feedback":[]}""") }
                nav.await(app.pkgText("Personal chat")).click()
                nav.await(up) { it.isEnabled && !it.isChecked }
            } finally {
                finishFirstRead.countDown()
            }
            nav.await(up) { it.isEnabled && !it.isChecked }.click()
            nav.await(error)
            ScreenCapture.takeScreenshot("vote-error.png")
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            device.awaitChatList(app)
            fixture.interceptCommandPath(path, "GET") {
                jsonResponse(
                    """{"feedback":[{"runId":"$HISTORY_RUN","rating":"up","reasons":[],"comment":""}]}""",
                )
            }
            nav.await(app.pkgText("Personal chat")).click()
            nav.await(up) { it.isChecked && it.isEnabled }
            check(!device.hasObject(error)) { "Previous save error replayed after reopening" }
            nav.await(app.pkgText("148"))
            snap("reply.png")
            val saving = app.getString(UiR.string.settings_saving)
            try {
                nav.await(up) { it.isEnabled && it.isChecked }.click()
                check(removing.await(5, TimeUnit.SECONDS)) { "Expected the DELETE request" }
                val label =
                    nav.await(up) {
                        // Compose can expose the label as a child while the indicator is present.
                        val toggle = if (it.isCheckable) it else it.parent ?: return@await false
                        toggle.isCheckable && !toggle.isEnabled && toggle.isChecked
                    }
                val toggle = if (label.isCheckable) label else checkNotNull(label.parent)
                val node = toggle.accessibilityNodeInfo
                check(node.stateDescription?.toString() == saving) {
                    "Expected saving status, got ${node.stateDescription}"
                }
                check(node.liveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE) {
                    "Expected polite live region, got ${node.liveRegion}"
                }
                ScreenCapture.takeScreenshot("pending.png")
                check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                device.awaitChatList(app)
                fixture.interceptCommandPath(path, "GET") {
                    check(release.count == 0L) { "Reopened before the removal settled" }
                    jsonResponse("""{"feedback":[]}""")
                }
                nav.await(app.pkgText("Personal chat")).click()
                nav.await(up) {
                    val button = if (it.isCheckable) it else it.parent ?: return@await false
                    button.isCheckable && !button.isEnabled && button.isChecked
                }
            } finally {
                release.countDown()
            }
            nav.await(up) { it.isEnabled && !it.isChecked }
            nav.await(app.pkgDesc(R.string.response_feedback_bad)) { it.isEnabled }.click()
            nav.await(app.pkgText(R.string.response_feedback_title))
            nav.await(app.pkgText(R.string.response_feedback_incomplete)).click()
            nav.await(app.pkgText(R.string.response_feedback_other)).click()
            nav.await(app.pkgText(R.string.response_feedback_submit))
            snap("reasons.png")
            val editor = app.pkgSelector().clazz("android.widget.EditText")
            val note = "Please include the rollback steps."
            nav.await(editor).click()
            nav.await(editor) { it.isFocused }.text = note
            fun imeVisible() =
                instrumentation.uiAutomation.windows.any {
                    it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }
            check(device.waitCondition { imeVisible() })
            nav.await(editor) { it.text == note }
            snap("keyboard.png")
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            check(device.waitCondition { !imeVisible() })
            nav.await(app.pkgText(R.string.response_feedback_submit)) { it.isEnabled }.click()
            nav.await(app.pkgText(R.string.response_feedback_save_failed))
            nav.await(editor) { it.text == note }
            snap("failure.png")
            val oldSize =
                Regex("Override size: (\\d+x\\d+)")
                    .find(device.executeShellCommand("wm size"))
                    ?.groupValues
                    ?.get(1)
            val oldDensity =
                Regex("Override density: (\\d+)")
                    .find(device.executeShellCommand("wm density"))
                    ?.groupValues
                    ?.get(1)
            val oldScale = device.executeShellCommand("settings get system font_scale").trim()
            try {
                device.executeShellCommand("wm size 640x1600")
                device.executeShellCommand("wm density 320")
                device.executeShellCommand("settings put system font_scale 2.0")
                check(
                    device.waitCondition {
                        var large = false
                        scenario.onActivity {
                            large =
                                it.resources.configuration.fontScale >= 2f &&
                                    it.resources.configuration.screenWidthDp <= 320
                        }
                        large
                    },
                )
                nav.await(app.pkgText(R.string.response_feedback_title))
                snap("large.png")
            } finally {
                if (oldScale.toFloatOrNull() == null)
                    device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $oldScale")
                device.executeShellCommand("wm size ${oldSize ?: "reset"}")
                device.executeShellCommand("wm density ${oldDensity ?: "reset"}")
            }
        }
}
