package ai.okou.android

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToLong

/** Copy screenrecord's video samples at their original relative intervals divided by [speed]. */
internal fun accelerateVideo(source: File, destination: File, speed: Float) {
    val extractor = MediaExtractor()
    Closeable(extractor::release).use {
        extractor.setDataSource(source.path)
        val track =
            (0 until extractor.trackCount).single {
                val mime = extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
                mime?.startsWith("video/") == true
            }
        extractor.selectTrack(track)
        val muxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        Closeable(muxer::release).use {
            val output = muxer.addTrack(extractor.getTrackFormat(track))
            muxer.start()
            val info = MediaCodec.BufferInfo()
            var buffer = ByteBuffer.allocateDirect(0)
            do {
                val size = extractor.sampleSize.toInt()
                if (buffer.capacity() < size) buffer = ByteBuffer.allocateDirect(size)
                buffer.clear()
                check(extractor.readSampleData(buffer, 0) == size)
                val keyFrame = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                info.set(
                    0,
                    size,
                    (extractor.sampleTime / speed.toDouble()).roundToLong(),
                    if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                )
                muxer.writeSampleData(output, buffer, info)
            } while (extractor.advance())
            muxer.stop()
        }
    }
}
