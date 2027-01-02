package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.artifacts.ArtifactCatalogSearch
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.artifactHttpProblem
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.connectors.ConnectorCatalog
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorReadFailure
import ai.okou.android.connectors.ConnectorSavedAccount
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.markContentReadStart
import ai.okou.android.remotedevices.ComputerCatalogItem
import ai.okou.android.remotedevices.ComputersCatalogSections
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceHostPresence
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.state.WorkflowScope
import ai.okou.android.workflows.WorkflowCatalogItem
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import ai.okou.android.workflows.WorkflowVisibility
import ai.okou.android.workflows.matches
import ai.okou.android.workflows.workflowDisplayTitle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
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

internal fun WorkflowState.searchCatalog(
    keyword: String,
): SearchRead<SearchWorkflowHit> {
    val rows =
        catalog
            ?: return when {
                catalogRefreshing || catalogFailure == null -> SearchRead.Loading
                catalogFailure == WorkflowReadFailure.Unavailable -> SearchRead.AccessLost
                else -> SearchRead.Failed
            }
    val (privateMatches, sharedMatches) =
        rows
            .filter { it.matches(WorkflowScope.All, keyword) }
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

internal fun ConnectorUiState.searchCatalog(
    catalog: ConnectorCatalog,
): SearchRead<SearchConnectorHit> {
    val sections = catalog.sections
    if (sections == null || sections.isEmpty) {
        if (catalog.pending) return SearchRead.Loading
        if (catalog.failure == ConnectorReadFailure.Unavailable) return SearchRead.AccessLost
        if (catalog.failure != null) return SearchRead.Failed
        if (sections == null) return SearchRead.Loading
    }
    return SearchRead.Ready(
        (sections.connected + sections.discover).map {
            SearchConnectorHit(it, accountsFor(it.target))
        },
        refresh =
            when {
                catalog.pending || catalog.startedAt != null -> SearchRefresh.Reading
                catalog.failure != null -> SearchRefresh.Failed
                else -> SearchRefresh.Idle
            },
    )
}

internal data class SearchComputerHit(
    val device: ComputerCatalogItem,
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
    sections: ComputersCatalogSections?,
): SearchRead<SearchComputerHit> {
    if (sections == null)
        return when {
            directoryRefreshing || directoryFailure == null -> SearchRead.Loading
            directoryFailure == RemoteDeviceReadFailure.Unavailable -> SearchRead.AccessLost
            else -> SearchRead.Failed
        }
    val matches =
        (sections.mine + sections.shared).map { device ->
            SearchComputerHit(
                device = device,
                presence = (device as? RemoteDeviceItem)?.let(::presenceFor),
            )
        }
    return SearchRead.Ready(
        matches,
        refresh =
            when {
                directoryRefreshing -> SearchRefresh.Reading
                directoryFailure != null -> SearchRefresh.Failed
                devices == null -> SearchRefresh.Reading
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
    suspend fun searchMessages(keyword: String): List<SearchMessageHit>

    suspend fun searchArtifacts(query: ArtifactQuery): SearchArtifactPage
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
)

class WorkspaceSearchModel
internal constructor(
    private val service: WorkspaceSearchService,
    private val identity: WorkspaceIdentity,
    private val recents: SearchRecentChatsStore?,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val matchesArtifact: (id: String, keyword: String) -> Boolean,
    private val onCatalogDenied: (() -> Unit)? = null,
) : ViewModel(), ArtifactCatalogSearch {
    private val mutable = MutableStateFlow(WorkspaceSearchResults())
    internal val results = mutable.asStateFlow()
    internal val recentlyOpened =
        (recents?.observe(identity) ?: emptyFlow())
            .catch { error -> if (error !is IOException) throw error }
            .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())
    private val searches = mutableMapOf<WorkspaceSearchType, Job>()
    // An individual withdrawal can reach Search before the directory is replaced.
    private val withdrawnArtifacts = mutableSetOf<String>()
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
    ) {
        if (!authorized()) return
        val previousType = visibleType.value
        if (mutable.value.keyword != keyword) {
            searches.values.forEach { it.cancel() }
            searches.clear()
            withdrawnArtifacts.clear()
            mutable.value = WorkspaceSearchResults(keyword)
        }
        if (!artifactsAvailable) clearArtifacts(SearchRead.Scheduled)
        visibleType.value = type.takeIf { visible && keyword.isNotEmpty() }
        if (visibleType.value == null) return
        if (type.includes(WorkspaceSearchType.Messages)) {
            request(
                WorkspaceSearchType.Messages,
                refresh = previousType?.includes(WorkspaceSearchType.Messages) != true,
                inScope = { it.includes(WorkspaceSearchType.Messages) },
                read = { SearchRead.Ready(service.searchMessages(keyword)) },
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

    fun directoryChanged() {
        // A favorites-only publication may still contain a previously withdrawn match.
        withdrawnArtifacts.retainAll { matchesArtifact(it, mutable.value.keyword) }
        refreshArtifacts()
    }

    override fun catalogRefreshed(query: ArtifactQuery) {
        // A directory refresh can span multiple pages. All needs its own first page and cursor.
        if (query == ArtifactQuery(keyword = mutable.value.keyword)) refreshArtifacts()
    }

    override fun evictDeniedArtifacts() {
        clearArtifacts(SearchRead.AccessLost)
    }

    override fun artifactsUnavailable(ids: Set<String>) {
        if (WorkspaceSearchType.Artifacts !in searches) return
        withdrawnArtifacts += ids
        refreshArtifacts()
    }

    private fun refreshArtifacts() {
        val current = mutable.value
        val read = current.artifacts
        // A new keyword still has its original typing deadline and will read the latest directory.
        if (read == SearchRead.Scheduled) return
        searches.remove(WorkspaceSearchType.Artifacts)?.cancel() ?: return
        if (read is SearchRead.Ready) {
            val retained =
                read.rows.filter {
                    it.id !in withdrawnArtifacts && matchesArtifact(it.id, current.keyword)
                }
            if (retained.size != read.rows.size) {
                mutable.value =
                    current.copy(
                        artifacts = SearchRead.Ready(retained, refresh = SearchRefresh.Scheduled),
                        artifactsReadStartedAt = null,
                    )
            }
        }
        requestArtifacts(current.keyword, debounce = false)
    }

    private fun clearArtifacts(result: SearchRead<Nothing>) {
        searches.remove(WorkspaceSearchType.Artifacts)?.cancel()
        withdrawnArtifacts.clear()
        mutable.value = mutable.value.copy(artifacts = result, artifactsReadStartedAt = null)
    }

    private fun requestArtifacts(
        keyword: String,
        retry: Boolean = false,
        debounce: Boolean = true,
    ) {
        request(
            WorkspaceSearchType.Artifacts,
            refresh = retry && mutable.value.artifacts.hasFailure,
            debounce = debounce,
            inScope = { it == WorkspaceSearchType.All },
            read = {
                // Exclude withdrawals before the directory computes the page boundary and cursor.
                val query =
                    ArtifactQuery(keyword = keyword, excludedIds = withdrawnArtifacts.toSet())
                val page = service.searchArtifacts(query)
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
        debounce: Boolean = true,
        inScope: (WorkspaceSearchType) -> Boolean,
        read: suspend () -> SearchRead.Ready<T>,
        publish: (WorkspaceSearchResults, SearchRead<T>, TimeMark?) -> WorkspaceSearchResults,
    ) {
        if (searches[type]?.let { it.isActive || !refresh } == true) return
        mutable.value = publish(mutable.value, SearchRead.Scheduled, null)
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                if (debounce) delay(SearchDebounceMillis)
                readSearch(type, inScope, read) { result, startedAt ->
                    mutable.value = publish(mutable.value, result, startedAt)
                }
            }
        // An immediate read may synchronously deny access and remove its own job.
        searches[type] = job
        job.start()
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
