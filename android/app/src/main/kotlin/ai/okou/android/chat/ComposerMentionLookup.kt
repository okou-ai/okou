package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.rememberDestinationResumed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow

internal data class MentionDestination(
    val threadId: String?,
    val destination: DraftSendDestination,
    val unavailable: Boolean,
)

internal fun ComposerEntry.mentionDestination(target: ComposerTarget) =
    MentionDestination(
        createdThreadId ?: target.threadId,
        sendDestination ?: DraftSendDestination(target.projectId),
        destinationUnavailable,
    )

internal data class MentionProject(val id: String, val anchor: String, val members: Set<String>)

internal data class ComposerMentionCatalog(
    val local: ComposerMentionLocalCatalog = ListComposerMentionLocalCatalog(),
    val project: MentionProject? = null,
) {
    constructor(
        projects: List<ComposerMentionTarget.Project>,
        chats: List<ComposerMentionTarget.Chat>,
        project: MentionProject? = null,
    ) : this(ListComposerMentionLocalCatalog(projects, chats), project)
}

internal class ComposerMentionCatalogObservation(
    val initial: ComposerMentionCatalog,
    val updates: Flow<ComposerMentionCatalog>,
    val currentProject: () -> MentionProject?,
)

internal interface ComposerMentionDirectory {
    fun observe(destination: MentionDestination): ComposerMentionCatalogObservation

    fun containsProject(target: ComposerMentionTarget.Project): Boolean

    fun containsChat(target: ComposerMentionTarget.Chat): Boolean
}

internal data class ComposerArtifactMention(
    val id: String,
    val title: String,
    val sourceChatTitle: String? = null,
)

internal data class ComposerArtifactMentionPage(
    val projectId: String?,
    val items: List<ComposerArtifactMention>,
    val hasMore: Boolean,
)

internal data class ComposerMentionInvalidation(
    val refreshDevices: Boolean = false,
    val refreshAllArtifacts: Boolean = false,
    val artifactThreads: Set<String> = emptySet(),
) {
    fun invalidatesArtifacts(project: MentionProject): Boolean =
        refreshAllArtifacts || artifactThreads.any(project.members::contains)
}

internal class ComposerMentions(
    val directory: ComposerMentionDirectory,
    val loadComputers: (suspend () -> List<ComposerMentionTarget.Computer>)?,
    val loadArtifacts: (suspend (threadId: String, query: String?) -> ComposerArtifactMentionPage)?,
    val invalidations: Flow<ComposerMentionInvalidation>,
    val authorized: () -> Boolean,
    val sessionFailure: (Exception) -> Unit,
    val chromeProfiles: ComposerChromeProfiles? = null,
)

internal class MentionChoices(
    val source: ComposerMentionSource,
    val accepts: (ComposerMentionTarget) -> Boolean,
)

// A read belongs to the visible picker. An invalidation retires its choices even while
// the editor has an IME composition or a previously highlighted row.
@Composable
private fun <T> ComposerMentions.mentionRead(
    read: suspend () -> T,
): State<Result<T>?> {
    val result = remember(rememberDestinationResumed()) { mutableStateOf<Result<T>?>(null) }
    LaunchedWhileInteractive(result) {
        val response: Result<T> =
            try {
                Result.success(readWithBoundedRetry(authorized, read))
            } catch (failure: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (!authorized()) return@LaunchedWhileInteractive
                if (failure.isWorkspaceSessionFailure()) sessionFailure(failure)
                Result.failure(failure)
            }
        currentCoroutineContext().ensureActive()
        if (authorized()) result.value = response
    }
    return result
}

