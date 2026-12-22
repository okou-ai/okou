package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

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
    private val canReconcile: (E) -> Boolean = {
        it.request.prompt != null && it.phase != Phase.Unavailable
    },
) {
    val cards = ConversationCardTracker<String>(scope)
    private val preReadPhase = mutableMapOf<String, Phase>()
    private val mutable = MutableStateFlow<Map<String, E>>(emptyMap())
    val entries = mutable.asStateFlow()

    fun currentEntry(id: String): E? = entries.value[id]?.let { reconcile(id, it) }

    fun observeEntry(id: String, request: ConnectorConversationRequest): Flow<E?> {
        val entry = entries.map { it[id] }.distinctUntilChanged()
        val receipts = request.prompt?.let { continuation.observeRecorded(request.threadId, id) }
        return if (receipts == null) {
            entry.map { current -> current?.let { reconcile(id, it) } }
        } else {
            combine(entry, receipts) { current, recorded ->
                    if (current == null || current.request != request) current
                    else reconcile(current) { recorded }
                }
                .distinctUntilChanged()
        }
    }

    fun reconcile(id: String, entry: E): E =
        reconcile(entry) { continuation.recorded(entry.request.threadId, id) }

    private inline fun reconcile(entry: E, recorded: () -> FollowupDelivery?): E {
        val prepared = normalize(entry)
        if (!canReconcile(prepared)) return prepared
        val next = prepared.followup.reconcile(recorded())
        return if (next == prepared.followup) prepared
        else withOutcome(prepared, Phase.Applied, next)
    }

    fun put(id: String, entry: E): E {
        val settled = reconcile(id, entry)
        mutable.update { if (it[id] == settled) it else it + (id to settled) }
        cards.markActive(id)
        return settled
    }

    fun claim(id: String, request: ConnectorConversationRequest): Boolean =
        claims.claim(id, request)

    fun launchRead(id: String, entry: E, load: suspend (E) -> E) {
        cards.launchExclusive(
            key = id,
            onStarted = {
                preReadPhase[id] = entry.phase
                put(id, withOutcome(entry, Phase.Reading, entry.followup))
            },
            onFinally = {
                restoreInterruptedRead(id)
                drainRefresh(id, entry.request)
            },
        ) {
            try {
                val loaded =
                    readWithBoundedRetry({ scope.isActive && cards.isVisible(id) }) {
                        load(entry)
                    }
                ensureActive()
                preReadPhase.remove(id)
                val current = entries.value[id] ?: return@launchExclusive
                if (current.phase == Phase.Reading && current.followup == FollowupState.Idle) {
                    if (!publishRecorded(id, loaded)) put(id, loaded)
                }
            } catch (error: ApiFailure) {
                ensureActive()
                preReadPhase.remove(id)
                val current = entries.value[id]
                if (current?.phase != Phase.Reading || current.followup != FollowupState.Idle) {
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
        restoreInterruptedRead(id)
    }

    private fun restoreInterruptedRead(id: String) {
        val previous = preReadPhase.remove(id) ?: return
        mutable.update { current ->
            val entry = current[id] ?: return@update current
            if (entry.phase != Phase.Reading) current
            else current + (id to withOutcome(entry, previous, entry.followup))
        }
    }

    fun drainRefresh(id: String, request: ConnectorConversationRequest) {
        if (cards.takePending(id) && cards.isVisible(id)) onPrepare(id, request)
        onPrune(id)
    }

    fun refreshVisible(matches: (String, E) -> Boolean) {
        for (id in cards.visibleKeys) {
            val entry = entries.value[id] ?: continue
            if (matches(id, entry)) onPrepare(id, entry.request)
        }
    }

    fun publishRecorded(id: String, entry: E): Boolean {
        if (entry.request.prompt == null) return false
        val recorded = continuation.recorded(entry.request.threadId, id) ?: return false
        put(id, withOutcome(entry, Phase.Applied, entry.followup.reconcile(recorded)))
        return true
    }

    suspend fun sendFollowup(id: String, entry: E, prompt: String) {
        try {
            val delivery = continuation.send(entry.request.threadId, id, prompt)
            val published = put(id, withOutcome(entry, Phase.Applied, delivery.toFollowupState()))
            if (published.followup == FollowupState.Sent) onAccepted(entry.request.threadId)
        } catch (error: ApiFailure) {
            put(id, withOutcome(entry, Phase.Applied, FollowupState.Failed))
            report(error)
        }
    }

    fun launchFollowup(id: String, entry: E, prompt: String) {
        cards.launchExclusive(
            key = id,
            onStarted = { put(id, withOutcome(entry, Phase.Applied, FollowupState.Sending)) },
            onFinally = { drainRefresh(id, entry.request) },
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
            onStarted = onStarted,
            onFinally = { drainRefresh(id, request) },
            work = work,
        )

    fun isBusyOffscreen(id: String, entry: E): Boolean =
        cards.isVisible(id) ||
            cards.hasJob(id) ||
            entry.phase == Phase.Reading ||
            cards.hasPending(id) ||
            entry.followup == FollowupState.Sending

    fun evict(id: String, retain: Boolean) {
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
