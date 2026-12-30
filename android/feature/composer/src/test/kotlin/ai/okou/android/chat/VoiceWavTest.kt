package ai.okou.android.chat

import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceWavTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun fullRecordingUsesTheAvailableMessageCapacity() {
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
            val result = checkNotNull(wav.finish(file, VoiceAction.Send, 818_995, false))
            assertEquals(VoiceEnd.Limit, result.end)
            assertEquals(VoiceAction.Draft, result.action)
            assertEquals(26_208_044L, result.bytes)
            assertEquals(result.bytes, file.length())
            assertEquals(13_104_000, pushed)
            output.seek(0)
            val header = ByteArray(VoiceHeaderBytes)
            output.readFully(header)
            assertArrayEquals(voiceWavHeader(pushed * 2), header)
        }
    }

    @Test
    fun deadlineOverridesLateSend() {
        fun finish(
            action: VoiceAction?,
            millis: Long,
            interrupted: Boolean = false,
        ): VoiceResult {
            val file = folder.newFile()
            return RandomAccessFile(file, "rw").use {
                val wav = VoiceWavWriter(it, 1) { _, _ -> }
                wav.read { _, _, _ -> 123 }
                checkNotNull(wav.finish(file, action, millis, interrupted))
            }
        }
        assertEquals(VoiceAction.Send, finish(VoiceAction.Send, 999).action)
        assertEquals(VoiceAction.Draft, finish(VoiceAction.Send, 1000).action)
    }

    @Test
    fun evictedCacheFileCannotBecomeASavedOrSentRecording() {
        val file = folder.newFile()
        RandomAccessFile(file, "rw").use { output ->
            val wav = VoiceWavWriter(output, 1) { _, _ -> }
            wav.read { _, _, _ -> 1 }
            assertTrue(file.delete())
            assertNull(wav.finish(file, VoiceAction.Send, 1000, false))
        }
    }

    @Test
    fun interruptionKeepsOnlyCommittedSamplesAndFlushesTheFinalLevelWindow() {
        val file = folder.newFile()
        val sample = shortArrayOf(7, Short.MIN_VALUE, 1234)
        RandomAccessFile(file, "rw").use { output ->
            var pushed = shortArrayOf()
            val wav = VoiceWavWriter(output, 1) { block, count -> pushed = block.copyOf(count) }
            assertNull(wav.finish(file, null, 0, true))
            wav.read { block, _, _ ->
                sample.copyInto(block)
                sample.size
            }
            assertEquals(1f, wav.takeLevel(), 0f)
            assertEquals(0f, wav.takeLevel(), 0f)
            output.write(1)
            val result = checkNotNull(wav.finish(file, VoiceAction.Send, 100, true))
            assertEquals(VoiceEnd.Interrupted, result.end)
            assertEquals(VoiceAction.Draft, result.action)
            assertArrayEquals(sample, pushed)
            val expected = encodeVoiceWav(sample, sample.size)
            assertArrayEquals(expected, file.readBytes())
        }
    }
}
