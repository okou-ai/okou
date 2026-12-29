package ai.okou.android.remotedevices

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.OkouJson
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.remotedevices.NodeHostGenerationRequest
import ai.okou.android.api.generated.remotedevices.NodeHostRealtimeToken
import ai.okou.android.api.generated.remotedevices.NodeHostRegistration
import ai.okou.android.api.generated.remotedevices.NodeHostState
import ai.okou.android.api.generated.remotedevices.NodeHostV3Access
import ai.okou.android.api.generated.remotedevices.NodeHostV3AccessRequest
import ai.okou.android.api.generated.remotedevices.NodeTunnelKeys
import ai.okou.android.api.generated.remotedevices.RegisterNodeHostRequest
import ai.okou.android.api.generated.remotedevices.RegisterNodeHostRequestHostKind
import ai.okou.android.api.generated.remotedevices.RegisterNodeHostRequestIrohTransport
import ai.okou.android.api.generated.remotedevices.RegisterNodeHostRequestPermissions
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.api.generated.remotedevices.SyncNodeHostStateRequest
import ai.okou.android.api.generated.remotedevices.SyncNodeHostStateRequestHostKind
import ai.okou.android.api.generated.remotedevices.SyncNodeHostStateRequestIrohTransport
import ai.okou.android.api.generated.remotedevices.SyncNodeHostStateRequestPermissions
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal val ANDROID_NODE_HOST_CAPABILITIES =
    listOf("node.tunnel.v3", "node.v3.presence.v1", "node.service.v1")

@Serializable
data class AndroidHostTransportRegistration(
    val endpointId: String,
    val endpointProof: String,
    val proofTimestamp: Long,
    val relayUrls: List<String> = emptyList(),
    val directAddrs: List<String> = emptyList(),
)

data class AndroidHostTicketKey(val kid: String, val publicKey: String)

// Remove the legacy case when pre-endpoint APIs are outside the rollback window.
sealed interface AndroidHostAuthority {
    data class Endpoint(val id: String) : AndroidHostAuthority

    data class Legacy(val generation: Long) : AndroidHostAuthority
}

private val AndroidHostAuthority.endpointId
    get() = (this as? AndroidHostAuthority.Endpoint)?.id
private val AndroidHostAuthority.generation
    get() = (this as? AndroidHostAuthority.Legacy)?.generation

data class AndroidHostRegistered(
    val hostId: String,
    val authority: AndroidHostAuthority,
    val v3Channel: String,
    val relayUrls: List<String>,
    val relayToken: String?,
)

data class AndroidHostStateSyncResult(
    val hostId: String,
    val relayUrls: List<String>,
    val relayToken: String?,
)

interface AndroidNodeHostApi {
    suspend fun fetchTicketKeys(): List<AndroidHostTicketKey>

    suspend fun register(
        installationId: String,
        hostName: String,
        appVersion: String,
        osVersion: String,
        transport: AndroidHostTransportRegistration,
    ): AndroidHostRegistered

    suspend fun syncState(
        hostId: String,
        authority: AndroidHostAuthority,
        installationId: String,
        hostName: String,
        appVersion: String,
        osVersion: String,
        transport: AndroidHostTransportRegistration,
    ): AndroidHostStateSyncResult

    suspend fun realtimeToken(hostId: String, authority: AndroidHostAuthority): ByteArray

    suspend fun v3Access(hostId: String, authority: AndroidHostAuthority): ByteArray

    suspend fun unregister(hostId: String, authority: AndroidHostAuthority)

    suspend fun deleteHost(hostId: String)
}

