package ai.okou.android.remotedevices

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.remotedevices.ComputerConnectionService
import ai.okou.android.api.generated.remotedevices.ComputerConnectionTarget
import ai.okou.android.api.generated.remotedevices.ComputerStreamRequest
import ai.okou.android.api.generated.remotedevices.ComputerStreamRequestOperation
import ai.okou.android.api.generated.remotedevices.ConnectComputerQuery
import ai.okou.android.api.generated.remotedevices.ConnectComputerQueryService
import ai.okou.android.api.generated.remotedevices.ConnectComputerRequest
import ai.okou.android.api.generated.remotedevices.ConnectComputerRequestServicesItem
import ai.okou.android.api.generated.remotedevices.PairComputerStreamRequest
import ai.okou.android.api.generated.remotedevices.PairComputerStreamRequestOperation
import ai.okou.android.api.generated.remotedevices.PairComputerStreamRequestTransport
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

    internal suspend fun authorize(
        host: String,
        mode: ComputerMode,
        welcome: ComputerWelcome,
    ): StreamAccess {
        if (welcome.grants) {
            val grant =
                transport.write(service) {
                    authorizeComputerStream(
                        it,
                        ComputerStreamRequest(
                            host,
                            welcome.sessionId,
                            when (mode) {
                                ComputerMode.Terminal -> ComputerStreamRequestOperation.TERMINAL
                                ComputerMode.Desktop -> ComputerStreamRequestOperation.DESKTOP
                            },
                        ),
                    )
                }
            return StreamAccess.Grant(grant.ticket)
        }
        val pair =
            transport.write(service) {
                pairComputerStream(
                    it,
                    PairComputerStreamRequest(
                        host,
                        welcome.sessionId,
                        when (mode) {
                            ComputerMode.Terminal -> PairComputerStreamRequestOperation.TERMINAL
                            ComputerMode.Desktop -> PairComputerStreamRequestOperation.DESKTOP
                        },
                        PairComputerStreamRequestTransport.IROH,
                    ),
                )
            }
        return StreamAccess.Pairing(pair.pairId, pair.pairingKey)
    }

    internal suspend fun run(
        host: String,
        mode: ComputerMode,
        checkOwner: suspend () -> Unit,
        interact: suspend (ComputerStream, ComputerWelcome) -> Unit,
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
                        )
                    }
                    checkOwner()
                    val access = authorize(host, mode, welcome)
                    checkOwner()
                    connection.openBi().useStream { stream ->
                        val channel = handshake { stream.openOperation(mode, access) }
                        checkOwner()
                        interact(channel, welcome)
                    }
                }
            }
        }
}

internal suspend fun <T : Any> handshake(block: suspend () -> T): T =
    withTimeoutOrNull(20_000) { block() } ?: throw SessionException(ViewerFailure.Disconnected)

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

private suspend fun BiStream.useStream(block: suspend (ComputerStream) -> Unit) {
    use { stream ->
        stream.recv().use { receive ->
            stream.send().use { send -> block(QuicStream(receive, send)) }
        }
    }
}

private class QuicStream(private val receiver: RecvStream, private val sender: SendStream) :
    ComputerStream {
    override suspend fun read(size: Int): ByteArray = receiver.readExact(size.toUInt())

    override suspend fun write(bytes: ByteArray) = sender.writeAll(bytes)
}
