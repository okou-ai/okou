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
import kotlinx.coroutines.flow.combine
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

/** A write or authorization can outlive the transcript that confirmed its follow-up. */
internal class ConnectorReceiptWatch(scope: CoroutineScope, receipts: Flow<FollowupDelivery?>) :
    AutoCloseable {
    var outcome = FollowupState.Idle
        private set

    private val job =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            receipts.collect { outcome = outcome.reconcile(it) }
        }

    override fun close() = job.cancel()
}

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

    private data class Read(val previous: Phase, val receipt: ConnectorReceiptWatch?)

    private val reads = mutableMapOf<String, Read>()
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
        cards.launchExclusive(
            key = id,
            onStarted = {
                val receipt =
                    if (entry.followup == FollowupState.Failed) watchReceipt(id, entry.request)
                    else null
                reads[id] = Read(entry.phase, receipt)
                put(id, withOutcome(entry, Phase.Reading, entry.followup))
            },
            onFinally = {
                finishRead(id)
                drainRefresh(id, entry.request)
            },
        ) {
            val watch = reads.getValue(id).receipt
            try {
                var loaded: E
                do {
                    loaded =
                        readWithBoundedRetry({ scope.isActive && cards.isVisible(id) }) {
                            load(entry)
                        }
                    ensureActive()
                    if (publishRecorded(id, loaded, watch?.outcome)) return@launchExclusive
                } while (cards.takePending(id))
                val current = entries.value[id] ?: return@launchExclusive
                if (current.phase != Phase.Reading || !current.followup.canSend)
                    return@launchExclusive
                val checked = reconcile(id, loaded)
                if (retryPrompt != null && checked.canRetryFollowup) {
                    sendFollowup(id, checked, retryPrompt, watch)
                } else {
                    put(id, checked)
                }
            } catch (error: ApiFailure) {
                ensureActive()
                val current = entries.value[id]
                if (current?.phase != Phase.Reading || !current.followup.canSend) {
                    return@launchExclusive
                }
                if (!publishRecorded(id, current, watch?.outcome)) {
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
        val read = reads.remove(id) ?: return
        read.receipt?.close()
        val entry = entries.value[id] ?: return
        if (entry.phase != Phase.Reading) return
        // A chat switch can cancel the check after the old transcript acknowledged the send.
        if (!publishRecorded(id, entry, read.receipt?.outcome)) {
            put(id, withOutcome(entry, read.previous, entry.followup))
        }
    }

    fun drainRefresh(id: String, request: ConnectorConversationRequest) {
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

    fun watchReceipt(id: String, request: ConnectorConversationRequest): ConnectorReceiptWatch? {
        if (request.prompt == null) return null
        val receipts = continuation.observeRecorded(request.threadId, id) ?: return null
        return ConnectorReceiptWatch(scope, receipts)
    }

    fun publishRecorded(id: String, entry: E, observed: FollowupState? = null): Boolean {
        if (entry.request.prompt == null) return false
        val prior = observed?.takeIf { it.isReceipt } ?: entry.followup
        val outcome = prior.reconcile(continuation.recorded(entry.request.threadId, id))
        if (!outcome.isReceipt) return false
        put(id, withOutcome(entry, Phase.Applied, outcome))
        return true
    }

    suspend fun sendFollowup(id: String, entry: E, prompt: String, watch: ConnectorReceiptWatch?) {
        if (publishRecorded(id, entry, watch?.outcome)) return
        put(id, withOutcome(entry, Phase.Applied, FollowupState.Sending))
        try {
            val delivery = continuation.send(entry.request.threadId, id, prompt)
            val outcome = (watch?.outcome ?: entry.followup).reconcile(delivery)
            val published = put(id, withOutcome(entry, Phase.Applied, outcome))
            if (published.followup == FollowupState.Sent) onAccepted(entry.request.threadId)
        } catch (error: ApiFailure) {
            if (!publishRecorded(id, entry, watch?.outcome)) {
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
        ) { watch ->
            sendFollowup(id, entry, prompt, watch)
        }
    }

    fun launchExclusive(
        id: String,
        request: ConnectorConversationRequest,
        onStarted: () -> Unit,
        work: suspend (ConnectorReceiptWatch?) -> Unit,
    ): Boolean =
        cards.launchExclusive(
            key = id,
            onStarted = onStarted,
            onFinally = { drainRefresh(id, request) },
        ) {
            watchReceipt(id, request).use { watch -> work(watch) }
        }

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
