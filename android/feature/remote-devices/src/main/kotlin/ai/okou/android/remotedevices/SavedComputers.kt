package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SyncFrontierStore
import ai.okou.android.api.generated.SyncFrontierStreamAction
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemConnectionsItemKind as HostKind
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPageUpsertsItem
import ai.okou.android.cache.WorkspaceSnapshot
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The workspace lease owns the file. The directory model serializes reads for both consumers. */
class SavedComputers(
    private val ownerId: String,
    private val workspaceId: String,
    private val cache: WorkspaceSnapshot,
    private val frontier: SyncFrontierStore? = null,
) {
    private val serializer = RemoteDeviceSyncPage.serializer()
    // Confirmed mutations can overlap a picker read. Serialize only local snapshot access.
    private val lock = Mutex()
    private var revision = 0L
    private var canRestore = true

    suspend fun cachedCursor(): Long? = lock.withLock { load()?.throughSeq }

    private fun RemoteDeviceSyncPage.forMember() =
        userId == ownerId && orgId == workspaceId && throughSeq >= 0

    private fun RemoteDeviceSyncPage.applyChanges(
        previous: RemoteDeviceSyncPage?,
    ): RemoteDeviceSyncPage {
        if (!forMember() || (reset && more)) throw ApiFailure.IncompatibleResponse()
        // A complete reset can repair a cursor ahead of the server.
        if (reset) return this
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
        return copy(reset = true, upserts = rows.values.toList(), deletes = emptyList())
    }

    // Opt in to persisted fields so new API fields stay transient by default.
    private fun RemoteDeviceSyncPage.forStorage() =
        RemoteDeviceSyncPage(
            userId = userId,
            orgId = orgId,
            reset = reset,
            throughSeq = throughSeq,
            more = more,
            upserts =
                upserts.map { row ->
                    RemoteDeviceSyncPageUpsertsItem(
                        id = row.id,
                        displayName = row.displayName,
                        hostKind = row.hostKind,
                        appVersion = row.appVersion,
                        osVersion = row.osVersion,
                        supportedCapabilities = row.supportedCapabilities,
                    )
                },
            deletes = deletes,
        )

    private fun RemoteDeviceSyncPage.titles() = upserts.map { row ->
        when (row.hostKind) {
            HostKind.ANDROID -> SavedComputer(row.id, row.displayName, isAndroidHost = true)
            HostKind.DESKTOP ->
                SavedComputer(
                    row.id,
                    row.displayName,
                    product = RemoteDeviceSoftwareProduct.DESKTOP,
                )
            HostKind.STANDALONE ->
                SavedComputer(row.id, row.displayName, product = RemoteDeviceSoftwareProduct.NODE)
        }
    }

    private suspend fun load() =
        if (canRestore) cache.read(serializer)?.takeIf { it.reset && !it.more && it.forMember() }
        else null

    private suspend fun write(snapshot: RemoteDeviceSyncPage?) {
        try {
            cache.write(serializer, snapshot)
            canRestore = true
        } catch (_: IOException) {
            // Keep the server result or denial. A failed replacement or deletion can leave
            // the previous file readable until the next successful write.
            canRestore = false
            currentCoroutineContext().ensureActive()
        }
    }

    internal suspend fun clear() {
        // Finish an accepted eviction even if the screen closes while waiting for the file lock.
        // The lease still checks ownership. A cancelled sync must not proceed to list devices.
        withContext(NonCancellable) { lock.withLock { write(null) } }
        currentCoroutineContext().ensureActive()
    }

    /** A null name removes a confirmed deletion or unlink. Only sync advances the cursor. */
    internal suspend fun updateTitle(deviceId: String, displayName: String?) = lock.withLock {
        revision++
        val saved = load()
        if (saved == null) {
            // A temporarily unreadable file could still contain the previous title.
            canRestore = false
            return@withLock
        }
        val rows =
            saved.upserts.mapNotNull { row ->
                when {
                    row.id != deviceId -> row
                    displayName == null -> null
                    else -> row.copy(displayName = displayName)
                }
            }
        if (rows != saved.upserts) write(saved.copy(upserts = rows).forStorage())
    }

    internal suspend fun read(
        service: RemoteDeviceDirectoryService,
        authorized: () -> Boolean,
        publish: (List<SavedComputer>) -> Unit,
    ): List<RemoteDeviceItem>? {
        try {
            while (true) {
                val (readRevision, saved) =
                    lock.withLock {
                        val page = load()
                        if (page != null) publish(page.titles())
                        revision to page
                    }
                // The frontier producer needs cachedCursor() before it can release this reader.
                val decision = frontier?.takeDevices()
                if (
                    decision?.action == SyncFrontierStreamAction.UPTODATE &&
                        saved != null &&
                        saved.upserts.isEmpty()
                ) {
                    // The cursor covers only owned devices. The caller still needs live shares.
                    return null
                }
                var checkpoint = saved
                var page: RemoteDeviceSyncPage
                var next: RemoteDeviceSyncPage
                do {
                    page = service.syncComputers(checkpoint?.throughSeq) ?: return null
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) throw CancellationException()
                    next = page.applyChanges(checkpoint)
                    checkpoint = next
                } while (page.more)
                val complete = next.forStorage()
                val rows = complete.titles()
                lock.withLock {
                    // A picker read that crossed a confirmation must replay the corrected snapshot.
                    if (revision != readRevision) continue
                    if (complete != saved) write(complete)
                    publish(rows)
                }
                return page.live?.devicesFor(rows)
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
