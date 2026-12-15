package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Permissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class ConnectorCardPhase {
    Initial,
    Reading,
    Ready,
    CheckingPolicy,
    Applying,
    Applied,
    ReadFailed,
    ApplyFailed,
    Unavailable,
}

internal interface ConnectorCardEntry {
    val request: ConnectorConversationRequest
    val phase: Phase
    val followup: FollowupState
    val retainWhenHidden: Boolean
    val followupPrompt: String?
        get() = request.prompt
}

// The two stores share the same visibility, receipt subscription and off-screen budget.
internal class ConnectorCardSession(
    composer: ChatComposerService,
    val onAccepted: (String) -> Unit,
    val onSessionFailure: (ApiFailure) -> Unit,
    val scope: CoroutineScope,
    val ownerOf: (String) -> ConnectorCardStore<*>?,
    val history: StateFlow<ConversationUiState>? = null,
    val overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
) {
    val continuation = ChatActionContinuation(composer, history)
    val cards = ConversationCardTracker<String>(scope)

    init {
        if (history != null) {
            scope.launch {
                history
                    .map { it.thread?.id to it.transcript?.inputReceipts }
                    .distinctUntilChanged()
                    .collect { (threadId, receipts) ->
                        if (threadId == null || receipts.isNullOrEmpty()) return@collect
                        for (id in cards.visibleKeys) {
                            ownerOf(id)?.reconcileReceipt(id, threadId, receipts[id])
                        }
                    }
            }
        }
    }
}

