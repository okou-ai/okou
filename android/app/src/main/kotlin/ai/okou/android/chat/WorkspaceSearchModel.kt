package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.artifactHttpProblem
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorReadFailure
import ai.okou.android.connectors.ConnectorSavedAccount
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.connectors.toConnectorEntry
import ai.okou.android.markContentReadStart
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceHostPresence
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.workflows.WorkflowCatalogItem
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import ai.okou.android.workflows.WorkflowVisibility
import ai.okou.android.workflows.workflowDisplayTitle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.util.Locale
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal const val RecentSearchChatLimit = 8
internal const val GroupedSearchResultLimit = 2
private const val SearchDebounceMillis = 300L

/** The page's categories, in the order its chips show them. */
internal enum class WorkspaceSearchType {
    All,
    Chats,
    Messages,
    Workflows,
    Artifacts,
    Connectors,
    Computers;

    fun includes(type: WorkspaceSearchType) = this == All || this == type
}

data class SearchMessageHit(
    val threadId: String,
    val seqId: Long,
    val content: String,
    val ranges: List<IntRange>,
    // Navigation uses the indexed source, while ranges describe the readable excerpt.
    internal val sourceRange: IntRange? = ranges.minByOrNull { it.first },
    val sentAt: Long? = null,
)

internal data class SearchMessageAnchor(val sequence: Long, val range: IntRange?)

data class SearchWorkflowHit(
    val id: String,
    val name: String,
    val displayName: String?,
    val description: String?,
    val canUse: Boolean,
    internal val personal: Boolean = false,
) {
    internal val title
        get() = workflowDisplayTitle(name, displayName)

    internal fun matches(keyword: String) =
        title.contains(keyword, ignoreCase = true) ||
            "/$name".contains(keyword, ignoreCase = true) ||
            description?.contains(keyword, ignoreCase = true) == true
}

private fun WorkflowCatalogItem.toSearchHit() =
    SearchWorkflowHit(
        id,
        name,
        displayName,
        description,
        canUse,
        personal = visibility == WorkflowVisibility.Private,
    )

internal fun WorkflowState.searchCatalog(keyword: String): SearchRead<SearchWorkflowHit> {
    val rows =
        catalog
            ?: return when {
                catalogRefreshing || catalogFailure == null -> SearchRead.Loading
                catalogFailure == WorkflowReadFailure.Unavailable -> SearchRead.AccessLost
                else -> SearchRead.Failed
            }
    val (privateMatches, sharedMatches) =
        rows
            .filter { summary -> summary.toSearchHit().matches(keyword) }
            .partition { it.visibility == WorkflowVisibility.Private }
    val matches = (privateMatches + sharedMatches).map(WorkflowCatalogItem::toSearchHit)
    return SearchRead.Ready(
        matches,
        refresh =
            when {
                catalogRefreshing -> SearchRefresh.Reading
                catalogFailure != null -> SearchRefresh.Failed
                else -> SearchRefresh.Idle
            },
    )
}

internal data class SearchConnectorHit(
    val entry: ConnectorEntry,
    val accounts: List<ConnectorSavedAccount> = emptyList(),
) {
    val target: ConnectorTarget
        get() = entry.target

    val slug: String
        get() = entry.slug

    val name: String
        get() = entry.name
}

