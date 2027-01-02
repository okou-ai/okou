package ai.okou.android.artifacts

import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.feature.artifacts.R
import ai.okou.android.markContentReadStart
import ai.okou.android.state.KeyedStateStore
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import coil3.memory.MemoryCache
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okio.ByteString

private class PreviewSlot(val isOverlay: Boolean) {
    var selectedId: String? = null
    var sourceChatId: String? = null
    var blockedChatId: String? = null
    val adjacentIds = linkedSetOf<String>()

    fun contains(id: String): Boolean = selectedId == id || id in adjacentIds

    fun allIds(): Set<String> =
        linkedSetOf<String>().apply {
            selectedId?.let(::add)
            addAll(adjacentIds)
        }

    fun switchSelection(id: String?, sourceChatId: String?, retainPrevious: Boolean): String? {
        val previous = selectedId
        if (retainPrevious) {
            if (previous != null && previous != id) adjacentIds.add(previous)
            if (id != null) adjacentIds.remove(id)
        } else {
            adjacentIds.clear()
        }
        selectedId = id
        this.sourceChatId = if (id == null) null else sourceChatId
        blockedChatId = null
        return previous
    }

    fun clear() {
        selectedId = null
        sourceChatId = null
        blockedChatId = null
        adjacentIds.clear()
    }
}

private enum class ReadStage {
    Unverified,
    Detail,
    FileAccess,
}

/** Each preview hands its own pin to its viewer, even when several previews share a download. */
private class PreviewFile(val file: PinnedDiskFile) {
    private var owner: Closeable? = null
    private val viewers = Collections.synchronizedSet(mutableSetOf<Closeable>())
    // Archive and database overlays pin the underlying file directly. Their parent listing
    // still needs its own reference when the overlay closes.
    val viewerSource =
        PinnedDiskFile(
            file = file.file,
            cacheKey = file.cacheKey,
            pin = ::pinViewer,
            discardUnreadable = file.discardUnreadable,
            onRelease = file.onRelease,
        )

    private fun pinViewer(): Closeable? {
        val pin = file.pin() ?: return null
        viewers.add(pin)
        return Closeable { if (viewers.remove(pin)) pin.close() }
    }

    fun retain() {
        if (owner == null) owner = file.pin() ?: throw IOException("Preview file released")
    }

    fun handOffToViewer() {
        if (viewers.isNotEmpty()) release()
    }

    fun release() {
        val pin = owner
        owner = null
        pin?.close()
    }
}

// Active and cached copies of a preview share its identity. Permissions stay in the grants.
internal class PreviewIdentity(val canonicalLink: String?) {
    var artifactId: String? = null
        private set

    private var confirmedAt = 0L

    fun confirm(id: String, read: Long) {
        if (read < confirmedAt) return
        confirmedAt = read
        artifactId = id
    }
}

/** Owns preview selection slots, caches, document overlays, reads, and export state. */
class ArtifactPreviewStore(private val catalog: ArtifactCatalogModel) {
    private val service
        get() = catalog.service

    private val scope
        get() = catalog.scope

    private val inlineImages
        get() = catalog.inlineImages

    private val linkEditors
        get() = catalog.linkEditors

    private data class PreviewRecord(
        val state: ArtifactPreviewState,
        val identity: PreviewIdentity,
        val sourceChatId: String? = null,
        val imageKey: MemoryCache.Key? = null,
    ) {
        val effectiveChatId: String?
            get() = state.info?.sourceChatId ?: sourceChatId

        val artifactId: String?
            get() = state.info?.artifactId ?: state.access?.artifactId ?: identity.artifactId
    }

    private val mutableSaveResult = MutableStateFlow<Pair<String, ArtifactSaveResult>?>(null)
    val saveResult: StateFlow<Pair<String, ArtifactSaveResult>?> = mutableSaveResult.asStateFlow()

    var previewVisit by mutableStateOf<ArtifactPreviewVisit?>(null)
        private set

    var documentOverlay by mutableStateOf<ArtifactDocumentOverlay?>(null)
        private set

    var documentReturn by mutableStateOf<ArtifactDocumentReturn?>(null)
        private set

    val overlays = PreviewOverlayStack(service::createZipExtractDir, service::deleteZipExtractDirs)

    private val rootSlot = PreviewSlot(isOverlay = false)
    private val overlaySlot = PreviewSlot(isOverlay = true)
    private val slots = listOf(rootSlot, overlaySlot)

    private var sourceReturnVisit: ArtifactPreviewVisit? = null
    private var restoredFavorite: String? = null
    internal var removedSelection by mutableStateOf<String?>(null)
        private set

    private val failedLocalPdfs = mutableStateSetOf<String>()
    private val failedLocalFiles = mutableSetOf<String>()

    private val activePreviews = mutableMapOf<String, PreviewRecord>()
    private val previews = LinkedHashMap<String, PreviewRecord>(3, 0.75f, true)

    private class PreviewSession {
        var job: Job? = null
        val refresh = PendingArtifactRefresh()
        var file: PreviewFile? = null
            set(value) {
                val previous = field
                field = value
                if (previous !== value) previous?.release()
            }

        fun cancel() {
            job?.cancel()
            job = null
            refresh.clear()
            file?.release()
        }
    }

    private val previewSessions = mutableMapOf<String, PreviewSession>()
    private var previewPageJob: Job? = null
    private var cleared = false
    private val previewObservers = KeyedStateStore(::resolvePreview)

    private val overlayPreviewVisit: ArtifactPreviewVisit?
        get() = (documentOverlay as? ArtifactDocumentOverlay.Visit)?.visit

    private fun visitFor(slot: PreviewSlot): ArtifactPreviewVisit? =
        if (slot.isOverlay) overlayPreviewVisit else previewVisit

    private fun isSelected(id: String): Boolean = slots.any { it.selectedId == id }

    private fun isRetained(id: String): Boolean = slots.any { it.contains(id) }

    private fun contextChatId(slot: PreviewSlot): String? =
        visitFor(slot)?.let { it.threadId ?: it.query?.chatThreadId }
            ?: slot.sourceChatId
            ?: if (!slot.isOverlay) catalog.catalogContextChatId else null

    private fun slotChatId(slot: PreviewSlot): String? = slot.blockedChatId ?: contextChatId(slot)

    private fun contextChatIdFor(id: String): String? =
        contextChatId(
            if (overlaySlot.contains(id) && !rootSlot.contains(id)) overlaySlot else rootSlot,
        )

    private fun isVisitDeniedFor(id: String): Boolean {
        val inOverlay = overlaySlot.contains(id)
        val inRoot = rootSlot.contains(id)
        val overlayDenied = overlayPreviewVisit?.edge == ArtifactPreviewEdge.Denied
        val rootDenied = previewVisit?.edge == ArtifactPreviewEdge.Denied
        return when {
            inOverlay && !inRoot -> overlayDenied
            inRoot && !inOverlay -> rootDenied
            else -> rootDenied && overlayDenied
        }
    }

    private fun cancelAllPreviewJobs(clearPageJob: Boolean = false) {
        stopPreviewReads()
        previewSessions.clear()
        if (clearPageJob) previewPageJob = null
    }

    private fun stopPreviewReads() {
        previewSessions.values.forEach { it.cancel() }
        previewPageJob?.cancel()
    }

    private fun allStatesFor(id: String): List<ArtifactPreviewState> =
        listOfNotNull(activePreviews[id]?.state, previews.peekKey(id)?.state)

    fun observePreview(id: String): StateFlow<ArtifactPreviewState?> = previewObservers.observe(id)

    fun syncAllObservers() {
        previewObservers.syncAll()
    }

    fun isRetainedQuery(query: ArtifactQuery): Boolean =
        query == previewVisit?.query || query == sourceReturnVisit?.query

    fun clear() {
        cleared = true
        cancelAllPreviewJobs(clearPageJob = true)
        overlays.clear()
        previewVisit = null
        sourceReturnVisit = null
        documentOverlay = null
        documentReturn = null
        slots.forEach(PreviewSlot::clear)
        activePreviews.clear()
        failedLocalPdfs.clear()
        failedLocalFiles.clear()
        previews.clear()
        mutableSaveResult.value = null
        previewObservers.clear { null }
    }

    private fun ensureSlotPreview(slot: PreviewSlot, id: String): Boolean {
        if (visitFor(slot)?.edge == ArtifactPreviewEdge.Denied) return false
        val existing = activePreviews[id]
        val activeChatId = existing?.effectiveChatId ?: slotChatId(slot)
        if (activeChatId != null && activeChatId in catalog.historyUnavailableThreads) return false
        if (existing == null) {
            slot.blockedChatId = null
            val visit = visitFor(slot)
            val item =
                visit?.entries?.getOrNull(visit.selectedIndex)?.takeIf { it.source == id }?.item
                    ?: visit?.entries?.firstOrNull { it.source == id }?.item
            activePreviews[id] = initialPreviewRecord(id, item, slot.sourceChatId, slot)
            previewObservers.sync(id)
        }
        return true
    }

    internal fun retryImage(id: String) {
        if (isSelected(id)) readPreview(id, refresh = true)
    }

    fun refreshActivePreviews(
        changedThreads: Set<String> = emptySet(),
        resync: Boolean = changedThreads.isEmpty(),
    ) {
        // Document galleries use a cache scope in place of a chat ID. Their source is unknown.
        fun changed(threadId: String?) =
            changedThreads.isNotEmpty() &&
                (threadId == null ||
                    threadId in changedThreads ||
                    threadId.startsWith(DocumentImageScopePrefix))

        if (!catalog.workspaceCatalogDenied) {
            for (slot in slots) {
                val id = slot.selectedId ?: continue
                if (id !in activePreviews && (resync || changed(slotChatId(slot)))) {
                    ensureSlotPreview(slot, id)
                }
            }
        }
        val unavailable = catalog.historyUnavailableThreads
        for (id in activePreviews.keys.toList()) {
            val chatId = activePreviews[id]?.effectiveChatId ?: contextChatIdFor(id)
            if (chatId != null && chatId in unavailable) continue
            val sourceChanged = changed(chatId)
            if (!resync && !sourceChanged) continue
            val session = previewSessions[id]
            if (session?.job?.isActive == true) session.refresh.request(sourceChanged)
            else readPreview(id, refresh = true)
        }
    }

