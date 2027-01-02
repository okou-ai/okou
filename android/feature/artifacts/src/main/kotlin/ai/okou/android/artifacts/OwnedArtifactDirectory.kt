package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant1
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Category
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavorites
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavoritesUpsertsItem
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import ai.okou.android.cache.WorkspaceSnapshot
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

// Keep the existing on-disk page shape. An add receipt confirms the ID but has no timestamp.
@Serializable
internal data class ArtifactCheckpoint(
    val userId: String,
    val orgId: String,
    val throughSeq: Long,
    val upserts: List<ArtifactSyncPageUpsertsItem>,
    val favorites: ArtifactSyncPageFavorites? = null,
    val addedFavorites: List<String> = emptyList(),
    @Required val reset: Boolean = true,
    @Required val more: Boolean = false,
    @Required val deletes: List<String> = emptyList(),
) {
    fun canRestore(owner: String, workspace: String): Boolean =
        userId == owner &&
            orgId == workspace &&
            reset &&
            !more &&
            favorites?.let { it.reset && !it.more } != false

    fun delete(id: String) = copy(upserts = upserts.filterNot { it.id == id })

    fun setFavorite(id: String, added: Boolean): ArtifactCheckpoint {
        // Realtime can deliver the timestamp before the command returns.
        if (added) {
            if (favorites?.upserts?.any { it.artifactId == id } == true) return this
            return copy(addedFavorites = listOf(id) + (addedFavorites - id))
        }
        return copy(
            favorites =
                favorites?.copy(upserts = favorites.upserts.filterNot { it.artifactId == id }),
            addedFavorites = addedFavorites - id,
        )
    }
}

/** Only a complete checkpoint is published. The API coalesces repeated writes in each page. */
internal fun ArtifactSyncPage.applyTo(
    previous: ArtifactCheckpoint?,
    owner: String,
    workspace: String,
): ArtifactCheckpoint {
    if (
        userId != owner ||
            orgId != workspace ||
            (previous != null && (previous.userId != owner || previous.orgId != workspace)) ||
            throughSeq < 0 ||
            (!reset &&
                (previous == null ||
                    throughSeq < previous.throughSeq ||
                    (throughSeq == previous.throughSeq &&
                        (more || upserts.isNotEmpty() || deletes.isNotEmpty()))))
    ) {
        throw ApiFailure.IncompatibleResponse()
    }
    val changes = favorites ?: throw ApiFailure.IncompatibleResponse()
    val relations = changes.applyTo(previous?.favorites)
    val added = previous?.addedFavorites.orEmpty()
    val remaining =
        if (changes.reset || added.isEmpty()) emptyList()
        else
            added -
                changes.deletes.toSet() -
                changes.upserts.mapTo(mutableSetOf()) { it.artifactId }
    if (!reset && previous != null && previous.throughSeq == throughSeq) {
        return if (relations === previous.favorites) previous
        else previous.copy(favorites = relations, addedFavorites = remaining)
    }
    val rows = linkedMapOf<String, ArtifactSyncPageUpsertsItem>()
    if (!reset) previous?.upserts?.associateByTo(rows) { it.id }
    deletes.forEach(rows::remove)
    upserts.associateByTo(rows) { it.id }
    return ArtifactCheckpoint(
        userId = userId,
        orgId = orgId,
        throughSeq = throughSeq,
        upserts = rows.values.toList(),
        favorites = relations,
        addedFavorites = remaining,
    )
}

private fun ArtifactSyncPageFavorites.applyTo(
    previous: ArtifactSyncPageFavorites?,
): ArtifactSyncPageFavorites {
    if (throughSeq < 0 || (!reset && (previous == null || throughSeq < previous.throughSeq))) {
        throw ApiFailure.IncompatibleResponse()
    }
    if (!reset && previous != null && throughSeq == previous.throughSeq) {
        if (more || upserts.isNotEmpty() || deletes.isNotEmpty())
            throw ApiFailure.IncompatibleResponse()
        return previous
    }
    val rows = linkedMapOf<String, ArtifactSyncPageFavoritesUpsertsItem>()
    if (!reset) previous?.upserts?.associateByTo(rows) { it.artifactId }
    deletes.forEach(rows::remove)
    upserts.associateByTo(rows) { it.artifactId }
    return copy(reset = true, more = false, upserts = rows.values.toList(), deletes = emptyList())
}

private val ArtifactSyncPageUpsertsItem.id: String
    get() =
        when (val row = artifact) {
            is ArtifactCatalogArtifactsItemVariant1 -> row.id
            is ArtifactCatalogArtifactsItemVariant2 -> row.id
        }

internal class ArtifactDirectorySource {
    private sealed interface State {
        data object Loading : State

        data object Closed : State

        class Ready(val directory: OwnedArtifactDirectory) : State

        class Failed(val error: Exception) : State
    }

    private val state = MutableStateFlow<State>(State.Loading)
    private val updates = Mutex()
    private var cache: WorkspaceSnapshot? = null
    var pendingWrite: Any? = null
        private set

