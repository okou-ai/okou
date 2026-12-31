package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactCatalogCache
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.artifacts.ConfirmedRelatedChats
import ai.okou.android.artifacts.ConfirmedWorkflowResources

internal class ChatArtifactCache(private val lease: ChatCacheStore.Lease) : ArtifactCatalogCache {
    override suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog? {
        val catalog =
            lease.readArtifactCatalog(threadId) {
                ArtifactItem(it.id, it.title, ArtifactKind.valueOf(it.kind), it.createdAt)
            } ?: return null
        return ConfirmedArtifactCatalog(
            ArtifactPage(catalog.items, catalog.nextCursor),
            catalog.confirmedAt,
        )
    }

    override suspend fun saveArtifactCatalog(
        threadId: String,
        snapshot: ConfirmedArtifactCatalog,
        appendedTo: ConfirmedArtifactCatalog?,
    ) {
        lease.writeArtifactCatalog(
            threadId,
            CachedArtifactCatalog(
                snapshot.page.items,
                snapshot.page.nextCursor,
                snapshot.confirmedAt,
            ),
            appendedTo?.let {
                ArtifactCatalogPrefix(it.confirmedAt, it.page.nextCursor, it.page.items.size)
            },
        ) { item ->
            CachedArtifactItem(item.id, item.title, item.kind.name, checkNotNull(item.createdAt))
        }
    }

    override suspend fun invalidateArtifactCatalogs(ids: Set<String>) =
        lease.invalidateArtifactCatalogs(ids)

    override suspend fun deleteArtifactCatalog(threadId: String?) =
        lease.deleteArtifactCatalog(threadId)

    override suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats? =
        lease.readRelatedResources(threadId, ConfirmedRelatedChats.serializer())?.takeIf {
            it.oldestConfirmation != null
        }

    override suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats) =
        lease.writeRelatedResources(threadId, ConfirmedRelatedChats.serializer(), data)

    override suspend fun deleteRelatedResources(threadId: String?) =
        lease.deleteRelatedResources(threadId)

    override suspend fun loadWorkflowResources(): ConfirmedWorkflowResources? =
        lease.readWorkflowResources(ConfirmedWorkflowResources.serializer())

    override suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?) =
        lease.writeWorkflowResources(ConfirmedWorkflowResources.serializer(), data)
}
