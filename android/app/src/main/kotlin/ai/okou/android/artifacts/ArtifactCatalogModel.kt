package ai.okou.android.artifacts

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryBoundedReadWithRemaining
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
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
        get() = item?.kind == ArtifactKind.Video || isExternalVideoSource(id)

    val isPdf: Boolean
        get() = item?.kind == ArtifactKind.Pdf || isChatAttachmentPdf(id)

    val isImage: Boolean
        get() =
            item?.kind == ArtifactKind.Image ||
                (id.startsWith(ExternalImagePreviewPrefix) && !isVideo)

    val isFullScreenMedia: Boolean
        get() = isImage || isVideo || isPdf

    val isHosted: Boolean
        get() = info?.resource !is ArtifactResource.File && item?.kind == ArtifactKind.Presentation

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
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val snapshotClock: TimeSource = MemorySnapshotClock,
    private val onCatalogDenied: () -> Unit = {},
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

    internal var documentImages by mutableStateOf<ArtifactDocumentImages?>(null)
        private set

    private val revokedPreviews = mutableStateMapOf<String, ArtifactProblem>()
    private val replacedPreviewImages = mutableStateSetOf<String>()
    private val failedLocalPdfs = mutableStateSetOf<String>()

    private data class CachedCatalog(
        val catalog: ConfirmedArtifactCatalog,
        val cachedAt: TimeMark,
    )

    private val catalogs = LinkedHashMap<ArtifactQuery, CachedCatalog>(8, 0.75f, true)
    private val relatedChatsCache = LinkedHashMap<String, ConfirmedRelatedChats>(8, 0.75f, true)
    private val workflowsCache =
        LinkedHashMap<String, Pair<Set<String>, ConfirmedWorkflowResources>>(8, 0.75f, true)

    private data class RecentPreview(
        val state: ArtifactPreviewState,
        val imageKey: MemoryCache.Key?,
        val isFittedImage: Boolean = false,
    )

    private val previews = LinkedHashMap<String, RecentPreview>(3, 0.75f, true)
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
    private var selectedPreviewSourceChatId: String? = null
    private var historyUnavailableThreads: Set<String> = emptySet()
    private val unavailableChatFailures = mutableMapOf<String, ArtifactCatalogFailure>()
    private val evictedChatPreviews = mutableMapOf<String, MutableSet<String>>()
    private var workspaceCatalogDenied = false
    private var cleared = false
    private val catalogObservers =
        KeyedStateStore<ArtifactQuery, ArtifactCatalogState>(::snapshotCatalog)
    private val previewObservers = KeyedStateStore<String, ArtifactPreviewState?>(::snapshotPreview)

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
        documentImages = null
        selectedPreviewSourceChatId = null
        saveConfirmationId = null
        workflowReferences = null
        historyUnavailableThreads = emptySet()
        unavailableChatFailures.clear()
        evictedChatPreviews.clear()
        workspaceCatalogDenied = false
        revokedPreviews.clear()
        replacedPreviewImages.clear()
        catalogs.clear()
        relatedChatsCache.clear()
        workflowsCache.clear()
        previews.clear()
        if (ownsLinkEditors) clearLinkEditors()
        thumbnails.evictAll()
        synchronized(activeThumbnailVersions) { activeThumbnailVersions.clear() }
        mutable.value = ArtifactCatalogState()
        mutableSaveResult.value = null
        catalogObservers.clear { query -> ArtifactCatalogState(query = query) }
        previewObservers.clear { null }
    }

    init {
        viewModelScope.launch {
            catalogChanges.collect { changes ->
                if (changes.artifactThreads.isNotEmpty())
                    inlineImages.invalidate(changes.artifactThreads)
                if (changes.resync) inlineImages.revalidate(excluding = changes.artifactThreads)
                val threadId = mutable.value.query.chatThreadId ?: return@collect
                if (
                    catalogVisible &&
                        foreground &&
                        (changes.resync || threadId in changes.artifactThreads)
                ) {
                    readCatalog()
                    val state = mutable.value
                    state.preview?.let { readPreview(it.id, refresh = true) }
                    state.adjacentPreviews.keys.forEach { readPreview(it, refresh = true) }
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
                for (threadId in recovered) {
                    if (
                        unavailableChatFailures[threadId] == ArtifactCatalogFailure.ChatUnavailable
                    ) {
                        unavailableChatFailures.remove(threadId)
                    }
                    val recoveredPreviewIds =
                        if (threadId !in unavailableChatFailures) {
                            evictedChatPreviews.remove(threadId).orEmpty()
                        } else emptySet()
                    clearRecoveredEvictedPreviews(recoveredPreviewIds)
                    val query = ArtifactQuery(chatThreadId = threadId)
                    if (mutable.value.query == query) {
                        if (mutable.value.failedRead == ArtifactCatalogFailure.ChatUnavailable) {
                            updateActiveState { it.copy(failedRead = null) }
                            if (catalogVisible && foreground) {
                                readCatalog()
                                refreshRelatedChats()
                                refreshWorkflows()
                            }
                        }
                    } else {
                        catalogObservers.updateIfMounted(query) { current ->
                            if (current.failedRead == ArtifactCatalogFailure.ChatUnavailable) {
                                snapshotCatalog(query)
                            } else current
                        }
                    }
                }
                for (threadId in added) {
                    inlineImages.invalidate(setOf(threadId))
                    evictChatCatalog(threadId, ArtifactCatalogFailure.ChatUnavailable)
                }
            }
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

    private fun ArtifactPreviewState.isSyntheticEviction(
        expectedProblem: ArtifactProblem,
    ): Boolean =
        problem == expectedProblem &&
            item == null &&
            info == null &&
            content == null &&
            access == null

    private fun blockedChatThreadForPreview(
        id: String,
        state: ArtifactCatalogState,
    ): String? {
        activePreviewContextChatId(state)
            ?.takeIf { it in historyUnavailableThreads || it in unavailableChatFailures }
            ?.let {
                return it
            }
        return evictedChatPreviews.entries
            .firstOrNull { (threadId, ids) ->
                id in ids &&
                    (threadId in historyUnavailableThreads || threadId in unavailableChatFailures)
            }
            ?.key
    }

    private fun clearRecoveredEvictedPreviews(recoveredIds: Set<String>) {
        if (recoveredIds.isEmpty()) return
        recoverSyntheticEvictedPreviews(ArtifactProblem.Missing) { id ->
            id in recoveredIds && evictedChatPreviews.values.none { id in it }
        }
    }

    private fun recoverSyntheticEvictedPreviews(
        expectedProblem: ArtifactProblem,
        matches: (String) -> Boolean,
    ) {
        val current = mutable.value
        val activePreview =
            current.preview?.takeIf {
                it.isSyntheticEviction(expectedProblem) &&
                    it.id !in revokedPreviews &&
                    matches(it.id)
            }
        val recoveredAdjacentIds =
            current.adjacentPreviews.entries
                .filter { (id, preview) ->
                    preview.isSyntheticEviction(expectedProblem) &&
                        id !in revokedPreviews &&
                        matches(id)
                }
                .mapTo(mutableSetOf()) { it.key }

        val activeBlockedThread = activePreview?.let { blockedChatThreadForPreview(it.id, current) }
        val activeCanRetain = active && previewVisit?.edge != ArtifactPreviewEdge.Denied
        val reloadId = activePreview?.id?.takeIf { activeCanRetain && activeBlockedThread == null }

        if (activePreview != null || recoveredAdjacentIds.isNotEmpty()) {
            val skipped = buildSet {
                addAll(recoveredAdjacentIds)
                if (activePreview != null && !activeCanRetain) add(activePreview.id)
            }
            if (activePreview != null && activeBlockedThread != null) {
                evictedChatPreviews
                    .getOrPut(activeBlockedThread) { mutableSetOf() }
                    .add(activePreview.id)
            }
            val nextPreview =
                when {
                    activePreview == null -> current.preview
                    !activeCanRetain -> {
                        selectedPreviewSourceChatId = null
                        null
                    }
                    activeBlockedThread != null ->
                        ArtifactPreviewState(
                            activePreview.id,
                            null,
                            problem = ArtifactProblem.Missing,
                        )
                    else -> ArtifactPreviewState(activePreview.id, null)
                }
            updateActiveState(skipDeactivatePreviewIds = skipped) { state ->
                state.copy(
                    preview = nextPreview,
                    adjacentPreviews =
                        if (recoveredAdjacentIds.isEmpty()) state.adjacentPreviews
                        else state.adjacentPreviews.filterKeys { it !in recoveredAdjacentIds },
                )
            }
        }

        previewObservers.forEachMounted { id, mounted, publish ->
            if (
                mounted != null &&
                    mounted.isSyntheticEviction(expectedProblem) &&
                    id !in revokedPreviews &&
                    matches(id)
            ) {
                publish(snapshotPreview(id))
            }
        }

        if (reloadId != null && foreground) {
            readPreview(reloadId, refresh = true)
        }
    }

    private fun activePreviewContextChatId(
        state: ArtifactCatalogState = mutable.value,
    ): String? =
        previewVisit?.let { it.threadId ?: it.query?.chatThreadId }
            ?: selectedPreviewSourceChatId
            ?: state.query.chatThreadId.takeIf { catalogVisible }

    private fun catalogOnly(state: ArtifactCatalogState): ArtifactCatalogState =
        if (state.preview == null && state.adjacentPreviews.isEmpty() && state.saveResult == null) {
            state
        } else {
            state.copy(preview = null, adjacentPreviews = emptyMap(), saveResult = null)
        }

    private fun snapshotCatalog(query: ArtifactQuery): ArtifactCatalogState {
        if (cleared) return ArtifactCatalogState(query = query)
        val current = mutable.value
        if (current.query == query) return catalogOnly(current)
        if (workspaceCatalogDenied) {
            return ArtifactCatalogState(query = query, failedRead = ArtifactCatalogFailure.Denied)
        }
        val threadId = query.chatThreadId
        if (
            threadId != null &&
                (threadId in historyUnavailableThreads || threadId in unavailableChatFailures)
        ) {
            return ArtifactCatalogState(
                query = query,
                failedRead =
                    unavailableChatFailures[threadId] ?: ArtifactCatalogFailure.ChatUnavailable,
            )
        }
        val related =
            threadId
                ?.let { relatedChatsCache.peekKey(it) }
                ?.let {
                    RelatedChatResourcesState(confirmed = it)
                } ?: RelatedChatResourcesState()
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

    private fun snapshotPreview(id: String): ArtifactPreviewState? {
        if (cleared) return null
        mutable.value.preview(id)?.let {
            return it
        }
        revokedPreviews[id]?.let { problem ->
            return ArtifactPreviewState(id, null, problem = problem)
        }
        val cached = previews.peekKey(id)?.let(::hydratePreview)
        if (cached != null) {
            val sourceChatId = cached.info?.sourceChatId
            if (
                sourceChatId != null &&
                    (sourceChatId in historyUnavailableThreads ||
                        sourceChatId in unavailableChatFailures)
            ) {
                return ArtifactPreviewState(id, null, problem = ArtifactProblem.Missing)
            }
            return cached
        }
        if (workspaceCatalogDenied) {
            return ArtifactPreviewState(id, null, problem = ArtifactProblem.Denied)
        }
        if (evictedChatPreviews.values.any { id in it }) {
            return ArtifactPreviewState(id, null, problem = ArtifactProblem.Missing)
        }
        return null
    }

    private fun deactivatedCatalogSnapshot(state: ArtifactCatalogState): ArtifactCatalogState {
        if (workspaceCatalogDenied) {
            return ArtifactCatalogState(
                query = state.query,
                failedRead = ArtifactCatalogFailure.Denied,
            )
        }
        val threadId = state.query.chatThreadId
        if (
            threadId != null &&
                (threadId in historyUnavailableThreads || threadId in unavailableChatFailures)
        ) {
            return ArtifactCatalogState(
                query = state.query,
                failedRead =
                    unavailableChatFailures[threadId] ?: ArtifactCatalogFailure.ChatUnavailable,
            )
        }
        return ArtifactCatalogState(
            query = state.query,
            catalog = state.catalog,
            failedRead = state.failedRead,
            relatedChats =
                RelatedChatResourcesState(
                    confirmed = state.relatedChats.confirmed,
                    failure = state.relatedChats.failure,
                ),
            workflows =
                WorkflowResourcesState(
                    confirmed = state.workflows.confirmed,
                    failed = state.workflows.failed,
                    confirmedIds = state.workflows.confirmedIds,
                ),
        )
    }

    private fun releasePreviewOriginal(preview: ArtifactPreviewState): ArtifactPreviewState {
        val original = preview.content as? ArtifactContent.OriginalImage ?: return preview
        return preview.copy(content = ArtifactContent.PreparedImage(original.fallback))
    }

    private fun updateActiveState(
        skipDeactivatePreviewIds: Set<String> = emptySet(),
        transform: (ArtifactCatalogState) -> ArtifactCatalogState,
    ): ArtifactCatalogState {
        val previous = mutable.value
        val next = transform(previous)
        mutable.value = next
        if (mutableSaveResult.value !== next.saveResult) {
            mutableSaveResult.value = next.saveResult
        }
        if (previous.query != next.query) {
            catalogObservers.publish(previous.query, deactivatedCatalogSnapshot(previous))
        }
        val nextCatalog = catalogOnly(next)
        if (previous.query != next.query || nextCatalog != catalogOnly(previous)) {
            catalogObservers.publish(next.query, nextCatalog)
        }
        next.preview?.let { previewObservers.publish(it.id, it) }
        for ((id, preview) in next.adjacentPreviews) {
            previewObservers.publish(id, preview)
        }
        val activePreviewIds = buildSet {
            next.preview?.id?.let(::add)
            addAll(next.adjacentPreviews.keys)
        }
        previous.preview
            ?.takeIf { it.id !in activePreviewIds && it.id !in skipDeactivatePreviewIds }
            ?.let { deactivated ->
                previewObservers.publish(deactivated.id, releasePreviewOriginal(deactivated))
            }
        for ((id, deactivated) in previous.adjacentPreviews) {
            if (id !in activePreviewIds && id !in skipDeactivatePreviewIds) {
                previewObservers.publish(id, releasePreviewOriginal(deactivated))
            }
        }
        return next
    }

    private fun startCatalogReads(currentQuery: ArtifactQuery) {
        if (foreground) thumbnailRevision++
        if (currentQuery != mutable.value.query) {
            query(currentQuery, debounce = false)
        } else if (foreground) {
            readCatalog(append = mutable.value.failedRead == ArtifactCatalogFailure.More)
            refreshRelatedChats()
            refreshWorkflows()
        }
    }

    private fun startPreviewReads() {
        mutable.value.preview?.let { readPreview(it.id, refresh = true) }
        previewVisit?.let { visit ->
            visit.clearEdgeFailure()
            val index = visit.selectedIndex
            val id = visit.entries[index].source
            val current = mutable.value.preview?.takeIf { it.id == id }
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
        val expiredQueries = mutableListOf<ArtifactQuery>()
        val iterator = catalogs.entries.iterator()
        while (iterator.hasNext()) {
            val (query, cached) = iterator.next()
            if (
                query.chatThreadId == null &&
                    !isPreviewRetainedQuery(query) &&
                    !cached.cachedAt.isFreshMemorySnapshot()
            ) {
                iterator.remove()
                expiredQueries.add(query)
            }
        }
        val current = mutable.value
        for (expired in expiredQueries) {
            if (expired != current.query) {
                catalogObservers.updateIfMounted(expired) {
                    it.copy(catalog = null, failedRead = null, refreshFailure = null)
                }
            }
        }
        if (
            current.query.chatThreadId == null &&
                !isPreviewRetainedQuery(current.query) &&
                current.catalog != null &&
                current.query !in catalogs
        ) {
            updateActiveState {
                it.copy(catalog = null, failedRead = null, refreshFailure = null)
            }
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
            if (catalogVisible) startCatalogReads(mutable.value.query)
            startPreviewReads()
        }
    }

    private fun stopCatalogReads() {
        catalogJob?.cancel()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        updateActiveState {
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
        currentQuery: ArtifactQuery = mutable.value.query,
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
        if (next == mutable.value.query) return
        catalogJob?.cancel()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        val threadId = next.chatThreadId
        val unavailable =
            threadId != null &&
                (threadId in historyUnavailableThreads || threadId in unavailableChatFailures)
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
            when {
                workspaceCatalogDenied -> ArtifactCatalogFailure.Denied
                unavailable ->
                    unavailableChatFailures[threadId] ?: ArtifactCatalogFailure.ChatUnavailable
                else -> null
            }
        updateActiveState {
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
            if (mutable.value.query != query) {
                catalogObservers.updateIfMounted(query) {
                    it.copy(workflows = WorkflowResourcesState())
                }
            }
        }
        if (mutable.value.query.chatThreadId == threadId) {
            val cached = if (ids.isNotEmpty()) workflowsCache[threadId] else null
            updateActiveState {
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
        val current = mutable.value
        if (
            current.reading != null ||
                current.failedRead != null ||
                current.page?.nextCursor == null
        )
            return
        readCatalog(append = true)
    }

    internal fun select(id: String?, item: ArtifactItem? = null, sourceChatId: String? = null) {
        if (mutable.value.preview?.id == id) {
            if (id != null) {
                val previousSourceChatId = selectedPreviewSourceChatId
                selectedPreviewSourceChatId = sourceChatId
                val currentPreview = mutable.value.preview
                val previousUnavailable =
                    (previousSourceChatId != null &&
                        (previousSourceChatId in historyUnavailableThreads ||
                            previousSourceChatId in unavailableChatFailures)) ||
                        evictedChatPreviews.values.any { id in it }
                if (
                    sourceChatId != previousSourceChatId &&
                        previousUnavailable &&
                        currentPreview != null &&
                        currentPreview.isSyntheticEviction(ArtifactProblem.Missing)
                ) {
                    readPreview(id, refresh = true)
                }
            }
            return
        }
        clearSaveConfirmation()
        documentImages = null
        selectedPreviewSourceChatId = if (id == null) null else sourceChatId
        if (id == null || previewVisit == null) cancelPreviewReads()
        val current = mutable.value
        val initial = id?.let { current.preview(it) ?: initialPreview(it, item) }
        updateActiveState {
            it.copy(
                preview = initial,
                adjacentPreviews =
                    if (id == null || previewVisit == null) emptyMap()
                    else
                        buildMap {
                            putAll(it.adjacentPreviews)
                            it.preview
                                ?.takeIf { previous -> previous.id != id }
                                ?.let { previous ->
                                    put(previous.id, previous)
                                }
                            remove(id)
                        },
                saveResult = it.saveResult?.takeIf { result -> it.saving || result.first == id },
            )
        }
        if (id != null) readPreview(id)
    }

    internal fun retainSourcePreview() {
        sourceReturnVisit = previewVisit
    }

    internal fun finishSourceDetour(restore: Boolean) {
        val retained = sourceReturnVisit
        sourceReturnVisit = null
        if (restore) showArtifactVisit(retained)
    }

    internal fun showArtifactVisit(visit: ArtifactPreviewVisit?) {
        if (previewVisit === visit) return
        clearSaveConfirmation()
        cancelPreviewReads()
        revokedPreviews.clear()
        replacedPreviewImages.clear()
        failedLocalPdfs.clear()
        documentImages = null
        selectedPreviewSourceChatId = null
        previewVisit = visit
        updateActiveState { it.copy(preview = null, adjacentPreviews = emptyMap()) }
    }

    internal fun previewVisitProblem(id: String): ArtifactProblem? = revokedPreviews[id]

    internal fun canUseOpeningThumbnail(id: String): Boolean = id !in replacedPreviewImages

    internal fun canUseLocalPdf(id: String): Boolean =
        id !in failedLocalPdfs && id !in replacedPreviewImages

    internal fun fallbackFromLocalPdf(id: String) {
        if (!failedLocalPdfs.add(id)) return
        val wasLocal = mutable.value.preview(id)?.content is ArtifactContent.LocalPdf
        if (wasLocal) {
            mutable.update { state ->
                val current = state.preview(id) ?: return@update state
                if (current.content !is ArtifactContent.LocalPdf) return@update state
                val cleared = current.copy(content = null)
                if (state.preview?.id == id) state.copy(preview = cleared)
                else state.copy(adjacentPreviews = state.adjacentPreviews + (id to cleared))
            }
        }
        val current = mutable.value.preview(id) ?: return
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
            previewVisit
                ?.entries
                ?.firstOrNull { it.source == id && it.localFile != null }
                ?.localFile

    internal fun independentThumbnailUrl(preview: ArtifactPreviewState): String? =
        service.independentThumbnailUrl(preview.info, preview.access?.url)

    internal fun documentImageModel(visit: ArtifactPreviewVisit) =
        ArtifactCatalogModel(
                service,
                sharedInlineImages = inlineImages,
                sharedLinkEditors = linkEditors,
                sessionFailure = sessionFailure,
            )
            .apply {
                showArtifactVisit(visit)
            }

    internal fun openDocumentImages(id: String, focus: String, autoPlay: Boolean = false): Boolean {
        val parent = mutable.value.preview?.takeIf { it.id == id } ?: return false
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
        documentImages =
            ArtifactDocumentImages(
                id,
                focus,
                ArtifactPreviewVisit(scope, pages, start, autoPlayInitial = autoPlay),
            )
        return true
    }

    internal fun closeDocumentImages(opened: ArtifactDocumentImages) {
        if (documentImages === opened) documentImages = opened.copy(visit = null)
    }

    internal fun restoreDocumentImageFocus(returning: ArtifactDocumentImages?) {
        if (documentImages === returning) documentImages = null
    }

    private fun invalidateDocumentImages(ids: Set<String>) {
        if (ids.isEmpty()) return
        inlineImages.invalidate(ids.mapTo(mutableSetOf(), ::artifactDocumentImageScope))
        if (documentImages?.artifactId in ids) documentImages = null
    }

    private fun hydratePreview(recent: RecentPreview): ArtifactPreviewState {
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

    private fun initialPreview(id: String, item: ArtifactItem?): ArtifactPreviewState =
        previews[id]?.let(::hydratePreview)
            ?: run {
                val info = if (item == null) knownMessageSiteInfo(id) else null
                ArtifactPreviewState(id, item ?: info?.item, info = info)
            }

    internal fun prepareNeighbors(visit: ArtifactPreviewVisit, index: Int, ready: Boolean) {
        if (previewVisit !== visit || visit.edge == ArtifactPreviewEdge.Denied) return
        val visitThreadId = visit.threadId ?: visit.query?.chatThreadId
        if (visitThreadId != null && visitThreadId in historyUnavailableThreads) return
        val selected = visit.entries[index].source
        val neighbors =
            listOfNotNull(visit.entries.getOrNull(index - 1), visit.entries.getOrNull(index + 1))
                .filter { it.source != selected }
        val adjacent = neighbors.map { it.source }.toSet()
        val state = mutable.value
        previewJobs.keys
            .filter { it != selected && it !in adjacent }
            .forEach {
                previewJobs.remove(it)?.cancel()
            }
        val retained = state.adjacentPreviews.filterKeys { it in adjacent }
        val new =
            if (ready)
                neighbors.associate { entry ->
                    entry.source to
                        (retained[entry.source] ?: initialPreview(entry.source, entry.item))
                }
            else retained
        if (new != state.adjacentPreviews) updateActiveState { it.copy(adjacentPreviews = new) }
        if (ready) new.keys.forEach { readPreview(it) }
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
                    if (mutable.value.query == query) failCatalog(query, append = true, failure)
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
        fun release(preview: ArtifactPreviewState, keepActivePdf: Boolean): ArtifactPreviewState =
            when (val content = preview.content) {
                is ArtifactContent.OriginalImage ->
                    preview.copy(content = ArtifactContent.PreparedImage(content.fallback))
                is ArtifactContent.Pdf ->
                    if (keepActivePdf && !content.prepared) preview
                    else preview.copy(content = ArtifactContent.PreparedPdf)
                else -> preview
            }
        updateActiveState { state ->
            state.copy(
                preview = state.preview?.let { release(it, keepActivePdf = true) },
                adjacentPreviews =
                    state.adjacentPreviews.mapValues { release(it.value, keepActivePdf = false) },
            )
        }
    }

    internal fun retainDecodedImage(
        id: String,
        source: ArtifactContent.OriginalImage,
        bitmap: Bitmap,
        key: MemoryCache.Key?,
    ) {
        val preview = mutable.value.preview ?: return
        if (preview.id == id && preview.content === source && preview.access != null) {
            val decoded =
                if (source.fallback === bitmap) preview
                else preview.copy(content = source.copy(fallback = bitmap))
            if (decoded !== preview) updateActiveState { it.copy(preview = decoded) }
            if (key != null) rememberPreview(decoded.copy(content = null), key)
        }
    }

    internal suspend fun discardUnreadableImage(id: String, file: ArtifactImageFile) {
        val preview = mutable.value.preview(id) ?: return
        if ((preview.content as? ArtifactContent.OriginalImage)?.source === file)
            file.discardUnreadable()
    }

    internal suspend fun discardUnreadablePdf(id: String, file: ArtifactPdfFile) {
        val preview = mutable.value.preview(id) ?: return
        if ((preview.content as? ArtifactContent.Pdf)?.source === file) file.discardUnreadable()
    }

    private fun releasePdfContent(id: String, file: ArtifactPdfFile) {
        mutable.update { state ->
            val current = state.preview(id) ?: return@update state
            val pdf = current.content as? ArtifactContent.Pdf ?: return@update state
            if (pdf.source !== file) return@update state
            val cleared = current.copy(content = null, readStartedAt = null)
            if (state.preview?.id == id) state.copy(preview = cleared)
            else state.copy(adjacentPreviews = state.adjacentPreviews + (id to cleared))
        }
    }

    private fun rememberPreview(preview: ArtifactPreviewState, fitted: MemoryCache.Key? = null) {
        previews[preview.id] =
            when (val content = preview.content) {
                is ArtifactContent.Image ->
                    RecentPreview(preview.copy(content = null), content.memoryKey)
                is ArtifactContent.WebsiteCover ->
                    RecentPreview(
                        preview.copy(content = ArtifactContent.WebsiteCover(null)),
                        content.image?.memoryKey,
                    )
                else -> RecentPreview(preview, fitted, isFittedImage = fitted != null)
            }
        if (fitted == null) {
            val documents = previews.values.filterNot { it.isFittedImage }
            if (documents.size > 3) previews.remove(documents.first().state.id)
        }
        if (previews.size > 64) previews.remove(previews.keys.first())
    }

    internal fun retainedExternalImageId(): String? =
        (previewVisit?.initialLink ?: mutable.value.preview?.id)?.takeIf {
            it.isInMemoryOnlyArtifactLink()
        }

    internal fun parseArtifactLink(link: ConversationLink.Web): String? =
        service.parseArtifact(link)?.previewLink

    internal fun parseArtifactKind(value: String): ArtifactKind? =
        service.parseArtifact(value)?.kind

    internal fun knownArtifactKind(value: String, threadId: String? = null): ArtifactKind? {
        mutable.value.preview(value)?.info?.item?.kind?.let {
            return it
        }
        previews.peekKey(value)?.state?.info?.item?.kind?.let {
            return it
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
        saveConfirmationId = id.takeIf { mutable.value.preview?.id == id }
    }

    internal fun clearSaveConfirmation() {
        saveConfirmationId = null
        mutable.value.saveResult
            ?.takeIf { it.second == ArtifactSaveResult.Saved }
            ?.let(::dismissSaveSuccess)
    }

    internal fun save(id: String, destination: () -> OutputStream) {
        val current = mutable.value
        if (current.saving) return
        val cached = current.preview(id)?.access?.save
        updateActiveState { it.copy(saveResult = id to ArtifactSaveResult.Saving) }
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
                updateActiveState { state ->
                    val feedback = result.takeUnless {
                        it == ArtifactSaveResult.Saved && (!confirm || state.preview?.id != id)
                    }
                    state.copy(saveResult = feedback?.let { id to it })
                }
            }
        }
    }

    internal fun dismissSaveSuccess(receipt: Pair<String, ArtifactSaveResult>) {
        updateActiveState { if (it.saveResult === receipt) it.copy(saveResult = null) else it }
    }

    internal suspend fun prepareOriginalShare(
        id: String,
        original: ArtifactSave,
        destination: () -> OutputStream,
    ): ArtifactSaveResult {
        fun isCurrent() = mutable.value.preview?.takeIf { it.id == id }?.access?.save == original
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
        if (lostAccess != null) {
            evictPreviewLinkEditors(id)
            revokeChatImage(id, lostAccess)
            previewJobs.remove(id)?.cancel()
        } else previews[id]?.let { previews[id] = it.copy(state = it.state.withoutSave()) }
        val updated = updateActiveState { current ->
            val withoutExport =
                current.preview(id)?.let { preview ->
                    if (lostAccess == null) preview.withoutSave()
                    else ArtifactPreviewState(id, preview.item, problem = lostAccess)
                }
            current.copy(
                preview = if (current.preview?.id == id) withoutExport else current.preview,
                adjacentPreviews =
                    if (id in current.adjacentPreviews && withoutExport != null)
                        current.adjacentPreviews + (id to withoutExport)
                    else current.adjacentPreviews,
                saveResult =
                    if (saveDenied) id to ArtifactSaveResult.Denied else current.saveResult,
            )
        }
        if (updated.preview(id) == null) {
            previewObservers.updateIfMounted(id) { current ->
                current?.let {
                    if (lostAccess == null) it.withoutSave()
                    else ArtifactPreviewState(id, it.item, problem = lostAccess)
                }
            }
        }
    }

    private fun revokeChatImage(id: String, problem: ArtifactProblem) {
        val candidate =
            mutable.value.preview(id)
                ?: previews.peekKey(id)?.state
                ?: previewObservers.mountedValue(id)
        if (candidate != null) forgetImage(candidate) else previews.remove(id)
        inlineImages.revoke(inlineImageRevokeSource(id) ?: id)
        if (previewVisit?.entries?.any { it.source == id } == true) revokedPreviews[id] = problem
    }

    private fun isUploadedVisual(id: String): Boolean =
        isChatAttachmentVisual(id) ||
            (service.parseArtifact(id) as? MessageArtifact.AuthenticatedFile)?.let { file ->
                val kind = knownArtifactKind(id) ?: file.kind
                kind == ArtifactKind.Image || kind == ArtifactKind.Video
            } == true

    private fun refreshRelatedChats() {
        val threadId = mutable.value.query.chatThreadId ?: return
        if (!catalogVisible || !foreground || threadId in historyUnavailableThreads) return
        relatedRefresh.request {
            val startedAt = wallMillis()
            val previous = mutable.value.relatedChats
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
            updateActiveState { it.copy(relatedChats = state) }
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
                    relatedChatsCache.remember(threadId, updated, 8)
                    if (updated != base) {
                        cache?.let { lease ->
                            storeCatalog { lease.saveRelatedResources(threadId, updated) }
                        }
                    }
                }
                val failed = createdResult.isFailure || communicatingResult.isFailure
                val refreshFailure =
                    if (failed && updated != null) ArtifactRefreshFailure() else null
                updateActiveState {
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
                updateActiveState {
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
        val current = mutable.value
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
        val previous = mutable.value.workflows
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
        updateActiveState { it.copy(workflows = state) }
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
            workflowsCache.remember(threadId, ids to confirmed, 8)
            cache?.let { lease ->
                storeCatalog { lease.saveWorkflowResources(threadId, confirmed) }
            }
        }
        updateActiveState { it.copy(workflows = result) }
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
        val current = mutable.value
        if (!catalogVisible || !foreground) return
        val query = current.query
        val cursor = if (append) current.page?.nextCursor ?: return else null
        val threadId = query.chatThreadId
        if (threadId != null && threadId in historyUnavailableThreads) {
            unavailableChatFailures[threadId] = ArtifactCatalogFailure.ChatUnavailable
            updateActiveState {
                it.copy(failedRead = ArtifactCatalogFailure.ChatUnavailable, refreshFailure = null)
            }
            return
        }
        catalogJob?.cancel()
        val startedAt = wallMillis()
        val initialReadRound =
            if (current.catalog == null)
                ArtifactCatalogReadRound(markContentReadStart(snapshotClock))
            else null
        updateActiveState {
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
                        retain = ::isPreviewRetainedQuery,
                    )
                    updateActiveState {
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
                    retain = ::isPreviewRetainedQuery,
                )
                val wasWorkspaceDenied = workspaceCatalogDenied
                workspaceCatalogDenied = false
                val recoveredPreviewIds =
                    if (threadId != null) {
                        unavailableChatFailures.remove(threadId)
                        evictedChatPreviews.remove(threadId).orEmpty()
                    } else emptySet()
                updateActiveState {
                    it.copy(
                        catalog = snapshot,
                        failedRead = null,
                        refreshFailure = null,
                        reading = null,
                        initialReadRound = null,
                    )
                }
                if (wasWorkspaceDenied) {
                    val activeQuery = mutable.value.query
                    catalogObservers.forEachMounted { observedQuery, mounted, publish ->
                        if (
                            observedQuery != activeQuery &&
                                mounted.failedRead == ArtifactCatalogFailure.Denied
                        ) {
                            publish(snapshotCatalog(observedQuery))
                        }
                    }
                    recoverSyntheticEvictedPreviews(ArtifactProblem.Denied) { true }
                }
                clearRecoveredEvictedPreviews(recoveredPreviewIds)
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
            evictDeniedCatalogs()
            onCatalogDenied()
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
                mutable.value.catalog == null -> ArtifactCatalogFailure.Initial
                else -> ArtifactCatalogFailure.Refresh
            }
        val refreshFailure =
            if (failure == ArtifactCatalogFailure.Refresh) ArtifactRefreshFailure() else null
        updateActiveState {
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

    private fun shouldEvictPreviewForChat(
        preview: ArtifactPreviewState?,
        evictedThreadId: String,
        contextChatId: String?,
    ): Boolean {
        val sourceChatId = preview?.info?.sourceChatId
        if (sourceChatId != null) return sourceChatId == evictedThreadId
        return contextChatId == null || contextChatId == evictedThreadId
    }

    private fun evictChatCatalog(
        threadId: String,
        failure: ArtifactCatalogFailure = ArtifactCatalogFailure.ChatUnavailable,
    ) {
        val query = ArtifactQuery(chatThreadId = threadId)
        unavailableChatFailures[threadId] = failure
        catalogs.remove(query)
        relatedChatsCache.remove(threadId)
        workflowsCache.remove(threadId)

        val current = mutable.value
        val activeCatalogMatches = current.query == query
        val evictActiveByCatalog = activeCatalogMatches && catalogVisible
        val activeContextChatId = activePreviewContextChatId(current)
        val effectiveFailure =
            if (workspaceCatalogDenied) ArtifactCatalogFailure.Denied else failure
        val effectivePreviewProblem =
            if (workspaceCatalogDenied) ArtifactProblem.Denied else ArtifactProblem.Missing

        val evictedPreviews = mutableMapOf<String, ArtifactPreviewState>()
        val evictedLinkSources = mutableSetOf<ArtifactLinkSource>()
        fun recordEvictedLinkSources(preview: ArtifactPreviewState) {
            preview.access?.linkSource?.let(evictedLinkSources::add)
            preview.info?.linkSource?.let(evictedLinkSources::add)
        }
        val currentPreview = current.preview
        val evictActivePreview =
            currentPreview != null &&
                !currentPreview.isTerminalRevocation() &&
                (evictActiveByCatalog ||
                    shouldEvictPreviewForChat(currentPreview, threadId, activeContextChatId))
        if (evictActivePreview) {
            evictedPreviews[currentPreview.id] = currentPreview
            recordEvictedLinkSources(currentPreview)
        } else if (
            workspaceCatalogDenied &&
                currentPreview != null &&
                currentPreview.isSyntheticEviction(ArtifactProblem.Denied) &&
                (evictActiveByCatalog || activeContextChatId == threadId)
        ) {
            evictedChatPreviews.getOrPut(threadId) { mutableSetOf() }.add(currentPreview.id)
        }
        val evictedAdjacentIds = mutableSetOf<String>()
        for ((id, adjacent) in current.adjacentPreviews) {
            if (
                !adjacent.isTerminalRevocation() &&
                    (evictActiveByCatalog ||
                        shouldEvictPreviewForChat(adjacent, threadId, activeContextChatId))
            ) {
                evictedAdjacentIds.add(id)
                evictedPreviews[id] = adjacent
                recordEvictedLinkSources(adjacent)
            }
        }

        val preservedActiveIds = buildSet {
            if (currentPreview != null && !evictActivePreview) add(currentPreview.id)
            for (id in current.adjacentPreviews.keys) {
                if (id !in evictedAdjacentIds) add(id)
            }
        }

        val previewIterator = previews.entries.iterator()
        while (previewIterator.hasNext()) {
            val (id, recent) = previewIterator.next()
            if (
                id !in preservedActiveIds &&
                    shouldEvictPreviewForChat(recent.state, threadId, contextChatId = null)
            ) {
                previewIterator.remove()
                evictedPreviews.putIfAbsent(id, recent.state)
                recordEvictedLinkSources(recent.state)
            }
        }

        val mountedEvictedIds = mutableSetOf<String>()
        previewObservers.forEachMounted { id, mounted, _ ->
            if (
                mounted != null &&
                    id !in preservedActiveIds &&
                    !mounted.isTerminalRevocation() &&
                    shouldEvictPreviewForChat(mounted, threadId, contextChatId = null)
            ) {
                mountedEvictedIds.add(id)
                evictedPreviews.putIfAbsent(id, mounted)
                recordEvictedLinkSources(mounted)
            }
        }

        if (evictedPreviews.isNotEmpty()) {
            evictedChatPreviews.getOrPut(threadId) { mutableSetOf() }.addAll(evictedPreviews.keys)
        }

        evictedLinkSources.forEach(::evictLinkEditor)
        // Release image caches after iterating `previews` because `forgetImage` removes from
        // `previews`.
        evictedPreviews.values.filter { it.isFullScreenMedia }.forEach(::forgetImage)

        val invalidatedDocumentIds = buildSet {
            addAll(evictedPreviews.keys)
            addAll(mountedEvictedIds)
        }
        invalidateDocumentImages(invalidatedDocumentIds)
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
        }
        val visitMatchesThread =
            previewVisit?.let { it.threadId == threadId || it.query?.chatThreadId == threadId } ==
                true
        if (evictActiveByCatalog) {
            previewJobs.values.forEach { it.cancel() }
            previewJobs.clear()
            previewPageJob?.cancel()
        } else {
            val jobsToCancel = buildSet {
                if (evictActivePreview) add(currentPreview.id)
                addAll(evictedAdjacentIds)
                addAll(mountedEvictedIds)
            }
            jobsToCancel.forEach { previewJobs.remove(it)?.cancel() }
            if (visitMatchesThread) previewPageJob?.cancel()
        }

        val nextActivePreview =
            if (evictActivePreview) {
                ArtifactPreviewState(currentPreview.id, null, problem = effectivePreviewProblem)
            } else {
                mutable.value.preview
            }
        val nextAdjacentPreviews =
            if (evictActiveByCatalog) {
                emptyMap()
            } else if (evictedAdjacentIds.isEmpty()) {
                mutable.value.adjacentPreviews
            } else {
                mutable.value.adjacentPreviews.filterKeys { it !in evictedAdjacentIds }
            }

        if (activeCatalogMatches) {
            updateActiveState(skipDeactivatePreviewIds = evictedAdjacentIds) {
                it.copy(
                    catalog = null,
                    relatedChats = RelatedChatResourcesState(),
                    workflows = WorkflowResourcesState(),
                    adjacentPreviews = nextAdjacentPreviews,
                    preview = nextActivePreview,
                    reading = null,
                    initialReadRound = null,
                    failedRead = effectiveFailure,
                    refreshFailure = null,
                )
            }
        } else {
            catalogObservers.publish(
                query,
                ArtifactCatalogState(query = query, failedRead = effectiveFailure),
            )
            if (evictActivePreview || evictedAdjacentIds.isNotEmpty()) {
                updateActiveState(skipDeactivatePreviewIds = evictedAdjacentIds) {
                    it.copy(
                        preview = nextActivePreview,
                        adjacentPreviews = nextAdjacentPreviews,
                    )
                }
            }
        }

        for (id in mountedEvictedIds + evictedAdjacentIds) {
            if (id != nextActivePreview?.id) {
                previewObservers.publish(
                    id,
                    ArtifactPreviewState(id, null, problem = effectivePreviewProblem),
                )
            }
        }
    }

    internal fun evictDeniedCatalogs() {
        workspaceCatalogDenied = true
        catalogJob?.cancel()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        previewVisit?.denyAccess()
        sourceReturnVisit?.denyAccess()
        previewJobs.values.forEach { it.cancel() }
        previewJobs.clear()
        previewPageJob?.cancel()
        clearLinkEditors()
        catalogs.clear()
        relatedChatsCache.clear()
        workflowsCache.clear()
        previews.clear()
        revokedPreviews.clear()
        thumbnails.evictAll()
        thumbnailRevision++
        inlineImages.invalidate()
        documentImages = null
        cache?.let {
            storeCatalog {
                it.deleteArtifactCatalog()
                it.deleteRelatedResources(null)
            }
        }
        val skipped = mutable.value.adjacentPreviews.keys.toSet()
        updateActiveState(skipDeactivatePreviewIds = skipped) {
            it.copy(
                catalog = null,
                relatedChats = RelatedChatResourcesState(),
                workflows = WorkflowResourcesState(),
                adjacentPreviews = emptyMap(),
                preview =
                    it.preview?.let { preview ->
                        ArtifactPreviewState(preview.id, null, problem = ArtifactProblem.Denied)
                    },
                failedRead = ArtifactCatalogFailure.Denied,
                refreshFailure = null,
                reading = null,
                initialReadRound = null,
            )
        }
        val activeQuery = mutable.value.query
        catalogObservers.forEachMounted { query, _, publish ->
            if (query != activeQuery) {
                publish(
                    ArtifactCatalogState(
                        query = query,
                        failedRead = ArtifactCatalogFailure.Denied,
                    ),
                )
            }
        }
        val activePreviewId = mutable.value.preview?.id
        previewObservers.forEachMounted { id, _, publish ->
            if (id != activePreviewId) {
                publish(ArtifactPreviewState(id, null, problem = ArtifactProblem.Denied))
            }
        }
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
        mutable.value.preview(id) ?: return null
        if (id.startsWith(ExternalImagePreviewPrefix)) return null
        return try {
            val details = service.info(id)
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
                    if (previewVisit?.entries?.any { it.source == id } == true) {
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
        if (!active || !foreground || previewVisit?.edge == ArtifactPreviewEdge.Denied) return
        val before = mutable.value.preview(id) ?: return
        val selected = mutable.value.preview?.id == id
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
        val previewThreadId = before.info?.sourceChatId ?: activePreviewContextChatId()
        if (previewThreadId != null && previewThreadId in historyUnavailableThreads) {
            evictPreviewLinkEditors(id, before)
            evictedChatPreviews.getOrPut(previewThreadId) { mutableSetOf() }.add(id)
            val missing = ArtifactPreviewState(id, null, problem = ArtifactProblem.Missing)
            updateActiveState { state ->
                when {
                    state.preview?.id == id -> state.copy(preview = missing)
                    id in state.adjacentPreviews ->
                        state.copy(adjacentPreviews = state.adjacentPreviews + (id to missing))
                    else -> state
                }
            }
            return
        }
        val pdfHandoffPin = (before.content as? ArtifactContent.Pdf)?.source?.pin?.invoke()
        if (before.content is ArtifactContent.Pdf && pdfHandoffPin == null) {
            mutable.update { state ->
                val current = state.preview(id) ?: return@update state
                if (current.content !== before.content) return@update state
                val cleared = current.copy(content = null, problem = null)
                if (state.preview?.id == id) state.copy(preview = cleared)
                else state.copy(adjacentPreviews = state.adjacentPreviews + (id to cleared))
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
                                            image || resolvedKind == ArtifactKind.Video || pdf
                                        val prepareImage = image && mutable.value.preview?.id != id
                                        val preparePdf = pdf && mutable.value.preview?.id != id
                                        val initialAccess =
                                            if (prepareImage || preparePdf) access.copy(save = null)
                                            else access
                                        val previous = mutable.value.preview(id)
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
                                            ) { file ->
                                                releaseHandoffPins()
                                                val neighboring = mutable.value.preview?.id != id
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
                                                val neighboring = mutable.value.preview?.id != id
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
                                                    file.onRelease { releasePdfContent(id, file) }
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
                        val promoted = mutable.value.preview
                        if (
                            promoted?.id == id &&
                                (promoted.content is ArtifactContent.PreparedImage ||
                                    promoted.content is ArtifactContent.PreparedPdf) &&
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
                        val failedPreview = mutable.value.preview(id)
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
                                    previewVisit?.entries?.any { it.source == id } == true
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
        val current = mutable.value
        val preview = current.preview(id) ?: return
        val next = preview.change()
        if ((next.content as? ArtifactContent.Text)?.markdown == null) {
            val previousDocument = (preview.content as? ArtifactContent.Text)?.markdown
            if (
                previousDocument?.images?.isNotEmpty() == true ||
                    (next.content == null && next.problem.isImageUnavailable)
            )
                invalidateDocumentImages(setOf(id))
        }
        updateActiveState { state ->
            if (state.preview?.id == id) state.copy(preview = next)
            else state.copy(adjacentPreviews = state.adjacentPreviews + (id to next))
        }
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
        preview: ArtifactPreviewState? = mutable.value.preview(id),
    ) {
        fun evictState(state: ArtifactPreviewState?) {
            evictLinkEditor(state?.access?.linkSource)
            evictLinkEditor(state?.info?.linkSource)
        }
        evictState(preview)
        evictState(previews.peekKey(id)?.state)
        evictState(previewObservers.mountedValue(id))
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
