package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class ConnectorCardClaims {
    private val claimed = mutableMapOf<String, ConnectorConversationRequest>()

    @Synchronized
    fun claim(id: String, request: ConnectorConversationRequest): Boolean {
        val existing = claimed[id]
        if (existing != null) return existing == request
        claimed[id] = request
        return true
    }

    @Synchronized
    fun release(id: String, request: ConnectorConversationRequest) {
        if (claimed[id] == request) claimed.remove(id)
    }
}

enum class ConnectorCardPhase {
    Initial,
    Reading,
    Ready,
    Applying,
    Applied,
    ReadFailed,
    ApplyFailed,
    Unavailable,
}

interface ConnectorCardEntry {
    val request: ConnectorConversationRequest
    val phase: Phase
    val followup: FollowupState
    val canRetryFollowup: Boolean
        get() = phase == Phase.Applied && followup == FollowupState.Failed

    val followupPrompt: String?
        get() = request.prompt
}

internal fun ApiFailure.isConnectorUnavailable(): Boolean =
    this is ApiFailure.Http && status in setOf(403, 404)

internal class ConnectorCardBook<E : ConnectorCardEntry>(
    private val continuation: ConversationActionContinuation,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val claims: ConnectorCardClaims,
    private val withOutcome: (E, Phase, FollowupState) -> E,
    private val onPrepare: (String, ConnectorConversationRequest) -> Unit,
    private val onPrune: (String) -> Unit,
    private val normalize: (E) -> E = { it },
) {
    val cards = ConversationCardTracker<String>(scope)

    private val phaseBeforeRead = mutableMapOf<String, Phase>()
    private val receipts = mutableMapOf<String, Receipt>()
    private val mutable = MutableStateFlow<Map<String, E>>(emptyMap())
    val entries = mutable.asStateFlow()

    fun currentEntry(id: String): E? = entries.value[id]?.let { reconcile(id, it) }

    fun observeEntry(id: String, request: ConnectorConversationRequest): Flow<E?> =
        entries
            .map { it[id] }
            .distinctUntilChanged()
            .map { entry ->
                if (entry?.request == request) normalize(entry) else entry
            }

    private val E.canReconcile: Boolean
        get() = request.prompt != null && phase != Phase.Unavailable && phase != Phase.Applying

    fun reconcile(id: String, entry: E): E {
        val prepared = normalize(entry)
        if (!prepared.canReconcile) return prepared
        val next = prepared.followup.reconcile(continuation.recorded(entry.request.threadId, id))
        return if (next == prepared.followup) prepared
        else withOutcome(prepared, Phase.Applied, next)
    }

    fun put(id: String, entry: E): E {
        val settled = reconcile(id, entry)
        mutable.update { if (it[id] == settled) it else it + (id to settled) }
        cards.markActive(id)
        return settled
    }

    fun claim(id: String, request: ConnectorConversationRequest): Boolean {
        if (!claims.claim(id, request)) return false
        watchReceipt(id, request)
        return true
    }

    fun retryFollowup(id: String, load: suspend (E) -> E) {
        val raw = entries.value[id] ?: return
        if (raw.followup != FollowupState.Failed) return
        val entry = put(id, raw)
        if (!entry.canRetryFollowup) return
        val prompt = entry.followupPrompt ?: return
        launchRead(id, entry, prompt, load)
    }

    fun launchRead(
        id: String,
        entry: E,
        retryPrompt: String? = null,
        load: suspend (E) -> E,
    ) {
        launchExclusive(
            id,
            entry.request,
            onStarted = {
                phaseBeforeRead[id] = entry.phase
                put(id, withOutcome(entry, Phase.Reading, entry.followup))
            },
        ) {
            try {
                var loaded: E
                do {
                    loaded =
                        readWithBoundedRetry({ scope.isActive && cards.isVisible(id) }) {
                            load(entry)
                        }
                    ensureActive()
                    if (publishRecorded(id, loaded)) return@launchExclusive
                } while (cards.takePending(id))
                val current = entries.value[id] ?: return@launchExclusive
                if (current.phase != Phase.Reading || !current.followup.canSend)
                    return@launchExclusive
                val checked = reconcile(id, loaded)
                if (retryPrompt != null && checked.canRetryFollowup) {
                    sendFollowup(id, checked, retryPrompt)
                } else {
                    put(id, checked)
                }
            } catch (error: ApiFailure) {
                ensureActive()
                val current = entries.value[id]
                if (current?.phase != Phase.Reading || !current.followup.canSend) {
                    return@launchExclusive
                }
                if (!publishRecorded(id, current)) {
                    val phase =
                        if (error.isConnectorUnavailable()) Phase.Unavailable else Phase.ReadFailed
                    put(id, withOutcome(current, phase, current.followup))
                }
                report(error)
            }
        }
    }

    fun cancelRead(id: String) {
        if (entries.value[id]?.phase != Phase.Reading) return
        cards.cancel(id)
        finishRead(id)
    }

    private fun finishRead(id: String) {
        val previous = phaseBeforeRead.remove(id) ?: return
        val entry = entries.value[id] ?: return
        if (entry.phase == Phase.Reading && !publishRecorded(id, entry)) {
            put(id, withOutcome(entry, previous, entry.followup))
        }
    }

    private fun drainRefresh(id: String, request: ConnectorConversationRequest) {
        if (cards.takePending(id) && cards.isVisible(id)) onPrepare(id, request)
        onPrune(id)
    }

    fun refreshActive(matches: (String, E) -> Boolean) {
        val visible = cards.visibleKeys
        for ((id, entry) in entries.value) {
            // A confirmed write can still be running after navigation.
            if ((id in visible || entry.phase == Phase.Applying) && matches(id, entry)) {
                onPrepare(id, entry.request)
            }
        }
    }

    // Keep one subscription until the last copy, authorization panel and job have all left.
    // A receipt can arrive after the send job failed and disappear on the next chat switch.
    private fun watchReceipt(id: String, request: ConnectorConversationRequest) {
        if (request.prompt == null || id in receipts) return
        val source = continuation.observeRecorded(request.threadId, id) ?: return
        receipts[id] = Receipt(id, source)
    }

    private inner class Receipt(id: String, source: Flow<FollowupDelivery?>) {
        var outcome = FollowupState.Idle
            private set

        val job =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                source.collect { delivery ->
                    if (delivery == null) return@collect
                    outcome = outcome.reconcile(delivery)
                    val entry = entries.value[id] ?: return@collect
                    // A confirmed batch still has to finish applying the user's choices.
                    if (!entry.canReconcile) return@collect
                    if (entry.phase == Phase.Reading) {
                        cancelRead(id)
                        onPrune(id)
                    } else {
                        put(
                            id,
                            withOutcome(entry, Phase.Applied, entry.followup.reconcile(delivery)),
                        )
                    }
                }
            }
    }

    fun hasReceipt(id: String) = receipts[id]?.outcome?.isReceipt == true

    fun publishRecorded(id: String, entry: E): Boolean {
        if (entry.request.prompt == null) return false
        val prior = receipts[id]?.outcome?.takeIf { it.isReceipt } ?: entry.followup
        val outcome = prior.reconcile(continuation.recorded(entry.request.threadId, id))
        if (!outcome.isReceipt) return false
        put(id, withOutcome(entry, Phase.Applied, outcome))
        return true
    }

    suspend fun sendFollowup(id: String, entry: E, prompt: String) {
        if (publishRecorded(id, entry)) return
        put(id, withOutcome(entry, Phase.Applied, FollowupState.Sending))
        try {
            val delivery = continuation.send(entry.request.threadId, id, prompt)
            val outcome = (receipts[id]?.outcome ?: entry.followup).reconcile(delivery)
            val published = put(id, withOutcome(entry, Phase.Applied, outcome))
            if (published.followup == FollowupState.Sent) onAccepted(entry.request.threadId)
        } catch (error: ApiFailure) {
            if (!publishRecorded(id, entry)) {
                put(id, withOutcome(entry, Phase.Applied, FollowupState.Failed))
            }
            report(error)
        }
    }

    fun launchFollowup(id: String, entry: E, prompt: String) {
        launchExclusive(
            id,
            entry.request,
            onStarted = { put(id, withOutcome(entry, Phase.Applied, FollowupState.Sending)) },
        ) {
            sendFollowup(id, entry, prompt)
        }
    }

    fun launchExclusive(
        id: String,
        request: ConnectorConversationRequest,
        onStarted: () -> Unit,
        work: suspend CoroutineScope.() -> Unit,
    ): Boolean =
        cards.launchExclusive(
            key = id,
            onStarted = {
                watchReceipt(id, request)
                onStarted()
            },
            onFinally = {
                finishRead(id)
                drainRefresh(id, request)
            },
            work = work,
        )

    fun isBusyOffscreen(id: String, entry: E): Boolean =
        cards.isVisible(id) ||
            cards.hasJob(id) ||
            entry.phase == Phase.Reading ||
            cards.hasPending(id) ||
            entry.followup == FollowupState.Sending

    fun evict(id: String, retain: Boolean) {
        receipts.remove(id)?.job?.cancel()
        val evicted = cards.keyToEvict(id, retain) ?: return
        var removed: E? = null
        mutable.update { current ->
            removed = current[evicted]
            current - evicted
        }
        removed?.let { claims.release(evicted, it.request) }
    }

    fun report(error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
    }
}