    fun startPreviewReads() {
        val startedIds = mutableSetOf<String>()
        for (slot in slots) {
            slot.selectedId?.takeIf(startedIds::add)?.let { id ->
                if (ensureSlotPreview(slot, id)) readPreview(id, refresh = true)
            }
            visitFor(slot)?.let { visit ->
                visit.clearEdgeFailure()
                val index = visit.selectedIndex
                val id = visit.entries[index].source
                prepareNeighbors(visit, index, activePreviews[id]?.state?.hasReadResult == true)
            }
        }
    }

    fun cancelPreviewReads() {
        stopPreviewReads()
        val changedIds = mutableListOf<String>()
        for ((id, record) in activePreviews) {
            val selected = isSelected(id)
            val released = releasePreviewOriginal(record, selected)
            if (released !== record) {
                activePreviews[id] = released
                previewSessions[id]?.file = null
                changedIds += id
            }
        }
        changedIds.forEach(previewObservers::sync)
    }

    fun evictForChat(threadId: String, evictActiveByCatalog: Boolean) {
        val evictedRecords = linkedMapOf<String, PreviewRecord>()
        evictMatching(activePreviews, evictedRecords) { _, record ->
            !record.state.isTerminalRevocation() &&
                (evictActiveByCatalog || shouldEvictPreviewForChat(record, threadId))
        }
        val unavailable = catalog.historyUnavailableThreads
        for (slot in slots) {
            slot.adjacentIds.removeAll { id ->
                (id in evictedRecords || evictActiveByCatalog) &&
                    activePreviews[id]?.state?.isTerminalRevocation() != true
            }
            val selectedId = slot.selectedId ?: continue
            if (
                selectedId !in activePreviews &&
                    (selectedId in evictedRecords ||
                        evictActiveByCatalog ||
                        contextChatId(slot) == threadId)
            ) {
                slot.blockedChatId = slot.blockedChatId?.takeIf { it in unavailable } ?: threadId
            }
        }
        evictMatching(previews, evictedRecords) { id, record ->
            id !in activePreviews &&
                (id in evictedRecords || shouldEvictPreviewForChat(record, threadId))
        }

        if (evictedRecords.isNotEmpty()) {
            forgetEvictedMedia(evictedRecords.values)
            invalidateDocuments(evictedRecords.keys)
            overlays.clear(evictedRecords.keys)
        }

        val visitMatchesThread =
            previewVisit?.let { it.threadId == threadId || it.query?.chatThreadId == threadId } ==
                true
        if (evictActiveByCatalog) {
            cancelAllPreviewJobs()
        } else {
            evictedRecords.keys.forEach { previewSessions.remove(it)?.cancel() }
            if (visitMatchesThread) previewPageJob?.cancel()
        }
    }

    private val records
        get() = activePreviews.values.asSequence() + previews.values.asSequence()

    internal fun retainedArtifactIds() = records.mapNotNull { it.artifactId }

    internal fun directoryArtifactIds(): Sequence<String> = sequence {
        // All search can leave a cached preview without a catalog page or an open visit.
        yieldAll(records.map { it.state.id })
        for (visit in listOfNotNull(previewVisit, sourceReturnVisit)) {
            for (entry in visit.entries) {
                if (entry.item != null) yield(entry.source)
            }
        }
    }
        .filter { parsePreviewTarget(it, service::parseArtifact) is PreviewTarget.Artifact }

    internal fun identitiesFor(link: String) =
        records.map { it.identity }.filter { it.canonicalLink == link }

    internal fun identitiesFor(source: ArtifactLinkSource) =
        records.filter { it.state.linkSource == source }.map { it.identity }

    internal fun evictArtifacts(artifactIds: Set<String>) {
        val ids = buildSet {
            // A catalog page can be in a visit before its preview has loaded.
            addAll(artifactIds)
            for (record in records) {
                if (record.artifactId in artifactIds) add(record.state.id)
            }
        }
        listOfNotNull(previewVisit, overlayPreviewVisit, sourceReturnVisit).forEach {
            it.retire(ids)
        }
        if (previewVisit?.edge == ArtifactPreviewEdge.Denied) previewPageJob?.cancel()
        val removed = linkedMapOf<String, PreviewRecord>()
        evictMatching(activePreviews, removed) { key, _ -> key in ids }
        evictMatching(previews, removed) { key, _ -> key in ids }
        for (key in ids) {
            previewSessions.remove(key)?.cancel()
            if (isSelected(key)) removedSelection = key
            slots.forEach { it.adjacentIds.remove(key) }
            previewObservers.sync(key)
        }
        forgetEvictedMedia(removed.values)
        val evictedLinks = removed.values.mapNotNullTo(mutableSetOf()) { it.identity.canonicalLink }
        inlineImages.covers.evictArtifacts(artifactIds, evictedLinks)
        invalidateDocuments(ids)
        overlays.clear(ids)
    }

    fun evictDenied() {
        previewVisit?.denyAccess()
        overlayPreviewVisit?.denyAccess()
        sourceReturnVisit?.denyAccess()
        cancelAllPreviewJobs()
        val unavailable = catalog.historyUnavailableThreads
        rootSlot.blockedChatId =
            rootSlot.selectedId?.let { id ->
                val chatId =
                    rootSlot.blockedChatId
                        ?: activePreviews[id]?.effectiveChatId
                        ?: contextChatId(rootSlot)
                chatId?.takeIf { it in unavailable }
            }
        activePreviews.clear()
        rootSlot.adjacentIds.clear()
        overlaySlot.clear()
        previews.clear()
        overlays.clear()
        documentOverlay = null
        documentReturn = null
    }

    fun select(
        id: String?,
        item: ArtifactItem? = null,
        sourceChatId: String? = null,
        fromFavorites: Boolean = false,
    ) {
        restoredFavorite = id.takeIf { fromFavorites }
        selectInSlot(rootSlot, id, item, sourceChatId)
    }

    fun selectForVisit(
        visit: ArtifactPreviewVisit,
        id: String,
        item: ArtifactItem? = null,
        sourceChatId: String? = null,
        overlay: Boolean = false,
    ) {
        if (overlayPreviewVisit === visit) {
            selectInSlot(overlaySlot, id, item, sourceChatId)
        } else if (!overlay) {
            selectInSlot(rootSlot, id, item, sourceChatId)
        }
    }

    private fun selectInSlot(
        slot: PreviewSlot,
        id: String?,
        item: ArtifactItem?,
        sourceChatId: String?,
    ) {
        if (slot.selectedId == id) {
            if (id != null) selectSameInSlot(slot, id, item, sourceChatId)
            return
        }
        clearSaveResult()
        val retainNeighbors = slot.isOverlay || (id != null && previewVisit != null)
        val deactivatedIds = mutableSetOf<String>()
        if (!slot.isOverlay) {
            clearOverlayPreviewState()
            overlays.clear()
            documentOverlay = null
            if (documentReturn?.artifactId != id) documentReturn = null
            if (!retainNeighbors) {
                cancelAllPreviewJobs()
                for (activeId in activePreviews.keys) {
                    if (activeId != id) deactivatedIds += activeId
                }
                activePreviews.clear()
            }
        } else {
            overlays.clear()
        }
        val previousSelectedId = slot.switchSelection(id, sourceChatId, retainNeighbors)
        if (removedSelection == previousSelectedId) removedSelection = null
        if (previousSelectedId != null && previousSelectedId != id) {
            deactivatedIds += previousSelectedId
        }
        if (id != null) {
            val effectiveChatId =
                sourceChatId ?: activePreviews[id]?.effectiveChatId ?: contextChatId(slot)
            if (effectiveChatId != null && effectiveChatId in catalog.historyUnavailableThreads) {
                val knownState =
                    activePreviews[id]?.state
                        ?: knownMessageSiteInfo(id)?.let {
                            ArtifactPreviewState(id, it.item, info = it)
                        }
                failClosedPreview(id, effectiveChatId, knownState)
                clearStaleSaveResult()
                deactivatedIds.forEach(previewObservers::sync)
                return
            }
            activatePreview(slot, id, item, sourceChatId, activePreviews[id])
        }
        clearStaleSaveResult()
        deactivatedIds.forEach(previewObservers::sync)
        if (id != null) previewObservers.sync(id)
        if (id != null) readPreview(id)
    }

    private fun activatePreview(
        slot: PreviewSlot,
        id: String,
        item: ArtifactItem?,
        sourceChatId: String?,
        reused: PreviewRecord?,
    ) {
        val updateSourceChat = sourceChatId != null && (!slot.isOverlay || !rootSlot.contains(id))
        activePreviews[id] =
            reused?.let { existing ->
                if (updateSourceChat) existing.copy(sourceChatId = sourceChatId) else existing
            } ?: initialPreviewRecord(id, item, sourceChatId, slot)
    }

    private fun selectSameInSlot(
        slot: PreviewSlot,
        id: String,
        item: ArtifactItem?,
        sourceChatId: String?,
    ) {
        val previousSourceChatId = slot.sourceChatId
        slot.sourceChatId = sourceChatId
        val sameSource = sourceChatId == previousSourceChatId
        if (!sameSource) slot.blockedChatId = null
        val existing = activePreviews[id]
        val effectiveChatId =
            sourceChatId ?: existing?.state?.info?.sourceChatId ?: slotChatId(slot)
        if (effectiveChatId != null && effectiveChatId in catalog.historyUnavailableThreads) {
            failClosedPreview(id, effectiveChatId, existing?.state)
            return
        }
        if (existing != null) {
            if (!sameSource && (!slot.isOverlay || !rootSlot.contains(id))) {
                activePreviews[id] = existing.copy(sourceChatId = sourceChatId)
                previews.peekKey(id)?.let { cached ->
                    previews[id] = cached.copy(sourceChatId = sourceChatId)
                }
            }
            return
        }
        slot.blockedChatId = null
        if (visitFor(slot)?.edge != ArtifactPreviewEdge.Denied) {
            activePreviews[id] = initialPreviewRecord(id, item, sourceChatId, slot)
            previewObservers.sync(id)
            readPreview(id, refresh = true)
        }
    }

