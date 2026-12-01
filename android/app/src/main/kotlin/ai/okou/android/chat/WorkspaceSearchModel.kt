package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.generated.WorkflowSummary
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.markContentReadStart
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import ai.okou.android.workflows.workflowDisplayTitle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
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
internal const val GroupedSearchResultLimit = 3
private const val SearchDebounceMillis = 300L

internal enum class WorkspaceSearchType {
    All,
    Chats,
    Messages,
    Workflows,
    Artifacts;

    fun includes(type: WorkspaceSearchType) = this == All || this == type
}

data class SearchMessageHit(
    val threadId: String,
    val seqId: Long,
    val content: String,
    val ranges: List<IntRange>,
    // Navigation uses the indexed source, while ranges describe the readable excerpt.
    internal val sourceRange: IntRange? = ranges.minByOrNull { it.first },
)

internal data class SearchMessageAnchor(val sequence: Long, val range: IntRange?)

data class SearchWorkflowHit(
    val id: String,
    val name: String,
    val displayName: String?,
    val description: String?,
    val canUse: Boolean,
) {
    internal val title
        get() = workflowDisplayTitle(name, displayName)

    internal fun matches(keyword: String) =
        title.contains(keyword, ignoreCase = true) ||
            "/$name".contains(keyword, ignoreCase = true) ||
            description?.contains(keyword, ignoreCase = true) == true
}

private fun WorkflowSummary.toSearchHit() =
    SearchWorkflowHit(id, name, displayName, description, shadowedBy == null)

internal fun WorkflowState.searchWorkflowById(id: String): SearchWorkflowHit? =
    catalog?.firstOrNull { it.id == id }?.toSearchHit()

