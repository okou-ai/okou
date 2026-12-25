package ai.okou.android.capture

import ai.okou.android.*
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun responseRating() =
        runNativeCase("feedback-failure", "feedback-tree") {
            val auth = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            ConversationUsageApiFixture(fixture)
            val path = "/api/chat-threads/$CHAT_PERSONAL/response-feedback"
            val vote = AtomicReference<JsonObject?>()
            val count = AtomicInteger()
            val bytes = AtomicInteger()
            fun response(body: String): MockResponse {
                bytes.addAndGet(body.encodeToByteArray().size)
                return jsonResponse(body)
            }
            fixture.interceptCommandPath(path, "GET") {
                count.incrementAndGet()
                response("""{"feedback":[${vote.get()?.toString().orEmpty()}]}""")
            }
            fixture.interceptCommandPath("$path/$HISTORY_RUN", "PUT") { request ->
                count.incrementAndGet()
                bytes.addAndGet(request.body.size.toInt())
                val submitted =
                    JsonObject(request.jsonBody() + ("runId" to JsonPrimitive(HISTORY_RUN)))
                vote.set(submitted)
                response(submitted.toString())
            }
            fixture.interceptCommandPath("$path/$HISTORY_RUN", "DELETE") {
                count.incrementAndGet()
                vote.set(null)
                MockResponse().setResponseCode(204)
            }
            replace(app::chatService, fixture.service)
            auth.state.value = testAuthenticationState(user = "rating-${UUID.randomUUID()}")
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            fun chatRow() = nav.reveal(chatListRegion(app), app.pkgText("Personal chat"))
            fun good(selected: Boolean) =
                nav.await(app.pkgDesc("Good response").checked(selected).enabled(true))
            fun bad(selected: Boolean) =
                nav.await(app.pkgDesc("Bad response").checked(selected).enabled(true))
            fun reopen(up: Boolean, down: Boolean) {
                device.pressBackKey()
                device.awaitChatList(app)
                val row = chatRow()
                SystemClock.sleep(450)
                val start = SystemClock.elapsedRealtime()
                row.click()
                nav.await(app.pkgText(USAGE_REPLY))
                good(up)
                bad(down)
                Log.i("RatingCheck", "reopen timeMs=${SystemClock.elapsedRealtime()-start}")
                SystemClock.sleep(750)
            }
            chatRow()
            ScreenCapture.recordVideo("feedback.mp4") {
                SystemClock.sleep(650)
                chatRow().click()
                nav.await(app.pkgText(USAGE_REPLY))
                good(false)
                SystemClock.sleep(650)
                good(false).click()
                good(true)
                SystemClock.sleep(800)
                reopen(true, false)
                bad(false).click()
                nav.await(app.pkgText("Incomplete content")).click()
                SystemClock.sleep(600)
                nav.await(app.pkgText("Submit feedback")).click()
                bad(true)
                SystemClock.sleep(800)
                reopen(false, true)
                bad(true).click()
                bad(false)
                SystemClock.sleep(750)
                reopen(false, false)
            }
            Log.i("RatingCheck", "Old API requests=${count.get()} bodyBytes=${bytes.get()}")
        }
}
