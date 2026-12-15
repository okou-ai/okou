package ai.okou.android.artifacts

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.R
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.markContentReadStart
import ai.okou.android.state.KeyedStateStore
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import coil3.memory.MemoryCache
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okio.ByteString

internal class PreviewSlot(val isOverlay: Boolean) {
    var selectedId: String? = null
    var sourceChatId: String? = null
    val adjacentIds = linkedSetOf<String>()

    fun contains(id: String): Boolean = selectedId == id || id in adjacentIds

    fun allIds(): Set<String> =
        linkedSetOf<String>().apply {
            selectedId?.let(::add)
            addAll(adjacentIds)
        }

    fun clear() {
        selectedId = null
        sourceChatId = null
        adjacentIds.clear()
    }
}

/** Owns preview selection slots, caches, document overlays, reads, and export state. */
internal class ArtifactPreviewStore(
    private val service: ArtifactService,
    private val scope: CoroutineScope,
    private val inlineImages: InlineArtifactImages,
    private val linkEditors: ArtifactLinkCache,
    private val isActive: () -> Boolean,
    private val isForeground: () -> Boolean,
    private val catalogContextChatId: () -> String?,
    private val historyUnavailableThreads: () -> Set<String>,
    private val isWorkspaceCatalogDenied: () -> Boolean,
    private val chatFailure: (String?) -> ArtifactCatalogFailure?,
    private val activeThumbnailVersionsFor: (String) -> List<String>,
    private val evictThumbnailsFor: (String) -> Unit,
    private val onCatalogEdgeFailure: (ArtifactQuery, ArtifactProblem) -> Unit,
    private val onSessionFailure: (Exception) -> Unit,
) {
    private data class PreviewRecord(
        val state: ArtifactPreviewState,
        val sourceChatId: String? = null,
        val imageKey: MemoryCache.Key? = null,
        val isFittedImage: Boolean = false,
    ) {
        val effectiveChatId: String?
            get() = state.info?.sourceChatId ?: sourceChatId
    }

    private val mutableSaveResult = MutableStateFlow<Pair<String, ArtifactSaveResult>?>(null)
    val saveResult: StateFlow<Pair<String, ArtifactSaveResult>?> = mutableSaveResult.asStateFlow()

    var previewVisit by mutableStateOf<ArtifactPreviewVisit?>(null)
        private set

    var documentOverlay by mutableStateOf<ArtifactDocumentOverlay?>(null)
        private set

    var documentReturn by mutableStateOf<ArtifactDocumentReturn?>(null)
        private set

    internal val rootSlot = PreviewSlot(isOverlay = false)
    internal val overlaySlot = PreviewSlot(isOverlay = true)
    private val slots = listOf(rootSlot, overlaySlot)

    private var sourceReturnVisit: ArtifactPreviewVisit? = null

    private val revokedPreviews = mutableStateMapOf<String, ArtifactProblem>()
    private val replacedPreviewImages = mutableStateSetOf<String>()
    private val failedLocalPdfs = mutableStateSetOf<String>()

    private val activePreviews = mutableMapOf<String, PreviewRecord>()
    private val previews = LinkedHashMap<String, PreviewRecord>(3, 0.75f, true)
    private val mountedPreviews = ConcurrentHashMap<String, PreviewRecord>()
    private val previewJobs = mutableMapOf<String, Job>()
    private var previewPageJob: Job? = null
    // A picker and its write can outlive the preview that opened them.
    private var saveConfirmationId: String? = null
    private val evictedChatPreviews = mutableMapOf<String, MutableSet<String>>()
    private var cleared = false
    private val previewObservers =
        KeyedStateStore(
            snapshot = ::resolvePreview,
            onDetach = { mountedPreviews.remove(it) },
        )

    private val overlayPreviewVisit: ArtifactPreviewVisit?
        get() = (documentOverlay as? ArtifactDocumentOverlay.Visit)?.visit

    private fun visitFor(slot: PreviewSlot): ArtifactPreviewVisit? =
        if (slot.isOverlay) overlayPreviewVisit else previewVisit

    private fun isSelected(id: String): Boolean = slots.any { it.selectedId == id }

    private fun isRetained(id: String): Boolean = slots.any { it.contains(id) }

    private fun contextChatId(slot: PreviewSlot): String? =
        visitFor(slot)?.let { it.threadId ?: it.query?.chatThreadId }
            ?: slot.sourceChatId
            ?: if (!slot.isOverlay) catalogContextChatId() else null

    private fun contextChatIdFor(id: String): String? =
        contextChatId(
            if (overlaySlot.contains(id) && !rootSlot.contains(id)) overlaySlot else rootSlot,
        )

    private fun isVisitDeniedFor(id: String): Boolean =
        when {
            overlaySlot.contains(id) && !rootSlot.contains(id) ->
                overlayPreviewVisit?.edge == ArtifactPreviewEdge.Denied
            rootSlot.contains(id) && !overlaySlot.contains(id) ->
                previewVisit?.edge == ArtifactPreviewEdge.Denied
            else ->
                previewVisit?.edge == ArtifactPreviewEdge.Denied &&
                    overlayPreviewVisit?.edge == ArtifactPreviewEdge.Denied
        }

    fun observePreview(id: String): StateFlow<ArtifactPreviewState?> = previewObservers.observe(id)

    fun syncAllObservers() {
        previewObservers.syncAll()
    }

    fun isRetainedQuery(query: ArtifactQuery): Boolean =
        query == previewVisit?.query || query == sourceReturnVisit?.query

    fun clear() {
        cleared = true
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        previewPageJob = null
        previewVisit = null
        sourceReturnVisit = null
        documentOverlay = null
        documentReturn = null
        slots.forEach(PreviewSlot::clear)
        activePreviews.clear()
        saveConfirmationId = null
        evictedChatPreviews.clear()
        revokedPreviews.clear()
        replacedPreviewImages.clear()
        failedLocalPdfs.clear()
        previews.clear()
        mountedPreviews.clear()
        mutableSaveResult.value = null
        previewObservers.clear { null }
    }

    fun refreshActivePreviews() {
        activePreviews.keys.toList().forEach { readPreview(it, refresh = true) }
    }

    fun clearEvictedChat(threadId: String) {
        evictedChatPreviews.remove(threadId)
    }

    fun reconcileAfterRecovery(): List<String> {
        val reloadIds = mutableListOf<String>()
        val unavailable = historyUnavailableThreads()
        for (slot in slots) {
            val id = slot.selectedId ?: continue
            if (id in activePreviews || id in revokedPreviews) continue
            val stillBlocked =
                isWorkspaceCatalogDenied() ||
                    contextChatId(slot)?.let { it in unavailable } == true ||
                    isPreviewBlockedByEvictedChat(id)
            if (stillBlocked) continue
            val canRetain = isActive() && visitFor(slot)?.edge != ArtifactPreviewEdge.Denied
            if (canRetain) {
                mountedPreviews.remove(id)
                activePreviews[id] =
                    PreviewRecord(
                        state = ArtifactPreviewState(id, null),
                        sourceChatId = slot.sourceChatId,
                    )
                if (isForeground()) reloadIds += id
            } else {
                slot.selectedId = null
                slot.sourceChatId = null
            }
        }
        return reloadIds.distinct()
    }

    fun refreshIds(ids: List<String>) {
        for (id in ids) readPreview(id, refresh = true)
    }

    fun startPreviewReads() {
        val startedIds = mutableSetOf<String>()
        val unavailable = historyUnavailableThreads()
        for (slot in slots) {
            slot.selectedId
                ?.takeIf(startedIds::add)
                ?.let { id ->
                    if (id in activePreviews) {
                        readPreview(id, refresh = true)
                    } else if (
                        visitFor(slot)?.edge != ArtifactPreviewEdge.Denied &&
                            id !in revokedPreviews &&
                            contextChatId(slot)?.let { it in unavailable } != true &&
                            !isPreviewBlockedByUnavailableHistory(id)
                    ) {
                        mountedPreviews.remove(id)
                        activePreviews[id] =
                            initialPreviewRecord(id, null, slot.sourceChatId, slot)
                        previewObservers.sync(id)
                        readPreview(id, refresh = true)
                    }
                }
            visitFor(slot)?.let { visit ->
                visit.clearEdgeFailure()
                val index = visit.selectedIndex
                val id = visit.entries[index].source
                val current = activePreviews[id]?.state
                val ready = current?.hasReadResult == true || previewVisitProblem(id) != null
                prepareNeighbors(visit, index, ready)
            }
        }
    }

    fun cancelPreviewReads() {
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        val changedIds = mutableListOf<String>()
        for ((id, record) in activePreviews) {
            val released = releasePreviewOriginal(record, keepActivePdf = isSelected(id))
            if (released !== record) {
                activePreviews[id] = released
                changedIds += id
            }
        }
        changedIds.forEach(previewObservers::sync)
    }

    fun evictForChat(threadId: String, evictActiveByCatalog: Boolean) {
        val evictedRecords = linkedMapOf<String, PreviewRecord>()
        fun evictFrom(
            source: MutableMap<String, PreviewRecord>,
            predicate: (String, PreviewRecord) -> Boolean,
        ) {
            val iterator = source.entries.iterator()
            while (iterator.hasNext()) {
                val (id, record) = iterator.next()
                if (predicate(id, record)) {
                    evictPreviewLinkSources(record.state)
                    evictedRecords.putIfAbsent(id, record)
                    iterator.remove()
                    if (source === activePreviews) {
                        for (slot in slots) {
                            if (id != slot.selectedId) slot.adjacentIds.remove(id)
                        }
                    }
                }
            }
        }
        evictFrom(activePreviews) { _, record ->
            !record.state.isTerminalRevocation() &&
                (evictActiveByCatalog || shouldEvictPreviewForChat(record, threadId))
        }
        for (slot in slots) {
            val id = slot.selectedId ?: continue
            if (
                id !in activePreviews &&
                    id !in revokedPreviews &&
                    (evictActiveByCatalog || contextChatId(slot) == threadId)
            ) {
                evictedChatPreviews.getOrPut(threadId) { mutableSetOf() }.add(id)
                invalidateDocuments(setOf(id))
            }
        }
        evictFrom(previews) { id, record ->
            id !in activePreviews && shouldEvictPreviewForChat(record, threadId)
        }
        evictFrom(mountedPreviews) { id, record ->
            id !in activePreviews &&
                !record.state.isTerminalRevocation() &&
                shouldEvictPreviewForChat(record, threadId)
        }

        if (evictedRecords.isNotEmpty()) {
            evictedChatPreviews.getOrPut(threadId) { mutableSetOf() }.addAll(evictedRecords.keys)
            // Release image caches after iterating `previews` because `forgetImage` removes from
            // `previews`.
            evictedRecords.values
                .filter { it.state.isFullScreenMedia }
                .forEach { forgetImage(it.state) }
            invalidateDocuments(evictedRecords.keys)
        }

        val visitMatchesThread =
            previewVisit?.let { it.threadId == threadId || it.query?.chatThreadId == threadId } ==
                true
        if (evictActiveByCatalog) {
            previewJobs.values.forEach { it.cancel() }
            previewJobs.clear()
            previewPageJob?.cancel()
            for (slot in slots) {
                for (adjacentId in slot.adjacentIds.toList()) {
                    if (!isSelected(adjacentId)) {
                        activePreviews.remove(adjacentId)?.let {
                            retainDeactivatedPreview(adjacentId, it)
                        }
                    }
                }
                slot.adjacentIds.clear()
            }
        } else {
            evictedRecords.keys.forEach { previewJobs.remove(it)?.cancel() }
            if (visitMatchesThread) previewPageJob?.cancel()
        }
    }

    fun evictDenied() {
        previewVisit?.denyAccess()
        overlayPreviewVisit?.denyAccess()
        sourceReturnVisit?.denyAccess()
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        val unavailable = historyUnavailableThreads()
        for ((id, record) in activePreviews) {
            val chatId = record.effectiveChatId
            if (chatId != null && chatId in unavailable) {
                evictedChatPreviews.getOrPut(chatId) { mutableSetOf() }.add(id)
            }
        }
        activePreviews.clear()
        rootSlot.adjacentIds.clear()
        overlaySlot.clear()
        previews.clear()
        mountedPreviews.clear()
        revokedPreviews.clear()
        documentOverlay = null
        documentReturn = null
    }

    fun select(id: String?, item: ArtifactItem? = null, sourceChatId: String? = null) {
        if (rootSlot.selectedId == id) {
            if (id != null) selectSameInSlot(rootSlot, id, item, sourceChatId)
            return
        }
        clearSaveConfirmation()
        clearOverlayPreviewState()
        documentOverlay = null
        if (documentReturn?.artifactId != id) {
            documentReturn = null
        }
        val previousSelectedId = rootSlot.selectedId
        val retainNeighbors = id != null && previewVisit != null
        val reused = id?.let { activePreviews[it] }
        val deactivatedIds = mutableSetOf<String>()
        if (!retainNeighbors) {
            previewJobs.values.forEach { it.cancel() }
            previewJobs.clear()
            previewPageJob?.cancel()
            for ((activeId, record) in activePreviews) {
                if (activeId != id) {
                    retainDeactivatedPreview(activeId, record)
                    deactivatedIds += activeId
                }
            }
            activePreviews.clear()
            rootSlot.adjacentIds.clear()
        } else {
            if (previousSelectedId != null && previousSelectedId != id) {
                rootSlot.adjacentIds.add(previousSelectedId)
            }
            rootSlot.adjacentIds.remove(id)
        }
        rootSlot.selectedId = id
        rootSlot.sourceChatId = if (id == null) null else sourceChatId
        if (id != null) {
            mountedPreviews.remove(id)
            activePreviews[id] =
                reused?.let { existing ->
                    if (sourceChatId != null) existing.copy(sourceChatId = sourceChatId)
                    else existing
                } ?: initialPreviewRecord(id, item, sourceChatId, rootSlot)
        }
        clearStaleSaveResult()
        for (deactivatedId in deactivatedIds) {
            previewObservers.sync(deactivatedId)
        }
        if (id != null) previewObservers.sync(id)
        if (previousSelectedId != null && previousSelectedId != id && retainNeighbors) {
            previewObservers.sync(previousSelectedId)
        }
        if (id != null) readPreview(id)
    }

    fun selectForVisit(
        visit: ArtifactPreviewVisit,
        id: String,
        item: ArtifactItem? = null,
        sourceChatId: String? = null,
        overlay: Boolean = false,
    ) {
        if (overlay) {
            if (overlayPreviewVisit === visit) {
                selectOverlay(id, item, sourceChatId)
            }
        } else if (overlayPreviewVisit === visit) {
            selectOverlay(id, item, sourceChatId)
        } else {
            select(id, item, sourceChatId)
        }
    }

    private fun selectOverlay(
        id: String,
        item: ArtifactItem? = null,
        sourceChatId: String? = null,
    ) {
        if (overlaySlot.selectedId == id) {
            selectSameInSlot(overlaySlot, id, item, sourceChatId)
            return
        }
        clearSaveConfirmation()
        val previousOverlayId = overlaySlot.selectedId
        if (previousOverlayId != null && previousOverlayId != id) {
            overlaySlot.adjacentIds.add(previousOverlayId)
        }
        overlaySlot.adjacentIds.remove(id)
        overlaySlot.selectedId = id
        overlaySlot.sourceChatId = sourceChatId
        val effectiveChatId = sourceChatId ?: contextChatId(overlaySlot)
        if (effectiveChatId != null && effectiveChatId in historyUnavailableThreads()) {
            if (!rootSlot.contains(id) || activePreviews[id] == null) {
                failClosedPreview(id, effectiveChatId)
            } else {
                evictedChatPreviews.getOrPut(effectiveChatId) { mutableSetOf() }.add(id)
                invalidateDocuments(setOf(id))
                previewObservers.sync(id)
            }
            if (previousOverlayId != null && previousOverlayId != id) {
                previewObservers.sync(previousOverlayId)
            }
            return
        }
        val reused = activePreviews[id]
        mountedPreviews.remove(id)
        activePreviews[id] =
            reused?.let { existing ->
                if (!rootSlot.contains(id) && sourceChatId != null) {
                    existing.copy(sourceChatId = sourceChatId)
                } else {
                    existing
                }
            } ?: initialPreviewRecord(id, item, sourceChatId, overlaySlot)
        clearStaleSaveResult()
        previewObservers.sync(id)
        if (previousOverlayId != null && previousOverlayId != id) {
            previewObservers.sync(previousOverlayId)
        }
        readPreview(id)
    }

    private fun selectSameInSlot(
        slot: PreviewSlot,
        id: String,
        item: ArtifactItem?,
        sourceChatId: String?,
    ) {
        val previousSourceChatId = slot.sourceChatId
        slot.sourceChatId = sourceChatId
        val unavailable = historyUnavailableThreads()
        val existing = activePreviews[id]
        if (existing != null) {
            if (sourceChatId != previousSourceChatId) {
                val effectiveChatId =
                    sourceChatId ?: existing.state.info?.sourceChatId ?: contextChatId(slot)
                if (effectiveChatId != null && effectiveChatId in unavailable) {
                    failClosedPreview(id, effectiveChatId, existing.state)
                } else if (!slot.isOverlay || !rootSlot.contains(id)) {
                    activePreviews[id] = existing.copy(sourceChatId = sourceChatId)
                    previews.peekKey(id)?.let { cached ->
                        previews[id] = cached.copy(sourceChatId = sourceChatId)
                    }
                }
            }
            return
        }
        val effectiveChatId = sourceChatId ?: contextChatId(slot)
        if (effectiveChatId != null && effectiveChatId in unavailable) {
            if (slot.isOverlay) {
                failClosedPreview(id, effectiveChatId)
            } else {
                evictedChatPreviews.getOrPut(effectiveChatId) { mutableSetOf() }.add(id)
                invalidateDocuments(setOf(id))
                previewObservers.sync(id)
            }
        } else if (
            visitFor(slot)?.edge != ArtifactPreviewEdge.Denied &&
                id !in revokedPreviews &&
                (sourceChatId != previousSourceChatId || !isPreviewBlockedByUnavailableHistory(id))
        ) {
            mountedPreviews.remove(id)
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
        if (restore) {
            showArtifactVisit(retained)
        }
    }

    fun showArtifactVisit(visit: ArtifactPreviewVisit?) {
        if (previewVisit === visit) {
            if (visit == null && (documentOverlay != null || documentReturn != null)) {
                clearOverlayPreviewState()
                documentOverlay = null
                documentReturn = null
            }
            return
        }
        clearSaveConfirmation()
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        val syncedIds =
            linkedSetOf<String>().apply {
                addAll(activePreviews.keys)
                addAll(revokedPreviews.keys)
            }
        for ((activeId, record) in activePreviews) {
            retainDeactivatedPreview(activeId, record)
        }
        activePreviews.clear()
        slots.forEach(PreviewSlot::clear)
        revokedPreviews.clear()
        replacedPreviewImages.clear()
        failedLocalPdfs.clear()
        documentOverlay = null
        documentReturn = null
        previewVisit = visit
        for (syncedId in syncedIds) {
            previewObservers.sync(syncedId)
        }
    }

    fun previewVisitProblem(id: String): ArtifactProblem? = revokedPreviews[id]

    fun canUseOpeningThumbnail(id: String): Boolean = id !in replacedPreviewImages

    fun canUseLocalPdf(id: String): Boolean =
        id !in failedLocalPdfs && id !in replacedPreviewImages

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
                previewJobs[id]?.isActive != true
        ) {
            readPreview(id, refresh = true)
        }
    }

    fun openDocumentImages(
        id: String,
        focus: String,
        initiallyExpanded: Boolean = false,
        autoPlay: Boolean = false,
    ): Boolean {
        val parent =
            rootSlot.selectedId?.takeIf { it == id }?.let { activePreviews[it]?.state }
                ?: return false
        val document = (parent.content as? ArtifactContent.Text)?.markdown ?: return false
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
        val parent =
            rootSlot.selectedId?.takeIf { it == id }?.let { activePreviews[it]?.state }
                ?: return false
        val document = (parent.content as? ArtifactContent.Text)?.markdown ?: return false
        val single = visit.entries.singleOrNull()
        clearOverlayPreviewState()
        documentReturn = null
        documentOverlay =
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
        return true
    }

    fun replaceDocumentOverlayVisit(
        current: ArtifactDocumentOverlay.Visit,
        visit: ArtifactPreviewVisit,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        if (documentOverlay !== current) return false
        clearOverlayPreviewState()
        documentOverlay =
            ArtifactDocumentOverlay.Visit(
                openerArtifactId = current.openerArtifactId,
                openerRevision = current.openerRevision,
                openingFocus = current.openingFocus,
                visit = visit,
                initiallyExpanded = initiallyExpanded,
            )
        return true
    }

    fun openDocumentFullCode(
        id: String,
        target: ConversationCodeTarget,
        previewOffsetPx: Int,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        val parent =
            rootSlot.selectedId?.takeIf { it == id }?.let { activePreviews[it]?.state }
                ?: return false
        val document = (parent.content as? ArtifactContent.Text)?.markdown ?: return false
        if (document.codeAt(target) == null) return false
        clearOverlayPreviewState()
        documentReturn = null
        documentOverlay =
            ArtifactDocumentOverlay.FullCode(
                openerArtifactId = id,
                openerRevision = document.revision,
                target = target,
                previewOffsetPx = previewOffsetPx,
                initiallyExpanded = initiallyExpanded,
            )
        return true
    }

    fun closeDocumentOverlay(opened: ArtifactDocumentOverlay? = documentOverlay) {
        val current = documentOverlay ?: return
        if (opened != null && current !== opened) return
        clearOverlayPreviewState()
        documentOverlay = null
        documentReturn =
            when (current) {
                is ArtifactDocumentOverlay.FullCode ->
                    ArtifactDocumentReturn(
                        artifactId = current.openerArtifactId,
                        revision = current.openerRevision,
                        codeVisit =
                            ConversationCodeVisit(
                                current.openerArtifactId,
                                current.target,
                                anchor = null,
                                previewOffsetPx = current.previewOffsetPx,
                            ),
                    )
                is ArtifactDocumentOverlay.Visit ->
                    ArtifactDocumentReturn(
                        artifactId = current.openerArtifactId,
                        revision = current.openerRevision,
                        openingFocus = current.openingFocus,
                    )
                is ArtifactDocumentOverlay.Diagram ->
                    ArtifactDocumentReturn(
                        artifactId = current.openerArtifactId,
                        revision = current.openerRevision,
                        openingFocus = current.openingFocus,
                    )
            }
    }

    fun clearDocumentReturn() {
        documentReturn = null
    }

    fun hasPendingDocumentReturn(artifactId: String): Boolean =
        documentReturn?.let {
            it.artifactId == artifactId && (it.openingFocus != null || it.codeVisit != null)
        } == true

    fun finishDocumentReturn(returning: ArtifactDocumentReturn?) {
        if (returning == null) return
        val current = documentReturn ?: return
        if (
            current.artifactId == returning.artifactId &&
                current.revision == returning.revision &&
                current.openingFocus == returning.openingFocus &&
                current.codeVisit == returning.codeVisit
        ) {
            documentReturn = null
        }
    }

    fun finishDocumentCodeReturn(visit: ConversationCodeVisit) {
        val current = documentReturn ?: return
        if (current.codeVisit == visit) {
            documentReturn = null
        }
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
        if (visitThreadId != null && visitThreadId in historyUnavailableThreads()) return
        val selected = visit.entries[index].source
        val neighbors =
            listOfNotNull(visit.entries.getOrNull(index - 1), visit.entries.getOrNull(index + 1))
                .filter { it.source != selected }
        val adjacent = neighbors.map { it.source }.toSet()
        val removedIds = slot.adjacentIds.filter { it !in adjacent }
        for (removedId in removedIds) {
            slot.adjacentIds.remove(removedId)
            if (!isRetained(removedId)) {
                previewJobs.remove(removedId)?.cancel()
                activePreviews.remove(removedId)?.let { retainDeactivatedPreview(removedId, it) }
            }
        }
        previewJobs.keys
            .filter { it != selected && it !in adjacent && !isRetained(it) }
            .forEach { previewJobs.remove(it)?.cancel() }
        val addedIds = mutableListOf<String>()
        if (ready) {
            for (entry in neighbors) {
                val neighborId = entry.source
                val isNewAdjacent = slot.adjacentIds.add(neighborId)
                if (neighborId !in activePreviews) {
                    mountedPreviews.remove(neighborId)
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
        if (ready) slot.adjacentIds.toList().forEach { readPreview(it) }
    }

    fun loadPreviewEdge(visit: ArtifactPreviewVisit) {
        val query = visit.query ?: return
        val cursor = visit.nextCursor ?: return
        val visitThreadId = visit.threadId ?: query.chatThreadId
        if (visitThreadId != null && visitThreadId in historyUnavailableThreads()) return
        if (
            !isActive() ||
                !isForeground() ||
                previewVisit !== visit ||
                previewPageJob?.isActive == true
        ) {
            return
        }
        if (!visit.beginAppend()) return
        previewPageJob = scope.launch {
            try {
                val page = retryArtifactOperation { service.page(query, cursor) }
                currentCoroutineContext().ensureActive()
                visit.receive(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val failure = problem(error)
                if (failure == ArtifactProblem.Denied || failure == ArtifactProblem.Missing) {
                    onCatalogEdgeFailure(query, failure)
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

    fun knownCachedKind(value: String): ArtifactKind? {
        val candidates =
            listOfNotNull(
                activePreviews[value]?.state,
                previews.peekKey(value)?.state,
                mountedPreviews[value]?.state,
            )
        return candidates.firstNotNullOfOrNull { (it.info?.item ?: it.item)?.kind }
    }

    fun expectSaveConfirmation(id: String) {
        saveConfirmationId = id.takeIf(::isSelected)
    }

    fun clearSaveConfirmation() {
        saveConfirmationId = null
        mutableSaveResult.value
            ?.takeIf { it.second == ArtifactSaveResult.Saved }
            ?.let(::dismissSaveSuccess)
    }

    fun save(id: String, destination: () -> OutputStream) {
        if (mutableSaveResult.value?.second == ArtifactSaveResult.Saving) return
        val cached = activePreviews[id]?.state?.access?.save
        mutableSaveResult.value = id to ArtifactSaveResult.Saving
        scope.launch {
            var destinationStarted = false
            val result =
                try {
                    retryArtifactOperation(canRetry = { !destinationStarted }) {
                        val file =
                            cached
                                ?: service.info(id).let { info ->
                                    (info.resource as? ArtifactResource.File)?.let {
                                        (info.resolvedAccess ?: service.fileAccess(it, info.item))
                                            .save
                                    }
                                }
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
                    clearSaveConfirmation()
                    withdrawExport(id, saveDenied = true, lostAccess = artifactProblem(error))
                    return@launch
                } catch (error: Exception) {
                    onSessionFailure(error)
                    if (error.artifactHttpStatus?.let { it in 401..404 } == true) {
                        ArtifactSaveResult.Denied
                    } else ArtifactSaveResult.Failed
                }
            val confirm = saveConfirmationId == id
            saveConfirmationId = null
            if (result == ArtifactSaveResult.Denied) {
                withdrawExport(id, saveDenied = true)
            } else {
                val feedback = result.takeUnless {
                    it == ArtifactSaveResult.Saved && (!confirm || !isSelected(id))
                }
                mutableSaveResult.value = feedback?.let { id to it }
            }
        }
    }

    fun dismissSaveSuccess(receipt: Pair<String, ArtifactSaveResult>) {
        if (mutableSaveResult.value === receipt) {
            mutableSaveResult.value = null
        }
    }

    suspend fun prepareOriginalShare(
        id: String,
        original: ArtifactSave,
        destination: () -> OutputStream,
    ): ArtifactSaveResult {
        fun isCurrent() = isSelected(id) && activePreviews[id]?.state?.access?.save == original
        if (!isCurrent()) return ArtifactSaveResult.Denied
        return try {
            // The private temporary destination can be replaced on a recoverable retry.
            retryArtifactOperation(canRetry = ::isCurrent) { service.save(original, destination) }
            if (isCurrent()) ArtifactSaveResult.Saved else ArtifactSaveResult.Denied
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ChatAttachmentAccessLost) {
            withdrawExport(id, lostAccess = artifactProblem(error))
            ArtifactSaveResult.Denied
        } catch (error: Exception) {
            onSessionFailure(error)
            if (error.artifactHttpStatus?.let { it in 401..404 } == true) {
                withdrawExport(id)
                ArtifactSaveResult.Denied
            } else if (isCurrent()) ArtifactSaveResult.Failed else ArtifactSaveResult.Denied
        }
    }

    suspend fun renewMediaAccess(id: String): HttpUrl? {
        if (id !in activePreviews) return null
        val target = parsePreviewTarget(id, service::parseArtifact)
        if (target is PreviewTarget.ExternalMedia) return null
        return try {
            val details = service.info(id)
            if (failClosedIfUnavailable(id, details)) return null
            val resource = details.resource as? ArtifactResource.File ?: return null
            val access = details.resolvedAccess ?: service.fileAccess(resource, details.item)
            val freshUrl = access.url ?: return null
            val mediaContent =
                service.fileContent(resource, access) as? ArtifactContent.Media ?: return freshUrl
            updatePreview(id) {
                revokedPreviews.remove(id)
                clearEvictedPreview(id)
                copy(
                    item = details.item,
                    info = details,
                    access = access,
                    content = mediaContent,
                    problem = null,
                )
            }
            freshUrl
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val errorType = problem(error)
            val revoked =
                errorType == ArtifactProblem.Denied || errorType == ArtifactProblem.Missing
            if (revoked) {
                evictPreviewLinkEditors(id)
                previewJobs.remove(id)?.cancel()
                updatePreview(id) {
                    if (isInActiveVisit(id)) revokedPreviews[id] = errorType
                    when {
                        isUploadedVisual(id) -> revokeChatImage(id, errorType)
                        target is PreviewTarget.ChatAttachment -> {
                            previews.remove(id)
                            inlineImages.revoke(id)
                        }
                        else -> {
                            if (isFullScreenMedia) forgetImage(this) else previews.remove(id)
                            target.inlineRevokeSource?.let(inlineImages::revoke)
                        }
                    }
                    copy(content = null, access = null, problem = errorType)
                }
            }
            null
        }
    }

    private fun resolvePreview(id: String): ArtifactPreviewState? {
        if (cleared) return null
        val activeRecord = activePreviews[id]
        val record = activeRecord ?: mountedPreviews[id] ?: previews.peekKey(id)
        if (record != null) {
            val chatId = record.effectiveChatId
            if (chatId != null && chatId in historyUnavailableThreads()) {
                val problem =
                    if (
                        isWorkspaceCatalogDenied() || record.state.problem == ArtifactProblem.Denied
                    ) {
                        ArtifactProblem.Denied
                    } else {
                        ArtifactProblem.Missing
                    }
                return ArtifactPreviewState(id, null, problem = problem)
            }
            return if (record === activeRecord) record.state else hydratePreview(record)
        }
        revokedPreviews[id]?.let { problem ->
            return ArtifactPreviewState(id, null, problem = problem)
        }
        if (isWorkspaceCatalogDenied()) {
            return ArtifactPreviewState(id, null, problem = ArtifactProblem.Denied)
        }
        if (isPreviewBlockedByEvictedChat(id)) {
            return ArtifactPreviewState(id, null, problem = ArtifactProblem.Missing)
        }
        return null
    }

    private fun clearOverlayPreviewState() {
        val overlayIds = overlaySlot.allIds()
        val overlayVisitIds =
            overlayPreviewVisit?.entries?.mapTo(linkedSetOf()) { it.source }.orEmpty()
        val rootVisitIds = previewVisit?.entries?.mapTo(hashSetOf()) { it.source }.orEmpty()
        overlaySlot.clear()
        if (saveConfirmationId?.let(::isSelected) == false) {
            saveConfirmationId = null
        }
        clearStaleSaveResult()
        val syncedIds = linkedSetOf<String>()
        for (id in overlayIds) {
            if (!rootSlot.contains(id)) {
                previewJobs.remove(id)?.cancel()
                activePreviews.remove(id)?.let { record ->
                    retainDeactivatedPreview(id, record)
                    syncedIds += id
                }
            }
        }
        for (id in overlayIds + overlayVisitIds) {
            if (!rootSlot.contains(id) && id !in rootVisitIds) {
                if (revokedPreviews.remove(id) != null) {
                    syncedIds += id
                }
                replacedPreviewImages.remove(id)
                failedLocalPdfs.remove(id)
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

    private fun isInActiveVisit(id: String): Boolean =
        previewVisit?.entries?.any { it.source == id } == true ||
            overlayPreviewVisit?.entries?.any { it.source == id } == true

    private fun isPreviewBlockedByEvictedChat(id: String): Boolean =
        evictedChatPreviews.any { (threadId, ids) ->
            id in ids && chatFailure(threadId) != null
        }

    private fun isPreviewBlockedByUnavailableHistory(id: String): Boolean {
        val unavailable = historyUnavailableThreads()
        return evictedChatPreviews.any { (threadId, ids) ->
            id in ids && threadId in unavailable
        }
    }

    private fun clearEvictedPreview(id: String) {
        val iterator = evictedChatPreviews.entries.iterator()
        while (iterator.hasNext()) {
            val ids = iterator.next().value
            ids.remove(id)
            if (ids.isEmpty()) iterator.remove()
        }
    }

    private fun releasePreviewOriginal(
        preview: ArtifactPreviewState,
        keepActivePdf: Boolean = false,
    ): ArtifactPreviewState =
        when (val content = preview.content) {
            is ArtifactContent.OriginalImage ->
                preview.copy(content = ArtifactContent.PreparedImage(content.fallback))
            is ArtifactContent.Pdf ->
                if (keepActivePdf && !content.prepared) preview
                else preview.copy(content = ArtifactContent.PreparedPdf)
            else -> preview
        }

    private fun releasePreviewOriginal(
        record: PreviewRecord,
        keepActivePdf: Boolean = false,
    ): PreviewRecord {
        val released = releasePreviewOriginal(record.state, keepActivePdf)
        return if (released === record.state) record else record.copy(state = released)
    }

    private fun retainDeactivatedPreview(id: String, record: PreviewRecord) {
        if (previewObservers.isMounted(id)) {
            val unconfirmed = !record.state.hasReadResult && record.state.info == null
            if (unconfirmed && (isWorkspaceCatalogDenied() || isPreviewBlockedByEvictedChat(id))) {
                mountedPreviews.remove(id)
            } else {
                mountedPreviews[id] = releasePreviewOriginal(record)
            }
        }
    }

    private fun failClosedPreview(
        id: String,
        threadId: String,
        state: ArtifactPreviewState? = null,
    ) {
        val existing =
            activePreviews[id]?.state ?: mountedPreviews[id]?.state ?: previews.peekKey(id)?.state
        val mediaState =
            when {
                state?.isFullScreenMedia == true -> state
                existing?.isFullScreenMedia == true -> existing
                else -> null
            }
        evictPreviewLinkEditors(id, state)
        previewJobs.remove(id)?.cancel()
        activePreviews.remove(id)
        if (mediaState != null) {
            forgetImage(mediaState)
        } else {
            previews.remove(id)
            mountedPreviews.remove(id)
        }
        invalidateDocuments(setOf(id))
        for (slot in slots) {
            if (id != slot.selectedId) slot.adjacentIds.remove(id)
        }
        evictedChatPreviews.getOrPut(threadId) { mutableSetOf() }.add(id)
        previewObservers.sync(id)
    }

    private fun failClosedIfUnavailable(id: String, info: ArtifactInfo): Boolean {
        val resolvedChatId = info.sourceChatId ?: return false
        if (resolvedChatId !in historyUnavailableThreads()) return false
        failClosedPreview(
            id = id,
            threadId = resolvedChatId,
            state =
                activePreviews[id]?.state?.copy(info = info)
                    ?: ArtifactPreviewState(id, info.item, info = info),
        )
        return true
    }

    private fun localPreviewPdf(id: String): File? =
        if (!canUseLocalPdf(id)) null
        else
            overlayPreviewVisit
                ?.entries
                ?.firstOrNull { it.source == id && it.localFile != null }
                ?.localFile
                ?: previewVisit
                    ?.entries
                    ?.firstOrNull { it.source == id && it.localFile != null }
                    ?.localFile

    private fun evictDocumentScopedPreviews(scopes: Set<String>) {
        val evictedScoped = linkedMapOf<String, PreviewRecord>()
        fun evictScoped(source: MutableMap<String, PreviewRecord>) {
            val iterator = source.entries.iterator()
            while (iterator.hasNext()) {
                val (previewId, record) = iterator.next()
                if (previewId !in activePreviews && record.effectiveChatId in scopes) {
                    evictPreviewLinkSources(record.state)
                    evictedScoped.putIfAbsent(previewId, record)
                    iterator.remove()
                }
            }
        }
        evictScoped(previews)
        evictScoped(mountedPreviews)
        if (evictedScoped.isNotEmpty()) {
            evictedScoped.values
                .filter { it.state.isFullScreenMedia }
                .forEach { forgetImage(it.state) }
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
        return if (bitmap == null) recent.state
        else {
            val image = ArtifactContent.Image(bitmap, recent.imageKey)
            val content =
                if (recent.state.content is ArtifactContent.WebsiteCover)
                    ArtifactContent.WebsiteCover(image)
                else image
            recent.state.copy(content = content)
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
                ?: if (!slot.isOverlay) catalogContextChatId() else null
        val cached = previews[id]
        if (cached != null) {
            val hydrated = hydratePreview(cached)
            return PreviewRecord(
                state = hydrated,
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
            sourceChatId = info?.sourceChatId ?: contextChatId,
        )
    }

    private fun releasePdfContent(id: String, file: ArtifactPdfFile) {
        if (cleared) return
        var changed = false
        activePreviews[id]?.let { record ->
            val pdf = record.state.content as? ArtifactContent.Pdf
            if (pdf?.source === file) {
                activePreviews[id] =
                    record.copy(state = record.state.copy(content = null, readStartedAt = null))
                changed = true
            }
        }
        mountedPreviews[id]?.let { record ->
            val pdf = record.state.content as? ArtifactContent.Pdf
            if (pdf?.source === file) {
                mountedPreviews[id] =
                    record.copy(state = record.state.copy(content = null, readStartedAt = null))
                changed = true
            }
        }
        if (changed) previewObservers.sync(id)
    }

    private fun evictRecentPreview(id: String) {
        val removed = previews.remove(id) ?: return
        if (id !in activePreviews && previewObservers.isMounted(id)) {
            mountedPreviews.putIfAbsent(id, removed)
        }
    }

    private fun rememberPreview(preview: ArtifactPreviewState, fitted: MemoryCache.Key? = null) {
        val sourceChatId =
            preview.info?.sourceChatId
                ?: activePreviews[preview.id]?.effectiveChatId
                ?: contextChatIdFor(preview.id)
        mountedPreviews.remove(preview.id)
        previews[preview.id] =
            when (val content = preview.content) {
                is ArtifactContent.Image ->
                    PreviewRecord(preview.copy(content = null), sourceChatId, content.memoryKey)
                is ArtifactContent.WebsiteCover ->
                    PreviewRecord(
                        preview.copy(content = ArtifactContent.WebsiteCover(null)),
                        sourceChatId,
                        content.image?.memoryKey,
                    )
                else ->
                    PreviewRecord(
                        preview,
                        sourceChatId,
                        fitted,
                        isFittedImage = fitted != null,
                    )
            }
        if (fitted == null) {
            val documents = previews.values.filterNot { it.isFittedImage }
            if (documents.size > 3) evictRecentPreview(documents.first().state.id)
        }
        if (previews.size > 64) evictRecentPreview(previews.keys.first())
    }

    private fun forgetImage(previous: ArtifactPreviewState) {
        previews.remove(previous.id)
        mountedPreviews.remove(previous.id)
        previous.access?.version?.let { version -> inlineImages.forgetVersion(version) }
        evictThumbnailsFor(previous.id)
        replacedPreviewImages.add(previous.id)
    }

    private fun withdrawExport(
        id: String,
        saveDenied: Boolean = false,
        lostAccess: ArtifactProblem? = null,
    ) {
        val previousMounted = mountedPreviews[id]
        val previousCached = previews.peekKey(id)
        if (lostAccess != null) {
            evictPreviewLinkEditors(id)
            revokeChatImage(id, lostAccess)
            previewJobs.remove(id)?.cancel()
        } else {
            previousCached?.let { previews[id] = it.copy(state = it.state.withoutSave()) }
        }
        fun transformRecord(record: PreviewRecord): PreviewRecord =
            if (lostAccess == null) record.copy(state = record.state.withoutSave())
            else
                PreviewRecord(
                    state = ArtifactPreviewState(id, record.state.item, problem = lostAccess),
                    sourceChatId = record.effectiveChatId,
                )
        activePreviews[id]?.let { activePreviews[id] = transformRecord(it) }
        val inactiveTarget =
            if (lostAccess != null) previousMounted ?: previousCached else previousMounted
        if (id !in activePreviews && inactiveTarget != null && previewObservers.isMounted(id)) {
            mountedPreviews[id] = transformRecord(inactiveTarget)
        }
        if (saveDenied) {
            mutableSaveResult.value = id to ArtifactSaveResult.Denied
        }
        previewObservers.sync(id)
    }

    private fun revokeChatImage(id: String, problem: ArtifactProblem) {
        val candidate =
            activePreviews[id]?.state ?: previews.peekKey(id)?.state ?: mountedPreviews[id]?.state
        if (candidate != null) forgetImage(candidate) else previews.remove(id)
        val revokeSource = parsePreviewTarget(id, service::parseArtifact).inlineRevokeSource ?: id
        inlineImages.revoke(revokeSource)
        if (isInActiveVisit(id)) revokedPreviews[id] = problem
    }

    private fun isUploadedVisual(id: String): Boolean =
        when (val target = parsePreviewTarget(id, service::parseArtifact)) {
            is PreviewTarget.ChatAttachment -> target.isVisualChatAttachment
            is PreviewTarget.MessageLink ->
                (target.artifact as? MessageArtifact.AuthenticatedFile)?.let { file ->
                    val kind =
                        knownCachedKind(id) ?: inlineImages.knownVisualKind(id) ?: file.kind
                    kind == ArtifactKind.Image || kind.isVideoKind
                } == true
            is PreviewTarget.ExternalMedia,
            is PreviewTarget.Artifact -> false
        }

    private fun shouldEvictPreviewForChat(record: PreviewRecord, evictedThreadId: String): Boolean {
        val chatId = record.effectiveChatId
        return chatId == null || chatId == evictedThreadId
    }

    private fun readPreview(id: String, refresh: Boolean = false) {
        if (!isActive() || !isForeground() || isVisitDeniedFor(id)) return
        val record = activePreviews[id] ?: return
        val before = record.state
        val selected = isSelected(id)
        val preparedImage = before.content as? ArtifactContent.PreparedImage
        val preparedPdf = before.content is ArtifactContent.PreparedPdf
        val promote =
            selected &&
                (preparedImage != null ||
                    preparedPdf ||
                    (before.content as? ArtifactContent.OriginalImage)?.prepared == true ||
                    (before.content as? ArtifactContent.Pdf)?.prepared == true)
        if (!refresh) {
            val previous = previewJobs[id]
            if (previous?.isActive == true && !promote) return
            if (previous != null && (before.problem != null || before.content != null && !promote))
                return
        }
        val previewThreadId = record.effectiveChatId ?: contextChatIdFor(id)
        if (previewThreadId != null && previewThreadId in historyUnavailableThreads()) {
            failClosedPreview(id, previewThreadId, before)
            return
        }
        val pdfHandoffPin = (before.content as? ArtifactContent.Pdf)?.source?.pin?.invoke()
        if (before.content is ArtifactContent.Pdf && pdfHandoffPin == null) {
            val currentRecord = activePreviews[id]
            if (currentRecord != null && currentRecord.state.content === before.content) {
                activePreviews[id] =
                    currentRecord.copy(
                        state = currentRecord.state.copy(content = null, problem = null),
                    )
                previewObservers.sync(id)
            }
        }
        previewJobs.remove(id)?.cancel()
        val handoffPins = buildList {
            pdfHandoffPin?.let(::add)
            activeThumbnailVersionsFor(id).mapNotNull(service.images::pinActiveRead).let(::addAll)
        }
        fun releaseHandoffPins() {
            handoffPins.forEach(Closeable::close)
        }
        val startedAt =
            before.readStartedAt.takeIf { !refresh && (preparedImage != null || preparedPdf) }
                ?: markContentReadStart(MemorySnapshotClock)
        previewJobs[id] =
            scope
                .launch {
                    val target = parsePreviewTarget(id, service::parseArtifact)
                    // Unverified URL metadata describes the URL. Only reading it establishes
                    // access.
                    val unverifiedFileUrl =
                        target is PreviewTarget.ExternalMedia ||
                            (target as? PreviewTarget.MessageLink)?.artifact is
                                MessageArtifact.PublishedFile
                    var detailAuthorized = false
                    var fileAccessAuthorized = false
                    try {
                        updatePreview(id) { copy(problem = null, readStartedAt = startedAt) }
                        retryArtifactOperation { remainingRetries ->
                            detailAuthorized = false
                            fileAccessAuthorized = false
                            val info = resolvePreviewInfo(id) ?: return@retryArtifactOperation
                            detailAuthorized = !unverifiedFileUrl
                            applyResolvedInfo(id, info)
                            val content =
                                loadPreviewContent(
                                    id = id,
                                    info = info,
                                    before = before,
                                    remainingRetries = remainingRetries,
                                    releaseHandoffPins = ::releaseHandoffPins,
                                    onFileAccessAuthorized = {
                                        fileAccessAuthorized = !unverifiedFileUrl
                                    },
                                )
                            releaseHandoffPins()
                            updatePreview(id) {
                                revokedPreviews.remove(id)
                                clearEvictedPreview(id)
                                copy(content = content, problem = null).also {
                                    when {
                                        content is ArtifactContent.PreparedImage ||
                                            content is ArtifactContent.PreparedPdf ||
                                            content is ArtifactContent.LocalPdf -> Unit
                                        it.hasReadableContent -> rememberPreview(it)
                                        else -> previews.remove(id)
                                    }
                                }
                            }
                        }
                        val promoted = if (isSelected(id)) activePreviews[id]?.state else null
                        if (
                            (promoted?.content is ArtifactContent.PreparedImage ||
                                promoted?.content is ArtifactContent.PreparedPdf) &&
                                previewJobs[id] == currentCoroutineContext()[Job]
                        ) {
                            // This read began as a neighbor. Recheck access for the selected
                            // original.
                            previewJobs.remove(id)
                            readPreview(id)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        handlePreviewFailure(
                            id = id,
                            error = error,
                            unverifiedFileUrl = unverifiedFileUrl,
                            detailAuthorized = detailAuthorized,
                            fileAccessAuthorized = fileAccessAuthorized,
                        )
                    }
                }
                .also { it.invokeOnCompletion { releaseHandoffPins() } }
    }

    private suspend fun resolvePreviewInfo(id: String): ArtifactInfo? {
        val details = service.info(id)
        if (failClosedIfUnavailable(id, details)) return null
        val site = details.resource as? ArtifactResource.Site
        val info =
            if (
                site != null &&
                    details.item.kind == ArtifactKind.Website &&
                    details.browserUrl == null
            ) {
                // Check the message link before replacing an authorized preview.
                val authorized = service.sitePreview(site)
                val signedBrowserUrl =
                    if (authorized.expiresAt != null) {
                        authorized.url
                            .newBuilder()
                            .encodedPath(site.url.encodedPath)
                            .encodedQuery(site.url.encodedQuery)
                            .encodedFragment(site.url.encodedFragment)
                            .build()
                    } else {
                        site.url
                    }
                details.copy(
                    item = details.item.copy(thumbnail = authorized.coverUrl),
                    browserUrl = signedBrowserUrl,
                )
            } else details
        if (failClosedIfUnavailable(id, info)) return null
        return info
    }

    private suspend fun applyResolvedInfo(id: String, info: ArtifactInfo) {
        updatePreview(id) {
            val previousFile = this.info?.mediaFileId
            val preservePromotedPdf =
                this.item?.kind == ArtifactKind.Pdf && info.item.kind == ArtifactKind.File
            val file =
                info.mediaFileId
                    ?: (info.resource as? ArtifactResource.File)
                        ?.fileId
                        .takeIf { preservePromotedPdf }
            val identified = previousFile != null && file != null
            val sameResource =
                if (identified) previousFile == file else this.info?.resource == info.resource
            if (!sameResource) {
                previews.remove(id)
                linkEditors.evict(this.linkSource)
                if (identified) forgetImage(this)
            } else if (
                this.info?.linkSource != null && this.info.linkSource != info.linkSource
            ) {
                linkEditors.evict(this.info.linkSource)
            }
            val effectiveInfo =
                if (sameResource && preservePromotedPdf) {
                    info.copy(item = info.item.copy(kind = ArtifactKind.Pdf))
                } else info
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
        before: ArtifactPreviewState,
        remainingRetries: Int,
        releaseHandoffPins: () -> Unit,
        onFileAccessAuthorized: () -> Unit,
    ): ArtifactContent =
        when (val resource = info.resource) {
            is ArtifactResource.File ->
                loadFileContent(
                    id = id,
                    info = info,
                    resource = resource,
                    releaseHandoffPins = releaseHandoffPins,
                    onFileAccessAuthorized = onFileAccessAuthorized,
                )
            is ArtifactResource.Site ->
                if (info.item.kind == ArtifactKind.Website) websiteCover(info, before)
                else
                    ArtifactContent.HostedPresentation(
                        service.sitePreview(resource).url,
                        remainingRetries,
                    )
            is ArtifactResource.ResolvedHtml -> websiteCover(info, before)
            ArtifactResource.Unsupported -> ArtifactContent.Unsupported
        }

    private suspend fun loadFileContent(
        id: String,
        info: ArtifactInfo,
        resource: ArtifactResource.File,
        releaseHandoffPins: () -> Unit,
        onFileAccessAuthorized: () -> Unit,
    ): ArtifactContent {
        val access = info.resolvedAccess ?: service.fileAccess(resource, info.item)
        onFileAccessAuthorized()
        val pdf =
            access.isPdf &&
                (info.item.kind == ArtifactKind.Pdf || info.item.kind == ArtifactKind.File)
        val resolvedKind =
            when {
                pdf && info.item.kind == ArtifactKind.File -> ArtifactKind.Pdf
                !pdf && info.item.kind == ArtifactKind.Pdf && access.url != null ->
                    fileArtifactKind(access.type, access.name)
                else -> info.item.kind
            }
        val image = resolvedKind == ArtifactKind.Image
        val fullScreenMedia = image || resolvedKind.isVideoKind || pdf
        val prepareImage = image && !isSelected(id)
        val preparePdf = pdf && !isSelected(id)
        val initialAccess = if (prepareImage || preparePdf) access.copy(save = null) else access
        val previous = activePreviews[id]?.state
        val sameFile = access.pointsToSameImage(previous?.access)
        val replaced = previous?.access?.url != null && !sameFile
        val displayed = previous?.content.takeIf { sameFile }
        val resolvedInfo =
            if (info.item.kind == resolvedKind) info
            else info.copy(item = info.item.copy(kind = resolvedKind))
        updatePreview(id) {
            revokedPreviews.remove(id)
            clearEvictedPreview(id)
            if (
                this.access?.linkSource != null &&
                    this.access.linkSource != initialAccess.linkSource
            ) {
                linkEditors.evict(this.access.linkSource)
            }
            val demotedPdf = !pdf && this.item?.kind == ArtifactKind.Pdf
            if (fullScreenMedia && !sameFile) {
                previews.remove(id)
                if (replaced) forgetImage(this)
            } else if (demotedPdf) {
                previews.remove(id)
            }
            copy(
                item = resolvedInfo.item,
                info = resolvedInfo,
                access = initialAccess,
                content = content.takeIf { !demotedPdf && (!fullScreenMedia || sameFile) },
            )
        }
        val localPdf = if (pdf) localPreviewPdf(id) else null
        val readableLocalPdf =
            if (localPdf != null) {
                val readable = withContext(Dispatchers.IO) { localPdf.isFile && localPdf.canRead() }
                if (!readable) failedLocalPdfs.add(id)
                readable && canUseLocalPdf(id)
            } else false
        if (image && access.isRasterImage) {
            holdPinnedOriginalImage(
                id = id,
                access = access,
                initialAccess = initialAccess,
                cachedOnly = prepareImage,
                releaseHandoffPins = releaseHandoffPins,
            )
        } else if (pdf && !readableLocalPdf) {
            holdPinnedPdf(
                id = id,
                access = access,
                initialAccess = initialAccess,
                cachedOnly = preparePdf,
                releaseHandoffPins = releaseHandoffPins,
            )
        }
        releaseHandoffPins()
        return when {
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
    }

    private suspend fun holdPinnedOriginalImage(
        id: String,
        access: ArtifactAccess,
        initialAccess: ArtifactAccess,
        cachedOnly: Boolean,
        releaseHandoffPins: () -> Unit,
    ) {
        service.images.withFile<Unit>(
            checkNotNull(access.url),
            access.version,
            cachedOnly = cachedOnly,
            fallbackCacheKey = access.uploadedImageCacheKey,
        ) { file ->
            releaseHandoffPins()
            val neighboring = !isSelected(id)
            updatePreview(id) {
                copy(
                    // Finishing the file read cannot restore withdrawn export access.
                    access =
                        when {
                            this.access !== initialAccess -> this.access
                            neighboring -> access.copy(save = null)
                            else -> access
                        },
                    content =
                        ArtifactContent.OriginalImage(
                            file,
                            content?.previewBitmap,
                            prepared = neighboring,
                        ),
                    problem = null,
                )
            }
            // This selected/neighbor read owns the file until it leaves the pager window.
            awaitCancellation()
        }
    }

    private suspend fun holdPinnedPdf(
        id: String,
        access: ArtifactAccess,
        initialAccess: ArtifactAccess,
        cachedOnly: Boolean,
        releaseHandoffPins: () -> Unit,
    ) {
        service.pdfs.withFile<Unit>(
            checkNotNull(access.url),
            access.version,
            cachedOnly = cachedOnly,
        ) { file ->
            releaseHandoffPins()
            val neighboring = !isSelected(id)
            var attachRelease = false
            updatePreview(id) {
                attachRelease = (content as? ArtifactContent.Pdf)?.source !== file
                copy(
                    access =
                        when {
                            this.access !== initialAccess -> this.access
                            neighboring -> access.copy(save = null)
                            else -> access
                        },
                    content = ArtifactContent.Pdf(file, prepared = neighboring),
                    problem = null,
                )
            }
            if (attachRelease) {
                val ownerThread = Thread.currentThread()
                file.onRelease {
                    if (Thread.currentThread() === ownerThread) {
                        releasePdfContent(id, file)
                    } else {
                        scope.launch { releasePdfContent(id, file) }
                    }
                }
            }
            awaitCancellation()
        }
    }

    private suspend fun handlePreviewFailure(
        id: String,
        error: Exception,
        unverifiedFileUrl: Boolean,
        detailAuthorized: Boolean,
        fileAccessAuthorized: Boolean,
    ) {
        val errorType = problem(error)
        val failedPreview = activePreviews[id]?.state
        if (
            detailAuthorized &&
                errorType == ArtifactProblem.Missing &&
                failedPreview != null &&
                failedPreview.id == id &&
                failedPreview.isImage &&
                service.independentThumbnailUrl(failedPreview.info, failedPreview.access?.url) !=
                    null
        ) {
            updatePreview(id) {
                previews.remove(id)
                copy(
                    content = content as? ArtifactContent.PreparedImage,
                    access = null,
                )
            }
            val thumbnail = readThumbnailAfterMissingOriginal(id, failedPreview.access?.url)
            if (thumbnail != null) {
                updatePreview(id) {
                    previews.remove(id)
                    copy(
                        content = ArtifactContent.Image(thumbnail),
                        problem = ArtifactProblem.OriginalUnavailable,
                    )
                }
                return
            }
        }
        val revoked = errorType == ArtifactProblem.Denied || errorType == ArtifactProblem.Missing
        if (revoked) evictPreviewLinkEditors(id, failedPreview)
        if (revoked && failedPreview?.isFullScreenMedia == true && !isUploadedVisual(id)) {
            forgetImage(failedPreview)
        }
        val discardContent = revoked || errorType == ArtifactProblem.Unsupported
        val revokeSource = parsePreviewTarget(id, service::parseArtifact).inlineRevokeSource
        updatePreview(id) {
            if (revoked && !isUploadedVisual(id) && isInActiveVisit(id)) {
                revokedPreviews[id] = errorType
            }
            if (revoked && isUploadedVisual(id)) {
                revokeChatImage(id, errorType)
            } else {
                if (discardContent) previews.remove(id)
                if (revoked && !detailAuthorized) {
                    revokeSource?.let(inlineImages::revoke)
                }
            }
            copy(
                item = item.takeUnless { revoked && unverifiedFileUrl },
                info = info.takeUnless { revoked && !detailAuthorized },
                content =
                    content.takeIf {
                        !discardContent &&
                            (hasReadableContent ||
                                (content is ArtifactContent.LocalPdf && canUseLocalPdf(id)) ||
                                content is ArtifactContent.HostedPresentation ||
                                content is ArtifactContent.Media ||
                                (content as? ArtifactContent.PreparedImage)?.bitmap != null)
                    },
                access =
                    access.takeUnless {
                        revoked && (!fileAccessAuthorized || isFullScreenMedia)
                    },
                problem =
                    if (revoked && fileAccessAuthorized && !isImage && !isVideo && !isPdf)
                        ArtifactProblem.Unavailable
                    else errorType,
            )
        }
    }

    private suspend fun websiteCover(
        info: ArtifactInfo,
        previous: ArtifactPreviewState,
    ): ArtifactContent.WebsiteCover {
        val retained =
            (previous.content as? ArtifactContent.WebsiteCover)?.image.takeIf {
                previous.info?.resource == info.resource &&
                    previous.info.thumbnailUrl == info.thumbnailUrl
            }
        return ArtifactContent.WebsiteCover(optionalPreviewThumbnail(info.thumbnailUrl, retained))
    }

    private suspend fun optionalPreviewThumbnail(
        url: String?,
        retained: ArtifactContent.Image? = null,
    ): ArtifactContent.Image? =
        try {
            service.thumbnail(url, edge = 1440)?.image
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onSessionFailure(error)
            retained.takeIf { artifactProblem(error) == ArtifactProblem.Temporary }
        }

    private suspend fun readThumbnailAfterMissingOriginal(
        id: String,
        originalUrl: HttpUrl?,
    ): Bitmap? =
        try {
            // A failed original URL can also mean access was revoked. Recheck the thumbnail path.
            val info = service.info(id)
            if (info.item.kind == ArtifactKind.Image)
                service.thumbnail(service.independentThumbnailUrl(info, originalUrl))?.image?.bitmap
            else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onSessionFailure(error)
            null
        }

    private suspend fun updatePreview(
        id: String,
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
        if (documentScopes.isNotEmpty()) {
            evictDocumentScopedPreviews(documentScopes)
        }
        activePreviews[id] = record.copy(state = next)
        previewObservers.sync(id)
    }

    private fun problem(error: Exception): ArtifactProblem {
        onSessionFailure(error)
        return artifactProblem(error)
    }

    private fun evictPreviewLinkEditors(
        id: String,
        preview: ArtifactPreviewState? = null,
    ) {
        evictPreviewLinkSources(preview)
        evictPreviewLinkSources(activePreviews[id]?.state)
        evictPreviewLinkSources(previews.peekKey(id)?.state)
        evictPreviewLinkSources(mountedPreviews[id]?.state)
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
        (problem == ArtifactProblem.Denied ||
            (problem == ArtifactProblem.Missing && item == null))

private fun ArtifactPreviewState.withoutSave(): ArtifactPreviewState =
    copy(access = access?.copy(save = null, previewOnly = true))
