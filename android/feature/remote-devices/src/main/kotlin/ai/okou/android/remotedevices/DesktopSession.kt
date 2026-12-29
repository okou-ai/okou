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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class DesktopSession(private val preferences: DesktopPreferences = DesktopPreferences()) :
    ComputerSession {
    val limit
        get() = preferences.resolution

    private val stats = MutableStateFlow<DesktopStatistics?>(null)
    val statistics = stats.asStateFlow()
    private val limits = MutableStateFlow<List<CaptureLimit>>(emptyList())
    val supported = limits.asStateFlow()
    val clipboard = DesktopClipboard()
    private val mac = MutableStateFlow(false)
    val isMac = mac.asStateFlow()

    class Handoff(val owner: DesktopController) {
        val confirmed = CompletableDeferred<Unit>()
    }

    private val pendingHandoff = MutableStateFlow<Handoff?>(null)
    val handoff = pendingHandoff.asStateFlow()

    private suspend fun confirm(owner: DesktopController) {
        val request = Handoff(owner)
        pendingHandoff.value = request
        try {
            request.confirmed.await()
        } finally {
            pendingHandoff.value = null
        }
    }

    fun setControl(enabled: Boolean) = targets.setControl(enabled)

    private val surface = CompletableDeferred<Surface>()
    private val destroyed = CompletableDeferred<Unit>()
    private val spec = MutableStateFlow<DisplaySpec?>(null)
    val targets = DesktopTargets(preferences)
    val display = spec.asStateFlow()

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
        val (initial, inherited) =
            stream.negotiateDesktop(
                codecs.getValue(limit),
                limit,
                welcome.displaySwitch,
                confirm = if (welcome.desktopHandoff) ::confirm else null,
            )
        if (inherited != null) preferences.control = true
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
                if (welcome.desktopLink != null) {
                    launch {
                        try {
                            mac.value = welcome.desktopLink.isMac()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // An unavailable metadata service leaves the standard touchpad active.
                        }
                    }
                }
                if (welcome.clipboard && welcome.desktopLink != null) {
                    launch {
                        targets.state
                            .map { it.input }
                            .distinctUntilChanged()
                            .collectLatest { current ->
                                if (current != null)
                                    clipboard.run(welcome.desktopLink, current.control)
                            }
                    }
                }
                val privacy = if (welcome.privacyScreen) targets::receivePrivacy else null
                val acknowledge = sender::acknowledge
                suspend fun nextPacket() =
                    meter.readDesktopPacket(welcome.displaySwitch, privacy, acknowledge)
                suspend fun nextCatalog() = nextPacket() as DisplayCatalog
                if (welcome.displaySwitch) targets.configure(handshake { nextCatalog() }, sender)
                if (welcome.privacyScreen) targets.enablePrivacy(inherited)
                while (isActive) {
                    val target = targets.state.value
                    if (target.waitingForHost) {
                        // No picture timeout while unplugged or waiting for the latest selection.
                        targets.configure(nextCatalog(), sender)
                        continue
                    }
                    val current = target.catalog
                    val display =
                        if (current == null) initial
                        else DisplaySpec(current.width, current.height, initial.codec)
                    spec.value = display
                    decode(meter, welcome, sender, output, decoders, display, current, ::nextPacket)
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
        nextPacket: suspend () -> DesktopPacket,
    ) {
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
            coroutineScope {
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
                while (isActive) {
                    when (val packet = nextPacket()) {
                        is VideoFrame -> {
                            require(!first || packet.key)
                            first = false
                            codec.submit(packet)
                        }
                        is DisplayCatalog -> {
                            targets.configure(packet, sender)
                            if (packet.epoch != catalog?.epoch) break
                        }
                    }
                }
                // No old decoder may enqueue an ACK after the next READY.
                statisticsJob.cancel()
                timeout.cancel()
                drain.cancelAndJoin()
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
