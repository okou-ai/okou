package ai.okou.android.chat

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private class ClipBytes(private val data: ByteArray) : MediaDataSource() {
    override fun getSize(): Long = data.size.toLong()

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position !in 0L until getSize()) return -1
        val start = position.toInt()
        val count = minOf(size, data.size - start)
        data.copyInto(buffer, offset, start, start + count)
        return count
    }

    override fun close() = Unit
}

/** Only used for explicit conversion of a remote draft without the local PCM original. */
internal suspend fun decodeVoiceWav(data: ByteArray): ByteArray {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(ClipBytes(data))
        val format = extractor.getTrackFormat(0)
        require(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_OPUS)
        require(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
        extractor.selectTrack(0)
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            return codec.decodeMono(extractor)
        } finally {
            codec.release()
        }
    } finally {
        extractor.release()
    }
}

private suspend fun MediaCodec.decodeMono(extractor: MediaExtractor): ByteArray {
    val info = MediaCodec.BufferInfo()
    val limit = (MaxVoiceBytes.toInt() - VoiceHeaderBytes) / 2
    var samples = ShortArray(VoiceSampleRate)
    var count = 0
    var eof = false
    var sum = 0
    var group = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val input = if (eof) -1 else dequeueInputBuffer(10_000)
        if (input >= 0) {
            val size = extractor.readSampleData(checkNotNull(getInputBuffer(input)), 0)
            eof = size < 0
            if (eof) queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            else {
                queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                extractor.advance()
            }
        }
        val index = dequeueOutputBuffer(info, 10_000)
        if (index < 0) continue
        if (info.size > 0) {
            val format = getOutputFormat(index)
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            require(rate == 48_000 || rate == VoiceSampleRate)
            require(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
            val pcm =
                checkNotNull(getOutputBuffer(index)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            while (pcm.hasRemaining()) {
                sum += pcm.get().toInt()
                if (++group == rate / VoiceSampleRate) {
                    require(count < limit)
                    if (count == samples.size) samples = samples.copyOf(minOf(limit, count * 2))
                    samples[count++] = (sum / group).toShort()
                    sum = 0
                    group = 0
                }
            }
        }
        releaseOutputBuffer(index, false)
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
            return encodeVoiceWav(samples, count)
        }
    }
}
