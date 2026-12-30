package ai.okou.android.chat

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val OverlapSeconds = 2
private const val MaxSegmentSeconds = 75
private const val SegmentBytes = MaxSegmentSeconds * VoiceBytesPerSecond
private const val StepBytes = SegmentBytes - OverlapSeconds * VoiceBytesPerSecond

/** Read only the requested window of the local recording or the already decoded remote clip. */
internal class VoiceSegments
private constructor(
    length: Long,
    private val read: (offset: Int, destination: ByteArray, start: Int) -> Unit,
) {
    constructor(
        file: RandomAccessFile,
    ) : this(
        file.length(),
        { offset, bytes, start ->
            file.seek(offset.toLong())
            file.readFully(bytes, start, bytes.size - start)
        },
    )

    constructor(
        wav: ByteArray,
    ) : this(
        wav.size.toLong(),
        { offset, bytes, start ->
            wav.copyInto(bytes, start, offset, offset + bytes.size - start)
        },
    )

    private val size = length.toInt() - VoiceHeaderBytes
    val duration: Double
    val count: Int

    init {
        require(length in VoiceHeaderBytes + 1L..MaxVoiceBytes)
        val header = ByteArray(VoiceHeaderBytes)
        read(0, header, 0)
        val format = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        require(format.getInt(0) == 0x46464952 && format.getInt(8) == 0x45564157)
        val bytesPerSecond = format.getInt(28)
        require(bytesPerSecond > 0)
        duration = size.toDouble() / bytesPerSecond
        count =
            if (duration <= MaxSegmentSeconds) 1
            else {
                require(size % 2 == 0 && header.contentEquals(voiceWavHeader(size)))
                1 + (size - SegmentBytes + StepBytes - 1) / StepBytes
            }
    }

    operator fun get(index: Int): ByteArray {
        require(index in 0 until count)
        if (count == 1) return ByteArray(VoiceHeaderBytes + size).also { read(0, it, 0) }
        val offset = index * StepBytes
        val length = minOf(SegmentBytes, size - offset)
        val segment = ByteArray(VoiceHeaderBytes + length)
        voiceWavHeader(length).copyInto(segment)
        read(VoiceHeaderBytes + offset, segment, VoiceHeaderBytes)
        return segment
    }
}