internal fun ConnectorUiState.searchCatalog(keyword: String): SearchRead<SearchConnectorHit> {
    val browseFilter = ConnectorBrowseFilter.of(keyword, null)
    val discoveryRead = matches?.takeIf { it.filter == browseFilter }?.entries ?: ConnectorRead()
    val connectedRead = connected
    val customRead = customConnectors
    if (
        connectedRead.failure == ConnectorReadFailure.Unavailable &&
            discoveryRead.failure == ConnectorReadFailure.Unavailable &&
            customRead.failure == ConnectorReadFailure.Unavailable
    ) {
        return SearchRead.AccessLost
    }
    val connectedData = connectedRead.data
    val discoveryEntries = discoveryRead.data?.entries
    val customEntries = userCustomConnectors
    val bySlug = discoveryEntries.orEmpty().associateBy { it.slug }
    val connectedHits =
        visibleConnected
            ?.mapNotNull { (target, service) ->
                val entry =
                    when (target) {
                        is ConnectorTarget.Builtin ->
                            bySlug[target.slug]?.copy(icon = service.entry.icon) ?: service.entry
                        is ConnectorTarget.Custom -> service.entry
                    }
                val serviceAccounts = accountsFor(target)
                val matched =
                    (target is ConnectorTarget.Builtin && target.slug in bySlug) ||
                        entry.matches(keyword) ||
                        serviceAccounts.any { it.matches(keyword) }
                if (matched) SearchConnectorHit(entry, serviceAccounts) else null
            }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            .orEmpty()
    val connectedTargets = connectedHits.mapTo(mutableSetOf()) { it.target }
    val customDiscoveryHits =
        customEntries
            ?.map(CustomConnectorDefinition::toConnectorEntry)
            ?.filter { it.target !in connectedTargets && it.matches(keyword) }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            ?.map { SearchConnectorHit(it, accountsFor(it.target)) }
            .orEmpty()
    val discoveryHits =
        discoveryEntries
            ?.filterNot { it.target in connectedTargets }
            ?.map { SearchConnectorHit(it, accountsFor(it.target)) }
            .orEmpty()
    val combined = connectedHits + customDiscoveryHits + discoveryHits
    val discoveryPending = discoveryEntries == null && discoveryRead.failure == null
    val connectedPending = connectedData == null && connectedRead.failure == null
    val customPending = customEntries == null && customRead.failure == null
    if (combined.isEmpty()) {
        if (discoveryPending || connectedPending || customPending) return SearchRead.Loading
        if (
            connectedRead.failure != null ||
                discoveryRead.failure != null ||
                customRead.failure != null
        ) {
            return if (
                connectedRead.failure == ConnectorReadFailure.Unavailable ||
                    discoveryRead.failure == ConnectorReadFailure.Unavailable ||
                    customRead.failure == ConnectorReadFailure.Unavailable
            ) {
                SearchRead.AccessLost
            } else {
                SearchRead.Failed
            }
        }
    }
    val refresh =
        when {
            discoveryPending ||
                connectedPending ||
                customPending ||
                discoveryRead.startedAt != null ||
                connectedRead.startedAt != null ||
                customRead.startedAt != null -> SearchRefresh.Reading
            connectedRead.failure != null ||
                discoveryRead.failure != null ||
                customRead.failure != null -> SearchRefresh.Failed
            else -> SearchRefresh.Idle
        }
    return SearchRead.Ready(combined, refresh = refresh)
}

internal data class SearchComputerHit(
    val device: RemoteDeviceItem,
    val presence: RemoteDeviceHostPresence? = null,
) {
    val id: String
        get() = device.id

    val displayName: String
        get() = device.displayName

    val sharedWithMe: Boolean
        get() = device.sharedWithMe
}

internal fun RemoteDeviceDirectoryUiState.searchCatalog(
    keyword: String,
): SearchRead<SearchComputerHit> {
    val rows =
        devices
            ?: return when {
                directoryRefreshing || directoryFailure == null -> SearchRead.Loading
                directoryFailure == RemoteDeviceReadFailure.Unavailable -> SearchRead.AccessLost
                else -> SearchRead.Failed
            }
    val (ownedMatches, sharedMatches) =
        rows.filter { it.matchesSearch(keyword) }.partition { !it.sharedWithMe }
    val matches =
        (ownedMatches + sharedMatches).map { device ->
            SearchComputerHit(
                device = device,
                presence = if (device.sharedWithMe) null else presenceFor(device),
            )
        }
    return SearchRead.Ready(
        matches,
        refresh =
            when {
                directoryRefreshing -> SearchRefresh.Reading
                directoryFailure != null -> SearchRefresh.Failed
                else -> SearchRefresh.Idle
            },
    )
}

data class SearchArtifactHit(
    val id: String,
    val title: String,
    val kind: ArtifactKind,
    val thumbnail: String? = null,
)

data class SearchArtifactPage(val hits: List<SearchArtifactHit>, val nextCursor: String?)

interface WorkspaceSearchService {
    suspend fun searchMessages(keyword: String, htmlPreviewEnabled: Boolean): List<SearchMessageHit>

    suspend fun searchArtifacts(keyword: String): SearchArtifactPage
}

internal sealed interface SearchRead<out T> {
    data object Scheduled : SearchRead<Nothing>

    data object Loading : SearchRead<Nothing>

    data object Retrying : SearchRead<Nothing>

    data object Failed : SearchRead<Nothing>

    data object AccessLost : SearchRead<Nothing>

