package ai.okou.android.artifacts

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryBoundedReadWithRemaining
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.contentReadCacheIsStale
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.markContentReadStart
import ai.okou.android.nextPaneFeedbackOrder
import ai.okou.android.state.KeyedStateStore
import android.graphics.Bitmap
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil3.memory.MemoryCache
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okio.ByteString

internal const val ArtifactCatalogSearchDebounceMillis = 250L

internal enum class ArtifactProblem {
    Denied,
    Missing,
    Temporary,
    Unavailable,
    OriginalUnavailable,
    Unsupported,
}

internal data class ArtifactPreviewState(
    val id: String,
    val item: ArtifactItem?,
    val info: ArtifactInfo? = null,
    val access: ArtifactAccess? = null,
    val content: ArtifactContent? = null,
    val problem: ArtifactProblem? = null,
    val readStartedAt: TimeMark? = null,
) {
    val linkSource: ArtifactLinkSource?
        get() = access?.linkSource ?: info?.linkSource

    val isVideo: Boolean
        get() = item?.kind?.isVideoKind == true || isExternalVideoSource(id)

    val isPdf: Boolean
        get() = item?.kind == ArtifactKind.Pdf || isChatAttachmentPdf(id)

    val isImage: Boolean
        get() =
            item?.kind == ArtifactKind.Image ||
                (id.startsWith(ExternalImagePreviewPrefix) && !isVideo)

    val isFullScreenMedia: Boolean
        get() = isImage || isVideo || isPdf

    val isHosted: Boolean
        get() = item?.kind == ArtifactKind.Presentation

    val hasReadResult: Boolean
        get() = access != null || content != null || problem != null

    val hasReadableContent: Boolean
        get() =
            content is ArtifactContent.Text ||
                content is ArtifactContent.Image ||
                content is ArtifactContent.OriginalImage ||
                content is ArtifactContent.Pdf ||
                content is ArtifactContent.WebsiteCover
}

internal enum class ArtifactSaveResult {
    Saving,
    Saved,
    Denied,
    Failed,
}

internal enum class ArtifactCatalogRead {
    Refreshing,
    SyncingStale,
    More,
}

internal enum class ArtifactCatalogFailure {
    Initial,
    Refresh,
    More,
    Denied,
    Missing,
    ChatUnavailable,
}

internal data class ConfirmedArtifactCatalog(val page: ArtifactPage, val confirmedAt: Long)

internal class ArtifactRefreshFailure(val order: Long = nextPaneFeedbackOrder())

internal class ArtifactCatalogReadRound(val startedAt: TimeMark)

internal data class ArtifactCatalogState(
    val query: ArtifactQuery = ArtifactQuery(),
    val catalog: ConfirmedArtifactCatalog? = null,
    val failedRead: ArtifactCatalogFailure? = null,
    val refreshFailure: ArtifactRefreshFailure? = null,
    val reading: ArtifactCatalogRead? = null,
    val initialReadRound: ArtifactCatalogReadRound? = null,
    val relatedChats: RelatedChatResourcesState = RelatedChatResourcesState(),
    val workflows: WorkflowResourcesState = WorkflowResourcesState(),
    val preview: ArtifactPreviewState? = null,
    val adjacentPreviews: Map<String, ArtifactPreviewState> = emptyMap(),
    val saveResult: Pair<String, ArtifactSaveResult>? = null,
) {
    fun preview(id: String): ArtifactPreviewState? =
        preview?.takeIf { it.id == id } ?: adjacentPreviews[id]

    val page: ArtifactPage?
        get() = catalog?.page

    val saving: Boolean
        get() = saveResult?.second == ArtifactSaveResult.Saving
}

