package ai.okou.android.remotedevices

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.remotedevices.ComputerConnectionService
import ai.okou.android.api.generated.remotedevices.ComputerConnectionTarget
import ai.okou.android.api.generated.remotedevices.ComputerStreamRequest
import ai.okou.android.api.generated.remotedevices.ConnectComputerQuery
import ai.okou.android.api.generated.remotedevices.ConnectComputerQueryService
import ai.okou.android.api.generated.remotedevices.ConnectComputerRequest
import ai.okou.android.api.generated.remotedevices.ConnectComputerRequestServicesItem
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.api.generated.remotedevices.connectComputer
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.RecvStream
import computer.iroh.RelayConfig
import computer.iroh.RelayMap
import computer.iroh.RelayMode
import computer.iroh.SendStream
import computer.iroh.presetMinimal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Shares only the workspace transport. Each viewer gets its own endpoint, tickets and streams. */
class ComputerSessionAccess
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<RemoteDevicesApi>,
) {
    internal suspend fun connect(host: String) =
        transport.write(service) {
            connectComputer(
                it,
                ConnectComputerRequest(
                    connectionId = host,
                    services =
                        listOf(
                            ConnectComputerRequestServicesItem.SVC_META,
                            ConnectComputerRequestServicesItem.SVC_FS,
                            ConnectComputerRequestServicesItem.SVC_RESOURCES,
                        ),
                ),
                ConnectComputerQuery(ConnectComputerQueryService.CONTROL),
            )
        }

    internal suspend fun authorize(host: String, mode: ComputerMode, sessionId: String) =
        transport.write(service) {
            authorizeComputerStream(it, ComputerStreamRequest(host, sessionId, mode.operation))
        }

    internal suspend fun run(
        host: String,
        mode: ComputerMode,
        checkOwner: suspend () -> Unit,
        interact: suspend (ComputerStream, ComputerWelcome) -> Unit,
    ) =
        withControl(host, checkOwner, interactive = true) { connection, welcome ->
            val grant = authorize(host, mode, welcome.sessionId)
            checkOwner()
            connection.openBi().useStream { stream ->
                handshake { stream.openOperation(mode, grant.ticket) }
                checkOwner()
                val session =
                    if (mode == ComputerMode.Desktop) {
                        welcome.copy(desktopLink = ActiveDesktop(connection, grant.id))
                    } else welcome
                interact(stream, session)
            }
        }

    internal suspend fun resources(
        host: String,
        checkOwner: suspend () -> Unit,
        sample: suspend (ComputerUsage) -> Unit,
    ) =
        withControl(host, checkOwner, interactive = false) { connection, _ ->
            connection.openBi().useStream { stream ->
                handshake {
                    stream.openResources()
                    stream.write(ResourceRequest.encodeToByteArray())
                    stream.finishRequest()
                }
                checkOwner()
                readResourceEvents(stream::readChunk, sample)
            }
        }

    private suspend fun withControl(
        host: String,
        checkOwner: suspend () -> Unit,
        interactive: Boolean,
        use: suspend (Connection, ComputerWelcome) -> Unit,
    ) =
        withContext(Dispatchers.IO) {
            val offer = connect(host)
            require(
                offer.service == ComputerConnectionService.CONTROL && offer.target.nodeId == host,
            )
            offer.target.withConnection { connection ->
                connection.openBi().useStream { control ->
                    val welcome = handshake {
                        control.hello(
                            host,
                            offer.target.endpointId,
                            offer.ticket,
                            transport.version,
                            requireGrants = interactive,
                        )
                    }
                    checkOwner()
                    use(connection, welcome)
                }
            }
        }
}

internal suspend fun <T : Any> handshake(timeoutMillis: Long = 20_000, block: suspend () -> T): T =
    withTimeoutOrNull(timeoutMillis) { block() }
        ?: throw SessionException(ViewerFailure.Disconnected)

private suspend fun ComputerConnectionTarget.withConnection(
    useConnection: suspend (Connection) -> Unit,
) {
    val relayMode =
        if (relayUrls.isEmpty()) RelayMode.disabled()
        else
            RelayMap.empty().use { map ->
                relayUrls.forEach { map.insert(RelayConfig(url = it, authToken = relayToken)) }
                RelayMode.custom(map)
            }
    // Use only routes from the signed-in workspace. The default preset adds public discovery.
    val options = EndpointOptions(preset = presetMinimal(), relayMode = relayMode)
    val endpoint =
        try {
            Endpoint.bind(options)
        } finally {
            options.destroy()
        }
    endpoint.use {
        try {
            EndpointId.fromString(endpointId).use { peer ->
                EndpointAddr(peer, relayUrls.firstOrNull(), directAddrs).use { addr ->
                    handshake { endpoint.connect(addr, "okou/tunnel/3".encodeToByteArray()) }
                        .use { connection ->
                            try {
                                connection.remoteId().use {
                                    require(it.toBytes().contentEquals(peer.toBytes()))
                                }
                                useConnection(connection)
                            } finally {
                                connection.close(0L, byteArrayOf())
                            }
                        }
                }
            }
        } finally {
            withContext(NonCancellable) { endpoint.shutdown() }
        }
    }
}

private class ActiveDesktop(private val connection: Connection, private val grantId: String) :
    DesktopLink {
    override fun path(): DesktopPath? {
        val selected =
            connection.paths().firstOrNull { it.isSelected && (it.isIp || it.isRelay) }
                ?: return null
        return DesktopPath(selected.isIp, selected.rttMs.toLong())
    }

    override suspend fun withClipboard(use: suspend (ComputerStream) -> Unit) {
        connection.openBi().useStream { stream ->
            handshake { stream.openClipboard(grantId) }
            use(stream)
        }
    }
}

private suspend fun BiStream.useStream(block: suspend (QuicStream) -> Unit) {
    use { stream ->
        stream.recv().use { receive ->
            stream.send().use { send -> block(QuicStream(receive, send)) }
        }
    }
}

private class QuicStream(private val receiver: RecvStream, private val sender: SendStream) :
    ComputerStream {
    suspend fun readChunk() = receiver.read(8192u)

    suspend fun finishRequest() = sender.finish()

    override suspend fun read(size: Int): ByteArray = receiver.readExact(size.toUInt())

    override suspend fun write(bytes: ByteArray) = sender.writeAll(bytes)
}
