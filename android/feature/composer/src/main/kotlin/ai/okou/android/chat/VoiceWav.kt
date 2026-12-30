package ai.okou.android.chat

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

internal const val VoiceSampleRate = 16_000
internal const val VoiceHeaderBytes = 44
internal const val VoiceBytesPerSecond = VoiceSampleRate * 2
internal const val MaxVoiceSeconds =
    ((MaxVoiceBytes - VoiceHeaderBytes) / VoiceBytesPerSecond).toInt()

internal enum class VoiceAction {
    Draft,
    Text,
    Send,
}

internal enum class VoiceEnd {
    Released,
    Limit,
    Interrupted,
}

internal class VoiceResult(
    val file: File,
    val bytes: Long,
    val action: VoiceAction,
    val end: VoiceEnd,
) {
    var staged = false
}

internal fun voiceWavHeader(dataSize: Int): ByteArray =
    ByteBuffer.allocate(VoiceHeaderBytes)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray())
        .putInt(36 + dataSize)
        .put("WAVEfmt ".toByteArray())
        .putInt(16)
        .putShort(1)
        .putShort(1)
        .putInt(VoiceSampleRate)
        .putInt(VoiceBytesPerSecond)
        .putShort(2)
        .putShort(16)
        .put("data".toByteArray())
        .putInt(dataSize)
        .array()

fun encodeVoiceWav(samples: ShortArray, size: Int): ByteArray {
    require(size in 1..samples.size)
    val buffer = ByteBuffer.allocate(VoiceHeaderBytes + size * 2).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put(voiceWavHeader(size * 2))
    buffer.asShortBuffer().put(samples, 0, size)
    return buffer.array()
}

/** One 100 ms buffer shared by device reads, level windows and the optional Opus feed. */
internal class VoiceWavWriter(
    private val output: RandomAccessFile,
    private val limitSeconds: Int,
    private val push: (ShortArray, Int) -> Unit,
) {
    private val samples = ShortArray(VoiceSampleRate / 10)
    private val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    private val pcm = bytes.asShortBuffer()
    private var peak = 0
    var size = 0
        private set

    init {
        output.write(voiceWavHeader(0))
    }

    fun atLimit(elapsedMillis: Long): Boolean =
        elapsedMillis >= limitSeconds * 1000L || size >= limitSeconds * VoiceSampleRate

    fun read(read: (ShortArray, Int, Int) -> Int): Int {
        val offset = size % samples.size
        val count = read(samples, offset, samples.size - offset)
        if (count > 0) {
            pcm.clear()
            pcm.put(samples, offset, count)
            output.write(bytes.array(), 0, count * 2)
            for (i in offset until offset + count) peak = maxOf(peak, abs(samples[i].toInt()))
            size += count
            if (size % samples.size == 0) push(samples, samples.size)
        }
        return count
    }

    fun takeLevel(): Float {
        val level = sqrt(peak / 32768f)
        peak = 0
        return level
    }

    fun finish(
        file: File,
        action: VoiceAction?,
        elapsedMillis: Long,
        interrupted: Boolean,
        dictationOnly: Boolean,
    ): VoiceResult? {
        if (size == 0) return null
        val length = VoiceHeaderBytes + size * 2L
        // A failed write can leave a partial frame past the last committed read.
        if (interrupted) output.setLength(length)
        output.seek(0)
        output.write(voiceWavHeader(size * 2))
        // Android can evict a cache entry while the descriptor is still open.
        if (file.length() != length) return null
        val tail = size % samples.size
        if (tail != 0) push(samples, tail)
        val end =
            when {
                interrupted -> VoiceEnd.Interrupted
                atLimit(elapsedMillis) -> VoiceEnd.Limit
                else -> VoiceEnd.Released
            }
        val result =
            when (end) {
                VoiceEnd.Interrupted -> VoiceAction.Draft
                VoiceEnd.Limit ->
                    if (dictationOnly && action != VoiceAction.Draft) VoiceAction.Text
                    else VoiceAction.Draft
                VoiceEnd.Released -> action ?: VoiceAction.Draft
            }
        return VoiceResult(file, length, result, end)
    }
}
