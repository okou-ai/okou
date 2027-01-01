package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SyncFrontierStore
import ai.okou.android.api.generated.SyncFrontierStreamAction
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.SavedComputer
import ai.okou.android.remotedevices.devicesFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun RemoteDeviceSyncPage.forMember(identity: WorkspaceIdentity): Boolean =
    userId == identity.userId && orgId == identity.workspaceId && throughSeq >= 0

internal fun RemoteDeviceSyncPage.applyChanges(
    previous: RemoteDeviceSyncPage?,
    identity: WorkspaceIdentity,
): RemoteDeviceSyncPage {
    if (
        !forMember(identity) ||
            previous?.forMember(identity) == false ||
            (reset && more) ||
            (!reset &&
                (previous == null ||
                    throughSeq < previous.throughSeq ||
                    (throughSeq == previous.throughSeq &&
                        (more || upserts.isNotEmpty() || deletes.isNotEmpty()))))
    ) {
        throw ApiFailure.IncompatibleResponse()
    }
    if (reset) return copy(live = null)
    if (previous == null) throw ApiFailure.IncompatibleResponse()
    if (throughSeq == previous.throughSeq) return previous
    val rows = previous.upserts.associateBy { it.id }.toMutableMap()
    deletes.forEach(rows::remove)
    upserts.associateByTo(rows) { it.id }
    return copy(reset = true, upserts = rows.values.toList(), deletes = emptyList(), live = null)
}

private fun RemoteDeviceSyncPage.titles() = upserts.map {
    SavedComputer(it.id, it.displayName, it.osVersion)
}

// CoalescedRead owns this entire operation, including cancellation on replacement.
internal suspend fun readComputerDirectory(
    service: RemoteDeviceDirectoryService,
    identity: WorkspaceIdentity,
    cache: WorkspaceSnapshot,
    authorized: () -> Boolean,
    publish: (List<SavedComputer>) -> Unit,
    frontier: SyncFrontierStore? = null,
): List<RemoteDeviceItem> {
    val serializer = RemoteDeviceSyncPage.serializer()
    val saved = cache.read(serializer)?.takeIf { it.reset && !it.more && it.forMember(identity) }
    if (saved != null) publish(saved.titles())
    val decision = frontier?.takeDevices()
    if (
        decision?.action == SyncFrontierStreamAction.UPTODATE &&
            saved != null &&
            saved.upserts.isEmpty()
    ) {
        return emptyList()
    }
    suspend fun clear() {
        publish(emptyList())
        cache.write(serializer, null)
    }
    suspend fun sync(): List<RemoteDeviceItem>? {
        var checkpoint = saved
        while (true) {
            val page = service.syncComputers(checkpoint?.throughSeq) ?: return null
            currentCoroutineContext().ensureActive()
            if (!authorized()) throw CancellationException()
            val next = page.applyChanges(checkpoint, identity)
            if (!page.more) {
                if (next !== saved) cache.write(serializer, next)
                val rows = next.titles()
                publish(rows)
                // Installed APIs may not understand the live projection yet.
                return page.live?.devicesFor(rows)
            }
            checkpoint = next
        }
    }
    val current =
        try {
            sync()
        } catch (error: ApiFailure) {
            if (error.isAuthorizationLostOrNotFound()) clear()
            if (error !is ApiFailure.Http || error.status != 404) throw error
            null
        }
    return current ?: service.listDevices()
}
