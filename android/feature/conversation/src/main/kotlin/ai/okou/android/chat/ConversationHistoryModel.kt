package ai.okou.android.chat

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.continuousRetryDelays
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterSeconds
import ai.okou.android.contentReadCacheIsStale
import ai.okou.android.markContentReadStart
import ai.okou.android.state.KeyedStateStore
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Volatile var entryDisplayVariant = 1
@Volatile var entryHold: kotlinx.coroutines.CompletableDeferred<Unit>? = null

enum class HistoryPhase {
    Loading,
    Ready,
    Failed,
    Missing,
}

data class ConversationUiState(
    val thread: ConfirmedChat? = null,
    val transcript: HistoryTranscript? = null,
    val phase: HistoryPhase = HistoryPhase.Loading,
    val source: ChatListSource? = null,
    val generation: Long = 0,
    val confirmation: HistoryConfirmation? = null,
    val cachedConfirmation: HistoryConfirmation? = null,
    val detail: ThreadDetail? = null,
    val detailPhase: ChatReadPhase = ChatReadPhase.Idle,
    val detailFailure: Exception? = null,
    val initialReadFailed: Boolean = false,
    val refreshStartedStale: Boolean = false,
    val consecutiveReadFailures: Int = 0,
    val readRound: TimeMark? = null,
    /** Exclusive sequence boundary of an incremental realtime publication in this visit. */
    val liveHistoryAfter: Long? = null,
)

/** A completed network read, distinct from both selection identity and the event cursor. */
data class HistoryConfirmation(
    val generation: Long,
    val revision: Long,
    val cursor: HistoryCursor,
    val readBoundary: HistoryReadBoundary?,
)

private const val RecentTimelineBudget = 16L * 1024 * 1024

/** A resolved position with no anchor opens at the latest message. */
internal data class ReadingPosition(val anchor: ConversationAnchor?)

