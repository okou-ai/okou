package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ScreenCapture
import ai.okou.android.chatListRegion
import ai.okou.android.jsonResponse
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.waitGone
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun projectFolder() =
        runNativeCase("folder-failed", "folder-ui") {
            val auth = preserveAuth()
            val previous = app.chatService
            onCleanup { app.chatService = previous }
            preserveAppState()
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "folder-${UUID.randomUUID()}")
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            val project = By.pkg(app.packageName).clickable(true).hasChild(app.pkgText("Research"))
            val child = app.pkgText("Project chat")
            val next = app.pkgText("Personal chat")
            val list = chatListRegion(app)
            fun header() = nav.reveal(list, project, requireFullAction = true)
            header()
            val top = nav.await(next).visibleBounds.top
            check(device.waitGone(child))
            ScreenCapture.takeScreenshot("closed.png")
            ScreenCapture.recordVideo("open.mp4", animationDurationScale = 6f) {
                header().click()
                val childBounds = nav.await(child).visibleBounds
                nav.await(next) { it.visibleBounds.top >= childBounds.bottom }
            }
            ScreenCapture.takeScreenshot("expanded.png")
            ScreenCapture.recordVideo("close.mp4", animationDurationScale = 6f) {
                header().click()
                check(device.waitGone(child))
                nav.await(next) { it.visibleBounds.top == top }
            }
        }
}
