package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.httpStatusResponse
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.atomic.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.MultipartReader
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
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
                parseJsonObject("""{"type":"additional_info","text":"Context"}"""),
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
        val expected = listOf("voice", "additional_info", "text")
        assertEquals(expected, checkNotNull(updated.messageParts()).map { it.stringField("type") })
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
            assertNull(part.voiceClipIds())
        }
    }

    @Test
    fun releaseUsesFinalLocationAndTimeoutAlwaysWins() {
        val origin = Offset(284f, 510f)
        val targets = voiceTargets(origin, IntSize(320, 568), 1f)
        assertAllTrue(targets.radius >= 40, targets.text.x < origin.x && targets.send.y < origin.y)
        assertTrue((targets.text - targets.send).getDistance() > 2 * targets.radius)
        assertEquals(VoiceAction.Draft, targets.hit(origin))
        assertEquals(VoiceAction.Text, targets.hit(targets.text))
        assertEquals(VoiceAction.Send, targets.hit(targets.send))
        assertEquals(VoiceAction.Draft, targets.hit(targets.send + Offset(0f, targets.radius + 1)))
        val actual = voiceActionAtStop(VoiceAction.Send, 59_999, MaxVoiceCaptureBytes - 2)
        assertEquals(VoiceAction.Send, actual)
        for (action in VoiceAction.entries) {
            assertEquals(VoiceAction.Draft, voiceActionAtStop(action, 60_000, 8192))
            assertEquals(VoiceAction.Draft, voiceActionAtStop(action, 59_999, MaxVoiceCaptureBytes))
        }
        assertEquals(VoiceAction.Text, voiceActionAtStop(null, 60_000, 8192, dictationOnly = true))
        val actualValue = voiceActionAtStop(VoiceAction.Draft, 60_000, 8192, dictationOnly = true)
        assertEquals(VoiceAction.Draft, actualValue)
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
    fun irregularMicrophoneReadsKeepWavAndOpusSamplesInSync() {
        val source = ShortArray(VoiceSampleRate * VoiceCaptureSeconds) { (it * 37).toShort() }
        source[VoiceSampleRate - 1] = Short.MIN_VALUE
        val capture = VoiceCaptureBuffer()
        val opus = ShortBuffer.allocate(source.size)
        var position = 0

        fun readUntil(end: Int): Int =
            capture.read(
                read = { block, offset, limit ->
                    val count = minOf(997, limit, end - position)
                    source.copyInto(block, offset, position, position + count)
                    position += count
                    count
                },
                push = { block, offset, count -> opus.put(block, offset, count) },
            )

        fun checkRecording(end: Int) {
            while (position < end) assertTrue(readUntil(end) > 0)
            assertEquals(end, opus.position())
            assertArrayEquals(encodeVoiceWav(source, end), capture.wav())
        }

        checkRecording(VoiceSampleRate)
        assertEquals(0, readUntil(VoiceSampleRate))
        assertArrayEquals(encodeVoiceWav(source, VoiceSampleRate), capture.wav())
        checkRecording(VoiceSampleRate + 73)
        assertEquals(1f, capture.takeLevel(), 0f)
        assertEquals(0f, capture.takeLevel(), 0f)
        assertFalse(capture.full)
        checkRecording(source.size)
        assertTrue(capture.full)
        assertArrayEquals(source, opus.array())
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
                """{"text":"First and last."}""".toJsonResponse(),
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
                    val expected = """{"before":"a","selected":"b","after":"c"}"""
                    assertEquals(expected, checkNotNull(reader.nextPart()).body.readUtf8())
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
    fun aClipAtTheServiceLimitUsesOneTranscriptionSegment() = withService { service ->
        val samples = ShortArray(75 * VoiceSampleRate)
        val file = folder.newFile("synced.wav")
        file.writeBytes(encodeVoiceWav(samples, samples.size))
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
        val failure =
            expectFailure<ApiFailure.Http> {
                service.dictate(encodeVoiceWav(samples, samples.size), "", 0, 0)
            }
        assertEquals(429, failure.status)
        assertEquals(3, requestCount)
    }

    @Test
    fun resolvedPlaybackKeepsTheRecordedDuration() = withService { service ->
        val signed = enqueueFileUrl(durationSeconds = 308.544)
        assertEquals(VoicePlaybackSource(signed, 308.544), service.resolve(first))
    }

    @Test
    fun resolveAndVoiceQuotaRetryTransientFailuresWhileTranscriptionDoesNot() =
        withService { service ->
            enqueue(httpStatusResponse(503, "0"))
            val signed = enqueueFileUrl()
            enqueueAll(httpStatusResponse(503, "0"), quota(), httpStatusResponse(503, "0"))

            assertEquals(VoicePlaybackSource(signed, null), service.resolve(first))
            val failure =
                expectFailure<ApiFailure.Http> { service.dictate(oneSecondWav(), "", 0, 0) }
            assertEquals(503, failure.status)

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
            expectFailure<CancellationException> { service.resolve(first) }
            expectFailure<CancellationException> { service.dictate(wav, "", 0, 0) }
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
            expectFailure<CancellationException> { service.resolve(first) }
            assertEquals(1, attempts.get())

            authorized.set(true)
            expectFailure<CancellationException> { service.dictate(wav, "", 0, 0) }
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun signedClip401IsNotASessionFailureWhileApi401Is() = withService { service ->
        enqueueFileUrl()
        enqueue(httpStatusResponse(401))
        val downloadFailure =
            expectFailure<SignedTransferHttpException> { service.readClip(null, first) }
        assertEquals(401, downloadFailure.status)
        assertFalse(downloadFailure.isWorkspaceSessionFailure())

        enqueue(httpStatusResponse(401))
        val resolveUnauthorized = expectFailure<ApiFailure.Http> { service.resolve(first) }
        assertEquals(401, resolveUnauthorized.status)
        assertTrue(resolveUnauthorized.isWorkspaceSessionFailure())

        enqueueQuotaSpeech("Raw", httpStatusResponse(401))
        val polishFailure =
            expectFailure<ApiFailure.Http> { service.dictate(oneSecondWav(), "", 0, 0) }
        assertEquals(401, polishFailure.status)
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
                        server.test(
                            CanonicalVoiceService(
                                api,
                                transfers,
                                canRead,
                                allowLoopbackCleartext = true,
                            ),
                        )
                    }
                }
        }
    }

    private fun quota() = """{"allowed":true,"count":0,"limit":null}""".toJsonResponse()

    private fun speech(text: String) = """{"transcript":"$text","language":"en"}""".toJsonResponse()

    private fun oneSecondWav() = encodeVoiceWav(ShortArray(VoiceSampleRate), VoiceSampleRate)

    private fun MockWebServer.enqueueFileUrl(durationSeconds: Double? = null): HttpUrl =
        url("/audio").also {
            val timing = durationSeconds?.let { ""","voiceDurationSeconds":$it""" }.orEmpty()
            enqueue(
                """{"url":"$it","downloadUrl":"$it","expiresAt":"2099-01-01T00:00:00Z","publicUrl":null$timing}"""
                    .toJsonResponse(),
            )
        }

    private fun MockWebServer.enqueueAll(vararg responses: MockResponse) =
        responses.forEach(::enqueue)

    private fun MockWebServer.enqueueQuotaSpeech(text: String, vararg after: MockResponse) =
        enqueueAll(quota(), speech(text), *after)
}
