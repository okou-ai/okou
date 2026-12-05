package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun captureMedia3PlaybackAndPreviewTiles() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldPlayerFactory = app.mediaPlayerFactory
        val oldInitialPreferences = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)

        val landscapeBytes =
            instrumentation.context.assets.open("media/landscape.mp4").use { it.readBytes() }
        val portraitBytes =
            instrumentation.context.assets.open("media/portrait.mp4").use { it.readBytes() }
        val posterBytes = samplePosterPng()
        val audioBytes = silentWavBytes(durationSeconds = 3)

        val chatFixture = ChatListApiFixture()
        val artifacts = ArtifactApiFixture(chatFixture, includeVideo = true).apply { install() }
        val landscapeRef = "land000001.mp4"
        val portraitRef = "port000002.mp4"
        val sentVideoId = "sent-video-1"
        val sentAudioId = "sent-audio-1"
        val sentVideoName = "Field clip.mp4"
        val sentAudioName = "Release brief.wav"
        val landscapeGrants = AtomicInteger()
        val portraitGrants = AtomicInteger()
        val posterServed = AtomicInteger()

        chatFixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    id = "11111111-1111-4111-8111-111111111111",
                    seq = 10,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Shared the clips and audio notes."},{"type":"file","fileId":"$sentVideoId","filenameSnapshot":"$sentVideoName","contentType":"video/mp4"},{"type":"file","fileId":"$sentAudioId","filenameSnapshot":"$sentAudioName","contentType":"audio/wav"}]}}""",
                ),
                historyEventWire(
                    id = "22222222-2222-4222-8222-222222222222",
                    seq = 11,
                    type = "output.message",
                    payload =
                        """{"content":"Walkthrough clips:\n\n![Landscape demo](/artifacts/$landscapeRef)\n\n![Portrait clip](/artifacts/$portraitRef)"}""",
                ),
                historyEventWire(type = "run.completed", payload = "null"),
            ),
        )

        val baseHandler = chatFixture.commandResponse
        chatFixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifact-references/$landscapeRef" -> {
                    landscapeGrants.incrementAndGet()
                    val videoUrl =
                        chatFixture.server.url("/artifact-bytes/landscape.mp4").toString()
                    val posterUrl = chatFixture.server.url("/artifact-bytes/poster.png").toString()
                    jsonResponse(
                        """{"url":"$videoUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$videoUrl","filename":"landscape-demo.mp4","contentType":"video/mp4","previewImageUrl":"$posterUrl","downloadAllowed":true,"target":{"kind":"file","id":"vid-land-1"}}""",
                    )
                }
                "/api/artifact-references/$portraitRef" -> {
                    portraitGrants.incrementAndGet()
                    val videoUrl = chatFixture.server.url("/artifact-bytes/portrait.mp4").toString()
                    jsonResponse(
                        """{"url":"$videoUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$videoUrl","filename":"portrait-clip.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"vid-port-2"}}""",
                    )
                }
                "/api/web/file-url" -> {
                    val fileId = request.requestUrl?.queryParameter("file_id")
                    val url =
                        if (fileId == sentAudioId) {
                            chatFixture.server.url("/artifact-bytes/brief.wav").toString()
                        } else {
                            chatFixture.server.url("/artifact-bytes/landscape.mp4").toString()
                        }
                    jsonResponse(
                        """{"url":"$url","downloadUrl":"$url","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}""",
                    )
                }
                "/artifact-bytes/poster.png" -> {
                    posterServed.incrementAndGet()
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(posterBytes))
                }
                "/artifact-bytes/landscape.mp4" ->
                    rangeResponse(landscapeBytes, "video/mp4", request)
                "/artifact-bytes/portrait.mp4" -> rangeResponse(portraitBytes, "video/mp4", request)
                "/artifact-bytes/brief.wav" -> rangeResponse(audioBytes, "audio/wav", request)
                else -> baseHandler(request)
            }
        }

        app.mediaPlayerFactory = null
        app.chatService = chatFixture.service
        auth.state.value = testAuthenticationState()
        val device = UiDevice.getInstance(instrumentation)
        val failures = mutableListOf<Throwable>()

        fun runThemePass(theme: UserPreferencesTheme, captureBlock: (UiDevice) -> Unit) {
            app.initialPreferences = testPreferences().copy(theme = theme)
            app.restoreApiPreferences(emptyMap())
            var scenario: ActivityScenario<MainActivity>? = null
            var jobs: List<Job> = emptyList()
            try {
                scenario = ActivityScenario.launch(MainActivity::class.java)
                device.awaitChatList(app)
                scenario.onActivity {
                    val ready =
                        checkNotNull(
                            ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                        )
                    jobs =
                        listOfNotNull(
                            ready.chats.viewModelScope.coroutineContext[Job],
                            ready.artifacts.viewModelScope.coroutineContext[Job],
                            ready.chatArtifacts.viewModelScope.coroutineContext[Job],
                        )
                }
                captureBlock(device)
            } finally {
                scenario?.close()
                runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
            }
        }

        fun await(description: String, condition: () -> Boolean) {
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice) = condition()
                    },
                    15_000,
                ) == true,
            ) {
                val nodes =
                    device
                        .findObjects(By.pkg(app.packageName))
                        .mapNotNull { obj ->
                            val d = obj.contentDescription
                            val t = obj.text
                            if (d != null || t != null)
                                "desc=$d text=$t clickable=${obj.isClickable}"
                            else null
                        }
                        .take(40)
                        .joinToString("; ")
                "$description; landscapeGrants=${landscapeGrants.get()} " +
                    "portraitGrants=${portraitGrants.get()} posterServed=${posterServed.get()}; " +
                    "nodes=[$nodes]"
            }
        }

        fun text(value: String) =
            checkNotNull(device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000))

        fun desc(value: String) =
            checkNotNull(device.wait(Until.findObject(By.pkg(app.packageName).desc(value)), 10_000))

        try {
            runThemePass(UserPreferencesTheme.LIGHT) {
                text(artifacts.sourceTitle).click()
                await("Light inline video tiles are ready") {
                    landscapeGrants.get() >= 1 &&
                        portraitGrants.get() >= 1 &&
                        posterServed.get() >= 1 &&
                        device.hasObject(By.pkg(app.packageName).desc("Landscape demo")) &&
                        device.hasObject(By.pkg(app.packageName).desc("Portrait clip"))
                }
                ScreenshotCapture.capture("chat-video-tiles-light.png")

                desc("Landscape demo").click()
                await("Landscape video renders and reports 00:03 duration") {
                    device.hasObject(By.pkg(app.packageName).textContains("00:03"))
                }
                device
                    .findObject(
                        By.pkg(app.packageName).desc(app.getString(R.string.artifact_pause)),
                    )
                    ?.click()
                ScreenshotCapture.capture("video-viewer-landscape-light.png")

                desc(app.getString(R.string.back)).click()
                desc("Portrait clip").click()
                await("Portrait video renders and reports 00:03 duration") {
                    device.hasObject(By.pkg(app.packageName).textContains("00:03"))
                }
                device
                    .findObject(
                        By.pkg(app.packageName).desc(app.getString(R.string.artifact_pause)),
                    )
                    ?.click()
                ScreenshotCapture.capture("video-viewer-portrait-light.png")

                desc(app.getString(R.string.back)).click()
                repeat(3) {
                    if (device.hasObject(By.pkg(app.packageName).text(sentAudioName))) return@repeat
                    device.swipe(
                        device.displayWidth / 2,
                        device.displayHeight / 3,
                        device.displayWidth / 2,
                        (device.displayHeight * 4) / 5,
                        20,
                    )
                }
                text(sentAudioName).click()
                desc(app.getString(R.string.artifact_play)).click()
                await("Audio preview reports 00:03 duration") {
                    device.hasObject(By.pkg(app.packageName).textContains("00:03"))
                }
                device
                    .findObject(
                        By.pkg(app.packageName).desc(app.getString(R.string.artifact_pause)),
                    )
                    ?.click()
                ScreenshotCapture.capture("audio-preview-light.png")
            }

            runThemePass(UserPreferencesTheme.DARK) {
                text(artifacts.sourceTitle).click()
                val jumpLatest = By.pkg(app.packageName).desc(app.getString(R.string.conversation_jump_latest))
                await("Dark conversation opens") {
                    device.hasObject(jumpLatest) ||
                        device.hasObject(By.pkg(app.packageName).desc("Portrait clip"))
                }
                device.findObject(jumpLatest)?.click()
                await("Dark inline video tiles are ready") {
                    landscapeGrants.get() >= 1 &&
                        portraitGrants.get() >= 1 &&
                        posterServed.get() >= 1 &&
                        device.hasObject(By.pkg(app.packageName).desc("Landscape demo")) &&
                        device.hasObject(By.pkg(app.packageName).desc("Portrait clip"))
                }
                ScreenshotCapture.capture("chat-video-tiles-dark.png")

                desc("Landscape demo").click()
                await("Dark landscape video renders and reports 00:03 duration") {
                    device.hasObject(By.pkg(app.packageName).textContains("00:03"))
                }
                device
                    .findObject(
                        By.pkg(app.packageName).desc(app.getString(R.string.artifact_pause)),
                    )
                    ?.click()
                ScreenshotCapture.capture("video-viewer-landscape-dark.png")
            }
        } catch (failure: Throwable) {
            failures += failure
            try {
                takeScreenshot().writeToTestStorage("screenshot-scenario-failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { chatFixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.initialPreferences = oldInitialPreferences
                        app.chatService = oldChats
                        app.mediaPlayerFactory = oldPlayerFactory
                        auth.state.value = oldAuth
                    },
                )) try {
                cleanup()
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun samplePosterPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.parseColor("#1F4E5F"))
        val paint = Paint().apply { color = Color.parseColor("#E2845A") }
        canvas.drawRect(96f, 48f, 224f, 132f, paint)
        return ByteArrayOutputStream().use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            bitmap.recycle()
            out.toByteArray()
        }
    }

    private fun rangeResponse(
        payload: ByteArray,
        contentType: String,
        request: RecordedRequest,
    ): MockResponse {
        val range = request.getHeader("Range")
        if (range != null && range.startsWith("bytes=")) {
            val parts = range.removePrefix("bytes=").split('-', limit = 2)
            val start = parts[0].toInt()
            val end = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt() ?: (payload.size - 1)
            val clampedEnd = end.coerceAtMost(payload.size - 1)
            val slice = payload.copyOfRange(start, clampedEnd + 1)
            return MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Type", contentType)
                .setHeader("Accept-Ranges", "bytes")
                .setHeader("Content-Range", "bytes $start-$clampedEnd/${payload.size}")
                .setHeader("Content-Length", slice.size)
                .setBody(Buffer().write(slice))
        }
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", contentType)
            .setHeader("Accept-Ranges", "bytes")
            .setHeader("Content-Length", payload.size)
            .setBody(Buffer().write(payload))
    }

    private fun silentWavBytes(durationSeconds: Int): ByteArray {
        val sampleRate = 8_000
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val dataSize = byteRate * durationSeconds
        val header =
            ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1)
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort((channels * bitsPerSample / 8).toShort())
                putShort(bitsPerSample.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataSize)
            }
        return ByteArrayOutputStream(44 + dataSize)
            .apply {
                write(header.array())
                write(ByteArray(dataSize))
            }
            .toByteArray()
    }
}
