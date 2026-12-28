package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val Avc = 1
internal const val Hevc = 2

// On the reliable stream both Mac and Linux choose 1080p for Auto.
internal enum class CaptureLimit(val bits: Int, val width: Int, val height: Int) {
    Auto(0, 1920, 1080),
    FullHd(8, 1920, 1080),
    Qhd(16, 2560, 1440),
    UltraHd(24, 3840, 2160),
}

internal data class DisplaySpec(val width: Int, val height: Int, val codec: Int) {
    val aspect: Float
        get() = width.toFloat() / height
}

internal enum class DesktopController {
    Mac,
    Phone,
    Tablet,
    Browser,
    Android,
    Other;

    companion object {
        fun decode(code: Int): DesktopController =
            entries.getOrNull(code - 1) ?: throw SessionException(ViewerFailure.Unsupported)
    }
}

internal data class DesktopAdmission(val display: DisplaySpec, val inherited: PrivacyStyle?)

private suspend fun ComputerStream.claimDesktop(
    confirm: suspend (DesktopController) -> Unit,
): PrivacyStyle? {
    val owner = handshake { read(1).single().toInt() }
    if (owner == 0) return null
    handshake(timeoutMillis = 60_000) { confirm(DesktopController.decode(owner)) }
    return handshake {
        write(byteArrayOf(1))
        PrivacyStyle.entries.getOrNull(read(1).single().toInt())
            ?: throw SessionException(ViewerFailure.Unsupported)
    }
}

internal suspend fun ComputerStream.negotiateDesktop(
    codecs: Int,
    limit: CaptureLimit = CaptureLimit.FullHd,
    displaySwitch: Boolean = false,
    confirm: (suspend (DesktopController) -> Unit)? = null,
): DesktopAdmission {
    handshake {
        if (codecs == 0 || !read(4).contentEquals("OKS2".encodeToByteArray())) {
            throw SessionException(ViewerFailure.Unsupported)
        }
        val flags = codecs or limit.bits or (if (displaySwitch) 32 else 0)
        if (displaySwitch && confirm != null) write(byteArrayOf((flags or 128).toByte(), 5))
        else write(byteArrayOf(flags.toByte()))
    }
    val inherited = if (displaySwitch && confirm != null) claimDesktop(confirm) else null
    // The host allows 90 seconds for capture setup, including the Wayland consent dialog.
    val header = ByteBuffer.wrap(handshake(timeoutMillis = 90_000) { read(6) })
    val width = header.short.toInt() and 0xffff
    val height = header.short.toInt() and 0xffff
    val codec = header.get().toInt()
    require(width in 1..limit.width && height in 1..limit.height)
    require((codec == Avc || codec == Hevc) && (codec and codecs) != 0)
    handshake { write(ByteArray(4)) }
    return DesktopAdmission(DisplaySpec(width, height, codec), inherited)
}

internal sealed interface DesktopPacket

internal class VideoFrame(val key: Boolean, val bytes: ByteArray) : DesktopPacket

internal data class RemoteDisplay(
    val id: Int,
    val width: Int,
    val height: Int,
    val primary: Boolean,
)

internal data class DisplayCatalog(
    val epoch: Int,
    val selection: Int,
    val active: Int,
    val width: Int,
    val height: Int,
    val displays: List<RemoteDisplay>,
) : DesktopPacket {
    val showChoices: Boolean
        get() = displays.size > 1 || (active == 0 && displays.isNotEmpty())
}

private fun ByteBuffer.dimension() = short.toInt() and 0xffff

