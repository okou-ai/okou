package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

internal const val TextLimit = 1024 * 1024
internal const val PngLimit = 16 * TextLimit
internal const val FileLimit = 64 * TextLimit
internal const val ClipboardBlock = 64 * 1024
internal val PngMagic = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

private fun isSupportedClipboardName(name: String): Boolean =
    !name.startsWith('.') &&
        name.isNotBlank() &&
        name.none {
            it == '/' ||
                it == '\\' ||
                it.isISOControl() ||
                it in '\u202a'..'\u202e' ||
                it in '\u2066'..'\u2069'
        }

internal fun clipboardName(name: String): ByteArray {
    val bytes = name.encodeToByteArray(throwOnInvalidSequence = true)
    require(bytes.size in 1..255 && isSupportedClipboardName(name))
    return bytes
}

internal sealed interface ClipboardOffer {
    class Text(val value: String) : ClipboardOffer

    class Image(val png: ByteArray) : ClipboardOffer

    class File(val id: Int, val size: Int, val name: String) : ClipboardOffer
}

internal suspend fun ComputerStream.clipboardHeader(kind: Int, length: Int) {
    write(ByteBuffer.allocate(5).put(kind.toByte()).putInt(length).array())
}

internal suspend fun ComputerStream.sendClipboardText(text: String) {
    require(text.length in 1..TextLimit)
    val bytes = text.encodeToByteArray(throwOnInvalidSequence = true)
    require(bytes.size <= TextLimit)
    clipboardHeader(1, bytes.size)
    write(bytes)
}

internal interface PhoneClipboard {
    suspend fun send(stream: ComputerStream)

    suspend fun receive(offer: ClipboardOffer, stream: ComputerStream)
}

internal enum class TransferStatus {
    Waiting,
    Ready,
    Busy,
    Sent,
    Copied,
    Failed,
    Unavailable,
}

internal class ClipboardStatus(
    val status: TransferStatus,
    val offer: ClipboardOffer? = null,
)

/** A clipboard helper is scoped to one period of control and one desktop grant. */
internal class DesktopClipboard {
    private val restart = MutableStateFlow(0)
    private val current = MutableStateFlow<ClipboardExchange?>(null)
    val exchange = current.asStateFlow()

    fun reset() = restart.update { it + 1 }

    suspend fun run(link: DesktopLink, control: StateFlow<Any?>) {
        try {
            control
                .combine(restart) { owner, _ -> owner }
                .collectLatest { owner ->
                    if (owner == null) {
                        current.value = null
                        return@collectLatest
                    }
                    val exchange = ClipboardExchange { control.value === owner }
                    // Keep an open panel in its waiting state during a retry.
                    if (current.value != null) current.value = exchange
                    try {
                        link.withClipboard { stream ->
                            exchange.serve(stream) { current.value = exchange }
                        }
                        current.value = null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A helper failure must not take down screen capture or expose its
                        // contents.
                        exchange.unavailable()
                        current.value = exchange
                    }
                }
        } finally {
            current.value = null
        }
    }
}

internal class ClipboardExchange(private val controls: () -> Boolean) {
    private class Request(val phone: PhoneClipboard, val busy: ClipboardStatus)

    private val requests = Channel<Request>(1)
    private val mutable = MutableStateFlow(ClipboardStatus(TransferStatus.Waiting))
    val state = mutable.asStateFlow()

    fun unavailable() {
        mutable.value = ClipboardStatus(TransferStatus.Unavailable)
    }

    fun request(phone: PhoneClipboard, expected: ClipboardStatus, receive: Boolean) {
        val offer = if (receive) expected.offer ?: return else null
        if (!controls() || !expected.canTransfer) return
        val busy = ClipboardStatus(TransferStatus.Busy, offer)
        if (mutable.compareAndSet(expected, busy)) {
            if (!requests.trySend(Request(phone, busy)).isSuccess) unavailable()
        }
    }

    private fun availability(kind: Int): ClipboardStatus {
        require(kind in 9..11)
        return ClipboardStatus(if (kind == 10) TransferStatus.Waiting else TransferStatus.Ready)
    }

