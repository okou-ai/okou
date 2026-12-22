package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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

class VoiceMessageTest {
    @get:Rule val folder = TemporaryFolder()
    private val first = "12345678-1234-4234-8234-123456789abc"
    private val second = "22222222-2222-4222-8222-222222222222"

    @Test
    fun voiceDraftRoundTripKeepsOrderWithoutFileMetadataOrDuplicateFileParts() {
        val clips = listOf(voiceReference(first), voiceReference(second))
        val voiceOnly: ComposerDraft = plainDraftDocument("", clips)
        assertEquals(JsonNull, voiceOnly["draftAttachments"])
        assertEquals(listOf(first, second), voiceOnly.messageParts()?.single()?.voiceClipIds())
        assertTrue(checkNotNull(voiceOnly.editableContent()).hasContent)
        val file = ChatAttachmentReference("doc", "Notes.txt", "text/plain", 4L, "/test.txt")
        val mixed = plainDraftDocument("Hello", listOf(file) + clips)
        assertEquals(listOf(file), mixed.attachmentReferences())
        val draft = checkNotNull(mixed.editableContent())
        assertEquals("Hello", draft.text)
        assertEquals(listOf(file) + clips, draft.attachments)
        val edited: ComposerDraft = plainDraftDocument("Edited", draft.attachments)
        val parts = checkNotNull(edited.messageParts())
        assertEquals(listOf("voice", "text", "file"), parts.map { it.stringField("type") })
        assertEquals(3, wireMessage(parts).parts.size)
    }

    @Test
    fun suggestionHandoffKeepsClipsSeparateFromOpaquePartsAndOrdinaryFiles() {
        val clip = voiceReference(first)
        val parts =
            listOf(
                Json.parseToJsonElement("""{"type":"additional_info","text":"Context"}""")
                    .jsonObject,
                voicePart(listOf(clip)),
                textDraftPart("Hello"),
            )
        val files = listOf(clip)
        val merged = parts.withDraftFiles(files)
        assertEquals(parts, merged)
        val draft = checkNotNull(handoffDraftContent(merged, files))
        assertEquals(listOf(clip), draft.attachments)
        val updated: ComposerDraft =
            plainDraftDocument("Edited", draft.attachments, draft.structuredParts, draft.mentions)
        assertEquals(
            listOf("voice", "additional_info", "text"),
            checkNotNull(updated.messageParts()).map { it.stringField("type") },
        )
        assertEquals(listOf(clip), updated.structuredContent()?.attachments)
    }

    @Test
    fun unsupportedVoiceDocumentsRemainUntouched() {
        val invalid =
            listOf(
                """{"type":"voice","clips":[]}""",
                """{"type":"voice","clips":[{"fileId":"invalid"}]}""",
                """{"type":"voice","clips":[{"fileId":"$first","url":"private"}]}""",
                """{"type":"voice","clips":[{"fileId":"$first"}],"future":true}""",
            )
        for (raw in invalid) {
            val part = Json.parseToJsonElement(raw).jsonObject
            val doc =
                JsonObject(mapOf("version" to JsonPrimitive(1), "parts" to JsonArray(listOf(part))))
            val draft = JsonObject(mapOf("draftAttachments" to JsonNull, "draftUserMessage" to doc))
            assertNull(draft.editableContent())
            val block = projectUserMessageBlocks(doc, emptyList()).single()
            assertEquals(HistoryBlockKind.Unsupported, block.kind)
            assertTrue(block.text.isEmpty())
        }
    }

    @Test
    fun releaseUsesFinalLocationAndTimeoutAlwaysWins() {
        val origin = Offset(284f, 510f)
        val targets = voiceTargets(origin, IntSize(320, 568), 1f)
        assertTrue(targets.radius >= 40)
        assertTrue(targets.text.x < origin.x && targets.send.y < origin.y)
        assertTrue((targets.text - targets.send).getDistance() > 2 * targets.radius)
        assertEquals(VoiceAction.Draft, targets.hit(origin))
        assertEquals(VoiceAction.Text, targets.hit(targets.text))
        assertEquals(VoiceAction.Send, targets.hit(targets.send))
        assertEquals(VoiceAction.Draft, targets.hit(targets.send + Offset(0f, targets.radius + 1)))
        assertEquals(
            VoiceAction.Send,
            voiceActionAtStop(VoiceAction.Send, 59_999, MaxVoiceCaptureBytes - 2),
        )
        for (action in VoiceAction.entries) {
            assertEquals(VoiceAction.Draft, voiceActionAtStop(action, 60_000, 8192))
            assertEquals(VoiceAction.Draft, voiceActionAtStop(action, 59_999, MaxVoiceCaptureBytes))
        }
        assertEquals(VoiceAction.Text, voiceActionAtStop(null, 60_000, 8192, dictationOnly = true))
        assertEquals(
            VoiceAction.Draft,
            voiceActionAtStop(VoiceAction.Draft, 60_000, 8192, dictationOnly = true),
        )
    }

