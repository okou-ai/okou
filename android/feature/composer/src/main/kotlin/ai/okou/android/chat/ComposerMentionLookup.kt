package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.rememberDestinationResumed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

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

// A replacement with identical rows still retires the previous keyboard selection.
internal class MentionSnapshot<T>(val result: Result<T>)

internal class MentionLookup<T>(
    scope: CoroutineScope,
    private val authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    read: suspend () -> T,
) : State<MentionSnapshot<T>?> {
    override var value by mutableStateOf<MentionSnapshot<T>?>(null)
        private set

    private var active = false
    private val request: CoalescedRead<MentionSnapshot<T>> =
        CoalescedRead(
            scope = scope,
            canRead = { active && authorized() },
            read = { MentionSnapshot(Result.success(read())) },
            onSuccess = { if (!request.pending) value = it },
            onFailure = { error, _ -> value = MentionSnapshot(Result.failure(error)) },
            onSessionFailure = sessionFailure,
            rerunPendingOnFailure = ::rerunWhileRetriesRemain,
        )

    fun resume() {
        active = true
        request.join()
    }

    fun pause() {
        active = false
        request.cancel(keepScheduledRetry = authorized())
        value = null
    }

    fun invalidate() {
        value = null
        request.refresh()
    }
}

@Composable
internal fun <T> mentionRead(
    invalidations: Flow<Unit>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    read: suspend () -> T,
): State<MentionSnapshot<T>?> {
    // The caller keys this scope by lookup. Leaving the token cancels even a parked retry.
    val scope = rememberCoroutineScope()
    val lookup = remember { MentionLookup(scope, authorized, sessionFailure, read) }
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(lookup) {
            lookup.resume()
            onPauseOrDispose { lookup.pause() }
        }
    }
    LaunchedWhileInteractive(lookup, invalidations) {
        invalidations.collect { lookup.invalidate() }
    }
    return lookup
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
        val devices =
            inputs.loadComputers?.let { load ->
                mentionRead(
                    invalidations = inputs.invalidations,
                    authorized = inputs.authorized,
                    sessionFailure = inputs.sessionFailure,
                ) {
                    load().filter(ComposerMentionTarget::isValidMention)
                }
            }
        val results =
            inputs.loadArtifacts
                ?.takeIf { query.length <= 500 }
                ?.let { search ->
                    key(query) {
                        mentionRead(emptyFlow(), inputs.authorized, inputs.sessionFailure) {
                            delay(180)
                            search(query)
                        }
                    }
                }
        val deviceSnapshot = devices?.value
        val artifactSnapshot = results?.value
        val resumed = rememberDestinationResumed()
        val source =
            remember(local, deviceSnapshot, artifactSnapshot) {
                val matches = artifactSnapshot?.result?.getOrNull().orEmpty()
                local.copy(
                    computers = deviceSnapshot?.result?.getOrNull().orEmpty(),
                    artifacts = matches.map { it.target },
                    sourceChats = matches.associate { it.target.artifactId to it.sourceChat },
                    loading =
                        (devices != null && deviceSnapshot == null) ||
                            (results != null && artifactSnapshot == null),
                    unavailable =
                        deviceSnapshot?.result?.isFailure == true ||
                            artifactSnapshot?.result?.isFailure == true,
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
                        results?.value === artifactSnapshot && item in source.artifacts
                    is ComposerMentionTarget.Chat -> inputs.directory.containsChat(item)
                    else -> false
                }
        }
    }
