package ai.okou.android.artifacts

import ai.okou.android.api.ResponseLimitExceeded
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
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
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

private val nextZipOverlayNumber = AtomicLong(1L)

fun nextZipOverlayId(): Long = nextZipOverlayNumber.getAndIncrement()

class ZipEntryOverlay(
    val depth: Int,
    val openerArtifactId: String,
    val parentOverlayId: Long?,
    val archiveName: String,
    val archiveFile: File,
    val index: ZipArchiveIndex,
    val initialEntryIndex: Int,
    val previewOnly: Boolean,
    val tempDir: File,
    val sourcePin: Closeable? = null,
    val initiallyExpanded: Boolean = false,
    val overlayId: Long = nextZipOverlayNumber.getAndIncrement(),
) {
    var settledEntryIndex: Int =
        initialEntryIndex.coerceIn(0, (index.entries.size - 1).coerceAtLeast(0))
}

data class ZipReturnFocus(
    val targetArtifactId: String,
    val targetOverlayId: Long?,
    val entryKey: String,
)

private val nextSqliteOverlayNumber = AtomicLong(1L)

class SqliteTableOverlay(
    val openerArtifactId: String,
    val parentOverlayId: Long?,
    val databaseFile: File,
    val schemaObject: SqliteSchemaObject,
    val canExport: Boolean,
    val sourcePin: Closeable? = null,
    val initiallyExpanded: Boolean = false,
    val overlayId: Long = nextSqliteOverlayNumber.getAndIncrement(),
)

