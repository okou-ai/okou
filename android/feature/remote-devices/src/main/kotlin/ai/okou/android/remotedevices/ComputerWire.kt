package ai.okou.android.remotedevices

import ai.okou.android.api.generated.remotedevices.ComputerStreamRequestOperation
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal enum class ComputerMode(val operation: ComputerStreamRequestOperation) {
    Desktop(ComputerStreamRequestOperation.DESKTOP),
    Terminal(ComputerStreamRequestOperation.TERMINAL);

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

internal class SessionException(
    val failure: ViewerFailure,
    val replacedBy: DesktopController? = null,
) : IOException()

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
    val pixelScroll: Boolean,
    val clipboard: Boolean = false,
    val desktopLink: DesktopLink? = null,
    val displaySwitch: Boolean = false,
    val privacyScreen: Boolean = false,
    val desktopHandoff: Boolean = false,
)

internal interface DesktopLink {
    fun path(): DesktopPath?

    suspend fun isMac(): Boolean

    suspend fun withClipboard(use: suspend (ComputerStream) -> Unit)
}

internal data class DesktopPath(val direct: Boolean, val rttMs: Long)

internal sealed interface ComputerSession {
    suspend fun run(stream: ComputerStream, welcome: ComputerWelcome)
}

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
    requireGrants: Boolean = true,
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
    if (requireGrants && welcome["streamGrants"] != JsonPrimitive(true)) {
        throw SessionException(ViewerFailure.Unsupported)
    }
    val features = welcome["screenFeatures"]?.jsonArray.orEmpty()
    val switching = JsonPrimitive("displaySwitch") in features
    return ComputerWelcome(
        welcome.string("sessionId").also { require(it.isNotEmpty()) },
        pixelScroll = JsonPrimitive("pixelScroll") in features,
        clipboard = JsonPrimitive("clipboard") in features,
        displaySwitch = switching,
        privacyScreen = switching && JsonPrimitive("privacyScreen") in features,
        desktopHandoff = switching && JsonPrimitive("desktopHandoff") in features,
    )
}

internal suspend fun ComputerStream.openService(operation: String) {
    writeFrame(
        buildJsonObject {
            put("target", "svc:control")
            put("operation", operation)
        },
    )
    expect("opened")
}

internal suspend fun ComputerStream.openResources() = openService("resources")

internal suspend fun ComputerStream.requestMetadata() {
    openService("meta")
    write(
        "GET /v1/meta HTTP/1.1\r\nHost: okou-node\r\nConnection: close\r\n\r\n".encodeToByteArray(),
    )
}

// The node closes this stream after its single JSON response.
internal suspend fun readNodeJson(readChunk: suspend () -> ByteArray, maxBytes: Int): String? =
    readNodeResponse(readChunk, maxBytes)?.takeIf { it.status == 200 }?.body

internal data class NodeResponse(val status: Int, val body: String)

internal suspend fun readNodeResponse(
    readChunk: suspend () -> ByteArray,
    maxBytes: Int,
): NodeResponse? {
    val response = ByteArrayOutputStream()
    while (true) {
        val chunk = readChunk()
        if (chunk.isEmpty()) break
        if (response.size() + chunk.size > maxBytes) return null
        response.write(chunk)
    }
    val http = response.toByteArray().decodeToString(throwOnInvalidSequence = true)
    val status = http.substringBefore("\r\n").split(' ', limit = 3)
    if (status.first() !in listOf("HTTP/1.0", "HTTP/1.1")) return null
    val code = status.getOrNull(1)?.toIntOrNull() ?: return null
    return NodeResponse(code, http.substringAfter("\r\n\r\n", missingDelimiterValue = ""))
}

internal suspend fun readMacHost(readChunk: suspend () -> ByteArray): Boolean {
    val body = readNodeJson(readChunk, MaxJsonSize) ?: return false
    return Json.parseToJsonElement(body).jsonObject["os"] == JsonPrimitive("macos")
}

internal suspend fun ComputerStream.openClipboard(grantId: String) {
    writeFrame(
        buildJsonObject {
            put("target", "svc:control")
            put("operation", "desktop")
            putJsonObject("authorization") { put("desktop", grantId) }
        },
    )
    expect("opened")
}

internal suspend fun ComputerStream.openOperation(mode: ComputerMode, ticket: String) {
    writeFrame(
        buildJsonObject {
            put("target", "svc:control")
            put("operation", Json.encodeToJsonElement(mode.operation))
            putJsonObject("authorization") { put("ticket", ticket) }
        },
    )
    expect("opened")
}
