package ai.okou.android.chat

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
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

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
    val artifacts: ComposerArtifactSearch? = null,
)

// A visible source can be untitled. A missing source withdraws the artifact.
data class ComposerArtifactSource(val title: String?)

class ComposerArtifactMention(
    val target: ComposerMentionTarget.Artifact,
    val currentSource: () -> ComposerArtifactSource?,
)

fun interface MentionRead<T> {
    suspend fun load(): T
}

class ComposerArtifactSearch(
    val invalidations: Flow<Unit>,
    val reads: (query: String, ranked: Boolean) -> Flow<MentionRead<List<ComposerArtifactMention>>>,
)

class ComposerMentionCatalogObservation(
    val initial: ComposerMentionCatalog,
    val updates: Flow<ComposerMentionCatalog>,
)

interface ComposerMentionDirectory {
    fun observe(destination: MentionDestination): ComposerMentionCatalogObservation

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
    private val reads: Flow<MentionRead<T>>,
) : State<MentionSnapshot<T>?> {
    constructor(
        scope: CoroutineScope,
        authorized: () -> Boolean,
        sessionFailure: (Exception) -> Unit,
        read: MentionRead<T>,
    ) : this(scope, authorized, sessionFailure, flowOf(read))

    override var value by mutableStateOf<MentionSnapshot<T>?>(null)
        private set

    private var subscription: Job? = null
    private var current: MentionRead<T>? = null
    private val request: CoalescedRead<MentionSnapshot<T>> =
        CoalescedRead(
            scope = scope,
            canRead = { current != null && authorized() },
            read = { MentionSnapshot(Result.success(checkNotNull(current).load())) },
            onSuccess = { if (!request.pending) value = it },
            onFailure = { error, _ -> value = MentionSnapshot(Result.failure(error)) },
            onSessionFailure = sessionFailure,
        )

    fun resume(invalidations: Flow<Unit>) {
        subscription =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                // Device changes have no replay. Subscribe before dispatch.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    invalidations.collect {
                        value = null
                        request.refresh()
                    }
                }
                // A new search scope can leave other rows selectable while it refills.
                reads.collect { read ->
                    val first = current == null
                    current = read
                    if (first) request.join() else request.refresh()
                }
            }
    }

    fun pause() {
        subscription?.cancel()
        subscription = null
        current = null
        if (authorized()) request.pause() else request.cancel()
        value = null
    }
}

@Composable
internal fun <T> mentionRead(
    invalidations: Flow<Unit>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    read: MentionRead<T>,
): State<MentionSnapshot<T>?> =
    mentionRead(invalidations) { scope -> MentionLookup(scope, authorized, sessionFailure, read) }

@Composable
private fun <T> mentionRead(
    invalidations: Flow<Unit>,
    create: (CoroutineScope) -> MentionLookup<T>,
): State<MentionSnapshot<T>?> {
    // The caller keys this scope by lookup. Leaving the token cancels even a parked retry.
    val scope = rememberCoroutineScope()
    val lookup = remember { create(scope) }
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
        val observation = remember(inputs.directory) { inputs.directory.observe(destination) }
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
            catalog.artifacts
                ?.takeIf { query.length <= 500 }
                ?.let { search ->
                    val ranked by
                        inputs.rankArtifacts.collectAsStateWithLifecycle(initialValue = false)
                    key(query, ranked, search) {
                        mentionRead(search.invalidations) { scope ->
                            val reads =
                                search.reads(query, ranked).onStart { if (!ranked) delay(180) }
                            MentionLookup(scope, inputs.authorized, inputs.sessionFailure, reads)
                        }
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
