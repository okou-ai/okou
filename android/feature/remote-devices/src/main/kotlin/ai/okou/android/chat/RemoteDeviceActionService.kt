package ai.okou.android.chat

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.remotedevices.ApproveRemoteBatchRequest
import ai.okou.android.api.generated.remotedevices.ApproveRemoteBatchRequestExpiresIn
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectory
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant4
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant4Action
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant4ExpiresIn
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant4Service
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.readHostPresence
import ai.okou.android.remotedevices.toPolicy

enum class RemoteDeviceService {
    CONTROL,
    NETWORK,
    EXEC,
    FS,
    FORWARD,
    DESKTOP,
    RESOURCES;

    fun toAccessTarget(): RemoteDeviceAccessTarget =
        when (this) {
            CONTROL -> RemoteDeviceAccessTarget.CONTROL
            NETWORK -> RemoteDeviceAccessTarget.FORWARD
            EXEC -> RemoteDeviceAccessTarget.EXEC
            FS -> RemoteDeviceAccessTarget.FS
            FORWARD -> RemoteDeviceAccessTarget.FORWARD
            DESKTOP -> RemoteDeviceAccessTarget.DESKTOP
            RESOURCES -> RemoteDeviceAccessTarget.RESOURCES
        }
}

enum class RemoteDeviceAccessTarget {
    CONTROL,
    EXEC,
    FS,
    FORWARD,
    DESKTOP,
    RESOURCES,
    MAC,
}

enum class RemoteDevicePolicyService {
    EXEC,
    FS,
    FORWARD,
    DESKTOP,
}

enum class RemoteDevicePolicyAction {
    ASK,
    ALLOW,
    DENY,
}

data class RemoteDeviceServicePolicy(
    val service: RemoteDevicePolicyService,
    val action: RemoteDevicePolicyAction,
    val expiresAt: String? = null,
)

data class RemoteDeviceResourcePolicy(
    val action: RemoteDevicePolicyAction,
    val expiresAt: String? = null,
)

data class RemoteDeviceDirectoryEntry(
    val id: String,
    val displayName: String,
    val unifiedAccess: Boolean = false,
    val batchAccess: Boolean = false,
    val services: List<RemoteDeviceServicePolicy>? = null,
    val resourcePolicy: RemoteDeviceResourcePolicy? = null,
    val accessDurations: List<String>? = null,
    val ownedDesktopHostIds: List<String> = emptyList(),
)

data class RemoteDeviceDirectorySnapshot(
    val devices: List<RemoteDeviceDirectoryEntry>,
)

interface RemoteDeviceActionService {
    suspend fun remoteDeviceDirectory(): RemoteDeviceDirectorySnapshot

    suspend fun hostPresence(hostId: String): RemoteDeviceHostLiveState

    /** Call [requireCurrent] immediately before the authenticated service or batch write. */
    suspend fun approveAccess(
        request: RemoteDeviceRequest,
        target: RemoteDeviceAccessTarget,
        duration: RemoteDeviceDuration = RemoteDeviceDuration.HOUR_1,
        requireCurrent: () -> Unit,
    )
}

/**
 * Canonical remote-device service backed by the session's shared [ApiTransport] and [reverify] hook
 * so generated remote-device wire DTOs stay private to `:feature:remote-devices`.
 */
class CanonicalRemoteDeviceActionService(
    private val transport: ApiTransport,
    private val reverify: suspend () -> Unit,
) : RemoteDeviceActionService {
    private val service = transport.createService<RemoteDevicesApi>()

    override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectorySnapshot =
        transport.read(service) { remoteDeviceDirectory(it) }.toDomain()

    override suspend fun hostPresence(hostId: String): RemoteDeviceHostLiveState =
        transport.readHostPresence(service, hostId).state

    override suspend fun approveAccess(
        request: RemoteDeviceRequest,
        target: RemoteDeviceAccessTarget,
        duration: RemoteDeviceDuration,
        requireCurrent: () -> Unit,
    ) {
        reverify()
        transport.writeNoContent(service) { token ->
            requireCurrent()
            val batch = request.batch
            if (batch != null) {
                approveRemoteBatch(
                    token,
                    ApproveRemoteBatchRequest(
                        request.actionId,
                        request.threadId,
                        batch.encoded,
                        requireNotNull(request.callbackPrompt),
                        duration.toBatchExpiresIn(),
                    ),
                )
            } else {
                setRemoteDeviceServiceAccess(
                    token,
                    request.deviceId,
                    SetRemoteDeviceServiceAccessRequestVariant4(
                        service = target.toApproveService(),
                        expiresIn = duration.toApproveExpiresIn(),
                        action = SetRemoteDeviceServiceAccessRequestVariant4Action.APPROVE,
                        threadId = request.threadId,
                    ),
                )
            }
        }
    }
}