/** Workspace-retained confirmed data. A visible visit owns its separate read session. */
class ConversationHistoryModel(
    val service: ConversationHistoryService,
    private val cache: ConversationHistoryCache,
    parentScope: CoroutineScope? = null,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val onRead: () -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val readCoordinator: ChatReadCoordinator = ChatReadCoordinator(),
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val markRead: suspend (String, HistoryConfirmation) -> Boolean = { id, confirmation ->
        val boundary = checkNotNull(confirmation.readBoundary)
        service.markRead(id, boundary.eventId).lastReadAt != null
    },
    private val projectRead: (String, HistoryConfirmation) -> (() -> Unit)? = { _, _ -> null },
    private val canConfirmCachedRead: (String, HistoryConfirmation) -> Boolean = { _, _ -> false },
    private val recentTimelineBudget: Long = RecentTimelineBudget,
    runUsageService: ConversationRunUsageService? = null,
    remoteAccessVerified: () -> Boolean = { true },
    private val allowCreditAdvice: Boolean = true,
    private val clock: TimeSource = MemorySnapshotClock,
) : ViewModel() {
    private val scope = parentScope ?: viewModelScope
    private val mutable = MutableStateFlow(ConversationUiState())
    val uiState = mutable.asStateFlow()
    private val evictedThreads = mutableSetOf<String>()
    private val unavailable = MutableStateFlow<Set<String>>(emptySet())
    val unavailableThreads: StateFlow<Set<String>> = unavailable.asStateFlow()
    private val observed = KeyedStateStore<String, ConversationUiState>(::snapshotFor)
    val output = RunOutputModel(scope, { mutable.value }, authorized, ::invalidate)
    val runUsage = runUsageService?.let {
        ConversationRunUsageStore(
            it,
            scope,
            { current(generation) && remoteAccessVerified() },
            onFailure = ::reportAuthorization,
            onDenied = { threadId, error -> evictHistory(threadId, error) },
            clock = clock,
        )
    }

    val responseFeedback =
        service.responseFeedback?.let {
            ResponseFeedbackModel(
                it,
                scope,
                { current(generation) && remoteAccessVerified() },
            )
        }

    /** Passive key-addressed observation; never changes active selection or triggers reads. */
    fun observe(threadId: String): StateFlow<ConversationUiState> = observed.observe(threadId)

    private fun publish(next: ConversationUiState) {
        responseFeedback?.historyChanged(
            next.thread?.id?.takeUnless { next.phase == HistoryPhase.Missing },
            next.transcript?.responseRunIds.orEmpty(),
        )
        mutable.value = next
        next.thread?.id?.let { observed.publish(it, next) }
        output.reconcile()
        runUsage?.historyChanged(next.thread?.id, next.transcript?.terminatedRunIds)
    }

    private fun snapshotFor(threadId: String): ConversationUiState {
        if (retired) return ConversationUiState(generation = generation)
        val active = mutable.value
        if (active.thread?.id == threadId) return active
        if (threadId in evictedThreads) {
            return ConversationUiState(
                phase = HistoryPhase.Missing,
                detailPhase = ChatReadPhase.Failed,
            )
        }
        val cached = recent[threadId]
        if (cached != null) {
            return ConversationUiState(
                thread = cached.thread,
                transcript = cached.transcript,
                phase = HistoryPhase.Ready,
                source = ChatListSource.Cache,
            )
        }
        return ConversationUiState(phase = HistoryPhase.Loading)
    }

    private fun inactiveSnapshot(
        state: ConversationUiState,
        threadId: String,
    ): ConversationUiState {
        if (threadId in evictedThreads) {
            return ConversationUiState(
                thread = state.thread,
                phase = HistoryPhase.Missing,
                detailPhase = ChatReadPhase.Failed,
                detailFailure = state.detailFailure,
            )
        }
        val cached = recent[threadId]
        val transcript = cached?.transcript ?: state.transcript
        return ConversationUiState(
            thread = cached?.thread ?: state.thread,
            transcript = transcript,
            phase =
                when {
                    transcript != null -> HistoryPhase.Ready
                    state.phase == HistoryPhase.Failed -> HistoryPhase.Failed
                    else -> HistoryPhase.Loading
                },
            source = if (transcript != null) ChatListSource.Cache else state.source,
            detail = state.detail,
            detailPhase =
                if (state.detail != null && state.detailPhase == ChatReadPhase.Ready)
                    ChatReadPhase.Ready
                else ChatReadPhase.Idle,
            initialReadFailed = transcript == null && state.initialReadFailed,
        )
    }

    private fun markThreadUnavailable(threadId: String) {
        if (evictedThreads.add(threadId)) {
            unavailable.value = evictedThreads.toSet()
        }
    }

    private fun clearThreadMissing(threadId: String) {
        missingThreads.remove(threadId)
        if (evictedThreads.remove(threadId)) {
            unavailable.value = evictedThreads.toSet()
        }
    }

    private fun clearAllMissingThreads() {
        missingThreads.clear()
        evictedThreads.clear()
        unavailable.value = emptySet()
    }

    fun invalidateUsage(threadId: String? = null) {
        runUsage?.invalidate(threadId)
    }

    private val sync = ConversationHistorySync(service, dispatcher)
    private var generation = 0L
    private var retired = false
    private var revision = 0L
    private var readAttempt = 0L
    private var job: Job? = null
    private var foregroundDetail: HistoryReadRequest? = null
    private var visit: ConversationReadSession? = null
    private var resourcesVisible = false
    private val historyVisible: Boolean
        get() = visit != null || resourcesVisible

    // The history owner's authorization scopes each chat's last result to this workspace.
    private val followups = LinkedHashMap<String, ConversationFollowupResult>(16, 0.75f, true)

    private data class ConfirmedTimeline(
        val thread: ConfirmedChat,
        val history: CachedHistory,
        val transcript: HistoryTranscript,
        val retentionCost: Long,
    )

    private var confirmed: ConfirmedTimeline? = null
    // The active timeline is kept separately. Only inactive visits count toward this limit.
    private val recent = linkedMapOf<String, ConfirmedTimeline>()
    private val reading = linkedMapOf<String, ReadingPosition>()
    private var readingLoad: Job? = null
    private var readingWrite: Job? = null

    internal fun cachedReadingPosition(threadId: String): ReadingPosition? = reading[threadId]

    suspend fun restoreReadingAnchor(threadId: String): ConversationAnchor? {
        if (threadId !in reading && threadId == mutable.value.thread?.id) readingLoad?.join()
        return (reading[threadId] ?: loadReadingPosition(threadId)).anchor
    }

    private suspend fun loadReadingPosition(threadId: String): ReadingPosition {
        android.os.Trace.beginSection("entry:position-start")
        android.os.Trace.endSection()
        val stored = cache.loadReadingAnchor(threadId)
        android.os.Trace.beginSection("entry:position-return")
        android.os.Trace.endSection()
        currentCoroutineContext().ensureActive()
        // A scroll or loss of access during the read takes precedence over disk.
        return reading[threadId] ?: cacheReadingAnchor(threadId, stored)
    }

    fun rememberReadingAnchor(threadId: String, anchor: ConversationAnchor?) {
        if (
            !current(generation) ||
                mutable.value.thread?.id != threadId ||
                mutable.value.phase == HistoryPhase.Missing
        )
            return
        if (reading[threadId]?.let { it.anchor == anchor } == true) return
        cacheReadingAnchor(threadId, anchor)
        val previousWrite = readingWrite
        readingWrite = scope.launch {
            // Preserve the order of the UI actions across the IO dispatcher.
            previousWrite?.join()
            cache.saveReadingAnchor(threadId, anchor)
        }
    }

    private fun cacheReadingAnchor(threadId: String, anchor: ConversationAnchor?): ReadingPosition {
        val position = ReadingPosition(anchor)
        reading.remove(threadId)
        reading[threadId] = position
        if (reading.size > 4) reading.remove(reading.keys.first())
        return position
    }

    fun checkpoint(threadId: String): HistoryCheckpoint? =
        confirmed?.history?.checkpoint?.takeIf { current(generation) && it.threadId == threadId }

    internal fun cachedFollowup(
        threadId: String,
        generation: Long,
        key: String,
    ): ConversationFollowupResult? {
        val state = mutable.value
        if (
            !current(generation) ||
                state.thread?.id != threadId ||
                state.phase == HistoryPhase.Missing
        )
            return null
        return followups[threadId]?.takeIf { it.key == key }
    }

    private fun rememberFollowup(threadId: String, result: ConversationFollowupResult) {
        followups[threadId] = result
        if (followups.size > 16) {
            val activeThread = mutable.value.thread?.id
            followups.keys.firstOrNull { it != activeThread }?.let(followups::remove)
        }
    }

    private val dirty = mutableMapOf<String, PendingHistory>()
    // Preserve the foreground missing screen across navigation until the next successful read.
    private val missingThreads = mutableSetOf<String>()

    private data class HistoryRetry(val deadline: TimeMark, val nextIndex: Int, val failures: Int)

    private class HistoryCatchUp(val job: Job, var liveVisit: ConversationReadSession?)

    private var scheduledRetry: HistoryRetry? = null
    private var pendingCatchUp: HistoryCatchUp? = null
    private var resyncRevision = 0L

    private fun clearPendingCatchUp() {
        pendingCatchUp?.job?.cancel()
        pendingCatchUp = null
    }

    private fun cancelHistoryRead(keepRetry: Boolean = false) {
        if (!keepRetry) scheduledRetry = null
        // Cancelling the read can immediately resume a catch-up waiting in join().
        clearPendingCatchUp()
        job?.cancel()
    }

    private val detailRead =
        CoalescedRead(
            scope = scope,
            canRead = { !retired && authorized() && mutable.value.thread != null },
            onStart = {
                publish(
                    mutable.value.copy(detailPhase = ChatReadPhase.Loading, detailFailure = null),
                )
            },
            read = { mutable.value.thread?.let { readForegroundDetail(it.id) } },
            onSuccess = ::publishDetail,
            isAccessDenied = { it is ApiFailure.Http && (it.status == 403 || it.status == 404) },
            onSessionFailure = ::reportAuthorization,
            onFailure = { error, denied ->
                val current = mutable.value
                if (denied) {
                    current.thread?.let { evictHistory(it.id, error) }
                } else {
                    publish(current.copy(detailPhase = ChatReadPhase.Failed, detailFailure = error))
                }
            },
        )

    private fun current(ticket: Long) = !retired && authorized() && ticket == generation

    private fun isCurrentRead(ticket: Long, attempt: Long) =
        current(ticket) && attempt == readAttempt

    private suspend fun requireCurrent(ticket: Long) {
        currentCoroutineContext().ensureActive()
        if (!current(ticket)) throw CancellationException("Conversation owner retired")
    }

    private suspend fun requireCurrentRead(ticket: Long, attempt: Long) {
        requireCurrent(ticket)
        if (attempt != readAttempt) throw CancellationException("Conversation read superseded")
    }

    fun open(thread: ConfirmedChat, refreshIfSame: Boolean = false) {
        if (retired || !authorized()) return
        val previous = mutable.value
        if (previous.thread?.id == thread.id) {
            confirmed = confirmed?.copy(thread = thread)
            publish(previous.copy(thread = thread))
            if (refreshIfSame) {
                val hadInFlightRead = job?.isActive == true
                refresh()
                if (hadInFlightRead) refreshAfterSend(thread.id)
            }
            return
        }
        generation++
        cancelHistoryRead()
        detailRead.cancel()
        visit?.close()
        visit = null
        resourcesVisible = false
        output.visible(false)
        val restored = recent.remove(thread.id)?.copy(thread = thread)
        confirmed
            ?.takeIf { it.retentionCost <= recentTimelineBudget }
            ?.let {
                recent[it.history.checkpoint.threadId] = it
            }
        while (recent.size > 3 || recent.values.sumOf { it.retentionCost } > recentTimelineBudget) {
            recent.remove(recent.keys.first())
        }
        previous.thread?.id?.let { previousId ->
            observed.updateIfMounted(previousId) { inactiveSnapshot(previous, previousId) }
        }
        confirmed = restored
        // Start the independent position read alongside history, before the route is mounted.
        readingLoad?.cancel()
        readingLoad =
            if (entryDisplayVariant == 0 || thread.id in reading) null
            else scope.launch { loadReadingPosition(thread.id) }
        publish(
            ConversationUiState(
                thread = thread,
                transcript = restored?.transcript,
                phase =
                    if (thread.id in missingThreads) HistoryPhase.Missing else HistoryPhase.Loading,
                source = restored?.let { ChatListSource.Cache },
                generation = generation,
                cachedConfirmation =
                    restored?.let {
                        HistoryConfirmation(
                            generation,
                            ++revision,
                            it.history.checkpoint.cursor,
                            it.transcript.readBoundary,
                        )
                    },
            ),
        )
        refresh()
    }

    fun beginVisit(threadId: String, generation: Long): ConversationReadSession? {
        if (mutable.value.thread?.id != threadId || !current(generation)) return null
        visit?.close()
        return ConversationReadSession(
                threadId,
                service,
                scope,
                { current(generation) && mutable.value.phase != HistoryPhase.Missing },
                { mutable.value.confirmation },
                ::reportAuthorization,
                onRead,
                readCoordinator,
                markRead,
                { projectRead(threadId, it) },
                responseFeedback = responseFeedback,
                cachedFollowup = { key -> cachedFollowup(threadId, generation, key) },
                rememberFollowup = { result -> rememberFollowup(threadId, result) },
                currentCachedConfirmation = {
                    val state = mutable.value
                    state.cachedConfirmation?.takeIf { cached ->
                        state.confirmation == null && canConfirmCachedRead(threadId, cached)
                    }
                },
            )
            .also {
                visit = it
                output.visible(true)
                refresh()
            }
    }

    fun endVisit(value: ConversationReadSession) {
        value.close()
        if (visit === value) {
            visit = null
            output.visible(false)
            pauseRetryIfHidden()
        }
    }

    /** The Resources page refreshes history without marking messages read or streaming output. */
    fun setResourcesVisible(threadId: String, visible: Boolean) {
        if (threadId != mutable.value.thread?.id) return
        resourcesVisible = visible
        if (visible) invalidate(threadId) else pauseRetryIfHidden()
    }

    private fun pauseRetryIfHidden() {
        if (!historyVisible && mutable.value.consecutiveReadFailures > 0) {
            cancelHistoryRead(keepRetry = true)
        }
    }

    fun readSessionFor(threadId: String): ConversationReadSession? = visit?.takeIf {
        mutable.value.thread?.id == threadId
    }

    fun refresh() {
        refreshHistory()
        detailRead.join()
    }

    /** Reads now, even while a failing read waits for its next attempt. */
    fun retry() {
        cancelHistoryRead()
        refresh()
    }

    private fun refreshHistory(liveVisit: ConversationReadSession? = null) {
        val state = mutable.value
        val thread = state.thread ?: return
        if (retired || !authorized() || scheduledRetry != null && !historyVisible) return
        if (job?.isActive == true) {
            // A failed request may still be observing a warm commit. A retry takes it over.
            if (state.phase != HistoryPhase.Failed && state.readRound != null) return
            cancelHistoryRead(keepRetry = true)
        }
        val ticket = generation
        val attempt = ++readAttempt
        val resyncAtStart = resyncRevision
        val liveBaseline =
            confirmed?.history?.checkpoint?.takeIf {
                liveVisit != null && liveVisit === visit && state.phase == HistoryPhase.Ready
            }
        val missing = thread.id in missingThreads
        val readRound = state.readRound ?: markContentReadStart(clock)
        val startedAt = wallMillis()
        val cachedConfirmation =
            if (missing) null
            else
                state.cachedConfirmation.takeIf { state.phase == HistoryPhase.Loading }
                    ?: confirmed?.let {
                        HistoryConfirmation(
                            ticket,
                            ++revision,
                            it.history.checkpoint.cursor,
                            it.transcript.readBoundary,
                        )
                    }
        publish(
            state.copy(
                phase = if (missing) HistoryPhase.Missing else HistoryPhase.Loading,
                confirmation = null,
                cachedConfirmation = cachedConfirmation,
                refreshStartedStale =
                    confirmed?.history?.let {
                        contentReadCacheIsStale(it.confirmedAt, startedAt)
                    } == true,
                readRound = readRound,
                consecutiveReadFailures = scheduledRetry?.failures ?: 0,
                initialReadFailed = false,
            ),
        )
        // Enter the cancellation handler before another lifecycle event can end the visit.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            job = coroutineContext.job
            try {
                val warming = cache.pendingWarmWrite(thread.id)
                showCachedHistory(thread.id, ticket, attempt, startedAt)
                // Neither the first frame nor the network read waits for the writer.
                val update = warming?.let { pending ->
                    launch {
                        if (thread.id in pending.await())
                            showCachedHistory(thread.id, ticket, attempt, startedAt)
                    }
                }
                val (saved, fetched) = readWithRetry(thread.id, ticket, attempt)
                update?.cancel()
                var next = CachedHistory(fetched.checkpoint, wallMillis())
                requireCurrentRead(ticket, attempt)
                dirty[thread.id] = cache.trackPendingHistory(next, saved)
                try {
                    val committed = cache.saveHistory(next.checkpoint, next.confirmedAt, saved)
                    val disk = committed ?: cache.loadHistory(thread.id)
                    requireCurrentRead(ticket, attempt)
                    if (disk != null) {
                        next = disk
                        dirty.remove(thread.id)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    requireCurrentRead(ticket, attempt)
                    Log.w("ConversationHistory", "Could not save the conversation history cache")
                }
                // Room may select a different prefix at the same cursor.
                val currentThread = mutable.value.thread ?: thread
                val timeline =
                    confirmed
                        ?.takeIf { it.history.checkpoint === next.checkpoint }
                        ?.copy(thread = currentThread, history = next)
                        ?: projectTimeline(currentThread, next)
                requireCurrentRead(ticket, attempt)
                acceptTimeline(timeline)
                val transcript = timeline.transcript
                val networkConfirmation =
                    mutable.value.cachedConfirmation?.takeIf {
                        it.cursor == next.checkpoint.cursor &&
                            it.readBoundary == transcript.readBoundary
                    }
                        ?: HistoryConfirmation(
                            ticket,
                            ++revision,
                            next.checkpoint.cursor,
                            transcript.readBoundary,
                        )
                publish(
                    mutable.value.copy(
                        transcript = transcript,
                        phase = HistoryPhase.Ready,
                        source = ChatListSource.Network,
                        initialReadFailed = false,
                        refreshStartedStale = false,
                        readRound = null,
                        consecutiveReadFailures = 0,
                        // Equal rows still complete a new read; StateFlow may conflate phases.
                        confirmation = networkConfirmation,
                        cachedConfirmation = null,
                        liveHistoryAfter =
                            liveBaseline
                                ?.takeIf {
                                    visit === liveVisit &&
                                        resyncRevision == resyncAtStart &&
                                        saved?.checkpoint === it &&
                                        fetched.appendedInSinglePage &&
                                        next.checkpoint === fetched.checkpoint
                                }
                                ?.cursor
                                ?.seqId,
                    ),
                )
            } catch (cancelled: CancellationException) {
                if (isCurrentRead(ticket, attempt)) {
                    publish(
                        mutable.value.copy(
                            readRound = null,
                            refreshStartedStale = false,
                            consecutiveReadFailures = 0,
                        ),
                    )
                }
                throw cancelled
            } catch (error: Exception) {
                requireCurrentRead(ticket, attempt)
                if (error is ApiFailure.Http && error.status in setOf(403, 404)) {
                    evictHistory(thread.id, error)
                } else {
                    reportAuthorization(error)
                    if (isCurrentRead(ticket, attempt)) {
                        val state = mutable.value
                        val unavailable = thread.id in missingThreads
                        val retryable = !unavailable && chatReadRetryDelayMillis(error, 0) != null
                        publish(
                            state.copy(
                                phase =
                                    if (unavailable) HistoryPhase.Missing else HistoryPhase.Failed,
                                // A transient read can end before the visible visit starts its
                                // retries. Keep the same initial feedback across that handoff.
                                initialReadFailed =
                                    !unavailable && state.transcript == null && !retryable,
                                refreshStartedStale = false,
                                readRound =
                                    readRound.takeIf { state.transcript == null && retryable },
                                consecutiveReadFailures = 0,
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun showCachedHistory(
        threadId: String,
        ticket: Long,
        attempt: Long,
        startedAt: Long,
    ) {
        val retained = confirmed?.history
        val pending = dirty[threadId]
        entryHold?.await()
        android.os.Trace.beginAsyncSection("entry:restore", attempt.toInt())
        val saved =
            try {
                cache.restoreHistory(threadId, retained, pending)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                requireCurrentRead(ticket, attempt)
                Log.w("ConversationHistory", "Could not read the conversation history cache")
                pending?.history
            } finally {
                android.os.Trace.endAsyncSection("entry:restore", attempt.toInt())
            }
        requireCurrentRead(ticket, attempt)
        if (saved == null || saved === retained) return
        val currentThread = mutable.value.thread?.takeIf { it.id == threadId } ?: return
        val timeline = projectTimeline(currentThread, saved)
        requireCurrentRead(ticket, attempt)
        android.os.Trace.beginSection("entry:publish")
        android.os.Trace.endSection()
        if (pending != null && saved !== pending.history) dirty.remove(threadId)
        acceptTimeline(timeline)
        val state = mutable.value
        // A failed retry keeps the missing screen until a fresh read restores access.
        val failed = state.phase == HistoryPhase.Failed || state.readRound == null
        publish(
            state.copy(
                transcript = timeline.transcript,
                phase = if (failed) HistoryPhase.Failed else HistoryPhase.Loading,
                source = ChatListSource.Cache,
                initialReadFailed = false,
                readRound = state.readRound.takeUnless { failed },
                refreshStartedStale =
                    !failed && contentReadCacheIsStale(saved.confirmedAt, startedAt),
                cachedConfirmation =
                    HistoryConfirmation(
                        ticket,
                        ++revision,
                        saved.checkpoint.cursor,
                        timeline.transcript.readBoundary,
                    ),
            ),
        )
    }

    private fun acceptTimeline(timeline: ConfirmedTimeline) {
        confirmed = timeline
        val threadId = timeline.thread.id
        readCoordinator.observeHistory(threadId, timeline.transcript.readBoundary)
        clearThreadMissing(threadId)
    }

    private suspend fun projectTimeline(
        thread: ConfirmedChat,
        history: CachedHistory,
    ): ConfirmedTimeline =
        withContext(dispatcher) {
            val limit = recentTimelineBudget + 1
            var cost = 0L
            for (row in history.checkpoint.rows) {
                ensureActive()
                cost += row.estimatedRetentionCost(limit - cost)
                if (cost >= limit) break
            }
            android.os.Trace.beginSection("entry:history")
            val transcript = projectHistory(history.checkpoint, allowCreditAdvice)
            android.os.Trace.endSection()
            ensureActive()
            // Finish the first display on this dispatcher before publishing or retaining it.
            android.os.Trace.beginSection("entry:rows")
            transcript.savedConversation
            android.os.Trace.endSection()
            ConfirmedTimeline(thread, history, transcript, cost)
        }

    private suspend fun readWithRetry(
        threadId: String,
        ticket: Long,
        attempt: Long,
    ): Pair<CachedHistory?, HistorySyncResult> {
        while (true) {
            val retry = scheduledRetry
            if (retry != null) {
                delay(-retry.deadline.elapsedNow())
                requireCurrentRead(ticket, attempt)
                if (!historyVisible) throw CancellationException("Conversation history hidden")
                scheduledRetry = null
            }
            // Every attempt covers all updates received before dispatch, including during backoff.
            clearPendingCatchUp()
            try {
                // A warm commit can change the displayed timeline during a request. Verify
                // each response against the exact baseline used to fetch it.
                val baseline = confirmed?.history
                val result = sync.read(threadId, baseline?.checkpoint)
                return baseline to
                    if (retry == null) result else result.copy(appendedInSinglePage = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrentRead(ticket, attempt)
                val index = retry?.nextIndex ?: 0
                val retryDelay = chatReadRetryDelayMillis(error, index) ?: throw error
                // A late failure keeps the same backoff even without a server delay.
                val failures = ((retry?.failures ?: 0) + 1).coerceAtMost(continuousRetryDelays.size)
                scheduledRetry =
                    HistoryRetry(
                        clock.markNow() + retryDelay.milliseconds,
                        nextContinuousRetryIndex(index, error.retryAfterSeconds()),
                        failures,
                    )
                // Resources needs one queued refresh, even if a warm writer is still pending.
                val refreshResources = resourcesVisible && pendingCatchUp != null
                if (visit == null && !refreshResources) throw error
                publish(mutable.value.copy(consecutiveReadFailures = failures))
            }
        }
    }

    private fun publishDetail(detail: ThreadDetail) {
        publish(
            mutable.value.copy(
                detail = detail,
                detailPhase = ChatReadPhase.Ready,
                detailFailure = null,
            ),
        )
    }

    private suspend fun confirmAccess(threadId: String, request: HistoryReadRequest) {
        currentCoroutineContext().ensureActive()
        if (retired || !authorized()) throw CancellationException("Conversation owner retired")
        cache.confirmAccess(threadId, request)
    }

    // Control and recovery checks do not publish a timeline, but each snapshot or page
    // checks access to the same history. Keep command and account failures outside this read.
    suspend fun readBackgroundHistory(
        threadId: String,
        reader: ConversationHistorySync,
        cached: HistoryCheckpoint? = checkpoint(threadId),
    ): HistoryCheckpoint {
        lateinit var request: HistoryReadRequest
        val result =
            try {
                reader.synchronize(threadId, cached) { request = cache.beginHistoryRead(threadId) }
            } catch (error: ApiFailure.Http) {
                currentCoroutineContext().ensureActive()
                if (!retired && authorized() && (error.status == 403 || error.status == 404))
                    evictHistory(threadId, error, request)
                throw error
            }
        confirmAccess(threadId, request)
        return result
    }

    private suspend fun fetchDetail(threadId: String, request: HistoryReadRequest): ThreadDetail {
        val detail = service.threadDetail(threadId)
        confirmAccess(threadId, request)
        return detail
    }

    // Register each attempt separately. Another check can start during retry backoff.
    private suspend fun readForegroundDetail(threadId: String): ThreadDetail {
        val request = cache.beginDetailRead(threadId)
        foregroundDetail = request
        return try {
            fetchDetail(threadId, request)
        } finally {
            if (foregroundDetail === request) foregroundDetail = null
        }
    }

    suspend fun readBackgroundDetail(threadId: String): ThreadDetail? {
        val request = cache.beginDetailRead(threadId)
        return try {
            val detail = fetchDetail(threadId, request)
            // The same endpoint can satisfy an older open-chat read, never a history read.
            val pending = foregroundDetail
            if (
                pending != null &&
                    pending.order < request.order &&
                    detailRead.running &&
                    mutable.value.thread?.id == threadId
            ) {
                val invalidated = detailRead.pending
                detailRead.cancel()
                publishDetail(detail)
                if (invalidated) invalidateDetail(threadId)
            }
            detail
        } catch (error: ApiFailure.Http) {
            currentCoroutineContext().ensureActive()
            if (error.status != 403 && error.status != 404) throw error
            if (retired || !authorized() || cache.isDetailAccessSuperseded(request)) return null
            if (cache.acceptsHistoryRead(threadId, request)) evictHistory(threadId, error, request)
            throw error
        }
    }

    private fun showMissing(threadId: String, error: Exception?) {
        readAttempt++
        cancelHistoryRead()
        detailRead.cancel()
        readCoordinator.stopPending(threadId)
        visit?.clearFollowup()
        confirmed = null
        missingThreads.add(threadId)
        markThreadUnavailable(threadId)
        publish(
            mutable.value.copy(
                transcript = null,
                source = null,
                phase = HistoryPhase.Missing,
                confirmation = null,
                cachedConfirmation = null,
                initialReadFailed = false,
                refreshStartedStale = false,
                readRound = null,
                consecutiveReadFailures = 0,
                detail = null,
                detailPhase = ChatReadPhase.Failed,
                detailFailure = error,
            ),
        )
    }

    fun forgetDeletedHistory(threadId: String) {
        evictHistory(threadId, null)
    }

    suspend fun forgetWarmedHistory(
        baseline: HistoryWarmBaseline,
        error: ApiFailure.Http,
    ) {
        if (retired || !authorized()) return
        evictHistory(baseline.threadId, error, baseline.request).await().getOrThrow()
    }

    // Decide once before yielding Main. The workspace owns cleanup even if the warmer stops.
    private fun evictHistory(
        threadId: String,
        error: Exception?,
        request: HistoryReadRequest? = null,
    ): Deferred<Result<Unit>> =
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                cache.deleteHistory(threadId, request, readingWrite) {
                    followups.remove(threadId)
                    runUsage?.forget(threadId)
                    recent.remove(threadId)
                    dirty.remove(threadId)
                    cacheReadingAnchor(threadId, null)
                    markThreadUnavailable(threadId)
                    if (mutable.value.thread?.id == threadId) {
                        showMissing(threadId, error)
                    } else {
                        readCoordinator.stopPending(threadId)
                        observed.updateIfMounted(threadId) { previous ->
                            ConversationUiState(
                                thread = previous.thread,
                                phase = HistoryPhase.Missing,
                                detailPhase = ChatReadPhase.Failed,
                                detailFailure = error,
                            )
                        }
                    }
                }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ConversationHistory", "Could not delete the conversation history cache")
                Result.failure(error)
            }
        }

    fun refreshAfterSend(threadId: String) {
        invalidate(threadId)
        invalidateDetail(threadId)
    }

    fun invalidate(threadId: String? = null) = invalidateHistory(threadId, live = false)

    fun invalidateLive(threadId: String) = invalidateHistory(threadId, live = true)

    private fun invalidateHistory(threadId: String?, live: Boolean) {
        val selected = mutable.value.thread ?: return
        if (retired || !authorized() || threadId != null && threadId != selected.id) return
        if (threadId == null) resyncRevision++
        if (scheduledRetry != null) return refreshHistory()
        pendingCatchUp?.let {
            // An ordinary catch-up takes precedence over live animation in either order.
            if (!live) it.liveVisit = null
            return
        }
        val catchUp =
            scope.launch(start = CoroutineStart.LAZY) {
                job?.join()
                val liveVisit = pendingCatchUp?.liveVisit
                pendingCatchUp = null
                refreshHistory(liveVisit)
            }
        pendingCatchUp = HistoryCatchUp(catchUp, visit.takeIf { live })
        catchUp.start()
    }

    fun invalidateDetail(threadId: String? = null) {
        val selected = mutable.value.thread ?: return
        if (threadId == null || threadId == selected.id) detailRead.refresh()
    }

    internal suspend fun awaitConfirmedHistory(threadId: String): HistoryConfirmation? {
        val selected = mutable.value
        if (selected.thread?.id != threadId) return null
        val ticket = generation
        while (true) {
            requireCurrent(ticket)
            val active = pendingCatchUp?.job ?: job
            if (active?.isActive == true) {
                active.join()
                continue
            }
            val current = mutable.value
            if (current.thread?.id != threadId || current.phase == HistoryPhase.Missing) {
                return null
            }
            if (
                current.phase == HistoryPhase.Ready &&
                    current.source == ChatListSource.Network &&
                    current.confirmation != null
            ) {
                return current.confirmation
            }
            mutable.first {
                it.generation != ticket ||
                    it.phase == HistoryPhase.Missing ||
                    (it.phase == HistoryPhase.Ready &&
                        it.source == ChatListSource.Network &&
                        it.confirmation != null)
            }
            requireCurrent(ticket)
        }
    }

    internal suspend fun searchMessageIsMissing(threadId: String, sequence: Long): Boolean {
        val selected = mutable.value
        if (selected.thread?.id != threadId || selected.hasSearchMessage(sequence)) return false
        val ticket = generation
        job?.join()
        requireCurrent(ticket)
        val latest = mutable.value
        if (latest.hasSearchMessage(sequence)) return false
        // The search index can be ahead of this visit's last synchronized history.
        if (
            latest.phase != HistoryPhase.Missing &&
                (latest.confirmation?.cursor?.seqId ?: 0L) < sequence
        ) {
            refreshHistory()
        }
        val resolved = mutable.first {
            it.generation != ticket ||
                it.phase == HistoryPhase.Ready ||
                it.phase == HistoryPhase.Missing
        }
        requireCurrent(ticket)
        return !resolved.hasSearchMessage(sequence)
    }

    private fun ConversationUiState.hasSearchMessage(sequence: Long) =
        transcript?.searchMessage(sequence) != null

    private fun reportAuthorization(error: Exception) {
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    override fun onCleared() = close()

    fun close() {
        retired = true
        output.close()
        runUsage?.close()
        responseFeedback?.close()
        generation++
        cancelHistoryRead()
        detailRead.cancel()
        visit?.close()
        visit = null
        readCoordinator.close()
        followups.clear()
        confirmed = null
        recent.clear()
        readingLoad?.cancel()
        reading.clear()
        dirty.clear()
        clearAllMissingThreads()
        val cleared = ConversationUiState(generation = generation)
        mutable.value = cleared
        observed.clear { cleared }
    }
}