internal class CanonicalAndroidNodeHostApi(private val transport: ApiTransport) :
    AndroidNodeHostApi {
    private val service by lazy { transport.createService<RemoteDevicesApi>() }

    override suspend fun fetchTicketKeys(): List<AndroidHostTicketKey> =
        transport.readPublic(service) { nodeTunnelKeys() }.toDomain()

    override suspend fun register(
        installationId: String,
        hostName: String,
        appVersion: String,
        osVersion: String,
        transport: AndroidHostTransportRegistration,
    ): AndroidHostRegistered {
        val body =
            RegisterNodeHostRequest(
                installationId = installationId,
                hostKind = RegisterNodeHostRequestHostKind.ANDROID,
                hostName = hostName,
                appVersion = appVersion,
                osVersion = osVersion,
                supportedCapabilities = ANDROID_NODE_HOST_CAPABILITIES,
                permissions =
                    RegisterNodeHostRequestPermissions(
                        accessibility = false,
                        screenRecording = false,
                    ),
                irohTransport =
                    CanonicalOptional.Present(
                        RegisterNodeHostRequestIrohTransport(
                            endpointId = transport.endpointId,
                            endpointProof = transport.endpointProof,
                            endpointRegistration = true,
                            proofTimestamp = transport.proofTimestamp,
                            relayUrls = transport.relayUrls.takeIf { it.isNotEmpty() },
                            directAddrs = transport.directAddrs.takeIf { it.isNotEmpty() },
                        ),
                    ),
            )
        val response =
            this.transport.sendWrite(service, success = 200, renewOnUnauthorized = true) {
                registerNodeHost(it, body)
            }
        return (response.body() ?: throw ai.okou.android.api.ApiFailure.IncompatibleResponse())
            .toDomain(transport.endpointId)
    }

    override suspend fun syncState(
        hostId: String,
        authority: AndroidHostAuthority,
        installationId: String,
        hostName: String,
        appVersion: String,
        osVersion: String,
        transport: AndroidHostTransportRegistration,
    ): AndroidHostStateSyncResult {
        val body =
            SyncNodeHostStateRequest(
                installationId = installationId,
                hostKind = SyncNodeHostStateRequestHostKind.ANDROID,
                hostName = hostName,
                appVersion = appVersion,
                osVersion = osVersion,
                supportedCapabilities = ANDROID_NODE_HOST_CAPABILITIES,
                permissions =
                    SyncNodeHostStateRequestPermissions(
                        accessibility = false,
                        screenRecording = false,
                    ),
                irohTransport =
                    CanonicalOptional.Present(
                        SyncNodeHostStateRequestIrohTransport(
                            endpointId = transport.endpointId,
                            endpointProof = transport.endpointProof,
                            endpointRegistration = true,
                            proofTimestamp = transport.proofTimestamp,
                            relayUrls = transport.relayUrls.takeIf { it.isNotEmpty() },
                            directAddrs = transport.directAddrs.takeIf { it.isNotEmpty() },
                        ),
                    ),
                endpointId = authority.endpointId,
                connectionGeneration = authority.generation,
                hostId = hostId,
            )
        val response =
            this.transport.sendWrite(service, success = 200, renewOnUnauthorized = true) {
                syncNodeHostState(it, body)
            }
        return (response.body() ?: throw ai.okou.android.api.ApiFailure.IncompatibleResponse())
            .toDomain()
    }

    override suspend fun realtimeToken(hostId: String, authority: AndroidHostAuthority): ByteArray {
        val request =
            NodeHostGenerationRequest(
                endpointId = authority.endpointId,
                connectionGeneration = authority.generation,
                hostId = hostId,
            )
        val response =
            transport.sendWrite(service, success = 200, renewOnUnauthorized = true) {
                nodeHostRealtimeToken(it, request)
            }
        val token = response.body() ?: throw ai.okou.android.api.ApiFailure.IncompatibleResponse()
        return encodeRealtimeTokenForRust(token)
    }

    override suspend fun v3Access(hostId: String, authority: AndroidHostAuthority): ByteArray {
        val request =
            NodeHostV3AccessRequest(
                endpointId = authority.endpointId,
                connectionGeneration = authority.generation,
            )
        val response =
            transport.sendWrite(service, success = 200, renewOnUnauthorized = true) {
                nodeHostV3Access(it, hostId, request)
            }
        val access = response.body() ?: throw ai.okou.android.api.ApiFailure.IncompatibleResponse()
        return encodeV3AccessForRust(access)
    }

    override suspend fun unregister(hostId: String, authority: AndroidHostAuthority) {
        val request =
            NodeHostGenerationRequest(
                endpointId = authority.endpointId,
                connectionGeneration = authority.generation,
                hostId = hostId,
            )
        transport.sendWrite(service, success = 200, renewOnUnauthorized = true) {
            unregisterNodeHost(it, request)
        }
    }

    override suspend fun deleteHost(hostId: String) {
        transport.writeNoContent(service) { deleteRemoteDevice(it, hostId) }
    }
}

private fun NodeTunnelKeys.toDomain(): List<AndroidHostTicketKey> = keys.map {
    AndroidHostTicketKey(kid = it.kid, publicKey = it.publicKey)
}

