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
abstract class ComputerSessionAccess internal constructor() {
    internal abstract suspend fun run(
        host: String,
        mode: ComputerMode,
        checkOwner: suspend () -> Unit,
        onAuthorized: suspend () -> Unit,
        prepareTransport: suspend () -> Unit = {},
        interact: suspend (ComputerStream, ComputerWelcome) -> Unit,
    )

    internal abstract suspend fun resources(
        host: String,
        checkOwner: suspend () -> Unit,
        sample: suspend (ComputerUsage) -> Unit,
    )

    abstract suspend fun chromeProfiles(
        context: Context,
        host: String,
        checkOwner: suspend () -> Unit,
    ): List<ChromeProfile>

    internal abstract suspend fun listDirectories(
        context: Context,
        host: String,
        path: String?,
        checkOwner: suspend () -> Unit,
    ): ComputerFolderResult

    abstract suspend fun searchWorkspaceFiles(
        context: Context,
        host: String,
        root: String,
        query: String,
        checkOwner: suspend () -> Unit,
    ): List<WorkspaceFileMatch>
}

internal fun ComputerSessionAccess(
    transport: ApiTransport,
    service: ApiTransport.Service<RemoteDevicesApi>,
): CanonicalComputerSessionAccess = CanonicalComputerSessionAccess(transport, service)

internal class CanonicalComputerSessionAccess(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<RemoteDevicesApi>,
) : ComputerSessionAccess() {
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

    override suspend fun run(
        host: String,
        mode: ComputerMode,
        checkOwner: suspend () -> Unit,
        onAuthorized: suspend () -> Unit,
        prepareTransport: suspend () -> Unit,
        interact: suspend (ComputerStream, ComputerWelcome) -> Unit,
    ) =
        withControl(
            host = host,
            checkOwner = checkOwner,
            interactive = true,
            prepareTransport = prepareTransport,
        ) { connection, welcome ->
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

    override suspend fun resources(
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

    override suspend fun chromeProfiles(
        context: Context,
        host: String,
        checkOwner: suspend () -> Unit,
    ): List<ChromeProfile> =
        withControl(
            host = host,
            checkOwner = checkOwner,
            interactive = false,
            services = listOf(ConnectComputerRequestServicesItem.SVC_CHROME_PROFILES),
            prepareTransport = { NodeTransport.install(context) },
        ) { connection, _ ->
            connection.withStream { stream -> handshake { stream.readChromeProfiles() } }
        }

    override suspend fun searchWorkspaceFiles(
        context: Context,
        host: String,
        root: String,
        query: String,
        checkOwner: suspend () -> Unit,
    ): List<WorkspaceFileMatch> =
        withFiles(context, host, checkOwner) { stream ->
            stream.requestWorkspaceFiles(root, query)
            stream.finishRequest()
            readWorkspaceFiles(stream::readChunk)
        }

    override suspend fun listDirectories(
        context: Context,
        host: String,
        path: String?,
        checkOwner: suspend () -> Unit,
    ): ComputerFolderResult =
        withFiles(context, host, checkOwner) { stream ->
            stream.requestDirectories(path)
            stream.finishRequest()
            readDirectories(stream::readChunk)
        }

    private suspend fun <T : Any> withFiles(
        context: Context,
        host: String,
        checkOwner: suspend () -> Unit,
        request: suspend (ComputerStream) -> T,
    ): T =
        withControl(
            host = host,
            checkOwner = checkOwner,
            interactive = false,
            services = listOf(ConnectComputerRequestServicesItem.SVC_FS),
            prepareTransport = { NodeTransport.install(context) },
        ) { connection, _ ->
            connection.withStream { stream -> handshake { request(stream) } }
        }

    private suspend fun <T> withControl(
        host: String,
        checkOwner: suspend () -> Unit,
        interactive: Boolean,
        services: List<ConnectComputerRequestServicesItem> = viewerServices,
        prepareTransport: suspend () -> Unit = {},
        use: suspend (Long, ComputerWelcome) -> T,
    ) =
        withContext(Dispatchers.IO) {
            val offer = connect(host, services)
            require(
                offer.service == ComputerConnectionService.CONTROL && offer.target.nodeId == host,
            )
            checkOwner()
            prepareTransport()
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
