package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import kotlinx.coroutines.channels.Channel

internal const val Avc = 1
internal const val Hevc = 2

internal data class DisplaySpec(val width: Int, val height: Int, val codec: Int) {
    val aspect: Float
        get() = width.toFloat() / height
}

internal suspend fun ComputerStream.negotiateDesktop(codecs: Int): DisplaySpec {
    if (codecs == 0 || !read(4).contentEquals("OKS2".encodeToByteArray())) {
        throw SessionException(ViewerFailure.Unsupported)
    }
    // 1080p ceiling. Use the reliable tunnel and the cursor captured in the image.
    write(byteArrayOf((codecs or 8).toByte()))
    val header = ByteBuffer.wrap(read(6))
    val width = header.short.toInt() and 0xffff
    val height = header.short.toInt() and 0xffff
    val codec = header.get().toInt()
    require(width in 1..3840 && height in 1..2160)
    require((codec == Avc || codec == Hevc) && (codec and codecs) != 0)
    write(ByteArray(4))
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
    private class Packet(val bytes: ByteArray, val control: Any?)

    private val outgoing = Channel<Packet>(128)
    @Volatile private var control: Any? = Any()
    private var x = display.width / 2
    private var y = display.height / 2

    fun setControl(enabled: Boolean) {
        control = if (enabled) Any() else null
    }

    private fun submit(data: ByteArray) {
        val owner = control ?: return
        if (!outgoing.trySend(Packet(data, owner)).isSuccess) {
            outgoing.close(SessionException(ViewerFailure.Disconnected))
        }
    }

    suspend fun acknowledge() = outgoing.send(Packet(byteArrayOf(0), null))

    suspend fun writeNext(stream: ComputerStream) {
        val packet = outgoing.receive()
        if (packet.control == null || packet.control === control) stream.write(packet.bytes)
    }

    private fun position(px: Int, py: Int) {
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
        submit(pointer(0))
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
