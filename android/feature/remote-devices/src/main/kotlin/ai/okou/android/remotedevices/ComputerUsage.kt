package ai.okou.android.remotedevices

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

internal const val ResourceRequest =
    "GET /v1/resources HTTP/1.1\r\nHost: okou-node\r\nConnection: close\r\nAccept: text/event-stream\r\n\r\n"

internal fun RemoteDeviceDirectoryUiState.resourceHost(device: RemoteDeviceItem): String? {
    if (!device.supportsTunnelV3 || !device.supportsResources) return null
    return device.connections
        .firstOrNull {
            device.sharedWithMe ||
                presenceByHostId[it.id]?.state == RemoteDeviceHostLiveState.Online
        }
        ?.id
}

internal data class Capacity(val used: Long, val total: Long)

internal data class ComputerUsage(
    val cpuPercent: Double?,
    val memory: Capacity?,
    val disk: Capacity?,
    val download: Long?,
    val upload: Long?,
)

internal fun JsonObject.usage(): ComputerUsage {
    fun number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }
    fun capacity(key: String): Capacity? {
        val total = number(key + "Total")?.longOrNull ?: return null
        val available = number(key + "Available")?.longOrNull ?: return null
        return if (total > 0 && available in 0..total) Capacity(total - available, total) else null
    }
    // The node has already divided the byte deltas by its own sampling interval.
    fun rate(key: String) = number(key)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }?.toLong()
    val idle = number("cpuIdle")?.doubleOrNull?.takeIf { it in 0.0..100.0 }
    return ComputerUsage(
        idle?.let { 100.0 - it },
        capacity("memory"),
        capacity("disk"),
        rate("rx"),
        rate("tx"),
    )
}

/** Okou Node sends a close-delimited HTTP/1.0 body with one JSON line per event. */
internal suspend fun readResourceEvents(
    read: suspend () -> ByteArray,
    sample: suspend (ComputerUsage) -> Unit,
) {
    val line = ByteArrayOutputStream()
    var headerBytes = 0
    var status = false
    var events = false
    var headers = true
    while (true) {
        val bytes = handshake { read() }
        if (bytes.isEmpty()) throw SessionException(ViewerFailure.Disconnected)
        for (byte in bytes) {
            if (headers) require(++headerBytes <= 65536)
            if (byte != '\n'.code.toByte()) {
                require(line.size() < 65536)
                line.write(byte.toInt())
                continue
            }
            val value =
                line.toByteArray().decodeToString(throwOnInvalidSequence = true).removeSuffix("\r")
            line.reset()
            when {
                !status -> {
                    val parts = value.split(' ', limit = 3)
                    require(
                        parts.first() in listOf("HTTP/1.0", "HTTP/1.1") &&
                            parts.getOrNull(1) == "200",
                    )
                    status = true
                }
                headers && value.isEmpty() -> {
                    require(events)
                    headers = false
                }
                headers -> {
                    if (value.startsWith("content-type:", ignoreCase = true)) {
                        events =
                            value
                                .substringAfter(':')
                                .substringBefore(';')
                                .trim()
                                .equals("text/event-stream", true)
                    }
                }
                value.startsWith("data:") -> {
                    currentCoroutineContext().ensureActive()
                    sample(Json.parseToJsonElement(value.substringAfter(':')).jsonObject.usage())
                }
                else -> require(value.isEmpty() || value.startsWith(':'))
            }
        }
    }
}
