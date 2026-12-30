package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant1
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem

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
    if (!reset && previous != null && previous.throughSeq == throughSeq) return previous
    val rows = linkedMapOf<String, ArtifactSyncPageUpsertsItem>()
    if (!reset) previous?.upserts?.associateByTo(rows) { it.id }
    deletes.forEach(rows::remove)
    upserts.associateByTo(rows) { it.id }
    return copy(reset = true, upserts = rows.values.toList(), deletes = emptyList())
}

private val ArtifactSyncPageUpsertsItem.id: String
    get() =
        when (val row = artifact) {
            is ArtifactCatalogArtifactsItemVariant1 -> row.id
            is ArtifactCatalogArtifactsItemVariant2 -> row.id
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

    private val covers = rows.associate { it.item.id to it.item.thumbnail }

    fun coverKey(item: ArtifactItem, url: String): String? =
        if (item.isOwner == true && covers[item.id] == url)
            "owned-cover:${snapshot.userId}:${snapshot.orgId}:${item.id}:$url"
        else null

    fun page(query: ArtifactQuery, cursor: String?, limit: Int): ArtifactPage {
        val offset = cursor?.removePrefix("owned:")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val kind =
            when (query.filter) {
                ArtifactFilter.All -> null
                ArtifactFilter.Files -> ArtifactKind.File
                ArtifactFilter.Images -> ArtifactKind.Image
                ArtifactFilter.Presentations -> ArtifactKind.Presentation
                ArtifactFilter.Websites -> ArtifactKind.Website
                ArtifactFilter.Favorites -> error("Favorites use the relationship API")
            }
        val matches =
            rows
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
