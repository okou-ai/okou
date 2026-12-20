package ai.okou.android.remotedevices

import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal enum class ComputerMode(val operation: String, val purpose: String) {
    Desktop("desktop", "okou-screen-v2"),
    Terminal("terminal", "okou-terminal-v1");

    fun supportedBy(device: RemoteDeviceItem) =
        device.supportsTunnelV3 && device.serviceSessions && device.connections.any(::supportedBy)

    fun supportedBy(connection: RemoteDeviceConnectionInfo) =
        when (this) {
            Desktop -> connection.supportsRemoteDesktop
            Terminal -> connection.supportsTerminal
        }
}

internal fun RemoteDeviceDirectoryUiState.sessionHost(
    device: RemoteDeviceItem,
    mode: ComputerMode,
): String? {
    if (!mode.supportedBy(device)) return null
    return device.connections
        .firstOrNull {
            mode.supportedBy(it) &&
                (device.sharedWithMe ||
                    presenceByHostId[it.id]?.state == RemoteDeviceHostLiveState.Online)
        }
        ?.id
}

internal enum class ViewerFailure {
    Access,
    Offline,
    Unsupported,
    Disconnected,
}

internal class SessionException(val failure: ViewerFailure) : IOException()

/** One reader and one serialized writer. Reads return exactly [size] bytes or fail. */
internal interface ComputerStream {
    suspend fun read(size: Int): ByteArray

    suspend fun write(bytes: ByteArray)
}

private const val MaxJsonSize = 65536

internal suspend fun ComputerStream.readFrame(): JsonObject {
    val length = ByteBuffer.wrap(read(4)).int
    require(length in 1..MaxJsonSize)
    return Json.parseToJsonElement(read(length).decodeToString(throwOnInvalidSequence = true))
        .jsonObject
}

internal suspend fun ComputerStream.writeFrame(frame: JsonObject) {
    val bytes = frame.toString().encodeToByteArray()
    require(bytes.size <= MaxJsonSize)
    write(ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array())
}

internal fun JsonObject.string(key: String): String =
    getValue(key).jsonPrimitive.also { require(it.isString) }.content

internal data class ComputerWelcome(
    val sessionId: String,
    val grants: Boolean,
    val pixelScroll: Boolean,
)

private suspend fun ComputerStream.expect(type: String): JsonObject {
    val response = readFrame()
    if (response["type"] == JsonPrimitive("error")) {
        throw SessionException(
            when (response.string("code")) {
                "unsupported_version",
                "refused" -> ViewerFailure.Unsupported
                "policy_denied",
                "unauthorized",
                "wrong_audience" -> ViewerFailure.Access
                else -> ViewerFailure.Disconnected
            },
        )
    }
    require(response.string("type") == type)
    return response
}

internal suspend fun ComputerStream.hello(
    nodeId: String,
    endpointId: String,
    ticket: String,
    version: String,
): ComputerWelcome {
    writeFrame(
        buildJsonObject {
            put("type", "hello")
            putJsonArray("versions") {
                add(3)
                add(3)
            }
            put("ticket", ticket)
            // The protocol calls an interactive client "web" on every platform.
            putJsonObject("client") {
                put("kind", "web")
                put("version", version)
            }
        },
    )
    val welcome = expect("welcome")
    require(welcome.getValue("version").jsonPrimitive.int == 3)
    require(welcome.string("nodeId") == nodeId && welcome.string("endpointId") == endpointId)
    require(welcome.string("kind") in setOf("desktop", "standalone"))
    require(welcome.getValue("services").jsonArray.single() == JsonPrimitive("svc:control"))
    return ComputerWelcome(
        welcome.string("sessionId").also { require(it.isNotEmpty()) },
        welcome["streamGrants"]?.jsonPrimitive?.boolean ?: false,
        welcome["screenFeatures"]?.jsonArray?.contains(JsonPrimitive("pixelScroll")) == true,
    )
}

internal sealed interface StreamAccess {
    class Grant(val ticket: String) : StreamAccess

    class Pairing(val id: String, val key: String) : StreamAccess
}

internal suspend fun ComputerStream.openOperation(
    mode: ComputerMode,
    access: StreamAccess,
): ComputerStream {
    writeFrame(
        buildJsonObject {
            put("target", "svc:control")
            put("operation", mode.operation)
            when (access) {
                is StreamAccess.Grant ->
                    putJsonObject("authorization") { put("ticket", access.ticket) }
                is StreamAccess.Pairing -> put("pairId", access.id)
            }
        },
    )
    expect("opened")
    return when (access) {
        is StreamAccess.Grant -> this
        is StreamAccess.Pairing -> pairRecords(access.key, mode.purpose)
    }
}