    @Test
    fun keyboardRaisedMicKeepsReachableTargetsAndTimerSpace() {
        for (edge in listOf(32f, 288f)) {
            for (height in listOf(268f, 345f, 412f, 510f)) {
                val origin = Offset(edge, height)
                val targets = voiceTargets(origin, IntSize(320, 568), 1f)
                val top = targets.send.y - targets.radius
                assertTrue(top >= if (height < 300f) 160f else 244f)
                assertTrue(targets.radius >= 40f)
                assertTrue((origin - targets.text).getDistance() < 140f)
                assertTrue((origin - targets.send).getDistance() < 140f)
                assertTrue((targets.text - targets.send).getDistance() > 2 * targets.radius)
                assertTrue(targets.send.y < origin.y)
                if (height <= 345f) assertTrue(targets.text.y > origin.y)
                if (height == 510f) assertTrue(targets.text.y < origin.y)
                assertEquals(VoiceAction.Draft, targets.hit(origin))
                assertEquals(VoiceAction.Draft, targets.hit(origin + Offset(24f, -24f)))
                assertEquals(VoiceAction.Draft, targets.hit(origin + Offset(-24f, -24f)))
            }
        }
    }

    @Test
    fun limitedRoomBelowMicKeepsBothTargetsAboveNavigation() {
        val origin = Offset(288f, 345f)
        val tall = voiceTargets(origin, IntSize(320, 568), 1f)
        val short = voiceTargets(origin, IntSize(320, 400), 1f)
        assertTrue(short.text.y + short.radius <= 400f)
        assertTrue(short.text.y < tall.text.y && short.send.y < tall.send.y)
        assertTrue((short.text - short.send).getDistance() > 2 * short.radius)
        assertEquals(VoiceAction.Draft, short.hit(origin))
    }

    @Test
    fun shortLandscapeWindowNeverPutsSendUnderTheFinger() {
        val inset = Offset(16f, 24f)
        for (edge in listOf(32f, 608f)) {
            val origin = Offset(edge, 40f)
            val local = voiceTargets(origin, IntSize(640, 100), 1f)
            val targets = local.translated(inset)
            assertTrue((targets.text - targets.send).getDistance() > 2 * targets.radius)
            for (dx in listOf(-24f, 0f, 24f)) {
                for (dy in listOf(-24f, 0f, 24f)) {
                    assertEquals(VoiceAction.Draft, targets.hit(inset + origin + Offset(dx, dy)))
                }
            }
            assertEquals(VoiceAction.Send, targets.hit(inset + local.send))
            assertEquals(VoiceAction.Text, targets.hit(inset + local.text))
            assertEquals(VoiceAction.Draft, targets.hit(local.send - Offset(0f, 30f)))
        }
    }

    @Test
    fun voiceMessageBudgetCountsOnlyIncludedClipsWithTheirKnownSizes() {
        val full = voiceReference(first).restoredAttachment().copy(size = MaxVoiceBytes)
        val extra = voiceReference(second).restoredAttachment().copy(size = 1)
        val failed = extra.copy(reference = null, failure = AttachmentFailure.UploadFailed)
        val file =
            ChatAttachmentReference("doc", "Notes.txt", "text/plain", 4L).restoredAttachment()
        assertFalse(listOf(full, file, failed).voiceOverLimit)
        assertTrue(listOf(full, extra).voiceOverLimit)
        assertFalse(listOf(full.copy(size = MaxVoiceBytes - 1), extra).voiceOverLimit)
    }

    @Test
    fun waveEncodingAndCaptureLimitsUseMonoPcm16() {
        val wave = encodeVoiceWav(shortArrayOf(0, -1234, 32767, 1), 3)
        val data = ByteBuffer.wrap(wave).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(50, wave.size)
        assertEquals(VoiceSampleRate, data.getInt(24))
        assertEquals(6, data.getInt(40))
        assertEquals(-1234, data.getShort(46).toInt())
        val full = ShortArray(VoiceSampleRate * VoiceCaptureSeconds)
        val maximum = encodeVoiceWav(full, full.size)
        assertEquals(MaxVoiceCaptureBytes, maximum.size)
        assertEquals(60.0, wavDurationSeconds(maximum), 0.0)
        val clip = DraftChatAttachment("clip", "voice.wav", "audio/wav", 42, voice = true)
        assertTrue(List(31) { clip }.canAddVoice(maximum.size.toLong()))
        assertFalse(List(32) { clip }.canAddVoice(1))
        assertFalse(listOf(clip.copy(size = MaxVoiceBytes)).canAddVoice(1))
    }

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
            val audio = service.readClip(null, first)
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

            assertEquals(signed, service.resolve(first))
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
                runCatching { service.resolve(first) }.exceptionOrNull() is CancellationException,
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
                runCatching { service.resolve(first) }.exceptionOrNull() is CancellationException,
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
        val downloadFailure = runCatching { service.readClip(null, first) }.exceptionOrNull()
        assertTrue(downloadFailure is SignedTransferHttpException)
        assertEquals(401, (downloadFailure as SignedTransferHttpException).status)
        assertFalse(downloadFailure.isWorkspaceSessionFailure())

        enqueue(httpStatusResponse(401))
        val resolveUnauthorized = runCatching { service.resolve(first) }.exceptionOrNull()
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
}