    val available = state.map { it is State.Ready }.distinctUntilChanged()
    // The first read waits for initial sync. Favorites alone do not affect mentions.
    val mentionInvalidations =
        state
            .filter { it != State.Loading }
            .map {
                (it as? State.Ready)?.directory?.snapshot?.let { page ->
                    page.throughSeq to page.upserts.size
                }
            }
            .distinctUntilChanged()
            .drop(1)
            .map {}
    val current
        get() = (state.value as? State.Ready)?.directory

    private fun install(directory: OwnedArtifactDirectory): Boolean =
        state.updateAndGet { if (it is State.Closed) it else State.Ready(directory) } is State.Ready

    suspend fun restore(
        cache: WorkspaceSnapshot,
        owner: String,
        workspace: String,
        authorized: () -> Boolean,
    ): Boolean = updates.withLock {
        this.cache = cache
        val saved =
            cache.read(ArtifactCheckpoint.serializer())?.takeIf { it.canRestore(owner, workspace) }
                ?: return false
        val directory = withContext(Dispatchers.Default) { OwnedArtifactDirectory(saved) }
        authorized() && install(directory)
    }

    suspend fun publish(snapshot: ArtifactCheckpoint, authorized: () -> Boolean): Boolean {
        val directory =
            withContext(Dispatchers.Default) { OwnedArtifactDirectory(snapshot, current) }
        return updates.withLock {
            if (!authorized() || !install(directory)) return false
            pendingWrite = null
            true
        }
    }

    // Serialize publication and disk commits, never the HTTP requests. A write during a
    // paginated read supersedes that read even if the row was absent in the starting page.
    suspend fun confirm(change: (ArtifactCheckpoint) -> ArtifactCheckpoint) {
        updates.withLock {
            val directory = current?.let { previous ->
                withContext(Dispatchers.Default) {
                    OwnedArtifactDirectory(change(previous.snapshot), previous)
                }
            }
            pendingWrite = Any()
            if (directory == null || !install(directory)) return
            try {
                cache?.write(ArtifactCheckpoint.serializer(), directory.snapshot)
            } catch (_: IOException) {
                // The server already accepted this action. Keep the confirmed directory usable.
                Log.w("ArtifactDirectory", "Could not save confirmed change")
            }
        }
    }

    suspend fun persist() {
        updates.withLock {
            val snapshot = current?.snapshot ?: return
            cache?.write(ArtifactCheckpoint.serializer(), snapshot)
        }
    }

    fun failed(error: Exception) {
        state.update { if (it is State.Loading || it is State.Failed) State.Failed(error) else it }
    }

    fun close() {
        state.value = State.Closed
    }

    suspend fun <T> read(project: (OwnedArtifactDirectory) -> T): T {
        while (true) {
            val directory =
                when (val choice = state.first { it != State.Loading }) {
                    is State.Ready -> choice.directory
                    is State.Failed -> throw choice.error
                    State.Closed -> error("The workspace has closed")
                    State.Loading -> error("The directory is still loading")
                }
            val result = withContext(Dispatchers.Default) { project(directory) }
            // A write can complete while a page or mention lookup runs off Main.
            if (current === directory) return result
        }
    }
}

private val mentionCategories =
    setOf(
        ArtifactCatalogArtifactsItemVariant2Category.DOCUMENT,
        ArtifactCatalogArtifactsItemVariant2Category.PRESENTATION,
        ArtifactCatalogArtifactsItemVariant2Category.WEBSITE,
        ArtifactCatalogArtifactsItemVariant2Category.SPREADSHEET,
    )