@Composable
private fun ComposerMentions.artifactResults(
    loadArtifacts: suspend (threadId: String, query: String?) -> ComposerArtifactMentionPage,
    project: MentionProject,
    query: String,
): State<Result<ComposerArtifactMentionPage>?> {
    // Keep only the active page. After a server search the original page may contain
    // removed artifacts, even if the current chat list has not caught up yet.
    var searchRemotely by remember(rememberDestinationResumed()) { mutableStateOf(false) }
    val keyword = query.takeIf { searchRemotely && it.isNotEmpty() && it.hasAtMostCodePoints(500) }
    return key(keyword) {
        mentionRead {
            if (keyword != null) delay(250)
            val page = loadArtifacts(project.anchor, keyword)
            if (keyword == null) {
                currentCoroutineContext().ensureActive()
                searchRemotely = page.projectId == project.id && page.hasMore
            }
            page
        }
    }
}

@Composable
internal fun currentComposerMentionSource(
    editor: ComposerTextController,
    destination: MentionDestination,
    query: String,
    workspace: WorkspaceMentions,
): MentionChoices =
    key(editor, destination) {
        val model = editor.model
        val target = editor.target
        val inputs = checkNotNull(model.mentionSource)
        val observation =
            remember(inputs.directory, destination) { inputs.directory.observe(destination) }
        val catalog by
            observation.updates.collectAsStateWithLifecycle(initialValue = observation.initial)
        val local = remember(catalog.local) { ComposerMentionSource(catalog.local) }
        val project = catalog.project
        val deviceRefresh = remember { mutableIntStateOf(0) }
        val artifactRefresh = remember { mutableIntStateOf(0) }
        LaunchedWhileInteractive(project) {
            inputs.invalidations.collect { change ->
                if (change.refreshDevices) deviceRefresh.intValue++
                if (project != null && change.invalidatesArtifacts(project)) {
                    artifactRefresh.intValue++
                }
            }
        }
        val deviceVersion = deviceRefresh.intValue
        val artifactVersion = artifactRefresh.intValue
        val devices =
            inputs.loadComputers?.let { load ->
                key(deviceVersion) {
                    inputs.mentionRead { load().filter(ComposerMentionTarget::isValidMention) }
                }
            }
        val results =
            if (project != null && inputs.loadArtifacts != null) {
                key(project, artifactVersion) {
                    inputs.artifactResults(inputs.loadArtifacts, project, query)
                }
            } else null
        val page = results?.value?.getOrNull()
        val items = page?.takeIf { project != null && it.projectId == project.id }?.items.orEmpty()
        val resumed = rememberDestinationResumed()
        val source =
            remember(local, devices?.value, results?.value, project) {
                local.copy(
                    computers = devices?.value?.getOrNull().orEmpty(),
                    artifacts =
                        items.mapNotNull {
                            ComposerMentionTarget.Artifact(it.id, it.title)
                                .takeIf(ComposerMentionTarget::isValidMention)
                        },
                    sourceChats = items.associate { it.id to it.sourceChatTitle },
                    loading =
                        devices != null && devices.value == null ||
                            results != null && results.value == null,
                    unavailable =
                        devices?.value?.isFailure == true ||
                            results?.value?.isFailure == true ||
                            page != null && page.projectId != project?.id,
                )
            }
        MentionChoices(source.copy(workspace = workspace)) { item ->
            resumed &&
                inputs.authorized() &&
                model.uiState.value.entry(target).mentionDestination(target) == destination &&
                when (item) {
                    is ComposerMentionTarget.WorkspaceFile ->
                        workspace.current() && workspace.candidates.any { it.target === item }
                    is ComposerMentionTarget.Computer ->
                        deviceRefresh.intValue == deviceVersion &&
                            devices?.value?.getOrNull()?.contains(item) == true
                    is ComposerMentionTarget.Artifact ->
                        artifactRefresh.intValue == artifactVersion &&
                            project != null &&
                            observation.currentProject() == project &&
                            results?.value?.getOrNull() == page &&
                            item in source.artifacts
                    is ComposerMentionTarget.Project -> inputs.directory.containsProject(item)
                    is ComposerMentionTarget.Chat -> inputs.directory.containsChat(item)
                    else -> false
                }
        }
    }
