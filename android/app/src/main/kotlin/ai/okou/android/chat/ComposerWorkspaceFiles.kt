package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.R
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.remotedevices.WorkspaceFileMatch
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
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

fun interface WorkspaceFileSearch {
    suspend fun search(
        host: String,
        root: String,
        query: String,
        checkOwner: suspend () -> Unit,
    ): List<WorkspaceFileMatch>
}

internal class ComposerWorkspaceFiles(
    val projectDetail: suspend (String) -> ConfirmedProject,
    val search: WorkspaceFileSearch,
    val changes: Flow<ChatChanges>,
    val authorized: () -> Boolean,
    val onFailure: (Exception) -> Unit,
) {
    fun failure(error: Exception): WorkspaceMentions {
        if (error is CancellationException) throw error
        if (authorized() && error.isWorkspaceSessionFailure()) onFailure(error)
        return WorkspaceMentions(status = R.string.composer_paths_unavailable)
    }
}

internal data class WorkspaceMentions(
    val candidates: List<MentionCandidate> = emptyList(),
    @StringRes val status: Int? = null,
    val current: () -> Boolean = { false },
)

private class WorkspaceFolder(val host: String, val root: String)

private val resolvingProject = WorkspaceMentions(status = R.string.chat_search_loading)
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
    val visit = remember(editor, projectId, start) { mutableStateOf<WorkspaceFolder?>(null) }
    var discovery by remember(visit) { mutableStateOf(resolvingProject) }
    LaunchedWhileInteractive(visit) {
        source.changes
            .filter { it.remoteDevices || it.resync }
            .onStart { emit(ChatChanges()) }
            .collectLatest {
                visit.value = null
                discovery = resolvingProject
                try {
                    val project =
                        readWithBoundedRetry(source.authorized) { source.projectDetail(projectId) }
                    currentCoroutineContext().ensureActive()
                    val host = project.connectionId
                    val root = project.path
                    if (
                        source.authorized() &&
                            project.id == projectId &&
                            project.archived != true &&
                            host != null &&
                            isStrictUuid(host) &&
                            root != null &&
                            root.startsWith('/')
                    ) {
                        visit.value = WorkspaceFolder(host, root)
                    } else {
                        discovery = WorkspaceMentions()
                    }
                } catch (error: Exception) {
                    discovery = source.failure(error)
                }
            }
    }
    val folder = visit.value ?: return discovery
    if (query == null) return WorkspaceMentions()
    val latestQuery by rememberUpdatedState(query)
    var rows by remember(folder, query) { mutableStateOf(searching) }
    fun current(): Boolean =
        source.authorized() &&
            visit.value === folder &&
            latestQuery == query &&
            editor.model.uiState.value.entry(editor.target).workspaceProject(editor.target) ==
                projectId
    LaunchedWhileInteractive(folder, query) {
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
