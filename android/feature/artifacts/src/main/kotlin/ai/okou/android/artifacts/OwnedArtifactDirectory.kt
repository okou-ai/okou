package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant1
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Category
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavorites
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavoritesUpsertsItem
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withContext

internal fun ArtifactSyncPage.canRestore(owner: String, workspace: String): Boolean =
    userId == owner &&
        orgId == workspace &&
        reset &&
        !more &&
        favorites?.let { it.reset && !it.more } != false

/** Only a complete checkpoint is published. The API coalesces repeated writes in each page. */
internal fun ArtifactSyncPage.applyTo(
    previous: ArtifactSyncPage?,
    owner: String,
    workspace: String,
): ArtifactSyncPage {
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
    val relations =
        favorites?.applyTo(previous?.favorites) ?: throw ApiFailure.IncompatibleResponse()
    if (!reset && previous != null && previous.throughSeq == throughSeq) {
        return if (relations === previous.favorites) previous
        else previous.copy(favorites = relations)
    }
    val rows = linkedMapOf<String, ArtifactSyncPageUpsertsItem>()
    if (!reset) previous?.upserts?.associateByTo(rows) { it.id }
    deletes.forEach(rows::remove)
    upserts.associateByTo(rows) { it.id }
    return copy(
        reset = true,
        more = false,
        upserts = rows.values.toList(),
        deletes = emptyList(),
        favorites = relations,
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

        class Denied(val error: ApiFailure.Http) : State
    }

    private val state = MutableStateFlow<State>(State.Loading)
    val available = state.map { it is State.Ready }.distinctUntilChanged()
    // The first read waits for initial sync. Favorites alone do not affect mentions.
    val mentionInvalidations =
        state
            .filter { it != State.Loading }
            .map { (it as? State.Ready)?.directory?.mentionRevision }
            .distinctUntilChanged()
            .drop(1)
            .map {}
    val current
        get() = (state.value as? State.Ready)?.directory

    val denied
        get() = state.value is State.Denied

    fun install(directory: OwnedArtifactDirectory): Boolean =
        state.updateAndGet { if (it is State.Closed) it else State.Ready(directory) } is State.Ready

    fun failed(error: Exception) {
        state.update { if (it is State.Loading || it is State.Failed) State.Failed(error) else it }
    }

    fun deny(error: ApiFailure.Http): Boolean =
        state.updateAndGet { if (it is State.Closed) it else State.Denied(error) } is State.Denied

    fun close() {
        state.value = State.Closed
    }

    suspend fun <T> read(project: (OwnedArtifactDirectory) -> T): T {
        while (true) {
            val directory =
                when (val choice = state.first { it != State.Loading }) {
                    is State.Ready -> choice.directory
                    is State.Failed -> throw choice.error
                    is State.Denied -> throw choice.error
                    State.Closed -> error("The workspace has closed")
                    State.Loading -> error("The directory is still loading")
                }
            val result = withContext(Dispatchers.Default) { project(directory) }
            // A denial can arrive while a page or mention lookup runs off Main.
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
    val snapshot: ArtifactSyncPage,
    previous: OwnedArtifactDirectory? = null,
) {
    // A fresh grant can start at the same cursor. Only uninterrupted favorites changes reuse it.
    val mentionRevision: Any =
        previous?.takeIf { it.snapshot.throughSeq == snapshot.throughSeq }?.mentionRevision ?: Any()

    private val rows =
        snapshot.upserts
            .map {
                val timestamp =
                    when (val row = it.artifact) {
                        is ArtifactCatalogArtifactsItemVariant1 -> row.createdAt
                        is ArtifactCatalogArtifactsItemVariant2 -> row.createdAt
                    }
                val category = (it.artifact as? ArtifactCatalogArtifactsItemVariant2)?.category
                Entry(it.artifact.toItem(), it.threadId, timestamp, category in mentionCategories)
            }
            .sortedWith(compareByDescending<Entry> { it.createdAt }.thenByDescending { it.item.id })

    private data class Entry(
        val item: ArtifactItem,
        val thread: String?,
        val createdAt: String,
        val mentionable: Boolean,
    )

    val favoriteTimes = snapshot.favorites?.upserts?.associate { it.artifactId to it.createdAt }

    // Unmatched ids (including shared and deleted artifacts) never supply a title or image.
    // Compare the full stored precision before converting to display milliseconds.
    private val favorites = favoriteTimes?.let { times ->
        rows
            .mapNotNull { row ->
                val saved = times[row.item.id] ?: return@mapNotNull null
                row.copy(
                    item =
                        row.item.copy(favoritedAt = parseArtifactTimestamp(saved), isOwner = null),
                    createdAt = saved,
                )
            }
            .sortedWith(compareByDescending<Entry> { it.createdAt }.thenByDescending { it.item.id })
    }

    private val covers = rows.associate { it.item.catalogImageIdentity to it.item.thumbnail }

    fun coverKey(item: ArtifactItem, url: String): String? {
        // A stable reference URL can resolve to new bytes after an edit.
        val version = item.catalogImageIdentity ?: return null
        if (item.isOwner != true || covers[version] != url) return null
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
                mentionRevision,
            )
        }
    }

    fun page(query: ArtifactQuery, cursor: String?, limit: Int): ArtifactPage {
        val offset =
            if (cursor == null) 0
            else
                cursor
                    .takeIf { it.startsWith("owned:") }
                    ?.removePrefix("owned:")
                    ?.toIntOrNull()
                    ?.takeIf { it >= 0 } ?: throw ApiFailure.IncompatibleResponse()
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
        val matches =
            source
                .asSequence()
                .filter {
                    (query.chatThreadId == null || query.chatThreadId == it.thread) &&
                        (kind == null || it.item.kind == kind) &&
                        it.item.title.contains(query.keyword, ignoreCase = true)
                }
                .drop(offset)
                .take(limit + 1)
                .map { it.item }
                .toList()
        return ArtifactPage(
            matches.take(limit),
            if (matches.size > limit) "owned:${offset+limit}" else null,
        )
    }
}
