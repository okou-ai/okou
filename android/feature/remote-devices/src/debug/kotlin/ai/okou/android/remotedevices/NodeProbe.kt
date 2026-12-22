package ai.okou.android.remotedevices

import android.content.Context
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject

/** Only debug builds can request the isolated, empty loopback host. */
object NodeProbe {
    private external fun start(callback: Any): Long

    suspend fun roundTrip(context: Context): String =
        withContext(Dispatchers.IO) {
            NodeTransport.install(context)
            val host = nodeCall { start(this) }
            try {
                val target = checkNotNull(host.bytes)
                // Close a viewer with a pending receive. Another viewer can still
                // send a V3 frame to the same host and receive a rejection.
                NodeTransport.withViewer(target) { connection ->
                    connection.withStream { stream ->
                        coroutineScope {
                            val blocked =
                                launch(start = CoroutineStart.UNDISPATCHED) { stream.read(4) }
                            blocked.cancelAndJoin()
                        }
                    }
                }
                var response = ""
                NodeTransport.withViewer(target) { connection ->
                    connection.withStream { stream ->
                        stream.writeFrame(buildJsonObject {})
                        stream.finishRequest()
                        response = stream.readFrame().string("code")
                    }
                }
                response
            } finally {
                closeNode(host.handle)
            }
        }
}
