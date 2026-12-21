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

internal fun clipboardName(name: String): ByteArray {
    val bytes = name.encodeToByteArray(throwOnInvalidSequence = true)
    require(bytes.size in 1..255 && !name.startsWith('.') && name.isNotBlank())
    require(
        name.none {
            it == '/' ||
                it == '\\' ||
                it.isISOControl() ||
                it in '\u202a'..'\u202e' ||
                it in '\u2066'..'\u2069'
        },
    )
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
                    current.value = null
                    if (owner == null) return@collectLatest
                    val exchange = ClipboardExchange { control.value === owner }
                    current.value = exchange
                    try {
                        link.withClipboard { exchange.serve(it) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A helper failure must not take down screen capture or expose its
                        // contents.
                        exchange.unavailable()
                    }
                }
        } finally {
            current.value = null
        }
    }
}

internal class ClipboardExchange(private val controls: () -> Boolean) {
    private class Request(val phone: PhoneClipboard, val offer: ClipboardOffer?)

    private val requests = Channel<Request>(1)
    private val mutable = MutableStateFlow(ClipboardStatus(TransferStatus.Waiting))
    val state = mutable.asStateFlow()

    fun unavailable() {
        mutable.value = ClipboardStatus(TransferStatus.Unavailable)
    }

    fun request(phone: PhoneClipboard, expected: ClipboardStatus, receive: Boolean) {
        val offer = if (receive) expected.offer ?: return else null
        if (!controls() || !expected.canTransfer) return
        if (mutable.compareAndSet(expected, ClipboardStatus(TransferStatus.Busy, offer))) {
            if (!requests.trySend(Request(phone, offer)).isSuccess) unavailable()
        }
    }

    /**
     * Keep at most one outstanding request. Only this loop reads bodies or writes to the stream.
     */
    suspend fun serve(stream: ComputerStream): Unit = coroutineScope {
        var ready = false
        var pending: Request? = null
        var header = async { stream.read(5) }
        while (isActive && controls()) {
            select<Unit> {
                header.onAwait { bytes ->
                    val packet = ByteBuffer.wrap(bytes)
                    val kind = packet.get().toInt()
                    val size = packet.int
                    require(controls())
                    val waiting = pending
                    mutable.value =
                        when {
                            kind in 9..12 && size == 0 -> {
                                require(waiting == null && kind != 12)
                                ready = kind != 10
                                ClipboardStatus(
                                    if (ready) TransferStatus.Ready else TransferStatus.Waiting,
                                )
                            }
                            !ready -> error("Inactive clipboard")
                            kind == 6 && size == 4 -> {
                                require(waiting != null && waiting.offer == null)
                                stream.read(4)
                                pending = null
                                ClipboardStatus(TransferStatus.Sent)
                            }
                            kind == 7 && size == 0 -> {
                                pending = null
                                ClipboardStatus(TransferStatus.Failed)
                            }
                            kind == 5 -> {
                                val offer = waiting?.offer
                                require(offer is ClipboardOffer.File && size == offer.size)
                                handshake(120_000) { waiting.phone.receive(offer, stream) }
                                pending = null
                                ClipboardStatus(TransferStatus.Copied)
                            }
                            else -> {
                                // A host copy invalidates the previous offer, including a requested
                                // file.
                                require(waiting == null)
                                val offer = stream.readClipboardOffer(kind, size)
                                ClipboardStatus(TransferStatus.Ready, offer)
                            }
                        }
                    header = async { stream.read(5) }
                }
                if (pending == null)
                    requests.onReceive { request ->
                        val busy = mutable.value
                        if (
                            !ready ||
                                busy.status != TransferStatus.Busy ||
                                busy.offer !== request.offer ||
                                !controls()
                        )
                            return@onReceive
                        val offer = request.offer
                        handshake(120_000) {
                            when (offer) {
                                null -> {
                                    request.phone.send(stream)
                                    pending = request
                                }
                                is ClipboardOffer.File -> {
                                    stream.clipboardHeader(4, 4)
                                    stream.write(ByteBuffer.allocate(4).putInt(offer.id).array())
                                    pending = request
                                }
                                else -> {
                                    request.phone.receive(offer, stream)
                                    mutable.value = ClipboardStatus(TransferStatus.Copied)
                                }
                            }
                        }
                    }
            }
        }
        header.cancel()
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
            clipboardName(name)
            ClipboardOffer.File(id, length, name)
        }
        else -> error("Invalid clipboard frame")
    }
}
