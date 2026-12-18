package ai.okou.android.entry

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.draftThreadIdsFromFlags
import ai.okou.android.chat.projectUnreadChatIds
import ai.okou.android.chat.threadDraftFlags
import ai.okou.android.widget.MAX_WIDGET_CHATS
import ai.okou.android.widget.StatusChatsWidgetPublisher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface HomeScreenSource {
    data object Hold : HomeScreenSource

    data object Clear : HomeScreenSource

    data class Active(
        val identity: WorkspaceIdentity,
        val chats: ChatListModel? = null,
        val composer: ChatComposerModel? = null,
    ) : HomeScreenSource
}

private data class HomeScreenChatInput(
    val threads: List<ConfirmedChat>,
    val projects: List<ConfirmedProject>,
    val indicators: Map<String, IndicatorsThreadsValue>,
    val unreadChatIds: Set<String>,
)

/**
 * Process-owned coordinator driving dynamic App Shortcuts and the Status & Chats home-screen widget
 * from a single `collectLatest` pipeline on the application scope.
 *
 * Because `collectLatest` cancels and joins the previous state before starting the next and runs
 * privacy clears under [NonCancellable], clears survive Activity teardown and always finish before
 * any recreated session can publish.
 */
class HomeScreenSync(
    private val scope: CoroutineScope,
    private val dynamicShortcuts: () -> OkouDynamicShortcutPublisher?,
    private val widgetSnapshot: () -> StatusChatsWidgetPublisher?,
    private val projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private data class Revision(val generation: Long, val source: HomeScreenSource)

    private val lock = Any()
    private var activeOwner: Any? = null
    private var generation = 0L
    private var collectorJob: Job? = null
    private val state = MutableStateFlow(Revision(0L, HomeScreenSource.Hold))
    private val settledGeneration = MutableStateFlow(0L)

    internal fun update(owner: Any, source: HomeScreenSource): Long {
        val targetGeneration: Long
        synchronized(lock) {
            activeOwner = owner
            val current = state.value
            targetGeneration =
                if (current.source == source) {
                    current.generation
                } else {
                    val next = ++generation
                    state.value = Revision(next, source)
                    next
                }
            if (collectorJob == null) {
                collectorJob = scope.launch { state.collectLatest(::handle) }
            }
        }
        return targetGeneration
    }

    internal suspend fun clearAndAwait(owner: Any) {
        val target = update(owner, HomeScreenSource.Clear)
        settledGeneration.first { it >= target }
    }

    internal fun detach(owner: Any) {
        synchronized(lock) {
            if (activeOwner !== owner) return
            activeOwner = null
            // Preserve an in-flight Clear so sign-out/unauthorized wipes finish after teardown.
            if (state.value.source !is HomeScreenSource.Clear) {
                val next = ++generation
                state.value = Revision(next, HomeScreenSource.Hold)
            }
        }
    }

    internal fun close() {
        val job =
            synchronized(lock) {
                activeOwner = null
                state.value = Revision(++generation, HomeScreenSource.Hold)
                collectorJob.also { collectorJob = null }
            }
        job?.cancel()
    }

    private suspend fun handle(revision: Revision) {
        when (val source = revision.source) {
            HomeScreenSource.Hold -> markSettled(revision.generation)
            HomeScreenSource.Clear -> {
                withContext(NonCancellable) {
                    dynamicShortcuts()?.clear()
                    widgetSnapshot()?.clear()
                    markSettled(revision.generation)
                }
            }
            is HomeScreenSource.Active -> {
                withContext(NonCancellable) {
                    dynamicShortcuts()?.clearIfMismatch(source.identity)
                    widgetSnapshot()?.clearIfMismatch(source.identity)
                    markSettled(revision.generation)
                }
                val chats = source.chats ?: return
                val composer = source.composer ?: return
                collectWorkspace(source.identity, chats, composer)
            }
        }
    }

    private suspend fun collectWorkspace(
        identity: WorkspaceIdentity,
        chats: ChatListModel,
        composer: ChatComposerModel,
    ) {
        val shortcutPublisher = dynamicShortcuts()
        val snapshotPublisher = widgetSnapshot()
        if (shortcutPublisher == null && snapshotPublisher == null) return
        val projectionLimit =
            if (snapshotPublisher != null) MAX_WIDGET_CHATS else MAX_DYNAMIC_SHORTCUTS
        val projectionFlow =
            chats.uiState
                .filter { it.confirmedAt != null }
                .map { chatState ->
                    HomeScreenChatInput(
                        threads = chatState.threads,
                        projects = chatState.projects,
                        indicators = chatState.indicators?.threads.orEmpty(),
                        unreadChatIds = chatState.projectUnreadChatIds(),
                    )
                }
                .distinctUntilChanged()
                .map { input ->
                    projectPriorityChats(
                        threads = input.threads,
                        projects = input.projects,
                        indicators = input.indicators,
                        unreadChatIds = input.unreadChatIds,
                        limit = projectionLimit,
                    )
                }
                .distinctUntilChanged()
                .flowOn(projectionDispatcher)
        if (snapshotPublisher == null) {
            projectionFlow.collect { projection ->
                shortcutPublisher?.publish(identity, projection)
            }
        } else {
            val localThreadDraftFlagsFlow =
                composer.uiState
                    .map { composerState ->
                        threadDraftFlags(composerState.journal?.drafts.orEmpty())
                    }
                    .distinctUntilChanged()
            val confirmedDraftIdsFlow =
                chats.uiState.map { it.draftThreadIds }.distinctUntilChanged()
            val draftIdsFlow =
                combine(confirmedDraftIdsFlow, localThreadDraftFlagsFlow) {
                        confirmedIds,
                        localFlags ->
                        draftThreadIdsFromFlags(confirmedIds, localFlags)
                    }
                    .distinctUntilChanged()
                    .flowOn(projectionDispatcher)
            var lastProjection: PriorityChatProjection? = null
            combine(projectionFlow, draftIdsFlow) { projection, draftIds -> projection to draftIds }
                .collect { (projection, draftIds) ->
                    if (projection !== lastProjection) {
                        lastProjection = projection
                        shortcutPublisher?.publish(identity, projection)
                    }
                    snapshotPublisher.publish(identity, projection, draftIds)
                }
        }
    }

    private fun markSettled(generation: Long) {
        settledGeneration.update { current -> maxOf(current, generation) }
    }
}
