package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Shared by the workspace and conversation catalogs for one authorized session. */
class ArtifactActions
internal constructor(
    private val owner: ArtifactCatalogModel,
    private val onUnavailable: (Set<String>) -> Unit,
) {
    private data class Status(val favorite: Boolean, val revision: Long)

    private enum class Write {
        Add,
        Remove,
        Delete,
    }

    private val catalogs = mutableSetOf<ArtifactCatalogModel>()
    private val statuses = mutableStateMapOf<String, Status>()
    private val pending = mutableStateMapOf<String, Write>()
    private var revision = 0L
    private var generation = 0L

    internal fun attach(catalog: ArtifactCatalogModel) {
        catalogs.add(catalog)
    }

    internal fun detach(catalog: ArtifactCatalogModel) {
        catalogs.remove(catalog)
        if (catalog === owner) clear()
    }

    internal fun clear() {
        generation++
        statuses.clear()
        pending.clear()
    }

    internal fun favorite(item: ArtifactItem): Boolean? =
        when (pending[item.id]) {
            Write.Add -> true
            Write.Remove -> false
            else -> statuses[item.id]?.favorite ?: true.takeIf { item.favoritedAt != null }
        }

    internal fun busy(id: String) = id in pending

    internal fun deleting(id: String) = pending[id] == Write.Delete

    private fun current(ticket: Long) = generation == ticket && owner.isAuthorized()

    private fun record(id: String, value: Boolean, read: Long) {
        if (!busy(id) && (statuses[id]?.revision ?: 0) <= read) {
            statuses[id] = Status(value, read)
        }
    }

    internal fun pageLoaded(page: ArtifactPage, favorites: Boolean) {
        val read = ++revision
        val ticket = generation
        val ids = page.items.map { it.id }
        // Keep status metadata only for retained pages, previews and active operations.
        val retained = catalogs.flatMapTo(mutableSetOf()) { it.retainedArtifactIds() }
        statuses.keys.removeAll { it !in retained && !busy(it) }
        if (favorites) {
            ids.forEach { record(it, true, read) }
            return
        }
        ids.chunked(200).forEach { batch ->
            owner.scope.launch {
                try {
                    val result =
                        retryArtifactOperation(canRetry = { current(ticket) }) {
                            owner.service.favoriteStatus(batch)
                        }
                    if (!current(ticket)) return@launch
                    batch.forEach { id -> result[id]?.let { record(id, it, read) } }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Status is optional for display. Opening the menu can retry it.
                    if (current(ticket)) owner.handleSessionFailure(error)
                }
            }
        }
    }

    internal fun invalidateUnavailableFavorites(
        page: ArtifactPage,
        refreshed: ArtifactCatalogModel?,
    ) {
        val unavailable =
            page.items.mapNotNullTo(mutableSetOf()) {
                if (it.kind == ArtifactKind.Unavailable) it.id else null
            }
        if (unavailable.isNotEmpty()) invalidate(unavailable, refreshed = refreshed)
    }

    private fun invalidate(
        ids: Set<String>,
        refreshed: ArtifactCatalogModel? = null,
    ) {
        owner.linkEditors.evictArtifacts(ids)
        catalogs.forEach { it.invalidateArtifacts(ids, restart = it !== refreshed) }
        onUnavailable(ids)
    }

    // Capture the records before the request. A later visit can reuse the same URL.
    internal fun beginLinkLookup(source: ArtifactLinkSource): (String) -> Unit {
        val read = ++revision
        val previews = catalogs.flatMapTo(mutableSetOf()) { it.previewStore.identitiesFor(source) }
        return { id -> previews.forEach { it.confirm(id, read) } }
    }

    internal suspend fun favoriteInfo(id: String): ArtifactInfo {
        val ticket = generation
        try {
            return owner.service.favoriteInfo(id)
        } catch (error: ApiFailure.Http) {
            currentCoroutineContext().ensureActive()
            if (current(ticket) && (error.status == 403 || error.status == 404)) {
                invalidate(setOf(id))
            }
            throw error
        }
    }

    /** Only canonical links or authorized catalog rows can reach this lookup. */
    internal suspend fun resolve(item: ArtifactItem, link: String?): ArtifactItem {
        val ticket = generation
        val read = ++revision
        val previews = link?.let { url ->
            catalogs.flatMapTo(mutableSetOf()) { it.previewStore.identitiesFor(url) }
        }
        val resolved = link?.let { owner.service.resolveFavorite(it) }
        val id = resolved?.artifactId ?: item.id
        val status =
            resolved?.favorited ?: favorite(item) ?: owner.service.favoriteStatus(listOf(id))[id]
        currentCoroutineContext().ensureActive()
        if (!current(ticket)) throw CancellationException()
        if (status == null) throw ApiFailure.IncompatibleResponse()
        // The next detail read can already report lost access.
        previews?.forEach { it.confirm(id, read) }
        record(id, status, read)
        if (item.isOwner != null || item.kind == ArtifactKind.Unavailable) return item
        val target = favoriteInfo(id).item
        currentCoroutineContext().ensureActive()
        if (!current(ticket)) throw CancellationException()
        return target
    }

    internal fun setFavorite(item: ArtifactItem, value: Boolean, onFailure: () -> Unit) {
        if (favorite(item) != !value || (value && item.kind == ArtifactKind.Unavailable)) return
        write(item.id, if (value) Write.Add else Write.Remove, onFailure)
    }

    internal fun delete(item: ArtifactItem, onFailure: () -> Unit) {
        if (item.isOwner != true) return
        write(item.id, Write.Delete, onFailure)
    }

    private fun write(id: String, action: Write, onFailure: () -> Unit) {
        val ticket = generation
        if (!current(ticket) || busy(id)) return
        pending[id] = action
        owner.scope.launch {
            try {
                if (action == Write.Delete) owner.service.delete(id)
                else owner.service.setFavorite(id, action == Write.Add)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (current(ticket)) {
                    owner.handleSessionFailure(error)
                    onFailure()
                }
                return@launch
            } finally {
                if (generation == ticket) pending.remove(id)
            }
            if (!current(ticket)) return@launch
            if (action == Write.Delete) {
                invalidate(setOf(id))
            } else {
                val added = action == Write.Add
                statuses[id] = Status(added, ++revision)
                catalogs.forEach { it.favoriteChanged(id, added) }
            }
        }
    }
}
