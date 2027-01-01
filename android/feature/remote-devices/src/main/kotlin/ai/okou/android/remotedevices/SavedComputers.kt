package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.cache.WorkspaceSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The workspace lease owns the file. The directory model serializes reads for both consumers. */
class SavedComputers(
    private val ownerId: String,
    private val workspaceId: String,
    private val cache: WorkspaceSnapshot,
) {
    private val serializer = RemoteDeviceSyncPage.serializer()

    private fun RemoteDeviceSyncPage.forMember() =
        userId == ownerId && orgId == workspaceId && throughSeq >= 0

    private fun RemoteDeviceSyncPage.applyChanges(
        previous: RemoteDeviceSyncPage?,
    ): RemoteDeviceSyncPage {
        if (!forMember() || (reset && more)) throw ApiFailure.IncompatibleResponse()
        // A complete reset can repair a cursor ahead of the server.
        if (reset) return copy(live = null)
        if (previous == null || throughSeq < previous.throughSeq) {
            throw ApiFailure.IncompatibleResponse()
        }
        if (throughSeq == previous.throughSeq) {
            // An empty response can confirm a saved checkpoint, never a partial replay.
            if (previous.more || more || upserts.isNotEmpty() || deletes.isNotEmpty()) {
                throw ApiFailure.IncompatibleResponse()
            }
            return previous
        }
        val rows = previous.upserts.associateBy { it.id }.toMutableMap()
        deletes.forEach(rows::remove)
        upserts.associateByTo(rows) { it.id }
        return copy(
            reset = true,
            upserts = rows.values.toList(),
            deletes = emptyList(),
            live = null,
        )
    }

    private fun RemoteDeviceSyncPage.titles() = upserts.map {
        SavedComputer(it.id, it.displayName, it.osVersion)
    }

    internal suspend fun clear() {
        // Finish an accepted eviction even if the screen closes while waiting for the file lock.
        // The lease still checks ownership. A cancelled sync must not proceed to list devices.
        withContext(NonCancellable) { cache.write(serializer, null) }
        currentCoroutineContext().ensureActive()
    }

    internal suspend fun read(
        service: RemoteDeviceDirectoryService,
        authorized: () -> Boolean,
        publish: (List<SavedComputer>) -> Unit,
    ): List<RemoteDeviceItem>? {
        val saved = cache.read(serializer)?.takeIf { it.reset && !it.more && it.forMember() }
        if (saved != null) publish(saved.titles())
        var checkpoint = saved
        try {
            while (true) {
                val page = service.syncComputers(checkpoint?.throughSeq) ?: return null
                currentCoroutineContext().ensureActive()
                if (!authorized()) throw CancellationException()
                val next = page.applyChanges(checkpoint)
                if (!page.more) {
                    if (next !== saved) cache.write(serializer, next)
                    val rows = next.titles()
                    publish(rows)
                    return page.live?.devicesFor(rows)
                }
                checkpoint = next
            }
        } catch (error: ApiFailure.Http) {
            if (error.status != 404) throw error
            currentCoroutineContext().ensureActive()
            publish(emptyList())
            clear()
            return null
        }
    }
}
