package ai.okou.android.artifacts

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.boundedRetryDelayMillis
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryBoundedReadWithRemaining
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
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.withContext

const val ArtifactCatalogSearchDebounceMillis = 250L

data class ArtifactPreviewState(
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

    val isZip: Boolean
        get() = resolvedKind == ArtifactKind.Zip

    val isSqlite: Boolean
        get() = resolvedKind == ArtifactKind.Database

    val isImage: Boolean
        get() = resolvedKind == ArtifactKind.Image

    val isFullScreenMedia: Boolean
        get() = isImage || isVideo || isPdf

    val isHosted: Boolean
        get() = resolvedKind?.isHostedWebKind == true

    val hasReadResult: Boolean
        get() = access != null || content != null || problem != null

    val hasReadableContent: Boolean
        get() =
            content is ArtifactContent.Text ||
                content is ArtifactContent.Image ||
                content is ArtifactContent.OriginalImage ||
                content is ArtifactContent.Pdf ||
                content is ArtifactContent.ReadyFile ||
                content is ArtifactContent.HostedWeb
}

enum class ArtifactCatalogRead {
    Refreshing,
    SyncingStale,
    More,
}

enum class ArtifactCatalogFailure {
    Initial,
    Refresh,
    More,
    Denied,
    Missing,
    ChatUnavailable,
}

data class ConfirmedArtifactCatalog(val page: ArtifactPage, val confirmedAt: Long)

private fun ArtifactPage.append(fresh: ArtifactPage): ArtifactPage {
    // Both pages already have unique IDs. Only index the incoming rows to find overlaps.
    val newIds = fresh.items.mapTo(HashSet(fresh.items.size)) { it.id }
    for (item in items) newIds.remove(item.id)
    if (newIds.isEmpty()) return copy(nextCursor = fresh.nextCursor)

    val merged =
        buildList(items.size + newIds.size) {
            addAll(items)
            fresh.items.filterTo(this) { it.id in newIds }
        }
    return ArtifactPage(merged, fresh.nextCursor)
}

class ArtifactRefreshFailure(val order: Long = nextPaneFeedbackOrder())

class ArtifactCatalogReadRound(val startedAt: TimeMark)