private fun NodeHostRegistration.toDomain(expected: String): AndroidHostRegistered =
    AndroidHostRegistered(
        hostId = hostId,
        authority =
            when {
                endpointId == expected -> AndroidHostAuthority.Endpoint(expected)
                endpointId == null ->
                    AndroidHostAuthority.Legacy(
                        connectionGeneration
                            ?: throw ai.okou.android.api.ApiFailure.IncompatibleResponse(),
                    )
                else -> throw ai.okou.android.api.ApiFailure.IncompatibleResponse()
            },
        v3Channel = v3Channel,
        relayUrls = irohRelays.orEmpty(),
        relayToken = irohRelayToken?.takeIf { it.isNotEmpty() },
    )

private fun NodeHostState.toDomain(): AndroidHostStateSyncResult =
    AndroidHostStateSyncResult(
        hostId = hostId,
        relayUrls = irohRelays.orEmpty(),
        relayToken = irohRelayToken?.takeIf { it.isNotEmpty() },
    )

// ably-subscriber deserializes timestamp and ttl as integer i64 milliseconds;
// the generated Kotlin DTO models JSON numbers as Double, so serialize exact Longs.
internal fun encodeRealtimeTokenForRust(token: NodeHostRealtimeToken): ByteArray = buildJsonObject {
    put("keyName", token.keyName)
    token.ttl?.let { put("ttl", it.toLong()) }
    put("timestamp", token.timestamp.toLong())
    put("capability", token.capability)
    token.clientId?.let { put("clientId", it) }
    put("nonce", token.nonce)
    put("mac", token.mac)
}
    .toString()
    .encodeToByteArray()

internal fun encodeV3AccessForRust(access: NodeHostV3Access): ByteArray = buildJsonObject {
    put("control", access.control)
    put("network", access.network)
    access.endpointId?.let { put("endpointId", it) }
    access.generation?.let { put("generation", it) }
    access.members?.let { members ->
        putJsonArray("members") {
            members.forEach { member ->
                add(
                    buildJsonObject {
                        put("memberId", member.memberId)
                        put("control", member.control)
                        put("network", member.network)
                    },
                )
            }
        }
    }
}
    .toString()
    .encodeToByteArray()

internal fun encodeTicketKeysForRust(keys: List<AndroidHostTicketKey>): ByteArray =
    buildJsonObject {
        putJsonArray("keys") {
            keys.forEach { key ->
                add(
                    buildJsonObject {
                        put("kid", key.kid)
                        put("publicKey", key.publicKey)
                    },
                )
            }
        }
    }
    .toString()
    .encodeToByteArray()

@Serializable
data class StoredAndroidHostIdentity(val installationId: String, val hostId: String? = null)

internal class CorruptAndroidHostIdentityException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

interface AndroidHostIdentityStore {
    fun read(): StoredAndroidHostIdentity?

    fun getOrCreateInstallationId(): StoredAndroidHostIdentity

    fun updateHostId(installationId: String, hostId: String)

    fun clear()
}

/**
 * Persists the per-workspace random installation ID (and last linked host ID) under
 * `noBackupFilesDir/android-node-host` using atomic rename. Lazy: touches disk only when called.
 */
