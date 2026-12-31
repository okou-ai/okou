package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactCatalogCache
import ai.okou.android.artifacts.ConfirmedRelatedChats
import ai.okou.android.artifacts.ConfirmedWorkflowResources

internal class ChatArtifactCache(private val lease: ChatCacheStore.Lease) : ArtifactCatalogCache {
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
