package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ScreenCapture
import ai.okou.android.chatListRegion
import ai.okou.android.jsonResponse
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.waitGone
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.waitForStableInActiveWindow
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun flip() =
        runNativeCase("folder-failure", "folder-failure.xml") {
            val auth = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
            replace(app::chatService, fixture.service)
            auth.state.value = testAuthenticationState(user = "folder-${UUID.randomUUID()}")
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            val child = app.pkgText("Project chat")
            val row = app.pkgSelector().clickable(true).hasDescendant(app.pkgText("Research"))
            fun project() = nav.reveal(chatListRegion(app), row, requireFullAction = true)
            fun settle() {
                device.waitForStableInActiveWindow(stableTimeoutMs = 8_000).screenshot?.recycle()
            }
            project()
            check(device.waitGone(child))
            settle()
            ScreenCapture.takeScreenshot("closed.png")
            ScreenCapture.recordVideo("fold.mp4", animationDurationScale = 8f) {
                project().click()
                nav.await(child)
                settle()
                ScreenCapture.takeScreenshot("open.png")
                project().click()
                check(device.waitGone(child))
                project()
            }
        }
}
