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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil3.memory.MemoryCache
import java.io.IOException
import java.io.OutputStream
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

    private val resolvedKind: ArtifactKind?
        get() = item?.kind ?: parsePreviewTarget(id).directKind

    val isVideo: Boolean
        get() = resolvedKind?.isVideoKind == true

    val isPdf: Boolean
        get() = resolvedKind == ArtifactKind.Pdf

    val isImage: Boolean
        get() = resolvedKind == ArtifactKind.Image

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
) {
    val page: ArtifactPage?
        get() = catalog?.page
}

/** One authorized workspace owns catalog reads, recent document content and image cache keys. */
class ArtifactCatalogModel
internal constructor(
    internal val service: ArtifactService,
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
    private data class CachedCatalog(
        val catalog: ConfirmedArtifactCatalog,
        val cachedAt: TimeMark,
    )

    private var activeCatalogState = ArtifactCatalogState()
    private val catalogs = LinkedHashMap<ArtifactQuery, CachedCatalog>(8, 0.75f, true)
    private val relatedChatsCache = LinkedHashMap<String, ConfirmedRelatedChats>(8, 0.75f, true)
    private val workflowsCache =
        LinkedHashMap<String, Pair<Set<String>, ConfirmedWorkflowResources>>(8, 0.75f, true)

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

    internal val scope: CoroutineScope
        get() = viewModelScope

    internal var foreground = true
        private set

    private var catalogVisible = false
    private var catalogJob: Job? = null
    private var catalogWrite: Job? = null
    private val relatedRefresh = ResourceRefresh(viewModelScope)
    private val workflowRefresh = ResourceRefresh(viewModelScope)
    private var workflowReferences: Pair<String, Set<String>>? = null
    internal var historyUnavailableThreads: Set<String> = emptySet()
        private set

    private val catalogMissingChats = mutableSetOf<String>()
    internal var workspaceCatalogDenied = false
        private set

    private var cleared = false
    private val catalogObservers = KeyedStateStore(::resolveCatalog)

    internal val catalogContextChatId: String?
        get() = activeCatalogState.query.chatThreadId.takeIf { catalogVisible }

    internal val previewStore = ArtifactPreviewStore(this)

    internal val saveResult: StateFlow<Pair<String, ArtifactSaveResult>?>
        get() = previewStore.saveResult

    internal val previewVisit: ArtifactPreviewVisit?
        get() = previewStore.previewVisit

    internal fun observeCatalog(query: ArtifactQuery): StateFlow<ArtifactCatalogState> =
        catalogObservers.observe(query)

    internal fun observePreview(id: String): StateFlow<ArtifactPreviewState?> =
        previewStore.observePreview(id)

    override fun onCleared() {
        cleared = true
        active = false
        catalogVisible = false
        catalogJob?.cancel()
        catalogJob = null
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        previewStore.clear()
        workflowReferences = null
        historyUnavailableThreads = emptySet()
        catalogMissingChats.clear()
        workspaceCatalogDenied = false
        catalogs.clear()
        relatedChatsCache.clear()
        workflowsCache.clear()
        if (ownsLinkEditors) clearLinkEditors()
        thumbnails.evictAll()
        synchronized(activeThumbnailVersions) { activeThumbnailVersions.clear() }
        activeCatalogState = ArtifactCatalogState()
        catalogObservers.clear { query -> ArtifactCatalogState(query = query) }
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
                    previewStore.refreshActivePreviews()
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
                        previewStore.clearEvictedChat(threadId)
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

    internal fun chatFailure(threadId: String?): ArtifactCatalogFailure? =
        when {
            threadId == null -> null
            threadId in historyUnavailableThreads -> ArtifactCatalogFailure.ChatUnavailable
            threadId in catalogMissingChats -> ArtifactCatalogFailure.Missing
            else -> null
        }

    internal fun activeThumbnailVersionsFor(id: String): List<String> =
        synchronized(activeThumbnailVersions) { activeThumbnailVersions[id]?.toList().orEmpty() }

    internal fun evictThumbnailsFor(id: String) {
        for (key in thumbnails.snapshot().keys.filter { it.item == id }) {
            thumbnails.remove(key)
        }
        thumbnailRevision++
    }

    internal fun onCatalogEdgeFailure(query: ArtifactQuery, failure: ArtifactProblem) {
        if (failure == ArtifactProblem.Denied || activeCatalogState.query == query) {
            failCatalog(query, append = true, failure)
        }
    }

    private fun cachedResourceStates(
        threadId: String?,
        peek: Boolean,
    ): Pair<RelatedChatResourcesState, WorkflowResourcesState> {
        val related =
            threadId
                ?.let { if (peek) relatedChatsCache.peekKey(it) else relatedChatsCache[it] }
                ?.let { RelatedChatResourcesState(confirmed = it) } ?: RelatedChatResourcesState()
        val workflows =
            threadId
                ?.let { if (peek) workflowsCache.peekKey(it) else workflowsCache[it] }
                ?.let { (ids, confirmed) ->
                    WorkflowResourcesState(confirmed = confirmed, confirmedIds = ids)
                } ?: WorkflowResourcesState()
        return related to workflows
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
        val (related, workflows) = cachedResourceStates(query.chatThreadId, peek = true)
        return ArtifactCatalogState(
            query = query,
            catalog = peekFreshCatalog(query),
            relatedChats = related,
            workflows = workflows,
        )
    }

    private fun syncAll() {
        catalogObservers.syncAll()
        previewStore.syncAllObservers()
    }

    private fun updateCatalog(
        transform: (ArtifactCatalogState) -> ArtifactCatalogState,
    ): ArtifactCatalogState {
        val previous = activeCatalogState
        val next = transform(previous)
        activeCatalogState = next
        if (previous.query != next.query) catalogObservers.sync(previous.query)
        catalogObservers.sync(next.query)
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

    private fun isExpiredWorkspaceCatalog(query: ArtifactQuery, cached: CachedCatalog): Boolean =
        query.chatThreadId == null &&
            !previewStore.isRetainedQuery(query) &&
            !cached.cachedAt.isFreshMemorySnapshot()

    private fun peekFreshCatalog(query: ArtifactQuery): ConfirmedArtifactCatalog? =
        catalogs.peekKey(query)?.takeUnless { isExpiredWorkspaceCatalog(query, it) }?.catalog

    private fun freshCatalog(query: ArtifactQuery): ConfirmedArtifactCatalog? {
        val cached = catalogs[query] ?: return null
        if (isExpiredWorkspaceCatalog(query, cached)) {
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
            if (isExpiredWorkspaceCatalog(query, cached)) {
                iterator.remove()
                expiredAny = true
            }
        }
        val current = activeCatalogState
        if (
            current.query.chatThreadId == null &&
                !previewStore.isRetainedQuery(current.query) &&
                current.catalog != null &&
                current.query !in catalogs
        ) {
            activeCatalogState =
                current.copy(catalog = null, failedRead = null, refreshFailure = null)
            expiredAny = true
        }
        if (expiredAny) catalogObservers.syncAll()
    }

    internal fun pause() {
        if (!foreground) return
        foreground = false
        previewStore.cancelPreviewReads()
        stopCatalogReads()
    }

    internal fun resume() {
        if (foreground) return
        foreground = true
        if (active) {
            if (catalogVisible) startCatalogReads(activeCatalogState.query)
            previewStore.startPreviewReads()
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
            if (foreground) previewStore.startPreviewReads()
        } else {
            previewStore.cancelPreviewReads()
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
        val (cachedRelated, cachedWorkflows) =
            cachedResourceStates(threadId.takeUnless { chatProblem != null }, peek = false)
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

    internal fun select(id: String?, item: ArtifactItem? = null, sourceChatId: String? = null) =
        previewStore.select(id, item, sourceChatId)

    internal fun showArtifactVisit(visit: ArtifactPreviewVisit?) =
        previewStore.showArtifactVisit(visit)

    internal fun independentThumbnailUrl(preview: ArtifactPreviewState): String? =
        service.independentThumbnailUrl(preview.info, preview.access?.url)

    internal fun parseArtifact(value: String): MessageArtifact? = service.parseArtifact(value)

    internal fun parseArtifact(link: ConversationLink.Web): MessageArtifact? =
        service.parseArtifact(link)

    internal fun parseArtifactLink(link: ConversationLink.Web): String? =
        service.parseArtifact(link)?.previewLink

    internal fun parseArtifactKind(value: String): ArtifactKind? =
        service.parseArtifact(value)?.kind

    internal fun knownArtifactKind(value: String, threadId: String? = null): ArtifactKind? =
        previewStore.knownCachedKind(value)
            ?: inlineImages.knownVisualKind(value, threadId)
            ?: parseArtifactKind(value)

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

    internal fun save(id: String, destination: () -> OutputStream) =
        previewStore.save(id, destination)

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
                        retain = {
                            previewStore.isRetainedQuery(it) || catalogObservers.isMounted(it)
                        },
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
                    retain = { previewStore.isRetainedQuery(it) || catalogObservers.isMounted(it) },
                )
                val recoveredPolicy =
                    workspaceCatalogDenied ||
                        (threadId != null &&
                            (catalogMissingChats.remove(threadId) ||
                                (threadId !in historyUnavailableThreads &&
                                    previewStore.hasEvictedChat(threadId))))
                workspaceCatalogDenied = false
                if (threadId != null && threadId !in historyUnavailableThreads) {
                    previewStore.clearEvictedChat(threadId)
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

    private fun reconcileAfterRecovery() {
        val reloadIds = previewStore.reconcileAfterRecovery()
        syncAll()
        previewStore.refreshIds(reloadIds)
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

        previewStore.evictForChat(threadId, evictActiveByCatalog)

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
        syncAll()
    }

    internal fun evictDeniedCatalogs() {
        workspaceCatalogDenied = true
        catalogJob?.cancel()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        previewStore.evictDenied()
        clearLinkEditors()
        catalogs.clear()
        relatedChatsCache.clear()
        workflowsCache.clear()
        thumbnails.evictAll()
        thumbnailRevision++
        inlineImages.invalidate()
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

    private fun problem(error: Exception): ArtifactProblem {
        handleSessionFailure(error)
        return artifactProblem(error)
    }

    internal fun handleSessionFailure(error: Exception) {
        if (error.isWorkspaceSessionFailure()) sessionFailure(error)
    }

    internal fun linkEditor(source: ArtifactLinkSource): ArtifactLinkEditor =
        linkEditors.editor(source)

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

internal fun artifactProblem(error: Exception): ArtifactProblem =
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

internal fun <K, V> LinkedHashMap<K, V>.peekKey(key: K): V? =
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
