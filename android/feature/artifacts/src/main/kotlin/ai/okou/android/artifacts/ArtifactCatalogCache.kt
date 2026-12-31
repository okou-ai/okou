package ai.okou.android.artifacts

interface ArtifactCatalogCache {
    suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats?

    suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats)

    suspend fun loadWorkflowResources(): ConfirmedWorkflowResources?

    suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?)

    suspend fun deleteRelatedResources(threadId: String?)
}

// The model serializes writes per dataset and joins them before restoring. A failed removal
// hides the affected snapshots until deletion succeeds or each is fully replaced on disk.
internal class SessionArtifactCache(private val disk: ArtifactCatalogCache) :
    ArtifactCatalogCache by disk {
    private val related = PendingRemovals()

    override suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats? {
        if (related.blocks(threadId)) return null
        return disk.loadRelatedResources(threadId)
    }

    override suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats) {
        disk.saveRelatedResources(threadId, data)
        related.replaced(threadId)
    }

    override suspend fun deleteRelatedResources(threadId: String?) =
        related.delete(threadId, disk::deleteRelatedResources)
}

private class PendingRemovals {
    // A null thread covers the workspace. Keep a replacement per chat only while a
    // removal can affect more than one chat.
    private val threadRevokedAt = mutableMapOf<String?, Long>()
    private val replacedAt = mutableMapOf<String, Long>()
    private var revision = 0L

    fun blocks(threadId: String): Boolean {
        if (threadId in threadRevokedAt) return true
        val workspace = threadRevokedAt[null] ?: return false
        return (replacedAt[threadId] ?: 0L) < workspace
    }

    fun replaced(threadId: String) {
        threadRevokedAt.remove(threadId)
        if (null in threadRevokedAt) replacedAt[threadId] = revision
    }

    suspend fun delete(threadId: String?, removeRows: suspend (String?) -> Unit) {
        val rev = ++revision
        if (threadId == null) {
            threadRevokedAt.clear()
            replacedAt.clear()
        } else {
            replacedAt.remove(threadId)
        }
        threadRevokedAt[threadId] = rev
        removeRows(threadId)
        if (threadRevokedAt[threadId] == rev) threadRevokedAt.remove(threadId)
    }
}
