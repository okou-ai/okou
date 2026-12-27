package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.api.CoalescedRead
import ai.okou.android.rememberDestinationResumed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

data class MentionDestination(
    val threadId: String?,
    val destination: DraftSendDestination,
    val unavailable: Boolean,
)

fun ComposerEntry.mentionDestination(target: ComposerTarget) =
    MentionDestination(
        createdThreadId ?: target.threadId,
        sendDestination ?: DraftSendDestination(target.projectId),
        destinationUnavailable,
    )

data class MentionProject(val id: String, val anchor: String, val members: Set<String>)

data class ComposerMentionCatalog(
    val local: ComposerMentionLocalCatalog = ListComposerMentionLocalCatalog(),
    val project: MentionProject? = null,
) {
    constructor(
        projects: List<ComposerMentionTarget.Project>,
        chats: List<ComposerMentionTarget.Chat>,
        project: MentionProject? = null,
    ) : this(ListComposerMentionLocalCatalog(projects, chats), project)
}

class ComposerMentionCatalogObservation(
    val initial: ComposerMentionCatalog,
    val updates: Flow<ComposerMentionCatalog>,
    val currentProject: () -> MentionProject?,
)

interface ComposerMentionDirectory {
    fun observe(destination: MentionDestination): ComposerMentionCatalogObservation

    fun containsProject(target: ComposerMentionTarget.Project): Boolean

    fun containsChat(target: ComposerMentionTarget.Chat): Boolean
}

data class ComposerArtifactMention(
    val id: String,
    val title: String,
    val sourceChatTitle: String? = null,
)

data class ComposerArtifactMentionPage(
    val projectId: String?,
    val items: List<ComposerArtifactMention>,
    val hasMore: Boolean,
)

data class ComposerMentionInvalidation(
    val refreshDevices: Boolean = false,
    val refreshAllArtifacts: Boolean = false,
    val artifactThreads: Set<String> = emptySet(),
) {
    fun invalidatesArtifacts(project: MentionProject): Boolean =
        refreshAllArtifacts || artifactThreads.any(project.members::contains)
}

class ComposerMentions(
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

// A replacement with identical rows still retires the previous keyboard selection.
internal class MentionSnapshot<T>(val result: Result<T>)

@Composable
internal fun <T> mentionRead(
    invalidations: Flow<Unit>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    debounce: Boolean = false,
    onSuccess: (T) -> Unit = {},
    read: suspend () -> T,
): State<MentionSnapshot<T>?> {
    val snapshot =
        remember(rememberDestinationResumed()) { mutableStateOf<MentionSnapshot<T>?>(null) }
    LaunchedWhileInteractive(snapshot) {
        if (debounce) delay(250)
        lateinit var request: CoalescedRead<MentionSnapshot<T>>
        request =
            CoalescedRead(
                scope = this,
                canRead = authorized,
                read = { MentionSnapshot(Result.success(read())) },
                onSuccess = { value ->
                    if (!request.pending) {
                        onSuccess(value.result.getOrThrow())
                        snapshot.value = value
                    }
                },
                onFailure = { error, _ -> snapshot.value = MentionSnapshot(Result.failure(error)) },
                onSessionFailure = sessionFailure,
            )
        invalidations
            .onStart { emit(Unit) }
            .collect {
                snapshot.value = null
                request.refresh()
            }
    }
    return snapshot
}

@Composable
private fun ComposerMentions.artifactResults(
    loadArtifacts: suspend (threadId: String, query: String?) -> ComposerArtifactMentionPage,
    project: MentionProject,
    query: String,
): State<MentionSnapshot<ComposerArtifactMentionPage>?> {
    // Keep only the active page. After a server search the original page may contain
    // removed artifacts, even if the current chat list has not caught up yet.
    var searchRemotely by remember(rememberDestinationResumed()) { mutableStateOf(false) }
    val keyword = query.takeIf { searchRemotely && it.isNotEmpty() && it.hasAtMostCodePoints(500) }
    return key(keyword) {
        mentionRead(
            invalidations = invalidations.filter { it.invalidatesArtifacts(project) }.map {},
            authorized = authorized,
            sessionFailure = sessionFailure,
            debounce = keyword != null,
            onSuccess = { page ->
                if (keyword == null) searchRemotely = page.projectId == project.id && page.hasMore
            },
        ) {
            loadArtifacts(project.anchor, keyword)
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
        val devices =
            inputs.loadComputers?.let { load ->
                mentionRead(
                    invalidations = inputs.invalidations.filter { it.refreshDevices }.map {},
                    authorized = inputs.authorized,
                    sessionFailure = inputs.sessionFailure,
                ) {
                    load().filter(ComposerMentionTarget::isValidMention)
                }
            }
        val results =
            if (project != null && inputs.loadArtifacts != null) {
                key(project) {
                    inputs.artifactResults(inputs.loadArtifacts, project, query)
                }
            } else null
        val deviceSnapshot = devices?.value
        val artifactSnapshot = results?.value
        val page = artifactSnapshot?.result?.getOrNull()
        val items = page?.takeIf { project != null && it.projectId == project.id }?.items.orEmpty()
        val resumed = rememberDestinationResumed()
        val source =
            remember(local, deviceSnapshot, artifactSnapshot, project) {
                local.copy(
                    computers = deviceSnapshot?.result?.getOrNull().orEmpty(),
                    artifacts =
                        items.mapNotNull {
                            ComposerMentionTarget.Artifact(it.id, it.title)
                                .takeIf(ComposerMentionTarget::isValidMention)
                        },
                    sourceChats = items.associate { it.id to it.sourceChatTitle },
                    loading =
                        devices != null && deviceSnapshot == null ||
                            results != null && artifactSnapshot == null,
                    unavailable =
                        deviceSnapshot?.result?.isFailure == true ||
                            artifactSnapshot?.result?.isFailure == true ||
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
                        devices?.value === deviceSnapshot &&
                            deviceSnapshot?.result?.getOrNull()?.contains(item) == true
                    is ComposerMentionTarget.Artifact ->
                        results?.value === artifactSnapshot &&
                            project != null &&
                            observation.currentProject() == project &&
                            item in source.artifacts
                    is ComposerMentionTarget.Project -> inputs.directory.containsProject(item)
                    is ComposerMentionTarget.Chat -> inputs.directory.containsChat(item)
                    else -> false
                }
        }
    }
