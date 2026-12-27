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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow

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

data class ComposerMentionCatalog(
    val local: ComposerMentionLocalCatalog = ListComposerMentionLocalCatalog(),
)

data class ComposerArtifactMention(
    val target: ComposerMentionTarget.Artifact,
    val sourceChat: String?,
)

class ComposerMentionCatalogObservation(
    val initial: ComposerMentionCatalog,
    val updates: Flow<ComposerMentionCatalog>,
)

interface ComposerMentionDirectory {
    fun observe(): ComposerMentionCatalogObservation

    fun containsChat(target: ComposerMentionTarget.Chat): Boolean
}

class ComposerMentions(
    val directory: ComposerMentionDirectory,
    val loadComputers: (suspend () -> List<ComposerMentionTarget.Computer>)?,
    val invalidations: Flow<Unit>,
    val authorized: () -> Boolean,
    val sessionFailure: (Exception) -> Unit,
    val chromeProfiles: ComposerChromeProfiles? = null,
    val loadArtifacts: (suspend (String) -> List<ComposerArtifactMention>)? = null,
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
        val observation = remember(inputs.directory) { inputs.directory.observe() }
        val catalog by
            observation.updates.collectAsStateWithLifecycle(initialValue = observation.initial)
        val local = remember(catalog.local) { ComposerMentionSource(catalog.local) }
        val deviceRefresh = remember { mutableIntStateOf(0) }
        LaunchedWhileInteractive(inputs.invalidations) {
            inputs.invalidations.collect { deviceRefresh.intValue++ }
        }
        val deviceVersion = deviceRefresh.intValue
        val devices =
            inputs.loadComputers?.let { load ->
                key(deviceVersion) {
                    inputs.mentionRead { load().filter(ComposerMentionTarget::isValidMention) }
                }
            }
        val results =
            inputs.loadArtifacts
                ?.takeIf { query.length <= 500 }
                ?.let { search ->
                    key(query) {
                        inputs.mentionRead {
                            delay(180)
                            search(query)
                        }
                    }
                }
        val resumed = rememberDestinationResumed()
        val source =
            remember(local, devices?.value, results?.value) {
                val matches = results?.value?.getOrNull().orEmpty()
                local.copy(
                    computers = devices?.value?.getOrNull().orEmpty(),
                    artifacts = matches.map { it.target },
                    sourceChats = matches.associate { it.target.artifactId to it.sourceChat },
                    loading =
                        (devices != null && devices.value == null) ||
                            (results != null && results.value == null),
                    unavailable =
                        devices?.value?.isFailure == true || results?.value?.isFailure == true,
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
                    is ComposerMentionTarget.Artifact -> item in source.artifacts
                    is ComposerMentionTarget.Chat -> inputs.directory.containsChat(item)
                    else -> false
                }
        }
    }
