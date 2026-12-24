package ai.okou.android.remotedevices

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.remotedevices.ComputerConnectionService
import ai.okou.android.api.generated.remotedevices.ComputerStreamRequest
import ai.okou.android.api.generated.remotedevices.ConnectComputerQuery
import ai.okou.android.api.generated.remotedevices.ConnectComputerQueryService
import ai.okou.android.api.generated.remotedevices.ConnectComputerRequest
import ai.okou.android.api.generated.remotedevices.ConnectComputerRequestServicesItem
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.api.generated.remotedevices.connectComputer
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val viewerServices =
    listOf(
        ConnectComputerRequestServicesItem.SVC_META,
        ConnectComputerRequestServicesItem.SVC_FS,
        ConnectComputerRequestServicesItem.SVC_RESOURCES,
    )

/** Shares only the workspace transport. Each viewer gets its own endpoint, tickets and streams. */
class ComputerSessionAccess
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<RemoteDevicesApi>,
) {
    internal suspend fun connect(
        host: String,
        services: List<ConnectComputerRequestServicesItem> = viewerServices,
    ) =
        transport.write(service) {
            connectComputer(
                it,
                ConnectComputerRequest(connectionId = host, services = services),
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
        onAuthorized: suspend () -> Unit,
        interact: suspend (ComputerStream, ComputerWelcome) -> Unit,
    ) =
        withControl(host, checkOwner, interactive = true) { connection, welcome ->
            val grant = authorize(host, mode, welcome.sessionId)
            checkOwner()
            onAuthorized()
            connection.withStream { stream ->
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
            connection.withStream { stream ->
                handshake {
                    stream.openResources()
                    stream.write(ResourceRequest.encodeToByteArray())
                    stream.finishRequest()
                }
                checkOwner()
                readResourceEvents(stream::readChunk, sample)
            }
        }

    suspend fun chromeProfiles(
        context: Context,
        host: String,
        checkOwner: suspend () -> Unit,
    ): List<ChromeProfile> =
        withControl(
            host,
            checkOwner,
            interactive = false,
            services = listOf(ConnectComputerRequestServicesItem.SVC_CHROME_PROFILES),
            context = context,
        ) { connection, _ ->
            connection.withStream { stream -> handshake { stream.readChromeProfiles() } }
        }

    suspend fun searchWorkspaceFiles(
        context: Context,
        host: String,
        root: String,
        query: String,
        checkOwner: suspend () -> Unit,
    ): List<WorkspaceFileMatch> {
        return withControl(
            host,
            checkOwner = checkOwner,
            interactive = false,
            services = listOf(ConnectComputerRequestServicesItem.SVC_FS),
            context = context,
        ) { connection, _ ->
            connection.withStream { stream ->
                handshake {
                    stream.requestWorkspaceFiles(root, query)
                    stream.finishRequest()
                    readWorkspaceFiles(stream::readChunk)
                }
            }
        }
    }

    private suspend fun <T> withControl(
        host: String,
        checkOwner: suspend () -> Unit,
        interactive: Boolean,
        services: List<ConnectComputerRequestServicesItem> = viewerServices,
        context: Context? = null,
        use: suspend (Long, ComputerWelcome) -> T,
    ) =
        withContext(Dispatchers.IO) {
            val offer = connect(host, services)
            require(
                offer.service == ComputerConnectionService.CONTROL && offer.target.nodeId == host,
            )
            if (context != null) NodeTransport.install(context)
            offer.target.withConnection { connection ->
                connection.withStream { control ->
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

private class ActiveDesktop(private val connection: Long, private val grantId: String) :
    DesktopLink {
    override fun path(): DesktopPath? = NodeTransport.selectedPath(connection)

    override suspend fun isMac(): Boolean = handshake {
        connection.withStream { stream ->
            stream.requestMetadata()
            stream.finishRequest()
            readMacHost(stream::readChunk)
        }
    }

    override suspend fun withClipboard(use: suspend (ComputerStream) -> Unit) {
        connection.withStream { stream ->
            handshake { stream.openClipboard(grantId) }
            use(stream)
        }
    }
}
