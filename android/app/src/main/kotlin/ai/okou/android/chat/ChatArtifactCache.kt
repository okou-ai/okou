package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactCatalogCache
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.artifacts.ConfirmedRelatedChats
import ai.okou.android.artifacts.ConfirmedWorkflowResources

internal class ChatArtifactCache(private val lease: ChatCacheStore.Lease) : ArtifactCatalogCache {
    override suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog? =
        lease.readArtifactCatalog(threadId) { catalog, rows ->
            val items = rows.map {
                ArtifactItem(it.id, it.title, ArtifactKind.valueOf(it.kind), it.createdAt)
            }
            ConfirmedArtifactCatalog(ArtifactPage(items, catalog.nextCursor), catalog.confirmedAt)
        }

    override suspend fun saveArtifactCatalog(
        threadId: String,
        snapshot: ConfirmedArtifactCatalog,
        appendedTo: ConfirmedArtifactCatalog?,
    ) {
        lease.writeArtifactCatalog(
            threadId,
            snapshot.confirmedAt,
            snapshot.page.nextCursor,
            appendedTo?.let {
                ArtifactCatalogPrefix(it.confirmedAt, it.page.nextCursor, it.page.items.size)
            },
        ) { scope, start ->
            snapshot.page.items.drop(start).mapIndexed { index, item ->
                ChatArtifactItemRecord(
                    scope,
                    threadId,
                    start + index,
                    item.id,
                    item.title,
                    item.kind.name,
                    checkNotNull(item.createdAt),
                )
            }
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

    override suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats?) {
        if (data == null) lease.deleteRelatedResources(threadId)
        else lease.writeRelatedResources(threadId, ConfirmedRelatedChats.serializer(), data)
    }

    override suspend fun deleteRelatedResources(threadId: String?) =
        lease.deleteRelatedResources(threadId)

    override suspend fun loadWorkflowResources(): ConfirmedWorkflowResources? =
        lease.readWorkflowResources(ConfirmedWorkflowResources.serializer())

    override suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?) =
        lease.writeWorkflowResources(ConfirmedWorkflowResources.serializer(), data)
}