    /** A single reader owns the header, including while an explicit transfer waits for a reply. */
    suspend fun serve(stream: ComputerStream, onAvailable: () -> Unit = {}): Unit = coroutineScope {
        // A Linux node can advertise clipboard even when its current seat cannot provide it.
        val hello = ByteBuffer.wrap(handshake { stream.read(5) })
        val initialKind = hello.get().toInt()
        require(hello.int == 0)
        if (initialKind == 12) return@coroutineScope
        mutable.value = availability(initialKind)
        onAvailable()

        var header = async { stream.read(5) }
        while (isActive && controls()) {
            select<Unit> {
                header.onAwait { bytes ->
                    val frame = ByteBuffer.wrap(bytes)
                    val kind = frame.get().toInt()
                    val size = frame.int
                    require(controls())
                    if (kind in 9..11 && size == 0) {
                        mutable.value = availability(kind)
                    } else {
                        check(mutable.value.status != TransferStatus.Waiting)
                        val next =
                            handshake(120_000) {
                                ClipboardStatus(
                                    TransferStatus.Ready,
                                    stream.readClipboardOffer(kind, size),
                                )
                            }
                        mutable.update {
                            // A host copy invalidates a queued receive, but not a phone upload.
                            if (it.status == TransferStatus.Busy && it.offer == null) it else next
                        }
                    }
                    header = async { stream.read(5) }
                }
                requests.onReceive { request ->
                    if (mutable.value !== request.busy || !controls()) return@onReceive
                    val offer = request.busy.offer
                    if (offer != null && offer !is ClipboardOffer.File) {
                        request.phone.receive(offer, stream)
                        mutable.value = ClipboardStatus(TransferStatus.Copied)
                    } else {
                        // Include the acknowledgement or file response in the deadline. A silent
                        // helper can be restarted without interrupting the primary desktop.
                        mutable.value =
                            handshake(120_000) {
                                transfer(stream, request.phone, offer) { header.await() }
                            }
                        header = async { stream.read(5) }
                    }
                }
            }
        }
        header.cancel()
    }

    private suspend fun transfer(
        stream: ComputerStream,
        phone: PhoneClipboard,
        file: ClipboardOffer.File?,
        reply: suspend () -> ByteArray,
    ): ClipboardStatus {
        if (file == null) phone.send(stream)
        else {
            stream.clipboardHeader(4, 4)
            stream.write(ByteBuffer.allocate(4).putInt(file.id).array())
        }
        var observed: ClipboardStatus? = null
        var bytes = reply()
        while (true) {
            val frame = ByteBuffer.wrap(bytes)
            val kind = frame.get().toInt()
            val size = frame.int
            require(controls())
            val waiting = observed?.status == TransferStatus.Waiting
            when {
                kind == 7 && size == 0 ->
                    return observed?.takeIf { waiting || it.offer != null }
                        ?: ClipboardStatus(TransferStatus.Failed)
                kind == 6 && file == null && !waiting && size == 4 -> {
                    stream.read(4)
                    return ClipboardStatus(TransferStatus.Sent)
                }
                kind == 5 && file != null && observed == null && size == file.size -> {
                    phone.receive(file, stream)
                    return ClipboardStatus(TransferStatus.Copied)
                }
                kind in 9..11 && size == 0 -> observed = availability(kind)
                else -> {
                    check(!waiting)
                    val offer = stream.readClipboardOffer(kind, size)
                    observed = ClipboardStatus(TransferStatus.Ready, offer)
                }
            }
            bytes = stream.read(5)
        }
    }
}

internal val ClipboardStatus.canTransfer: Boolean
    get() =
        status != TransferStatus.Busy &&
            status != TransferStatus.Waiting &&
            status != TransferStatus.Unavailable

private suspend fun ComputerStream.readClipboardOffer(kind: Int, size: Int): ClipboardOffer? {
    currentCoroutineContext().ensureActive()
    return when {
        kind == 8 && size == 0 -> null
        kind == 1 && size in 1..TextLimit ->
            ClipboardOffer.Text(read(size).decodeToString(throwOnInvalidSequence = true))
        kind == 2 && size in PngMagic.size..PngLimit -> {
            val bytes = read(size)
            require(bytes.copyOf(PngMagic.size).contentEquals(PngMagic))
            ClipboardOffer.Image(bytes)
        }
        kind == 3 && size in 9..263 -> {
            val body = ByteBuffer.wrap(read(size))
            val id = body.int
            val length = body.int
            require(length in 0..FileLimit)
            val name = body.array().decodeToString(8, size, throwOnInvalidSequence = true)
            if (isSupportedClipboardName(name)) ClipboardOffer.File(id, length, name) else null
        }
        else -> error("Invalid clipboard frame")
    }
}
