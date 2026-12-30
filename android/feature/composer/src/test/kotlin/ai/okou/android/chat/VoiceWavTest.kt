package ai.okou.android.chat

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceWavTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun fullRecordingPassesOneMinuteAndProducesTwelveOverlappingWindows() {
        val file = folder.newFile()
        var pushed = 0
        RandomAccessFile(file, "rw").use { output ->
            val wav = VoiceWavWriter(output, MaxVoiceSeconds) { _, count -> pushed += count }
            while (!wav.atLimit(0)) {
                val base = wav.size
                wav.read { block, offset, available ->
                    val count = minOf(available, 643)
                    for (i in 0 until count) block[offset + i] = (base + i).toShort()
                    count
                }
                if (wav.size == VoiceSampleRate * 60) assertFalse(wav.atLimit(60_000))
            }
            val result = checkNotNull(wav.finish(file, VoiceAction.Send, 818_995, false, false))
            assertEquals(VoiceEnd.Limit, result.end)
            assertEquals(VoiceAction.Draft, result.action)
            assertEquals(26_208_044L, result.bytes)
            assertEquals(result.bytes, file.length())
            assertEquals(13_104_000, pushed)
            val audio = VoiceSegments(output)
            assertEquals(819.0, audio.duration, 0.0)
            assertEquals(12, audio.count)
            repeat(audio.count) { index ->
                val segment = audio[index]
                val size = (if (index == 11) 16 else 75) * VoiceBytesPerSecond
                assertEquals(VoiceHeaderBytes + size, segment.size)
                assertArrayEquals(voiceWavHeader(size), segment.copyOf(VoiceHeaderBytes))
                val bytes = ByteBuffer.wrap(segment).order(ByteOrder.LITTLE_ENDIAN)
                val first = 73 * index * VoiceSampleRate
                assertEquals(first.toShort(), bytes.getShort(VoiceHeaderBytes))
                assertEquals((first + size / 2 - 1).toShort(), bytes.getShort(segment.size - 2))
            }
        }
    }

    @Test
    fun deadlineOverridesLateTargetsButNeverConvertsAnInterruption() {
        fun finish(
            action: VoiceAction?,
            millis: Long,
            dictation: Boolean = false,
            interrupted: Boolean = false,
        ): VoiceResult {
            val file = folder.newFile()
            return RandomAccessFile(file, "rw").use {
                val wav = VoiceWavWriter(it, 1) { _, _ -> }
                wav.read { _, _, _ -> 123 }
                checkNotNull(wav.finish(file, action, millis, interrupted, dictation))
            }
        }
        assertEquals(VoiceAction.Send, finish(VoiceAction.Send, 999).action)
        assertEquals(VoiceAction.Draft, finish(VoiceAction.Send, 1000).action)
        assertEquals(VoiceAction.Draft, finish(VoiceAction.Text, 1001).action)
        assertEquals(VoiceAction.Text, finish(null, 1000, dictation = true).action)
        assertEquals(VoiceAction.Draft, finish(VoiceAction.Draft, 1000, dictation = true).action)
        assertEquals(VoiceAction.Draft, finish(VoiceAction.Text, 1000, true, true).action)
    }

    @Test
    fun evictedCacheFileCannotBecomeASavedOrSentRecording() {
        val file = folder.newFile()
        RandomAccessFile(file, "rw").use { output ->
            val wav = VoiceWavWriter(output, 1) { _, _ -> }
            wav.read { _, _, _ -> 1 }
            assertTrue(file.delete())
            assertNull(wav.finish(file, VoiceAction.Send, 1000, false, false))
        }
    }

    @Test
    fun interruptionKeepsOnlyCommittedSamplesAndFlushesTheFinalLevelWindow() {
        val file = folder.newFile()
        val sample = shortArrayOf(7, Short.MIN_VALUE, 1234)
        RandomAccessFile(file, "rw").use { output ->
            var pushed = shortArrayOf()
            val wav = VoiceWavWriter(output, 1) { block, count -> pushed = block.copyOf(count) }
            assertNull(wav.finish(file, null, 0, true, false))
            wav.read { block, _, _ ->
                sample.copyInto(block)
                sample.size
            }
            assertEquals(1f, wav.takeLevel(), 0f)
            assertEquals(0f, wav.takeLevel(), 0f)
            output.write(1)
            val result = checkNotNull(wav.finish(file, VoiceAction.Send, 100, true, false))
            assertEquals(VoiceEnd.Interrupted, result.end)
            assertEquals(VoiceAction.Draft, result.action)
            assertArrayEquals(sample, pushed)
            val expected = encodeVoiceWav(sample, sample.size)
            assertArrayEquals(expected, file.readBytes())
            assertArrayEquals(expected, VoiceSegments(output)[0])
            assertArrayEquals(expected, VoiceSegments(expected)[0])
        }
    }
}