data class ArtifactCatalogState(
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

/** Notifications for search results that keep their own first page and cursor. */
interface ArtifactCatalogSearch {
    fun catalogRefreshed(query: ArtifactQuery)

    fun artifactsUnavailable(ids: Set<String>)

    fun evictDeniedArtifacts()
}

/** One catalog's reads, paging, previews and cache policy within an authorized workspace. */
class ArtifactCatalogModel
private constructor(
    internal val service: ArtifactService,
    private val cache: ArtifactCatalogCache?,
    catalogChanges: Flow<ArtifactCatalogChanges>,
    unavailableThreads: Flow<Set<String>>,
    private val wallMillis: () -> Long,
    internal val snapshotClock: TimeSource,
    private val authorized: () -> Boolean,
    private val sessionFailure: (Exception) -> Unit,
    shared: SharedResources?,
    private val search: ArtifactCatalogSearch? = null,
) : ViewModel() {
    constructor(
        service: ArtifactService,
        cache: ArtifactCatalogCache? = null,
        catalogChanges: Flow<ArtifactCatalogChanges> = emptyFlow(),
        unavailableThreads: Flow<Set<String>> = emptyFlow(),
        wallMillis: () -> Long = System::currentTimeMillis,
        snapshotClock: TimeSource = MemorySnapshotClock,
        authorized: () -> Boolean = { true },
        sessionFailure: (Exception) -> Unit,
    ) : this(
        service,
        cache?.let(::SessionArtifactCache),
        catalogChanges,
        unavailableThreads,
        wallMillis,
        snapshotClock,
        authorized,
        sessionFailure,
        shared = null,
    )

    /** The directory shares the workspace lifetime but has no chat cache or history feed. */
    fun directory(
        catalogChanges: Flow<ArtifactCatalogChanges> = emptyFlow(),
        search: ArtifactCatalogSearch? = null,
    ): ArtifactCatalogModel =
        ArtifactCatalogModel(
            service,
            cache = null,
            catalogChanges = catalogChanges,
            unavailableThreads = emptyFlow(),
            wallMillis = wallMillis,
            snapshotClock = snapshotClock,
            authorized = authorized,
            sessionFailure = sessionFailure,
            shared = resources,
            search = search,
        )

    private class SharedResources(private val owner: ArtifactCatalogModel) {
        private val catalogs = mutableSetOf<ArtifactCatalogModel>()
        val actions = ArtifactActions(owner, catalogs)
        val linkEditors =
            ArtifactLinkCache(
                owner.service.links,
                owner.scope,
                owner::handleSessionFailure,
                beginLinkLookup = actions::beginLinkLookup,
            )
        val inlineImages =
            InlineArtifactImages(owner.service, owner.scope) { error ->
                val failure = owner.problem(error)
                if (error.isWorkspaceSessionFailure()) ArtifactProblem.Denied else failure
            }

        fun attach(catalog: ArtifactCatalogModel) {
            catalogs.add(catalog)
        }

        fun detach(catalog: ArtifactCatalogModel) {
            catalogs.remove(catalog)
            if (catalog === owner) clear()
        }

        fun denyAccess() {
            clear()
            catalogs.forEach { it.evictDeniedCatalog() }
        }

        private fun clear() {
            actions.clear()
            linkEditors.clear()
            inlineImages.invalidate()
        }
    }

    private data class CachedCatalog(
        val catalog: ConfirmedArtifactCatalog,
        val cachedAt: TimeMark,
    )

    private data class ThreadWorkflowReferences(
        val ids: Set<String>,
        val requestedAtOrder: Long,
    )

    private data class UnavailableRelatedPeers(
        val created: Set<String> = emptySet(),
        val communicating: Set<String> = emptySet(),
    ) {
        val all: Set<String> =
            when {
                created.isEmpty() -> communicating
                communicating.isEmpty() -> created
                else -> created + communicating
            }

        fun missingFrom(snapshot: ConfirmedRelatedChats): Boolean =
            (snapshot.created == null && created.isNotEmpty()) ||
                (snapshot.communicating == null && communicating.isNotEmpty())
    }

    private var activeCatalogState = ArtifactCatalogState()
    private val catalogs = LinkedHashMap<ArtifactQuery, CachedCatalog>(8, 0.75f, true)
    private val relatedChatsCache = LinkedHashMap<String, ConfirmedRelatedChats>(8, 0.75f, true)
    private val deniedRelatedChats = mutableSetOf<String>()
    private val unavailableRelatedPeers = mutableMapOf<String, UnavailableRelatedPeers>()
    private val workflowReferences = LinkedHashMap<String, ThreadWorkflowReferences>(8, 0.75f, true)
    private var workspaceWorkflows: ConfirmedWorkflowResources? = null
    private var workspaceWorkflowsConfirmedOrder = -1L
    private var workspaceWorkflowsDenied = false
    private var workflowRevision = 0L
    private var workflowReadOrder = 0L

    private val resources = shared ?: SharedResources(this)
    internal val actions = resources.actions
    internal val linkEditors = resources.linkEditors
    val inlineImages = resources.inlineImages

    private data class ThumbnailKey(val url: String, val item: String?, val revision: String?)

    private data class Thumbnail(
        val originalVersion: String?,
        val key: MemoryCache.Key,
        val checkedAt: Long,
    )

    // Reference-resolution metadata only; Coil owns the actual bitmap and byte budgets.
    private val thumbnails = LruCache<ThumbnailKey, Thumbnail>(40)
    var thumbnailRevision by mutableStateOf(0L)
        private set

    var active by mutableStateOf(false)
        private set

    val scope: CoroutineScope
        get() = viewModelScope

    var foreground = true
        private set

    private var catalogVisible = false
    private var catalogJob: Job? = null
    private val catalogRefresh = PendingArtifactRefresh()
    private val catalogWrites =
        ResourceWriteQueue(
            viewModelScope,
            ::isAuthorized,
            { cleared },
            "Could not update the confirmed chat artifact catalog",
        )
    private val relatedWrites =
        ResourceWriteQueue(
            viewModelScope,
            ::isAuthorized,
            { cleared },
            "Could not update related chat resources",
        )
    private val workflowWrites =
        ResourceWriteQueue(
            viewModelScope,
            ::isAuthorized,
            { cleared },
            "Could not update workflow resources",
        )
    private val createdRefresh = PendingArtifactRefresh()
    private val communicatingRefresh = PendingArtifactRefresh()
    private val workflowListRefresh = PendingArtifactRefresh()
    private val relatedRefresh =
        ResourceRefresh(viewModelScope, ::isAuthorized, createdRefresh, communicatingRefresh)
    private val workflowRefresh =
        ResourceRefresh(viewModelScope, ::isAuthorized, workflowListRefresh)
    var historyUnavailableThreads: Set<String> = emptySet()
        private set

    private val catalogMissingChats = mutableSetOf<String>()
    var workspaceCatalogDenied = false
        private set

    private var cleared = false
    private val catalogObservers = KeyedStateStore(::resolveCatalog)

    internal fun isAuthorized(): Boolean = !cleared && authorized()

    val catalogContextChatId: String?
        get() = activeCatalogState.query.chatThreadId.takeIf { catalogVisible }

    val previewStore = ArtifactPreviewStore(this)

    val saveResult: StateFlow<Pair<String, ArtifactSaveResult>?>
        get() = previewStore.saveResult

    val previewVisit: ArtifactPreviewVisit?
        get() = previewStore.previewVisit

    fun observeCatalog(query: ArtifactQuery): StateFlow<ArtifactCatalogState> =
        catalogObservers.observe(query)

    fun observePreview(id: String): StateFlow<ArtifactPreviewState?> =
        previewStore.observePreview(id)

    override fun onCleared() {
        cleared = true
        resources.detach(this)
        active = false
        catalogVisible = false
        cancelCatalogRead()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        previewStore.clear()
        workflowReferences.clear()
        workspaceWorkflows = null
        workspaceWorkflowsConfirmedOrder = -1L
        workspaceWorkflowsDenied = false
        workflowRevision++
        historyUnavailableThreads = emptySet()
        catalogMissingChats.clear()
        workspaceCatalogDenied = false
        catalogs.clear()
        relatedChatsCache.clear()
        deniedRelatedChats.clear()
        unavailableRelatedPeers.clear()
        thumbnails.evictAll()
        activeCatalogState = ArtifactCatalogState()
        catalogObservers.clear { query -> ArtifactCatalogState(query = query) }
    }

    init {
        resources.attach(this)
        viewModelScope.launch {
            catalogChanges.collect { changes ->
                if (!isAuthorized()) return@collect
                if (shared == null) {
                    if (changes.artifactThreads.isNotEmpty())
                        inlineImages.invalidate(changes.artifactThreads, discardActive = false)
                    if (changes.resync) inlineImages.revalidate(excluding = changes.artifactThreads)
                }
                if (!active || !foreground) return@collect
                if (changes.resync || changes.artifactThreads.isNotEmpty()) {
                    previewStore.refreshActivePreviews(changes.artifactThreads, changes.resync)
                }
                if (!catalogVisible) return@collect
                val threadId = activeCatalogState.query.chatThreadId
                val artifactsChanged =
                    if (threadId == null) changes.artifactThreads.isNotEmpty()
                    else threadId in changes.artifactThreads
                if (changes.resync || artifactsChanged) {
                    if (catalogJob?.isActive == true) catalogRefresh.request(artifactsChanged)
                    else readCatalog()
                }
                if (threadId == null) return@collect
                val relatedChanged = changes.list || threadId in changes.messageThreads
                if (changes.resync || relatedChanged) refreshRelatedChats(relatedChanged)
                val workflowsChanged = threadId in changes.workflowThreads
                if (changes.resync || workflowsChanged) refreshWorkflows(workflowsChanged)
            }
        }
        viewModelScope.launch {
            unavailableThreads.collect { unavailable ->
                if (!isAuthorized()) return@collect
                val previous = historyUnavailableThreads
                historyUnavailableThreads = unavailable
                val added = unavailable - previous
                val recovered = previous - unavailable
                var reloadActiveCatalog = false
                for (threadId in recovered) {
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
                    syncAll()
                    if (reloadActiveCatalog) {
                        readCatalog()
                        refreshRelatedChats()
                        refreshWorkflows()
                    }
                }
                for (threadId in added) {
                    inlineImages.invalidate(setOf(threadId), clearUploadedPreviews = true)
                    evictChatCatalog(threadId, ArtifactCatalogFailure.ChatUnavailable)
                }
            }
        }
    }

    fun chatFailure(threadId: String?): ArtifactCatalogFailure? =
        when {
            threadId == null -> null
            threadId in historyUnavailableThreads -> ArtifactCatalogFailure.ChatUnavailable
            threadId in catalogMissingChats -> ArtifactCatalogFailure.Missing
            else -> null
        }

    fun evictThumbnailsFor(id: String) = evictThumbnails(setOf(id))

    private fun evictThumbnails(ids: Set<String>) {
        for (key in thumbnails.snapshot().keys.filter { it.item in ids }) {
            thumbnails.remove(key)
        }
        thumbnailRevision++
    }

    fun onCatalogEdgeFailure(query: ArtifactQuery, failure: ArtifactProblem) {
        if (failure == ArtifactProblem.Denied || activeCatalogState.query == query) {
            failCatalog(query, append = true, failure)
        }
    }

    private fun ConfirmedWorkflowResources.forThread(ids: Set<String>): ConfirmedWorkflowResources =
        copy(items = items.filter { it.id in ids })

    private fun workflowStateFor(threadId: String?, peek: Boolean): WorkflowResourcesState {
        val references = threadId?.let {
            if (peek) workflowReferences.peekKey(it) else workflowReferences[it]
        }
        if (references == null || references.ids.isEmpty()) return WorkflowResourcesState()
        if (workspaceWorkflowsDenied) return WorkflowResourcesState(denied = true)
        val confirmed =
            workspaceWorkflows?.forThread(references.ids) ?: return WorkflowResourcesState()
        val confirmedIds =
            references.ids.takeIf {
                workspaceWorkflowsConfirmedOrder >= references.requestedAtOrder
            }
        return WorkflowResourcesState(confirmed = confirmed, confirmedIds = confirmedIds)
    }

    private fun cachedResourceStates(
        threadId: String?,
        peek: Boolean,
    ): Pair<RelatedChatResourcesState, WorkflowResourcesState> {
        val related =
            threadId
                ?.let { if (peek) relatedChatsCache.peekKey(it) else relatedChatsCache[it] }
                ?.let { RelatedChatResourcesState(confirmed = it) } ?: RelatedChatResourcesState()
        return related to workflowStateFor(threadId, peek)
    }

    private fun resolveCatalog(query: ArtifactQuery): ArtifactCatalogState {
        if (cleared) return ArtifactCatalogState(query = query)
        val state =
            if (activeCatalogState.query == query) activeCatalogState else inactiveCatalog(query)
        val threadId = query.chatThreadId ?: return state
        // The transcript can supply an origin even when there are no cached related rows.
        if (threadId in deniedRelatedChats) {
            return state.copy(
                relatedChats =
                    RelatedChatResourcesState(
                        failure = RelatedChatReadFailure.AccessLost,
                        checking = state.relatedChats.checking,
                        refreshFailure = state.relatedChats.refreshFailure,
                    ),
            )
        }
        val unavailableIds = unavailableRelatedPeers[threadId]?.all ?: return state
        return state.copy(relatedChats = state.relatedChats.copy(unavailableIds = unavailableIds))
    }

    private fun inactiveCatalog(query: ArtifactQuery): ArtifactCatalogState {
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

    fun pause() {
        if (!foreground) return
        foreground = false
        previewStore.cancelPreviewReads()
        stopCatalogReads()
    }

    fun resume() {
        if (foreground) return
        foreground = true
        if (active) {
            if (catalogVisible) startCatalogReads(activeCatalogState.query)
            previewStore.startPreviewReads()
        }
    }

    private fun cancelCatalogRead() {
        catalogJob?.cancel()
        catalogJob = null
        catalogRefresh.clear()
    }

    private fun stopCatalogReads() {
        cancelCatalogRead()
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
                    if (
                        workspaceWorkflowsDenied &&
                            !workspaceCatalogDenied &&
                            chatFailure(it.query.chatThreadId) == null &&
                            !it.workflows.failed
                    ) {
                        workflowStateFor(it.query.chatThreadId, peek = true)
                    } else {
                        it.workflows.copy(
                            checking = false,
                            syncingStale = false,
                            readStart = null,
                            refreshFailure = null,
                        )
                    },
            )
        }
    }

    fun setActive(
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

    fun query(next: ArtifactQuery, debounce: Boolean) {
        if (next == activeCatalogState.query) return
        cancelCatalogRead()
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

    fun relatedWorkflowIds(threadId: String, ids: Set<String>) {
        val previous = workflowReferences.peekKey(threadId)
        if (ids.isEmpty()) {
            if (previous == null) return
            workflowReferences.remove(threadId)
            if (activeCatalogState.query.chatThreadId == threadId) {
                workflowRefresh.cancel()
                updateCatalog { it.copy(workflows = WorkflowResourcesState()) }
            } else {
                catalogObservers.sync(ArtifactQuery(chatThreadId = threadId))
            }
            return
        }
        if (previous?.ids == ids) return
        workflowReferences.remember(
            threadId,
            ThreadWorkflowReferences(ids, requestedAtOrder = ++workflowReadOrder),
            8,
        ) {
            activeCatalogState.query.chatThreadId == it ||
                catalogObservers.isMounted(ArtifactQuery(chatThreadId = it))
        }
        if (activeCatalogState.query.chatThreadId == threadId) {
            workflowRefresh.cancel()
            val nextWorkflows =
                if (workspaceCatalogDenied || chatFailure(threadId) != null) {
                    WorkflowResourcesState()
                } else {
                    workflowStateFor(threadId, peek = false)
                }
            updateCatalog { it.copy(workflows = nextWorkflows) }
            refreshWorkflows()
        } else {
            catalogObservers.sync(ArtifactQuery(chatThreadId = threadId))
        }
    }

    internal fun retainedArtifactIds(): Sequence<String> = sequence {
        for (cached in catalogs.values) {
            for (item in cached.catalog.page.items) yield(item.id)
        }
        for (entry in previewVisit?.entries.orEmpty()) {
            entry.item?.let { yield(it.id) }
        }
        yieldAll(previewStore.retainedArtifactIds())
    }

    internal fun favoriteChanged(id: String, added: Boolean) {
        if (added) {
            // A new relation changes ordering and may match any keyword. Only the server
            // knows its timestamp and the file name used for search.
            catalogs.keys.removeAll { it.filter == ArtifactFilter.Favorites }
        } else {
            updateRows(setOf(id), removeFavorite = true)
        }
        if (activeCatalogState.query.filter == ArtifactFilter.Favorites) {
            if (added || catalogJob?.isActive == true) readCatalog()
        }
        catalogObservers.syncAll()
    }

    internal fun invalidateArtifacts(
        ids: Set<String>,
        restart: Boolean = true,
    ) {
        updateRows(ids, removeFavorite = false)
        evictThumbnails(ids)
        previewStore.evictArtifacts(ids)
        cache?.let { store -> catalogWrites.withdraw { store.invalidateArtifactCatalogs(ids) } }
        if (restart && catalogJob?.isActive == true) readCatalog()
        syncAll()
        search?.artifactsUnavailable(ids)
    }

    private fun updateRows(ids: Set<String>, removeFavorite: Boolean) {
        fun ConfirmedArtifactCatalog.updated(query: ArtifactQuery): ConfirmedArtifactCatalog {
            val favorites = query.filter == ArtifactFilter.Favorites
            if (removeFavorite && !favorites) return this
            if (page.items.none { it.id in ids }) return this
            val items =
                page.items.mapNotNull {
                    when {
                        it.id !in ids -> it
                        favorites && !removeFavorite && query.keyword.isBlank() ->
                            unavailableFavorite(it.id, it.listedAt)
                        else -> null
                    }
                }
            return copy(page = page.copy(items = items))
        }
        catalogs.replaceAll { query, cached ->
            cached.copy(catalog = cached.catalog.updated(query))
        }
        val active = activeCatalogState
        activeCatalogState = active.copy(catalog = active.catalog?.updated(active.query))
    }

    fun loadNext() {
        val current = activeCatalogState
        if (
            current.reading != null ||
                current.failedRead != null ||
                current.page?.nextCursor == null
        )
            return
        readCatalog(append = true)
    }

    fun select(id: String?, item: ArtifactItem? = null, sourceChatId: String? = null) =
        previewStore.select(id, item, sourceChatId)

    fun showArtifactVisit(visit: ArtifactPreviewVisit?) = previewStore.showArtifactVisit(visit)

    fun independentThumbnailUrl(preview: ArtifactPreviewState): String? =
        service.independentThumbnailUrl(preview.info, preview.access?.url)

    fun parseArtifact(value: String): MessageArtifact? = service.parseArtifact(value)

    /** HttpUrl has already normalized dot segments, so retain the original traversal decision. */
    fun parseArtifact(link: ConversationLink.Web): MessageArtifact? =
        if (link.hasParentTraversal) null else parseArtifact(link.url.toString())

    fun parseArtifactKind(value: String): ArtifactKind? = parseArtifact(value)?.kind

    fun knownArtifactKind(value: String, threadId: String? = null): ArtifactKind? =
        previewStore.knownCachedKind(value)
            ?: inlineImages.knownVisualKind(value, threadId)
            ?: parseArtifactKind(value)

    fun cachedThumbnail(url: String, item: ArtifactItem?): Bitmap? =
        thumbnails.get(ThumbnailKey(url, item?.id, item?.catalogImageIdentity))?.let {
            service.images.cachedBitmap(it.key)
        }

    suspend fun thumbnail(url: String, item: ArtifactItem?): Bitmap? {
        if (!isAuthorized()) return null
        val key = ThumbnailKey(url, item?.id, item?.catalogImageIdentity)
        val previous = thumbnails.get(key)
        val cached = cachedThumbnail(url, item)
        if (cached != null && previous?.checkedAt == thumbnailRevision) return cached
        val revision = thumbnailRevision
        var confirmedOriginalVersion = previous?.originalVersion
        return try {
            val confirmed =
                retryArtifactOperation(canRetry = ::isAuthorized) {
                    service.thumbnail(url, item = item) { confirmedOriginalVersion = it }
                }
            if (!isAuthorized() || revision != thumbnailRevision) return null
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
            if (!isAuthorized() || revision != thumbnailRevision) return null
            // A thumbnail read can fail after its replacement original has been confirmed.
            if (
                artifactProblem(error) == ArtifactProblem.Temporary &&
                    confirmedOriginalVersion == previous?.originalVersion
            )
                return cachedThumbnail(url, item)
            if (thumbnails.get(key) === previous) thumbnails.remove(key)
            null
        }
    }

    fun save(id: String, destination: () -> OutputStream) = previewStore.save(id, destination)

    private fun refreshRelatedChats(changed: Boolean = true) {
        val threadId = activeCatalogState.query.chatThreadId ?: return
        if (
            !isAuthorized() ||
                !catalogVisible ||
                !foreground ||
                threadId in historyUnavailableThreads
        )
            return
        val children = RelatedChatRead(threadId, communicating = false)
        val communications = RelatedChatRead(threadId, communicating = true)
        relatedRefresh.request(changed) {
            if (!isAuthorized()) return@request
            val startedAt = wallMillis()
            val previous = activeCatalogState.relatedChats
            val denied = threadId in deniedRelatedChats
            val base = if (denied) null else previous.confirmed ?: restoreRelatedChats(threadId)
            currentCoroutineContext().ensureActive()
            if (!isAuthorized()) return@request
            if (previous.confirmed == null && base != null) {
                rememberUnavailableRelatedPeers(threadId, base)
            }
            val confirmedAt = base?.oldestConfirmation
            val state =
                RelatedChatResourcesState(
                    confirmed = base,
                    checking = true,
                    syncingStale =
                        confirmedAt != null && contentReadCacheIsStale(confirmedAt, startedAt),
                    readStart = markContentReadStart(snapshotClock),
                    refreshFailure = previous.refreshFailure,
                )
            updateCatalog { it.copy(relatedChats = state) }
            try {
                val (createdResult, communicatingResult) =
                    coroutineScope {
                        val created = async { children.read() }
                        val communicating = async { communications.read() }
                        created.await() to communicating.await()
                    }
                currentCoroutineContext().ensureActive()
                if (!isAuthorized()) return@request
                val failed = createdResult.isFailure || communicatingResult.isFailure
                if (!failed) deniedRelatedChats.remove(threadId)
                val updated =
                    ConfirmedRelatedChats(
                            createdResult.getOrNull() ?: base?.created,
                            communicatingResult.getOrNull() ?: base?.communicating,
                        )
                        .takeIf { it.oldestConfirmation != null && !(denied && failed) }
                val exclusionsChanged =
                    if (denied && failed) false
                    else
                        updateUnavailableRelatedPeers(
                            threadId,
                            createdResult.getOrNull(),
                            communicatingResult.getOrNull(),
                        )
                if (updated != null) {
                    relatedChatsCache.remember(threadId, updated, 8) {
                        catalogObservers.isMounted(ArtifactQuery(chatThreadId = it))
                    }
                    if (
                        updated != base &&
                            unavailableRelatedPeers[threadId]?.missingFrom(updated) != true
                    ) {
                        cache?.let { lease ->
                            relatedWrites.save(threadId) {
                                lease.saveRelatedResources(threadId, updated)
                            }
                        }
                    }
                }
                val sessionFailed =
                    createdResult.exceptionOrNull()?.isWorkspaceSessionFailure() == true ||
                        communicatingResult.exceptionOrNull()?.isWorkspaceSessionFailure() == true
                if (sessionFailed) relatedRefresh.discardPending()
                val followUpPending = relatedRefresh.hasPending
                if (failed && followUpPending) {
                    if (updated != null && (updated != base || exclusionsChanged)) {
                        updateCatalog { it.copy(relatedChats = state.copy(confirmed = updated)) }
                    }
                    return@request
                }
                val refreshFailure =
                    if (failed && (updated != null || denied)) ArtifactRefreshFailure() else null
                updateCatalog {
                    it.copy(
                        relatedChats =
                            RelatedChatResourcesState(
                                confirmed = updated,
                                failure =
                                    RelatedChatReadFailure.Temporary.takeIf {
                                        failed && updated == null
                                    },
                                checking = followUpPending,
                                readStart = state.readStart.takeIf { followUpPending },
                                refreshFailure = refreshFailure,
                            ),
                    )
                }
            } catch (_: RelatedChatAccessLost) {
                currentCoroutineContext().ensureActive()
                relatedRefresh.discardPending()
                deniedRelatedChats.add(threadId)
                unavailableRelatedPeers.remove(threadId)
                relatedChatsCache.remove(threadId)
                cache?.let { lease ->
                    relatedWrites.withdraw(threadId) { lease.deleteRelatedResources(threadId) }
                }
                if (!cleared) {
                    updateCatalog { it.copy(relatedChats = RelatedChatResourcesState()) }
                }
            }
        }
    }

    private fun rememberUnavailableRelatedPeers(
        threadId: String,
        confirmed: ConfirmedRelatedChats,
    ) {
        val created = confirmed.created.unavailableIds()
        val communicating = confirmed.communicating.unavailableIds()
        if (created.isEmpty() && communicating.isEmpty()) return
        val previous = unavailableRelatedPeers[threadId]
        val next =
            UnavailableRelatedPeers(
                created = previous?.created.orEmpty() + created,
                communicating = previous?.communicating.orEmpty() + communicating,
            )
        if (next != previous) unavailableRelatedPeers[threadId] = next
    }

    private fun updateUnavailableRelatedPeers(
        threadId: String,
        created: ConfirmedRelatedChatRead?,
        communicating: ConfirmedRelatedChatRead?,
    ): Boolean {
        if (created == null && communicating == null) return false
        val previous = unavailableRelatedPeers[threadId]
        val nextCreated =
            if (created != null) created.unavailableIds() else previous?.created.orEmpty()
        val nextCommunicating =
            if (communicating != null) communicating.unavailableIds()
            else previous?.communicating.orEmpty()
        val next =
            if (nextCreated.isEmpty() && nextCommunicating.isEmpty()) null
            else UnavailableRelatedPeers(nextCreated, nextCommunicating)
        if (next == previous) return false
        if (next == null) unavailableRelatedPeers.remove(threadId)
        else unavailableRelatedPeers[threadId] = next
        return true
    }

    // The two sources retry independently. A retry can cover a new invalidation for one
    // source while the other still needs a follow-up, even if it already succeeded.
    private inner class RelatedChatRead(val threadId: String, val communicating: Boolean) {
        private val refresh = if (communicating) communicatingRefresh else createdRefresh
        private var result: Result<ConfirmedRelatedChatRead>? = null

        suspend fun read(): Result<ConfirmedRelatedChatRead> {
            val previous = result
            if (previous != null && !refresh.pending) return previous
            val next: Result<ConfirmedRelatedChatRead> =
                try {
                    val rows =
                        retryArtifactOperation(canRetry = ::isAuthorized, refresh = refresh) {
                            service.relatedChats(threadId, communicating)
                        }
                    Result.success(ConfirmedRelatedChatRead(rows, wallMillis()))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    when (problem(error)) {
                        ArtifactProblem.Denied,
                        ArtifactProblem.Missing -> throw RelatedChatAccessLost()
                        else -> Unit
                    }
                    Result.failure(error)
                }
            result = next
            return next
        }
    }

    private class RelatedChatAccessLost : Exception()

    private suspend fun restoreRelatedChats(threadId: String): ConfirmedRelatedChats? =
        try {
            relatedWrites.await(threadId)
            cache?.loadRelatedResources(threadId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w("ArtifactCatalog", "Could not read related chat resources")
            null
        }

    private fun refreshWorkflows(changed: Boolean = true) {
        val current = activeCatalogState
        val threadId = current.query.chatThreadId ?: return
        val ids = workflowReferences[threadId]?.ids ?: return
        if (
            !isAuthorized() ||
                !catalogVisible ||
                !foreground ||
                ids.isEmpty() ||
                threadId in historyUnavailableThreads ||
                current.failedRead == ArtifactCatalogFailure.ChatUnavailable
        )
            return
        workflowRefresh.request(changed) { readWorkflows(threadId, ids) }
    }

    private suspend fun readWorkflows(threadId: String, ids: Set<String>) {
        if (!isAuthorized()) return
        val startedAt = wallMillis()
        val readRevision = workflowRevision
        if (workspaceWorkflows == null && !workspaceWorkflowsDenied) {
            val restored = restoreWorkflows()
            currentCoroutineContext().ensureActive()
            if (!isAuthorized() || readRevision != workflowRevision) return
            if (restored != null && workspaceWorkflows == null && !workspaceWorkflowsDenied) {
                workspaceWorkflows = restored
                catalogObservers.syncAll()
            }
        }
        val previous = activeCatalogState.workflows
        val baseline = if (workspaceWorkflowsDenied) null else workspaceWorkflows?.forThread(ids)
        val confirmedIds =
            workflowReferences.peekKey(threadId)?.let { ref ->
                ref.ids.takeIf {
                    it == ids &&
                        !workspaceWorkflowsDenied &&
                        workspaceWorkflowsConfirmedOrder >= ref.requestedAtOrder
                }
            }
        val state =
            WorkflowResourcesState(
                confirmed = baseline,
                checking = true,
                syncingStale =
                    baseline != null && contentReadCacheIsStale(baseline.confirmedAt, startedAt),
                readStart = markContentReadStart(snapshotClock),
                confirmedIds = confirmedIds,
                refreshFailure = previous.refreshFailure.takeIf { baseline != null },
            )
        updateCatalog { it.copy(workflows = state) }
        val requestStartedOrder = ++workflowReadOrder
        val items =
            try {
                retryArtifactOperation(canRetry = ::isAuthorized, refresh = workflowListRefresh) {
                    service.visibleWorkflows()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                handleSessionFailure(error)
                if (error.isAccessDeniedFailure()) {
                    workflowRefresh.discardPending()
                    if (readRevision != workflowRevision) return
                    val writeRevision = ++workflowRevision
                    workspaceWorkflows = null
                    workspaceWorkflowsConfirmedOrder = -1L
                    workspaceWorkflowsDenied = true
                    val writeJob = cache?.let { lease ->
                        workflowWrites.withdraw { lease.saveWorkflowResources(null) }
                    }
                    if (!cleared && writeJob != null && !writeJob.isCompleted) {
                        activeCatalogState =
                            activeCatalogState.copy(
                                workflows = WorkflowResourcesState(checking = true),
                            )
                        catalogObservers.syncAll()
                        writeJob.join()
                    }
                    if (!cleared && writeRevision == workflowRevision) {
                        activeCatalogState =
                            activeCatalogState.copy(
                                workflows = WorkflowResourcesState(denied = true),
                            )
                        catalogObservers.syncAll()
                    }
                    return
                }
                if (error.isWorkspaceSessionFailure()) {
                    workflowRefresh.discardPending()
                }
                if (!isAuthorized() || readRevision != workflowRevision) return
                if (workflowRefresh.hasPending) return
                val failureState =
                    WorkflowResourcesState(
                        confirmed = baseline,
                        failed = baseline == null,
                        confirmedIds = state.confirmedIds,
                        refreshFailure = baseline?.let { ArtifactRefreshFailure() },
                    )
                updateCatalog { it.copy(workflows = failureState) }
                return
            }
        currentCoroutineContext().ensureActive()
        if (!isAuthorized() || readRevision != workflowRevision) return
        val confirmed = ConfirmedWorkflowResources(items, wallMillis())
        val writeRevision = ++workflowRevision
        workspaceWorkflows = confirmed
        workspaceWorkflowsConfirmedOrder = requestStartedOrder
        workspaceWorkflowsDenied = false
        val writeJob = cache?.let { lease ->
            workflowWrites.save {
                if (writeRevision == workflowRevision) {
                    lease.saveWorkflowResources(confirmed)
                }
            }
        }
        val filtered = confirmed.forThread(ids)
        if (writeJob != null) {
            activeCatalogState =
                activeCatalogState.copy(
                    workflows =
                        WorkflowResourcesState(
                            confirmed = filtered,
                            checking = true,
                            readStart = state.readStart,
                            confirmedIds = ids,
                        ),
                )
            catalogObservers.syncAll()
            writeJob.join()
            currentCoroutineContext().ensureActive()
            if (!isAuthorized() || writeRevision != workflowRevision) return
        }
        val followUpPending = workflowRefresh.hasPending
        val result =
            WorkflowResourcesState(
                confirmed = filtered,
                checking = followUpPending,
                readStart = state.readStart.takeIf { followUpPending },
                confirmedIds = ids,
            )
        activeCatalogState = activeCatalogState.copy(workflows = result)
        catalogObservers.syncAll()
    }

    private suspend fun restoreWorkflows(): ConfirmedWorkflowResources? =
        try {
            workflowWrites.await()
            cache?.loadWorkflowResources()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w("ArtifactCatalog", "Could not read workflow resources")
            null
        }

    fun directoryChanged() {
        if (activeCatalogState.query.filter != ArtifactFilter.Favorites) readCatalog()
    }

    private fun readCatalog(append: Boolean = false, debounce: Boolean = false) {
        val current = activeCatalogState
        if (!isAuthorized() || !catalogVisible || !foreground) return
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
        // A queued refresh only rechecks the displayed range. Keep the failed tail until
        // its cursor changes or a later trigger retries it.
        val pageFailure =
            current.failedRead.takeIf {
                catalogRefresh.pending && it == ArtifactCatalogFailure.More
            }
        val failedCursor = if (pageFailure != null) current.page?.nextCursor else null
        cancelCatalogRead()
        val startedAt = wallMillis()
        val initialReadRound =
            if (current.catalog == null)
                ArtifactCatalogReadRound(markContentReadStart(snapshotClock))
            else null
        updateCatalog {
            it.copy(
                failedRead = pageFailure,
                reading = catalogRead(append, threadId, current.catalog, startedAt),
                initialReadRound = initialReadRound,
            )
        }
        catalogJob = viewModelScope.launch {
            if (debounce) delay(ArtifactCatalogSearchDebounceMillis)
            if (!isAuthorized()) return@launch
            var base = current.catalog
            if (base == null && threadId != null && cache != null) {
                base = restoreCatalog(threadId)
                currentCoroutineContext().ensureActive()
                if (!isAuthorized()) return@launch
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
                val fresh = loadPages(query, cursor, targetSize, stopBefore = failedCursor)
                val snapshot =
                    if (append) {
                        // Reading Favorites can redact a row in the confirmed prefix.
                        val confirmed = checkNotNull(activeCatalogState.catalog)
                        confirmed.copy(page = confirmed.page.append(fresh))
                    } else ConfirmedArtifactCatalog(fresh, wallMillis())
                currentCoroutineContext().ensureActive()
                if (!isAuthorized()) return@launch
                if (threadId != null && cache != null) {
                    val appendedTo = base.takeIf { append }
                    catalogWrites.save(threadId) {
                        cache.saveArtifactCatalog(threadId, snapshot, appendedTo)
                    }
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
                val recoveredChat = threadId != null && catalogMissingChats.remove(threadId)
                val recoveredWorkspace = workspaceCatalogDenied
                workspaceCatalogDenied = false
                activeCatalogState =
                    activeCatalogState.copy(
                        catalog = snapshot,
                        failedRead = pageFailure.takeIf { fresh.nextCursor == failedCursor },
                        refreshFailure = null,
                        reading = null,
                        initialReadRound = null,
                    )
                if (recoveredChat || recoveredWorkspace) {
                    syncAll()
                } else {
                    catalogObservers.sync(query)
                }
                if (!append) search?.catalogRefreshed(query)
                actions.pageLoaded(fresh, query.filter == ArtifactFilter.Favorites)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val resolved = problem(error)
                if (!isAuthorized() && resolved != ArtifactProblem.Denied) return@launch
                if (resolved == ArtifactProblem.Denied || error.isWorkspaceSessionFailure()) {
                    catalogRefresh.clear()
                }
                // Defer only refresh feedback. Page failures and eviction take effect immediately.
                if (!catalogRefresh.pending || append || resolved == ArtifactProblem.Missing) {
                    failCatalog(query, append, resolved)
                }
            }
            if (isActive && catalogRefresh.pending) {
                // An append must finish before we refresh the full displayed range.
                catalogJob = null
                readCatalog()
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
                failedRead = if (refreshFailure != null) it.failedRead ?: failure else failure,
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

        val activeCatalogMatches = activeCatalogState.query.chatThreadId == threadId
        val evictActiveByCatalog = activeCatalogMatches && catalogVisible
        val effectiveFailure =
            if (workspaceCatalogDenied) ArtifactCatalogFailure.Denied else failure

        previewStore.evictForChat(threadId, evictActiveByCatalog)

        deleteCachedResources(threadId)
        if (activeCatalogMatches) {
            cancelCatalogRead()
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

    fun evictDeniedCatalogs() = resources.denyAccess()

    private fun evictDeniedCatalog() {
        workspaceCatalogDenied = true
        cancelCatalogRead()
        relatedRefresh.cancel()
        workflowRefresh.cancel()
        previewStore.evictDenied()
        catalogs.clear()
        relatedChatsCache.clear()
        workspaceWorkflows = null
        workspaceWorkflowsConfirmedOrder = -1L
        workspaceWorkflowsDenied = true
        workflowRevision++
        thumbnails.evictAll()
        thumbnailRevision++
        deleteCachedResources(null)
        cache?.let { store -> workflowWrites.withdraw { store.saveWorkflowResources(null) } }
        activeCatalogState =
            ArtifactCatalogState(
                query = activeCatalogState.query,
                failedRead = ArtifactCatalogFailure.Denied,
            )
        syncAll()
        search?.evictDeniedArtifacts()
    }

    private fun deleteCachedResources(threadId: String?) {
        val store = cache ?: return
        catalogWrites.withdraw(threadId) { store.deleteArtifactCatalog(threadId) }
        relatedWrites.withdraw(threadId) { store.deleteRelatedResources(threadId) }
    }

    private suspend fun restoreCatalog(threadId: String): ConfirmedArtifactCatalog? {
        return try {
            catalogWrites.await(threadId)
            cache?.loadArtifactCatalog(threadId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w("ArtifactCatalog", "Could not read the confirmed chat artifact catalog")
            null
        }
    }

    internal suspend fun readPage(
        query: ArtifactQuery,
        cursor: String?,
        forPreview: Boolean,
    ): ArtifactPage {
        val page =
            retryArtifactOperation(
                canRetry = ::isAuthorized,
                // Appends and preview paging cannot revalidate the beginning of the catalog.
                refresh = catalogRefresh.takeIf { !forPreview && cursor == null },
            ) {
                service.page(query, cursor)
            }
        currentCoroutineContext().ensureActive()
        if (!isAuthorized()) throw CancellationException()
        // A preview can page independently and a later page in a catalog refresh can fail.
        // Revoke access as soon as this response confirms it.
        if (query.filter == ArtifactFilter.Favorites) {
            actions.invalidateUnavailableFavorites(page, refreshed = if (forPreview) null else this)
        }
        return page
    }

    private suspend fun loadPages(
        query: ArtifactQuery,
        cursor: String?,
        targetSize: Int,
        stopBefore: String?,
    ): ArtifactPage {
        val items = LinkedHashMap<String, ArtifactItem>()
        val visited = mutableSetOf<String?>()
        var next = cursor
        while (isAuthorized()) {
            if (!visited.add(next)) throw ApiFailure.IncompatibleResponse()
            val page = readPage(query, next, forPreview = false)
            page.items.forEach { items.putIfAbsent(it.id, it) }
            next = page.nextCursor
            // A filtered Favorites page can lose matches without moving its cursor.
            if (next == null || next == stopBefore || items.size >= maxOf(1, targetSize)) break
        }
        return ArtifactPage(items.values.toList(), next)
    }

    private fun problem(error: Exception): ArtifactProblem {
        handleSessionFailure(error)
        return artifactProblem(error)
    }

    fun handleSessionFailure(error: Exception) {
        if (error.isWorkspaceSessionFailure()) sessionFailure(error)
    }

    fun linkEditor(source: ArtifactLinkSource): ArtifactLinkEditor = linkEditors.editor(source)
}

/** A reconnect can be coalesced with a rate-limited read. A concrete change still needs a read. */
internal class PendingArtifactRefresh {
    private enum class Reason {
        Resync,
        Change,
    }

    private var reason: Reason? = null
    val pending: Boolean
        get() = reason != null

    fun request(changed: Boolean) {
        if (changed) reason = Reason.Change else if (!pending) reason = Reason.Resync
    }

    fun discardResync() {
        if (reason == Reason.Resync) clear()
    }

    fun clear() {
        reason = null
    }
}

/** Coalesces invalidations into one follow-up for the current resource scope. */
private class ResourceRefresh(
    private val scope: CoroutineScope,
    private val canContinue: () -> Boolean,
    private vararg val sources: PendingArtifactRefresh,
) {
    private var job: Job? = null

    val hasPending: Boolean
        get() = sources.any { it.pending } && job?.isActive == true && canContinue()

    fun request(changed: Boolean, read: suspend () -> Unit) {
        if (!canContinue()) return
        if (job?.isActive == true) {
            sources.forEach { it.request(changed) }
            return
        }
        val refresh =
            scope.launch(start = CoroutineStart.LAZY) {
                do {
                    read()
                } while (isActive && hasPending)
            }
        job = refresh
        refresh.start()
    }

    fun discardPending() {
        sources.forEach { it.clear() }
    }

    fun cancel() {
        job?.cancel()
        job = null
        discardPending()
    }
}

/** Serializes saves per dataset while admitting withdrawals before retirement can drop them. */
private class ResourceWriteQueue(
    private val scope: CoroutineScope,
    private val isAuthorized: () -> Boolean,
    private val isCleared: () -> Boolean,
    private val logMessage: String,
) {
    private class PendingSave(val threadId: String?, val job: Job)

    private val saves = mutableListOf<PendingSave>()
    private val withdrawals = mutableListOf<Job>()

    private fun prune() {
        saves.removeAll { it.job.isCompleted }
        withdrawals.removeAll { it.isCompleted }
    }

    private fun PendingSave.matches(threadId: String?) =
        threadId == null || this.threadId == null || this.threadId == threadId

    fun save(threadId: String? = null, write: suspend () -> Unit): Job? {
        prune()
        if (!isAuthorized()) return null
        val previous = saves.filter { it.matches(threadId) }.map { it.job } + withdrawals
        lateinit var entry: PendingSave
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    for (prior in previous) prior.join()
                    if (!isAuthorized()) return@launch
                    write()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Log.w("ArtifactCatalog", logMessage)
                } finally {
                    saves.remove(entry)
                }
            }
        entry = PendingSave(threadId, job)
        saves.add(entry)
        job.start()
        return job
    }

    fun withdraw(threadId: String? = null, write: suspend () -> Unit): Job? {
        prune()
        if (isCleared() || !scope.isActive) return null
        val iterator = saves.iterator()
        while (iterator.hasNext()) {
            val pending = iterator.next()
            if (pending.matches(threadId)) {
                iterator.remove()
                pending.job.cancel()
            }
        }
        val job =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    withContext(NonCancellable) {
                        try {
                            write()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Log.w("ArtifactCatalog", logMessage)
                        }
                    }
                } finally {
                    withdrawals.remove(coroutineContext[Job])
                }
            }
        if (!job.isCompleted) withdrawals.add(job)
        return job
    }

    suspend fun await(threadId: String? = null) {
        while (true) {
            prune()
            val pending = saves.filter { it.matches(threadId) }.map { it.job } + withdrawals
            if (pending.isEmpty()) return
            for (job in pending) job.join()
        }
    }
}

fun artifactProblem(error: Exception): ArtifactProblem =
    error.artifactHttpStatus?.let(::artifactHttpProblem)
        ?: when (error) {
            is ChatAttachmentAccessLost -> artifactHttpProblem(error.rejection.status)
            is ResponseLimitExceeded -> ArtifactProblem.Unsupported
            is ApiFailure.Network,
            is IOException -> ArtifactProblem.Temporary
            else -> ArtifactProblem.Unavailable
        }

internal suspend fun <T> retryArtifactOperation(
    canRetry: () -> Boolean = { true },
    refresh: PendingArtifactRefresh? = null,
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
            refresh?.clear()
            try {
                completed = Result.success(operation(remainingRetries))
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (remainingRetries == 0 && error.artifactHttpStatus == 429) {
                    currentCoroutineContext().ensureActive()
                    refresh?.discardResync()
                }
                lastError = error
                error
            }
        }
    if (failure != null) throw failure
    return (completed ?: throw checkNotNull(lastError)).getOrThrow()
}

private fun ConfirmedRelatedChatRead?.unavailableIds(): Set<String> =
    if (this == null || items.none { !it.available }) emptySet()
    else buildSet { for (item in items) if (!item.available) add(item.threadId) }

fun <K, V> LinkedHashMap<K, V>.peekKey(key: K): V? = entries.firstOrNull { it.key == key }?.value

private fun <K, V> LinkedHashMap<K, V>.remember(
    key: K,
    value: V,
    capacity: Int,
    retain: (K) -> Boolean = { false },
) {
    this[key] = value
    if (size > capacity) remove(keys.firstOrNull { !retain(it) } ?: keys.first())
}