private fun readDisplays(bytes: ByteArray): DisplayCatalog =
    with(ByteBuffer.wrap(bytes)) {
        val epoch = int
        val selection = int
        val active = int
        val width = dimension()
        val height = dimension()
        val displays =
            List(remaining() / 9) {
                val id = int
                val w = dimension()
                val h = dimension()
                val primary = get().toInt()
                require(id > 0 && w > 0 && h > 0 && primary in 0..1)
                RemoteDisplay(id, w, h, primary == 1)
            }
        require(epoch > 0 && selection >= 0 && displays.distinctBy { it.id }.size == displays.size)
        if (active == 0) require(width == 0 && height == 0)
        else require(width in 1..3840 && height in 1..2160 && displays.any { it.id == active })
        DisplayCatalog(epoch, selection, active, width, height, displays)
    }

internal suspend fun ComputerStream.readDesktopPacket(
    displaySwitch: Boolean,
    privacy: ((PrivacyStyle, PrivacyEvent) -> Unit)? = null,
    acknowledge: suspend () -> Unit,
): DesktopPacket {
    while (true) {
        val header = ByteBuffer.wrap(read(5))
        val kind = header.get().toInt()
        val length = header.int
        when {
            kind == 0 && length == 0 -> acknowledge()
            kind == 3 && length in 1..65536 -> read(length)
            kind == 4 && displaySwitch && length in 16..(16 + 64 * 9) && (length - 16) % 9 == 0 ->
                return readDisplays(read(length))
            kind == 6 && displaySwitch && privacy != null && length == 2 -> {
                val status = read(length)
                privacy(
                    PrivacyStyle.entries.getOrNull(status[0].toInt())
                        ?: throw SessionException(ViewerFailure.Unsupported),
                    PrivacyEvent.entries.getOrNull(status[1].toInt())
                        ?: throw SessionException(ViewerFailure.Unsupported),
                )
            }
            kind == 7 && displaySwitch && length == 1 ->
                throw SessionException(
                    ViewerFailure.Disconnected,
                    DesktopController.decode(read(1).single().toInt()),
                )
            (kind == 1 || kind == 2) && length in 1..(16 * 1024 * 1024) ->
                return VideoFrame(kind == 1, read(length))
            else -> throw SessionException(ViewerFailure.Unsupported)
        }
    }
}

internal sealed interface DesktopTextResult {
    data object Accepted : DesktopTextResult

    enum class Rejected : DesktopTextResult {
        TooLong,
        QueueBusy,
    }
}

private const val MaxQueuedPackets = 128
private const val TextBatchCodePoints = 256
private const val MaxQueuedTextCodePoints = MaxQueuedPackets * TextBatchCodePoints

/**
 * Transitions (clicks, keystrokes) are complete units. Video acknowledgements bypass input gating.
 */