internal class OwnedArtifactDirectory(
    val snapshot: ArtifactCheckpoint,
    previous: OwnedArtifactDirectory? = null,
) {
    // A favorites-only change leaves the parsed and sorted artifact rows intact.
    private val rows: List<Entry> =
        if (previous?.snapshot?.upserts === snapshot.upserts) previous.rows
        else
            snapshot.upserts
                .map {
                    val timestamp =
                        when (val row = it.artifact) {
                            is ArtifactCatalogArtifactsItemVariant1 -> row.createdAt
                            is ArtifactCatalogArtifactsItemVariant2 -> row.createdAt
                        }
                    val category = (it.artifact as? ArtifactCatalogArtifactsItemVariant2)?.category
                    Entry(
                        it.artifact.toItem(),
                        it.threadId,
                        timestamp,
                        category in mentionCategories,
                    )
                }
                .sortedWith(
                    compareByDescending<Entry> { it.createdAt }.thenByDescending { it.item.id },
                )

    private data class Entry(
        val item: ArtifactItem,
        val thread: String?,
        val createdAt: String,
        val mentionable: Boolean,
    )

    private val byId: Map<String, Entry> =
        if (previous?.rows === rows) previous.byId else rows.associateBy { it.item.id }

    fun isCurrentMention(item: ArtifactMentionItem) =
        item.throughSeq == snapshot.throughSeq && item.id in byId

    val favoriteIds: Set<String>? =
        snapshot.favorites?.let { relations ->
            relations.upserts.mapTo(snapshot.addedFavorites.toMutableSet()) { it.artifactId }
        }

    // Unmatched ids (including shared and deleted artifacts) never supply a title or image.
    // Compare the full stored precision before converting to display milliseconds.
    private val favorites =
        snapshot.favorites?.let { relations ->
            val added =
                snapshot.addedFavorites.mapNotNull { id ->
                    val row = byId[id] ?: return@mapNotNull null
                    row.copy(item = row.item.copy(isOwner = null))
                }
            added +
                relations.upserts
                    .mapNotNull { relation ->
                        val row = byId[relation.artifactId] ?: return@mapNotNull null
                        val saved = relation.createdAt
                        row.copy(
                            item =
                                row.item.copy(
                                    favoritedAt = parseArtifactTimestamp(saved),
                                    isOwner = null,
                                ),
                            createdAt = saved,
                        )
                    }
                    .sortedWith(
                        compareByDescending<Entry> { it.createdAt }.thenByDescending { it.item.id },
                    )
        }

    fun coverKey(item: ArtifactItem, url: String): String? {
        // A stable reference URL can resolve to new bytes after an edit.
        val version = item.catalogImageIdentity ?: return null
        val row = byId[item.id]?.item ?: return null
        if (item.isOwner != true || row.catalogImageIdentity != version || row.thumbnail != url)
            return null
        return "owned-cover:${snapshot.userId}:${snapshot.orgId}:$version:$url"
    }

    fun mentions(
        keyword: String,
        context: ArtifactMentionContext,
    ): List<ArtifactMentionItem> {
        val (visibleThreads, ranked, threadId, projectThreads) = context
        val term = keyword.trim()
        if (term.length > 500) return emptyList()
        val order =
            compareByDescending<Entry> { it.item.title.startsWith(term, ignoreCase = true) }
                .thenByDescending { ranked && it.thread == threadId }
                .thenByDescending { ranked && it.thread in projectThreads }
                .thenByDescending { if (ranked) it.item.updatedAt else null }
        // Keep the best three in order, preserving creation order on ties.
        val best = mutableListOf<Entry>()
        for (entry in rows) {
            val (item, thread) = entry
            if (
                thread == null ||
                    thread !in visibleThreads ||
                    item.kind == ArtifactKind.SharedConversation ||
                    (ranked && !entry.mentionable) ||
                    !item.title.contains(term, ignoreCase = true)
            )
                continue
            val index = best.indexOfFirst { order.compare(entry, it) < 0 }
            if (index >= 0) best.add(index, entry) else if (best.size < 3) best.add(entry)
            if (best.size > 3) best.removeAt(3)
            if (
                !ranked &&
                    best.size == 3 &&
                    best.last().item.title.startsWith(term, ignoreCase = true)
            )
                break
        }
        return best.map {
            ArtifactMentionItem(
                it.item.id,
                it.item.title,
                checkNotNull(it.thread),
                snapshot.throughSeq,
            )
        }
    }

    // A retained catalog or preview can keep paging after a loaded item is removed.
    // Count from the end so removals above the boundary don't shift it. If the first
    // unseen row is also gone, resume with the rows that followed it.
    private fun List<Entry>.startIndex(cursor: String?): Int {
        if (cursor == null) return 0
        val parts = cursor.split(':', limit = 3)
        if (parts.size != 3 || parts[0] != "owned") throw ApiFailure.IncompatibleResponse()
        val remaining =
            parts[1].toIntOrNull()?.takeIf { it > 0 } ?: throw ApiFailure.IncompatibleResponse()
        val index = size - remaining
        if (getOrNull(index)?.item?.id == parts[2]) return index
        return indexOfFirst { it.item.id == parts[2] }.takeIf { it >= 0 }
            ?: (index + 1).coerceAtLeast(0)
    }

    fun page(query: ArtifactQuery, cursor: String?, limit: Int): ArtifactPage {
        val kind =
            when (query.filter) {
                ArtifactFilter.All -> null
                ArtifactFilter.Files -> ArtifactKind.File
                ArtifactFilter.Images -> ArtifactKind.Image
                ArtifactFilter.Presentations -> ArtifactKind.Presentation
                ArtifactFilter.Websites -> ArtifactKind.Website
                ArtifactFilter.Favorites -> null
            }
        val source =
            if (query.filter == ArtifactFilter.Favorites)
                favorites ?: throw ApiFailure.IncompatibleResponse()
            else rows
        val matches = mutableListOf<ArtifactItem>()
        for (index in source.startIndex(cursor) until source.size) {
            val (item, thread) = source[index]
            if (
                (query.chatThreadId != null && query.chatThreadId != thread) ||
                    (kind != null && item.kind != kind) ||
                    !item.title.contains(query.keyword, ignoreCase = true)
            )
                continue
            if (matches.size == limit)
                return ArtifactPage(matches, "owned:${source.size - index}:${item.id}")
            matches.add(item)
        }
        return ArtifactPage(matches, null)
    }
}
