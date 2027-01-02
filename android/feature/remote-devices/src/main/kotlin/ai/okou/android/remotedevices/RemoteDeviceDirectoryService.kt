package ai.okou.android.remotedevices

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.remotedevices.ComputerUseHostStatus
import ai.okou.android.api.generated.remotedevices.ComputerUseHostStatusStatus
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemConnectionsItem
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemConnectionsItemKind
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemResourcePolicy
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemResourcePolicyAction
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemServicesItem
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemServicesItemAction
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemServicesItemService
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemSharing
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemSharingVariant1
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemSharingVariant2
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemSharingVariant3
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemSoftware
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemSoftwareProduct
import ai.okou.android.api.generated.remotedevices.RemoteDeviceReleases
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPageLive
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.api.generated.remotedevices.RenameRemoteDeviceRequest
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant1
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant1Action
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant1ExpiresIn
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant1Service
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant2
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant2Action
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant2Service
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant3
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant3Action
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceServiceAccessRequestVariant3Service
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceSharingRequest
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceSharingRequestVariant1
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceSharingRequestVariant1Scope
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceSharingRequestVariant2
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceSharingRequestVariant2Scope
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceSharingRequestVariant3
import ai.okou.android.api.generated.remotedevices.SetRemoteDeviceSharingRequestVariant3Scope
import ai.okou.android.api.generated.remotedevices.UpdateRemoteDeviceRequest
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceResourcePolicy
import ai.okou.android.chat.RemoteDeviceServicePolicy
import java.text.Collator

interface RemoteDeviceWorkspaceResources {
    suspend fun orgMembers(): List<WorkspaceMemberSummary>

    suspend fun cloudComputersUsage(): CloudComputersUsage
}

interface RemoteDeviceDirectoryService {
    val sessions: ComputerSessionAccess?
        get() = null

    suspend fun syncComputers(since: Long?): RemoteDeviceSyncPage? = null

    suspend fun listDevices(): List<RemoteDeviceItem>

    suspend fun releases(): RemoteDeviceReleasesInfo

    suspend fun hostPresence(hostId: String): RemoteDeviceHostPresence

    suspend fun orgMembers(): List<WorkspaceMemberSummary>

    suspend fun cloudComputersUsage(): CloudComputersUsage

    suspend fun reverify() = Unit

    suspend fun setServiceAccess(
        deviceId: String,
        target: RemoteDeviceAccessTarget,
        choice: RemoteDevicePolicyChoice,
    )

    suspend fun setSharing(
        deviceId: String,
        audience: RemoteDeviceSharingAudience,
    )

    suspend fun renameDevice(deviceId: String, displayName: String): String

    suspend fun deleteDevice(deviceId: String, beforeWrite: () -> Unit)

    suspend fun updateDevice(deviceId: String, currentVersion: String)
}

/**
 * Canonical remote-device management service backed by [ApiTransport] and [RemoteDevicesApi],
 * receiving workspace-general reads via [RemoteDeviceWorkspaceResources] so
 * `:feature:remote-devices` stays decoupled from `:core:api`.
 */