class FileAndroidHostIdentityStore(
    private val directoryProvider: () -> File,
    workspaceStorageKey: String,
) : AndroidHostIdentityStore {
    init {
        require(
            workspaceStorageKey.isNotBlank() &&
                !workspaceStorageKey.contains('/') &&
                !workspaceStorageKey.contains('\\') &&
                !workspaceStorageKey.contains(".."),
        ) {
            "Invalid workspace storage key"
        }
    }

    private val fileName = "$workspaceStorageKey.json"

    private fun targetFile(): File = File(directoryProvider(), fileName)

    @Synchronized
    override fun read(): StoredAndroidHostIdentity? {
        val file = targetFile()
        if (!file.exists()) return null
        if (!file.isFile) throw IOException("Android host identity path is not a regular file")
        val raw =
            try {
                file.readText(Charsets.UTF_8)
            } catch (_: FileNotFoundException) {
                return null
            }
        val parsed =
            try {
                OkouJson.decodeFromString<StoredAndroidHostIdentity>(raw)
            } catch (error: SerializationException) {
                throw CorruptAndroidHostIdentityException(
                    "Corrupt Android host identity store",
                    error,
                )
            } catch (error: IllegalArgumentException) {
                throw CorruptAndroidHostIdentityException(
                    "Corrupt Android host identity store",
                    error,
                )
            }
        if (!isValidUuid(parsed.installationId)) {
            throw CorruptAndroidHostIdentityException("Corrupt Android host identity store")
        }
        return parsed
    }

    @Synchronized
    override fun getOrCreateInstallationId(): StoredAndroidHostIdentity {
        read()?.let {
            return it
        }
        val fresh = StoredAndroidHostIdentity(installationId = UUID.randomUUID().toString())
        writeAtomic(fresh)
        return fresh
    }

    @Synchronized
    override fun updateHostId(installationId: String, hostId: String) {
        val current = read()
        if (
            current != null && current.installationId == installationId && current.hostId == hostId
        ) {
            return
        }
        writeAtomic(StoredAndroidHostIdentity(installationId = installationId, hostId = hostId))
    }

    @Synchronized
    override fun clear() {
        val file = targetFile()
        if (file.exists() && !file.delete()) {
            throw IOException("Could not clear Android host identity")
        }
    }

    private fun writeAtomic(value: StoredAndroidHostIdentity) {
        val dir = directoryProvider()
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Could not create Android host storage directory")
        }
        val target = File(dir, fileName)
        val tmp = File(dir, "$fileName.${UUID.randomUUID()}.tmp")
        try {
            tmp.outputStream().use { output ->
                output.write(OkouJson.encodeToString(value).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                throw IOException("Could not persist Android host identity")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun isValidUuid(raw: String): Boolean =
        try {
            UUID.fromString(raw)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
}

internal fun parseHostEventJson(raw: ByteArray): EmbeddedHostEvent? {
    val obj =
        try {
            OkouJson.parseToJsonElement(raw.decodeToString()) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
    val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return when (type) {
        "addressChanged" -> EmbeddedHostEvent.AddressChanged
        "refreshCredentials" -> EmbeddedHostEvent.RefreshCredentials
        "ready" -> EmbeddedHostEvent.Ready
        "offline" -> EmbeddedHostEvent.Offline
        "accessChanged" -> EmbeddedHostEvent.AccessChanged
        "activeSessions" -> {
            val count = (obj["count"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
            EmbeddedHostEvent.ActiveSessions(count)
        }
        "realtimeToken" -> {
            val replyId = (obj["replyId"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
            EmbeddedHostEvent.RealtimeToken(replyId)
        }
        "access" -> {
            val replyId = (obj["replyId"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
            EmbeddedHostEvent.Access(replyId)
        }
        "ticketKeys" -> {
            val replyId = (obj["replyId"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
            EmbeddedHostEvent.TicketKeys(replyId)
        }
        else -> null
    }
}

internal fun encodeStartHostConfig(params: EmbeddedHostStartParams): ByteArray = buildJsonObject {
    put("installationId", params.installationId)
    put("nodeId", params.nodeId)
    put("channel", params.channel)
    putJsonArray("relayUrls") { params.relayUrls.forEach { add(JsonPrimitive(it)) } }
    params.relayToken?.let { put("relayToken", it) }
    put("relayOnly", params.relayOnly)
    put(
        "ticketKeys",
        JsonArray(
            params.ticketKeys.map { key ->
                buildJsonObject {
                    put("kid", key.kid)
                    put("publicKey", key.publicKey)
                }
            },
        ),
    )
}
    .toString()
    .encodeToByteArray()

internal fun encodeConfigureRelaysConfig(
    relayUrls: List<String>,
    relayToken: String?,
    onlineTimeoutMs: Long = 0L,
): ByteArray = buildJsonObject {
    putJsonArray("relayUrls") { relayUrls.forEach { add(JsonPrimitive(it)) } }
    relayToken?.let { put("relayToken", it) }
    put("onlineTimeoutMs", onlineTimeoutMs)
}
    .toString()
    .encodeToByteArray()

internal fun parseConfigureRelaysChanged(raw: ByteArray): Boolean {
    val obj =
        try {
            OkouJson.parseToJsonElement(raw.decodeToString()) as? JsonObject
        } catch (error: Exception) {
            throw IOException("Invalid configureRelays reply", error)
        } ?: throw IOException("Invalid configureRelays reply")
    val changed =
        (obj["changed"] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.content
            ?.toBooleanStrictOrNull() ?: throw IOException("Invalid configureRelays reply")
    return changed
}