    fun retainSourcePreview() {
        sourceReturnVisit = previewVisit
    }

    fun finishSourceDetour(restore: Boolean) {
        val retained = sourceReturnVisit
        sourceReturnVisit = null
        if (restore) showArtifactVisit(retained)
    }

    fun showArtifactVisit(visit: ArtifactPreviewVisit?) {
        if (previewVisit === visit) {
            if (
                visit == null &&
                    (documentOverlay != null || documentReturn != null || !overlays.atRoot)
            ) {
                clearOverlayPreviewState()
                overlays.clear()
                documentOverlay = null
                documentReturn = null
            }
            return
        }
        clearSaveResult()
        cancelAllPreviewJobs()
        overlays.clear()
        val syncedIds =
            linkedSetOf<String>().apply {
                addAll(activePreviews.keys)
                slots.mapNotNullTo(this) { it.selectedId }
            }
        activePreviews.clear()
        slots.forEach(PreviewSlot::clear)
        failedLocalPdfs.clear()
        failedLocalFiles.clear()
        documentOverlay = null
        documentReturn = null
        previewVisit = visit
        removedSelection = null
        restoredFavorite = null
        syncedIds.forEach(previewObservers::sync)
    }

    fun openRootZipEntry(
        artifactId: String,
        archiveName: String,
        index: ZipArchiveIndex,
        entryIndex: Int,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        if (!isSelected(artifactId)) return false
        val state = activePreviews[artifactId]?.state ?: return false
        val archive = state.content as? ArtifactContent.Zip ?: return false
        // StateFlow can retain the previous, equal directory after the file is re-inspected.
        if (state.problem.isImageUnavailable || archive.index != index) return false
        return overlays.openArchive(
            artifactId,
            archiveName,
            archive,
            entryIndex,
            previewOnly = state.access?.previewOnly == true || state.access?.save == null,
            initiallyExpanded = initiallyExpanded,
        )
    }

    fun openRootSqliteTableOverlay(
        artifactId: String,
        schemaObject: SqliteSchemaObject,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        if (!isSelected(artifactId)) return false
        val state = activePreviews[artifactId]?.state ?: return false
        if (state.problem.isImageUnavailable) return false
        val database = state.content as? ArtifactContent.Sqlite ?: return false
        return overlays.openTable(
            artifactId,
            database,
            schemaObject.key,
            canExport = state.access?.save != null && !state.access.previewOnly,
            initiallyExpanded = initiallyExpanded,
        )
    }

    fun canUseLocalPdf(id: String): Boolean = id !in failedLocalPdfs

    fun fallbackFromLocalPdf(id: String) {
        if (!failedLocalPdfs.add(id)) return
        val record = activePreviews[id] ?: return
        val wasLocal = record.state.content is ArtifactContent.LocalPdf
        if (wasLocal) {
            activePreviews[id] = record.copy(state = record.state.copy(content = null))
            previewObservers.sync(id)
        }
        val current = activePreviews[id]?.state ?: return
        if (
            wasLocal ||
                current.content is ArtifactContent.PreparedPdf ||
                previewSessions[id]?.job?.isActive != true
        ) {
            readPreview(id, refresh = true)
        }
    }

    private fun activeRootMarkdown(id: String): ArtifactMarkdownContent? =
        rootSlot.selectedId
            ?.takeIf { it == id }
            ?.let { (activePreviews[it]?.state?.content as? ArtifactContent.Text)?.markdown }

    private fun installDocumentOverlay(
        overlay: ArtifactDocumentOverlay,
        clearReturn: Boolean = true,
    ): Boolean {
        clearOverlayPreviewState()
        if (clearReturn) documentReturn = null
        documentOverlay = overlay
        return true
    }

    internal fun openDocumentImages(
        id: String,
        focus: String,
        initiallyExpanded: Boolean = false,
        autoPlay: Boolean = false,
    ): Boolean {
        val document = activeRootMarkdown(id) ?: return false
        val scopeKey = artifactDocumentImageScope(id)
        val unavailable = inlineImages.unavailableSources(scopeKey)
        val entries = document.images.filterNot { it.second.source in unavailable }
        val start = entries.indexOfFirst { it.first == focus }
        if (start < 0) return false
        val names = inlineImages.authorizedNames(scopeKey)
        val pages = entries.map { (_, entry) ->
            val description = entry.description.ifBlank { names[entry.source].orEmpty() }
            val item =
                if (entry.item == null && inlineImages.isKnownVideo(scopeKey, entry.source)) {
                    ArtifactItem(entry.source, description, ArtifactKind.Video, null)
                } else entry.item
            entry.copy(description = description, item = item)
        }
        return openDocumentVisit(
            id,
            focus,
            ArtifactPreviewVisit(
                scopeKey,
                pages,
                start,
                autoPlayInitial = autoPlay,
                scopeTitleRes = R.string.artifact_scope_document_media,
            ),
            initiallyExpanded,
        )
    }

    fun openDocumentVisit(
        id: String,
        focus: String,
        visit: ArtifactPreviewVisit,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        val document = activeRootMarkdown(id) ?: return false
        val single = visit.entries.singleOrNull()
        val overlay =
            if (single?.diagram != null) {
                ArtifactDocumentOverlay.Diagram(
                    openerArtifactId = id,
                    openerRevision = document.revision,
                    openingFocus = focus,
                    diagram = single.diagram,
                    description = single.description,
                    initiallyExpanded = initiallyExpanded,
                )
            } else {
                ArtifactDocumentOverlay.Visit(
                    openerArtifactId = id,
                    openerRevision = document.revision,
                    openingFocus = focus,
                    visit = visit,
                    initiallyExpanded = initiallyExpanded,
                )
            }
        return installDocumentOverlay(overlay)
    }

    fun replaceDocumentOverlayVisit(
        current: ArtifactDocumentOverlay.Visit,
        visit: ArtifactPreviewVisit,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        if (documentOverlay !== current) return false
        return installDocumentOverlay(
            ArtifactDocumentOverlay.Visit(
                openerArtifactId = current.openerArtifactId,
                openerRevision = current.openerRevision,
                openingFocus = current.openingFocus,
                visit = visit,
                initiallyExpanded = initiallyExpanded,
            ),
            clearReturn = false,
        )
    }

    fun openDocumentFullCode(
        id: String,
        target: ConversationCodeTarget,
        previewOffsetPx: Int,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        val document = activeRootMarkdown(id) ?: return false
        if (document.codeAt(target) == null) return false
        return installDocumentOverlay(
            ArtifactDocumentOverlay.FullCode(
                openerArtifactId = id,
                openerRevision = document.revision,
                target = target,
                previewOffsetPx = previewOffsetPx,
                initiallyExpanded = initiallyExpanded,
            ),
        )
    }

    fun closeDocumentOverlay(opened: ArtifactDocumentOverlay? = documentOverlay) {
        val current = documentOverlay ?: return
        if (opened != null && current !== opened) return
        clearOverlayPreviewState()
        documentOverlay = null
        documentReturn =
            if (current is ArtifactDocumentOverlay.FullCode) {
                ArtifactDocumentReturn(
                    artifactId = current.openerArtifactId,
                    revision = current.openerRevision,
                    codeReturn =
                        ArtifactDocumentCodeReturn(
                            current.openerArtifactId,
                            current.target,
                            previewOffsetPx = current.previewOffsetPx,
                        ),
                )
            } else {
                ArtifactDocumentReturn(
                    artifactId = current.openerArtifactId,
                    revision = current.openerRevision,
                    openingFocus = current.openingFocus,
                )
            }
    }

    internal fun clearDocumentReturn() {
        documentReturn = null
    }

    internal fun hasPendingDocumentReturn(artifactId: String): Boolean =
        documentReturn?.let {
            it.artifactId == artifactId && (it.openingFocus != null || it.codeReturn != null)
        } == true

    internal fun finishDocumentReturn(returning: ArtifactDocumentReturn?) {
        if (returning != null && documentReturn == returning) documentReturn = null
    }

    internal fun finishDocumentCodeReturn(visit: ArtifactDocumentCodeReturn) {
        if (documentReturn?.codeReturn == visit) documentReturn = null
    }

    fun reconcileDocumentState(
        artifactId: String,
        markdownRevision: ByteString?,
        hasContent: Boolean,
        unavailable: Boolean,
    ) {
        val overlay = documentOverlay
        var overlayClosed = false
        if (
            overlay != null &&
                overlay.openerArtifactId == artifactId &&
                (unavailable || (hasContent && overlay.openerRevision != markdownRevision))
        ) {
            clearOverlayPreviewState()
            documentOverlay = null
            overlayClosed = true
        }
        val pending = documentReturn
        if (
            pending != null &&
                pending.artifactId == artifactId &&
                (unavailable ||
                    (pending.revision != null &&
                        hasContent &&
                        pending.revision != markdownRevision))
        ) {
            documentReturn = null
        }
        if (overlayClosed) {
            evictDocumentScopedPreviews(setOf(artifactDocumentImageScope(artifactId)))
        }
    }

