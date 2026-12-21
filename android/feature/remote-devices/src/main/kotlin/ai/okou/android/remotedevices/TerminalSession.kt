package ai.okou.android.remotedevices

import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal class TerminalScreen(val id: String) {
    // Apply backpressure until Compose mounts the emulator, including during snapshot replay.
    val output = Channel<ByteArray>(16)
}

internal data class TerminalSize(val rows: Int, val columns: Int) {
    init {
        require(rows in 2..160 && columns in 2..400)
    }
}

internal data class Shell(val id: String, val title: String?)

/** Only selection survives reconnect and mode changes within one viewer visit. */
internal class TerminalHistory {
    var lastShell: String? = null
    var firstOpen = true
}

internal enum class TerminalRequest(val type: String) {
    Create("create"),
    Attach("attach"),
    Take("take"),
    End("end"),
}

internal data class TerminalState(
    val shells: List<Shell>? = null,
    val screen: TerminalScreen? = null,
    val size: TerminalSize? = null,
    val control: Any? = null,
    val request: TerminalRequest? = null,
    val unavailable: Boolean = false,
    val requestedSize: TerminalSize? = null,
) {
    val pending: Boolean
        get() = request != null

    val choosing: Boolean
        get() = screen == null && shells != null && !pending

    // Block new input during a switch without invalidating earlier keys in the writer.
    val inputOwner: Any?
        get() = if (pending) null else control

    fun inputOwnerFor(source: TerminalScreen): Any? = inputOwner.takeIf { screen === source }
}

