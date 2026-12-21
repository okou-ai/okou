package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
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

internal suspend fun ComputerStream.negotiateDesktop(
    codecs: Int,
    limit: CaptureLimit = CaptureLimit.FullHd,
): DisplaySpec {
    handshake {
        if (codecs == 0 || !read(4).contentEquals("OKS2".encodeToByteArray())) {
            throw SessionException(ViewerFailure.Unsupported)
        }
        write(byteArrayOf((codecs or limit.bits).toByte()))
    }
    // The host allows 90 seconds for capture setup, including the Wayland consent dialog.
    val header = ByteBuffer.wrap(handshake(timeoutMillis = 90_000) { read(6) })
    val width = header.short.toInt() and 0xffff
    val height = header.short.toInt() and 0xffff
    val codec = header.get().toInt()
    require(width in 1..limit.width && height in 1..limit.height)
    require((codec == Avc || codec == Hevc) && (codec and codecs) != 0)
    handshake { write(ByteArray(4)) }
    return DisplaySpec(width, height, codec)
}

internal class VideoFrame(val key: Boolean, val bytes: ByteArray)

internal suspend fun ComputerStream.readVideoFrame(acknowledge: suspend () -> Unit): VideoFrame {
    while (true) {
        val header = ByteBuffer.wrap(read(5))
        val kind = header.get().toInt()
        val length = header.int
        when {
            kind == 0 && length == 0 -> acknowledge()
            kind == 3 && length in 1..65536 -> read(length)
            (kind == 1 || kind == 2) && length in 1..(16 * 1024 * 1024) ->
                return VideoFrame(kind == 1, read(length))
            else -> throw SessionException(ViewerFailure.Unsupported)
        }
    }
}

/**
 * Transitions (clicks, keystrokes) are complete units. Video acknowledgements bypass input gating.
 */
internal class DesktopInput(private val display: DisplaySpec, private val pixelScroll: Boolean) {
    private class Packet(var bytes: ByteArray, val control: Any?) {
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

    private val outgoing = Channel<Packet>(128)
    private var lastMotion: Packet? = null
    // A new control period must never authorize input queued by its predecessor.
    private val mutableControl = MutableStateFlow<Any?>(Any())
    val control = mutableControl.asStateFlow()
    private var x = display.width / 2
    private var y = display.height / 2

    fun setControl(enabled: Boolean) {
        mutableControl.value = if (enabled) control.value ?: Any() else null
    }

    private fun offer(packet: Packet, motion: Boolean = false): Boolean =
        synchronized(outgoing) {
            val last = lastMotion
            if (
                motion &&
                    last != null &&
                    last.control === packet.control &&
                    last.mergeMotion(packet.bytes)
            ) {
                return true
            }
            lastMotion = if (motion) packet else null
            outgoing.trySend(packet).isSuccess
        }

    private fun submit(data: ByteArray, motion: Boolean = false) {
        val owner = control.value ?: return
        if (!offer(Packet(data, owner), motion)) {
            outgoing.close(SessionException(ViewerFailure.Disconnected))
        }
    }

    suspend fun acknowledge() {
        val ack = Packet(byteArrayOf(0), null)
        if (!offer(ack)) outgoing.send(ack)
    }

    suspend fun writeNext(stream: ComputerStream) {
        val packet = outgoing.receive()
        // Freeze the bytes before handing them to the suspending writer.
        synchronized(outgoing) {
            if (lastMotion === packet) lastMotion = null
        }
        if (packet.control == null || packet.control === control.value) stream.write(packet.bytes)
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

    fun move(dx: Int, dy: Int) {
        position(x + dx, y + dy)
        submit(pointer(0), motion = true)
    }

    fun tap(px: Int, py: Int, secondary: Boolean) {
        position(px, py)
        click(secondary)
    }

    fun click(secondary: Boolean) = pulse(if (secondary) 4 else 1)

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

    fun text(text: String) {
        if (text.isEmpty()) return
        // Batch IME commits so a normal paste does not exhaust the bounded input queue.
        val batch = ByteBuffer.allocate(12 * minOf(text.length, 256))
        var start = 0
        while (start < text.length) {
            val code = text.codePointAt(start)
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
            start += Character.charCount(code)
            if (!batch.hasRemaining() || start == text.length) {
                submit(batch.array().copyOf(batch.position()))
                batch.clear()
            }
        }
    }
}
