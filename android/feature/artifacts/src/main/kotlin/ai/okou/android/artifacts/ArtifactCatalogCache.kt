package ai.okou.android.artifacts

interface ArtifactCatalogCache {
    suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog?

    suspend fun saveArtifactCatalog(
        threadId: String,
        snapshot: ConfirmedArtifactCatalog,
        appendedTo: ConfirmedArtifactCatalog?,
    )

    suspend fun deleteArtifactCatalog(threadId: String? = null)

    suspend fun invalidateArtifactCatalogs(ids: Set<String>)

    suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats?

    suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats)

    suspend fun loadWorkflowResources(): ConfirmedWorkflowResources?

    suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?)

    suspend fun deleteRelatedResources(threadId: String?)
}

// The model serializes writes and joins them before restoring. A failed removal hides
// the affected snapshots until deletion succeeds or each is fully replaced on disk.
internal class SessionArtifactCache(private val disk: ArtifactCatalogCache) :
    ArtifactCatalogCache by disk {
    private val catalogs = PendingRemovals()
    private val related = PendingRemovals()

    override suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog? {
        if (catalogs.blocks(threadId)) return null
        val catalog = disk.loadArtifactCatalog(threadId) ?: return null
        return catalog.takeUnless { catalogs.blocksPage(threadId, it.page) }
    }

    override suspend fun saveArtifactCatalog(
        threadId: String,
        snapshot: ConfirmedArtifactCatalog,
        appendedTo: ConfirmedArtifactCatalog?,
    ) {
        disk.saveArtifactCatalog(threadId, snapshot, appendedTo)
        // An append may reuse the previously persisted prefix.
        if (appendedTo == null) catalogs.replaced(threadId)
    }

    override suspend fun invalidateArtifactCatalogs(ids: Set<String>) =
        catalogs.invalidate(ids, disk::invalidateArtifactCatalogs)

    override suspend fun deleteArtifactCatalog(threadId: String?) =
        catalogs.delete(threadId, disk::deleteArtifactCatalog)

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
    private val threads = mutableSetOf<String?>()
    private val replacedAt = mutableMapOf<String, Long>()
    private val revokedAt = mutableMapOf<String, Long>()
    private var artifactRevision = 0L

    fun blocks(threadId: String) =
        threadId in threads || (null in threads && threadId !in replacedAt)

    fun blocksPage(threadId: String, page: ArtifactPage): Boolean {
        if (revokedAt.isEmpty()) return false
        val replacement = replacedAt[threadId] ?: 0L
        return page.items.any { (revokedAt[it.id] ?: 0L) > replacement }
    }

    fun replaced(threadId: String) {
        threads.remove(threadId)
        if (null in threads || revokedAt.isNotEmpty()) replacedAt[threadId] = artifactRevision
    }

    suspend fun invalidate(ids: Set<String>, removeRows: suspend (Set<String>) -> Unit) {
        // The same file can appear in several chats and be withdrawn again after a rewrite.
        artifactRevision++
        for (id in ids) revokedAt[id] = artifactRevision
        removeRows(ids)
        revokedAt.keys.removeAll(ids)
        if (revokedAt.isEmpty() && null !in threads) replacedAt.clear()
    }

    suspend fun delete(threadId: String?, removeRows: suspend (String?) -> Unit) {
        if (threadId == null) {
            threads.clear()
            revokedAt.clear()
            replacedAt.clear()
        } else {
            replacedAt.remove(threadId)
        }
        threads.add(threadId)
        removeRows(threadId)
        threads.remove(threadId)
    }
}
