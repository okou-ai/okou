package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.artifacts.ArtifactMentionPage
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

internal fun ChatListUiState.mentionProject(destination: MentionDestination): MentionProject? {
    if (destination.unavailable) return null
    val threadId = destination.threadId
    val projectId =
        if (threadId == null) destination.destination.projectId
        else confirmedThreads.firstOrNull { it.id == threadId && it.hidden != true }?.projectId
    if (projectId == null || projects.none { it.id == projectId }) return null
    val members =
        confirmedThreads
            .asSequence()
            .filter { it.hidden != true && it.projectId == projectId }
            .map { it.id }
            .toSet()
    val anchor = threadId ?: members.firstOrNull() ?: return null
    return MentionProject(projectId, anchor, members)
}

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
    project: MentionProject,
    query: String,
): State<Result<ArtifactMentionPage>?> {
    // Keep only the active page. After a server search the original page may contain
    // removed artifacts, even if the current chat list has not caught up yet.
    var searchRemotely by remember(rememberDestinationResumed()) { mutableStateOf(false) }
    val keyword = query.takeIf { searchRemotely && it.isNotEmpty() && it.hasAtMostCodePoints(500) }
    return key(keyword) {
        mentionRead {
            if (keyword != null) delay(250)
            val page = artifacts.mentionCandidates(project.anchor, keyword)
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
        val chats by inputs.chats.collectAsStateWithLifecycle()
        val local =
            remember(chats.projects, chats.confirmedThreads) {
                composerMentionSource(chats.projects, chats.confirmedThreads)
            }
        val project =
            remember(chats.projects, chats.confirmedThreads, destination) {
                chats.mentionProject(destination)
            }
        val deviceRefresh = remember { mutableIntStateOf(0) }
        val artifactRefresh = remember { mutableIntStateOf(0) }
        LaunchedWhileInteractive(project) {
            inputs.invalidations.collect { change ->
                if (change.resync || change.remoteDevices) deviceRefresh.intValue++
                if (
                    project != null &&
                        (change.resync || change.artifactThreads.any(project.members::contains))
                )
                    artifactRefresh.intValue++
            }
        }
        val deviceVersion = deviceRefresh.intValue
        val artifactVersion = artifactRefresh.intValue
        val devices =
            inputs.computers?.let { service ->
                key(deviceVersion) {
                    inputs.mentionRead {
                        service.listDevices().mapNotNull {
                            if (it.connections.isEmpty()) null
                            else
                                ComposerMentionTarget.Computer(it.id, it.displayName)
                                    .takeIf(ComposerMentionTarget::isValidMention)
                        }
                    }
                }
            }
        val results = project?.let {
            key(it, artifactVersion) { inputs.artifactResults(it, query) }
        }
        val page = results?.value?.getOrNull()
        val items = page?.takeIf { it.projectId == project.id }?.items.orEmpty()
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
                            page != null && page.projectId != project.id,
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
                            inputs.chats.value.mentionProject(destination) == project &&
                            results?.value?.getOrNull() == page &&
                            item in source.artifacts
                    is ComposerMentionTarget.Project ->
                        inputs.chats.value.projects.any {
                            it.id == item.projectId && it.name == item.title
                        }
                    is ComposerMentionTarget.Chat ->
                        inputs.chats.value.confirmedThreads.any {
                            it.hidden != true && it.id == item.threadId && it.title == item.title
                        }
                    else -> false
                }
        }
    }
