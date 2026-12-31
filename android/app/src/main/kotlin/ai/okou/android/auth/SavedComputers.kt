package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.SavedComputer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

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
    if (reset) return this
    if (previous == null) throw ApiFailure.IncompatibleResponse()
    if (throughSeq == previous.throughSeq) return previous
    val rows = previous.upserts.associateBy { it.id }.toMutableMap()
    deletes.forEach(rows::remove)
    upserts.associateByTo(rows) { it.id }
    return copy(reset = true, upserts = rows.values.toList(), deletes = emptyList())
}

internal suspend fun observeSavedComputers(
    model: RemoteDeviceDirectoryModel,
    identity: WorkspaceIdentity,
    cache: ChatCacheStore.Lease,
    features: WorkspaceFeatureSwitches,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
) {
    val serializer = RemoteDeviceSyncPage.serializer()
    var snapshot =
        cache.readComputers(serializer)?.takeIf { it.reset && !it.more && it.forMember(identity) }
    fun publish() {
        model.showSavedComputers(
            snapshot?.upserts.orEmpty().map { SavedComputer(it.id, it.displayName, it.osVersion) },
        )
    }
    suspend fun clear() {
        snapshot = null
        publish()
        cache.writeComputers(serializer, null)
    }
    // The workspace already owns switch loading. Restore during a cold offline
    // start only if this member previously synced with the switch enabled.
    features.snapshot
        .map { it["remoteDeviceLocalSync"] }
        .distinctUntilChanged()
        .collectLatest { enabled ->
            if (!authorized()) return@collectLatest
            if (enabled == false) {
                if (snapshot != null) clear()
                return@collectLatest
            }
            publish()
            if (enabled != true) return@collectLatest
            model.computerRefreshes.collect {
                if (!authorized()) return@collect
                try {
                    var next = snapshot
                    do {
                        val page = model.readComputerChanges(next?.throughSeq) ?: return@collect
                        next = page.applyChanges(next, identity)
                    } while (page.more)
                    if (next !== snapshot && authorized()) {
                        cache.writeComputers(serializer, next)
                        snapshot = next
                        publish()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error.isAuthorizationLostOrNotFound()) clear()
                    onFailure(error)
                }
            }
        }
}
