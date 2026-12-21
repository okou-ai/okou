package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.MultipartReader
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceServiceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun withService(
        canRead: () -> Boolean = { true },
        test: suspend MockWebServer.(VoiceService) -> Unit,
    ) = runTest {
        MockWebServer().use { server ->
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-session" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                        server.test(CanonicalVoiceService(api, transfers, canRead))
                    }
                }
        }
    }

    private val fileId = "12345678-1234-4234-8234-123456789abc"

    private fun quota() = jsonResponse("""{"allowed":true,"count":0,"limit":null}""")

    private fun speech(text: String) = jsonResponse("""{"transcript":"$text","language":"en"}""")

    private fun oneSecondWav() = encodeVoiceWav(ShortArray(VoiceSampleRate), VoiceSampleRate)

    private fun MockWebServer.enqueueFileUrl(signed: HttpUrl = url("/audio")): HttpUrl =
        signed.also {
            enqueue(
                jsonResponse(
                    """{"url":"$it","downloadUrl":"$it","expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                ),
            )
        }

    private fun MockWebServer.enqueueAll(vararg responses: MockResponse) =
        responses.forEach(::enqueue)

    private fun MockWebServer.enqueueQuotaSpeech(text: String, vararg after: MockResponse) =
        enqueueAll(quota(), speech(text), *after)

    @Test
    fun syncedRecordingIsTranscribedInOrderWithOverlapAndOneEditorContext() =
        withService { service ->
            val samples = ShortArray(150 * VoiceSampleRate) { it.toShort() }
            val wav = encodeVoiceWav(samples, samples.size)
            enqueueFileUrl()
            enqueue(MockResponse().setBody(Buffer().write(wav)))
            enqueueQuotaSpeech(
                "First",
                httpStatusResponse(204),
                speech("Last"),
                jsonResponse("""{"text":"First and last."}"""),
            )
            val audio = service.readClip(null, fileId)
            assertArrayEquals(wav, audio)
            assertEquals("First and last.", service.dictate(audio, "abc", 1, 2))
            assertEquals("/api/web/file-url", requireRequest().requestUrl?.encodedPath)
            assertNull(requireRequest().getHeader("Authorization"))
            assertEquals("/api/voice-io/quota", requireRequest().path)
            fun segment(from: Int, until: Int, overlap: Int, previous: String) {
                val request = requireRequest()
                assertEquals("/api/voice-io/transcribe/segment", request.path)
                val boundary =
                    checkNotNull(request.getHeader("Content-Type")).substringAfter("boundary=")
                MultipartReader(request.body, boundary).use { reader ->
                    val pcm = samples.copyOfRange(from * VoiceSampleRate, until * VoiceSampleRate)
                    assertArrayEquals(
                        encodeVoiceWav(pcm, pcm.size),
                        checkNotNull(reader.nextPart()).body.readByteArray(),
                    )
                    val options =
                        """{"previousTranscript":"$previous","overlapDurationSeconds":$overlap,"totalDurationSeconds":150.0}"""
                    assertEquals(
                        Json.parseToJsonElement(options),
                        Json.parseToJsonElement(checkNotNull(reader.nextPart()).body.readUtf8()),
                    )
                    assertEquals(
                        """{"before":"a","selected":"b","after":"c"}""",
                        checkNotNull(reader.nextPart()).body.readUtf8(),
                    )
                    assertNull(reader.nextPart())
                }
            }
            segment(0, 75, 0, "")
            segment(73, 148, 2, "First")
            segment(146, 150, 2, "First")
            val polish = requireRequest()
            assertEquals("/api/voice-io/polish/segments", polish.path)
            assertEquals("""{"segments":["First","Last"]}""", polish.body.readUtf8())
        }

    @Test
    fun aClipAtTheServiceLimitKeepsItsFullWaveformAndUsesOneRequest() = withService { service ->
        val samples = ShortArray(75 * VoiceSampleRate)
        samples[samples.lastIndex] = Short.MAX_VALUE
        val file = folder.newFile("synced.wav")
        file.writeBytes(encodeVoiceWav(samples, samples.size))
        assertTrue(voicePreview(file).last() > 0f)
        enqueueQuotaSpeech("Complete", httpStatusResponse(503))
        val audio = service.readClip(file, null)
        assertEquals(75.0, wavDurationSeconds(audio), 0.0)
        assertEquals("Complete", service.dictate(audio, "", 0, 0))
        assertEquals(3, requestCount)
    }

    @Test
    fun aLaterSegmentFailureNeverReturnsAPartialTranscript() = withService { service ->
        val samples = ShortArray(76 * VoiceSampleRate)
        enqueueQuotaSpeech("Partial", httpStatusResponse(429))
        val failure = runCatching {
            service.dictate(encodeVoiceWav(samples, samples.size), "", 0, 0)
        }
            .exceptionOrNull()
        assertEquals(429, (failure as ApiFailure.Http).status)
        assertEquals(3, requestCount)
    }

    @Test
    fun resolveAndVoiceQuotaRetryTransientFailuresWhileTranscriptionDoesNot() =
        withService { service ->
            enqueue(httpStatusResponse(503, "0"))
            val signed = enqueueFileUrl()
            enqueueAll(httpStatusResponse(503, "0"), quota(), httpStatusResponse(503, "0"))

            assertEquals(signed, service.resolve(fileId))
            val failure = runCatching {
                service.dictate(oneSecondWav(), "", 0, 0)
            }
                .exceptionOrNull()
            assertEquals(503, (failure as ApiFailure.Http).status)

            assertEquals("/api/web/file-url", requireRequest().requestUrl?.encodedPath)
            assertEquals("/api/web/file-url", requireRequest().requestUrl?.encodedPath)
            assertEquals("/api/voice-io/quota", requireRequest().path)
            assertEquals("/api/voice-io/quota", requireRequest().path)
            assertEquals("/api/voice-io/transcribe/segment", requireRequest().path)
            assertEquals(5, requestCount)
        }

    @Test
    fun resolveAndVoiceQuotaStopWhenReadGateRetiresBeforeOrDuringRetry() {
        val authorized = AtomicBoolean(false)
        withService(canRead = authorized::get) { service ->
            val wav = oneSecondWav()
            assertTrue(
                runCatching { service.resolve(fileId) }.exceptionOrNull() is CancellationException,
            )
            assertTrue(
                runCatching { service.dictate(wav, "", 0, 0) }.exceptionOrNull()
                    is CancellationException,
            )
            assertEquals(0, requestCount)

            val attempts = AtomicInteger(0)
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        attempts.incrementAndGet()
                        authorized.set(false)
                        return httpStatusResponse(503, "0")
                    }
                }
            authorized.set(true)
            assertTrue(
                runCatching { service.resolve(fileId) }.exceptionOrNull() is CancellationException,
            )
            assertEquals(1, attempts.get())

            authorized.set(true)
            assertTrue(
                runCatching { service.dictate(wav, "", 0, 0) }.exceptionOrNull()
                    is CancellationException,
            )
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun signedClip401IsNotASessionFailureWhileApi401Is() = withService { service ->
        enqueueFileUrl()
        enqueue(httpStatusResponse(401))
        val downloadFailure = runCatching { service.readClip(null, fileId) }.exceptionOrNull()
        assertTrue(downloadFailure is SignedTransferHttpException)
        assertEquals(401, (downloadFailure as SignedTransferHttpException).status)
        assertFalse(downloadFailure.isWorkspaceSessionFailure())

        enqueue(httpStatusResponse(401))
        val resolveUnauthorized = runCatching { service.resolve(fileId) }.exceptionOrNull()
        assertEquals(401, (resolveUnauthorized as ApiFailure.Http).status)
        assertTrue(resolveUnauthorized.isWorkspaceSessionFailure())

        enqueueQuotaSpeech("Raw", httpStatusResponse(401))
        val polishFailure = runCatching {
            service.dictate(oneSecondWav(), "", 0, 0)
        }
            .exceptionOrNull()
        assertEquals(401, (polishFailure as ApiFailure.Http).status)
        assertTrue(polishFailure.isWorkspaceSessionFailure())
        assertEquals(6, requestCount)
    }
}