/** Shared ordering of reads, receipts and retries for connector cards. */
internal abstract class ConnectorCardStore<E : ConnectorCardEntry>(
    private val session: ConnectorCardSession,
) {
    protected val scope = session.scope
    protected val continuation = session.continuation
    private val cards = session.cards
    private val mutable = MutableStateFlow<Map<String, E>>(emptyMap())
    val entries = mutable.asStateFlow()
    private val activeReads = mutableSetOf<String>()
    private val followups = mutableSetOf<String>()

    protected abstract fun initial(request: ConnectorConversationRequest): E

    protected abstract fun E.withStatus(
        phase: Phase = this.phase,
        followup: FollowupState = this.followup,
    ): E

    protected abstract suspend fun load(entry: E): E

    protected abstract suspend fun verifyFollowup(entry: E): E

    protected fun isVisible(id: String) = cards.isVisible(id)

    protected fun refreshVisible(matches: (String, E) -> Boolean) {
        for (id in cards.visibleKeys) {
            val entry = entries.value[id] ?: continue
            if (matches(id, entry)) prepare(id, entry.request)
        }
    }

    fun currentEntry(id: String): E? = entries.value[id]?.let { reconcileEntry(id, it) }

    fun observeEntry(id: String): Flow<E?> {
        val entry = entries.map { it[id] }.distinctUntilChanged()
        val receipts =
            session.history
                ?.map { it.thread?.id to it.transcript?.inputReceipts?.get(id) }
                ?.distinctUntilChanged() ?: return entry
        return combine(entry, receipts) { current, (threadId, recorded) ->
                current?.let { value ->
                    reconcileEntry(value, recorded.takeIf { value.request.threadId == threadId })
                }
            }
            .distinctUntilChanged()
    }

    fun reconcileReceipt(id: String, threadId: String, recorded: FollowupDelivery?) {
        val entry = entries.value[id] ?: return
        if (entry.request.threadId != threadId) return
        val reconciled = reconcileEntry(entry, recorded)
        if (reconciled != entry) put(id, reconciled)
    }

    // A member link can supply an existing authorization receipt ID. Count every mounted
    // copy, but only the original store may prepare the request or consume its receipt.
    internal fun activate(id: String, request: ConnectorConversationRequest): Boolean {
        val first = cards.activate(id)
        val owner = session.ownerOf(id)
        if (owner != null && owner !== this) return false
        if (!first) return true
        // Start any outstanding receipt check before projecting a queued row as sent.
        prepare(id, request)
        val entry = entries.value[id]
        if (entry?.request == request && reconcileEntry(id, entry) != entry) put(id, entry)
        return true
    }

    fun deactivate(id: String) {
        if (cards.deactivate(id)) session.ownerOf(id)?.onHidden(id)
    }

    protected open fun onHidden(id: String) {
        pruneInactive(id)
    }

    private fun prepare(id: String, request: ConnectorConversationRequest) {
        val entry = entries.value[id] ?: initial(request)
        if (entry.request != request) return
        when {
            entry.followup == FollowupState.Unconfirmed -> {
                complete(id, entry, recheck = true)
                return
            }
            entry.followup == FollowupState.Sending -> {
                cards.requestPending(id)
                return
            }
            entry.followup.isSettled -> return
        }
        when (entry.phase) {
            Phase.Reading,
            Phase.CheckingPolicy,
            Phase.Applying -> {
                cards.requestPending(id)
                return
            }
            Phase.Initial,
            Phase.ReadFailed,
            Phase.Ready,
            Phase.ApplyFailed -> Unit
            Phase.Applied,
            Phase.Unavailable -> if (request.action !is Permissions) return
        }
        startRead(id, entry)
        scope.launch {
            try {
                val loaded =
                    readWithBoundedRetry({ scope.isActive }) {
                        // The last copy may have left during backoff. Recheck on activation.
                        if (!isVisible(id)) return@readWithBoundedRetry entry
                        val recorded = followupDelivery(id, request)
                        if (recorded != null) {
                            entry.withStatus(
                                phase = Phase.Applied,
                                followup = recorded.toFollowupState(),
                            )
                        } else {
                            load(entry)
                        }
                    }
                val current = entries.value[id] ?: return@launch
                if (current.phase == Phase.Reading && current.followup == FollowupState.Idle) {
                    put(id, loaded)
                } else if (current.followup.isReceipt && loaded.followup.isReceipt) {
                    put(
                        id,
                        current.withStatus(
                            followup =
                                current.followup.reconcileFollowup(
                                    loaded.followup,
                                    FollowupState.Rejected,
                                    FollowupState.Revoked,
                                ),
                        ),
                    )
                }
            } catch (error: ApiFailure) {
                val current = entries.value[id]
                if (current?.phase != Phase.Reading || current.followup != FollowupState.Idle)
                    return@launch
                put(
                    id,
                    entry.withStatus(
                        phase =
                            when {
                                error.targetUnavailable() -> Phase.Unavailable
                                entry.phase == Phase.ApplyFailed && error.isTransientApiFailure() ->
                                    Phase.ApplyFailed
                                else -> Phase.ReadFailed
                            },
                    ),
                )
                report(error)
            } finally {
                finishRead(id, request)
            }
        }
    }

    // History can settle the visible card before a read returns its final disposition.
    // Keep the ID with this store until the read has published and drained its refresh.
    protected fun startRead(id: String, entry: E) {
        activeReads.add(id)
        put(id, entry.withStatus(phase = Phase.Reading))
    }

    protected fun finishRead(id: String, request: ConnectorConversationRequest) {
        activeReads.remove(id)
        drainRefresh(id, request)
    }

    protected fun drainRefresh(id: String, request: ConnectorConversationRequest) {
        if (cards.takePending(id) && isVisible(id)) {
            prepare(id, request)
        }
        pruneInactive(id)
    }

    protected fun publishReceipt(id: String, entry: E, receipt: FollowupDelivery?): Boolean {
        if (receipt == null) return false
        put(id, entry.withStatus(phase = Phase.Applied, followup = receipt.toFollowupState()))
        return true
    }

    protected fun failAction(id: String, input: ChatActionContinuation.Input?, error: ApiFailure) {
        val current = entries.value.getValue(id)
        // The user may have left the chat since this action captured its receipt.
        if (!publishReceipt(id, current, input?.capture())) {
            val phase =
                when {
                    error.targetUnavailable() -> Phase.Unavailable
                    current.phase == Phase.Applying -> Phase.ApplyFailed
                    else -> Phase.ReadFailed
                }
            put(id, current.withStatus(phase = phase))
        }
        report(error)
    }

    private suspend fun followupDelivery(
        id: String,
        request: ConnectorConversationRequest,
    ): FollowupDelivery? {
        if (request.prompt == null) return null
        return continuation.receipt(request.threadId, id)
    }

    private fun reconcileEntry(
        id: String,
        entry: E,
        ui: ConversationUiState? = session.history?.value,
    ): E = reconcileEntry(entry, continuation.recorded(entry.request.threadId, id, ui))

    private fun reconcileEntry(entry: E, recorded: FollowupDelivery?): E {
        if (
            entry.request.prompt == null ||
                entry.phase == Phase.CheckingPolicy ||
                entry.phase == Phase.Applying ||
                entry.phase == Phase.Unavailable
        ) {
            return entry
        }
        val next = entry.followup.reconcile(recorded)
        if (next == entry.followup) return entry
        return entry.withStatus(phase = Phase.Applied, followup = next)
    }

    protected fun complete(
        id: String,
        entry: E,
        recheck: Boolean = false,
        isStale: () -> Boolean = { false },
    ) {
        val input = entry.followupPrompt
        if (input == null) {
            put(id, entry.withStatus(phase = Phase.Applied))
            return
        }
        val previous = entries.value[id]
        if (previous?.request == entry.request && previous.followup.isReceipt) {
            put(id, entry.withStatus(phase = Phase.Applied, followup = previous.followup))
            return
        }
        put(id, entry.withStatus(phase = Phase.Applied, followup = FollowupState.Sending))
        followups.add(id)
        scope.launch {
            var verified = entry
            try {
                val delivery =
                    continuation.sendAutomatically(
                        entry.request.threadId,
                        id,
                        input,
                        cards.visible,
                        id,
                        recheck,
                        isStale = isStale,
                    ) {
                        verified = verifyFollowup(verified)
                        verified.followup == FollowupState.Sending
                    }
                val published =
                    put(
                        id,
                        if (delivery == FollowupDelivery.PrerequisiteLost) verified
                        else
                            verified.withStatus(
                                phase = Phase.Applied,
                                followup = delivery.toFollowupState(),
                            ),
                    )
                if (published.followup == FollowupState.Sent)
                    session.onAccepted(entry.request.threadId)
            } catch (error: ApiFailure) {
                put(
                    id,
                    if (error.targetUnavailable())
                        verified.withStatus(
                            phase = Phase.Unavailable,
                            followup = FollowupState.Idle,
                        )
                    else
                        verified.withStatus(
                            phase = Phase.Applied,
                            followup = FollowupState.Unconfirmed,
                        ),
                )
                report(error)
            } finally {
                followups.remove(id)
                drainRefresh(id, entry.request)
            }
        }
    }

    protected open fun put(id: String, entry: E): E {
        // A receipt can arrive while the card is still busy.
        val settled = reconcileEntry(id, entry)
        mutable.update { if (it[id] == settled) it else it + (id to settled) }
        cards.markActive(id)
        return settled
    }

    protected open fun hasOpenPanel(id: String): Boolean = false

    protected fun pruneInactive(id: String) {
        val entry = entries.value[id] ?: return
        if (
            isVisible(id) ||
                hasOpenPanel(id) ||
                id in activeReads ||
                id in followups ||
                cards.hasPending(id)
        )
            return
        val review = session.overlays.active.value
        val retain =
            when {
                entry.followup.isPending -> return
                entry.followup.isSettled -> true
                entry.phase in setOf(Phase.CheckingPolicy, Phase.Applying, Phase.ApplyFailed) ->
                    return
                entry.phase == Phase.Applied || entry.phase == Phase.Unavailable -> true
                review is ConversationCardOverlay.Permissions && review.id == id -> true
                else -> entry.retainWhenHidden
            }
        val evicted = cards.keyToEvict(id, retain) ?: return
        session.ownerOf(evicted)?.remove(evicted)
    }

    private fun remove(id: String) {
        mutable.update { it - id }
    }

    protected fun ApiFailure.targetUnavailable(): Boolean =
        this is ApiFailure.Http && status in setOf(403, 404)

    protected fun report(error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) session.onSessionFailure(error)
    }
}