    fun prepareNeighbors(visit: ArtifactPreviewVisit, index: Int, ready: Boolean) {
        val slot =
            when {
                overlayPreviewVisit === visit -> overlaySlot
                previewVisit === visit -> rootSlot
                else -> return
            }
        if (visit.edge == ArtifactPreviewEdge.Denied) return
        val visitThreadId = visit.threadId ?: visit.query?.chatThreadId
        if (visitThreadId != null && visitThreadId in catalog.historyUnavailableThreads) return
        val selected = visit.entries[index].source
        val neighbors =
            listOfNotNull(visit.entries.getOrNull(index - 1), visit.entries.getOrNull(index + 1))
                .filter { it.source != selected }
        val adjacent = neighbors.map { it.source }.toSet()
        val removedIds = slot.adjacentIds.filter { it !in adjacent }
        for (removedId in removedIds) {
            slot.adjacentIds.remove(removedId)
            if (!isRetained(removedId)) {
                previewSessions.remove(removedId)?.cancel()
                activePreviews.remove(removedId)
            }
        }
        previewSessions.keys
            .filter { it != selected && it !in adjacent && !isRetained(it) }
            .forEach { previewSessions.remove(it)?.cancel() }
        val addedIds = mutableListOf<String>()
        if (ready) {
            for (entry in neighbors) {
                val neighborId = entry.source
                val isNewAdjacent = slot.adjacentIds.add(neighborId)
                if (neighborId !in activePreviews) {
                    activePreviews[neighborId] =
                        initialPreviewRecord(neighborId, entry.item, visitThreadId, slot)
                    addedIds += neighborId
                } else if (isNewAdjacent) {
                    addedIds += neighborId
                }
            }
        }
        for (id in removedIds) previewObservers.sync(id)
        for (id in addedIds) previewObservers.sync(id)
        if (ready) {
            val unavailable = catalog.historyUnavailableThreads
            for (id in slot.adjacentIds.toList()) {
                val chatId = activePreviews[id]?.effectiveChatId
                if (chatId == null || chatId !in unavailable) readPreview(id)
            }
        }
    }