    data class Ready<T>(
        val rows: List<T>,
        val nextCursor: String? = null,
        val refresh: SearchRefresh = SearchRefresh.Idle,
    ) : SearchRead<T>
}

internal enum class SearchRefresh {
    Idle,
    Scheduled,
    Reading,
    Failed,
}

internal val SearchRead<*>?.hasFailure: Boolean
    get() =
        when (this) {
            SearchRead.Failed,
            SearchRead.AccessLost -> true
            is SearchRead.Ready -> refresh == SearchRefresh.Failed
            else -> false
        }

private fun <T> SearchRead<T>.updated(read: SearchRead<T>): SearchRead<T> =
    when {
        this !is SearchRead.Ready -> read
        read == SearchRead.Scheduled -> copy(refresh = SearchRefresh.Scheduled)
        read == SearchRead.Loading -> copy(refresh = SearchRefresh.Reading)
        read == SearchRead.Retrying -> this
        read == SearchRead.Failed -> copy(refresh = SearchRefresh.Failed)
        else -> read
    }

internal data class WorkspaceSearchResults(
    val keyword: String = "",
    val messages: SearchRead<SearchMessageHit> = SearchRead.Scheduled,
    val artifacts: SearchRead<SearchArtifactHit> = SearchRead.Scheduled,
    val messagesReadStartedAt: TimeMark? = null,
    val artifactsReadStartedAt: TimeMark? = null,
    val htmlPreviewEnabled: Boolean = false,
)

