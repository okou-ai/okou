package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.SHARE_ANSWER_ID
import ai.okou.android.SHARE_QUESTION_ID
import ai.okou.android.ScreenCapture
import ai.okou.android.completedEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.pkgDesc
import ai.okou.android.pkgText
import ai.okou.android.promptEventWire
import ai.okou.android.replyEventWire
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.waitGone
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.waitForStableInActiveWindow
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun bothPreviewRoutes() =
        runNativeCase("share-failure", "share-hierarchy") {
            val auth = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            fixture.interceptCommandPath("/api/feature-switches/enabled") {
                jsonResponse("""{"enabled":["markdownHtmlPreview"]}""")
            }
            val response =
                "Here is the plan.\n\n```html-preview\n<p><strong>Roadmap</strong></p>\n```\n\nNext milestone"
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    promptEventWire(SHARE_QUESTION_ID, 1, "Show the plan."),
                    replyEventWire(SHARE_ANSWER_ID, 2, response),
                    completedEventWire(seq = 3),
                ),
            )
            replace(app::chatService, fixture.service)
            auth.state.value = testAuthenticationState(user = "preview-${UUID.randomUUID()}")
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            nav.await(app.pkgText("Personal chat")).click()
            nav.await(app.pkgText("Next milestone"))

            fun capture(name: String) {
                nav.await(app.pkgText("Create link"))
                nav.reveal(By.pkg(app.packageName).scrollable(true), app.pkgText("Next milestone"))
                nav.await(app.pkgText("Here is the plan."))
                device.waitForStableInActiveWindow(stableTimeoutMs = 3_000L).screenshot?.recycle()
                ScreenCapture.takeScreenshot(name)
                check(!device.hasObject(By.textContains("<strong>Roadmap")))
            }

            nav.await(app.pkgDesc("Share reply")).click()
            capture("reply.png")
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            check(device.waitGone(app.pkgText("Create link")))
            nav.await(app.pkgDesc("Chat actions")).click()
            nav.await(app.pkgText("Share conversation")).click()
            nav.await(app.pkgText("Select all").enabled(true)).click()
            nav.await(app.pkgText("Deselect all"))
            nav.await(app.pkgText("Preview").enabled(true)).click()
            capture("conversation.png")
        }
}
