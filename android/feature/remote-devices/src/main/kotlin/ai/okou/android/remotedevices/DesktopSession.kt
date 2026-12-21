package ai.okou.android.remotedevices

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class DesktopSession : ComputerSession {
    private val surface = CompletableDeferred<Surface>()
    private val destroyed = CompletableDeferred<Unit>()
    private val spec = MutableStateFlow<DisplaySpec?>(null)
    private val ready = MutableStateFlow<DesktopInput?>(null)
    val display = spec.asStateFlow()
    val input = ready.asStateFlow()

    fun attach(value: Surface) {
        surface.complete(value)
    }

    fun detach() {
        destroyed.complete(Unit)
    }

    override suspend fun run(stream: ComputerStream, welcome: ComputerWelcome) {
        val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val avc = decoders.decoder(MediaFormat.MIMETYPE_VIDEO_AVC)
        val hevc = decoders.decoder(MediaFormat.MIMETYPE_VIDEO_HEVC)
        val flags = (if (avc != null) Avc else 0) or (if (hevc != null) Hevc else 0)
        val display = stream.negotiateDesktop(flags)
        spec.value = display
        val output = handshake { surface.await() }
        val input = DesktopInput(display, welcome.pixelScroll)
        val mime =
            if (display.codec == Hevc) MediaFormat.MIMETYPE_VIDEO_HEVC
            else MediaFormat.MIMETYPE_VIDEO_AVC
        val codec =
            MediaCodec.createByCodecName(requireNotNull(if (display.codec == Hevc) hevc else avc))
        try {
            val format = MediaFormat.createVideoFormat(mime, display.width, display.height)
            if (
                Build.VERSION.SDK_INT >= 30 &&
                    codec.codecInfo
                        .getCapabilitiesForType(mime)
                        .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            ) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            codec.configure(format, output, null, 0)
            codec.start()
            coroutineScope {
                launch {
                    destroyed.await()
                    throw SessionException(ViewerFailure.Disconnected)
                }
                launch { while (isActive) input.writeNext(stream) }
                val firstPicture = CompletableDeferred<Unit>()
                launch { handshake { firstPicture.await() } }
                launch {
                    // Drain independently. The host waits for this ack before sending picture two.
                    val info = MediaCodec.BufferInfo()
                    while (isActive) {
                        val index = codec.dequeueOutputBuffer(info, 10_000)
                        if (index < 0) continue
                        val picture = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        codec.releaseOutputBuffer(index, picture)
                        if (picture) {
                            input.acknowledge()
                            if (firstPicture.complete(Unit)) ready.value = input
                        }
                        check((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0)
                    }
                }
                var first = true
                while (isActive) {
                    val frame = stream.readVideoFrame(input::acknowledge)
                    require(!first || frame.key)
                    first = false
                    codec.submit(frame)
                }
            }
        } finally {
            ready.value = null
            codec.release()
        }
    }
}

private fun MediaCodecList.decoder(mime: String): String? =
    findDecoderForFormat(MediaFormat.createVideoFormat(mime, 1920, 1080))

// The first Annex B key access unit includes the host's parameter sets. Queue every encoded
// reference, even when the screen is being resized. MediaCodec renders directly to the Surface.
private suspend fun MediaCodec.submit(frame: VideoFrame) {
    val timestamp = System.nanoTime() / 1000
    var position = 0
    while (position < frame.bytes.size) {
        currentCoroutineContext().ensureActive()
        val index = dequeueInputBuffer(10_000)
        if (index < 0) continue
        val buffer = checkNotNull(getInputBuffer(index))
        val size = minOf(buffer.remaining(), frame.bytes.size - position)
        buffer.put(frame.bytes, position, size)
        position += size
        val flags =
            when {
                position < frame.bytes.size -> MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                frame.key -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                else -> 0
            }
        queueInputBuffer(index, 0, size, timestamp, flags)
    }
}
