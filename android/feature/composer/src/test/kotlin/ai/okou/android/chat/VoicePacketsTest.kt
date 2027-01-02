package ai.okou.android.chat

import ai.okou.android.api.generated.composer.VoicePacketReceipt
import ai.okou.android.api.generated.composer.VoicePacketRequest
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoicePacketsTest {
    @Test
    fun sendsOnlyTheTailAndDurationAfterRecordingStops() = runTest {
        val calls = mutableListOf<VoicePacketRequest>()
        val upload = VoicePackets {
            calls.add(it)
            VoicePacketReceipt(it.offset + it.packets.size, it.samples?.let { "clip" })
        }
        repeat(250) { upload.add("+P/+", stage = true) }
        assertNull(calls.single().samples)
        upload.add("+P/+", stage = false)
        assertEquals("clip", upload.finish(80_000))
        assertEquals(250L, calls.last().offset)
        assertEquals(1, calls.last().packets.size)
        assertEquals(80_000L, calls.last().samples)
    }

    @Test
    fun discardTargetsTheStagedRecordingWithoutPublishingAClip() = runTest {
        val calls = mutableListOf<VoicePacketRequest>()
        val upload = VoicePackets {
            calls.add(it)
            VoicePacketReceipt(it.offset + it.packets.size)
        }
        repeat(250) { upload.add("+P/+", stage = true) }
        upload.discard()
        assertEquals(
            VoicePacketRequest(calls.first().recordingId, 0, emptyList(), discard = true),
            calls.last(),
        )
    }

    @Test
    fun aStalledPrefixFallsBackInsteadOfQueueingTheEntireRecording() = runTest {
        val calls = mutableListOf<VoicePacketRequest>()
        val upload = VoicePackets {
            calls.add(it)
            if (it.discard != true) throw IOException("Offline")
            VoicePacketReceipt(0L)
        }
        repeat(500) { upload.add("+P/+", stage = true) }
        try {
            upload.add("+P/+", stage = true)
            org.junit.Assert.fail("Stalled upload kept buffering")
        } catch (_: IOException) {
            upload.discard()
        }
        assertEquals(listOf(null, true), calls.map { it.discard })
        assertEquals(calls.first().recordingId, calls.last().recordingId)
    }

    @Test
    fun replaysLostReceiptExactlyOnceAtSend() = runTest {
        val calls = mutableListOf<VoicePacketRequest>()
        val upload = VoicePackets {
            calls.add(it)
            if (calls.size == 1) throw IOException("Lost response")
            VoicePacketReceipt(it.offset + it.packets.size, it.samples?.let { "clip" })
        }
        repeat(300) { upload.add("+P/+", stage = true) }
        assertEquals(1, calls.size)
        assertEquals("clip", upload.finish(95_680))
        assertEquals(calls[0], calls[1])
        assertEquals(250L, calls[2].offset)
    }
}
