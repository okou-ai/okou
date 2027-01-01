package ai.okou.android.remotedevices

import ai.okou.android.api.generated.remotedevices.ComputerConnectionTarget
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal class NodeReply(val handle: Long, val bytes: ByteArray?)

/** One callback per suspended operation. Rust holds it until completion or cancellation. */
internal class NodeCall(private val continuation: CancellableContinuation<NodeReply>) {
    external fun connect(offer: ByteArray): Long

    external fun open(connection: Long): Long

    external fun read(stream: Long, size: Int, exact: Boolean): Long

    external fun write(stream: Long, bytes: ByteArray): Long

    external fun finish(stream: Long): Long

    external fun close(handle: Long): Long

    external fun createHostIdentity(installationId: ByteArray): Long

    external fun startHost(identity: Long, config: ByteArray, files: Any?): Long

    external fun hostRegistration(host: Long, installationId: ByteArray): Long

    external fun hostConfigureRelays(host: Long, config: ByteArray): Long

    external fun hostNextEvent(host: Long): Long

    // Invoked from Tokio. A positive handle transfers ownership, zero denotes
    // an ordinary result and a negative value denotes a transport failure.
    fun complete(handle: Long, bytes: ByteArray?) {
        if (handle < 0) {
            continuation.resumeWithException(IOException("Computer transport failed"))
            return
        }
        continuation.resume(NodeReply(handle, bytes)) { _, reply, _ ->
            if (reply.handle > 0) NodeTransport.discard(reply.handle)
        }
    }
}

internal suspend fun nodeCall(start: NodeCall.() -> Long): NodeReply =
    suspendCancellableCoroutine { continuation ->
        val job = NodeCall(continuation).start()
        continuation.invokeOnCancellation { NodeTransport.cancel(job) }
    }

internal object NodeTransport {
    private lateinit var networks: ConnectivityManager

    @Synchronized
    fun install(context: Context) {
        if (::networks.isInitialized) return
        val app = context.applicationContext
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        System.loadLibrary("okou_node_android")
        initialize(app)
        networks = manager
    }

    private external fun initialize(context: Any)

    external fun touchFile(path: ByteArray, expected: ByteArray, seconds: Long, nanos: Int): Int

    external fun moveFile(
        source: ByteArray,
        destination: ByteArray,
        overwrite: Boolean,
        upload: Boolean,
        expectedVersion: ByteArray?,
    ): ByteArray

    external fun cancel(job: Long)

    external fun discard(handle: Long)

    private external fun networkChange(connection: Long)

    private external fun path(connection: Long, stats: LongArray): Boolean

    private external fun replyHost(host: Long, replyId: Long, payload: ByteArray?)

    fun selectedPath(connection: Long): DesktopPath? {
        val stats = LongArray(2)
        if (!path(connection, stats)) return null
        return DesktopPath(stats[0] != 0L, stats[1])
    }

    fun replyToHost(host: Long, replyId: Long, payload: ByteArray?) {
        replyHost(host, replyId, payload)
    }

    fun watchNetworkChanges(handle: Long): AutoCloseable {
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(
                    network: Network,
                    properties: LinkProperties,
                ) = networkChange(handle)

                override fun onLost(network: Network) = networkChange(handle)
            }
        networks.registerDefaultNetworkCallback(callback)
        return AutoCloseable {
            try {
                networks.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // Callback already unregistered.
            }
        }
    }

    suspend fun <T> withViewer(offer: ByteArray, use: suspend (Long) -> T): T {
        // Acquire inside the timeout but keep ownership outside it. A timeout
        // racing the successful return of connect still closes the endpoint.
        var id = 0L
        try {
            handshake { id = nodeCall { connect(offer) }.handle }
            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onLinkPropertiesChanged(
                        network: Network,
                        properties: LinkProperties,
                    ) = networkChange(id)

                    override fun onLost(network: Network) = networkChange(id)
                }
            networks.registerDefaultNetworkCallback(callback)
            try {
                return use(id)
            } finally {
                networks.unregisterNetworkCallback(callback)
            }
        } finally {
            if (id != 0L) closeNode(id)
        }
    }
}

internal suspend fun closeNode(id: Long) {
    withContext(NonCancellable) { nodeCall { close(id) } }
}

internal fun ComputerConnectionTarget.nodeOffer(): ByteArray = buildJsonObject {
    put("endpointId", endpointId)
    putJsonArray("directAddrs") { directAddrs.forEach { add(it) } }
    putJsonArray("relayUrls") { relayUrls.forEach { add(it) } }
    relayToken?.let { put("relayToken", it) }
}
    .toString()
    .encodeToByteArray()

internal suspend fun <T> ComputerConnectionTarget.withConnection(use: suspend (Long) -> T): T =
    NodeTransport.withViewer(nodeOffer(), use)

internal suspend fun <T> Long.withStream(block: suspend (QuicStream) -> T): T {
    val id = nodeCall { open(this@withStream) }.handle
    try {
        return block(QuicStream(id))
    } finally {
        closeNode(id)
    }
}

internal class QuicStream(private val id: Long) : ComputerStream {
    suspend fun readChunk() = nodeCall { read(id, 8192, false) }.bytes ?: byteArrayOf()

    suspend fun finishRequest() {
        nodeCall { finish(id) }
    }

    override suspend fun read(size: Int): ByteArray =
        checkNotNull(nodeCall { read(id, size, true) }.bytes)

    override suspend fun write(bytes: ByteArray) {
        nodeCall { write(id, bytes) }
    }
}
