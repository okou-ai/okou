package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant1
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavorites
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavoritesUpsertsItem
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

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
    val relations = favorites?.applyTo(previous?.favorites)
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
    }

    private val state = MutableStateFlow<State>(State.Loading)
    val available = state.map { it is State.Ready }.distinctUntilChanged()
    val current
        get() = (state.value as? State.Ready)?.directory

    fun install(directory: OwnedArtifactDirectory) {
        state.update { if (it is State.Closed) it else State.Ready(directory) }
    }

    fun failed(error: Exception) {
        state.update { if (it is State.Loading || it is State.Failed) State.Failed(error) else it }
    }

    fun close() {
        state.value = State.Closed
    }

    suspend fun read(): OwnedArtifactDirectory =
        when (val choice = state.first { it != State.Loading }) {
            is State.Ready -> choice.directory
            is State.Failed -> throw choice.error
            State.Closed -> error("The workspace has closed")
            State.Loading -> error("The directory is still loading")
        }
}

internal class OwnedArtifactDirectory(val snapshot: ArtifactSyncPage) {
    private val rows =
        snapshot.upserts
            .map {
                val timestamp =
                    when (val row = it.artifact) {
                        is ArtifactCatalogArtifactsItemVariant1 -> row.createdAt
                        is ArtifactCatalogArtifactsItemVariant2 -> row.createdAt
                    }
                Entry(it.artifact.toItem(), it.threadId, timestamp)
            }
            .sortedWith(compareByDescending<Entry> { it.createdAt }.thenByDescending { it.item.id })

    private data class Entry(val item: ArtifactItem, val thread: String?, val createdAt: String)

    val favoriteTimes = snapshot.favorites?.upserts?.associate { it.artifactId to it.createdAt }

    // Unmatched ids (including shared and deleted artifacts) never supply a title or image.
    // Compare the full stored precision before converting to display milliseconds.
    private val favorites = favoriteTimes?.let { times ->
        rows
            .mapNotNull { row ->
                val saved = times[row.item.id] ?: return@mapNotNull null
                Entry(
                    row.item.copy(favoritedAt = parseArtifactTimestamp(saved), isOwner = null),
                    row.thread,
                    saved,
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

    fun mentions(keyword: String, visibleThreads: Map<String, String?>): List<ArtifactMentionItem> {
        val term = keyword.trim()
        if (term.length > 500) return emptyList()
        val prefix = mutableListOf<ArtifactMentionItem>()
        val other = mutableListOf<ArtifactMentionItem>()
        for ((item, thread) in rows) {
            if (
                thread == null ||
                    thread !in visibleThreads ||
                    item.kind == ArtifactKind.SharedConversation
            )
                continue
            val candidate = ArtifactMentionItem(item.id, item.title, visibleThreads[thread])
            if (item.title.startsWith(term, ignoreCase = true)) {
                prefix.add(candidate)
                if (prefix.size == 3) break
            } else if (other.size < 3 && item.title.contains(term, ignoreCase = true)) {
                other.add(candidate)
            }
        }
        return prefix + other.take(3 - prefix.size)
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
        val source = if (query.filter == ArtifactFilter.Favorites) checkNotNull(favorites) else rows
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
