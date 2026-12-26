package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import ai.okou.android.rememberDestinationResumed
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

data class ComposerWorkspaceFolder(val host: String, val root: String)

data class ComposerWorkspaceFile(val path: String, val kind: String)

fun interface WorkspaceFileSearch {
    suspend fun search(
        host: String,
        root: String,
        query: String,
        checkOwner: suspend () -> Unit,
    ): List<ComposerWorkspaceFile>
}

class ComposerWorkspaceFiles(
    val resolveFolder: suspend (projectId: String) -> ComposerWorkspaceFolder?,
    val search: WorkspaceFileSearch,
    val invalidations: Flow<Unit>,
    val authorized: () -> Boolean,
    val onFailure: (Exception) -> Unit,
) {
    fun failure(error: Exception): WorkspaceMentions {
        if (error is CancellationException) throw error
        if (authorized() && error.isWorkspaceSessionFailure()) onFailure(error)
        return WorkspaceMentions(status = R.string.composer_paths_unavailable)
    }
}

data class WorkspaceMentions(
    val candidates: List<MentionCandidate> = emptyList(),
    @StringRes val status: Int? = null,
    val current: () -> Boolean = { false },
)

private class WorkspaceFolderVisit(val folder: ComposerWorkspaceFolder)

private val pendingSearch = WorkspaceMentions(status = UiR.string.chat_search_loading)
private val searching = WorkspaceMentions(status = R.string.composer_paths_searching)

internal fun ComposerEntry.workspaceProject(target: ComposerTarget): String? =
    when {
        destinationUnavailable || target.suggestionId != null -> null
        sendDestination != null -> sendDestination.projectId
        else -> target.projectId
    }

@Composable
internal fun workspaceMentions(
    editor: ComposerTextController,
    projectId: String?,
    start: Int,
    query: String?,
): WorkspaceMentions {
    val source = editor.model.workspaceFiles ?: return WorkspaceMentions()
    if (projectId == null || !isStrictUuid(projectId) || !rememberDestinationResumed())
        return WorkspaceMentions()

    // A cached inline snapshot can predate support for the Project's connection and root.
    // Resolve once for this token, independently of subsequent keystrokes.
    val visit = remember(editor, projectId, start) { mutableStateOf<WorkspaceFolderVisit?>(null) }
    var discovery by remember(visit) { mutableStateOf(pendingSearch) }
    LaunchedWhileInteractive(visit) {
        source.invalidations
            .onStart { emit(Unit) }
            .collectLatest {
                visit.value = null
                discovery = pendingSearch
                try {
                    val folder =
                        readWithBoundedRetry(source.authorized) { source.resolveFolder(projectId) }
                    currentCoroutineContext().ensureActive()
                    if (
                        source.authorized() &&
                            folder != null &&
                            isStrictUuid(folder.host) &&
                            folder.root.startsWith('/')
                    ) {
                        visit.value = WorkspaceFolderVisit(folder)
                    } else {
                        discovery = WorkspaceMentions()
                    }
                } catch (error: Exception) {
                    discovery = source.failure(error)
                }
            }
    }
    val currentVisit = visit.value ?: return discovery
    val folder = currentVisit.folder
    if (query == null) return pendingSearch
    val latestQuery by rememberUpdatedState(query)
    var rows by remember(currentVisit, query) { mutableStateOf(searching) }
    fun current(): Boolean =
        source.authorized() &&
            visit.value === currentVisit &&
            latestQuery == query &&
            editor.model.uiState.value.entry(editor.target).workspaceProject(editor.target) ==
                projectId
    LaunchedWhileInteractive(currentVisit, query) {
        delay(200)
        if (!current()) return@LaunchedWhileInteractive
        try {
            val paths =
                source.search.search(folder.host, folder.root, query) {
                    withContext(Dispatchers.Main.immediate) {
                        if (!current()) throw CancellationException("Workspace search retired")
                    }
                }
            currentCoroutineContext().ensureActive()
            if (!current()) return@LaunchedWhileInteractive
            val matches = paths.map {
                val match = it.path.indexOf(query, ignoreCase = true)
                val highlight =
                    if (query.isEmpty() || match < 0) null else match until match + query.length
                MentionCandidate(
                    ComposerMentionTarget.WorkspaceFile(projectId, it.path, it.kind),
                    match,
                    highlight,
                )
            }
            rows =
                WorkspaceMentions(
                    candidates = matches,
                    status = if (matches.isEmpty()) R.string.composer_paths_empty else null,
                    current = ::current,
                )
        } catch (error: Exception) {
            rows = source.failure(error)
        }
    }
    return rows
}
