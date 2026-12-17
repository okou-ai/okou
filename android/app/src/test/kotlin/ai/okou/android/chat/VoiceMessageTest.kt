package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerDraft
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceMessageTest {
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
}