    internal fun loadPreviewEdge(visit: ArtifactPreviewVisit) {
        val query = visit.query ?: return
        val cursor = visit.nextCursor ?: return
        val visitThreadId = visit.threadId ?: query.chatThreadId
        if (visitThreadId != null && visitThreadId in catalog.historyUnavailableThreads) return
        if (
            !catalog.isAuthorized() ||
                !catalog.active ||
                !catalog.foreground ||
                previewVisit !== visit ||
                previewPageJob?.isActive == true
        ) {
            return
        }
        if (!visit.beginAppend()) return
        previewPageJob = scope.launch {
            try {
                visit.receive(catalog.readPage(query, cursor, forPreview = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val failure = problem(error)
                if (!catalog.isAuthorized() && failure != ArtifactProblem.Denied) return@launch
                if (failure == ArtifactProblem.Denied || failure == ArtifactProblem.Missing) {
                    catalog.onCatalogEdgeFailure(query, failure)
                    visit.denyAccess()
                } else visit.failAppend()
            } finally {
                visit.cancelAppend()
            }
        }
    }

    fun retainDecodedImage(
        id: String,
        source: ArtifactContent.OriginalImage,
        bitmap: Bitmap,
        key: MemoryCache.Key?,
    ) {
        if (!isSelected(id)) return
        val record = activePreviews[id] ?: return
        val preview = record.state
        if (preview.content === source && preview.access != null) {
            val decoded =
                if (source.fallback === bitmap) preview
                else preview.copy(content = source.copy(fallback = bitmap))
            if (decoded !== preview) {
                activePreviews[id] = record.copy(state = decoded)
                previewObservers.sync(id)
            }
            if (key != null) rememberPreview(decoded.copy(content = null), key)
        }
    }

    /** Reads a file again after a failure the person asked to try again. */
    fun retryPreview(id: String) = readPreview(id, refresh = true)

    suspend fun discardUnreadableImage(id: String, file: ArtifactImageFile) {
        val preview = activePreviews[id]?.state ?: return
        if ((preview.content as? ArtifactContent.OriginalImage)?.source === file) {
            file.discardUnreadable()
        }
    }

    suspend fun discardUnreadablePdf(id: String, file: ArtifactPdfFile) {
        val preview = activePreviews[id]?.state ?: return
        if ((preview.content as? ArtifactContent.Pdf)?.source === file) file.discardUnreadable()
    }

    fun retainedExternalImageId(): String? =
        (previewVisit?.initialLink ?: rootSlot.selectedId)?.takeIf {
            it.isInMemoryOnlyArtifactLink()
        }

    fun knownCachedKind(value: String): ArtifactKind? =
        allStatesFor(value).firstNotNullOfOrNull { (it.info?.item ?: it.item)?.kind }

    fun clearSaveResult() {
        mutableSaveResult.value
            ?.takeIf { it.second != ArtifactSaveResult.Saving }
            ?.let(::dismissSaveResult)
    }

    fun save(id: String, destination: () -> OutputStream) {
        if (
            !catalog.isAuthorized() || mutableSaveResult.value?.second == ArtifactSaveResult.Saving
        ) {
            return
        }
        val cached = activePreviews[id]?.state?.access?.save
        mutableSaveResult.value = id to ArtifactSaveResult.Saving
        scope.launch {
            var destinationStarted = false
            val result =
                try {
                    retryArtifactOperation(
                        canRetry = { !destinationStarted && catalog.isAuthorized() },
                    ) {
                        if (!catalog.isAuthorized()) return@retryArtifactOperation null
                        val file =
                            cached
                                ?: readInfo(id).let { info ->
                                    if (!catalog.isAuthorized()) return@retryArtifactOperation null
                                    (info.resource as? ArtifactResource.File)?.let {
                                        (info.resolvedAccess ?: service.fileAccess(it, info.item))
                                            .save
                                    }
                                }
                        if (!catalog.isAuthorized()) return@retryArtifactOperation null
                        if (file == null) ArtifactSaveResult.Denied
                        else {
                            service.save(file) {
                                // The provider may have changed the file even if opening it fails.
                                destinationStarted = true
                                destination()
                            }
                            ArtifactSaveResult.Saved
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ChatAttachmentAccessLost) {
                    withdrawExport(id, saveDenied = true, lostAccess = artifactProblem(error))
                    return@launch
                } catch (error: Exception) {
                    catalog.handleSessionFailure(error)
                    val denied = error.artifactHttpStatus?.let { it in 401..404 } == true
                    if (!catalog.isAuthorized() && !denied) {
                        if (mutableSaveResult.value?.first == id) mutableSaveResult.value = null
                        return@launch
                    }
                    if (denied) ArtifactSaveResult.Denied else ArtifactSaveResult.Failed
                }
            if (
                result == null || (!catalog.isAuthorized() && result != ArtifactSaveResult.Denied)
            ) {
                if (mutableSaveResult.value?.first == id) mutableSaveResult.value = null
                return@launch
            }
            if (result == ArtifactSaveResult.Denied) {
                withdrawExport(id, saveDenied = true)
            } else {
                val feedback = result.takeUnless {
                    it != ArtifactSaveResult.Saving && (!catalog.active || !isSelected(id))
                }
                mutableSaveResult.value = feedback?.let { id to it }
            }
        }
    }

    fun dismissSaveResult(receipt: Pair<String, ArtifactSaveResult>) {
        if (mutableSaveResult.value === receipt) {
            mutableSaveResult.value = null
        }
    }

    internal suspend fun prepareOriginalHandoff(
        id: String,
        original: ArtifactSave,
        copy: File,
        kind: PreviewHandoffKind,
    ): ArtifactSaveResult {
        val opening = kind == PreviewHandoffKind.Open
        fun isCurrent(): Boolean {
            val state = activePreviews[id]?.state ?: return false
            return catalog.isAuthorized() &&
                isSelected(id) &&
                state.access?.save == original &&
                (!opening || state.content.allowsExternalOpen(archive = state.isZip))
        }
        if (!isCurrent()) return ArtifactSaveResult.Denied
        return try {
            // The private temporary destination can be replaced on a recoverable retry.
            retryArtifactOperation(canRetry = ::isCurrent) {
                service.save(original) { copy.outputStream() }
            }
            // A live reference can deliver a new revision under the same filename and MIME type.
            val format =
                if (opening) detectArchiveFormat(original.contentType, original.filename) else null
            if (format != null) {
                val inspected = PreviewFileFormat.Archive(format).inspect(copy, original.filename)
                if (!inspected.allowsExternalOpen()) return ArtifactSaveResult.Denied
            }
            if (isCurrent()) ArtifactSaveResult.Saved else ArtifactSaveResult.Denied
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ChatAttachmentAccessLost) {
            withdrawExport(id, lostAccess = artifactProblem(error))
            ArtifactSaveResult.Denied
        } catch (error: Exception) {
            catalog.handleSessionFailure(error)
            if (error.artifactHttpStatus?.let { it in 401..404 } == true) {
                withdrawExport(id)
                ArtifactSaveResult.Denied
            } else if (isCurrent()) ArtifactSaveResult.Failed else ArtifactSaveResult.Denied
        }
    }

    suspend fun renewMediaAccess(id: String): HttpUrl? {
        if (!catalog.isAuthorized() || id !in activePreviews) return null
        val target = parsePreviewTarget(id, service::parseArtifact)
        if (target is PreviewTarget.ExternalMedia) return null
        val unverifiedTarget =
            (target as? PreviewTarget.MessageLink)?.artifact is MessageArtifact.PublishedFile
        var stage = ReadStage.Unverified
        return try {
            val details = readInfo(id)
            if (!unverifiedTarget) stage = ReadStage.Detail
            if (
                !catalog.isAuthorized() ||
                    failClosedIfUnavailable(id, details) ||
                    id !in activePreviews
            ) {
                return null
            }
            val resource = details.resource as? ArtifactResource.File ?: return null
            val access = details.resolvedAccess ?: service.fileAccess(resource, details.item)
            if (
                !catalog.isAuthorized() ||
                    failClosedIfUnavailable(id, details) ||
                    id !in activePreviews
            ) {
                return null
            }
            val freshUrl = access.url ?: return null
            val mediaContent = service.fileContent(resource, access) as? ArtifactContent.Media
            if (
                !catalog.isAuthorized() ||
                    failClosedIfUnavailable(id, details) ||
                    id !in activePreviews
            ) {
                return null
            }
            if (mediaContent != null) {
                updatePreview(id) {
                    copy(
                        item = details.item,
                        info = details,
                        access = access,
                        content = mediaContent,
                        problem = null,
                    )
                }
            }
            freshUrl
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val errorType = problem(error)
            val revoked =
                errorType == ArtifactProblem.Denied || errorType == ArtifactProblem.Missing
            if (revoked && id in activePreviews) {
                evictPreviewLinkEditors(id)
                previewSessions.remove(id)?.cancel()
                val uploadedVisual = isUploadedVisual(id, target)
                updatePreview(id) {
                    if (isFullScreenMedia || uploadedVisual) forgetImage(this)
                    else previews.remove(id)
                    val inlineSource = target.inlineRevokeSource
                    if (uploadedVisual) {
                        inlineImages.revoke(inlineSource ?: id, errorType)
                    } else if (inlineSource != null) {
                        inlineImages.revoke(inlineSource, errorType)
                    } else if (target is PreviewTarget.Artifact) {
                        revokeCatalogArtifact(target.rawId, info, errorType)
                    }
                    copy(
                        info = info.takeUnless { stage == ReadStage.Unverified },
                        content = null,
                        access = null,
                        problem = errorType,
                    )
                }
            }
            null
        }
    }

    private fun resolvePreview(id: String): ArtifactPreviewState? {
        if (cleared) return null
        val activeRecord = activePreviews[id]
        val record = activeRecord ?: previews.peekKey(id)
        if (record != null) {
            val chatId = record.effectiveChatId
            if (chatId != null && chatId in catalog.historyUnavailableThreads) {
                val problem =
                    if (
                        catalog.workspaceCatalogDenied ||
                            record.state.problem == ArtifactProblem.Denied
                    ) {
                        ArtifactProblem.Denied
                    } else {
                        ArtifactProblem.Missing
                    }
                return ArtifactPreviewState(id, null, problem = problem)
            }
            return if (record === activeRecord) record.state else hydratePreview(record)
        }
        if (catalog.workspaceCatalogDenied) {
            return ArtifactPreviewState(id, null, problem = ArtifactProblem.Denied)
        }
        val selectedUnavailable = slots.any { slot ->
            slot.selectedId == id &&
                (catalog.chatFailure(slot.blockedChatId) != null ||
                    contextChatId(slot)?.let { it in catalog.historyUnavailableThreads } == true)
        }
        if (selectedUnavailable) {
            return ArtifactPreviewState(id, null, problem = ArtifactProblem.Missing)
        }
        return null
    }

    private fun clearOverlayPreviewState() {
        val overlayIds = overlaySlot.allIds()
        overlays.clear(overlayIds)
        val previousSelected = overlaySlot.selectedId
        val overlayVisitIds =
            overlayPreviewVisit?.entries?.mapTo(linkedSetOf()) { it.source }.orEmpty()
        val rootVisitIds = previewVisit?.entries?.mapTo(hashSetOf()) { it.source }.orEmpty()
        overlaySlot.clear()
        clearStaleSaveResult()
        val syncedIds = linkedSetOf<String>()
        for (id in overlayIds) {
            if (!rootSlot.contains(id)) {
                previewSessions.remove(id)?.cancel()
                if (activePreviews.remove(id) != null || id == previousSelected) syncedIds += id
            }
        }
        for (id in overlayIds + overlayVisitIds) {
            if (!rootSlot.contains(id) && id !in rootVisitIds) {
                failedLocalPdfs.remove(id)
                failedLocalFiles.remove(id)
            }
        }
        syncedIds.forEach(previewObservers::sync)
    }

    private fun clearStaleSaveResult() {
        val currentSave = mutableSaveResult.value ?: return
        if (currentSave.second == ArtifactSaveResult.Saving || isSelected(currentSave.first)) {
            return
        }
        mutableSaveResult.value = null
    }

    private fun releasePreviewOriginal(
        record: PreviewRecord,
        selected: Boolean,
    ): PreviewRecord {
        val released =
            when (val content = record.state.content) {
                is ArtifactContent.OriginalImage ->
                    record.state.copy(content = ArtifactContent.PreparedImage(content.fallback))
                is ArtifactContent.Pdf ->
                    if (selected && !content.prepared) record.state
                    else record.state.copy(content = ArtifactContent.PreparedPdf)
                is ArtifactContent.ReadyFile ->
                    if (content.source == null || (selected && !content.prepared)) record.state
                    else record.state.copy(content = ArtifactContent.PreparedFile)
                else -> record.state
            }
        return if (released === record.state) record else record.copy(state = released)
    }

    private fun failClosedPreview(
        id: String,
        threadId: String,
        state: ArtifactPreviewState? = null,
    ) {
        val existing = activePreviews[id]
        if (
            existing != null &&
                isRetained(id) &&
                state?.info == null &&
                existing.state.isTerminalRevocation()
        ) {
            previewSessions.remove(id)?.cancel()
            val existingChatId = existing.effectiveChatId
            if (existingChatId == null || existingChatId !in catalog.historyUnavailableThreads) {
                activePreviews[id] = existing.copy(sourceChatId = threadId)
            }
            previewObservers.sync(id)
            return
        }
        val mediaState =
            (listOfNotNull(state) + allStatesFor(id)).firstOrNull {
                it.isFullScreenMedia || it.isZip || it.isSqlite
            }
        evictPreviewLinkEditors(id, state)
        previewSessions.remove(id)?.cancel()
        activePreviews.remove(id)
        if (mediaState != null) {
            forgetImage(mediaState)
        } else {
            previews.remove(id)
        }
        invalidateDocuments(setOf(id))
        overlays.clear(setOf(id))
        for (slot in slots) {
            if (slot.selectedId == id) slot.blockedChatId = threadId
            else slot.adjacentIds.remove(id)
        }
        previewObservers.sync(id)
    }

    private fun failClosedIfUnavailable(id: String, info: ArtifactInfo): Boolean {
        val resolvedChatId = info.sourceChatId ?: return false
        if (resolvedChatId !in catalog.historyUnavailableThreads) return false
        failClosedPreview(
            id = id,
            threadId = resolvedChatId,
            state =
                activePreviews[id]?.state?.copy(info = info)
                    ?: ArtifactPreviewState(id, info.item, info = info),
        )
        return true
    }

    private fun localPreviewFile(id: String): File? =
        listOfNotNull(overlayPreviewVisit, previewVisit).firstNotNullOfOrNull { visit ->
            visit.entries.firstOrNull { it.source == id && it.localFile != null }?.localFile
        }

    private fun evictMatching(
        source: MutableMap<String, PreviewRecord>,
        evicted: MutableMap<String, PreviewRecord>,
        predicate: (String, PreviewRecord) -> Boolean,
    ) {
        val iterator = source.entries.iterator()
        while (iterator.hasNext()) {
            val (id, record) = iterator.next()
            if (predicate(id, record)) {
                evictPreviewLinkSources(record.state)
                evicted.putIfAbsent(id, record)
                iterator.remove()
            }
        }
    }

    private fun forgetEvictedMedia(records: Collection<PreviewRecord>) {
        // Release image caches after iterating `previews` because `forgetImage` mutates `previews`.
        records
            .filter { it.state.isFullScreenMedia || it.state.isZip || it.state.isSqlite }
            .forEach {
                forgetImage(it.state)
            }
    }

    private fun evictDocumentScopedPreviews(scopes: Set<String>) {
        val evictedScoped = linkedMapOf<String, PreviewRecord>()
        evictMatching(previews, evictedScoped) { previewId, record ->
            previewId !in activePreviews && record.effectiveChatId in scopes
        }
        if (evictedScoped.isNotEmpty()) {
            forgetEvictedMedia(evictedScoped.values)
            evictedScoped.keys.forEach(previewObservers::sync)
        }
    }

    private fun invalidateDocuments(ids: Set<String>) {
        if (ids.isEmpty()) return
        val scopes = ids.mapTo(mutableSetOf(), ::artifactDocumentImageScope)
        inlineImages.invalidate(scopes)
        if (documentOverlay?.openerArtifactId in ids) {
            clearOverlayPreviewState()
            documentOverlay = null
        }
        evictDocumentScopedPreviews(scopes)
        if (documentReturn?.artifactId in ids) documentReturn = null
    }

    private fun hydratePreview(recent: PreviewRecord): ArtifactPreviewState {
        val bitmap = recent.imageKey?.let(service.images::cachedBitmap)
        return if (bitmap == null) {
            recent.state
        } else {
            recent.state.copy(content = ArtifactContent.Image(bitmap, recent.imageKey))
        }
    }

    private fun initialPreviewRecord(
        id: String,
        item: ArtifactItem?,
        sourceChatId: String?,
        slot: PreviewSlot,
    ): PreviewRecord {
        val contextChatId =
            sourceChatId
                ?: visitFor(slot)?.let { it.threadId ?: it.query?.chatThreadId }
                ?: if (!slot.isOverlay) catalog.catalogContextChatId else null
        val cached = previews[id]
        if (cached != null) {
            val hydrated = hydratePreview(cached)
            return PreviewRecord(
                state = hydrated,
                identity = cached.identity,
                sourceChatId =
                    hydrated.info?.sourceChatId
                        ?: sourceChatId
                        ?: cached.sourceChatId
                        ?: contextChatId,
            )
        }
        val info = if (item == null) knownMessageSiteInfo(id) else null
        return PreviewRecord(
            state = ArtifactPreviewState(id, item ?: info?.item, info = info),
            identity = PreviewIdentity(service.parseArtifact(id)?.canonicalLink),
            sourceChatId = info?.sourceChatId ?: contextChatId,
        )
    }

    private val ArtifactContent?.pinnedSource: PinnedDiskFile?
        get() =
            when (this) {
                is ArtifactContent.OriginalImage -> source
                is ArtifactContent.Pdf -> source
                is ArtifactContent.ReadyFile -> source
                else -> null
            }

    private fun releasePinnedContent(id: String, file: PinnedDiskFile) {
        if (cleared) return
        val record = activePreviews[id] ?: return
        val content = record.state.content
        if (content.pinnedSource !== file) return
        if (content is ArtifactContent.ReadyFile) overlays.clear(setOf(id))
        val session = previewSessions[id]
        session?.file = null
        val fallback =
            (content as? ArtifactContent.OriginalImage)?.let {
                ArtifactContent.PreparedImage(it.fallback)
            }
        val readStartedAt = record.state.readStartedAt.takeIf { session?.job?.isActive == true }
        activePreviews[id] =
            record.copy(
                state = record.state.copy(content = fallback, readStartedAt = readStartedAt),
            )
        previewObservers.sync(id)
    }

    private fun rememberPreview(preview: ArtifactPreviewState, fitted: MemoryCache.Key? = null) {
        val active = activePreviews[preview.id] ?: return
        val sourceChatId =
            preview.info?.sourceChatId ?: active.effectiveChatId ?: contextChatIdFor(preview.id)
        val stored =
            when (val content = preview.content) {
                is ArtifactContent.Image ->
                    active.copy(
                        state = preview.copy(content = null),
                        sourceChatId = sourceChatId,
                        imageKey = content.memoryKey,
                    )
                is ArtifactContent.HostedWeb ->
                    active.copy(
                        state =
                            preview.copy(
                                content = null,
                                info = preview.info?.copy(browserUrl = null),
                            ),
                        sourceChatId = sourceChatId,
                    )
                else -> active.copy(state = preview, sourceChatId = sourceChatId, imageKey = fitted)
            }
        previews[preview.id] = stored
        if (stored.state.content != null) {
            val documents = previews.values.filter { it.state.content != null }
            if (documents.size > 3) {
                val evictedId = documents.first().state.id
                previews.remove(evictedId)
                previewObservers.sync(evictedId)
            }
        }
        if (previews.size > 64) {
            val evictedId = previews.keys.first()
            previews.remove(evictedId)
            previewObservers.sync(evictedId)
        }
    }

    private fun forgetImage(previous: ArtifactPreviewState) {
        previews.remove(previous.id)
        previous.access?.version?.let { version -> inlineImages.forgetVersion(version) }
        catalog.evictThumbnailsFor(previous.id)
        if (previous.isPdf) failedLocalPdfs.add(previous.id)
        if (previous.isZip || previous.isSqlite) failedLocalFiles.add(previous.id)
    }

    private fun withdrawExport(
        id: String,
        saveDenied: Boolean = false,
        lostAccess: ArtifactProblem? = null,
    ) {
        if (lostAccess != null) {
            evictPreviewLinkEditors(id)
            overlays.clear(setOf(id))
            val candidate = allStatesFor(id).firstOrNull()
            if (candidate != null) forgetImage(candidate) else previews.remove(id)
            val revokeSource =
                parsePreviewTarget(id, service::parseArtifact).inlineRevokeSource ?: id
            inlineImages.revoke(revokeSource, lostAccess)
            previewSessions.remove(id)?.cancel()
            activePreviews[id]?.let { record ->
                activePreviews[id] =
                    record.copy(
                        state = ArtifactPreviewState(id, record.state.item, problem = lostAccess),
                        sourceChatId = record.effectiveChatId,
                    )
            }
        } else {
            previews.peekKey(id)?.let { previews[id] = it.copy(state = it.state.withoutSave()) }
            activePreviews[id]?.let { activePreviews[id] = it.copy(state = it.state.withoutSave()) }
        }
        if (saveDenied) {
            mutableSaveResult.value =
                if (catalog.active && isSelected(id)) id to ArtifactSaveResult.Denied else null
        }
        previewObservers.sync(id)
    }

    private fun isUploadedVisual(id: String, target: PreviewTarget): Boolean =
        when (target) {
            is PreviewTarget.ChatAttachment -> target.isVisualChatAttachment
            is PreviewTarget.MessageLink ->
                (target.artifact as? MessageArtifact.AuthenticatedFile)?.let { file ->
                    val kind = knownCachedKind(id) ?: inlineImages.knownVisualKind(id) ?: file.kind
                    kind == ArtifactKind.Image || kind.isVideoKind
                } == true
            is PreviewTarget.ExternalMedia,
            is PreviewTarget.Artifact -> false
        }

    private fun shouldEvictPreviewForChat(record: PreviewRecord, evictedThreadId: String): Boolean {
        val chatId = record.effectiveChatId
        return chatId == null || chatId == evictedThreadId
    }

    private val ArtifactContent?.isPlaceholder: Boolean
        get() =
            this is ArtifactContent.PreparedImage ||
                this is ArtifactContent.PreparedPdf ||
                this is ArtifactContent.PreparedFile

    private fun canReadPreview(id: String): Boolean =
        catalog.isAuthorized() && catalog.active && catalog.foreground && !isVisitDeniedFor(id)

    private fun readPreview(id: String, refresh: Boolean = false) {
        if (!canReadPreview(id)) return
        val record = activePreviews[id] ?: return
        val before = record.state
        val promote =
            isSelected(id) &&
                (before.content.isPlaceholder ||
                    (before.content as? ArtifactContent.OriginalImage)?.prepared == true ||
                    (before.content as? ArtifactContent.Pdf)?.prepared == true ||
                    (before.content as? ArtifactContent.ReadyFile)?.prepared == true)
        if (!refresh) {
            val previous = previewSessions[id]?.job
            if (previous?.isActive == true && !promote) return
            if (previous != null && (before.problem != null || before.content != null && !promote))
                return
        }
        val previewThreadId = record.effectiveChatId ?: contextChatIdFor(id)
        if (previewThreadId != null && previewThreadId in catalog.historyUnavailableThreads) {
            failClosedPreview(id, previewThreadId, before)
            return
        }
        val session = previewSessions.getOrPut(id, ::PreviewSession)
        session.job?.cancel()
        val startedAt =
            before.readStartedAt.takeIf { !refresh && before.content.isPlaceholder }
                ?: markContentReadStart(catalog.snapshotClock)
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                updatePreview(id) { copy(problem = null, readStartedAt = startedAt) }
                readPreviewContent(id, session)
            }
        session.job = job
        job.start()
    }

    private suspend fun readPreviewContent(id: String, session: PreviewSession) {
        val job = currentCoroutineContext()[Job]
        val target = parsePreviewTarget(id, service::parseArtifact)
        // Unverified URL metadata describes the URL. Only reading it establishes access.
        val unverifiedTarget =
            target is PreviewTarget.ExternalMedia ||
                (target as? PreviewTarget.MessageLink)?.artifact is MessageArtifact.PublishedFile
        val verifiedDetail =
            !unverifiedTarget &&
                (target as? PreviewTarget.MessageLink)?.artifact !is MessageArtifact.HostedSite
        do {
            session.file?.handOffToViewer()
            var stage = ReadStage.Unverified
            try {
                retryArtifactOperation(
                    canRetry = catalog::isAuthorized,
                    refresh = session.refresh,
                ) { remainingRetries ->
                    if (!catalog.isAuthorized()) return@retryArtifactOperation
                    stage = ReadStage.Unverified
                    val info = resolvePreviewInfo(id) ?: return@retryArtifactOperation
                    if (!catalog.isAuthorized()) return@retryArtifactOperation
                    if (verifiedDetail) {
                        stage = ReadStage.Detail
                        target.inlineRevokeSource?.let(inlineImages::clearRevocation)
                    }
                    applyResolvedInfo(id, info)
                    loadPreviewContent(
                        id = id,
                        info = info,
                        remainingRetries = remainingRetries,
                        onFileAccess = {
                            if (!unverifiedTarget) {
                                stage = ReadStage.FileAccess
                                if (target is PreviewTarget.Artifact) {
                                    clearCatalogFileRevocation(info.resource)
                                }
                            }
                        },
                    )
                }
                if (
                    isSelected(id) &&
                        activePreviews[id]?.state?.content.isPlaceholder &&
                        session.job === job
                ) {
                    // The neighbor became selected while loading. Recheck access to the original.
                    session.job = null
                    readPreview(id)
                    return
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val problem = artifactProblem(error)
                if (!catalog.isAuthorized() && problem != ArtifactProblem.Denied) return
                if (
                    !session.refresh.pending ||
                        error.isWorkspaceSessionFailure() ||
                        problem == ArtifactProblem.Denied ||
                        problem == ArtifactProblem.Missing
                ) {
                    handlePreviewFailure(id, error, target, unverifiedTarget, stage)
                    return
                }
            }
        } while (session.refresh.pending && session.job === job && canReadPreview(id))
    }

    private fun resolveSitePreviewUrl(
        siteUrl: HttpUrl,
        authorized: HostedArtifactPreviewDetails,
    ): HttpUrl =
        if (
            siteUrl.encodedPath == "/" &&
                siteUrl.encodedQuery == null &&
                siteUrl.encodedFragment == null
        ) {
            authorized.url
        } else {
            authorized.url
                .newBuilder()
                .encodedPath(siteUrl.encodedPath)
                .encodedQuery(siteUrl.encodedQuery)
                .encodedFragment(siteUrl.encodedFragment)
                .build()
        }

    private fun resolveSiteBrowserUrl(
        siteUrl: HttpUrl,
        authorized: HostedArtifactPreviewDetails,
    ): HttpUrl =
        if (authorized.expiresAt != null) resolveSitePreviewUrl(siteUrl, authorized) else siteUrl

    private suspend fun readInfo(id: String): ArtifactInfo {
        val visit = previewVisit
        return if (
            restoredFavorite == id ||
                (visit?.query?.filter == ArtifactFilter.Favorites &&
                    visit.entries.any { it.source == id })
        ) {
            catalog.actions.favoriteInfo(id)
        } else service.info(id)
    }

    private suspend fun resolvePreviewInfo(id: String): ArtifactInfo? {
        val details = readInfo(id)
        if (failClosedIfUnavailable(id, details)) return null
        return details
    }

    private suspend fun publishContent(id: String, content: ArtifactContent) {
        if (!catalog.isAuthorized()) return
        updatePreview(id) {
            withLoadedContent(content).also {
                when {
                    content.isPlaceholder ||
                        content is ArtifactContent.LocalPdf ||
                        (content is ArtifactContent.FilePreview &&
                            content != ArtifactContent.Unsupported) -> Unit
                    it.hasReadableContent -> rememberPreview(it)
                    else -> previews.remove(id)
                }
            }
        }
    }

    private fun ArtifactPreviewState.withLoadedContent(
        loaded: ArtifactContent,
    ): ArtifactPreviewState {
        if (loaded is ArtifactContent.HostedWeb) {
            val updatedInfo = info?.let { current ->
                current.copy(
                    item =
                        current.item.copy(
                            thumbnail = loaded.coverUrl ?: current.item.thumbnail,
                        ),
                    browserUrl = loaded.browserUrl,
                )
            }
            return copy(
                item = updatedInfo?.item ?: item,
                content = loaded,
                problem = null,
                info = updatedInfo,
            )
        }
        val genericType = (loaded as? ArtifactContent.FilePreview).genericFileType
        if (!isSqlite || genericType == null) return copy(content = loaded, problem = null)
        return copy(
            content = loaded,
            problem = null,
            item = item?.copy(kind = ArtifactKind.File),
            info = info?.let { it.copy(item = it.item.copy(kind = ArtifactKind.File)) },
            access =
                access?.let {
                    it.copy(type = genericType, save = it.save?.copy(contentType = genericType))
                },
        )
    }

    private suspend fun applyResolvedInfo(id: String, info: ArtifactInfo) {
        updatePreview(id) {
            val previousFile = this.info?.mediaFileId
            val promotedKind =
                item?.kind?.takeIf {
                    info.item.kind == ArtifactKind.File &&
                        (it == ArtifactKind.Pdf ||
                            it == ArtifactKind.Zip ||
                            it == ArtifactKind.Database)
                }
            val file =
                info.mediaFileId
                    ?: (info.resource as? ArtifactResource.File)?.fileId.takeIf {
                        promotedKind != null
                    }
            val identified = previousFile != null && file != null
            val sameResource =
                if (identified) previousFile == file else this.info?.resource == info.resource
            if (!sameResource) {
                previews.remove(id)
                linkEditors.evict(this.linkSource)
                overlays.clear(setOf(id))
                if (identified) forgetImage(this)
            } else if (this.info?.linkSource != null && this.info.linkSource != info.linkSource) {
                linkEditors.evict(this.info.linkSource)
            }
            val promotedInfo =
                if (sameResource && promotedKind != null) {
                    info.copy(item = info.item.copy(kind = promotedKind))
                } else info
            val effectiveInfo =
                if (
                    sameResource && promotedInfo.browserUrl == null && this.info?.browserUrl != null
                ) {
                    promotedInfo.copy(browserUrl = this.info.browserUrl)
                } else promotedInfo
            copy(
                item = effectiveInfo.item,
                info = effectiveInfo,
                access = access.takeIf { sameResource },
                content = content.takeIf { sameResource },
            )
        }
    }

    private suspend fun loadPreviewContent(
        id: String,
        info: ArtifactInfo,
        remainingRetries: Int,
        onFileAccess: () -> Unit,
    ) {
        val content =
            when (val resource = info.resource) {
                is ArtifactResource.File -> return loadFileContent(id, info, resource, onFileAccess)
                is ArtifactResource.Site -> {
                    val authorized = service.sitePreview(resource)
                    ArtifactContent.HostedWeb(
                        url = resolveSitePreviewUrl(resource.url, authorized),
                        remainingRetries = remainingRetries,
                        browserUrl = resolveSiteBrowserUrl(resource.url, authorized),
                        coverUrl = authorized.coverUrl,
                    )
                }
                is ArtifactResource.ResolvedHtml ->
                    ArtifactContent.HostedWeb(resource.url, remainingRetries)
                ArtifactResource.Unsupported -> ArtifactContent.Unsupported
            }
        publishContent(id, content)
    }

    private suspend fun loadFileContent(
        id: String,
        info: ArtifactInfo,
        resource: ArtifactResource.File,
        onFileAccess: () -> Unit,
    ) {
        val access = info.resolvedAccess ?: service.fileAccess(resource, info.item)
        onFileAccess()
        val pdf =
            access.isPdf &&
                (info.item.kind == ArtifactKind.Pdf || info.item.kind == ArtifactKind.File)
        val supportsArchive =
            info.item.kind == ArtifactKind.Zip || info.item.kind == ArtifactKind.File
        val archiveFormat = if (supportsArchive) access.archiveFormat else null
        val supportsSqlite =
            info.item.kind == ArtifactKind.Database || info.item.kind == ArtifactKind.File
        val format =
            when {
                archiveFormat != null -> PreviewFileFormat.Archive(archiveFormat)
                supportsSqlite && access.isSqlite -> PreviewFileFormat.Database
                else -> null
            }
        val archive = format is PreviewFileFormat.Archive
        val sqlite = format == PreviewFileFormat.Database
        val resolvedKind =
            when {
                pdf && info.item.kind == ArtifactKind.File -> ArtifactKind.Pdf
                archive && info.item.kind == ArtifactKind.File -> ArtifactKind.Zip
                sqlite && info.item.kind == ArtifactKind.File -> ArtifactKind.Database
                !pdf && info.item.kind == ArtifactKind.Pdf && access.url != null ->
                    fileArtifactKind(access.type, access.name)
                !archive && info.item.kind == ArtifactKind.Zip && access.url != null ->
                    fileArtifactKind(access.type, access.name)
                !sqlite && info.item.kind == ArtifactKind.Database && access.url != null ->
                    fileArtifactKind(access.type, access.name)
                else -> info.item.kind
            }
        val image = resolvedKind == ArtifactKind.Image
        val fullScreenMedia = image || resolvedKind.isVideoKind || pdf
        val prepareImage = image && !isSelected(id)
        val preparePdf = pdf && !isSelected(id)
        val prepareFile = format != null && !isSelected(id)
        val initialAccess =
            if (prepareImage || preparePdf || prepareFile) access.copy(save = null) else access
        val previous = activePreviews[id]?.state
        val sameFile = access.pointsToSameImage(previous?.access)
        val replaced = previous?.access?.url != null && !sameFile
        val displayed = previous?.content.takeIf { sameFile }
        val resolvedInfo =
            if (info.item.kind == resolvedKind) info
            else info.copy(item = info.item.copy(kind = resolvedKind))
        updatePreview(id) {
            if (
                this.access?.linkSource != null &&
                    this.access.linkSource != initialAccess.linkSource
            ) {
                linkEditors.evict(this.access.linkSource)
            }
            val demotedPdf = !pdf && this.item?.kind == ArtifactKind.Pdf
            val demotedFile =
                (!archive && this.item?.kind == ArtifactKind.Zip) ||
                    (!sqlite && this.item?.kind == ArtifactKind.Database)
            if (demotedFile || (format != null && replaced)) overlays.clear(setOf(id))
            if ((fullScreenMedia || format != null) && !sameFile) {
                previews.remove(id)
                if (replaced) forgetImage(this)
            } else if (demotedPdf || demotedFile) {
                previews.remove(id)
            }
            copy(
                item = resolvedInfo.item,
                info = resolvedInfo,
                access = initialAccess,
                content =
                    content.takeIf {
                        !demotedPdf &&
                            !demotedFile &&
                            ((!fullScreenMedia && format == null) || sameFile)
                    },
            )
        }
        val localPdf = if (pdf && canUseLocalPdf(id)) localPreviewFile(id) else null
        val readableLocalPdf =
            if (localPdf != null) {
                val readable = withContext(Dispatchers.IO) { localPdf.isFile && localPdf.canRead() }
                if (!readable) failedLocalPdfs.add(id)
                readable && canUseLocalPdf(id)
            } else false
        if (image && access.isRasterImage) {
            val loaded =
                service.images.withFile(
                    checkNotNull(access.url),
                    access.version,
                    cachedOnly = prepareImage,
                    fallbackCacheKey = access.uploadedImageCacheKey,
                ) { file ->
                    publishFile(id, file, access, initialAccess) { held, neighboring ->
                        ArtifactContent.OriginalImage(
                            held.viewerSource,
                            content?.previewBitmap,
                            prepared = neighboring,
                        )
                    }
                }
            if (loaded != null) return
        } else if (pdf && !readableLocalPdf) {
            val loaded =
                service.pdfs.withFile(
                    checkNotNull(access.url),
                    access.version,
                    cachedOnly = preparePdf,
                ) { file ->
                    publishFile(id, file, access, initialAccess) { held, neighboring ->
                        ArtifactContent.Pdf(held.viewerSource, prepared = neighboring)
                    }
                }
            if (loaded != null) return
        } else if (format != null) {
            return loadInspectedFile(
                id,
                format,
                access,
                initialAccess,
                access.sizeBytes ?: resource.sizeBytes,
                prepareFile,
            )
        }
        val content =
            when {
                prepareImage ->
                    ArtifactContent.PreparedImage(
                        displayed?.previewBitmap
                            ?: optionalPreviewThumbnail(
                                    service.independentThumbnailUrl(resolvedInfo, access.url),
                                )
                                ?.bitmap,
                    )
                preparePdf -> ArtifactContent.PreparedPdf
                readableLocalPdf -> ArtifactContent.LocalPdf
                else -> service.fileContent(resource, access)
            }
        publishContent(id, content)
    }

    private suspend fun loadInspectedFile(
        id: String,
        format: PreviewFileFormat,
        access: ArtifactAccess,
        initialAccess: ArtifactAccess,
        knownSize: Long?,
        preparing: Boolean,
    ) {
        if (!preparing && id !in failedLocalFiles) {
            localPreviewFile(id)?.let { local ->
                val inspected = format.inspect(local, access.name)
                if (
                    inspected != ArtifactContent.ZipInvalid &&
                        inspected != ArtifactContent.SqliteInvalid
                ) {
                    return publishContent(id, inspected)
                }
                failedLocalFiles.add(id)
            }
        }
        if (knownSize != null && knownSize > format.byteLimit) {
            return publishContent(
                id,
                if (preparing) ArtifactContent.PreparedFile else format.oversized,
            )
        }
        val terminal =
            try {
                service.zips.withFile(
                    checkNotNull(access.url),
                    access.version,
                    cachedOnly = preparing,
                ) { file ->
                    val inspected = format.inspect(file.file, access.name)
                    when (inspected) {
                        is ArtifactContent.ReadyFile ->
                            publishFile(id, file, access, initialAccess) { _, neighboring ->
                                when (inspected) {
                                    is ArtifactContent.Zip ->
                                        inspected.copy(source = file, prepared = neighboring)
                                    is ArtifactContent.Sqlite ->
                                        inspected.copy(source = file, prepared = neighboring)
                                }
                            }
                        ArtifactContent.ZipInvalid,
                        ArtifactContent.ZipUnsafe,
                        ArtifactContent.SqliteInvalid,
                        ArtifactContent.Unsupported -> file.discardUnreadable()
                        else -> Unit
                    }
                    inspected
                }
            } catch (_: ResponseLimitExceeded) {
                format.oversized
            }
        if (terminal is ArtifactContent.ReadyFile) return
        // A neighbor must go back through file access on selection, even on a terminal cache hit.
        publishContent(id, if (preparing) ArtifactContent.PreparedFile else checkNotNull(terminal))
    }

    private suspend fun publishFile(
        id: String,
        file: PinnedDiskFile,
        access: ArtifactAccess,
        initialAccess: ArtifactAccess,
        buildContent: ArtifactPreviewState.(PreviewFile, Boolean) -> ArtifactContent,
    ) {
        if (!catalog.isAuthorized()) return
        val current = previewSessions[id]?.file
        val held = current?.takeIf { it.file === file } ?: PreviewFile(file)
        val neighboring = !isSelected(id)
        updatePreview(id, held) {
            copy(
                // Finishing the file read cannot restore withdrawn export access.
                access =
                    when {
                        this.access !== initialAccess -> this.access
                        neighboring -> access.copy(save = null)
                        else -> access
                    },
                content = buildContent(held, neighboring),
                problem = null,
            )
        }
    }

    private fun observeFileRelease(id: String, file: PinnedDiskFile) {
        val ownerThread = Thread.currentThread()
        file.onRelease {
            if (Thread.currentThread() === ownerThread) releasePinnedContent(id, file)
            else scope.launch { releasePinnedContent(id, file) }
        }
    }

    private suspend fun handlePreviewFailure(
        id: String,
        error: Exception,
        target: PreviewTarget,
        unverifiedTarget: Boolean,
        stage: ReadStage,
    ) {
        val errorType = problem(error)
        val revoked = errorType == ArtifactProblem.Denied || errorType == ArtifactProblem.Missing
        val discardContent = revoked || errorType == ArtifactProblem.Unsupported
        if (revoked) {
            evictPreviewLinkEditors(id, activePreviews[id]?.state)
            overlays.clear(setOf(id))
        }
        val uploadedVisual = revoked && isUploadedVisual(id, target)
        updatePreview(id) {
            val failClosedFile = isFullScreenMedia || isZip || isSqlite
            if (revoked) {
                if (failClosedFile || uploadedVisual) forgetImage(this) else previews.remove(id)
                if (uploadedVisual) {
                    inlineImages.revoke(target.inlineRevokeSource ?: id, errorType)
                } else if (stage == ReadStage.Unverified) {
                    val inlineSource = target.inlineRevokeSource
                    val site =
                        (target as? PreviewTarget.MessageLink)?.artifact
                            as? MessageArtifact.HostedSite
                    if (inlineSource != null) {
                        inlineImages.revoke(inlineSource, errorType)
                    } else if (site != null) {
                        inlineImages.covers.revoke(site.canonicalLink, errorType)
                    } else if (target is PreviewTarget.Artifact) {
                        revokeCatalogArtifact(target.rawId, info, errorType)
                    }
                } else if (stage == ReadStage.Detail && target is PreviewTarget.Artifact) {
                    revokeCatalogArtifact(target.rawId, info, errorType)
                }
            } else if (discardContent) {
                previews.remove(id)
            }
            copy(
                item = item.takeUnless { revoked && unverifiedTarget },
                info =
                    when {
                        revoked && stage == ReadStage.Unverified -> null
                        revoked && stage == ReadStage.Detail -> info?.copy(browserUrl = null)
                        else -> info
                    },
                content =
                    content.takeIf {
                        !discardContent &&
                            (hasReadableContent ||
                                (content is ArtifactContent.LocalPdf && canUseLocalPdf(id)) ||
                                content is ArtifactContent.Media ||
                                (content as? ArtifactContent.PreparedImage)?.bitmap != null)
                    },
                access =
                    access.takeUnless {
                        revoked && (stage != ReadStage.FileAccess || failClosedFile)
                    },
                problem =
                    if (revoked && stage == ReadStage.FileAccess && !failClosedFile)
                        ArtifactProblem.Unavailable
                    else errorType,
            )
        }
    }

    private suspend fun optionalPreviewThumbnail(url: String?): ArtifactContent.Image? =
        try {
            service.thumbnail(url, edge = 1440)?.image
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            catalog.handleSessionFailure(error)
            null
        }

    private suspend fun updatePreview(
        id: String,
        file: PreviewFile? = null,
        change: ArtifactPreviewState.() -> ArtifactPreviewState,
    ) {
        currentCoroutineContext().ensureActive()
        val record = activePreviews[id] ?: return
        val preview = record.state
        val next = preview.change()
        val previous = (preview.content as? ArtifactContent.Text)?.markdown
        val replacement = (next.content as? ArtifactContent.Text)?.markdown
        val hasContent = next.content != null
        val unavailable = next.content == null && next.problem != null
        val scopeInvalidated =
            (previous != null && previous.revision != replacement?.revision) || unavailable
        val documentScopes =
            if (scopeInvalidated) setOf(artifactDocumentImageScope(id)) else emptySet()
        if (documentScopes.isNotEmpty()) {
            inlineImages.invalidate(documentScopes)
        }
        reconcileDocumentState(id, replacement?.revision, hasContent, unavailable)
        if (unavailable) {
            overlays.clear(setOf(id))
        }
        if (documentScopes.isNotEmpty()) {
            evictDocumentScopedPreviews(documentScopes)
        }
        file?.retain()
        activePreviews[id] = record.copy(state = next)
        val source = next.content.pinnedSource
        if (source !== preview.content.pinnedSource) {
            previewSessions[id]?.file = file
            if (source != null) observeFileRelease(id, source)
        }
        previewObservers.sync(id)
        if (next.content !== preview.content && next.problem == null) {
            if (next.content is ArtifactContent.HostedWeb) {
                (next.info?.resource as? ArtifactResource.Site)?.let { site ->
                    inlineImages.covers.clearRevocation(site.url.toString())
                }
            } else if (next.hasReadableContent && isSelected(id)) {
                val target = parsePreviewTarget(id, service::parseArtifact)
                if (
                    target is PreviewTarget.ExternalMedia ||
                        (target as? PreviewTarget.MessageLink)?.artifact is
                            MessageArtifact.PublishedFile
                ) {
                    target.inlineRevokeSource?.let(inlineImages::clearRevocation)
                }
            }
        }
        // Animated drawables and SVGs can open without retaining a decoded bitmap.
        if (
            next.content !== preview.content &&
                next.access != null &&
                (next.content is ArtifactContent.OriginalImage ||
                    next.content is ArtifactContent.Image) &&
                isSelected(id)
        ) {
            inlineImages.retryFailedThumbnails(id)
        }
    }

    private fun clearCatalogFileRevocation(resource: ArtifactResource) {
        val url = (resource as? ArtifactResource.File)?.url ?: return
        val source = parsePreviewTarget(url, service::parseArtifact).inlineRevokeSource ?: return
        inlineImages.clearRevocation(source)
    }

    private fun revokeCatalogArtifact(
        artifactId: String,
        info: ArtifactInfo?,
        problem: ArtifactProblem,
    ) {
        inlineImages.covers.revokeArtifact(artifactId, problem)
        when (val resource = info?.resource) {
            is ArtifactResource.Site -> inlineImages.covers.revoke(resource.url.toString(), problem)
            is ArtifactResource.File -> {
                val source =
                    parsePreviewTarget(resource.url, service::parseArtifact).inlineRevokeSource
                if (source != null) inlineImages.revoke(source, problem)
            }
            else -> Unit
        }
    }

    private fun problem(error: Exception): ArtifactProblem {
        catalog.handleSessionFailure(error)
        return artifactProblem(error)
    }

    private fun evictPreviewLinkEditors(
        id: String,
        preview: ArtifactPreviewState? = null,
    ) {
        evictPreviewLinkSources(preview)
        allStatesFor(id).forEach(::evictPreviewLinkSources)
    }

    private fun evictPreviewLinkSources(preview: ArtifactPreviewState?) {
        if (preview == null) return
        linkEditors.evict(preview.access?.linkSource)
        linkEditors.evict(preview.info?.linkSource)
    }
}

private fun ArtifactPreviewState.isTerminalRevocation(): Boolean =
    content == null &&
        info == null &&
        (problem == ArtifactProblem.Denied || (problem == ArtifactProblem.Missing && item == null))

private fun ArtifactPreviewState.withoutSave(): ArtifactPreviewState =
    copy(access = access?.copy(save = null, previewOnly = true))