class WorkspaceSearchModel
internal constructor(
    private val service: WorkspaceSearchService,
    private val identity: WorkspaceIdentity,
    private val recents: SearchRecentChatsStore?,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val onCatalogDenied: (() -> Unit)? = null,
) : ViewModel() {
    private val mutable = MutableStateFlow(WorkspaceSearchResults())
    internal val results = mutable.asStateFlow()
    internal val recentlyOpened =
        (recents?.observe(identity) ?: emptyFlow())
            .catch { error -> if (error !is IOException) throw error }
            .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())
    private val searches = mutableMapOf<WorkspaceSearchType, Job>()
    private val visibleType = MutableStateFlow<WorkspaceSearchType?>(null)

    internal fun opened(chat: ConfirmedChat) {
        val store = recents ?: return
        if (chat.archived || !authorized()) return
        viewModelScope.launch {
            try {
                store.record(identity, chat.id)
            } catch (_: IOException) {
                // The last confirmed visit list and recent-chat fallback remain usable.
            }
        }
    }

    internal fun update(
        keyword: String,
        type: WorkspaceSearchType,
        artifactsAvailable: Boolean = false,
        visible: Boolean = true,
        htmlPreviewEnabled: Boolean = false,
    ) {
        if (!authorized()) return
        val previousType = visibleType.value
        if (mutable.value.keyword != keyword) {
            searches.values.forEach { it.cancel() }
            searches.clear()
            mutable.value = WorkspaceSearchResults(keyword, htmlPreviewEnabled = htmlPreviewEnabled)
        } else if (mutable.value.htmlPreviewEnabled != htmlPreviewEnabled) {
            searches.remove(WorkspaceSearchType.Messages)?.cancel()
            mutable.value =
                mutable.value.copy(
                    htmlPreviewEnabled = htmlPreviewEnabled,
                    messages = SearchRead.Scheduled,
                    messagesReadStartedAt = null,
                )
        }
        if (!artifactsAvailable) clearArtifacts(SearchRead.Scheduled)
        visibleType.value = type.takeIf { visible && keyword.isNotEmpty() }
        if (visibleType.value == null) return
        if (type.includes(WorkspaceSearchType.Messages)) {
            request(
                WorkspaceSearchType.Messages,
                refresh = previousType?.includes(WorkspaceSearchType.Messages) != true,
                inScope = { it.includes(WorkspaceSearchType.Messages) },
                read = { SearchRead.Ready(service.searchMessages(keyword, htmlPreviewEnabled)) },
            ) { state, read, startedAt ->
                state.copy(
                    messages = state.messages.updated(read),
                    messagesReadStartedAt = startedAt,
                )
            }
        }
        if (artifactsAvailable && type == WorkspaceSearchType.All) {
            requestArtifacts(keyword, retry = previousType != WorkspaceSearchType.All)
        }
    }

    internal fun pauseReads() {
        visibleType.value = null
    }

    internal fun catalogRefreshed(query: ArtifactQuery) {
        val keyword = mutable.value.keyword
        if (query != ArtifactQuery(keyword = keyword) || WorkspaceSearchType.Artifacts !in searches)
            return
        // A directory refresh can span multiple pages. All needs its own first page and cursor.
        clearArtifacts(SearchRead.Scheduled)
        if (visibleType.value == WorkspaceSearchType.All) requestArtifacts(keyword, retry = false)
    }

    internal fun evictDeniedArtifacts() {
        clearArtifacts(SearchRead.AccessLost)
    }

    internal fun artifactsUnavailable(ids: Set<String>) {
        val current = mutable.value
        val read = current.artifacts
        if (read is SearchRead.Ready) {
            mutable.value =
                current.copy(artifacts = read.copy(rows = read.rows.filterNot { it.id in ids }))
        }
        if (searches[WorkspaceSearchType.Artifacts]?.isActive == true) {
            searches.remove(WorkspaceSearchType.Artifacts)?.cancel()
            if (visibleType.value == WorkspaceSearchType.All)
                requestArtifacts(current.keyword, retry = false)
        }
    }

    private fun clearArtifacts(result: SearchRead<Nothing>) {
        searches.remove(WorkspaceSearchType.Artifacts)?.cancel()
        mutable.value = mutable.value.copy(artifacts = result, artifactsReadStartedAt = null)
    }

    private fun requestArtifacts(keyword: String, retry: Boolean) {
        request(
            WorkspaceSearchType.Artifacts,
            refresh = retry && mutable.value.artifacts.hasFailure,
            inScope = { it == WorkspaceSearchType.All },
            read = {
                val page = service.searchArtifacts(keyword)
                SearchRead.Ready(page.hits.distinctBy { it.id }, page.nextCursor)
            },
        ) { state, read, startedAt ->
            state.copy(
                artifacts = state.artifacts.updated(read),
                artifactsReadStartedAt = startedAt,
            )
        }
    }

    private fun <T> request(
        type: WorkspaceSearchType,
        refresh: Boolean,
        inScope: (WorkspaceSearchType) -> Boolean,
        read: suspend () -> SearchRead.Ready<T>,
        publish: (WorkspaceSearchResults, SearchRead<T>, TimeMark?) -> WorkspaceSearchResults,
    ) {
        if (searches[type]?.let { it.isActive || !refresh } == true) return
        mutable.value = publish(mutable.value, SearchRead.Scheduled, null)
        searches[type] = viewModelScope.launch {
            delay(SearchDebounceMillis)
            readSearch(type, inScope, read) { result, startedAt ->
                mutable.value = publish(mutable.value, result, startedAt)
            }
        }
    }

    private suspend fun <T> readSearch(
        type: WorkspaceSearchType,
        inScope: (WorkspaceSearchType) -> Boolean,
        read: suspend () -> SearchRead.Ready<T>,
        publish: (SearchRead<T>, TimeMark?) -> Unit,
    ) {
        val context = currentCoroutineContext()
        var startedAt: TimeMark? = null
        val failure =
            retryBoundedRead(
                canRead = authorized,
                retryDelay = { error, retries -> error.boundedApiRetryDelayMillis(retries) },
                awaitRetry = { wait, _ ->
                    if (authorized()) publish(SearchRead.Retrying, startedAt)
                    delay(wait)
                },
            ) {
                visibleType.first { it != null && inScope(it) }
                context.ensureActive()
                if (!authorized()) return@retryBoundedRead null
                if (startedAt == null) {
                    startedAt = markContentReadStart()
                    publish(SearchRead.Loading, startedAt)
                }
                try {
                    val result = read()
                    context.ensureActive()
                    if (authorized()) publish(result, null)
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    context.ensureActive()
                    if (!authorized()) return@retryBoundedRead null
                    if (error.isWorkspaceSessionFailure()) {
                        onFailure(error)
                    } else if (
                        type == WorkspaceSearchType.Artifacts &&
                            error is ApiFailure.Http &&
                            artifactHttpProblem(error.status) == ArtifactProblem.Denied
                    ) {
                        onCatalogDenied?.invoke() ?: evictDeniedArtifacts()
                        return@retryBoundedRead null
                    }
                    error
                }
            }
        if (failure != null && authorized()) {
            publish(
                if (failure.isAuthorizationLostFailure()) {
                    SearchRead.AccessLost
                } else {
                    SearchRead.Failed
                },
                null,
            )
        }
    }
}
