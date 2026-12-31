package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.chat.ChatCacheStore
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
    cache: ChatCacheStore.Lease,
    features: WorkspaceFeatureSwitches,
    authorized: () -> Boolean,
    publish: (List<SavedComputer>) -> Unit,
): List<RemoteDeviceItem> {
    val serializer = RemoteDeviceSyncPage.serializer()
    val saved =
        cache.readComputers(serializer)?.takeIf { it.reset && !it.more && it.forMember(identity) }
    val key = "remoteDeviceLocalSync"
    val enabled = features.snapshot.value[key]
    if (enabled != false && saved != null) publish(saved.titles())
    suspend fun clear() {
        publish(emptyList())
        cache.writeComputers(serializer, null)
    }
    suspend fun sync(): List<RemoteDeviceItem>? {
        if (!(enabled ?: (key in features.read()))) {
            if (saved != null) clear()
            return null
        }
        var checkpoint = saved
        while (true) {
            val page = service.syncComputers(checkpoint?.throughSeq) ?: return null
            currentCoroutineContext().ensureActive()
            if (!authorized()) throw CancellationException()
            val next = page.applyChanges(checkpoint, identity)
            if (!page.more) {
                if (next !== saved) cache.writeComputers(serializer, next)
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
