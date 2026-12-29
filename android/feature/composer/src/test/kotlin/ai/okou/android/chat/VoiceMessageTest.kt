package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.httpStatusResponse
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import java.util.concurrent.atomic.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.mockwebserver.*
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
