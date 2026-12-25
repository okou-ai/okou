package ai.okou.android.entry

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.confirmedDraftIds
import ai.okou.android.chat.draftThreadIdsFromFlags
import ai.okou.android.chat.listDraftFlags
import ai.okou.android.chat.projectUnreadChatIds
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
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

private data class HomeScreenProjectionUpdate(
    val confirmedAt: Long,
    val projection: PriorityChatProjection,
)

private data class ShortcutPublishTrigger(
    val confirmedAt: Long,
    val projection: PriorityChatProjection,
    val foregroundGeneration: Long,
)

/**
 * Process-owned coordinator driving dynamic App Shortcuts and the Status & Chats home-screen widget
 * from a single `collectLatest` pipeline on the application scope.
 *
 * Because `collectLatest` cancels and joins the previous state before starting the next, tracks
 * pending clears by monotonic generation so conflation cannot drop a privacy wipe, and runs clears
 * under [NonCancellable], clears survive Activity teardown and always finish before any recreated
 * session can publish.
 */
class HomeScreenSync(
    private val scope: CoroutineScope,
    private val dynamicShortcuts: () -> OkouDynamicShortcutPublisher?,
    private val widgetSnapshot: () -> StatusChatsWidgetPublisher?,
    private val projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private data class Snapshot(
        val generation: Long,
        val clearGeneration: Long,
        val source: HomeScreenSource,
    )

    private val lock = Any()
    private var activeOwner: Any? = null
    private var generation = 0L
    private var collectorJob: Job? = null
    private var pendingWidgetClear = false
    private val state = MutableStateFlow(Snapshot(0L, 0L, HomeScreenSource.Hold))
    private val settledClearGeneration = MutableStateFlow(0L)
    private val foregroundGeneration = MutableStateFlow(0L)

    internal fun onForeground(owner: Any) {
        synchronized(lock) {
            if (activeOwner !== owner) return
            foregroundGeneration.value += 1
        }
    }

    internal fun update(owner: Any, source: HomeScreenSource): Long {
        val targetClearGeneration: Long
        synchronized(lock) {
            activeOwner = owner
            val current = state.value
            val retryPendingClear = source is HomeScreenSource.Clear && pendingWidgetClear
            if (current.source == source && !retryPendingClear) {
                targetClearGeneration = current.clearGeneration
            } else {
                val next = ++generation
                val nextClear =
                    if (source is HomeScreenSource.Clear) next else current.clearGeneration
                state.value = Snapshot(next, nextClear, source)
                targetClearGeneration = nextClear
            }
            if (collectorJob == null) {
                collectorJob = scope.launch { state.collectLatest(::handle) }
            }
        }
        return targetClearGeneration
    }

    internal suspend fun clearAndAwait(owner: Any) {
        val target = update(owner, HomeScreenSource.Clear)
        settledClearGeneration.first { it >= target }
    }

    internal fun detach(owner: Any) {
        synchronized(lock) {
            if (activeOwner !== owner) return
            activeOwner = null
            val current = state.value
            // Preserve an in-flight Clear so sign-out/unauthorized wipes finish after teardown.
            if (current.source is HomeScreenSource.Active) {
                val next = ++generation
                state.value = Snapshot(next, current.clearGeneration, HomeScreenSource.Hold)
            }
        }
    }

    internal fun close() {
        val job =
            synchronized(lock) {
                activeOwner = null
                pendingWidgetClear = false
                val next = ++generation
                state.value = Snapshot(next, settledClearGeneration.value, HomeScreenSource.Hold)
                collectorJob.also { collectorJob = null }
            }
        job?.cancel()
    }

    private suspend fun handle(snapshot: Snapshot) {
        if (snapshot.clearGeneration > settledClearGeneration.value) {
            withContext(NonCancellable) {
                dynamicShortcuts()?.clear()
                val widgetCleared = widgetSnapshot()?.clear() ?: true
                synchronized(lock) { pendingWidgetClear = !widgetCleared }
                settledClearGeneration.value = snapshot.clearGeneration
            }
        }
        when (val source = snapshot.source) {
            HomeScreenSource.Hold,
            HomeScreenSource.Clear -> Unit
            is HomeScreenSource.Active -> {
                withContext(NonCancellable) {
                    dynamicShortcuts()?.clearIfMismatch(source.identity)
                    val widgetCleared = widgetSnapshot()?.clearIfMismatch(source.identity) ?: true
                    synchronized(lock) { pendingWidgetClear = !widgetCleared }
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
        val rawProjections = flow {
            var cachedInput: HomeScreenChatInput? = null
            var cachedProjection: PriorityChatProjection? = null
            chats.uiState
                .mapNotNull { chatState ->
                    val confirmedAt = chatState.confirmedAt ?: return@mapNotNull null
                    confirmedAt to
                        HomeScreenChatInput(
                            threads = chatState.threads,
                            projects = chatState.projects,
                            indicators = chatState.indicators?.threads.orEmpty(),
                            unreadChatIds = chatState.projectUnreadChatIds(),
                        )
                }
                .distinctUntilChanged()
                .collect { (confirmedAt, input) ->
                    val existing = cachedProjection
                    val projection =
                        if (existing != null && input == cachedInput) {
                            existing
                        } else {
                            projectPriorityChats(
                                    threads = input.threads,
                                    projects = input.projects,
                                    indicators = input.indicators,
                                    unreadChatIds = input.unreadChatIds,
                                    limit = projectionLimit,
                                )
                                .also {
                                    cachedInput = input
                                    cachedProjection = it
                                }
                        }
                    emit(HomeScreenProjectionUpdate(confirmedAt, projection))
                }
        }
        val projectionFlow = rawProjections.distinctUntilChanged().flowOn(projectionDispatcher)
        if (snapshotPublisher == null) {
            combine(projectionFlow, foregroundGeneration) { update, foreground ->
                    ShortcutPublishTrigger(update.confirmedAt, update.projection, foreground)
                }
                .distinctUntilChanged()
                .collect { trigger -> shortcutPublisher?.publish(identity, trigger.projection) }
        } else {
            val localThreadDraftFlagsFlow =
                composer.uiState.map { it.listDraftFlags() }.distinctUntilChanged()
            val confirmedDraftIdsFlow =
                chats.uiState
                    .map { it.threads to it.draftListReadOrder }
                    .distinctUntilChanged()
                    .map { (threads, order) -> threads.confirmedDraftIds() to order }
            val draftIdsFlow =
                combine(confirmedDraftIdsFlow, localThreadDraftFlagsFlow) {
                        (confirmed, order),
                        flags ->
                        draftThreadIdsFromFlags(confirmed, flags, order)
                    }
                    .distinctUntilChanged()
                    .flowOn(projectionDispatcher)
            var lastShortcutTrigger: ShortcutPublishTrigger? = null
            var lastWidgetProjection: PriorityChatProjection? = null
            var lastWidgetDraftIds: Set<String>? = null
            combine(projectionFlow, foregroundGeneration, draftIdsFlow) { update, fg, draftIds ->
                    ShortcutPublishTrigger(update.confirmedAt, update.projection, fg) to draftIds
                }
                .collect { (shortcutTrigger, draftIds) ->
                    val projection = shortcutTrigger.projection
                    if (shortcutPublisher != null && shortcutTrigger != lastShortcutTrigger) {
                        lastShortcutTrigger = shortcutTrigger
                        shortcutPublisher.publish(identity, projection)
                    }
                    if (projection != lastWidgetProjection || draftIds != lastWidgetDraftIds) {
                        lastWidgetProjection = projection
                        lastWidgetDraftIds = draftIds
                        snapshotPublisher.publish(identity, projection, draftIds)
                    }
                }
        }
    }
}
