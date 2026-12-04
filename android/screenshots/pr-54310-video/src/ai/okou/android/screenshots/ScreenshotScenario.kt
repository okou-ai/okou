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
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.VideoView
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.math.abs
import kotlin.math.roundToInt
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test fun chatPoster() = chatPlayback(portrait = false)

    @Test fun portraitPlayback() = chatPlayback(portrait = true)

    @Test fun darkPlayback() = chatPlayback(portrait = false, dark = true)

    @Test
    fun audioControls() {
        withFixture("audio") { api, launch ->
            val audio = InlineImageFixture(api, "audio00001.mp4", "audio/mp4")
            audio.filename = "Release audio.mp4"
            audio.install(
                latest = "[Release audio](/artifacts/${audio.readyReference})",
                earlier = false,
            )
            launch()
            text("Personal chat").click()
            text("File")
            text("Release audio").click()
            await(By.pkg(app.packageName).textStartsWith("Audio"))
            await(By.desc(app.getString(R.string.artifact_play)))
            capture("08-audio-controls")
        }
    }

    private fun chatPlayback(portrait: Boolean, dark: Boolean = false) {
        withFixture("chat", dark = dark) { api, launch ->
            val clip = InlineImageFixture(api, "video00001", "video/mp4")
            clip.filename = "Release walkthrough.mp4"
            clip.install(
                latest =
                    "Here is the release walkthrough.\n\n![Release walkthrough](/artifacts/video00001)",
                earlier = false,
            )
            val originalRequested = AtomicBoolean()
            val movie =
                instrumentation.context.assets
                    .open(if (portrait) "pr54310-portrait.mp4" else "pr54310-walkthrough.mp4")
                    .use {
                        it.readBytes()
                    }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/inline-original/${clip.readyReference}") {
                    check(
                        request.getHeader("Authorization") == null &&
                            request.getHeader("Cookie") == null,
                    )
                    originalRequested.set(true)
                    movieResponse(request, movie)
                } else previous(request)
            }
            val activity = launch()
            text("Personal chat").click()
            await(By.pkg(app.packageName).textContains("Here is the release walkthrough."))
            waitForPoster()
            check(
                clip.references.contains(clip.readyReference) &&
                    clip.thumbnails.contains(clip.readyReference),
            )
            check(!originalRequested.get())
            if (!portrait && !dark) capture("01-chat-video-poster")

            // MediaHTTPConnection uses the platform HTTPS client. Use the live fixture's trust
            // manager for this test client and restore the previous socket factory afterward.
            val oldFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
            try {
                val fixtureTrust =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                        .apply {
                            init(null as KeyStore?)
                        }
                        .trustManagers
                HttpsURLConnection.setDefaultSSLSocketFactory(
                    SSLContext.getInstance("TLS")
                        .apply { init(null, fixtureTrust, null) }
                        .socketFactory,
                )
                val label = await(By.pkg(app.packageName).desc("Release walkthrough"))
                checkNotNull(label.parent).also { check(it.isClickable) }.click()
                awaitPlayback(activity)
                check(originalRequested.get()) { "The player never requested the MP4" }
                activity.onActivity { owner ->
                    val player = checkNotNull(owner.window.decorView.video())
                    val viewport = player.parent as ViewGroup
                    val ratio = if (portrait) 9.0 / 16 else 16.0 / 9
                    val width = minOf(viewport.width.toDouble(), viewport.height * ratio)
                    val height = width / ratio
                    check(
                        abs(player.width - width.roundToInt()) <= 1 &&
                            abs(player.height - height.roundToInt()) <= 1,
                    ) {
                        "Player ${player.width}x${player.height} for ${viewport.width}x${viewport.height}, aspect $ratio"
                    }
                    check(abs(player.left - (viewport.width - player.right)) <= 1)
                    check(abs(player.top - (viewport.height - player.bottom)) <= 1)
                    Log.i(
                        "VideoAcceptance",
                        "Fitted ${player.width}x${player.height} in ${viewport.width}x${viewport.height}",
                    )
                }
                capture(
                    when {
                        dark -> "07-dark-playback"
                        portrait -> "05-portrait-playback"
                        else -> "04-native-playback"
                    },
                )
                if (!portrait && !dark) checkTransportControls(activity)
            } finally {
                HttpsURLConnection.setDefaultSSLSocketFactory(oldFactory)
            }
        }
    }

    @Test
    fun catalogPoster() {
        withFixture("catalog") { api, launch ->
            val catalog = ArtifactApiFixture(api, includeVideo = true).apply { install() }
            val clip = InlineImageFixture(api)
            clip.install(earlier = false)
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
                            api.server.url("/inline-thumbnail/${clip.readyReference}").toString(),
                        )
                    jsonResponse(body.toString())
                } else response
            }
            launch()
            await(By.pkg(app.packageName).desc(app.getString(R.string.workspace_artifacts))).click()
            text("Files").click()
            text(catalog.video.title).click()
            text(app.getString(R.string.artifact_play))
            waitForPoster()
            capture("03-artifact-video-poster")
        }
    }

    @Test
    fun sentAttachmentWithNoPoster() {
        withFixture("attachment") { api, launch ->
            val filename = "Release walkthrough.mp4"
            val authorized = AtomicBoolean()
            val respond = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/web/file-url") {
                    authorized.set(true)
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
            await(By.pkg(app.packageName).textContains("Here is the recording."))
            await(By.pkg(app.packageName).descContains(filename))
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice) = authorized.get()
                    },
                    10_000,
                ),
            ) {
                "The attachment was not authorized"
            }
            device.waitForIdle()
            capture("02-attachment-no-poster")
        }
    }

    private fun withFixture(
        name: String,
        dark: Boolean = false,
        scenario: (ChatListApiFixture, () -> ActivityScenario<MainActivity>) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldService = app.chatService
        val preferences = app.snapshotApiPreferences()
        val initialPreferences = app.initialPreferences
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val api = ChatListApiFixture()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            app.initialPreferences =
                testPreferences()
                    .copy(
                        theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                    )
            app.chatService = api.service
            auth.state.value = testAuthenticationState(user = "video-${UUID.randomUUID()}")
            scenario(api) {
                val respond = api.commandResponse
                api.commandResponse = { request ->
                    Log.i("VideoAcceptance", "Fixture request: ${request.requestUrl?.encodedPath}")
                    respond(request)
                }
                activity = ActivityScenario.launch(MainActivity::class.java)
                device.awaitChatList(app)
                checkNotNull(activity)
            }
        } catch (failure: Throwable) {
            runCatching { ScreenshotCapture.capture("failure-$name.png") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage().openOutputFile("failure-$name.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            throw failure
        } finally {
            activity?.close()
            api.close()
            cache.restore()
            app.restoreApiPreferences(preferences)
            app.initialPreferences = initialPreferences
            app.chatService = oldService
            auth.state.value = oldAuth
        }
    }

    private fun text(label: String) = await(By.pkg(app.packageName).text(label))

    private fun movieResponse(request: RecordedRequest, bytes: ByteArray): MockResponse {
        val response =
            MockResponse()
                .setHeader("Content-Type", "video/mp4")
                .setHeader("Accept-Ranges", "bytes")
        val range = request.getHeader("Range") ?: return response.setBody(Buffer().write(bytes))
        val match = checkNotNull(Regex("bytes=(\\d+)-(\\d*)").matchEntire(range)) { range }
        val first = match.groupValues[1].toInt()
        if (first > bytes.lastIndex)
            return response.setResponseCode(416).setHeader("Content-Range", "bytes */${bytes.size}")
        val last =
            match.groupValues[2].toIntOrNull()?.coerceAtMost(bytes.lastIndex) ?: bytes.lastIndex
        return response
            .setResponseCode(206)
            .setHeader("Content-Range", "bytes $first-$last/${bytes.size}")
            .setBody(Buffer().write(bytes, first, last - first + 1))
    }

    private fun View.video(): VideoView? =
        when (this) {
            is VideoView -> this
            is ViewGroup -> children.firstNotNullOfOrNull { it.video() }
            else -> null
        }

    private fun checkTransportControls(scenario: ActivityScenario<MainActivity>) {
        await(By.desc(app.getString(R.string.artifact_pause))).click()
        scenario.onActivity { owner -> check(owner.window.decorView.video()?.isPlaying == false) }
        val seek = await(By.desc(app.getString(R.string.artifact_play_media))).visibleBounds
        device.swipe(
            seek.left + seek.width() / 5,
            seek.centerY(),
            seek.left + seek.width() * 2 / 3,
            seek.centerY(),
            12,
        )
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean {
                        var sought = false
                        scenario.onActivity { owner ->
                            sought =
                                (owner.window.decorView.video()?.currentPosition ?: -1) in
                                    5_000..8_000
                        }
                        return sought
                    }
                },
                5_000,
            ),
        )
        capture("06-m3-controls-paused")
        await(By.desc(app.getString(R.string.artifact_play))).click()
        awaitPlayback(scenario, minimumStart = 5_000)
        Log.i("VideoAcceptance", "Paused, sought and resumed using the Material 3 controls")
    }

    private fun awaitPlayback(scenario: ActivityScenario<MainActivity>, minimumStart: Int = 0) {
        var lastPosition = -1
        var firstPosition: Int? = null
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean {
                        var advanced = false
                        scenario.onActivity { activity ->
                            val player = activity.window.decorView.video()
                            if (player?.isPlaying == true && player.duration in 9900..10100) {
                                lastPosition = player.currentPosition
                                val first = firstPosition
                                if (first == null) {
                                    check(lastPosition >= minimumStart) {
                                        "Playback started at $lastPosition ms, expected at least $minimumStart ms"
                                    }
                                    firstPosition = lastPosition
                                } else advanced = lastPosition - first >= 500
                            }
                        }
                        return advanced
                    }
                },
                15_000,
            ),
        ) {
            "Native playback did not advance: first=$firstPosition last=$lastPosition"
        }
        Log.i(
            "VideoAcceptance",
            "Native playback advanced from $firstPosition ms to $lastPosition ms",
        )
    }

    private fun capture(name: String) {
        ScreenshotCapture.capture("$name.png")
        TestStorage().openOutputFile("$name.xml").use { device.dumpWindowHierarchy(it) }
    }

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