class CanonicalRemoteDeviceDirectoryService(
    private val transport: ApiTransport,
    private val reverify: suspend () -> Unit,
    private val workspaceResources: RemoteDeviceWorkspaceResources,
) : RemoteDeviceDirectoryService {
    private val service = transport.createService<RemoteDevicesApi>()
    override val sessions: ComputerSessionAccess =
        CanonicalComputerSessionAccess(transport, service)

    override suspend fun syncComputers(since: Long?): RemoteDeviceSyncPage =
        transport.read(service) { syncRemoteDevices(it, since, queryLive = "1") }

    override suspend fun listDevices(): List<RemoteDeviceItem> =
        transport.read(service) { remoteDeviceDirectory(it) }.devices.map { it.toDetailItem() }

    override suspend fun releases(): RemoteDeviceReleasesInfo =
        transport.read(service) { remoteDeviceReleases(it) }.toDomain()

    override suspend fun hostPresence(hostId: String): RemoteDeviceHostPresence =
        transport.readHostPresence(service, hostId)

    override suspend fun orgMembers(): List<WorkspaceMemberSummary> =
        workspaceResources.orgMembers()

    override suspend fun cloudComputersUsage(): CloudComputersUsage =
        workspaceResources.cloudComputersUsage()

    override suspend fun reverify() {
        reverify.invoke()
    }

    override suspend fun setServiceAccess(
        deviceId: String,
        target: RemoteDeviceAccessTarget,
        choice: RemoteDevicePolicyChoice,
    ) {
        when (choice) {
            is RemoteDevicePolicyChoice.Allow -> {
                transport.writeNoContent(service) {
                    setRemoteDeviceServiceAccess(
                        it,
                        deviceId,
                        SetRemoteDeviceServiceAccessRequestVariant1(
                            service = target.toAllowService(),
                            action = SetRemoteDeviceServiceAccessRequestVariant1Action.ALLOW,
                            expiresIn = choice.duration.toWireExpiresIn(),
                        ),
                    )
                }
            }
            RemoteDevicePolicyChoice.Deny -> {
                transport.writeNoContent(service) {
                    setRemoteDeviceServiceAccess(
                        it,
                        deviceId,
                        SetRemoteDeviceServiceAccessRequestVariant2(
                            service = target.toDenyService(),
                            action = SetRemoteDeviceServiceAccessRequestVariant2Action.DENY,
                        ),
                    )
                }
            }
            RemoteDevicePolicyChoice.Ask -> {
                transport.writeNoContent(service) {
                    setRemoteDeviceServiceAccess(
                        it,
                        deviceId,
                        SetRemoteDeviceServiceAccessRequestVariant3(
                            service = target.toAskService(),
                            action = SetRemoteDeviceServiceAccessRequestVariant3Action.ASK,
                        ),
                    )
                }
            }
            RemoteDevicePolicyChoice.StopNetwork -> {
                transport.writeNoContent(service) {
                    setRemoteDeviceServiceAccess(
                        it,
                        deviceId,
                        SetRemoteDeviceServiceAccessRequestVariant3(
                            service = SetRemoteDeviceServiceAccessRequestVariant3Service.FORWARD,
                            action = SetRemoteDeviceServiceAccessRequestVariant3Action.ASK,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun setSharing(
        deviceId: String,
        audience: RemoteDeviceSharingAudience,
    ) {
        val body: SetRemoteDeviceSharingRequest =
            when (audience) {
                RemoteDeviceSharingAudience.Private ->
                    SetRemoteDeviceSharingRequestVariant1(
                        scope = SetRemoteDeviceSharingRequestVariant1Scope.PRIVATE,
                    )
                RemoteDeviceSharingAudience.Organization ->
                    SetRemoteDeviceSharingRequestVariant2(
                        scope = SetRemoteDeviceSharingRequestVariant2Scope.ORGANIZATION,
                    )
                is RemoteDeviceSharingAudience.Members ->
                    SetRemoteDeviceSharingRequestVariant3(
                        scope = SetRemoteDeviceSharingRequestVariant3Scope.MEMBERS,
                        userIds = audience.userIds,
                    )
            }
        transport.writeNoContent(service) { setRemoteDeviceSharing(it, deviceId, body) }
    }

    override suspend fun renameDevice(deviceId: String, displayName: String): String =
        transport
            .write(service) {
                renameRemoteDevice(it, deviceId, RenameRemoteDeviceRequest(displayName))
            }
            .displayName

    override suspend fun deleteDevice(deviceId: String, beforeWrite: () -> Unit) {
        transport.writeNoContent(service) {
            beforeWrite()
            deleteRemoteDevice(it, deviceId)
        }
    }

    override suspend fun updateDevice(deviceId: String, currentVersion: String) {
        transport.sendWrite(service, success = 202, renewOnUnauthorized = false) {
            updateRemoteDevice(it, deviceId, UpdateRemoteDeviceRequest(currentVersion))
        }
    }
}

// Only current server rows can supply a connection or a policy. Shared names
// belong to the live response and are never saved with the personal cursor.
internal fun RemoteDeviceSyncPageLive.devicesFor(
    rows: List<SavedComputer>,
): List<RemoteDeviceItem> {
    val access = owned.associateBy { it.id }
    val mine = rows.mapNotNull { row ->
        val device = access[row.id] ?: return@mapNotNull null
        RemoteDeviceDirectoryDevicesItem(
                id = row.id,
                displayName = row.displayName,
                accessAllowed = device.accessAllowed,
                accessExpiresAt = device.accessExpiresAt,
                connections =
                    device.connections.map {
                        RemoteDeviceDirectoryDevicesItemConnectionsItem(
                            id = it.id,
                            kind = it.kind,
                            displayName = row.displayName,
                            lastSeenAt = it.lastSeenAt,
                            supportsTerminal = it.supportsTerminal,
                            supportsRemoteDesktop = it.supportsRemoteDesktop,
                        )
                    },
                accessDurations = device.accessDurations,
                sharing = device.sharing,
                lastAccessedAt = device.lastAccessedAt,
                managed = device.managed,
                ownerAccess = device.ownerAccess,
                unifiedAccess = device.unifiedAccess,
                batchAccess = device.batchAccess,
                serviceSessions = device.serviceSessions,
                supportsTunnelV3 = device.supportsTunnelV3,
                supportsResources = device.supportsResources,
                services = device.services,
                software = device.software,
                resourcePolicy = device.resourcePolicy,
            )
            .toDetailItem()
    }
    val names = Collator.getInstance()
    return (mine + shared.map { it.toDetailItem() }).sortedWith(
        compareBy(names) { device: RemoteDeviceItem -> device.displayName }.thenBy { it.id },
    )
}

internal val RemoteDeviceDirectoryDevicesItem.isAndroidHost: Boolean
    get() = connections.any {
        it.kind == RemoteDeviceDirectoryDevicesItemConnectionsItemKind.ANDROID
    }

private fun RemoteDeviceDirectoryDevicesItem.toDetailItem(): RemoteDeviceItem =
    RemoteDeviceItem(
        id = id,
        displayName = displayName,
        connections = connections.map(RemoteDeviceDirectoryDevicesItemConnectionsItem::toDomain),
        accessDurations = accessDurations,
        sharing = sharing?.toDomain(),
        sharedWithMe = sharedWithMe == true,
        lastAccessedAt = parseRemoteDeviceInstant(lastAccessedAt),
        managed = managed != null,
        ownerAccess = ownerAccess == true,
        unifiedAccess = unifiedAccess == true,
        batchAccess = batchAccess == true,
        serviceSessions = serviceSessions == true,
        supportsTunnelV3 = supportsTunnelV3 == true,
        supportsResources = supportsResources == true,
        isAndroidHost = isAndroidHost,
        services = services?.map { it.toPolicy() },
        software = software?.toDomain(),
        resourcePolicy = resourcePolicy?.toPolicy(),
    )

private fun RemoteDeviceDirectoryDevicesItemConnectionsItem.toDomain(): RemoteDeviceConnectionInfo =
    RemoteDeviceConnectionInfo(
        id = id,
        displayName = displayName,
        lastSeenAt = lastSeenAt,
        supportsTerminal = supportsTerminal == true,
        supportsRemoteDesktop = supportsRemoteDesktop == true,
    )

private fun RemoteDeviceDirectoryDevicesItemSharing.toDomain(): RemoteDeviceSharingAudience =
    when (this) {
        is RemoteDeviceDirectoryDevicesItemSharingVariant1 -> RemoteDeviceSharingAudience.Private
        is RemoteDeviceDirectoryDevicesItemSharingVariant2 ->
            RemoteDeviceSharingAudience.Organization
        is RemoteDeviceDirectoryDevicesItemSharingVariant3 ->
            RemoteDeviceSharingAudience.Members(userIds)
    }

private fun RemoteDeviceDirectoryDevicesItemSoftware.toDomain(): RemoteDeviceSoftwareInfo =
    RemoteDeviceSoftwareInfo(
        product =
            when (product) {
                RemoteDeviceDirectoryDevicesItemSoftwareProduct.DESKTOP ->
                    RemoteDeviceSoftwareProduct.DESKTOP
                RemoteDeviceDirectoryDevicesItemSoftwareProduct.NODE ->
                    RemoteDeviceSoftwareProduct.NODE
            },
        version = version,
        supportsRemoteUpdate = supportsRemoteUpdate,
    )

internal fun RemoteDeviceDirectoryDevicesItemServicesItem.toPolicy(): RemoteDeviceServicePolicy =
    RemoteDeviceServicePolicy(
        service =
            when (service) {
                RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC ->
                    RemoteDevicePolicyService.EXEC
                RemoteDeviceDirectoryDevicesItemServicesItemService.FS ->
                    RemoteDevicePolicyService.FS
                RemoteDeviceDirectoryDevicesItemServicesItemService.FORWARD ->
                    RemoteDevicePolicyService.FORWARD
                RemoteDeviceDirectoryDevicesItemServicesItemService.DESKTOP ->
                    RemoteDevicePolicyService.DESKTOP
            },
        action =
            when (action) {
                RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK ->
                    RemoteDevicePolicyAction.ASK
                RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW ->
                    RemoteDevicePolicyAction.ALLOW
                RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY ->
                    RemoteDevicePolicyAction.DENY
            },
        expiresAt = expiresAt,
    )

internal fun RemoteDeviceDirectoryDevicesItemResourcePolicy.toPolicy(): RemoteDeviceResourcePolicy =
    RemoteDeviceResourcePolicy(
        action =
            when (action) {
                RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK ->
                    RemoteDevicePolicyAction.ASK
                RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW ->
                    RemoteDevicePolicyAction.ALLOW
                RemoteDeviceDirectoryDevicesItemResourcePolicyAction.DENY ->
                    RemoteDevicePolicyAction.DENY
            },
        expiresAt = expiresAt,
    )

private fun RemoteDeviceReleases.toDomain(): RemoteDeviceReleasesInfo =
    RemoteDeviceReleasesInfo(desktop = desktop, node = node)

internal suspend fun ApiTransport.readHostPresence(
    service: ApiTransport.Service<RemoteDevicesApi>,
    hostId: String,
): RemoteDeviceHostPresence = read(service) { computerUseHost(it, hostId) }.toPresence()

private fun ComputerUseHostStatus.toPresence(): RemoteDeviceHostPresence =
    RemoteDeviceHostPresence(
        state =
            when (status) {
                ComputerUseHostStatusStatus.ONLINE -> RemoteDeviceHostLiveState.Online
                ComputerUseHostStatusStatus.OFFLINE -> RemoteDeviceHostLiveState.Offline
            },
        lastSeenAt = lastSeenAt,
        osVersion = osVersion,
    )

private fun RemoteDeviceDuration.toWireExpiresIn():
    SetRemoteDeviceServiceAccessRequestVariant1ExpiresIn =
    when (this) {
        RemoteDeviceDuration.HOUR_1 -> SetRemoteDeviceServiceAccessRequestVariant1ExpiresIn.VALUE_1H
        RemoteDeviceDuration.HOURS_24 ->
            SetRemoteDeviceServiceAccessRequestVariant1ExpiresIn.VALUE_24H
        RemoteDeviceDuration.DAYS_7 -> SetRemoteDeviceServiceAccessRequestVariant1ExpiresIn.VALUE_7D
        RemoteDeviceDuration.DAYS_14 ->
            SetRemoteDeviceServiceAccessRequestVariant1ExpiresIn.VALUE_14D
        RemoteDeviceDuration.DAYS_30 ->
            SetRemoteDeviceServiceAccessRequestVariant1ExpiresIn.VALUE_30D
        RemoteDeviceDuration.ALWAYS -> SetRemoteDeviceServiceAccessRequestVariant1ExpiresIn.ALWAYS
    }

private fun RemoteDeviceAccessTarget.toAllowService():
    SetRemoteDeviceServiceAccessRequestVariant1Service =
    when (this) {
        RemoteDeviceAccessTarget.CONTROL ->
            SetRemoteDeviceServiceAccessRequestVariant1Service.CONTROL
        RemoteDeviceAccessTarget.EXEC -> SetRemoteDeviceServiceAccessRequestVariant1Service.EXEC
        RemoteDeviceAccessTarget.FS -> SetRemoteDeviceServiceAccessRequestVariant1Service.FS
        RemoteDeviceAccessTarget.FORWARD ->
            SetRemoteDeviceServiceAccessRequestVariant1Service.FORWARD
        RemoteDeviceAccessTarget.DESKTOP ->
            SetRemoteDeviceServiceAccessRequestVariant1Service.DESKTOP
        RemoteDeviceAccessTarget.RESOURCES ->
            SetRemoteDeviceServiceAccessRequestVariant1Service.RESOURCES
        RemoteDeviceAccessTarget.MAC -> SetRemoteDeviceServiceAccessRequestVariant1Service.MAC
    }

private fun RemoteDeviceAccessTarget.toDenyService():
    SetRemoteDeviceServiceAccessRequestVariant2Service =
    when (this) {
        RemoteDeviceAccessTarget.CONTROL ->
            SetRemoteDeviceServiceAccessRequestVariant2Service.CONTROL
        RemoteDeviceAccessTarget.EXEC -> SetRemoteDeviceServiceAccessRequestVariant2Service.EXEC
        RemoteDeviceAccessTarget.FS -> SetRemoteDeviceServiceAccessRequestVariant2Service.FS
        RemoteDeviceAccessTarget.FORWARD ->
            SetRemoteDeviceServiceAccessRequestVariant2Service.FORWARD
        RemoteDeviceAccessTarget.DESKTOP ->
            SetRemoteDeviceServiceAccessRequestVariant2Service.DESKTOP
        RemoteDeviceAccessTarget.RESOURCES ->
            SetRemoteDeviceServiceAccessRequestVariant2Service.RESOURCES
        RemoteDeviceAccessTarget.MAC -> SetRemoteDeviceServiceAccessRequestVariant2Service.MAC
    }

private fun RemoteDeviceAccessTarget.toAskService():
    SetRemoteDeviceServiceAccessRequestVariant3Service =
    when (this) {
        RemoteDeviceAccessTarget.CONTROL ->
            SetRemoteDeviceServiceAccessRequestVariant3Service.CONTROL
        RemoteDeviceAccessTarget.EXEC -> SetRemoteDeviceServiceAccessRequestVariant3Service.EXEC
        RemoteDeviceAccessTarget.FS -> SetRemoteDeviceServiceAccessRequestVariant3Service.FS
        RemoteDeviceAccessTarget.FORWARD ->
            SetRemoteDeviceServiceAccessRequestVariant3Service.FORWARD
        RemoteDeviceAccessTarget.DESKTOP ->
            SetRemoteDeviceServiceAccessRequestVariant3Service.DESKTOP
        RemoteDeviceAccessTarget.RESOURCES ->
            SetRemoteDeviceServiceAccessRequestVariant3Service.RESOURCES
        RemoteDeviceAccessTarget.MAC -> SetRemoteDeviceServiceAccessRequestVariant3Service.MAC
    }
