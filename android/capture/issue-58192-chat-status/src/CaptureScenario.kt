package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.chatEventWire
import ai.okou.android.chatListRegion
import ai.okou.android.jsonBody
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.rowEventTail
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun status() =
        runNativeCase("status-failure", "status-failure.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val previousService = app.chatService
            onCleanup { app.chatService = previousService }
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            val tail = fixture.rowEventTail()
            val attempts = AtomicInteger()
            fixture.interceptCommandPath("/api/chat-threads/$CHAT_PERSONAL/rename") { request ->
                if (attempts.incrementAndGet() == 1) MockResponse().setResponseCode(400)
                else {
                    val body = request.jsonBody()
                    val seq = 24L + tail.size
                    tail +=
                        seq to
                            chatEventWire(
                                id = body.getValue("eventId").jsonPrimitive.content,
                                seq = seq,
                                kind = "renamed",
                                title = body.getValue("title").jsonPrimitive.content,
                            )
                    MockResponse().setResponseCode(204)
                }
            }
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "status-capture")
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            fun shot(file: String) {
                device.waitForIdle()
                ScreenCapture.takeScreenshot(file)
            }
            val status = app.pkgText(R.string.chat_status)
            val urgent = app.pkgText(R.string.chat_status_urgent)
            val row = app.pkgText("Personal chat")
            val saved = app.pkgText("🔥 Personal chat")
            nav.reveal(chatListRegion(app).scrollable(true), row).longClick()
            nav.await(status)
            shot("inbox-menu.png")
            nav.await(status).click()
            nav.await(urgent)
            shot("status.png")
            nav.await(urgent).click()
            nav.await(app.pkgText(R.string.chat_status_failed))
            shot("retry.png")
            nav.await(urgent).click()
            nav.await(saved)
            shot("saved.png")
            nav.await(saved).click()
            text("Hello history")
            desc(R.string.chat_actions).click()
            nav.await(status)
            shot("conversation-menu.png")
            nav.await(status).click()
            val clear =
                app.pkgSelector()
                    .clickable(true)
                    .hasDescendant(app.pkgText(R.string.chat_status_clear))
            nav.reveal(app.pkgSelector().scrollable(true), clear, requireFullAction = true)
            shot("selected.png")
            nav.await(clear).click()
            nav.await(row)
            check(attempts.get() == 3)
            shot("cleared.png")
        }
}