internal class DesktopInput
private constructor(
    private val display: DisplaySpec,
    private val pixelScroll: Boolean,
    private val outgoing: Outgoing,
) {
    constructor(
        display: DisplaySpec,
        pixelScroll: Boolean,
    ) : this(display, pixelScroll, Outgoing())

    // The writer and all per-display input handlers share the motion slot and bounded queue.
    private class Outgoing {
        val packets = ArrayDeque<Packet>()
        var lastMotion: Packet? = null
        var queuedCodePoints = 0
        var failure: SessionException? = null
        var available: CompletableDeferred<Unit>? = null
        var space: CompletableDeferred<Unit>? = null
        val textRejections =
            MutableSharedFlow<DesktopTextResult.Rejected>(
                extraBufferCapacity = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )

        fun signalAvailable() {
            available?.complete(Unit)
            available = null
        }

        fun signalSpace() {
            space?.complete(Unit)
            space = null
        }

        fun fail(cause: SessionException) {
            if (failure != null) return
            failure = cause
            signalAvailable()
            signalSpace()
        }
    }

    private enum class Drag {
        Hold,
        Release,
    }

    private class Packet(
        var bytes: ByteArray,
        val control: Any?,
        val source: DesktopInput? = null,
        val drag: Drag? = null,
        val text: String? = null,
        var textOffset: Int = 0,
        var remainingCodePoints: Int = 0,
    ) {
        // Only adjacent unsent moves or pixel scrolls can share a packet. Keep
        // the latest position, and split scrolls if either sum exceeds i16.
        fun mergeMotion(next: ByteArray): Boolean {
            if (bytes[0] != next[0]) return false
            if (bytes[0].toInt() == 5) {
                val previous = ByteBuffer.wrap(bytes)
                val current = ByteBuffer.wrap(next)
                val dx = previous.getShort(5) + current.getShort(5)
                val dy = previous.getShort(7) + current.getShort(7)
                if (
                    dx !in Short.MIN_VALUE..Short.MAX_VALUE ||
                        dy !in Short.MIN_VALUE..Short.MAX_VALUE
                )
                    return false
                current.putShort(5, dx.toShort()).putShort(7, dy.toShort())
            }
            bytes = next
            return true
        }
    }

    private var retired = false
    private var dragging = false
    // A new control period must never authorize input queued by its predecessor.
    private val mutableControl = MutableStateFlow<Any?>(Any())
    val control = mutableControl.asStateFlow()
    val textRejections = outgoing.textRejections.asSharedFlow()
    private var x = display.width / 2
    private var y = display.height / 2
    private var lastPointer: Packet? = null

    /** Where the pointer stands, as shares of the display's width and height. */
    val pointer: Pair<Float, Float>
        @Synchronized get() = x.toFloat() / display.width to y.toFloat() / display.height

    // Keep a single ordered stream writer across decoder changes. Old gestures
    // and queued packets retain the retired input and can never target its successor.
    @Synchronized
    fun retire() {
        endDrag()
        retired = true
        mutableControl.value = null
    }

    fun forDisplay(spec: DisplaySpec, controlling: Boolean): DesktopInput =
        DesktopInput(spec, pixelScroll, outgoing).also { it.setControl(controlling) }

    fun selectDisplay(id: Int) {
        enqueueOrDisconnect(Packet(ByteBuffer.allocate(5).put(4).putInt(id).array(), null))
    }

    fun setPrivacy(style: PrivacyStyle) {
        enqueueOrDisconnect(Packet(byteArrayOf(8, style.ordinal.toByte()), null))
    }

    fun changeQuality(limit: CaptureLimit) {
        // Command 9 takes an explicit ceiling. Auto uses 1080p on this transport.
        val ceiling = if (limit == CaptureLimit.Auto) CaptureLimit.FullHd else limit
        enqueueOrDisconnect(Packet(byteArrayOf(9, (ceiling.bits shr 3).toByte()), null))
    }

    suspend fun ready(epoch: Int) {
        send(Packet(ByteBuffer.allocate(5).put(6).putInt(epoch).array(), null))
    }

    @Synchronized
    fun setControl(enabled: Boolean) {
        if (retired) return
        if (!enabled) {
            endDrag()
            // Unsent moves are discarded. Resume relative motion at the last written position.
            val last = lastPointer?.let { ByteBuffer.wrap(it.bytes) }
            x = last?.getShort(2)?.toInt() ?: display.width / 2
            y = last?.getShort(4)?.toInt() ?: display.height / 2
        }
        mutableControl.value = if (enabled) control.value ?: Any() else null
    }

    private fun enqueueOrDisconnect(packet: Packet, motion: Boolean = false) {
        synchronized(outgoing) {
            if (outgoing.failure != null) return
            val last = outgoing.lastMotion
            if (
                motion &&
                    last != null &&
                    last.control === packet.control &&
                    last.drag == packet.drag &&
                    last.mergeMotion(packet.bytes)
            ) {
                return
            }
            if (outgoing.packets.size >= MaxQueuedPackets) {
                outgoing.fail(SessionException(ViewerFailure.Disconnected))
                return
            }
            outgoing.lastMotion = if (motion) packet else null
            outgoing.packets.addLast(packet)
            outgoing.signalAvailable()
        }
    }

    private fun submit(data: ByteArray, motion: Boolean = false, drag: Drag? = null) {
        val owner = control.value ?: return
        enqueueOrDisconnect(Packet(data, owner, this, drag), motion)
    }

    private suspend fun send(packet: Packet) {
        while (true) {
            val waiter =
                synchronized(outgoing) {
                    outgoing.failure?.let { throw it }
                    if (outgoing.packets.size < MaxQueuedPackets) {
                        outgoing.lastMotion = null
                        outgoing.packets.addLast(packet)
                        outgoing.signalAvailable()
                        return
                    }
                    outgoing.space ?: CompletableDeferred<Unit>().also { outgoing.space = it }
                }
            waiter.await()
        }
    }

    suspend fun acknowledge() {
        send(Packet(byteArrayOf(0), null))
    }

    suspend fun writeNext(stream: ComputerStream) {
        while (true) {
            var waiter: CompletableDeferred<Unit>? = null
            val packet =
                synchronized(outgoing) {
                    val head = outgoing.packets.firstOrNull()
                    when {
                        head == null -> {
                            outgoing.failure?.let { throw it }
                            waiter =
                                outgoing.available
                                    ?: CompletableDeferred<Unit>().also { outgoing.available = it }
                            null
                        }
                        head.text == null -> {
                            outgoing.packets.removeFirst()
                            if (outgoing.lastMotion === head) outgoing.lastMotion = null
                            outgoing.signalSpace()
                            head
                        }
                        else -> head
                    }
                }
            if (packet == null) {
                checkNotNull(waiter).await()
                continue
            }
            val source = packet.source
            val text = packet.text
            if (text == null) {
                if (source == null || source.accept(packet)) stream.write(packet.bytes)
                return
            }
            if (source != null && !source.accept(packet)) {
                synchronized(outgoing) {
                    if (outgoing.packets.firstOrNull() === packet) {
                        outgoing.packets.removeFirst()
                        outgoing.queuedCodePoints -= packet.remainingCodePoints
                        packet.remainingCodePoints = 0
                        outgoing.signalSpace()
                    }
                }
                return
            }
            val count = minOf(packet.remainingCodePoints, TextBatchCodePoints)
            val batch = ByteBuffer.allocate(12 * count)
            var offset = packet.textOffset
            var encoded = 0
            var consumedCodePoints = 0
            while (encoded < count && offset < text.length) {
                val code = text.codePointAt(offset)
                batch.stroke(
                    when (code) {
                        8 -> 0xff08
                        9 -> 0xff09
                        10,
                        13 -> 0xff0d
                        27 -> 0xff1b
                        in 0..255 -> code
                        else -> code + 0x01000000
                    },
                )
                offset += Character.charCount(code)
                consumedCodePoints++
                if (code == 13 && offset < text.length && text[offset] == '\n') {
                    offset++
                    consumedCodePoints++
                }
                encoded++
            }
            synchronized(outgoing) {
                val consumed =
                    if (offset >= text.length) packet.remainingCodePoints else consumedCodePoints
                outgoing.queuedCodePoints -= consumed
                packet.remainingCodePoints -= consumed
                packet.textOffset = offset
                if (offset >= text.length && outgoing.packets.firstOrNull() === packet) {
                    outgoing.packets.removeFirst()
                    outgoing.signalSpace()
                }
            }
            stream.write(batch.array().copyOf(batch.position()))
            return
        }
    }

    // Serialize the writer's decision with revocation, without holding the lock during I/O.
    @Synchronized
    private fun accept(packet: Packet): Boolean {
        if (packet.drag == Drag.Release) {
            // A release can outlive control, but only for a press sent by that same owner.
            val last = lastPointer ?: return false
            if (last.drag != Drag.Hold || last.control !== packet.control) return false
            last.bytes.copyInto(packet.bytes, destinationOffset = 2, startIndex = 2)
        } else if (packet.control !== control.value) return false
        if (packet.text == null && packet.bytes[0].toInt() == 3) lastPointer = packet
        return true
    }

    private fun position(px: Int, py: Int) {
        if (control.value == null) return
        x = px.coerceIn(0, display.width - 1)
        y = py.coerceIn(0, display.height - 1)
    }

    private fun pointer(mask: Int): ByteArray =
        byteArrayOf(
            3,
            mask.toByte(),
            (x shr 8).toByte(),
            x.toByte(),
            (y shr 8).toByte(),
            y.toByte(),
        )

    @Synchronized
    fun beginDrag() {
        if (dragging || control.value == null) return
        dragging = true
        submit(pointer(1), drag = Drag.Hold)
    }

    @Synchronized
    fun endDrag() {
        if (!dragging) return
        dragging = false
        submit(pointer(0), drag = Drag.Release)
    }

    @Synchronized
    fun move(dx: Int, dy: Int) {
        position(x + dx, y + dy)
        if (dragging) submit(pointer(1), motion = true, drag = Drag.Hold)
        else submit(pointer(0), motion = true)
    }

    @Synchronized
    fun tap(px: Int, py: Int, secondary: Boolean) {
        if (dragging) return
        position(px, py)
        click(secondary)
    }

    @Synchronized
    fun click(secondary: Boolean) {
        if (!dragging) pulse(if (secondary) 4 else 1)
    }

    private fun pulse(mask: Int) = submit(pointer(mask) + pointer(0))

    fun scroll(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        if (pixelScroll) {
            submit(
                ByteBuffer.allocate(9)
                    .put(5)
                    .putShort(x.toShort())
                    .putShort(y.toShort())
                    .putShort(dx.coerceIn(-32768, 32767).toShort())
                    .putShort(dy.coerceIn(-32768, 32767).toShort())
                    .array(),
                motion = true,
            )
        } else {
            val vertical = if (dy < 0) 8 else if (dy > 0) 16 else 0
            val horizontal = if (dx < 0) 32 else if (dx > 0) 64 else 0
            pulse(vertical or horizontal)
        }
    }

    private fun ByteBuffer.stroke(symbol: Int) {
        put(2).put(1).putInt(symbol).put(2).put(0).putInt(symbol)
    }

    fun key(symbol: Int) {
        submit(ByteBuffer.allocate(12).apply { stroke(symbol) }.array())
    }

    // Queue the full chord as one transition so control changes cannot strand a modifier.
    fun shortcut(modifier: Int, symbol: Int) {
        val keys = ByteBuffer.allocate(24)
        keys.put(2).put(1).putInt(modifier)
        keys.stroke(symbol)
        keys.put(2).put(0).putInt(modifier)
        submit(keys.array())
    }

    fun text(text: String): DesktopTextResult {
        if (text.isEmpty()) return DesktopTextResult.Accepted
        val owner = control.value ?: return DesktopTextResult.Accepted
        val codePoints = text.codePointCount(0, text.length)
        val result =
            if (codePoints > MaxQueuedTextCodePoints) {
                DesktopTextResult.Rejected.TooLong
            } else {
                synchronized(outgoing) {
                    if (
                        outgoing.failure != null ||
                            outgoing.packets.size >= MaxQueuedPackets ||
                            outgoing.queuedCodePoints + codePoints > MaxQueuedTextCodePoints
                    ) {
                        DesktopTextResult.Rejected.QueueBusy
                    } else {
                        outgoing.lastMotion = null
                        outgoing.queuedCodePoints += codePoints
                        outgoing.packets.addLast(
                            Packet(
                                bytes = ByteArray(0),
                                control = owner,
                                source = this,
                                text = text,
                                remainingCodePoints = codePoints,
                            ),
                        )
                        outgoing.signalAvailable()
                        DesktopTextResult.Accepted
                    }
                }
            }
        if (result is DesktopTextResult.Rejected) outgoing.textRejections.tryEmit(result)
        return result
    }
}
