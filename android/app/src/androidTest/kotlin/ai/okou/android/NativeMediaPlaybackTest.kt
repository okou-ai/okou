package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class NativeMediaPlaybackTest {
    @Test
    fun exoPlayerStreamsVideoCachesAcrossSignatureRotationAndPlaysAudioOnApi35() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldPlayerFactory = app.mediaPlayerFactory
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)

        val videoBytes =
            instrumentation.context.assets.open("media/landscape.mp4").use { it.readBytes() }
        val audioBytes = silentWavBytes(durationSeconds = 3)
        val chatFixture = ChatListApiFixture()
        val artifacts = ArtifactApiFixture(chatFixture, includeVideo = true).apply { install() }

        val videoGrants = AtomicInteger()
        val videoByteReads = AtomicInteger()
        val audioByteReads = AtomicInteger()
        val videoRef = "walk000001.mp4"
        val audioAttachment = "native-audio-1"
        val audioFilename = "Release recording.wav"

        chatFixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777772",
                    seq = 17,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"file","fileId":"$audioAttachment","filenameSnapshot":"$audioFilename","contentType":"audio/wav"}]}}""",
                ),
                historyEventWire(type = "run.completed", payload = "null"),
            ),
        )

        val baseHandler = chatFixture.commandResponse
        chatFixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${artifacts.video.id}" -> {
                    val response = baseHandler(request)
                    val body = JSONObject(checkNotNull(response?.getBody()).readUtf8())
                    body.getJSONObject("file").put("url", "/artifacts/$videoRef")
                    jsonResponse(body.toString())
                }
                "/api/artifact-references/$videoRef" -> {
                    val sig = videoGrants.incrementAndGet()
                    val url =
                        chatFixture.server
                            .url("/artifact-bytes/landscape.mp4?X-Amz-Signature=$sig")
                            .toString()
                    jsonResponse(
                        """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"walkthrough.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"${artifacts.video.id}"}}""",
                    )
                }
                "/artifact-bytes/landscape.mp4" -> {
                    videoByteReads.incrementAndGet()
                    rangeResponse(videoBytes, "video/mp4", request)
                }
                "/api/web/file-url" -> {
                    val url = chatFixture.server.url("/artifact-bytes/recording.wav").toString()
                    jsonResponse(
                        """{"url":"$url","downloadUrl":"$url","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}""",
                    )
                }
                "/artifact-bytes/recording.wav" -> {
                    audioByteReads.incrementAndGet()
                    rangeResponse(audioBytes, "audio/wav", request)
                }
                else -> baseHandler(request)
            }
        }

        app.mediaPlayerFactory = null
        app.chatService = chatFixture.service
        auth.state.value = testAuthenticationState()
        val device = UiDevice.getInstance(instrumentation)
        var scenario: ActivityScenario<MainActivity>? = null
        var jobs: List<Job> = emptyList()
        val failures = mutableListOf<Throwable>()

        try {
            scenario = ActivityScenario.launch(MainActivity::class.java)
            fun await(description: String, condition: () -> Boolean) {
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) = condition()
                        },
                        15_000,
                    ) == true,
                ) {
                    "$description; videoGrants=${videoGrants.get()} videoReads=${videoByteReads.get()} audioReads=${audioByteReads.get()}"
                }
            }
            fun text(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000),
                )
            fun desc(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).desc(value)), 10_000),
                )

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

            desc(app.getString(R.string.chat_search_workspace)).click()
            text(app.getString(R.string.chat_search_artifacts)).click()
            desc(app.getString(ArtifactsR.string.artifact_type_filter)).click()
            text(app.getString(ArtifactsR.string.artifact_filter_files)).click()
            text(artifacts.video.title).click()

            val playLabel = app.getString(MediaR.string.artifact_play)
            desc(playLabel)
            assertEquals(0, videoByteReads.get())
            desc(playLabel).click()

            await("Real ExoPlayer prepares video and reports 00:03 duration") {
                device.hasObject(By.pkg(app.packageName).textContains("00:03"))
            }
            assertTrue(videoByteReads.get() >= 1)
            await("SimpleCache persists remote video bytes") {
                app.mediaCache.cache.keys.isNotEmpty()
            }
            val readsAfterFirstPlay = videoByteReads.get()

            desc(app.getString(R.string.artifact_return_list)).click()
            text(artifacts.video.title).click()
            desc(playLabel).click()
            await("Reopened video with rotated presigned URL plays from SimpleCache") {
                videoGrants.get() >= 2 &&
                    device.hasObject(By.pkg(app.packageName).textContains("00:03"))
            }
            assertEquals(readsAfterFirstPlay, videoByteReads.get())

            desc(app.getString(R.string.artifact_return_list)).click()
            desc(app.getString(UiR.string.back)).click()
            text(artifacts.sourceTitle).click()
            text(audioFilename).click()
            desc(playLabel).click()
            await("Real ExoPlayer prepares audio and reports 00:03 duration") {
                audioByteReads.get() >= 1 &&
                    device.hasObject(By.pkg(app.packageName).textContains("00:03"))
            }
        } catch (failure: Throwable) {
            failures += failure
            try {
                takeScreenshot().writeToTestStorage("native-media-playback-failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } },
                    { chatFixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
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