private fun RemoteDeviceDirectory.toDomain(): RemoteDeviceDirectorySnapshot =
    RemoteDeviceDirectorySnapshot(
        devices = devices.map(RemoteDeviceDirectoryDevicesItem::toDomain),
    )

private fun RemoteDeviceDirectoryDevicesItem.toDomain(): RemoteDeviceDirectoryEntry =
    RemoteDeviceDirectoryEntry(
        id = id,
        displayName = displayName,
        unifiedAccess = unifiedAccess == true,
        batchAccess = batchAccess == true,
        services = services?.map { it.toPolicy() },
        resourcePolicy = resourcePolicy?.toPolicy(),
        accessDurations = accessDurations,
        ownedDesktopHostIds = if (sharedWithMe == true) emptyList() else connections.map { it.id },
    )

private fun RemoteDeviceDuration.toBatchExpiresIn(): ApproveRemoteBatchRequestExpiresIn =
    when (this) {
        RemoteDeviceDuration.HOUR_1 -> ApproveRemoteBatchRequestExpiresIn.VALUE_1H
        RemoteDeviceDuration.HOURS_24 -> ApproveRemoteBatchRequestExpiresIn.VALUE_24H
        RemoteDeviceDuration.DAYS_7 -> ApproveRemoteBatchRequestExpiresIn.VALUE_7D
        RemoteDeviceDuration.DAYS_14 -> ApproveRemoteBatchRequestExpiresIn.VALUE_14D
        RemoteDeviceDuration.DAYS_30 -> ApproveRemoteBatchRequestExpiresIn.VALUE_30D
        RemoteDeviceDuration.ALWAYS -> ApproveRemoteBatchRequestExpiresIn.ALWAYS
    }

private fun RemoteDeviceDuration.toApproveExpiresIn():
    SetRemoteDeviceServiceAccessRequestVariant4ExpiresIn? =
    when (this) {
        RemoteDeviceDuration.HOUR_1 -> null
        RemoteDeviceDuration.HOURS_24 ->
            SetRemoteDeviceServiceAccessRequestVariant4ExpiresIn.VALUE_24H
        RemoteDeviceDuration.DAYS_7 -> SetRemoteDeviceServiceAccessRequestVariant4ExpiresIn.VALUE_7D
        RemoteDeviceDuration.DAYS_14 ->
            SetRemoteDeviceServiceAccessRequestVariant4ExpiresIn.VALUE_14D
        RemoteDeviceDuration.DAYS_30 ->
            SetRemoteDeviceServiceAccessRequestVariant4ExpiresIn.VALUE_30D
        RemoteDeviceDuration.ALWAYS -> SetRemoteDeviceServiceAccessRequestVariant4ExpiresIn.ALWAYS
    }

private fun RemoteDeviceAccessTarget.toApproveService():
    SetRemoteDeviceServiceAccessRequestVariant4Service =
    when (this) {
        RemoteDeviceAccessTarget.CONTROL ->
            SetRemoteDeviceServiceAccessRequestVariant4Service.CONTROL
        RemoteDeviceAccessTarget.EXEC -> SetRemoteDeviceServiceAccessRequestVariant4Service.EXEC
        RemoteDeviceAccessTarget.FS -> SetRemoteDeviceServiceAccessRequestVariant4Service.FS
        RemoteDeviceAccessTarget.FORWARD ->
            SetRemoteDeviceServiceAccessRequestVariant4Service.FORWARD
        RemoteDeviceAccessTarget.DESKTOP ->
            SetRemoteDeviceServiceAccessRequestVariant4Service.DESKTOP
        RemoteDeviceAccessTarget.RESOURCES ->
            SetRemoteDeviceServiceAccessRequestVariant4Service.RESOURCES
        RemoteDeviceAccessTarget.MAC -> SetRemoteDeviceServiceAccessRequestVariant4Service.MAC
    }
