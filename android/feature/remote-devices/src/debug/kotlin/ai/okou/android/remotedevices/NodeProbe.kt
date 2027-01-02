package ai.okou.android.remotedevices

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Only debug builds can request the isolated, empty loopback host. */
object NodeProbe {
    private external fun start(callback: Any): Long

    /** Exercise SAF transfer publication against a test DocumentsProvider. */
    fun publishTransfer(
        context: Context,
        resolver: ContentResolver,
        uri: Uri,
        entries: String,
        data: ByteArray,
        commit: String,
        beforeCommit: () -> Unit,
    ): Int {
        val tree = DocumentTree(resolver, uri, CancellationSignal())
        PhoneTransferTarget(
                tree,
                emptyList(),
                { context.cacheDir },
                {},
                { _, block -> block() },
                { it() },
                {},
            )
            .use { target ->
                target.prepare(Json.parseToJsonElement(entries).jsonArray)
                target.write(data)
                beforeCommit()
                return try {
                    target.publish(Json.parseToJsonElement(commit).jsonObject)
                    200
                } catch (failure: FileOperationFailure) {
                    failure.status
                }
            }
    }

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
