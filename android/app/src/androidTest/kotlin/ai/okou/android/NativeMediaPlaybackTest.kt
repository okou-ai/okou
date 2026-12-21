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
import androidx.test.ext.junit.runners.AndroidJUnit4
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

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class NativeMediaPlaybackTest {
    @Test
    fun exoPlayerStreamsVideoCachesAcrossSignatureRotationAndPlaysAudioOnApi35() =
        runNativeCase("native-media-playback-failure.png") {
            val auth = preserveAuth()
            val oldChats = app.chatService
            val oldPlayerFactory = app.mediaPlayerFactory
            onCleanup {
                app.chatService = oldChats
                app.mediaPlayerFactory = oldPlayerFactory
            }
            preserveAppState()
            val chatFixture = ChatListApiFixture()
            onCleanup { chatFixture.close() }

            val videoBytes =
                instrumentation.context.assets.open("media/landscape.mp4").use { it.readBytes() }
            val audioBytes = silentWavBytes(durationSeconds = 3)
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
            var scenario: ActivityScenario<MainActivity>? = null
            var jobs: List<Job> = emptyList()
            onCleanup { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } }
            onCleanup { scenario?.close() }

            scenario = ActivityScenario.launch(MainActivity::class.java)
            fun await(description: String, condition: () -> Boolean) {
                check(device.waitCondition(timeoutMs = 15_000) { condition() }) {
                    "$description; videoGrants=${videoGrants.get()} videoReads=${videoByteReads.get()} audioReads=${audioByteReads.get()}"
                }
            }
            fun text(value: String) = checkNotNull(device.waitObject(app.pkgText(value)))
            fun text(id: Int) = checkNotNull(device.waitObject(app.pkgText(id)))
            fun desc(id: Int) = checkNotNull(device.waitObject(app.pkgDesc(id)))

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

            desc(R.string.chat_search_workspace).click()
            text(R.string.chat_search_artifacts).click()
            desc(ArtifactsR.string.artifact_type_filter).click()
            text(ArtifactsR.string.artifact_filter_files).click()
            text(artifacts.video.title).click()

            desc(MediaR.string.artifact_play)
            assertEquals(0, videoByteReads.get())
            desc(MediaR.string.artifact_play).click()

            await("Real ExoPlayer prepares video and reports 00:03 duration") {
                device.hasObject(app.pkgSelector().textContains("00:03"))
            }
            assertTrue(videoByteReads.get() >= 1)
            await("SimpleCache persists remote video bytes") {
                app.mediaCache.cache.keys.isNotEmpty()
            }
            val readsAfterFirstPlay = videoByteReads.get()

            desc(R.string.artifact_return_list).click()
            text(artifacts.video.title).click()
            desc(MediaR.string.artifact_play).click()
            await("Reopened video with rotated presigned URL plays from SimpleCache") {
                videoGrants.get() >= 2 && device.hasObject(app.pkgSelector().textContains("00:03"))
            }
            assertEquals(readsAfterFirstPlay, videoByteReads.get())

            desc(R.string.artifact_return_list).click()
            desc(UiR.string.okou_back).click()
            text(artifacts.sourceTitle).click()
            text(audioFilename).click()
            desc(MediaR.string.artifact_play).click()
            await("Real ExoPlayer prepares audio and reports 00:03 duration") {
                audioByteReads.get() >= 1 &&
                    device.hasObject(app.pkgSelector().textContains("00:03"))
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
