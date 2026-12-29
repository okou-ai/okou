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

// The model serializes writes and joins them before restoring. If a removal fails, keep
// excluding the same snapshots the database would have removed for this owner.
internal class SessionArtifactCache(private val disk: ArtifactCatalogCache) :
    ArtifactCatalogCache by disk {
    private val pendingCatalogs = mutableSetOf<String?>()
    private val pendingRelated = mutableSetOf<String?>()
    private val pendingArtifacts = mutableSetOf<String>()

    override suspend fun loadArtifactCatalog(threadId: String): ConfirmedArtifactCatalog? {
        if (null in pendingCatalogs || threadId in pendingCatalogs) return null
        val catalog = disk.loadArtifactCatalog(threadId) ?: return null
        return catalog.takeUnless {
            pendingArtifacts.isNotEmpty() &&
                it.page.items.any { item -> item.id in pendingArtifacts }
        }
    }

    override suspend fun invalidateArtifactCatalogs(ids: Set<String>) {
        pendingArtifacts.addAll(ids)
        disk.invalidateArtifactCatalogs(ids)
        pendingArtifacts.removeAll(ids)
    }

    override suspend fun deleteArtifactCatalog(threadId: String?) {
        pendingCatalogs.delete(threadId, disk::deleteArtifactCatalog)
        if (threadId == null) pendingArtifacts.clear()
    }

    override suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats? {
        if (null in pendingRelated || threadId in pendingRelated) return null
        return disk.loadRelatedResources(threadId)
    }

    override suspend fun deleteRelatedResources(threadId: String?) {
        pendingRelated.delete(threadId, disk::deleteRelatedResources)
    }

    private suspend fun MutableSet<String?>.delete(
        threadId: String?,
        removeRows: suspend (String?) -> Unit,
    ) {
        add(threadId)
        removeRows(threadId)
        if (threadId == null) clear() else remove(threadId)
    }
}