data class SqliteReturnFocus(
    val targetArtifactId: String,
    val targetOverlayId: Long?,
    val objectKey: String,
)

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

    var zipEntryStack by mutableStateOf<List<ZipEntryOverlay>>(emptyList())
        private set

    var zipReturnFocus by mutableStateOf<ZipReturnFocus?>(null)
        private set

    var sqliteTableOverlay by mutableStateOf<SqliteTableOverlay?>(null)
        private set

    var sqliteReturnFocus by mutableStateOf<SqliteReturnFocus?>(null)
        private set

    private val rootSlot = PreviewSlot(isOverlay = false)
    private val overlaySlot = PreviewSlot(isOverlay = true)
    private val slots = listOf(rootSlot, overlaySlot)

    private var sourceReturnVisit: ArtifactPreviewVisit? = null

    private val failedLocalPdfs = mutableStateSetOf<String>()
    private val failedLocalZips = mutableStateSetOf<String>()
    private val failedLocalSqlites = mutableStateSetOf<String>()

    private val activePreviews = mutableMapOf<String, PreviewRecord>()
    private val previews = LinkedHashMap<String, PreviewRecord>(3, 0.75f, true)
    private val previewJobs = mutableMapOf<String, Job>()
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
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        if (clearPageJob) previewPageJob = null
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
        clearSqliteOverlays()
        clearZipOverlays()
        previewVisit = null
        sourceReturnVisit = null
        documentOverlay = null
        documentReturn = null
        slots.forEach(PreviewSlot::clear)
        activePreviews.clear()
        failedLocalPdfs.clear()
        failedLocalZips.clear()
        failedLocalSqlites.clear()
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

    fun refreshActivePreviews() {
        if (!catalog.workspaceCatalogDenied) {
            for (slot in slots) {
                val id = slot.selectedId ?: continue
                if (id !in activePreviews) ensureSlotPreview(slot, id)
            }
        }
        val unavailable = catalog.historyUnavailableThreads
        for (id in activePreviews.keys.toList()) {
            val chatId = activePreviews[id]?.effectiveChatId
            if (chatId == null || chatId !in unavailable) readPreview(id, refresh = true)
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
        cancelAllPreviewJobs()
        val changedIds = mutableListOf<String>()
        for ((id, record) in activePreviews) {
            val selected = isSelected(id)
            val released =
                releasePreviewOriginal(
                    record,
                    keepActivePdf = selected,
                    keepActiveZip = selected,
                    keepActiveSqlite = selected,
                )
            if (released !== record) {
                activePreviews[id] = released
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
            clearSqliteOverlays(evictedRecords.keys)
            clearZipOverlays(evictedRecords.keys)
        }

        val visitMatchesThread =
            previewVisit?.let { it.threadId == threadId || it.query?.chatThreadId == threadId } ==
                true
        if (evictActiveByCatalog) {
            cancelAllPreviewJobs()
        } else {
            evictedRecords.keys.forEach { previewJobs.remove(it)?.cancel() }
            if (visitMatchesThread) previewPageJob?.cancel()
        }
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
        clearSqliteOverlays()
        clearZipOverlays()
        documentOverlay = null
        documentReturn = null
    }

    fun select(id: String?, item: ArtifactItem? = null, sourceChatId: String? = null) =
        selectInSlot(rootSlot, id, item, sourceChatId)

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
            clearSqliteOverlays()
            clearZipOverlays()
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
            clearSqliteOverlays()
            clearZipOverlays()
        }
        val previousSelectedId = slot.switchSelection(id, sourceChatId, retainNeighbors)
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
                    (documentOverlay != null ||
                        documentReturn != null ||
                        zipEntryStack.isNotEmpty() ||
                        sqliteTableOverlay != null)
            ) {
                clearOverlayPreviewState()
                clearSqliteOverlays()
                clearZipOverlays()
                documentOverlay = null
                documentReturn = null
            }
            return
        }
        clearSaveResult()
        cancelAllPreviewJobs()
        clearSqliteOverlays()
        clearZipOverlays()
        val syncedIds =
            linkedSetOf<String>().apply {
                addAll(activePreviews.keys)
                slots.mapNotNullTo(this) { it.selectedId }
            }
        activePreviews.clear()
        slots.forEach(PreviewSlot::clear)
        failedLocalPdfs.clear()
        failedLocalZips.clear()
        failedLocalSqlites.clear()
        documentOverlay = null
        documentReturn = null
        previewVisit = visit
        syncedIds.forEach(previewObservers::sync)
    }

    fun openRootZipEntry(
        artifactId: String,
        archiveName: String,
        index: ZipArchiveIndex,
        entryIndex: Int,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        if (index.entries.isEmpty() || !isSelected(artifactId)) return false
        val state = activePreviews[artifactId]?.state ?: return false
        if (state.problem.isImageUnavailable) return false
        val previewOnly = state.access?.previewOnly == true || state.access?.save == null
        val archiveFile: File
        val pin: Closeable?
        when (val content = state.content) {
            is ArtifactContent.Zip -> {
                val acquired = content.source.pin() ?: return false
                archiveFile = content.source.file
                pin = acquired
            }
            is ArtifactContent.LocalZip -> {
                archiveFile = content.file
                pin = null
            }
            else -> return false
        }
        val overlayId = nextZipOverlayNumber.getAndIncrement()
        val tempDir =
            try {
                service.createZipExtractDir(overlayId)
            } catch (_: Exception) {
                pin?.close()
                return false
            }
        clearZipOverlays()
        zipReturnFocus = null
        zipEntryStack =
            listOf(
                ZipEntryOverlay(
                    depth = 0,
                    openerArtifactId = artifactId,
                    parentOverlayId = null,
                    archiveName = archiveName,
                    archiveFile = archiveFile,
                    index = index,
                    initialEntryIndex = entryIndex.coerceIn(0, index.entries.lastIndex),
                    previewOnly = previewOnly,
                    tempDir = tempDir,
                    sourcePin = pin,
                    initiallyExpanded = initiallyExpanded,
                    overlayId = overlayId,
                ),
            )
        return true
    }

    fun pushNestedZipOverlay(
        parent: ZipEntryOverlay,
        archiveName: String,
        archiveFile: File,
        index: ZipArchiveIndex,
        entryIndex: Int,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        if (index.entries.isEmpty()) return false
        val currentTop = zipEntryStack.lastOrNull() ?: return false
        if (currentTop !== parent) return false
        val overlayId = nextZipOverlayNumber.getAndIncrement()
        val tempDir =
            try {
                service.createZipExtractDir(overlayId)
            } catch (_: Exception) {
                return false
            }
        zipReturnFocus = null
        zipEntryStack =
            zipEntryStack +
                ZipEntryOverlay(
                    depth = zipEntryStack.size,
                    openerArtifactId = parent.openerArtifactId,
                    parentOverlayId = parent.overlayId,
                    archiveName = archiveName,
                    archiveFile = archiveFile,
                    index = index,
                    initialEntryIndex = entryIndex.coerceIn(0, index.entries.lastIndex),
                    previewOnly = parent.previewOnly,
                    tempDir = tempDir,
                    sourcePin = null,
                    initiallyExpanded = initiallyExpanded,
                    overlayId = overlayId,
                )
        return true
    }

    fun popZipOverlay(expected: ZipEntryOverlay? = zipEntryStack.lastOrNull()) {
        val current = zipEntryStack.lastOrNull() ?: return
        if (expected != null && current !== expected) return
        if (sqliteTableOverlay?.parentOverlayId == current.overlayId) {
            clearSqliteOverlays()
        }
        val settled = current.index.entries.getOrNull(current.settledEntryIndex)
        zipEntryStack = zipEntryStack.dropLast(1)
        disposeZipOverlays(listOf(current))
        zipReturnFocus = settled?.let {
            ZipReturnFocus(
                targetArtifactId = current.openerArtifactId,
                targetOverlayId = current.parentOverlayId,
                entryKey = it.key,
            )
        }
    }

    fun clearZipOverlays(onlyForArtifactIds: Set<String>? = null) {
        val currentStack = zipEntryStack
        if (currentStack.isNotEmpty()) {
            val matches =
                onlyForArtifactIds == null ||
                    currentStack.first().openerArtifactId in onlyForArtifactIds
            if (matches) {
                val clearedIds = currentStack.mapTo(hashSetOf()) { it.overlayId }
                if (sqliteTableOverlay?.parentOverlayId in clearedIds) {
                    clearSqliteOverlays()
                }
                zipEntryStack = emptyList()
                disposeZipOverlays(currentStack.asReversed())
            }
        }
        val pendingFocus = zipReturnFocus
        if (
            pendingFocus != null &&
                (onlyForArtifactIds == null || pendingFocus.targetArtifactId in onlyForArtifactIds)
        ) {
            zipReturnFocus = null
        }
    }

    fun hasPendingZipReturn(artifactId: String): Boolean =
        zipReturnFocus?.let { it.targetArtifactId == artifactId && it.targetOverlayId == null } ==
            true

    fun consumeZipReturnFocus(focus: ZipReturnFocus) {
        if (zipReturnFocus == focus) zipReturnFocus = null
    }

    fun openRootSqliteTableOverlay(
        artifactId: String,
        schemaObject: SqliteSchemaObject,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        if (schemaObject.kind == SqliteObjectKind.VirtualTable || !isSelected(artifactId)) {
            return false
        }
        val state = activePreviews[artifactId]?.state ?: return false
        if (state.problem.isImageUnavailable) return false
        val canExport = state.access?.save != null && !state.access.previewOnly
        val databaseFile: File
        val pin: Closeable?
        when (val content = state.content) {
            is ArtifactContent.Sqlite -> {
                val acquired = content.source.pin() ?: return false
                databaseFile = content.source.file
                pin = acquired
            }
            is ArtifactContent.LocalSqlite -> {
                databaseFile = content.file
                pin = null
            }
            else -> return false
        }
        clearSqliteOverlays()
        sqliteReturnFocus = null
        sqliteTableOverlay =
            SqliteTableOverlay(
                openerArtifactId = artifactId,
                parentOverlayId = null,
                databaseFile = databaseFile,
                schemaObject = schemaObject,
                canExport = canExport,
                sourcePin = pin,
                initiallyExpanded = initiallyExpanded,
            )
        return true
    }

    fun openZipSqliteTableOverlay(
        parent: ZipEntryOverlay,
        databaseFile: File,
        schemaObject: SqliteSchemaObject,
        canExport: Boolean,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        if (schemaObject.kind == SqliteObjectKind.VirtualTable) return false
        if (zipEntryStack.lastOrNull() !== parent) return false
        clearSqliteOverlays()
        sqliteReturnFocus = null
        sqliteTableOverlay =
            SqliteTableOverlay(
                openerArtifactId = parent.openerArtifactId,
                parentOverlayId = parent.overlayId,
                databaseFile = databaseFile,
                schemaObject = schemaObject,
                canExport = canExport,
                sourcePin = null,
                initiallyExpanded = initiallyExpanded,
            )
        return true
    }

    fun popSqliteTableOverlay(expected: SqliteTableOverlay? = sqliteTableOverlay) {
        val current = sqliteTableOverlay ?: return
        if (expected != null && current !== expected) return
        sqliteTableOverlay = null
        disposeSqliteOverlay(current)
        sqliteReturnFocus =
            SqliteReturnFocus(
                targetArtifactId = current.openerArtifactId,
                targetOverlayId = current.parentOverlayId,
                objectKey = current.schemaObject.key,
            )
    }

    fun clearSqliteOverlays(onlyForArtifactIds: Set<String>? = null) {
        val current = sqliteTableOverlay
        if (
            current != null &&
                (onlyForArtifactIds == null || current.openerArtifactId in onlyForArtifactIds)
        ) {
            sqliteTableOverlay = null
            disposeSqliteOverlay(current)
        }
        val pendingFocus = sqliteReturnFocus
        if (
            pendingFocus != null &&
                (onlyForArtifactIds == null || pendingFocus.targetArtifactId in onlyForArtifactIds)
        ) {
            sqliteReturnFocus = null
        }
    }

    fun hasPendingSqliteReturn(artifactId: String): Boolean =
        sqliteReturnFocus?.let {
            it.targetArtifactId == artifactId && it.targetOverlayId == null
        } == true

    fun consumeSqliteReturnFocus(focus: SqliteReturnFocus) {
        if (sqliteReturnFocus == focus) sqliteReturnFocus = null
    }

    private fun disposeSqliteOverlay(overlay: SqliteTableOverlay) {
        try {
            overlay.sourcePin?.close()
        } catch (_: Exception) {}
    }

    private fun disposeZipOverlays(overlays: List<ZipEntryOverlay>) {
        if (overlays.isEmpty()) return
        val dirs = overlays.map { it.tempDir }
        overlays.forEach { overlay ->
            try {
                overlay.sourcePin?.close()
            } catch (_: Exception) {}
        }
        // Delete extracted directories on the application scope even while closing.
        service.deleteZipExtractDirs(dirs)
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
                previewJobs[id]?.isActive != true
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

    fun openDocumentImages(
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

    fun clearDocumentReturn() {
        documentReturn = null
    }

    fun hasPendingDocumentReturn(artifactId: String): Boolean =
        documentReturn?.let {
            it.artifactId == artifactId && (it.openingFocus != null || it.codeReturn != null)
        } == true

    fun finishDocumentReturn(returning: ArtifactDocumentReturn?) {
        if (returning != null && documentReturn == returning) documentReturn = null
    }

    fun finishDocumentCodeReturn(visit: ArtifactDocumentCodeReturn) {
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
                previewJobs.remove(removedId)?.cancel()
                activePreviews.remove(removedId)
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

    fun loadPreviewEdge(visit: ArtifactPreviewVisit) {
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
                val page =
                    retryArtifactOperation(canRetry = catalog::isAuthorized) {
                        service.page(query, cursor)
                    }
                currentCoroutineContext().ensureActive()
                if (!catalog.isAuthorized()) return@launch
                visit.receive(page)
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
                                ?: service.info(id).let { info ->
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

    suspend fun prepareOriginalShare(
        id: String,
        original: ArtifactSave,
        destination: () -> OutputStream,
    ): ArtifactSaveResult {
        fun isCurrent() =
            catalog.isAuthorized() &&
                isSelected(id) &&
                activePreviews[id]?.state?.access?.save == original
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
            val details = service.info(id)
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
                previewJobs.remove(id)?.cancel()
                val uploadedVisual = isUploadedVisual(id, target)
                updatePreview(id) {
                    if (isFullScreenMedia || uploadedVisual) forgetImage(this)
                    else previews.remove(id)
                    if (uploadedVisual) {
                        inlineImages.revoke(target.inlineRevokeSource ?: id)
                    } else {
                        target.inlineRevokeSource?.let(inlineImages::revoke)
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
        clearSqliteOverlays(overlayIds)
        clearZipOverlays(overlayIds)
        val previousSelected = overlaySlot.selectedId
        val overlayVisitIds =
            overlayPreviewVisit?.entries?.mapTo(linkedSetOf()) { it.source }.orEmpty()
        val rootVisitIds = previewVisit?.entries?.mapTo(hashSetOf()) { it.source }.orEmpty()
        overlaySlot.clear()
        clearStaleSaveResult()
        val syncedIds = linkedSetOf<String>()
        for (id in overlayIds) {
            if (!rootSlot.contains(id)) {
                previewJobs.remove(id)?.cancel()
                if (activePreviews.remove(id) != null || id == previousSelected) syncedIds += id
            }
        }
        for (id in overlayIds + overlayVisitIds) {
            if (!rootSlot.contains(id) && id !in rootVisitIds) {
                failedLocalPdfs.remove(id)
                failedLocalZips.remove(id)
                failedLocalSqlites.remove(id)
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
        keepActivePdf: Boolean = false,
        keepActiveZip: Boolean = false,
        keepActiveSqlite: Boolean = false,
    ): PreviewRecord {
        val released =
            when (val content = record.state.content) {
                is ArtifactContent.OriginalImage ->
                    record.state.copy(content = ArtifactContent.PreparedImage(content.fallback))
                is ArtifactContent.Pdf ->
                    if (keepActivePdf && !content.prepared) record.state
                    else record.state.copy(content = ArtifactContent.PreparedPdf)
                is ArtifactContent.Zip ->
                    if (keepActiveZip && !content.prepared) record.state
                    else record.state.copy(content = ArtifactContent.PreparedZip)
                is ArtifactContent.Sqlite ->
                    if (keepActiveSqlite && !content.prepared) record.state
                    else record.state.copy(content = ArtifactContent.PreparedSqlite)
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
            previewJobs.remove(id)?.cancel()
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
        previewJobs.remove(id)?.cancel()
        activePreviews.remove(id)
        if (mediaState != null) {
            forgetImage(mediaState)
        } else {
            previews.remove(id)
        }
        invalidateDocuments(setOf(id))
        clearSqliteOverlays(setOf(id))
        clearZipOverlays(setOf(id))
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

    private fun localPreviewPdf(id: String): File? =
        if (!canUseLocalPdf(id)) null
        else
            listOfNotNull(overlayPreviewVisit, previewVisit).firstNotNullOfOrNull { visit ->
                visit.entries.firstOrNull { it.source == id && it.localFile != null }?.localFile
            }

    private fun localPreviewZip(id: String): File? =
        if (id in failedLocalZips) null
        else
            listOfNotNull(overlayPreviewVisit, previewVisit).firstNotNullOfOrNull { visit ->
                visit.entries.firstOrNull { it.source == id && it.localFile != null }?.localFile
            }

    private fun localPreviewSqlite(id: String): File? =
        if (id in failedLocalSqlites) null
        else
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
                ?: if (!slot.isOverlay) catalog.catalogContextChatId else null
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
        val record = activePreviews[id] ?: return
        if ((record.state.content as? ArtifactContent.Pdf)?.source === file) {
            val readStartedAt =
                record.state.readStartedAt.takeIf { previewJobs[id]?.isActive == true }
            activePreviews[id] =
                record.copy(
                    state = record.state.copy(content = null, readStartedAt = readStartedAt),
                )
            previewObservers.sync(id)
        }
    }

    private fun releaseZipContent(id: String, file: ArtifactZipFile) {
        if (cleared) return
        val record = activePreviews[id] ?: return
        if ((record.state.content as? ArtifactContent.Zip)?.source === file) {
            clearZipOverlays(setOf(id))
            val readStartedAt =
                record.state.readStartedAt.takeIf { previewJobs[id]?.isActive == true }
            activePreviews[id] =
                record.copy(
                    state = record.state.copy(content = null, readStartedAt = readStartedAt),
                )
            previewObservers.sync(id)
        }
    }

    private fun releaseSqliteContent(id: String, file: PinnedDiskFile) {
        if (cleared) return
        val record = activePreviews[id] ?: return
        if ((record.state.content as? ArtifactContent.Sqlite)?.source === file) {
            clearSqliteOverlays(setOf(id))
            val readStartedAt =
                record.state.readStartedAt.takeIf { previewJobs[id]?.isActive == true }
            activePreviews[id] =
                record.copy(
                    state = record.state.copy(content = null, readStartedAt = readStartedAt),
                )
            previewObservers.sync(id)
        }
    }

    private fun rememberPreview(preview: ArtifactPreviewState, fitted: MemoryCache.Key? = null) {
        val sourceChatId =
            preview.info?.sourceChatId
                ?: activePreviews[preview.id]?.effectiveChatId
                ?: contextChatIdFor(preview.id)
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
        if (previous.isZip) failedLocalZips.add(previous.id)
        if (previous.isSqlite) failedLocalSqlites.add(previous.id)
    }

    private fun withdrawExport(
        id: String,
        saveDenied: Boolean = false,
        lostAccess: ArtifactProblem? = null,
    ) {
        if (lostAccess != null) {
            evictPreviewLinkEditors(id)
            clearSqliteOverlays(setOf(id))
            clearZipOverlays(setOf(id))
            val candidate = allStatesFor(id).firstOrNull()
            if (candidate != null) forgetImage(candidate) else previews.remove(id)
            val revokeSource =
                parsePreviewTarget(id, service::parseArtifact).inlineRevokeSource ?: id
            inlineImages.revoke(revokeSource)
            previewJobs.remove(id)?.cancel()
            activePreviews[id]?.let { record ->
                activePreviews[id] =
                    PreviewRecord(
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

    private fun readPreview(id: String, refresh: Boolean = false) {
        if (
            !catalog.isAuthorized() ||
                !catalog.active ||
                !catalog.foreground ||
                isVisitDeniedFor(id)
        )
            return
        val record = activePreviews[id] ?: return
        val before = record.state
        val selected = isSelected(id)
        val preparedImage = before.content as? ArtifactContent.PreparedImage
        val preparedPdf = before.content is ArtifactContent.PreparedPdf
        val preparedZip = before.content is ArtifactContent.PreparedZip
        val preparedSqlite = before.content is ArtifactContent.PreparedSqlite
        val promote =
            selected &&
                (preparedImage != null ||
                    preparedPdf ||
                    preparedZip ||
                    preparedSqlite ||
                    (before.content as? ArtifactContent.OriginalImage)?.prepared == true ||
                    (before.content as? ArtifactContent.Pdf)?.prepared == true ||
                    (before.content as? ArtifactContent.Zip)?.prepared == true ||
                    (before.content as? ArtifactContent.Sqlite)?.prepared == true)
        if (!refresh) {
            val previous = previewJobs[id]
            if (previous?.isActive == true && !promote) return
            if (previous != null && (before.problem != null || before.content != null && !promote))
                return
        }
        val previewThreadId = record.effectiveChatId ?: contextChatIdFor(id)
        if (previewThreadId != null && previewThreadId in catalog.historyUnavailableThreads) {
            failClosedPreview(id, previewThreadId, before)
            return
        }
        previewJobs.remove(id)?.cancel()
        val startedAt =
            before.readStartedAt.takeIf {
                !refresh && (preparedImage != null || preparedPdf || preparedZip || preparedSqlite)
            } ?: markContentReadStart(catalog.snapshotClock)
        previewJobs[id] = scope.launch {
            val target = parsePreviewTarget(id, service::parseArtifact)
            // Unverified URL metadata describes the URL. Only reading it establishes access.
            val unverifiedTarget =
                target is PreviewTarget.ExternalMedia ||
                    (target as? PreviewTarget.MessageLink)?.artifact is
                        MessageArtifact.PublishedFile
            var stage = ReadStage.Unverified
            try {
                updatePreview(id) { copy(problem = null, readStartedAt = startedAt) }
                retryArtifactOperation(canRetry = catalog::isAuthorized) { remainingRetries ->
                    if (!catalog.isAuthorized()) return@retryArtifactOperation
                    stage = ReadStage.Unverified
                    val info = resolvePreviewInfo(id) ?: return@retryArtifactOperation
                    if (!catalog.isAuthorized()) return@retryArtifactOperation
                    if (!unverifiedTarget) stage = ReadStage.Detail
                    applyResolvedInfo(id, info)
                    val content =
                        loadPreviewContent(
                            id = id,
                            info = info,
                            before = before,
                            remainingRetries = remainingRetries,
                            onFileAccess = { if (!unverifiedTarget) stage = ReadStage.FileAccess },
                        )
                    if (!catalog.isAuthorized()) return@retryArtifactOperation
                    updatePreview(id) {
                        copy(content = content, problem = null).also {
                            when {
                                content is ArtifactContent.PreparedImage ||
                                    content is ArtifactContent.PreparedPdf ||
                                    content is ArtifactContent.LocalPdf ||
                                    content is ArtifactContent.PreparedZip ||
                                    content is ArtifactContent.LocalZip ||
                                    content is ArtifactContent.ZipEmpty ||
                                    content is ArtifactContent.ZipOversized ||
                                    content is ArtifactContent.ZipTooManyEntries ||
                                    content is ArtifactContent.ZipUnsafe ||
                                    content is ArtifactContent.ZipInvalid ||
                                    content is ArtifactContent.PreparedSqlite ||
                                    content is ArtifactContent.LocalSqlite ||
                                    content is ArtifactContent.SqliteEmpty ||
                                    content is ArtifactContent.SqliteOversized ||
                                    content is ArtifactContent.SqliteInvalid -> Unit
                                it.hasReadableContent -> rememberPreview(it)
                                else -> previews.remove(id)
                            }
                        }
                    }
                }
                val promoted = if (isSelected(id)) activePreviews[id]?.state else null
                if (
                    (promoted?.content is ArtifactContent.PreparedImage ||
                        promoted?.content is ArtifactContent.PreparedPdf ||
                        promoted?.content is ArtifactContent.PreparedZip ||
                        promoted?.content is ArtifactContent.PreparedSqlite) &&
                        previewJobs[id] == currentCoroutineContext()[Job]
                ) {
                    // This read began as a neighbor. Recheck access for the selected original.
                    previewJobs.remove(id)
                    readPreview(id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (!catalog.isAuthorized() && artifactProblem(error) != ArtifactProblem.Denied) {
                    return@launch
                }
                handlePreviewFailure(id, error, target, unverifiedTarget, stage)
            }
        }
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
            val preservePromotedZip =
                this.item?.kind == ArtifactKind.Zip && info.item.kind == ArtifactKind.File
            val preservePromotedSqlite =
                this.item?.kind == ArtifactKind.Database && info.item.kind == ArtifactKind.File
            val file =
                info.mediaFileId
                    ?: (info.resource as? ArtifactResource.File)?.fileId.takeIf {
                        preservePromotedPdf || preservePromotedZip || preservePromotedSqlite
                    }
            val identified = previousFile != null && file != null
            val sameResource =
                if (identified) previousFile == file else this.info?.resource == info.resource
            if (!sameResource) {
                previews.remove(id)
                linkEditors.evict(this.linkSource)
                clearSqliteOverlays(setOf(id))
                clearZipOverlays(setOf(id))
                if (identified) forgetImage(this)
            } else if (this.info?.linkSource != null && this.info.linkSource != info.linkSource) {
                linkEditors.evict(this.info.linkSource)
            }
            val effectiveInfo =
                when {
                    sameResource && preservePromotedPdf ->
                        info.copy(item = info.item.copy(kind = ArtifactKind.Pdf))
                    sameResource && preservePromotedZip ->
                        info.copy(item = info.item.copy(kind = ArtifactKind.Zip))
                    sameResource && preservePromotedSqlite ->
                        info.copy(item = info.item.copy(kind = ArtifactKind.Database))
                    else -> info
                }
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
        onFileAccess: () -> Unit,
    ): ArtifactContent =
        when (val resource = info.resource) {
            is ArtifactResource.File -> loadFileContent(id, info, resource, onFileAccess)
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
        onFileAccess: () -> Unit,
    ): ArtifactContent {
        val access = info.resolvedAccess ?: service.fileAccess(resource, info.item)
        onFileAccess()
        val pdf =
            access.isPdf &&
                (info.item.kind == ArtifactKind.Pdf || info.item.kind == ArtifactKind.File)
        val supportsArchive =
            info.item.kind == ArtifactKind.Zip || info.item.kind == ArtifactKind.File
        val archiveFormat = if (supportsArchive) access.archiveFormat else null
        val zip = archiveFormat != null
        val supportsSqlite =
            info.item.kind == ArtifactKind.Database || info.item.kind == ArtifactKind.File
        val sqlite = !zip && supportsSqlite && access.isSqlite
        val resolvedKind =
            when {
                pdf && info.item.kind == ArtifactKind.File -> ArtifactKind.Pdf
                zip && info.item.kind == ArtifactKind.File -> ArtifactKind.Zip
                sqlite && info.item.kind == ArtifactKind.File -> ArtifactKind.Database
                !pdf && info.item.kind == ArtifactKind.Pdf && access.url != null ->
                    fileArtifactKind(access.type, access.name)
                !zip && info.item.kind == ArtifactKind.Zip && access.url != null ->
                    fileArtifactKind(access.type, access.name)
                !sqlite && info.item.kind == ArtifactKind.Database && access.url != null ->
                    fileArtifactKind(access.type, access.name)
                else -> info.item.kind
            }
        val image = resolvedKind == ArtifactKind.Image
        val fullScreenMedia = image || resolvedKind.isVideoKind || pdf
        val prepareImage = image && !isSelected(id)
        val preparePdf = pdf && !isSelected(id)
        val prepareZip = zip && !isSelected(id)
        val prepareSqlite = sqlite && !isSelected(id)
        val initialAccess =
            if (prepareImage || preparePdf || prepareZip || prepareSqlite) access.copy(save = null)
            else access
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
            val demotedZip = !zip && this.item?.kind == ArtifactKind.Zip
            val demotedSqlite = !sqlite && this.item?.kind == ArtifactKind.Database
            if (fullScreenMedia && !sameFile) {
                previews.remove(id)
                if (replaced) forgetImage(this)
            } else if (demotedPdf || demotedZip || demotedSqlite) {
                previews.remove(id)
                if (demotedZip) clearZipOverlays(setOf(id))
                if (demotedSqlite) clearSqliteOverlays(setOf(id))
            } else if ((zip || sqlite) && replaced) {
                previews.remove(id)
                forgetImage(this)
                if (zip) clearZipOverlays(setOf(id))
                if (sqlite) clearSqliteOverlays(setOf(id))
            }
            copy(
                item = resolvedInfo.item,
                info = resolvedInfo,
                access = initialAccess,
                content =
                    content.takeIf {
                        !demotedPdf &&
                            !demotedZip &&
                            !demotedSqlite &&
                            ((!fullScreenMedia && !zip && !sqlite) || sameFile)
                    },
            )
        }
        val localPdf = if (pdf) localPreviewPdf(id) else null
        val readableLocalPdf =
            if (localPdf != null) {
                val readable = withContext(Dispatchers.IO) { localPdf.isFile && localPdf.canRead() }
                if (!readable) failedLocalPdfs.add(id)
                readable && canUseLocalPdf(id)
            } else false
        val localZip = if (archiveFormat != null && !prepareZip) localPreviewZip(id) else null
        val localZipContent: ArtifactContent? =
            if (localZip != null && archiveFormat != null) {
                val inspectedLocal =
                    withContext(Dispatchers.IO) {
                        val coroutineContext = currentCoroutineContext()
                        if (!localZip.isFile || !localZip.canRead()) null
                        else if (localZip.length() > MAX_ZIP_BYTES) ArtifactContent.ZipOversized
                        else
                            when (
                                val result =
                                    ZipArchiveReader.inspect(
                                        file = localZip,
                                        format = archiveFormat,
                                        checkActive = { coroutineContext.ensureActive() },
                                        archiveFilename = access.name,
                                    )
                            ) {
                                is ZipInspectResult.Ready ->
                                    ArtifactContent.LocalZip(localZip, result.index)
                                ZipInspectResult.Empty -> ArtifactContent.ZipEmpty
                                ZipInspectResult.Oversized -> ArtifactContent.ZipOversized
                                ZipInspectResult.TooManyEntries -> ArtifactContent.ZipTooManyEntries
                                ZipInspectResult.Unsafe -> ArtifactContent.ZipUnsafe
                                ZipInspectResult.Corrupt -> null
                            }
                    }
                if (inspectedLocal == null) failedLocalZips.add(id)
                inspectedLocal
            } else null
        if (localZipContent != null) return localZipContent
        val localSqlite = if (sqlite && !prepareSqlite) localPreviewSqlite(id) else null
        var demoteLocalNonSqlite = false
        val localSqliteContent: ArtifactContent? =
            if (localSqlite != null && sqlite) {
                val inspectedLocal =
                    when (val result = SqliteDatabaseReader.inspectSchema(localSqlite)) {
                        is SqliteInspectResult.Ready ->
                            ArtifactContent.LocalSqlite(localSqlite, result.index)
                        SqliteInspectResult.Empty -> ArtifactContent.SqliteEmpty
                        SqliteInspectResult.Oversized -> ArtifactContent.SqliteOversized
                        SqliteInspectResult.NotSqlite -> {
                            demoteLocalNonSqlite = true
                            ArtifactContent.Unsupported
                        }
                        SqliteInspectResult.Corrupt -> null
                    }
                if (inspectedLocal == null) failedLocalSqlites.add(id)
                inspectedLocal
            } else null
        if (localSqliteContent != null) {
            if (demoteLocalNonSqlite) {
                updatePreview(id) {
                    copy(
                        item = item?.copy(kind = ArtifactKind.File),
                        info =
                            this.info?.let {
                                it.copy(item = it.item.copy(kind = ArtifactKind.File))
                            },
                        access =
                            this.access?.let { current ->
                                current.copy(
                                    type = "application/octet-stream",
                                    save =
                                        current.save?.copy(
                                            contentType = "application/octet-stream",
                                        ),
                                )
                            },
                    )
                }
            }
            return localSqliteContent
        }
        if (image && access.isRasterImage) {
            holdPinnedContent<ArtifactImageFile>(
                id = id,
                access = access,
                initialAccess = initialAccess,
                withFile = { useFile ->
                    service.images.withFile(
                        checkNotNull(access.url),
                        access.version,
                        cachedOnly = prepareImage,
                        fallbackCacheKey = access.uploadedImageCacheKey,
                        use = useFile,
                    ) ?: Unit
                },
                buildContent = { state, file, neighboring ->
                    ArtifactContent.OriginalImage(
                        file,
                        state.content?.previewBitmap,
                        prepared = neighboring,
                    )
                },
            )
        } else if (pdf && !readableLocalPdf) {
            holdPinnedContent<ArtifactPdfFile>(
                id = id,
                access = access,
                initialAccess = initialAccess,
                withFile = { useFile ->
                    service.pdfs.withFile(
                        checkNotNull(access.url),
                        access.version,
                        cachedOnly = preparePdf,
                        use = useFile,
                    ) ?: Unit
                },
                buildContent = { _, file, neighboring ->
                    ArtifactContent.Pdf(file, prepared = neighboring)
                },
                onAttached = { previousState, file ->
                    if ((previousState.content as? ArtifactContent.Pdf)?.source !== file) {
                        val ownerThread = Thread.currentThread()
                        file.onRelease {
                            if (Thread.currentThread() === ownerThread) {
                                releasePdfContent(id, file)
                            } else {
                                scope.launch { releasePdfContent(id, file) }
                            }
                        }
                    }
                },
            )
        } else if (archiveFormat != null) {
            val knownSize = access.sizeBytes ?: resource.sizeBytes
            if (knownSize != null && knownSize > MAX_ZIP_BYTES) {
                return if (prepareZip) ArtifactContent.PreparedZip else ArtifactContent.ZipOversized
            }
            var terminalZipContent: ArtifactContent? = null
            try {
                service.zips.withFile(
                    checkNotNull(access.url),
                    access.version,
                    cachedOnly = prepareZip,
                ) { file ->
                    when (
                        val inspected =
                            withContext(Dispatchers.IO) {
                                val coroutineContext = currentCoroutineContext()
                                ZipArchiveReader.inspect(
                                    file = file.file,
                                    format = archiveFormat,
                                    checkActive = { coroutineContext.ensureActive() },
                                    archiveFilename = access.name,
                                )
                            }
                    ) {
                        is ZipInspectResult.Ready -> {
                            val neighboring = !isSelected(id)
                            var previousState: ArtifactPreviewState? = null
                            updatePreview(id) {
                                previousState = this
                                copy(
                                    access =
                                        when {
                                            this.access !== initialAccess -> this.access
                                            neighboring -> access.copy(save = null)
                                            else -> access
                                        },
                                    content =
                                        ArtifactContent.Zip(
                                            source = file,
                                            index = inspected.index,
                                            prepared = neighboring,
                                        ),
                                    problem = null,
                                )
                            }
                            if ((previousState?.content as? ArtifactContent.Zip)?.source !== file) {
                                val ownerThread = Thread.currentThread()
                                file.onRelease {
                                    if (Thread.currentThread() === ownerThread) {
                                        releaseZipContent(id, file)
                                    } else {
                                        scope.launch { releaseZipContent(id, file) }
                                    }
                                }
                            }
                            awaitCancellation()
                        }
                        ZipInspectResult.Empty -> terminalZipContent = ArtifactContent.ZipEmpty
                        ZipInspectResult.Oversized ->
                            terminalZipContent = ArtifactContent.ZipOversized
                        ZipInspectResult.TooManyEntries ->
                            terminalZipContent = ArtifactContent.ZipTooManyEntries
                        ZipInspectResult.Unsafe -> {
                            file.discardUnreadable()
                            terminalZipContent = ArtifactContent.ZipUnsafe
                        }
                        ZipInspectResult.Corrupt -> {
                            file.discardUnreadable()
                            terminalZipContent = ArtifactContent.ZipInvalid
                        }
                    }
                }
            } catch (_: ResponseLimitExceeded) {
                return if (prepareZip) ArtifactContent.PreparedZip else ArtifactContent.ZipOversized
            }
            if (prepareZip) return ArtifactContent.PreparedZip
            return terminalZipContent ?: ArtifactContent.ZipInvalid
        } else if (sqlite) {
            val knownSize = access.sizeBytes ?: resource.sizeBytes
            if (knownSize != null && knownSize > MAX_SQLITE_BYTES) {
                return if (prepareSqlite) ArtifactContent.PreparedSqlite
                else ArtifactContent.SqliteOversized
            }
            var terminalSqliteContent: ArtifactContent? = null
            var demoteNonSqlite = false
            try {
                service.zips.withFile(
                    checkNotNull(access.url),
                    access.version,
                    cachedOnly = prepareSqlite,
                ) { file ->
                    when (val inspected = SqliteDatabaseReader.inspectSchema(file.file)) {
                        is SqliteInspectResult.Ready -> {
                            val neighboring = !isSelected(id)
                            var previousState: ArtifactPreviewState? = null
                            updatePreview(id) {
                                previousState = this
                                copy(
                                    access =
                                        when {
                                            this.access !== initialAccess -> this.access
                                            neighboring -> access.copy(save = null)
                                            else -> access
                                        },
                                    content =
                                        ArtifactContent.Sqlite(
                                            source = file,
                                            index = inspected.index,
                                            prepared = neighboring,
                                        ),
                                    problem = null,
                                )
                            }
                            if (
                                (previousState?.content as? ArtifactContent.Sqlite)?.source !== file
                            ) {
                                val ownerThread = Thread.currentThread()
                                file.onRelease {
                                    if (Thread.currentThread() === ownerThread) {
                                        releaseSqliteContent(id, file)
                                    } else {
                                        scope.launch { releaseSqliteContent(id, file) }
                                    }
                                }
                            }
                            awaitCancellation()
                        }
                        SqliteInspectResult.Empty ->
                            if (!prepareSqlite) {
                                terminalSqliteContent = ArtifactContent.SqliteEmpty
                            }
                        SqliteInspectResult.Oversized ->
                            if (!prepareSqlite) {
                                terminalSqliteContent = ArtifactContent.SqliteOversized
                            }
                        SqliteInspectResult.NotSqlite -> {
                            file.discardUnreadable()
                            if (!prepareSqlite) {
                                demoteNonSqlite = true
                                terminalSqliteContent = ArtifactContent.Unsupported
                            }
                        }
                        SqliteInspectResult.Corrupt -> {
                            file.discardUnreadable()
                            if (!prepareSqlite) {
                                terminalSqliteContent = ArtifactContent.SqliteInvalid
                            }
                        }
                    }
                }
            } catch (_: ResponseLimitExceeded) {
                return if (prepareSqlite) ArtifactContent.PreparedSqlite
                else ArtifactContent.SqliteOversized
            }
            if (demoteNonSqlite) {
                updatePreview(id) {
                    copy(
                        item = item?.copy(kind = ArtifactKind.File),
                        info =
                            this.info?.let {
                                it.copy(item = it.item.copy(kind = ArtifactKind.File))
                            },
                        access =
                            this.access?.let { current ->
                                current.copy(
                                    type = "application/octet-stream",
                                    save =
                                        current.save?.copy(
                                            contentType = "application/octet-stream",
                                        ),
                                )
                            },
                    )
                }
            }
            if (terminalSqliteContent != null) return terminalSqliteContent
            if (prepareSqlite) return ArtifactContent.PreparedSqlite
            return ArtifactContent.SqliteInvalid
        }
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

    private suspend fun <F> holdPinnedContent(
        id: String,
        access: ArtifactAccess,
        initialAccess: ArtifactAccess,
        withFile: suspend (suspend (F) -> Unit) -> Unit,
        buildContent: (ArtifactPreviewState, F, Boolean) -> ArtifactContent,
        onAttached: ((ArtifactPreviewState, F) -> Unit)? = null,
    ) {
        withFile { file ->
            val neighboring = !isSelected(id)
            var previous: ArtifactPreviewState? = null
            updatePreview(id) {
                previous = this
                copy(
                    // Finishing the file read cannot restore withdrawn export access.
                    access =
                        when {
                            this.access !== initialAccess -> this.access
                            neighboring -> access.copy(save = null)
                            else -> access
                        },
                    content = buildContent(this, file, neighboring),
                    problem = null,
                )
            }
            previous?.let { onAttached?.invoke(it, file) }
            // This selected/neighbor read owns the file until it leaves the pager window.
            awaitCancellation()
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
            clearSqliteOverlays(setOf(id))
            clearZipOverlays(setOf(id))
        }
        val uploadedVisual = revoked && isUploadedVisual(id, target)
        updatePreview(id) {
            val failClosedFile = isFullScreenMedia || isZip || isSqlite
            if (revoked) {
                if (failClosedFile || uploadedVisual) forgetImage(this) else previews.remove(id)
                if (uploadedVisual) {
                    inlineImages.revoke(target.inlineRevokeSource ?: id)
                } else if (stage == ReadStage.Unverified) {
                    target.inlineRevokeSource?.let(inlineImages::revoke)
                }
            } else if (discardContent) {
                previews.remove(id)
            }
            copy(
                item = item.takeUnless { revoked && unverifiedTarget },
                info = info.takeUnless { revoked && stage == ReadStage.Unverified },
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
                        revoked && (stage != ReadStage.FileAccess || failClosedFile)
                    },
                problem =
                    if (revoked && stage == ReadStage.FileAccess && !failClosedFile)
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
            catalog.handleSessionFailure(error)
            retained.takeIf { artifactProblem(error) == ArtifactProblem.Temporary }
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
        if (unavailable) {
            clearSqliteOverlays(setOf(id))
            clearZipOverlays(setOf(id))
        }
        if (documentScopes.isNotEmpty()) {
            evictDocumentScopedPreviews(documentScopes)
        }
        activePreviews[id] = record.copy(state = next)
        previewObservers.sync(id)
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
