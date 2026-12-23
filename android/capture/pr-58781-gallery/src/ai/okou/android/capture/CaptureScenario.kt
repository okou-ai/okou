package ai.okou.android.capture

import ai.okou.android.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun media() =
        runNativeCase("gallery-failure", "gallery-hierarchy") {
            val auth = preserveAuth()
            preserveAppState()
            val api = autoClose(ChatListApiFixture())
            val train =
                instrumentation.context.assets.open("gallery-train.jpg").use {
                    checkNotNull(BitmapFactory.decodeStream(it))
                }
            val textures =
                listOf(
                    R.drawable.avatar_texture_dash_pink_pink,
                    R.drawable.avatar_texture_drop_lightblue_blue,
                    R.drawable.avatar_texture_loop_yellow_orange,
                    R.drawable.avatar_texture_stripe_lime_green,
                    R.drawable.avatar_texture_dash_coral_red,
                    R.drawable.avatar_texture_drop_blue_navy,
                    R.drawable.avatar_texture_loop_orange_amber,
                    R.drawable.avatar_texture_stripe_teal_pine,
                )
            val bitmaps =
                listOf(train) +
                    textures.map {
                        checkNotNull(
                            BitmapFactory.decodeResource(
                                app.resources,
                                it,
                                BitmapFactory.Options().apply { inScaled = false },
                            ),
                        )
                    }
            val covers =
                bitmaps
                    .mapIndexed { index, bitmap ->
                        val output = ByteArrayOutputStream()
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                        "gallery00$index.png" to output.toByteArray()
                    }
                    .toMap()
            val links =
                covers.keys
                    .mapIndexed { index, file -> "[0${index+1}](https://a.okou.io/$file)" }
                    .joinToString(" · ")
            val reply =
                "**Nine cover options**\n\nThe train works as a wide header. Try a square design for your profile.\n\n$links"
            api.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        "input",
                        17,
                        CHAT_PERSONAL,
                        "input.prompt",
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Show me the cover options."}]}}""",
                    ),
                    historyEventWire(
                        "output",
                        23,
                        CHAT_PERSONAL,
                        payload = JSONObject().put("content", reply).toString(),
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        37,
                        CHAT_PERSONAL,
                        "run.completed",
                        "null",
                    ),
                ),
            )
            api.interceptCommand { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                val file = path.substringAfterLast('/')
                val bytes = covers[file]
                when {
                    path == "/api/feature-switches/enabled" ->
                        jsonResponse("""{"enabled":["chatMediaGallery"]}""")
                    bytes != null && path == "/api/artifact-references/$file" -> {
                        val url = api.server.url("/covers/$file").toString()
                        jsonResponse(
                            """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","downloadAllowed":true,"filename":"$file","contentType":"image/png","previewImageUrl":"$url","target":{"kind":"file","id":"$file"}}""",
                        )
                    }
                    bytes != null && path == "/covers/$file" ->
                        MockResponse()
                            .setHeader("Content-Type", "image/png")
                            .setBody(Buffer().write(bytes))
                    else -> null
                }
            }
            replace(app::chatService, api.service)
            auth.state.value = testAuthenticationState()
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            nav.reveal(
                    chatListRegion(app),
                    app.pkgSelector().clickable(true).hasDescendant(app.pkgText("Personal chat")),
                    requireFullAction = true,
                )
                .click()
            fun strip(index: Int, selected: Boolean) =
                nav.await(app.pkgSelector().desc("0$index")) {
                    it.visibleBounds.width() < device.displayWidth / 3 &&
                        it.isSelected == selected &&
                        it.isEnabled
                }
            fun photo(index: Int) =
                nav.await(app.pkgSelector().desc("0$index")) {
                    it.visibleBounds.width() > device.displayWidth / 2 &&
                        it.visibleBounds.height() > device.displayWidth / 4 &&
                        it.isClickable
                }
            fun settled(index: Int) {
                strip(index, true)
                photo(index)
                SystemClock.sleep(700)
            }
            fun drag(from: Int, to: Int) {
                val rect = photo(from).visibleBounds
                val left = rect.left + rect.width() / 7
                val right = rect.right - rect.width() / 7
                check(
                    device.swipe(
                        if (to > from) right else left,
                        rect.centerY(),
                        if (to > from) left else right,
                        rect.centerY(),
                        72,
                    ),
                )
                settled(to)
            }
            fun choose(index: Int) {
                strip(index, false).click()
                settled(index)
            }
            settled(1)
            ScreenCapture.recordVideo("gallery.mp4") {
                SystemClock.sleep(880)
                drag(1, 2)
                drag(2, 3)
                drag(3, 2)
                choose(4)
                choose(1)
                choose(3)
                strip(3, true)
            }
        }
}