/** One authorized workspace owns catalog reads, recent document content and image cache keys. */
class ArtifactCatalogModel
internal constructor(
    private val service: ArtifactService,
    private val cache: ChatCacheStore.Lease? = null,
    catalogChanges: Flow<ChatChanges> = emptyFlow(),
    private val unavailableThreads: Flow<Set<String>> = emptyFlow(),
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val snapshotClock: TimeSource = MemorySnapshotClock,
    private val onCatalogDenied: (() -> Unit)? = null,
    private val onCatalogRefreshed: (ArtifactQuery) -> Unit = {},
    sharedInlineImages: InlineArtifactImages? = null,
    sharedLinkEditors: ArtifactLinkCache? = null,
    private val sessionFailure: (Exception) -> Unit,
) : ViewModel() {
    private val mutable = MutableStateFlow(ArtifactCatalogState())
    internal val state = mutable.asStateFlow()
    private val mutableSaveResult = MutableStateFlow<Pair<String, ArtifactSaveResult>?>(null)
    internal val saveResult: StateFlow<Pair<String, ArtifactSaveResult>?> =
        mutableSaveResult.asStateFlow()
    internal var previewVisit by mutableStateOf<ArtifactPreviewVisit?>(null)
        private set

    private var sourceReturnVisit: ArtifactPreviewVisit? = null

    private var sourceReturnDocument: ArtifactDocumentReturn? = null

    internal var documentOverlay by mutableStateOf<ArtifactDocumentOverlay?>(null)
        private set

    internal var documentReturn by mutableStateOf<ArtifactDocumentReturn?>(null)
        private set

    private val revokedPreviews = mutableStateMapOf<String, ArtifactProblem>()
    private val replacedPreviewImages = mutableStateSetOf<String>()
    private val failedLocalPdfs = mutableStateSetOf<String>()

    private data class CachedCatalog(
        val catalog: ConfirmedArtifactCatalog,
        val cachedAt: TimeMark,
    )

    private var activeCatalogState = ArtifactCatalogState()
    private val catalogs = LinkedHashMap<ArtifactQuery, CachedCatalog>(8, 0.75f, true)
    private val relatedChatsCache = LinkedHashMap<String, ConfirmedRelatedChats>(8, 0.75f, true)
    private val workflowsCache =
        LinkedHashMap<String, Pair<Set<String>, ConfirmedWorkflowResources>>(8, 0.75f, true)

    private data class PreviewRecord(
        val state: ArtifactPreviewState,
        val sourceChatId: String? = null,
        val imageKey: MemoryCache.Key? = null,
        val isFittedImage: Boolean = false,
    ) {
        val effectiveChatId: String?
            get() = state.info?.sourceChatId ?: sourceChatId
    }

    private var selectedPreviewId: String? = null
    private var selectedPreviewSourceChatId: String? = null
    private val adjacentPreviewIds = linkedSetOf<String>()
    private var overlayPreviewId: String? = null
    private var overlayPreviewSourceChatId: String? = null
    private val overlayAdjacentPreviewIds = linkedSetOf<String>()
    private val activePreviews = mutableMapOf<String, PreviewRecord>()
    private val previews = LinkedHashMap<String, PreviewRecord>(3, 0.75f, true)
    private val mountedPreviews = ConcurrentHashMap<String, PreviewRecord>()
    private val ownsLinkEditors = sharedLinkEditors == null
    internal val linkEditors =
        sharedLinkEditors
            ?: ArtifactLinkCache(service.links, viewModelScope, ::handleSessionFailure)

    private data class ThumbnailKey(val url: String, val item: String?, val revision: String?)

    private data class Thumbnail(
        val originalVersion: String?,
        val key: MemoryCache.Key,
        val checkedAt: Long,
    )

    // Reference-resolution metadata only; Coil owns the actual bitmap and byte budgets.
    private val thumbnails = LruCache<ThumbnailKey, Thumbnail>(40)
    private val activeThumbnailVersions = mutableMapOf<String, MutableSet<String>>()
    internal var thumbnailRevision by mutableStateOf(0L)
        private set

    private val ownsInlineImages = sharedInlineImages == null
    internal val inlineImages =
        sharedInlineImages
            ?: InlineArtifactImages(service, viewModelScope) { error ->
                val failure = problem(error)
                if (error is ApiFailure.Unauthenticated) ArtifactProblem.Denied else failure
            }
    internal var active by mutableStateOf(false)
        private set

    private var foreground = true
    private var catalogVisible = false
    private var catalogJob: Job? = null
    private var catalogWrite: Job? = null
    private val relatedRefresh = ResourceRefresh(viewModelScope)
    private val workflowRefresh = ResourceRefresh(viewModelScope)
    private var workflowReferences: Pair<String, Set<String>>? = null
    private val previewJobs = mutableMapOf<String, Job>()
    private var previewPageJob: Job? = null
    // A picker and its write can outlive the preview that opened them.
    private var saveConfirmationId: String? = null
    private var historyUnavailableThreads: Set<String> = emptySet()
    private val catalogMissingChats = mutableSetOf<String>()
    private val evictedChatPreviews = mutableMapOf<String, MutableSet<String>>()
    private var workspaceCatalogDenied = false
    private var cleared = false
    private val catalogObservers = KeyedStateStore(::resolveCatalog)
    private val previewObservers =
        KeyedStateStore(
            snapshot = ::resolvePreview,
            onDetach = { mountedPreviews.remove(it) },
        )

    internal fun observeCatalog(query: ArtifactQuery): StateFlow<ArtifactCatalogState> =
        catalogObservers.observe(query)

    internal fun observePreview(id: String): StateFlow<ArtifactPreviewState?> =
        previewObservers.observe(id)

    override fun onCleared() {
        cleared = true
        active = false
        catalogVisible = false
        catalogJob?.cancel()
        catalogJob = null
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        previewPageJob = null
        previewVisit = null
        sourceReturnVisit = null
        sourceReturnDocument = null
        documentOverlay = null
        documentReturn = null
        selectedPreviewId = null
        selectedPreviewSourceChatId = null
        adjacentPreviewIds.clear()
        overlayPreviewId = null
        overlayPreviewSourceChatId = null
        overlayAdjacentPreviewIds.clear()
        activePreviews.clear()
        saveConfirmationId = null
        workflowReferences = null
        historyUnavailableThreads = emptySet()
        catalogMissingChats.clear()
        evictedChatPreviews.clear()
        workspaceCatalogDenied = false
        revokedPreviews.clear()
        replacedPreviewImages.clear()
        failedLocalPdfs.clear()
        catalogs.clear()
        relatedChatsCache.clear()
        workflowsCache.clear()
        previews.clear()
        mountedPreviews.clear()
        if (ownsLinkEditors) clearLinkEditors()
        thumbnails.evictAll()
        synchronized(activeThumbnailVersions) { activeThumbnailVersions.clear() }
        activeCatalogState = ArtifactCatalogState()
        mutable.value = ArtifactCatalogState()
        mutableSaveResult.value = null
        catalogObservers.clear { query -> ArtifactCatalogState(query = query) }
        previewObservers.clear { null }
    }

    init {
        viewModelScope.launch {
            catalogChanges.collect { changes ->
                if (changes.artifactThreads.isNotEmpty())
                    inlineImages.invalidate(changes.artifactThreads, discardActive = false)
                if (changes.resync) inlineImages.revalidate(excluding = changes.artifactThreads)
                val threadId = activeCatalogState.query.chatThreadId ?: return@collect
                if (
                    catalogVisible &&
                        foreground &&
                        (changes.resync || threadId in changes.artifactThreads)
                ) {
                    readCatalog()
                    activePreviews.keys.toList().forEach { readPreview(it, refresh = true) }
                }
                if (changes.resync || changes.list || threadId in changes.messageThreads) {
                    refreshRelatedChats()
                }
                if (changes.resync) refreshWorkflows()
            }
        }
        viewModelScope.launch {
            unavailableThreads.collect { unavailable ->
                val previous = historyUnavailableThreads
                historyUnavailableThreads = unavailable
                val added = unavailable - previous
                val recovered = previous - unavailable
                var reloadActiveCatalog = false
                for (threadId in recovered) {
                    if (threadId !in catalogMissingChats) {
                        evictedChatPreviews.remove(threadId)
                    }
                    if (
                        activeCatalogState.query.chatThreadId == threadId &&
                            activeCatalogState.failedRead == ArtifactCatalogFailure.ChatUnavailable
                    ) {
                        val remainingFailure =
                            if (workspaceCatalogDenied) ArtifactCatalogFailure.Denied
                            else chatFailure(threadId)
                        activeCatalogState = activeCatalogState.copy(failedRead = remainingFailure)
                        if (remainingFailure == null && catalogVisible && foreground) {
                            reloadActiveCatalog = true
                        }
                    }
                }
                if (recovered.isNotEmpty()) {
                    reconcileAfterRecovery()
                    if (reloadActiveCatalog) {
                        readCatalog()
                        refreshRelatedChats()
                        refreshWorkflows()
                    }
                }
                for (threadId in added) {
                    if (ownsInlineImages) {
                        inlineImages.invalidate(setOf(threadId), clearUploadedPreviews = true)
                    }
                    evictChatCatalog(threadId, ArtifactCatalogFailure.ChatUnavailable)
                }
            }
        }
    }

    private fun chatFailure(threadId: String?): ArtifactCatalogFailure? =
        when {
            threadId == null -> null
            threadId in historyUnavailableThreads -> ArtifactCatalogFailure.ChatUnavailable
            threadId in catalogMissingChats -> ArtifactCatalogFailure.Missing
            else -> null
        }

    private fun isPreviewBlockedByEvictedChat(id: String): Boolean =
        evictedChatPreviews.any { (threadId, ids) ->
            id in ids && chatFailure(threadId) != null
        }

    private fun isPreviewBlockedByUnavailableHistory(id: String): Boolean =
        evictedChatPreviews.any { (threadId, ids) ->
            id in ids && threadId in historyUnavailableThreads
        }

    private fun clearEvictedPreview(id: String) {
        val iterator = evictedChatPreviews.entries.iterator()
        while (iterator.hasNext()) {
            val ids = iterator.next().value
            ids.remove(id)
            if (ids.isEmpty()) iterator.remove()
        }
    }

    private val overlayPreviewVisit: ArtifactPreviewVisit?
        get() = (documentOverlay as? ArtifactDocumentOverlay.Visit)?.visit

    private fun isSelectedPreview(id: String): Boolean =
        selectedPreviewId == id || overlayPreviewId == id

    private fun isRootPreview(id: String): Boolean =
        selectedPreviewId == id || id in adjacentPreviewIds

    private fun isOverlayPreview(id: String): Boolean =
        overlayPreviewId == id || id in overlayAdjacentPreviewIds

    private fun isRetainedPreview(id: String): Boolean = isRootPreview(id) || isOverlayPreview(id)

    private fun activePreviewContextChatId(): String? =
        previewVisit?.let { it.threadId ?: it.query?.chatThreadId }
            ?: selectedPreviewSourceChatId
            ?: activeCatalogState.query.chatThreadId.takeIf { catalogVisible }

    private fun overlayPreviewContextChatId(): String? =
        overlayPreviewVisit?.let { it.threadId ?: it.query?.chatThreadId }
            ?: overlayPreviewSourceChatId

    private fun previewContextChatIdFor(id: String): String? =
        if (isOverlayPreview(id) && !isRootPreview(id)) overlayPreviewContextChatId()
        else activePreviewContextChatId()

    private fun isVisitDeniedFor(id: String): Boolean =
        when {
            isOverlayPreview(id) && !isRootPreview(id) ->
                overlayPreviewVisit?.edge == ArtifactPreviewEdge.Denied
            isRootPreview(id) && !isOverlayPreview(id) ->
                previewVisit?.edge == ArtifactPreviewEdge.Denied
            else ->
                previewVisit?.edge == ArtifactPreviewEdge.Denied &&
                    overlayPreviewVisit?.edge == ArtifactPreviewEdge.Denied
        }

    private fun clearOverlayPreviewState() {
        val overlayIds =
            linkedSetOf<String>().apply {
                overlayPreviewId?.let(::add)
                addAll(overlayAdjacentPreviewIds)
            }
        val overlayVisitIds =
            overlayPreviewVisit?.entries?.mapTo(linkedSetOf()) { it.source }.orEmpty()
        val rootVisitIds = previewVisit?.entries?.mapTo(hashSetOf()) { it.source }.orEmpty()
        overlayPreviewId = null
        overlayPreviewSourceChatId = null
        overlayAdjacentPreviewIds.clear()
        if (saveConfirmationId?.let(::isSelectedPreview) == false) {
            saveConfirmationId = null
        }
        val currentSave = mutableSaveResult.value
        var clearedSave = false
        if (
            currentSave != null &&
                currentSave.second != ArtifactSaveResult.Saving &&
                !isSelectedPreview(currentSave.first)
        ) {
            mutableSaveResult.value = null
            clearedSave = true
        }
        val syncedIds = linkedSetOf<String>()
        for (id in overlayIds) {
            if (!isRootPreview(id)) {
                previewJobs.remove(id)?.cancel()
                activePreviews.remove(id)?.let { record ->
                    retainDeactivatedPreview(id, record)
                    syncedIds += id
                }
            }
        }
        for (id in overlayIds + overlayVisitIds) {
            if (!isRootPreview(id) && id !in rootVisitIds) {
                if (revokedPreviews.remove(id) != null) {
                    syncedIds += id
                }
                replacedPreviewImages.remove(id)
                failedLocalPdfs.remove(id)
            }
        }
        if (syncedIds.isNotEmpty() || clearedSave) {
            syncedIds.forEach(previewObservers::sync)
            syncLegacyState()
        }
    }

    private fun resolveCatalog(query: ArtifactQuery): ArtifactCatalogState {
        if (cleared) return ArtifactCatalogState(query = query)
        if (activeCatalogState.query == query) return activeCatalogState
        if (workspaceCatalogDenied) {
            return ArtifactCatalogState(query = query, failedRead = ArtifactCatalogFailure.Denied)
        }
        chatFailure(query.chatThreadId)?.let { failure ->
            return ArtifactCatalogState(query = query, failedRead = failure)
        }
        val threadId = query.chatThreadId
        val related =
            threadId
                ?.let { relatedChatsCache.peekKey(it) }
                ?.let { RelatedChatResourcesState(confirmed = it) } ?: RelatedChatResourcesState()
        val workflows =
            threadId
                ?.let { workflowsCache.peekKey(it) }
                ?.let { (ids, confirmed) ->
                    WorkflowResourcesState(confirmed = confirmed, confirmedIds = ids)
                } ?: WorkflowResourcesState()
        return ArtifactCatalogState(
            query = query,
            catalog = peekFreshCatalog(query),
            relatedChats = related,
            workflows = workflows,
        )
    }

    private fun resolvePreview(id: String): ArtifactPreviewState? {
        if (cleared) return null
        val activeRecord = activePreviews[id]
        val record = activeRecord ?: mountedPreviews[id] ?: previews.peekKey(id)
        if (record != null) {
            val chatId = record.effectiveChatId
            if (chatId != null && chatId in historyUnavailableThreads) {
                val problem =
                    if (workspaceCatalogDenied || record.state.problem == ArtifactProblem.Denied) {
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
        if (workspaceCatalogDenied) {
            return ArtifactPreviewState(id, null, problem = ArtifactProblem.Denied)
        }
        if (isPreviewBlockedByEvictedChat(id)) {
            return ArtifactPreviewState(id, null, problem = ArtifactProblem.Missing)
        }
        return null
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
            if (unconfirmed && (workspaceCatalogDenied || isPreviewBlockedByEvictedChat(id))) {
                mountedPreviews.remove(id)
            } else {
                mountedPreviews[id] = releasePreviewOriginal(record)
            }
        }
    }

    private fun syncLegacyState() {
        val catalog = resolveCatalog(activeCatalogState.query)
        val preview = selectedPreviewId?.let(::resolvePreview)
        val adjacent =
            if (adjacentPreviewIds.isEmpty()) emptyMap()
            else
                buildMap {
                    for (id in adjacentPreviewIds) {
                        resolvePreview(id)?.let { put(id, it) }
                    }
                }
        mutable.value =
            catalog.copy(
                preview = preview,
                adjacentPreviews = adjacent,
                saveResult = mutableSaveResult.value,
            )
    }

    private fun syncPreview(id: String) {
        previewObservers.sync(id)
        syncLegacyState()
    }

    private fun syncAll() {
        catalogObservers.syncAll()
        previewObservers.syncAll()
        syncLegacyState()
    }

    private fun reconcileAfterRecovery() {
        val reloadIds = mutableListOf<String>()
        val selectedId = selectedPreviewId
        if (selectedId != null && selectedId !in activePreviews && selectedId !in revokedPreviews) {
            val stillBlocked =
                workspaceCatalogDenied ||
                    activePreviewContextChatId()?.let { it in historyUnavailableThreads } == true ||
                    isPreviewBlockedByEvictedChat(selectedId)
            if (!stillBlocked) {
                val canRetain = active && previewVisit?.edge != ArtifactPreviewEdge.Denied
                if (canRetain) {
                    mountedPreviews.remove(selectedId)
                    activePreviews[selectedId] =
                        PreviewRecord(
                            state = ArtifactPreviewState(selectedId, null),
                            sourceChatId = selectedPreviewSourceChatId,
                        )
                    if (foreground) reloadIds += selectedId
                } else {
                    selectedPreviewId = null
                    selectedPreviewSourceChatId = null
                }
            }
        }
        val overlayId = overlayPreviewId
        if (overlayId != null && overlayId !in activePreviews && overlayId !in revokedPreviews) {
            val stillBlocked =
                workspaceCatalogDenied ||
                    overlayPreviewContextChatId()?.let { it in historyUnavailableThreads } ==
                        true ||
                    isPreviewBlockedByEvictedChat(overlayId)
            if (!stillBlocked) {
                val canRetain = active && overlayPreviewVisit?.edge != ArtifactPreviewEdge.Denied
                if (canRetain) {
                    mountedPreviews.remove(overlayId)
                    activePreviews[overlayId] =
                        PreviewRecord(
                            state = ArtifactPreviewState(overlayId, null),
                            sourceChatId = overlayPreviewSourceChatId,
                        )
                    if (foreground) reloadIds += overlayId
                } else {
                    overlayPreviewId = null
                    overlayPreviewSourceChatId = null
                }
            }
        }
        syncAll()
        for (reloadId in reloadIds.distinct()) readPreview(reloadId, refresh = true)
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
        if (id != selectedPreviewId) adjacentPreviewIds.remove(id)
        if (id != overlayPreviewId) overlayAdjacentPreviewIds.remove(id)
        evictedChatPreviews.getOrPut(threadId) { mutableSetOf() }.add(id)
        syncPreview(id)
    }

    private fun failClosedIfUnavailable(id: String, info: ArtifactInfo): Boolean {
        val resolvedChatId = info.sourceChatId ?: return false
        if (resolvedChatId !in historyUnavailableThreads) return false
        failClosedPreview(
            id = id,
            threadId = resolvedChatId,
            state =
                activePreviews[id]?.state?.copy(info = info)
                    ?: ArtifactPreviewState(id, info.item, info = info),
        )
        return true
    }

    private fun updateCatalog(
        transform: (ArtifactCatalogState) -> ArtifactCatalogState,
    ): ArtifactCatalogState {
        val previous = activeCatalogState
        val next = transform(previous)
        activeCatalogState = next
        if (previous.query != next.query) catalogObservers.sync(previous.query)
        catalogObservers.sync(next.query)
        syncLegacyState()
        return next
    }

    private fun startCatalogReads(currentQuery: ArtifactQuery) {
        if (foreground) thumbnailRevision++
        if (currentQuery != activeCatalogState.query) {
            query(currentQuery, debounce = false)
        } else if (foreground) {
            readCatalog(append = activeCatalogState.failedRead == ArtifactCatalogFailure.More)
            refreshRelatedChats()
            refreshWorkflows()
        }
    }

    private fun startPreviewReads() {
        selectedPreviewId?.let { id ->
            if (id in activePreviews) {
                readPreview(id, refresh = true)
            } else if (
                previewVisit?.edge != ArtifactPreviewEdge.Denied &&
                    id !in revokedPreviews &&
                    activePreviewContextChatId()?.let { it in historyUnavailableThreads } != true &&
                    !isPreviewBlockedByUnavailableHistory(id)
            ) {
                mountedPreviews.remove(id)
                activePreviews[id] = initialPreviewRecord(id, null, selectedPreviewSourceChatId)
                syncPreview(id)
                readPreview(id, refresh = true)
            }
        }
        previewVisit?.let { visit ->
            visit.clearEdgeFailure()
            val index = visit.selectedIndex
            val id = visit.entries[index].source
            val current = activePreviews[id]?.state
            val ready = current?.hasReadResult == true || previewVisitProblem(id) != null
            prepareNeighbors(visit, index, ready)
        }
        overlayPreviewId
            ?.takeIf { it != selectedPreviewId }
            ?.let { id ->
                if (id in activePreviews) {
                    readPreview(id, refresh = true)
                } else if (
                    overlayPreviewVisit?.edge != ArtifactPreviewEdge.Denied &&
                        id !in revokedPreviews &&
                        overlayPreviewContextChatId()?.let { it in historyUnavailableThreads } !=
                            true &&
                        !isPreviewBlockedByUnavailableHistory(id)
                ) {
                    mountedPreviews.remove(id)
                    activePreviews[id] =
                        initialPreviewRecord(
                            id,
                            null,
                            overlayPreviewSourceChatId,
                            isOverlay = true,
                        )
                    syncPreview(id)
                    readPreview(id, refresh = true)
                }
            }
        overlayPreviewVisit?.let { visit ->
            visit.clearEdgeFailure()
            val index = visit.selectedIndex
            val id = visit.entries[index].source
            val current = activePreviews[id]?.state
            val ready = current?.hasReadResult == true || previewVisitProblem(id) != null
            prepareNeighbors(visit, index, ready)
        }
    }

    private fun isPreviewRetainedQuery(query: ArtifactQuery): Boolean =
        query == previewVisit?.query || query == sourceReturnVisit?.query

    private fun peekFreshCatalog(query: ArtifactQuery): ConfirmedArtifactCatalog? {
        val cached = catalogs.peekKey(query) ?: return null
        if (
            query.chatThreadId == null &&
                !isPreviewRetainedQuery(query) &&
                !cached.cachedAt.isFreshMemorySnapshot()
        ) {
            return null
        }
        return cached.catalog
    }

    private fun freshCatalog(query: ArtifactQuery): ConfirmedArtifactCatalog? {
        val cached = catalogs[query] ?: return null
        if (
            query.chatThreadId == null &&
                !isPreviewRetainedQuery(query) &&
                !cached.cachedAt.isFreshMemorySnapshot()
        ) {
            catalogs.remove(query)
            return null
        }
        return cached.catalog
    }

    private fun expireWorkspaceCatalogsForEntry() {
        var expiredAny = false
        val iterator = catalogs.entries.iterator()
        while (iterator.hasNext()) {
            val (query, cached) = iterator.next()
            if (
                query.chatThreadId == null &&
                    !isPreviewRetainedQuery(query) &&
                    !cached.cachedAt.isFreshMemorySnapshot()
            ) {
                iterator.remove()
                expiredAny = true
            }
        }
        val current = activeCatalogState
        if (
            current.query.chatThreadId == null &&
                !isPreviewRetainedQuery(current.query) &&
                current.catalog != null &&
                current.query !in catalogs
        ) {
            activeCatalogState =
                current.copy(catalog = null, failedRead = null, refreshFailure = null)
            expiredAny = true
        }
        if (expiredAny) {
            catalogObservers.syncAll()
            syncLegacyState()
        }
    }

    internal fun pause() {
        if (!foreground) return
        foreground = false
        cancelPreviewReads()
        stopCatalogReads()
    }

    internal fun resume() {
        if (foreground) return
        foreground = true
        if (active) {
            if (catalogVisible) startCatalogReads(activeCatalogState.query)
            startPreviewReads()
        }
    }

    private fun stopCatalogReads() {
        catalogJob?.cancel()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        updateCatalog {
            it.copy(
                reading = null,
                initialReadRound = null,
                refreshFailure = null,
                relatedChats =
                    it.relatedChats.copy(
                        checking = false,
                        syncingStale = false,
                        readStart = null,
                        refreshFailure = null,
                    ),
                workflows =
                    it.workflows.copy(
                        checking = false,
                        syncingStale = false,
                        readStart = null,
                        refreshFailure = null,
                    ),
            )
        }
    }

    internal fun setActive(
        visible: Boolean,
        currentQuery: ArtifactQuery = activeCatalogState.query,
        showCatalog: Boolean = true,
    ) {
        val nextCatalogVisible = visible && showCatalog
        if (active == visible) {
            if (visible && catalogVisible != nextCatalogVisible) {
                catalogVisible = nextCatalogVisible
                if (catalogVisible) {
                    expireWorkspaceCatalogsForEntry()
                    startCatalogReads(currentQuery)
                } else stopCatalogReads()
            }
            return
        }
        active = visible
        catalogVisible = nextCatalogVisible
        if (visible) {
            if (catalogVisible) {
                expireWorkspaceCatalogsForEntry()
                startCatalogReads(currentQuery)
            }
            if (foreground) startPreviewReads()
        } else {
            cancelPreviewReads()
            stopCatalogReads()
        }
    }

    internal fun query(next: ArtifactQuery, debounce: Boolean) {
        if (next == activeCatalogState.query) return
        catalogJob?.cancel()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        val threadId = next.chatThreadId
        val chatProblem = chatFailure(threadId)
        val unavailable = chatProblem != null
        val cachedRelated =
            threadId
                ?.takeUnless { unavailable }
                ?.let { relatedChatsCache[it] }
                ?.let { RelatedChatResourcesState(confirmed = it) } ?: RelatedChatResourcesState()
        val cachedWorkflows =
            threadId
                ?.takeUnless { unavailable }
                ?.let { workflowsCache[it] }
                ?.let { (ids, confirmed) ->
                    WorkflowResourcesState(confirmed = confirmed, confirmedIds = ids)
                } ?: WorkflowResourcesState()
        val initialFailure =
            if (workspaceCatalogDenied) ArtifactCatalogFailure.Denied else chatProblem
        updateCatalog {
            it.copy(
                query = next,
                catalog = freshCatalog(next),
                failedRead = initialFailure,
                refreshFailure = null,
                reading = null,
                initialReadRound = null,
                relatedChats = cachedRelated,
                workflows = cachedWorkflows,
            )
        }
        readCatalog(debounce = debounce)
        refreshRelatedChats()
        refreshWorkflows()
    }

    internal fun relatedWorkflowIds(threadId: String, ids: Set<String>) {
        val previous = workflowReferences
        if (previous?.first == threadId && previous.second == ids) return
        workflowReferences = threadId to ids
        workflowRefresh.cancel()
        if (ids.isEmpty()) {
            workflowsCache.remove(threadId)
            val query = ArtifactQuery(chatThreadId = threadId)
            if (activeCatalogState.query != query) catalogObservers.sync(query)
        }
        if (activeCatalogState.query.chatThreadId == threadId) {
            val cached = if (ids.isNotEmpty()) workflowsCache[threadId] else null
            updateCatalog {
                val confirmed =
                    when {
                        ids.isEmpty() -> null
                        previous?.first == threadId -> it.workflows.confirmed
                        else -> it.workflows.confirmed ?: cached?.second
                    }
                val confirmedIds =
                    when {
                        ids.isEmpty() -> null
                        previous?.first == threadId ->
                            it.workflows.confirmedIds.takeIf { prev -> prev == ids }
                        else ->
                            (it.workflows.confirmedIds ?: cached?.first)?.takeIf { prev ->
                                prev == ids
                            }
                    }
                it.copy(
                    workflows =
                        WorkflowResourcesState(
                            confirmed = confirmed,
                            confirmedIds = confirmedIds,
                        ),
                )
            }
        }
        refreshWorkflows()
    }

    internal fun loadNext() {
        val current = activeCatalogState
        if (
            current.reading != null ||
                current.failedRead != null ||
                current.page?.nextCursor == null
        )
            return
        readCatalog(append = true)
    }

    internal fun select(id: String?, item: ArtifactItem? = null, sourceChatId: String? = null) {
        if (selectedPreviewId == id) {
            if (id != null) {
                val previousSourceChatId = selectedPreviewSourceChatId
                selectedPreviewSourceChatId = sourceChatId
                val existing = activePreviews[id]
                if (existing != null) {
                    if (sourceChatId != previousSourceChatId) {
                        val effectiveChatId =
                            sourceChatId
                                ?: existing.state.info?.sourceChatId
                                ?: activePreviewContextChatId()
                        if (
                            effectiveChatId != null && effectiveChatId in historyUnavailableThreads
                        ) {
                            failClosedPreview(id, effectiveChatId, existing.state)
                        } else {
                            activePreviews[id] = existing.copy(sourceChatId = sourceChatId)
                            previews.peekKey(id)?.let { cached ->
                                previews[id] = cached.copy(sourceChatId = sourceChatId)
                            }
                        }
                    }
                } else {
                    val effectiveChatId = sourceChatId ?: activePreviewContextChatId()
                    if (effectiveChatId != null && effectiveChatId in historyUnavailableThreads) {
                        evictedChatPreviews.getOrPut(effectiveChatId) { mutableSetOf() }.add(id)
                        invalidateDocuments(setOf(id))
                        syncPreview(id)
                    } else if (
                        previewVisit?.edge != ArtifactPreviewEdge.Denied &&
                            id !in revokedPreviews &&
                            (sourceChatId != previousSourceChatId ||
                                !isPreviewBlockedByUnavailableHistory(id))
                    ) {
                        mountedPreviews.remove(id)
                        activePreviews[id] = initialPreviewRecord(id, item, sourceChatId)
                        syncPreview(id)
                        readPreview(id, refresh = true)
                    }
                }
            }
            return
        }
        clearSaveConfirmation()
        clearOverlayPreviewState()
        documentOverlay = null
        if (documentReturn?.artifactId != id) {
            documentReturn = null
        }
        val previousSelectedId = selectedPreviewId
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
            adjacentPreviewIds.clear()
        } else {
            if (previousSelectedId != null && previousSelectedId != id) {
                adjacentPreviewIds.add(previousSelectedId)
            }
            adjacentPreviewIds.remove(id)
        }
        selectedPreviewId = id
        selectedPreviewSourceChatId = if (id == null) null else sourceChatId
        if (id != null) {
            mountedPreviews.remove(id)
            activePreviews[id] =
                reused?.let { existing ->
                    if (sourceChatId != null) existing.copy(sourceChatId = sourceChatId)
                    else existing
                } ?: initialPreviewRecord(id, item, sourceChatId)
        }
        val currentSave = mutableSaveResult.value
        if (
            currentSave != null &&
                currentSave.second != ArtifactSaveResult.Saving &&
                currentSave.first != id
        ) {
            mutableSaveResult.value = null
        }
        for (deactivatedId in deactivatedIds) {
            previewObservers.sync(deactivatedId)
        }
        if (id != null) previewObservers.sync(id)
        if (previousSelectedId != null && previousSelectedId != id && retainNeighbors) {
            previewObservers.sync(previousSelectedId)
        }
        syncLegacyState()
        if (id != null) readPreview(id)
    }

    internal fun selectForVisit(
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
        if (overlayPreviewId == id) {
            val previousSourceChatId = overlayPreviewSourceChatId
            overlayPreviewSourceChatId = sourceChatId
            val existing = activePreviews[id]
            if (existing != null) {
                if (sourceChatId != previousSourceChatId) {
                    val effectiveChatId =
                        sourceChatId
                            ?: existing.state.info?.sourceChatId
                            ?: overlayPreviewContextChatId()
                    if (effectiveChatId != null && effectiveChatId in historyUnavailableThreads) {
                        failClosedPreview(id, effectiveChatId, existing.state)
                    } else if (!isRootPreview(id)) {
                        activePreviews[id] = existing.copy(sourceChatId = sourceChatId)
                        previews.peekKey(id)?.let { cached ->
                            previews[id] = cached.copy(sourceChatId = sourceChatId)
                        }
                    }
                }
            } else {
                val effectiveChatId = sourceChatId ?: overlayPreviewContextChatId()
                if (effectiveChatId != null && effectiveChatId in historyUnavailableThreads) {
                    failClosedPreview(id, effectiveChatId)
                } else if (
                    overlayPreviewVisit?.edge != ArtifactPreviewEdge.Denied &&
                        id !in revokedPreviews &&
                        (sourceChatId != previousSourceChatId ||
                            !isPreviewBlockedByUnavailableHistory(id))
                ) {
                    mountedPreviews.remove(id)
                    activePreviews[id] =
                        initialPreviewRecord(id, item, sourceChatId, isOverlay = true)
                    syncPreview(id)
                    readPreview(id, refresh = true)
                }
            }
            return
        }
        clearSaveConfirmation()
        val previousOverlayId = overlayPreviewId
        if (previousOverlayId != null && previousOverlayId != id) {
            overlayAdjacentPreviewIds.add(previousOverlayId)
        }
        overlayAdjacentPreviewIds.remove(id)
        overlayPreviewId = id
        overlayPreviewSourceChatId = sourceChatId
        val effectiveChatId = sourceChatId ?: overlayPreviewContextChatId()
        if (effectiveChatId != null && effectiveChatId in historyUnavailableThreads) {
            if (!isRootPreview(id) || activePreviews[id] == null) {
                failClosedPreview(id, effectiveChatId)
            } else {
                evictedChatPreviews.getOrPut(effectiveChatId) { mutableSetOf() }.add(id)
                invalidateDocuments(setOf(id))
                syncPreview(id)
            }
            if (previousOverlayId != null && previousOverlayId != id) {
                previewObservers.sync(previousOverlayId)
                syncLegacyState()
            }
            return
        }
        val reused = activePreviews[id]
        mountedPreviews.remove(id)
        activePreviews[id] =
            reused?.let { existing ->
                if (!isRootPreview(id) && sourceChatId != null) {
                    existing.copy(sourceChatId = sourceChatId)
                } else {
                    existing
                }
            } ?: initialPreviewRecord(id, item, sourceChatId, isOverlay = true)
        val currentSave = mutableSaveResult.value
        if (
            currentSave != null &&
                currentSave.second != ArtifactSaveResult.Saving &&
                !isSelectedPreview(currentSave.first)
        ) {
            mutableSaveResult.value = null
        }
        previewObservers.sync(id)
        if (previousOverlayId != null && previousOverlayId != id) {
            previewObservers.sync(previousOverlayId)
        }
        syncLegacyState()
        readPreview(id)
    }

    internal fun retainSourcePreview() {
        sourceReturnVisit = previewVisit
        sourceReturnDocument = documentReturn
    }

    internal fun finishSourceDetour(restore: Boolean) {
        val retained = sourceReturnVisit
        val retainedDocument = sourceReturnDocument
        sourceReturnVisit = null
        sourceReturnDocument = null
        if (restore) {
            showArtifactVisit(retained)
            documentReturn = retainedDocument
        }
    }

    internal fun showArtifactVisit(visit: ArtifactPreviewVisit?) {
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
        adjacentPreviewIds.clear()
        overlayPreviewId = null
        overlayPreviewSourceChatId = null
        overlayAdjacentPreviewIds.clear()
        revokedPreviews.clear()
        replacedPreviewImages.clear()
        failedLocalPdfs.clear()
        documentOverlay = null
        documentReturn = null
        selectedPreviewId = null
        selectedPreviewSourceChatId = null
        previewVisit = visit
        for (syncedId in syncedIds) {
            previewObservers.sync(syncedId)
        }
        syncLegacyState()
    }

    internal fun previewVisitProblem(id: String): ArtifactProblem? = revokedPreviews[id]

    internal fun canUseOpeningThumbnail(id: String): Boolean = id !in replacedPreviewImages

    internal fun canUseLocalPdf(id: String): Boolean =
        id !in failedLocalPdfs && id !in replacedPreviewImages

    internal fun fallbackFromLocalPdf(id: String) {
        if (!failedLocalPdfs.add(id)) return
        val record = activePreviews[id] ?: return
        val wasLocal = record.state.content is ArtifactContent.LocalPdf
        if (wasLocal) {
            activePreviews[id] = record.copy(state = record.state.copy(content = null))
            syncPreview(id)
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

    internal fun independentThumbnailUrl(preview: ArtifactPreviewState): String? =
        service.independentThumbnailUrl(preview.info, preview.access?.url)

    internal fun openDocumentImages(
        id: String,
        focus: String,
        initiallyExpanded: Boolean = false,
        autoPlay: Boolean = false,
    ): Boolean {
        val parent =
            selectedPreviewId?.takeIf { it == id }?.let { activePreviews[it]?.state }
                ?: return false
        val document = (parent.content as? ArtifactContent.Text)?.markdown ?: return false
        val scope = artifactDocumentImageScope(id)
        val unavailable = inlineImages.unavailableSources(scope)
        val entries = document.images.filterNot { it.second.source in unavailable }
        val start = entries.indexOfFirst { it.first == focus }
        if (start < 0) return false
        val names = inlineImages.authorizedNames(scope)
        val pages = entries.map { (_, entry) ->
            val description = entry.description.ifBlank { names[entry.source].orEmpty() }
            val item =
                if (entry.item == null && inlineImages.isKnownVideo(scope, entry.source)) {
                    ArtifactItem(entry.source, description, ArtifactKind.Video, null)
                } else entry.item
            entry.copy(description = description, item = item)
        }
        return openDocumentVisit(
            id,
            focus,
            ArtifactPreviewVisit(
                scope,
                pages,
                start,
                autoPlayInitial = autoPlay,
                scopeTitleRes = R.string.artifact_scope_document_media,
            ),
            initiallyExpanded,
        )
    }

    internal fun openDocumentVisit(
        id: String,
        focus: String,
        visit: ArtifactPreviewVisit,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        val parent =
            selectedPreviewId?.takeIf { it == id }?.let { activePreviews[it]?.state }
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

    internal fun replaceDocumentOverlayVisit(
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

    internal fun openDocumentFullCode(
        id: String,
        target: ConversationCodeTarget,
        previewOffsetPx: Int,
        initiallyExpanded: Boolean = false,
    ): Boolean {
        val parent =
            selectedPreviewId?.takeIf { it == id }?.let { activePreviews[it]?.state }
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

    internal fun closeDocumentOverlay(opened: ArtifactDocumentOverlay? = documentOverlay) {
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

    internal fun openDocumentChat(id: String, revision: ByteString, focus: String) {
        documentReturn =
            ArtifactDocumentReturn(
                artifactId = id,
                revision = revision,
                openingFocus = focus,
            )
    }

    internal fun openDocumentSourceChat(id: String) {
        documentReturn = ArtifactDocumentReturn(artifactId = id)
    }

    internal fun restoreDocumentReturn(returned: ArtifactDocumentReturn) {
        documentReturn = returned
    }

    internal fun clearDocumentSourceChat(artifactId: String) {
        val current = documentReturn ?: return
        if (
            current.artifactId == artifactId &&
                current.openingFocus == null &&
                current.codeVisit == null &&
                !current.chatUnavailable
        ) {
            documentReturn = null
        }
    }

    internal fun reportDocumentChatUnavailable(): Boolean {
        val current = documentReturn ?: return false
        documentReturn = current.copy(chatUnavailable = true)
        return true
    }

    internal fun consumeDocumentChatUnavailable(artifactId: String) {
        val current = documentReturn ?: return
        if (current.chatUnavailable && current.artifactId == artifactId) {
            documentReturn =
                if (current.openingFocus != null || current.codeVisit != null)
                    current.copy(chatUnavailable = false)
                else null
        }
    }

    internal fun hasPendingDocumentReturn(artifactId: String): Boolean =
        documentReturn?.let {
            it.artifactId == artifactId && (it.openingFocus != null || it.codeVisit != null)
        } == true

    internal fun finishDocumentReturn(returning: ArtifactDocumentReturn?) {
        if (returning == null) return
        val current = documentReturn ?: return
        if (
            current.artifactId == returning.artifactId &&
                current.revision == returning.revision &&
                current.openingFocus == returning.openingFocus &&
                current.codeVisit == returning.codeVisit
        ) {
            documentReturn =
                if (current.chatUnavailable) current.copy(openingFocus = null, codeVisit = null)
                else null
        }
    }

    internal fun finishDocumentCodeReturn(visit: ConversationCodeVisit) {
        val current = documentReturn ?: return
        if (current.codeVisit == visit) {
            documentReturn = if (current.chatUnavailable) current.copy(codeVisit = null) else null
        }
    }

    internal fun reconcileDocumentState(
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
        if (sourceReturnDocument?.artifactId in ids) sourceReturnDocument = null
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
        isOverlay: Boolean = false,
    ): PreviewRecord {
        val contextChatId =
            if (isOverlay) {
                sourceChatId ?: overlayPreviewVisit?.let { it.threadId ?: it.query?.chatThreadId }
            } else {
                sourceChatId
                    ?: previewVisit?.let { it.threadId ?: it.query?.chatThreadId }
                    ?: activeCatalogState.query.chatThreadId.takeIf { catalogVisible }
            }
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

    internal fun prepareNeighbors(visit: ArtifactPreviewVisit, index: Int, ready: Boolean) {
        val isOverlay = overlayPreviewVisit === visit
        if ((previewVisit !== visit && !isOverlay) || visit.edge == ArtifactPreviewEdge.Denied) {
            return
        }
        val visitThreadId = visit.threadId ?: visit.query?.chatThreadId
        if (visitThreadId != null && visitThreadId in historyUnavailableThreads) return
        val selected = visit.entries[index].source
        val neighbors =
            listOfNotNull(visit.entries.getOrNull(index - 1), visit.entries.getOrNull(index + 1))
                .filter { it.source != selected }
        val adjacent = neighbors.map { it.source }.toSet()
        val targetAdjacent = if (isOverlay) overlayAdjacentPreviewIds else adjacentPreviewIds
        val removedIds = targetAdjacent.filter { it !in adjacent }
        for (removedId in removedIds) {
            targetAdjacent.remove(removedId)
            if (!isRetainedPreview(removedId)) {
                previewJobs.remove(removedId)?.cancel()
                activePreviews.remove(removedId)?.let { retainDeactivatedPreview(removedId, it) }
            }
        }
        previewJobs.keys
            .filter { it != selected && it !in adjacent && !isRetainedPreview(it) }
            .forEach { previewJobs.remove(it)?.cancel() }
        val addedIds = mutableListOf<String>()
        if (ready) {
            for (entry in neighbors) {
                val neighborId = entry.source
                val isNewAdjacent = targetAdjacent.add(neighborId)
                if (neighborId !in activePreviews) {
                    mountedPreviews.remove(neighborId)
                    activePreviews[neighborId] =
                        initialPreviewRecord(
                            neighborId,
                            entry.item,
                            visitThreadId,
                            isOverlay = isOverlay,
                        )
                    addedIds += neighborId
                } else if (isNewAdjacent) {
                    addedIds += neighborId
                }
            }
        }
        if (removedIds.isNotEmpty() || addedIds.isNotEmpty()) {
            for (id in removedIds) previewObservers.sync(id)
            for (id in addedIds) previewObservers.sync(id)
            syncLegacyState()
        }
        if (ready) targetAdjacent.toList().forEach { readPreview(it) }
    }

    internal fun loadPreviewEdge(visit: ArtifactPreviewVisit) {
        val query = visit.query ?: return
        val cursor = visit.nextCursor ?: return
        val visitThreadId = visit.threadId ?: query.chatThreadId
        if (visitThreadId != null && visitThreadId in historyUnavailableThreads) return
        if (!active || !foreground || previewVisit !== visit || previewPageJob?.isActive == true)
            return
        if (!visit.beginAppend()) return
        previewPageJob = viewModelScope.launch {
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
                    if (failure == ArtifactProblem.Denied || activeCatalogState.query == query)
                        failCatalog(query, append = true, failure)
                    visit.denyAccess()
                } else visit.failAppend()
            } finally {
                visit.cancelAppend()
            }
        }
    }

    private fun cancelPreviewReads() {
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        val changedIds = mutableListOf<String>()
        for ((id, record) in activePreviews) {
            val released = releasePreviewOriginal(record, keepActivePdf = isSelectedPreview(id))
            if (released !== record) {
                activePreviews[id] = released
                changedIds += id
            }
        }
        if (changedIds.isNotEmpty()) {
            changedIds.forEach(previewObservers::sync)
            syncLegacyState()
        }
    }

    internal fun retainDecodedImage(
        id: String,
        source: ArtifactContent.OriginalImage,
        bitmap: Bitmap,
        key: MemoryCache.Key?,
    ) {
        if (!isSelectedPreview(id)) return
        val record = activePreviews[id] ?: return
        val preview = record.state
        if (preview.content === source && preview.access != null) {
            val decoded =
                if (source.fallback === bitmap) preview
                else preview.copy(content = source.copy(fallback = bitmap))
            if (decoded !== preview) {
                activePreviews[id] = record.copy(state = decoded)
                syncPreview(id)
            }
            if (key != null) rememberPreview(decoded.copy(content = null), key)
        }
    }

    internal suspend fun discardUnreadableImage(id: String, file: ArtifactImageFile) {
        val preview = activePreviews[id]?.state ?: return
        if ((preview.content as? ArtifactContent.OriginalImage)?.source === file)
            file.discardUnreadable()
    }

    internal suspend fun discardUnreadablePdf(id: String, file: ArtifactPdfFile) {
        val preview = activePreviews[id]?.state ?: return
        if ((preview.content as? ArtifactContent.Pdf)?.source === file) file.discardUnreadable()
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
        if (changed) syncPreview(id)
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
                ?: previewContextChatIdFor(preview.id)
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

    internal fun retainedExternalImageId(): String? =
        (previewVisit?.initialLink ?: selectedPreviewId)?.takeIf {
            it.isInMemoryOnlyArtifactLink()
        }

    internal fun parseArtifact(value: String): MessageArtifact? = service.parseArtifact(value)

    internal fun parseArtifact(link: ConversationLink.Web): MessageArtifact? =
        service.parseArtifact(link)

    internal fun parseArtifactLink(link: ConversationLink.Web): String? =
        service.parseArtifact(link)?.previewLink

    internal fun parseArtifactKind(value: String): ArtifactKind? =
        service.parseArtifact(value)?.kind

    internal fun knownArtifactKind(value: String, threadId: String? = null): ArtifactKind? {
        activePreviews[value]?.state?.let { state ->
            (state.info?.item ?: state.item)?.kind?.let {
                return it
            }
        }
        previews.peekKey(value)?.state?.let { state ->
            (state.info?.item ?: state.item)?.kind?.let {
                return it
            }
        }
        mountedPreviews[value]?.state?.let { state ->
            (state.info?.item ?: state.item)?.kind?.let {
                return it
            }
        }
        inlineImages.knownVisualKind(value, threadId)?.let {
            return it
        }
        return parseArtifactKind(value)
    }

    internal fun cachedThumbnail(url: String, item: ArtifactItem?): Bitmap? =
        thumbnails.get(ThumbnailKey(url, item?.id, item?.catalogImageIdentity))?.let {
            service.images.cachedBitmap(it.key)
        }

    internal suspend fun thumbnail(url: String, item: ArtifactItem?): Bitmap? {
        val key = ThumbnailKey(url, item?.id, item?.catalogImageIdentity)
        val previous = thumbnails.get(key)
        val cached = cachedThumbnail(url, item)
        if (cached != null && previous?.checkedAt == thumbnailRevision) return cached
        val revision = thumbnailRevision
        val itemId = item?.id
        var confirmedOriginalVersion = previous?.originalVersion
        var trackedVersion: String? = null
        fun trackVersion(version: String?) {
            confirmedOriginalVersion = version
            if (itemId != null && version != trackedVersion) {
                synchronized(activeThumbnailVersions) {
                    trackedVersion?.let { previousVersion ->
                        activeThumbnailVersions[itemId]?.let { active ->
                            active.remove(previousVersion)
                            if (active.isEmpty()) activeThumbnailVersions.remove(itemId)
                        }
                    }
                    if (version != null) {
                        activeThumbnailVersions.getOrPut(itemId) { mutableSetOf() }.add(version)
                    }
                }
                trackedVersion = version
            }
        }
        return try {
            val confirmed = retryArtifactOperation {
                service.thumbnail(url, item = item, onOriginalVersion = ::trackVersion)
            }
            if (revision != thumbnailRevision) return null
            if (confirmed?.image?.memoryKey != null) {
                thumbnails.put(
                    key,
                    Thumbnail(
                        confirmed.originalVersion,
                        confirmed.image.memoryKey,
                        revision,
                    ),
                )
            } else thumbnails.remove(key)
            confirmed?.image?.bitmap
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (revision != thumbnailRevision) return null
            // A thumbnail read can fail after its replacement original has been confirmed.
            if (
                artifactProblem(error) == ArtifactProblem.Temporary &&
                    confirmedOriginalVersion == previous?.originalVersion
            )
                return cachedThumbnail(url, item)
            if (thumbnails.get(key) === previous) thumbnails.remove(key)
            null
        } finally {
            val recorded = trackedVersion
            if (itemId != null && recorded != null) {
                synchronized(activeThumbnailVersions) {
                    activeThumbnailVersions[itemId]?.let { active ->
                        active.remove(recorded)
                        if (active.isEmpty()) activeThumbnailVersions.remove(itemId)
                    }
                }
            }
        }
    }

    private fun forgetImage(previous: ArtifactPreviewState) {
        previews.remove(previous.id)
        mountedPreviews.remove(previous.id)
        previous.access?.version?.let { version ->
            inlineImages.forgetVersion(version)
        }
        for (key in thumbnails.snapshot().keys.filter { it.item == previous.id }) {
            thumbnails.remove(key)
        }
        thumbnailRevision++
        replacedPreviewImages.add(previous.id)
    }

    internal fun expectSaveConfirmation(id: String) {
        saveConfirmationId = id.takeIf(::isSelectedPreview)
    }

    internal fun clearSaveConfirmation() {
        saveConfirmationId = null
        mutableSaveResult.value
            ?.takeIf { it.second == ArtifactSaveResult.Saved }
            ?.let(::dismissSaveSuccess)
    }

    internal fun save(id: String, destination: () -> OutputStream) {
        if (mutableSaveResult.value?.second == ArtifactSaveResult.Saving) return
        val cached = activePreviews[id]?.state?.access?.save
        mutableSaveResult.value = id to ArtifactSaveResult.Saving
        syncLegacyState()
        viewModelScope.launch {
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
                    handleSessionFailure(error)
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
                    it == ArtifactSaveResult.Saved && (!confirm || !isSelectedPreview(id))
                }
                mutableSaveResult.value = feedback?.let { id to it }
                syncLegacyState()
            }
        }
    }

    internal fun dismissSaveSuccess(receipt: Pair<String, ArtifactSaveResult>) {
        if (mutableSaveResult.value === receipt) {
            mutableSaveResult.value = null
            syncLegacyState()
        }
    }

    internal suspend fun prepareOriginalShare(
        id: String,
        original: ArtifactSave,
        destination: () -> OutputStream,
    ): ArtifactSaveResult {
        fun isCurrent() =
            isSelectedPreview(id) && activePreviews[id]?.state?.access?.save == original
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
            handleSessionFailure(error)
            if (error.artifactHttpStatus?.let { it in 401..404 } == true) {
                withdrawExport(id)
                ArtifactSaveResult.Denied
            } else if (isCurrent()) ArtifactSaveResult.Failed else ArtifactSaveResult.Denied
        }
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
        syncPreview(id)
    }

    private fun revokeChatImage(id: String, problem: ArtifactProblem) {
        val candidate =
            activePreviews[id]?.state ?: previews.peekKey(id)?.state ?: mountedPreviews[id]?.state
        if (candidate != null) forgetImage(candidate) else previews.remove(id)
        inlineImages.revoke(inlineImageRevokeSource(id) ?: id)
        if (
            previewVisit?.entries?.any { it.source == id } == true ||
                overlayPreviewVisit?.entries?.any { it.source == id } == true
        ) {
            revokedPreviews[id] = problem
        }
    }

    private fun isUploadedVisual(id: String): Boolean =
        isChatAttachmentVisual(id) ||
            (service.parseArtifact(id) as? MessageArtifact.AuthenticatedFile)?.let { file ->
                val kind = knownArtifactKind(id) ?: file.kind
                kind == ArtifactKind.Image || kind.isVideoKind
            } == true

    private fun refreshRelatedChats() {
        val threadId = activeCatalogState.query.chatThreadId ?: return
        if (!catalogVisible || !foreground || threadId in historyUnavailableThreads) return
        relatedRefresh.request {
            val startedAt = wallMillis()
            val previous = activeCatalogState.relatedChats
            val base = previous.confirmed ?: restoreRelatedChats(threadId)
            currentCoroutineContext().ensureActive()
            val confirmedAt = base?.oldestConfirmation
            val state =
                RelatedChatResourcesState(
                    confirmed = base,
                    checking = true,
                    syncingStale =
                        confirmedAt != null && contentReadCacheIsStale(confirmedAt, startedAt),
                    readStart = markContentReadStart(MemorySnapshotClock),
                    refreshFailure = previous.refreshFailure,
                )
            updateCatalog { it.copy(relatedChats = state) }
            try {
                val (createdResult, communicatingResult) =
                    coroutineScope {
                        val created = async { readRelatedChats(threadId, communicating = false) }
                        val communicating = async {
                            readRelatedChats(threadId, communicating = true)
                        }
                        created.await() to communicating.await()
                    }
                val updated =
                    ConfirmedRelatedChats(
                            createdResult.getOrNull() ?: base?.created,
                            communicatingResult.getOrNull() ?: base?.communicating,
                        )
                        .takeIf { it.oldestConfirmation != null }
                currentCoroutineContext().ensureActive()
                if (updated != null) {
                    relatedChatsCache.remember(threadId, updated, 8) {
                        catalogObservers.isMounted(ArtifactQuery(chatThreadId = it))
                    }
                    if (updated != base) {
                        cache?.let { lease ->
                            storeCatalog { lease.saveRelatedResources(threadId, updated) }
                        }
                    }
                }
                val failed = createdResult.isFailure || communicatingResult.isFailure
                val refreshFailure =
                    if (failed && updated != null) ArtifactRefreshFailure() else null
                updateCatalog {
                    it.copy(
                        relatedChats =
                            RelatedChatResourcesState(
                                confirmed = updated,
                                failure =
                                    RelatedChatReadFailure.Temporary.takeIf {
                                        failed && updated == null
                                    },
                                refreshFailure = refreshFailure,
                            ),
                    )
                }
            } catch (_: RelatedChatAccessLost) {
                currentCoroutineContext().ensureActive()
                relatedRefresh.discardPending()
                relatedChatsCache.remove(threadId)
                cache?.let { lease -> storeCatalog { lease.saveRelatedResources(threadId, null) } }
                updateCatalog {
                    it.copy(
                        relatedChats =
                            RelatedChatResourcesState(failure = RelatedChatReadFailure.AccessLost),
                    )
                }
            }
        }
    }

    private suspend fun readRelatedChats(
        threadId: String,
        communicating: Boolean,
    ): Result<ConfirmedRelatedChatRead> =
        try {
            val rows = retryArtifactOperation { service.relatedChats(threadId, communicating) }
            Result.success(ConfirmedRelatedChatRead(rows, wallMillis()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            when (problem(error)) {
                ArtifactProblem.Denied,
                ArtifactProblem.Missing -> throw RelatedChatAccessLost()
                else -> Unit
            }
            Result.failure(error)
        }

    private class RelatedChatAccessLost : Exception()

    private suspend fun restoreRelatedChats(threadId: String): ConfirmedRelatedChats? =
        try {
            catalogWrite?.join()
            cache?.loadRelatedResources(threadId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w("ArtifactCatalog", "Could not read related chat resources")
            null
        }

    private fun refreshWorkflows() {
        val (threadId, ids) = workflowReferences ?: return
        val current = activeCatalogState
        if (
            !catalogVisible ||
                !foreground ||
                ids.isEmpty() ||
                threadId != current.query.chatThreadId ||
                threadId in historyUnavailableThreads ||
                current.failedRead == ArtifactCatalogFailure.ChatUnavailable
        )
            return
        workflowRefresh.request { readWorkflows(threadId, ids) }
    }

    private suspend fun readWorkflows(threadId: String, ids: Set<String>) {
        val startedAt = wallMillis()
        val previous = activeCatalogState.workflows
        val baseline = previous.confirmed ?: restoreWorkflows(threadId)
        currentCoroutineContext().ensureActive()
        val state =
            WorkflowResourcesState(
                confirmed = baseline,
                checking = true,
                syncingStale =
                    baseline != null && contentReadCacheIsStale(baseline.confirmedAt, startedAt),
                readStart = markContentReadStart(MemorySnapshotClock),
                confirmedIds = previous.confirmedIds.takeIf { it == ids },
                refreshFailure = previous.refreshFailure,
            )
        updateCatalog { it.copy(workflows = state) }
        val result =
            try {
                val items = retryArtifactOperation { service.relatedWorkflows(ids) }
                WorkflowResourcesState(
                    ConfirmedWorkflowResources(items, wallMillis()),
                    confirmedIds = ids,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val status = (error as? ApiFailure.Http)?.status
                handleSessionFailure(error)
                if (status == 403)
                    WorkflowResourcesState(
                        ConfirmedWorkflowResources(emptyList(), wallMillis()),
                        confirmedIds = ids,
                    )
                else
                    WorkflowResourcesState(
                        confirmed = baseline,
                        failed = baseline == null,
                        confirmedIds = state.confirmedIds,
                        refreshFailure = baseline?.let { ArtifactRefreshFailure() },
                    )
            }
        currentCoroutineContext().ensureActive()
        val confirmed = result.confirmed
        if (confirmed != null && result.refreshFailure == null) {
            workflowsCache.remember(threadId, ids to confirmed, 8) {
                catalogObservers.isMounted(ArtifactQuery(chatThreadId = it))
            }
            cache?.let { lease ->
                storeCatalog { lease.saveWorkflowResources(threadId, confirmed) }
            }
        }
        updateCatalog { it.copy(workflows = result) }
    }

    private suspend fun restoreWorkflows(threadId: String): ConfirmedWorkflowResources? =
        try {
            catalogWrite?.join()
            cache?.loadWorkflowResources(threadId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w("ArtifactCatalog", "Could not read workflow resources")
            null
        }

    private fun readCatalog(append: Boolean = false, debounce: Boolean = false) {
        val current = activeCatalogState
        if (!catalogVisible || !foreground) return
        val query = current.query
        val cursor = if (append) current.page?.nextCursor ?: return else null
        val threadId = query.chatThreadId
        if (threadId != null && threadId in historyUnavailableThreads) {
            val failure =
                if (workspaceCatalogDenied) ArtifactCatalogFailure.Denied
                else ArtifactCatalogFailure.ChatUnavailable
            updateCatalog { it.copy(failedRead = failure, refreshFailure = null) }
            return
        }
        catalogJob?.cancel()
        val startedAt = wallMillis()
        val initialReadRound =
            if (current.catalog == null)
                ArtifactCatalogReadRound(markContentReadStart(snapshotClock))
            else null
        updateCatalog {
            it.copy(
                failedRead = null,
                reading = catalogRead(append, threadId, current.catalog, startedAt),
                initialReadRound = initialReadRound,
            )
        }
        catalogJob = viewModelScope.launch {
            if (debounce) delay(ArtifactCatalogSearchDebounceMillis)
            var base = current.catalog
            if (base == null && threadId != null && cache != null) {
                catalogWrite?.join()
                base = restoreCatalog(threadId)
                currentCoroutineContext().ensureActive()
                if (base != null) {
                    catalogs.remember(
                        query,
                        CachedCatalog(base, snapshotClock.markNow()),
                        8,
                        retain = { isPreviewRetainedQuery(it) || catalogObservers.isMounted(it) },
                    )
                    updateCatalog {
                        it.copy(
                            catalog = base,
                            reading = catalogRead(append, threadId, base, startedAt),
                        )
                    }
                }
            }
            try {
                val targetSize = if (append) 0 else base?.page?.items?.size ?: 0
                val fresh = loadPages(query, cursor, targetSize)
                val snapshot =
                    if (append) {
                        val confirmed = checkNotNull(base)
                        confirmed.copy(
                            page =
                                ArtifactPage(
                                    (confirmed.page.items + fresh.items).distinctBy { it.id },
                                    fresh.nextCursor,
                                ),
                        )
                    } else ConfirmedArtifactCatalog(fresh, wallMillis())
                currentCoroutineContext().ensureActive()
                if (threadId != null && cache != null) {
                    val appendedTo = base.takeIf { append }
                    storeCatalog { cache.saveArtifactCatalog(threadId, snapshot, appendedTo) }
                }
                val cachedAt =
                    if (append) catalogs[query]?.cachedAt ?: snapshotClock.markNow()
                    else snapshotClock.markNow()
                catalogs.remember(
                    query,
                    CachedCatalog(snapshot, cachedAt),
                    8,
                    retain = { isPreviewRetainedQuery(it) || catalogObservers.isMounted(it) },
                )
                val recoveredPolicy =
                    workspaceCatalogDenied ||
                        (threadId != null &&
                            (catalogMissingChats.remove(threadId) ||
                                (threadId !in historyUnavailableThreads &&
                                    threadId in evictedChatPreviews)))
                workspaceCatalogDenied = false
                if (threadId != null && threadId !in historyUnavailableThreads) {
                    evictedChatPreviews.remove(threadId)
                }
                activeCatalogState =
                    activeCatalogState.copy(
                        catalog = snapshot,
                        failedRead = null,
                        refreshFailure = null,
                        reading = null,
                        initialReadRound = null,
                    )
                if (recoveredPolicy) {
                    reconcileAfterRecovery()
                } else {
                    catalogObservers.sync(query)
                    syncLegacyState()
                }
                if (!append) onCatalogRefreshed(query)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                failCatalog(query, append, problem(error))
            }
        }
    }

    private fun catalogRead(
        append: Boolean,
        threadId: String?,
        catalog: ConfirmedArtifactCatalog?,
        startedAt: Long,
    ) =
        when {
            append -> ArtifactCatalogRead.More
            threadId != null &&
                catalog != null &&
                contentReadCacheIsStale(catalog.confirmedAt, startedAt) ->
                ArtifactCatalogRead.SyncingStale
            else -> ArtifactCatalogRead.Refreshing
        }

    private fun failCatalog(query: ArtifactQuery, append: Boolean, problem: ArtifactProblem) {
        if (problem == ArtifactProblem.Denied) {
            onCatalogDenied?.invoke() ?: evictDeniedCatalogs()
            return
        }
        val removed = problem == ArtifactProblem.Missing
        if (removed) {
            query.chatThreadId?.let {
                evictChatCatalog(it, ArtifactCatalogFailure.Missing)
                return
            }
            catalogs.remove(query)
        }
        val failure =
            when {
                removed -> ArtifactCatalogFailure.Missing
                append -> ArtifactCatalogFailure.More
                activeCatalogState.catalog == null -> ArtifactCatalogFailure.Initial
                else -> ArtifactCatalogFailure.Refresh
            }
        val refreshFailure =
            if (failure == ArtifactCatalogFailure.Refresh) ArtifactRefreshFailure() else null
        updateCatalog {
            it.copy(
                catalog = it.catalog.takeUnless { removed },
                failedRead = failure,
                refreshFailure = refreshFailure,
                reading = null,
                initialReadRound = null,
            )
        }
    }

    private fun ArtifactPreviewState.isTerminalRevocation(): Boolean =
        content == null &&
            info == null &&
            (problem == ArtifactProblem.Denied ||
                (problem == ArtifactProblem.Missing && item == null))

    private fun shouldEvictPreviewForChat(record: PreviewRecord, evictedThreadId: String): Boolean {
        val chatId = record.effectiveChatId
        return chatId == null || chatId == evictedThreadId
    }

    private fun evictChatCatalog(
        threadId: String,
        failure: ArtifactCatalogFailure = ArtifactCatalogFailure.ChatUnavailable,
    ) {
        if (failure == ArtifactCatalogFailure.Missing) {
            catalogMissingChats.add(threadId)
        }
        catalogs.keys.removeAll { it.chatThreadId == threadId }
        relatedChatsCache.remove(threadId)
        workflowsCache.remove(threadId)

        val activeCatalogMatches = activeCatalogState.query.chatThreadId == threadId
        val evictActiveByCatalog = activeCatalogMatches && catalogVisible
        val effectiveFailure =
            if (workspaceCatalogDenied) ArtifactCatalogFailure.Denied else failure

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
                        if (id != selectedPreviewId) adjacentPreviewIds.remove(id)
                        if (id != overlayPreviewId) overlayAdjacentPreviewIds.remove(id)
                    }
                }
            }
        }
        evictFrom(activePreviews) { _, record ->
            !record.state.isTerminalRevocation() &&
                (evictActiveByCatalog || shouldEvictPreviewForChat(record, threadId))
        }
        val selectedId = selectedPreviewId
        if (
            selectedId != null &&
                selectedId !in activePreviews &&
                selectedId !in revokedPreviews &&
                (evictActiveByCatalog || activePreviewContextChatId() == threadId)
        ) {
            evictedChatPreviews.getOrPut(threadId) { mutableSetOf() }.add(selectedId)
            invalidateDocuments(setOf(selectedId))
        }
        val overlayId = overlayPreviewId
        if (
            overlayId != null &&
                overlayId !in activePreviews &&
                overlayId !in revokedPreviews &&
                (evictActiveByCatalog || overlayPreviewContextChatId() == threadId)
        ) {
            evictedChatPreviews.getOrPut(threadId) { mutableSetOf() }.add(overlayId)
            invalidateDocuments(setOf(overlayId))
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

        cache?.let {
            storeCatalog {
                it.deleteArtifactCatalog(threadId)
                it.deleteRelatedResources(threadId)
            }
        }
        if (activeCatalogMatches) {
            catalogJob?.cancel()
            relatedRefresh.cancel()
            workflowRefresh.cancel()
            activeCatalogState =
                ArtifactCatalogState(
                    query = activeCatalogState.query,
                    failedRead = effectiveFailure,
                )
        }
        val visitMatchesThread =
            previewVisit?.let { it.threadId == threadId || it.query?.chatThreadId == threadId } ==
                true
        if (evictActiveByCatalog) {
            previewJobs.values.forEach { it.cancel() }
            previewJobs.clear()
            previewPageJob?.cancel()
            for (adjacentId in adjacentPreviewIds.toList()) {
                if (!isSelectedPreview(adjacentId)) {
                    activePreviews.remove(adjacentId)?.let {
                        retainDeactivatedPreview(adjacentId, it)
                    }
                }
            }
            adjacentPreviewIds.clear()
            for (adjacentId in overlayAdjacentPreviewIds.toList()) {
                if (!isSelectedPreview(adjacentId)) {
                    activePreviews.remove(adjacentId)?.let {
                        retainDeactivatedPreview(adjacentId, it)
                    }
                }
            }
            overlayAdjacentPreviewIds.clear()
        } else {
            evictedRecords.keys.forEach { previewJobs.remove(it)?.cancel() }
            if (visitMatchesThread) previewPageJob?.cancel()
        }

        syncAll()
    }

    internal fun evictDeniedCatalogs() {
        workspaceCatalogDenied = true
        catalogJob?.cancel()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        previewVisit?.denyAccess()
        overlayPreviewVisit?.denyAccess()
        sourceReturnVisit?.denyAccess()
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        clearLinkEditors()
        catalogs.clear()
        relatedChatsCache.clear()
        workflowsCache.clear()
        for ((id, record) in activePreviews) {
            val chatId = record.effectiveChatId
            if (chatId != null && chatId in historyUnavailableThreads) {
                evictedChatPreviews.getOrPut(chatId) { mutableSetOf() }.add(id)
            }
        }
        activePreviews.clear()
        adjacentPreviewIds.clear()
        overlayPreviewId = null
        overlayPreviewSourceChatId = null
        overlayAdjacentPreviewIds.clear()
        previews.clear()
        mountedPreviews.clear()
        revokedPreviews.clear()
        thumbnails.evictAll()
        thumbnailRevision++
        inlineImages.invalidate()
        sourceReturnDocument = null
        documentOverlay = null
        documentReturn = null
        cache?.let {
            storeCatalog {
                it.deleteArtifactCatalog()
                it.deleteRelatedResources(null)
            }
        }
        activeCatalogState =
            ArtifactCatalogState(
                query = activeCatalogState.query,
                failedRead = ArtifactCatalogFailure.Denied,
            )
        syncAll()
    }

    private suspend fun restoreCatalog(threadId: String): ConfirmedArtifactCatalog? {
        return try {
            cache?.loadArtifactCatalog(threadId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w("ArtifactCatalog", "Could not read the confirmed chat artifact catalog")
            null
        }
    }

    private fun storeCatalog(write: suspend () -> Unit) {
        val previous = catalogWrite
        catalogWrite = viewModelScope.launch {
            previous?.join()
            try {
                write()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Log.w("ArtifactCatalog", "Could not update the confirmed chat artifact catalog")
            }
        }
    }

    private suspend fun loadPages(
        query: ArtifactQuery,
        cursor: String?,
        targetSize: Int,
    ): ArtifactPage {
        val items = LinkedHashMap<String, ArtifactItem>()
        val visited = mutableSetOf<String?>()
        var next = cursor
        do {
            if (!visited.add(next)) throw ApiFailure.IncompatibleResponse()
            val page = retryArtifactOperation { service.page(query, next) }
            page.items.forEach { items.putIfAbsent(it.id, it) }
            next = page.nextCursor
        } while (next != null && items.size < targetSize)
        return ArtifactPage(items.values.toList(), next)
    }

    internal suspend fun renewMediaAccess(id: String): HttpUrl? {
        if (id !in activePreviews) return null
        if (id.startsWith(ExternalImagePreviewPrefix)) return null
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
                    if (
                        previewVisit?.entries?.any { it.source == id } == true ||
                            overlayPreviewVisit?.entries?.any { it.source == id } == true
                    ) {
                        revokedPreviews[id] = errorType
                    }
                    when {
                        isUploadedVisual(id) -> revokeChatImage(id, errorType)
                        chatAttachment(id) != null -> {
                            previews.remove(id)
                            inlineImages.revoke(id)
                        }
                        else -> {
                            if (isFullScreenMedia) forgetImage(this) else previews.remove(id)
                            inlineImageRevokeSource(id)?.let(inlineImages::revoke)
                        }
                    }
                    copy(content = null, access = null, problem = errorType)
                }
            }
            null
        }
    }

    private fun readPreview(id: String, refresh: Boolean = false) {
        if (!active || !foreground || isVisitDeniedFor(id)) return
        val record = activePreviews[id] ?: return
        val before = record.state
        val selected = isSelectedPreview(id)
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
        val previewThreadId = record.effectiveChatId ?: previewContextChatIdFor(id)
        if (previewThreadId != null && previewThreadId in historyUnavailableThreads) {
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
                syncPreview(id)
            }
        }
        previewJobs.remove(id)?.cancel()
        val handoffPins = buildList {
            pdfHandoffPin?.let(::add)
            synchronized(activeThumbnailVersions) { activeThumbnailVersions[id]?.toList() }
                ?.mapNotNull(service.images::pinActiveRead)
                ?.let(::addAll)
        }
        fun releaseHandoffPins() {
            handoffPins.forEach(Closeable::close)
        }
        val startedAt =
            before.readStartedAt.takeIf { !refresh && (preparedImage != null || preparedPdf) }
                ?: markContentReadStart(MemorySnapshotClock)
        previewJobs[id] =
            viewModelScope
                .launch {
                    // Unverified URL metadata describes the URL. Only reading it establishes
                    // access.
                    val unverifiedFileUrl =
                        id.startsWith(ExternalImagePreviewPrefix) ||
                            service.parseArtifact(id) is MessageArtifact.PublishedFile
                    var detailAuthorized = false
                    var fileAccessAuthorized = false
                    try {
                        updatePreview(id) { copy(problem = null, readStartedAt = startedAt) }
                        retryArtifactOperation { remainingRetries ->
                            detailAuthorized = false
                            fileAccessAuthorized = false
                            val details = service.info(id)
                            if (failClosedIfUnavailable(id, details)) {
                                return@retryArtifactOperation
                            }
                            val site = details.resource as? ArtifactResource.Site
                            val info =
                                if (
                                    site != null &&
                                        details.item.kind == ArtifactKind.Website &&
                                        details.browserUrl == null
                                ) {
                                    // Check the message link before replacing an authorized
                                    // preview.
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
                            if (failClosedIfUnavailable(id, info)) {
                                return@retryArtifactOperation
                            }
                            detailAuthorized = !unverifiedFileUrl
                            updatePreview(id) {
                                val previousFile = this.info?.mediaFileId
                                val preservePromotedPdf =
                                    this.item?.kind == ArtifactKind.Pdf &&
                                        info.item.kind == ArtifactKind.File
                                val file =
                                    info.mediaFileId
                                        ?: (info.resource as? ArtifactResource.File)
                                            ?.fileId
                                            .takeIf { preservePromotedPdf }
                                val identified = previousFile != null && file != null
                                val sameResource =
                                    if (identified) previousFile == file
                                    else this.info?.resource == info.resource
                                if (!sameResource) {
                                    previews.remove(id)
                                    evictLinkEditor(this.linkSource)
                                    if (identified) forgetImage(this)
                                } else if (
                                    this.info?.linkSource != null &&
                                        this.info.linkSource != info.linkSource
                                ) {
                                    evictLinkEditor(this.info.linkSource)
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
                            val content =
                                when (val resource = info.resource) {
                                    is ArtifactResource.File -> {
                                        val access =
                                            info.resolvedAccess
                                                ?: service.fileAccess(resource, info.item)
                                        fileAccessAuthorized = !unverifiedFileUrl
                                        val pdf =
                                            access.isPdf &&
                                                (info.item.kind == ArtifactKind.Pdf ||
                                                    info.item.kind == ArtifactKind.File)
                                        val resolvedKind =
                                            when {
                                                pdf && info.item.kind == ArtifactKind.File ->
                                                    ArtifactKind.Pdf
                                                !pdf &&
                                                    info.item.kind == ArtifactKind.Pdf &&
                                                    access.url != null ->
                                                    fileArtifactKind(access.type, access.name)
                                                else -> info.item.kind
                                            }
                                        val image = resolvedKind == ArtifactKind.Image
                                        val fullScreenMedia =
                                            image || resolvedKind.isVideoKind || pdf
                                        val prepareImage = image && !isSelectedPreview(id)
                                        val preparePdf = pdf && !isSelectedPreview(id)
                                        val initialAccess =
                                            if (prepareImage || preparePdf) access.copy(save = null)
                                            else access
                                        val previous = activePreviews[id]?.state
                                        val sameFile = access.pointsToSameImage(previous?.access)
                                        val replaced = previous?.access?.url != null && !sameFile
                                        val displayed = previous?.content.takeIf { sameFile }
                                        val resolvedInfo =
                                            if (info.item.kind == resolvedKind) info
                                            else
                                                info.copy(
                                                    item = info.item.copy(kind = resolvedKind),
                                                )
                                        updatePreview(id) {
                                            revokedPreviews.remove(id)
                                            clearEvictedPreview(id)
                                            if (
                                                this.access?.linkSource != null &&
                                                    this.access.linkSource !=
                                                        initialAccess.linkSource
                                            ) {
                                                evictLinkEditor(this.access.linkSource)
                                            }
                                            val demotedPdf =
                                                !pdf && this.item?.kind == ArtifactKind.Pdf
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
                                                content =
                                                    content.takeIf {
                                                        !demotedPdf &&
                                                            (!fullScreenMedia || sameFile)
                                                    },
                                            )
                                        }
                                        val localPdf = if (pdf) localPreviewPdf(id) else null
                                        val readableLocalPdf =
                                            if (localPdf != null) {
                                                val readable =
                                                    withContext(Dispatchers.IO) {
                                                        localPdf.isFile && localPdf.canRead()
                                                    }
                                                if (!readable) failedLocalPdfs.add(id)
                                                readable && canUseLocalPdf(id)
                                            } else false
                                        if (image && access.isRasterImage) {
                                            service.images.withFile<Unit>(
                                                checkNotNull(access.url),
                                                access.version,
                                                cachedOnly = prepareImage,
                                                fallbackCacheKey = access.uploadedImageCacheKey,
                                            ) { file ->
                                                releaseHandoffPins()
                                                val neighboring = !isSelectedPreview(id)
                                                updatePreview(id) {
                                                    copy(
                                                        // Finishing the file read cannot restore
                                                        // withdrawn export access.
                                                        access =
                                                            when {
                                                                this.access !== initialAccess ->
                                                                    this.access
                                                                neighboring ->
                                                                    access.copy(save = null)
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
                                                // This selected/neighbor read owns the file until
                                                // it leaves the pager window.
                                                kotlinx.coroutines.awaitCancellation()
                                            }
                                        } else if (pdf && !readableLocalPdf) {
                                            service.pdfs.withFile<Unit>(
                                                checkNotNull(access.url),
                                                access.version,
                                                cachedOnly = preparePdf,
                                            ) { file ->
                                                releaseHandoffPins()
                                                val neighboring = !isSelectedPreview(id)
                                                var attachRelease = false
                                                updatePreview(id) {
                                                    attachRelease =
                                                        (content as? ArtifactContent.Pdf)
                                                            ?.source !== file
                                                    copy(
                                                        access =
                                                            when {
                                                                this.access !== initialAccess ->
                                                                    this.access
                                                                neighboring ->
                                                                    access.copy(save = null)
                                                                else -> access
                                                            },
                                                        content =
                                                            ArtifactContent.Pdf(
                                                                file,
                                                                prepared = neighboring,
                                                            ),
                                                        problem = null,
                                                    )
                                                }
                                                if (attachRelease) {
                                                    val ownerThread = Thread.currentThread()
                                                    file.onRelease {
                                                        if (
                                                            Thread.currentThread() === ownerThread
                                                        ) {
                                                            releasePdfContent(id, file)
                                                        } else {
                                                            viewModelScope.launch {
                                                                releasePdfContent(id, file)
                                                            }
                                                        }
                                                    }
                                                }
                                                kotlinx.coroutines.awaitCancellation()
                                            }
                                        }
                                        releaseHandoffPins()
                                        if (prepareImage) {
                                            ArtifactContent.PreparedImage(
                                                displayed?.previewBitmap
                                                    ?: optionalPreviewThumbnail(
                                                            service.independentThumbnailUrl(
                                                                resolvedInfo,
                                                                access.url,
                                                            ),
                                                        )
                                                        ?.bitmap,
                                            )
                                        } else if (preparePdf) {
                                            ArtifactContent.PreparedPdf
                                        } else if (readableLocalPdf) {
                                            ArtifactContent.LocalPdf
                                        } else {
                                            service.fileContent(resource, access)
                                        }
                                    }
                                    is ArtifactResource.Site ->
                                        if (info.item.kind == ArtifactKind.Website)
                                            websiteCover(info, before)
                                        else
                                            ArtifactContent.HostedPresentation(
                                                service.sitePreview(resource).url,
                                                remainingRetries,
                                            )
                                    is ArtifactResource.ResolvedHtml -> websiteCover(info, before)
                                    ArtifactResource.Unsupported -> ArtifactContent.Unsupported
                                }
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
                        val promoted =
                            if (isSelectedPreview(id)) activePreviews[id]?.state else null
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
                        val errorType = problem(error)
                        val failedPreview = activePreviews[id]?.state
                        if (
                            detailAuthorized &&
                                errorType == ArtifactProblem.Missing &&
                                failedPreview != null &&
                                failedPreview.id == id &&
                                failedPreview.isImage &&
                                independentThumbnailUrl(failedPreview) != null
                        ) {
                            updatePreview(id) {
                                previews.remove(id)
                                copy(
                                    content = content as? ArtifactContent.PreparedImage,
                                    access = null,
                                )
                            }
                            val thumbnail =
                                readThumbnailAfterMissingOriginal(id, failedPreview.access?.url)
                            if (thumbnail != null) {
                                updatePreview(id) {
                                    previews.remove(id)
                                    copy(
                                        content = ArtifactContent.Image(thumbnail),
                                        problem = ArtifactProblem.OriginalUnavailable,
                                    )
                                }
                                return@launch
                            }
                        }
                        val revoked =
                            errorType == ArtifactProblem.Denied ||
                                errorType == ArtifactProblem.Missing
                        if (revoked) {
                            evictPreviewLinkEditors(id, failedPreview)
                        }
                        if (
                            revoked &&
                                failedPreview?.isFullScreenMedia == true &&
                                !isUploadedVisual(id)
                        )
                            forgetImage(failedPreview)
                        val discardContent = revoked || errorType == ArtifactProblem.Unsupported
                        updatePreview(id) {
                            if (
                                revoked &&
                                    !isUploadedVisual(id) &&
                                    (previewVisit?.entries?.any { it.source == id } == true ||
                                        overlayPreviewVisit?.entries?.any { it.source == id } ==
                                            true)
                            )
                                revokedPreviews[id] = errorType
                            if (revoked && isUploadedVisual(id)) {
                                revokeChatImage(id, errorType)
                            } else {
                                if (discardContent) previews.remove(id)
                                if (revoked && !detailAuthorized) {
                                    inlineImageRevokeSource(id)?.let(inlineImages::revoke)
                                }
                            }
                            copy(
                                item = item.takeUnless { revoked && unverifiedFileUrl },
                                info = info.takeUnless { revoked && !detailAuthorized },
                                content =
                                    content.takeIf {
                                        !discardContent &&
                                            (hasReadableContent ||
                                                (content is ArtifactContent.LocalPdf &&
                                                    canUseLocalPdf(id)) ||
                                                content is ArtifactContent.HostedPresentation ||
                                                content is ArtifactContent.Media ||
                                                (content as? ArtifactContent.PreparedImage)
                                                    ?.bitmap != null)
                                    },
                                access =
                                    access.takeUnless {
                                        revoked && (!fileAccessAuthorized || isFullScreenMedia)
                                    },
                                problem =
                                    if (
                                        revoked &&
                                            fileAccessAuthorized &&
                                            !isImage &&
                                            !isVideo &&
                                            !isPdf
                                    )
                                        ArtifactProblem.Unavailable
                                    else errorType,
                            )
                        }
                    }
                }
                .also { it.invokeOnCompletion { releaseHandoffPins() } }
    }

    private fun inlineImageRevokeSource(id: String): String? =
        when {
            id.startsWith(ExternalImagePreviewPrefix) || chatAttachment(id) != null -> id
            else ->
                when (val artifact = service.parseArtifact(id)) {
                    is MessageArtifact.Reference,
                    is MessageArtifact.AuthenticatedFile -> artifact.canonicalLink
                    is MessageArtifact.PublishedFile -> "$ExternalImagePreviewPrefix${artifact.url}"
                    else -> null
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
            handleSessionFailure(error)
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
            handleSessionFailure(error)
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
        syncPreview(id)
    }

    private fun problem(error: Exception): ArtifactProblem {
        handleSessionFailure(error)
        return artifactProblem(error)
    }

    private fun handleSessionFailure(error: Exception) {
        if (error.isWorkspaceSessionFailure()) sessionFailure(error)
    }

    internal fun linkEditor(source: ArtifactLinkSource): ArtifactLinkEditor =
        linkEditors.editor(source)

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
        evictLinkEditor(preview.access?.linkSource)
        evictLinkEditor(preview.info?.linkSource)
    }

    private fun evictLinkEditor(source: ArtifactLinkSource?) {
        linkEditors.evict(source)
    }

    private fun clearLinkEditors() {
        linkEditors.clear()
    }
}

/** Coalesces invalidations into one follow-up for the current resource scope. */
private class ResourceRefresh(private val scope: CoroutineScope) {
    private var job: Job? = null
    private var pending = false

    fun request(read: suspend () -> Unit) {
        if (job?.isActive == true) {
            pending = true
            return
        }
        val refresh =
            scope.launch(start = CoroutineStart.LAZY) {
                do {
                    pending = false
                    read()
                } while (isActive && pending)
            }
        job = refresh
        refresh.start()
    }

    fun discardPending() {
        pending = false
    }

    fun cancel() {
        job?.cancel()
        job = null
        discardPending()
    }
}

private fun artifactProblem(error: Exception): ArtifactProblem =
    error.artifactHttpStatus?.let(::artifactHttpProblem)
        ?: when (error) {
            is ChatAttachmentAccessLost -> artifactHttpProblem(error.rejection.status)
            is ResponseLimitExceeded -> ArtifactProblem.Unsupported
            is ApiFailure.Network,
            is IOException -> ArtifactProblem.Temporary
            else -> ArtifactProblem.Unavailable
        }

internal fun artifactHttpProblem(status: Int): ArtifactProblem =
    when (status) {
        401,
        402,
        403 -> ArtifactProblem.Denied
        404,
        410 -> ArtifactProblem.Missing
        408,
        429,
        in 500..599 -> ArtifactProblem.Temporary
        else -> ArtifactProblem.Unavailable
    }

internal suspend fun <T> retryArtifactOperation(
    canRetry: () -> Boolean = { true },
    operation: suspend (remainingRetries: Int) -> T,
): T {
    var completed: Result<T>? = null
    var lastError: Exception? = null
    var attempted = false
    val failure =
        retryBoundedReadWithRemaining(
            canRead = { !attempted || canRetry() },
            retryDelay = { error, retries ->
                if (artifactProblem(error) == ArtifactProblem.Temporary) {
                    boundedRetryDelayMillis(retries, error)
                } else null
            },
        ) { remainingRetries ->
            attempted = true
            try {
                completed = Result.success(operation(remainingRetries))
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                error
            }
        }
    if (failure != null) throw failure
    return (completed ?: throw checkNotNull(lastError)).getOrThrow()
}

private fun ArtifactPreviewState.withoutSave(): ArtifactPreviewState =
    copy(access = access?.copy(save = null, previewOnly = true))

private fun <K, V> LinkedHashMap<K, V>.peekKey(key: K): V? =
    entries.firstOrNull { it.key == key }?.value

private fun <K, V> LinkedHashMap<K, V>.remember(
    key: K,
    value: V,
    capacity: Int,
    retain: (K) -> Boolean = { false },
) {
    this[key] = value
    if (size > capacity) remove(keys.firstOrNull { !retain(it) } ?: keys.first())
}