/** UI actions and host state transitions run on Main. Only the writer touches the send stream. */
internal class TerminalSession(private val history: TerminalHistory = TerminalHistory()) :
    ComputerSession {
    private val mutable = MutableStateFlow(TerminalState())
    val state = mutable.asStateFlow()
    private var current: TerminalState
        get() = mutable.value
        set(value) {
            mutable.value = value
        }

    private class Command(val frame: JsonObject, val control: Any? = null)

    private val commands = Channel<Command>(64)
    private var listing = false

    override suspend fun run(stream: ComputerStream, welcome: ComputerWelcome): Unit =
        coroutineScope {
            launch {
                while (isActive) writeNext(stream)
            }
            try {
                // The first list subscribes this stream. An idle picker can wait
                // indefinitely for the next change after the handshake.
                withContext(Dispatchers.Main.immediate) { refresh() }
                while (isActive) {
                    val view = state.value
                    val event =
                        if (view.screen == null && !view.choosing) handshake { stream.readFrame() }
                        else stream.readFrame()
                    if (event.string("type") == "output") {
                        state.value.screen
                            ?.output
                            ?.send(Base64.getDecoder().decode(event.string("data")))
                    } else {
                        withContext(Dispatchers.Main.immediate) { receive(event) }
                    }
                }
            } finally {
                commands.cancel()
                state.value.screen?.output?.close()
            }
        }

    private fun submit(frame: JsonObject, control: Any? = null) {
        // A lost keystroke can change a command. Stop the stream on saturation.
        if (!commands.trySend(Command(frame, control)).isSuccess) {
            commands.close(SessionException(ViewerFailure.Disconnected))
        }
    }

    private fun refresh() {
        if (listing) return
        listing = true
        submit(buildJsonObject { put("type", "list") })
    }

    private fun request(action: TerminalRequest, id: String?) {
        if (current.pending) return
        current = current.copy(request = action, unavailable = false)
        submit(
            buildJsonObject {
                put("type", action.type)
                if (id != null) put("id", id)
            },
        )
    }

    fun create() = request(TerminalRequest.Create, null)

    fun attach(id: String) {
        if (id != current.screen?.id && current.shells.orEmpty().any { it.id == id })
            request(TerminalRequest.Attach, id)
    }

    fun take() {
        if (current.control == null) current.screen?.let { request(TerminalRequest.Take, it.id) }
    }

    fun end(id: String) {
        if (id == current.screen?.id) request(TerminalRequest.End, id)
    }

    fun input(screen: TerminalScreen, data: String) {
        val control = current.inputOwnerFor(screen) ?: return
        // Even if every character needs a six-byte JSON escape, the frame fits in 64 KiB.
        var start = 0
        while (start < data.length) {
            var end = minOf(start + 8192, data.length)
            if (end < data.length && data[end - 1].isHighSurrogate()) end--
            submit(
                buildJsonObject {
                    put("type", "input")
                    put("id", screen.id)
                    put("data", data.substring(start, end))
                },
                control,
            )
            start = end
        }
    }

    fun resize(screen: TerminalScreen, rows: Int, columns: Int) {
        val control = current.inputOwnerFor(screen) ?: return
        val size = TerminalSize(rows.coerceIn(2, 160), columns.coerceIn(2, 400))
        // Host size events can lag several local IME layouts, including a return to the
        // original size. Compare consecutive requests within the same control period.
        if (current.requestedSize == size) return
        current = current.copy(requestedSize = size)
        submit(
            buildJsonObject {
                put("type", "resize")
                put("id", screen.id)
                put("cols", size.columns)
                put("rows", size.rows)
            },
            control,
        )
    }

    internal suspend fun writeNext(stream: ComputerStream) {
        val command = commands.receive()
        val active = current
        // A switch follows already accepted input in this FIFO. Only a real loss of
        // control invalidates those earlier keystrokes.
        if (command.control == null || command.control === active.control)
            stream.writeFrame(command.frame)
    }

    private fun detach() {
        current.screen?.output?.close()
        // The previous shell can exit before the host processes a request for the next one.
        val opening =
            current.request?.takeIf { it == TerminalRequest.Attach || it == TerminalRequest.Create }
        current = TerminalState(shells = current.shells, request = opening)
        refresh()
    }

    internal fun receive(event: JsonObject) {
        when (event.string("type")) {
            "list" -> {
                listing = false
                val titles = event["titles"]?.jsonObject
                val ids =
                    event.getValue("ids").jsonArray.map {
                        val id = it.jsonPrimitive.content
                        require(it.jsonPrimitive.isString && id.isNotEmpty())
                        id
                    }
                // Host UUID order is unrelated to creation order. Append newly discovered shells.
                val previous = current.shells
                val order = previous.orEmpty().map { it.id }.filter { it in ids } union ids
                val shells = order.map { id ->
                    Shell(id, titles?.get(id)?.jsonPrimitive?.content?.takeIf(String::isNotBlank))
                }
                current = current.copy(shells = shells)
                if (previous == null) {
                    val resume = history.lastShell
                    val firstOpen = history.firstOpen
                    history.firstOpen = false
                    when {
                        resume != null && shells.any { it.id == resume } -> attach(resume)
                        shells.size == 1 && resume == null -> attach(shells.single().id)
                        shells.isEmpty() && firstOpen -> create()
                    }
                }
            }
            "snapshot" -> {
                current.screen?.output?.close()
                val screen = TerminalScreen(event.string("id"))
                current =
                    TerminalState(
                        shells = current.shells,
                        screen = screen,
                        size = event.terminalSize(),
                    )
                history.lastShell = screen.id
                refresh()
            }
            "size" -> current = current.copy(size = event.terminalSize())
            "control" -> {
                val held = event.getValue("control").jsonPrimitive.boolean
                if (current.screen != null) {
                    current =
                        current.copy(
                            control = if (held) current.control ?: Any() else null,
                            requestedSize =
                                if (held) current.requestedSize ?: current.size else null,
                            request = current.request.takeUnless { it == TerminalRequest.Take },
                        )
                }
            }
            "detached" -> detach()
            "ended" -> if (current.screen?.id == event.string("id")) detach() else refresh()
            "unavailable" -> {
                current = current.copy(request = null, unavailable = true)
                refresh()
            }
            else -> throw SessionException(ViewerFailure.Unsupported)
        }
    }
}

private fun JsonObject.terminalSize(): TerminalSize =
    TerminalSize(getValue("rows").jsonPrimitive.int, getValue("cols").jsonPrimitive.int)
