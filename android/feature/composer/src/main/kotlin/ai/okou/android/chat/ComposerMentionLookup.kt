package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.api.CoalescedRead
import ai.okou.android.rememberDestinationResumed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

// A visible source can be untitled. A missing source withdraws the artifact.
data class ComposerArtifactSource(val title: String?)

class ComposerArtifactMention(
    val target: ComposerMentionTarget.Artifact,
    val currentSource: () -> ComposerArtifactSource?,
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
    val rankArtifacts: Flow<Boolean> = emptyFlow(),
    val artifactInvalidations: Flow<Unit> = emptyFlow(),
    val loadArtifacts:
        (suspend (String, MentionDestination, Boolean) -> List<ComposerArtifactMention>)? =
        null,
)

internal class MentionChoices(
    val source: ComposerMentionSource,
    val candidates: List<MentionCandidate>,
    val accepts: (MentionCandidate) -> Boolean,
)

// A replacement with identical rows still retires the previous keyboard selection.
internal class MentionSnapshot<T>(val result: Result<T>)

internal class MentionLookup<T>(
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    read: suspend () -> T,
) : State<MentionSnapshot<T>?> {
    override var value by mutableStateOf<MentionSnapshot<T>?>(null)
        private set

    private var subscription: Job? = null
    private val request: CoalescedRead<MentionSnapshot<T>> =
        CoalescedRead(
            scope = scope,
            canRead = { subscription != null && authorized() },
            read = { MentionSnapshot(Result.success(read())) },
            onSuccess = { if (!request.pending) value = it },
            onFailure = { error, _ -> value = MentionSnapshot(Result.failure(error)) },
            onSessionFailure = sessionFailure,
        )

    fun resume(invalidations: Flow<Unit>) {
        // Device changes have no replay. Subscribe before dispatch, even before the next frame.
        subscription =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                invalidations.collect {
                    value = null
                    request.refresh()
                }
            }
        request.join()
    }

    fun refresh() = request.refresh()

    fun pause() {
        subscription?.cancel()
        subscription = null
        request.cancel(keepScheduledRetry = authorized())
        value = null
    }
}

@Composable
internal fun <T> mentionRead(
    invalidations: Flow<Unit>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    read: suspend () -> T,
): MentionLookup<T> {
    // The caller keys this scope by lookup. Leaving the token cancels even a parked retry.
    val scope = rememberCoroutineScope()
    val lookup = remember { MentionLookup(scope, authorized, sessionFailure, read) }
    if (LocalDestinationInteractive.current) {
        LifecycleResumeEffect(lookup, invalidations) {
            lookup.resume(invalidations)
            onPauseOrDispose { lookup.pause() }
        }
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
        val local = catalog.local
        val needle = remember(query) { query.lowercase() }
        val chats = remember(local, needle) { local.rankChats(needle, MAX_MENTION_SUGGESTIONS) }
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
                ?.takeIf { local.canSearchArtifacts && query.length <= 500 }
                ?.let { search ->
                    val ranked by
                        inputs.rankArtifacts.collectAsStateWithLifecycle(initialValue = false)
                    key(query, ranked) {
                        val lookup =
                            mentionRead(
                                inputs.artifactInvalidations,
                                inputs.authorized,
                                inputs.sessionFailure,
                            ) {
                                if (!ranked) delay(180)
                                search(query, destination, ranked)
                            }
                        // A cached list can be missing the owner of a matching artifact.
                        // Keep valid choices available while refilling from the new catalog.
                        LaunchedWhileInteractive(lookup) {
                            var previous = local
                            snapshotFlow { catalog.local }
                                .collect { current ->
                                    if (current === previous) return@collect
                                    val changed =
                                        withContext(Dispatchers.Default) {
                                            !current.hasSameArtifactSources(previous)
                                        }
                                    previous = current
                                    if (changed) lookup.refresh()
                                }
                        }
                        lookup
                    }
                }
        val deviceSnapshot = devices?.value
        val artifactSnapshot = results?.value
        val resumed = rememberDestinationResumed()
        val source =
            remember(local, deviceSnapshot, artifactSnapshot, results != null) {
                val matches =
                    artifactSnapshot?.result?.getOrNull().orEmpty().mapNotNull { match ->
                        val sourceChat = match.currentSource() ?: return@mapNotNull null
                        match.target to sourceChat.title
                    }
                ComposerMentionSource(
                    local = local,
                    computers = deviceSnapshot?.result?.getOrNull().orEmpty(),
                    artifacts = matches.map { it.first },
                    sourceChats =
                        matches.associate { (artifact, title) -> artifact.artifactId to title },
                    loading =
                        (devices != null && deviceSnapshot == null) ||
                            (results != null && artifactSnapshot == null),
                    unavailable =
                        deviceSnapshot?.result?.isFailure == true ||
                            artifactSnapshot?.result?.isFailure == true,
                )
            }
        val ranked = remember(source, needle) { source.rankedCandidates(needle, chats) }
        val candidates =
            if (workspace.candidates.isEmpty()) ranked else ranked + workspace.candidates
        MentionChoices(source.copy(workspace = workspace), candidates) { candidate ->
            val item = candidate.target
            resumed &&
                inputs.authorized() &&
                candidates.any { it.target === item } &&
                model.uiState.value.entry(target).mentionDestination(target) == destination &&
                when (item) {
                    is ComposerMentionTarget.WorkspaceFile -> workspace.current()
                    is ComposerMentionTarget.Computer ->
                        devices?.value === deviceSnapshot &&
                            deviceSnapshot?.result?.getOrNull()?.contains(item) == true
                    is ComposerMentionTarget.Artifact ->
                        results?.value === artifactSnapshot &&
                            artifactSnapshot?.result?.getOrNull()?.any {
                                it.target == item &&
                                    it.currentSource() ==
                                        ComposerArtifactSource(candidate.sourceChat)
                            } == true
                    is ComposerMentionTarget.Chat -> inputs.directory.containsChat(item)
                }
        }
    }