internal fun WorkflowState.searchCatalog(keyword: String): SearchRead<SearchWorkflowHit> {
    val rows =
        catalog
            ?: return when {
                catalogRefreshing || catalogFailure == null -> SearchRead.Loading
                catalogFailure == WorkflowReadFailure.Unavailable -> SearchRead.AccessLost
                else -> SearchRead.Failed
            }
    val matches = rows.mapNotNull { it.toSearchHit().takeIf { hit -> hit.matches(keyword) } }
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

data class SearchArtifactHit(
    val id: String,
    val title: String,
    val kind: ArtifactKind,
    val thumbnail: String? = null,
)

data class SearchArtifactPage(val hits: List<SearchArtifactHit>, val nextCursor: String?)

interface WorkspaceSearchService {
    suspend fun searchMessages(keyword: String): List<SearchMessageHit>

    suspend fun searchArtifacts(keyword: String, cursor: String?): SearchArtifactPage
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
    val artifactPaging: ArtifactSearchPaging = ArtifactSearchPaging.Idle,
    val messagesReadStartedAt: TimeMark? = null,
    val artifactsReadStartedAt: TimeMark? = null,
    val artifactPageStartedAt: TimeMark? = null,
)

internal enum class ArtifactSearchPaging(
    val isLoading: Boolean = false,
    val hasFailure: Boolean = false,
) {
    Idle,
    Loading(isLoading = true),
    Failed(hasFailure = true),
    Retrying(isLoading = true, hasFailure = true),
}

class WorkspaceSearchModel
internal constructor(
    private val service: WorkspaceSearchService,
    private val identity: WorkspaceIdentity,
    private val recents: SearchRecentChatsStore?,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
) : ViewModel() {
    private val mutable = MutableStateFlow(WorkspaceSearchResults())
    internal val results = mutable.asStateFlow()
    internal val recentlyOpened =
        (recents?.observe(identity) ?: emptyFlow())
            .catch { error -> if (error !is IOException) throw error }
            .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())
    private val searches = mutableMapOf<WorkspaceSearchType, Job>()
    private val visibleType = MutableStateFlow<WorkspaceSearchType?>(null)
    private var artifactPageJob: Job? = null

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
            artifactPageJob?.cancel()
            artifactPageJob = null
            searches.values.forEach { it.cancel() }
            searches.clear()
            mutable.value = WorkspaceSearchResults(keyword)
        }
        if (!artifactsAvailable) {
            searches.remove(WorkspaceSearchType.Artifacts)?.cancel()
            artifactPageJob?.cancel()
            artifactPageJob = null
            mutable.value =
                mutable.value.copy(
                    artifacts = SearchRead.Scheduled,
                    artifactPaging = ArtifactSearchPaging.Idle,
                    artifactsReadStartedAt = null,
                    artifactPageStartedAt = null,
                )
        }
        visibleType.value = type.takeIf { visible && keyword.isNotEmpty() }
        if (visibleType.value == null) return
        if (type.includes(WorkspaceSearchType.Messages)) {
            request(
                WorkspaceSearchType.Messages,
                refresh = previousType?.includes(WorkspaceSearchType.Messages) != true,
                read = { SearchRead.Ready(service.searchMessages(keyword)) },
            ) { state, read, startedAt ->
                state.copy(
                    messages = state.messages.updated(read),
                    messagesReadStartedAt = startedAt,
                )
            }
        }
        if (artifactsAvailable && type.includes(WorkspaceSearchType.Artifacts)) {
            if (
                type == WorkspaceSearchType.Artifacts &&
                    previousType != type &&
                    mutable.value.artifactPaging == ArtifactSearchPaging.Failed
            ) {
                // The failed page was already requested. Retry even if the list skipped that state.
                val page = mutable.value.artifacts as? SearchRead.Ready
                page?.nextCursor?.let {
                    readMoreArtifacts(keyword, it, ArtifactSearchPaging.Retrying)
                }
            }
            // A type change or preview return still uses the same query and its loaded pages.
            val retry =
                previousType?.includes(WorkspaceSearchType.Artifacts) != true &&
                    mutable.value.artifacts.hasFailure
            request(WorkspaceSearchType.Artifacts, retry, { artifactPage(keyword, null) }) {
                state,
                read,
                startedAt ->
                state.copy(
                    artifacts = state.artifacts.updated(read),
                    artifactsReadStartedAt = startedAt,
                    artifactPaging =
                        if (read is SearchRead.Ready || read == SearchRead.AccessLost)
                            ArtifactSearchPaging.Idle
                        else state.artifactPaging,
                )
            }
        }
    }

    internal fun pauseReads() {
        visibleType.value = null
    }

    internal fun nextArtifacts(keyword: String, cursor: String) {
        if (mutable.value.artifactPaging == ArtifactSearchPaging.Failed) return
        readMoreArtifacts(keyword, cursor, ArtifactSearchPaging.Loading)
    }

    private fun readMoreArtifacts(keyword: String, cursor: String, paging: ArtifactSearchPaging) {
        val current = mutable.value
        val loaded = current.artifacts as? SearchRead.Ready ?: return
        if (
            !authorized() ||
                current.keyword != keyword ||
                loaded.nextCursor != cursor ||
                loaded.refresh == SearchRefresh.Failed ||
                artifactPageJob?.isActive == true
        )
            return
        artifactPageJob = viewModelScope.launch {
            searches[WorkspaceSearchType.Artifacts]?.join()
            val state = mutable.value
            val currentPage = state.artifacts as? SearchRead.Ready ?: return@launch
            if (currentPage.nextCursor != cursor || currentPage.refresh == SearchRefresh.Failed) {
                return@launch
            }
            readSearch(
                { it == WorkspaceSearchType.Artifacts },
                { artifactPage(keyword, cursor) },
            ) { next, startedAt ->
                if (next == SearchRead.Retrying) return@readSearch
                val latest = mutable.value
                if (next == SearchRead.Loading) {
                    mutable.value =
                        latest.copy(artifactPaging = paging, artifactPageStartedAt = startedAt)
                    return@readSearch
                }
                val merged =
                    (next as? SearchRead.Ready)?.let { page ->
                        val rows = (currentPage.rows + page.rows).distinctBy { it.id }
                        if (rows.size == currentPage.rows.size && page.nextCursor != null) null
                        else SearchRead.Ready(rows, page.nextCursor)
                    }
                mutable.value =
                    latest.copy(
                        artifacts =
                            if (next == SearchRead.AccessLost) next else merged ?: latest.artifacts,
                        artifactPaging =
                            if (merged != null || next == SearchRead.AccessLost)
                                ArtifactSearchPaging.Idle
                            else ArtifactSearchPaging.Failed,
                        artifactPageStartedAt = null,
                    )
            }
        }
    }

    private suspend fun artifactPage(
        keyword: String,
        cursor: String?,
    ): SearchRead.Ready<SearchArtifactHit> {
        val page = service.searchArtifacts(keyword, cursor)
        return SearchRead.Ready(page.hits.distinctBy { it.id }, page.nextCursor)
    }

    private fun <T> request(
        type: WorkspaceSearchType,
        refresh: Boolean,
        read: suspend () -> SearchRead.Ready<T>,
        publish: (WorkspaceSearchResults, SearchRead<T>, TimeMark?) -> WorkspaceSearchResults,
    ) {
        if (searches[type]?.let { it.isActive || !refresh } == true) return
        mutable.value = publish(mutable.value, SearchRead.Scheduled, null)
        searches[type] = viewModelScope.launch {
            delay(SearchDebounceMillis)
            readSearch({ it.includes(type) }, read) { result, startedAt ->
                mutable.value = publish(mutable.value, result, startedAt)
            }
        }
    }

    private suspend fun <T> readSearch(
        inScope: (WorkspaceSearchType) -> Boolean,
        read: suspend () -> SearchRead.Ready<T>,
        publish: (SearchRead<T>, TimeMark?) -> Unit,
    ) {
        val context = currentCoroutineContext()
        var failures = 0
        var startedAt: TimeMark? = null
        while (true) {
            visibleType.first { it != null && inScope(it) }
            context.ensureActive()
            if (!authorized()) return
            if (startedAt == null) {
                startedAt = markContentReadStart()
                publish(SearchRead.Loading, startedAt)
            }
            val result =
                try {
                    read()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    context.ensureActive()
                    if (!authorized()) return
                    if (
                        error is ApiFailure.Unauthenticated ||
                            error is ApiFailure.UpdateRequired ||
                            error is ApiFailure.Http && error.status == 401
                    ) {
                        onFailure(error)
                    }
                    val retryDelay = error.boundedApiRetryDelayMillis(failures)
                    if (authorized()) {
                        publish(
                            when {
                                error is ApiFailure.Unauthenticated ||
                                    error is ApiFailure.UpdateRequired ||
                                    error is ApiFailure.Http && error.status in setOf(401, 403) ->
                                    SearchRead.AccessLost
                                retryDelay == null -> SearchRead.Failed
                                else -> SearchRead.Retrying
                            },
                            startedAt.takeIf { retryDelay != null },
                        )
                    }
                    if (retryDelay == null) return
                    delay(retryDelay)
                    failures++
                    continue
                }
            context.ensureActive()
            if (authorized()) publish(result, null)
            return
        }
    }
}
