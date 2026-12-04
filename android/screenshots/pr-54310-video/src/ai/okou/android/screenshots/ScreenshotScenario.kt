package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun chatAndArtifactPosters() {
        withFixture { api, launch ->
            val catalog = ArtifactApiFixture(api, includeVideo = true).apply { install() }
            val clip = InlineImageFixture(api, "video00001", "video/mp4")
            clip.filename = "Release walkthrough.mp4"
            clip.install(
                latest =
                    "Here is the release walkthrough.\n\n![Release walkthrough](/artifacts/video00001)",
                earlier = false,
            )
            val respond = api.commandResponse
            api.commandResponse = { request ->
                val response = respond(request)
                if (
                    request.requestUrl?.encodedPath == "/api/artifacts/catalog/${catalog.video.id}"
                ) {
                    val body = JSONObject(checkNotNull(response?.getBody()).readUtf8())
                    body
                        .getJSONObject("file")
                        .put(
                            "previewImageUrl",
                            api.server.url("/inline-thumbnail/video00001").toString(),
                        )
                    jsonResponse(body.toString())
                } else response
            }
            launch()
            text(catalog.sourceTitle).click()
            await(By.pkg(app.packageName).desc("Release walkthrough").clickable(true))
            waitForPoster()
            check(clip.originals.isEmpty())
            ScreenshotCapture.capture("01-chat-video-poster.png")

            device.pressBack()
            device.awaitChatList(app)
            await(By.pkg(app.packageName).desc(app.getString(R.string.workspace_artifacts))).click()
            text("Files").click()
            text(catalog.video.title).click()
            text(app.getString(R.string.artifact_play))
            waitForPoster()
            ScreenshotCapture.capture("03-artifact-video-poster.png")
        }
    }

    @Test
    fun sentAttachmentWithNoPoster() {
        withFixture { api, launch ->
            val filename = "Release walkthrough.mp4"
            val respond = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/web/file-url") {
                    val url = api.server.url("/fixture/walkthrough.mp4")
                    jsonResponse(
                        """{"url":"$url","downloadUrl":"$url","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}""",
                    )
                } else respond(request)
            }
            api.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 17,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Here is the recording."},{"type":"file","fileId":"recording","filenameSnapshot":"$filename","contentType":"video/mp4"}]}}""",
                    ),
                    historyEventWire(type = "run.completed", payload = "null"),
                ),
            )
            launch()
            text("Personal chat").click()
            await(By.pkg(app.packageName).desc(filename).clickable(true))
            device.waitForIdle()
            ScreenshotCapture.capture("02-attachment-no-poster.png")
        }
    }

    private fun withFixture(scenario: (ChatListApiFixture, () -> Unit) -> Unit) {
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldService = app.chatService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val api = ChatListApiFixture()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            app.chatService = api.service
            auth.state.value = testAuthenticationState(user = "video-${UUID.randomUUID()}")
            scenario(api) {
                activity = ActivityScenario.launch(MainActivity::class.java)
                device.awaitChatList(app)
            }
        } finally {
            activity?.close()
            api.close()
            cache.restore()
            app.restoreApiPreferences(preferences)
            app.chatService = oldService
            auth.state.value = oldAuth
        }
    }

    private fun text(label: String) = await(By.pkg(app.packageName).text(label))

    private fun await(selector: BySelector) =
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }

    private fun waitForPoster() {
        // This color fills the bars of the fixture chart, after the image is decoded and painted.
        val ink = Color.rgb(141, 74, 53)
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean {
                        val capture = takeScreenshot()
                        val pixels =
                            if (capture.config == Bitmap.Config.HARDWARE)
                                checkNotNull(capture.copy(Bitmap.Config.ARGB_8888, false))
                            else capture
                        try {
                            var samples = 0
                            for (y in 0 until pixels.height step 12) {
                                for (x in 0 until pixels.width step 12) {
                                    if (pixels.getPixel(x, y) == ink) samples++
                                }
                                if (samples >= 20) return true
                            }
                            return false
                        } finally {
                            if (pixels !== capture) pixels.recycle()
                            capture.recycle()
                        }
                    }
                },
                10_000,
            ),
        ) {
            "The video poster was not visible"
        }
    }
}
