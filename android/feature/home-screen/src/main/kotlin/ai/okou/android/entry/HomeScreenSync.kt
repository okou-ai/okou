package ai.okou.android.entry

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.confirmedDraftIds
import ai.okou.android.chat.resolveDraftThreadIds
import ai.okou.android.widget.MAX_WIDGET_CHATS
import ai.okou.android.widget.StatusChatsWidgetPublisher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    fun onForeground(owner: Any) {
        synchronized(lock) {
            if (activeOwner !== owner) return
            foregroundGeneration.value += 1
        }
    }

    fun update(owner: Any, source: HomeScreenSource): Long {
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

    suspend fun clearAndAwait(owner: Any) {
        val target = update(owner, HomeScreenSource.Clear)
        settledClearGeneration.first { it >= target }
    }

    fun detach(owner: Any) {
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

    fun close() {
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
                source.inputs?.let { collectWorkspace(source.identity, it) }
            }
        }
    }

    private suspend fun collectWorkspace(identity: WorkspaceIdentity, inputs: HomeScreenInputs) {
        val shortcuts = dynamicShortcuts()
        val widget = widgetSnapshot()
        if (shortcuts == null && widget == null) return
        val limit = if (widget == null) MAX_DYNAMIC_SHORTCUTS else MAX_WIDGET_CHATS
        val projected = inputs.confirmedChats().ranked(limit)
        if (widget == null) {
            combine(projected, foregroundGeneration) { state, foreground ->
                    state.shortcutTrigger(foreground)
                }
                .distinctUntilChanged()
                .flowOn(projectionDispatcher)
                .collect { shortcuts?.publish(identity, it.projection) }
            return
        }

        var lastShortcut: ShortcutPublishTrigger? = null
        var lastWidget: WidgetPublishInput? = null
        val drafts = inputs.draftFlags().distinctUntilChanged()
        combine(projected, foregroundGeneration, drafts) { state, foreground, flags ->
                HomeScreenPublishInput(state.shortcutTrigger(foreground), state.widgetInput(flags))
            }
            .distinctUntilChanged()
            .flowOn(projectionDispatcher)
            .collect { (shortcut, snapshot) ->
                if (shortcuts != null && shortcut != lastShortcut) {
                    lastShortcut = shortcut
                    shortcuts.publish(identity, shortcut.projection)
                }
                if (snapshot != lastWidget) {
                    lastWidget = snapshot
                    widget.publish(identity, snapshot.projection, snapshot.draftIds)
                }
            }
    }
}

private fun Flow<HomeScreenChatSnapshot>.ranked(limit: Int) = flow {
    var lastInput: HomeScreenChatInput? = null
    var lastProjection: PriorityChatProjection? = null
    distinctUntilChanged().collect { (input, confirmation) ->
        val cached = lastProjection
        val projection =
            if (cached != null && input == lastInput) {
                cached
            } else {
                projectPriorityChats(
                        threads = input.threads,
                        projects = input.projects,
                        indicators = input.indicators,
                        unreadChatIds = input.unreadChatIds,
                        limit = limit,
                    )
                    .also {
                        lastInput = input
                        lastProjection = it
                    }
            }
        emit(ProjectedHomeScreenState(projection, confirmation))
    }
}

private data class ProjectedHomeScreenState(
    val projection: PriorityChatProjection,
    val confirmation: HomeScreenConfirmation,
) {
    fun shortcutTrigger(foreground: Long) =
        ShortcutPublishTrigger(confirmation.confirmedAt, projection, foreground)

    fun widgetInput(flags: HomeScreenDraftFlags): WidgetPublishInput {
        // Only ranked rows can display a draft. Offscreen markers must not trigger publication.
        val visible = projection.chats.map { it.thread }
        val drafts =
            resolveDraftThreadIds(
                confirmedIds = visible.confirmedDraftIds(),
                confirmedDrafts = flags.saved,
                localOverrides = flags.overrides,
                listReadOrder = confirmation.draftListReadOrder,
            )
        val visibleDrafts = visible.mapNotNullTo(mutableSetOf()) { it.id.takeIf(drafts::contains) }
        return WidgetPublishInput(projection, visibleDrafts, confirmation)
    }
}

private data class ShortcutPublishTrigger(
    val confirmedAt: Long,
    val projection: PriorityChatProjection,
    val foregroundGeneration: Long,
)

private data class WidgetPublishInput(
    val projection: PriorityChatProjection,
    val draftIds: Set<String>,
    val confirmation: HomeScreenConfirmation,
)

private data class HomeScreenPublishInput(
    val shortcut: ShortcutPublishTrigger,
    val widget: WidgetPublishInput,
)
