package ai.okou.android.remotedevices

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class DesktopSession(private val preferences: DesktopPreferences = DesktopPreferences()) :
    ComputerSession {
    val limit = preferences.resolution
    private val stats = MutableStateFlow<DesktopStatistics?>(null)
    val statistics = stats.asStateFlow()
    private val limits = MutableStateFlow<List<CaptureLimit>>(emptyList())
    val supported = limits.asStateFlow()
    val clipboard = DesktopClipboard()

    fun setControl(enabled: Boolean) {
        preferences.control = enabled
        input.value?.setControl(enabled)
    }

    private val surface = CompletableDeferred<Surface>()
    private val destroyed = CompletableDeferred<Unit>()
    private val spec = MutableStateFlow<DisplaySpec?>(null)
    val targets = DesktopTargets(preferences.control)
    val display = spec.asStateFlow()
    val input = targets.input

    fun attach(value: Surface) {
        surface.complete(value)
    }

    fun detach() {
        destroyed.complete(Unit)
    }

    override suspend fun run(stream: ComputerStream, welcome: ComputerWelcome) {
        val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val codecs =
            CaptureLimit.entries.associateWith { choice ->
                decoders.codecs(choice.width, choice.height)
            }
        val initial = stream.negotiateDesktop(codecs.getValue(limit), limit, welcome.displaySwitch)
        limits.value = codecs.filterValues { it and initial.codec != 0 }.keys.toList()
        spec.value = initial
        val output = handshake { surface.await() }
        val sender = DesktopInput(initial, welcome.pixelScroll)
        val meter = DesktopMeter(stream, SystemClock.elapsedRealtime())
        try {
            coroutineScope {
                launch {
                    destroyed.await()
                    throw SessionException(ViewerFailure.Disconnected)
                }
                launch { while (isActive) sender.writeNext(meter) }
                if (welcome.clipboard && welcome.desktopLink != null) {
                    launch {
                        input.collectLatest { current ->
                            if (current != null) clipboard.run(welcome.desktopLink, current.control)
                        }
                    }
                }
                suspend fun nextCatalog() =
                    meter.readDesktopPacket(true, sender::acknowledge) as DisplayCatalog
                var catalog = if (welcome.displaySwitch) handshake { nextCatalog() } else null
                while (isActive) {
                    val current = catalog
                    if (current != null && !targets.configure(current, sender)) {
                        // Wait without a picture timeout while unplugged or superseded.
                        catalog = nextCatalog()
                        continue
                    }
                    val display =
                        if (current == null) initial
                        else DisplaySpec(current.width, current.height, initial.codec)
                    require(display.width <= limit.width && display.height <= limit.height)
                    spec.value = display
                    catalog = decode(meter, welcome, sender, output, decoders, display, current)
                }
            }
        } finally {
            targets.close()
            stats.value = null
        }
    }

    private suspend fun decode(
        meter: DesktopMeter,
        welcome: ComputerWelcome,
        sender: DesktopInput,
        output: Surface,
        decoders: MediaCodecList,
        display: DisplaySpec,
        catalog: DisplayCatalog?,
    ): DisplayCatalog {
        val mime =
            if (display.codec == Hevc) MediaFormat.MIMETYPE_VIDEO_HEVC
            else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, display.width, display.height)
        val decoder =
            decoders.findDecoderForFormat(format)
                ?: throw SessionException(ViewerFailure.Unsupported)
        val codec = MediaCodec.createByCodecName(decoder)
        try {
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
            if (catalog != null) sender.ready(catalog.epoch)
            return coroutineScope {
                val statisticsJob = launch {
                    stats.subscriptionCount.collectLatest { readers ->
                        if (readers == 0) return@collectLatest
                        // Avoid posting a callback for every frame while the panel is closed.
                        meter.sample(SystemClock.elapsedRealtime(), null)
                        codec.setOnFrameRenderedListener(
                            { _, _, _ -> meter.rendered() },
                            Handler(Looper.getMainLooper()),
                        )
                        try {
                            while (isActive) {
                                delay(1000)
                                stats.value =
                                    meter.sample(
                                        SystemClock.elapsedRealtime(),
                                        welcome.desktopLink?.path(),
                                    )
                            }
                        } finally {
                            codec.setOnFrameRenderedListener(null, null)
                            stats.value = null
                        }
                    }
                }
                val firstPicture = CompletableDeferred<Unit>()
                val timeout = launch { handshake { firstPicture.await() } }
                val drain = launch {
                    // Drain independently. The host waits for this ack before sending picture two.
                    val info = MediaCodec.BufferInfo()
                    while (isActive) {
                        val index = codec.dequeueOutputBuffer(info, 10_000)
                        if (index < 0) continue
                        val picture = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        codec.releaseOutputBuffer(index, picture)
                        if (picture) {
                            sender.acknowledge()
                            if (firstPicture.complete(Unit))
                                targets.present(sender, display, catalog)
                        }
                        check((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0)
                    }
                }
                var first = true
                var next: DisplayCatalog? = null
                while (next == null) {
                    when (
                        val packet = meter.readDesktopPacket(catalog != null, sender::acknowledge)
                    ) {
                        is VideoFrame -> {
                            require(!first || packet.key)
                            first = false
                            codec.submit(packet)
                        }
                        is DisplayCatalog -> {
                            targets.configure(packet, sender)
                            if (packet.epoch != catalog?.epoch) next = packet
                        }
                    }
                }
                // No old decoder may enqueue an ACK after the next READY.
                statisticsJob.cancel()
                timeout.cancel()
                drain.cancelAndJoin()
                next
            }
        } finally {
            codec.release()
        }
    }
}

private fun MediaCodecList.codecs(width: Int, height: Int): Int {
    fun supports(mime: String) =
        findDecoderForFormat(MediaFormat.createVideoFormat(mime, width, height)) != null
    return (if (supports(MediaFormat.MIMETYPE_VIDEO_AVC)) Avc else 0) or
        (if (supports(MediaFormat.MIMETYPE_VIDEO_HEVC)) Hevc else 0)
}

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
