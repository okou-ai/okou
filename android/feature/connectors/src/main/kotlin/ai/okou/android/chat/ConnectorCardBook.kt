package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.isConnectorUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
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

internal class ConnectorCardBook<E : ConnectorCardEntry>(
    private val continuation: ConversationActionContinuation,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val claims: ConnectorCardClaims,
    private val withOutcome: (E, Phase, FollowupState) -> E,
    private val onAccessLost: (String, E, Phase) -> E,
    private val onPrepare: (String, ConnectorConversationRequest) -> Unit,
    private val onPrune: (String) -> Unit,
    private val normalize: (E) -> E = { it },
) {
    val cards = ConversationCardTracker<String>(scope)

    enum class ReadPurpose {
        Refresh,
        Confirm,
        Retry,
    }

    private class Read(val previous: Phase, var purpose: ReadPurpose) {
        var retryVisible: MutableStateFlow<Boolean>? = null

        val paused: Boolean
            get() = retryVisible?.value == false

        suspend fun awaitRetry(wait: Long) {
            val visible = MutableStateFlow(true)
            retryVisible = visible
            try {
                delay(wait)
                visible.first { it }
            } finally {
                retryVisible = null
            }
        }
    }

    private val reads = mutableMapOf<String, Read>()
    private val receiptJobs = mutableMapOf<String, Job>()
    private val receipts = mutableMapOf<String, FollowupState>()
    private val mutable = MutableStateFlow<Map<String, E>>(emptyMap())
    val entries = mutable.asStateFlow()

    fun currentEntry(id: String): E? = entries.value[id]?.let { reconcile(id, it).forDisplay(id) }

    fun observeEntry(id: String, request: ConnectorConversationRequest): Flow<E?> =
        entries
            .map { it[id] }
            .distinctUntilChanged()
            .map { entry ->
                if (entry?.request == request) normalize(entry).forDisplay(id) else entry
            }

    private fun E.isRestoringAccess(id: String) =
        phase == Phase.Reading && reads[id]?.previous == Phase.Unavailable

    // Keep the read in flight internally without displaying details from before the denial.
    private fun E.forDisplay(id: String): E =
        if (isRestoringAccess(id)) withOutcome(this, Phase.Unavailable, followup) else this

    private fun isConfirming(id: String) = reads[id]?.purpose == ReadPurpose.Confirm

    // A receipt settles the message, but cannot establish that a missing target has returned.
    private fun E.canShowReceipt(id: String): Boolean =
        request.prompt != null && phase != Phase.Unavailable && !isRestoringAccess(id)

    fun reconcile(id: String, entry: E): E {
        val prepared = normalize(entry)
        if (prepared.phase == Phase.Applying || !prepared.canShowReceipt(id)) return prepared
        val next = prepared.followup.reconcile(continuation.recorded(entry.request.threadId, id))
        return if (next == prepared.followup) prepared
        else withOutcome(prepared, Phase.Applied, next)
    }

    fun put(id: String, entry: E): E {
        val settled = reconcile(id, entry)
        // A policy edit can observe a receipt before its collector runs.
        val interrupted = settled.followup.isReceipt && discardRead(id)
        mutable.update { if (it[id] == settled) it else it + (id to settled) }
        if (reads[id]?.paused != true) cards.markActive(id)
        if (interrupted) onPrune(id)
        return settled
    }

    fun claim(id: String, request: ConnectorConversationRequest): Boolean {
        if (!claims.claim(id, request)) return false
        watchReceipt(id, request)
        return true
    }

    fun retryFollowup(id: String, load: suspend (E, () -> Boolean) -> E) {
        val raw = entries.value[id] ?: return
        if (raw.followup != FollowupState.Failed) return
        val entry = put(id, raw)
        if (!entry.canRetryFollowup) return
        launchReadWithRetry(id, entry, ReadPurpose.Retry, load)
    }

    fun launchRead(
        id: String,
        entry: E,
        purpose: ReadPurpose = ReadPurpose.Refresh,
        load: suspend (E) -> E,
    ) {
        launchReadWithRetry(id, entry, purpose) { target, canRead ->
            readWithRetry(id, canRead) { load(target) }
        }
    }

    suspend fun <T> readWithRetry(id: String, canRead: () -> Boolean, load: suspend () -> T): T {
        // Policy write rechecks and confirmations are independent of card visibility.
        val read = reads[id]?.takeUnless { it.purpose == ReadPurpose.Confirm }
        return readWithBoundedRetry(
            canRead,
            awaitRetry = { wait, _ ->
                if (read == null) delay(wait) else read.awaitRetry(wait)
            },
        ) {
            if (reads[id] != null && entries.value[id]?.let { publishRecorded(id, it) } == true) {
                throw CancellationException("Follow-up receipt recorded")
            }
            // This attempt covers changes received before dispatch, including during backoff.
            cards.clearPending(id)
            load()
        }
    }

    suspend fun readFailure(id: String, entry: E, error: ApiFailure): E {
        // A transient error escapes the bounded loop only after its last attempt.
        if (error.isTransientApiFailure()) cards.clearPending(id)
        val denied = error.isConnectorUnavailable()
        val phase =
            if (denied || entry.isRestoringAccess(id)) Phase.Unavailable else Phase.ReadFailed
        return if (denied || error.isWorkspaceSessionFailure()) accessLost(id, entry, phase)
        else withOutcome(entry, phase, entry.followup)
    }

    suspend fun accessLost(id: String, entry: E, phase: Phase = Phase.Unavailable): E {
        currentCoroutineContext().ensureActive()
        cards.clearPending(id)
        return onAccessLost(id, entry, phase)
    }

    fun launchReadWithRetry(
        id: String,
        entry: E,
        purpose: ReadPurpose = ReadPurpose.Refresh,
        load: suspend (E, () -> Boolean) -> E,
    ) {
        val read = Read(entry.phase, purpose)
        launchExclusive(
            id,
            entry.request,
            onStarted = {
                reads[id] = read
                put(id, withOutcome(entry, Phase.Reading, entry.followup))
            },
        ) {
            try {
                var loaded: E
                do {
                    loaded =
                        load(entry) {
                            scope.isActive && (isConfirming(id) || cards.isVisible(id))
                        }
                    ensureActive()
                } while (cards.takePending(id))
                // A follow-up send owns the job once the read has finished.
                reads.remove(id)
                // Only the latest access check can make a retained receipt visible again.
                if (publishRecorded(id, loaded)) return@launchExclusive
                val current = entries.value[id] ?: return@launchExclusive
                if (current.phase != Phase.Reading || !current.followup.canSend)
                    return@launchExclusive
                val checked = reconcile(id, loaded)
                val prompt = checked.followupPrompt
                if (
                    read.purpose != ReadPurpose.Refresh &&
                        checked.phase == Phase.Applied &&
                        checked.followup.canSend &&
                        prompt != null
                ) {
                    sendFollowup(id, checked, prompt)
                } else {
                    put(id, checked)
                }
            } catch (error: ApiFailure) {
                ensureActive()
                val current = entries.value[id]
                if (current?.phase != Phase.Reading || !current.followup.canSend) {
                    return@launchExclusive
                }
                val failed = readFailure(id, current, error)
                reads.remove(id)
                if (!publishRecorded(id, failed)) put(id, failed)
                report(error)
            }
        }
    }

    fun activate(id: String, request: ConnectorConversationRequest) {
        val entered = cards.activate(id)
        val entry = entries.value[id]
        val retry = reads[id]?.retryVisible
        if (retry != null && entry?.request == request) {
            if (!publishRecorded(id, entry)) retry.value = true
        } else if (entered && entry?.phase != Phase.Applying) {
            onPrepare(id, request)
        }
    }

    fun deactivate(id: String) {
        if (!cards.deactivate(id)) return
        val read = reads[id]
        val retry = read?.retryVisible
        if (retry != null) {
            val entry = entries.value[id]
            if (entry != null && publishRecorded(id, entry)) return
            // Returning to the card can refresh status but must not resend a failed follow-up.
            read.purpose = ReadPurpose.Refresh
            retry.value = false
        } else if (!isConfirming(id)) {
            cancelRead(id)
        }
        onPrune(id)
    }

    fun cancelRead(id: String) {
        if (entries.value[id]?.phase != Phase.Reading) return
        cards.cancel(id)
        finishRead(id)
    }

    private fun discardRead(id: String): Boolean {
        if (reads.remove(id) == null) return false
        cards.cancel(id)
        return true
    }

    private fun finishRead(id: String) {
        val previous = reads.remove(id)?.previous ?: return
        val entry = entries.value[id] ?: return
        if (entry.phase != Phase.Reading) return
        val restored = withOutcome(entry, previous, entry.followup)
        if (!publishRecorded(id, restored)) put(id, restored)
    }

    private fun drainRefresh(id: String, request: ConnectorConversationRequest) {
        if (cards.takePending(id) && cards.isVisible(id)) onPrepare(id, request)
        onPrune(id)
    }

    fun refreshActive(matches: (String, E) -> Boolean) {
        for ((id, entry) in entries.value) {
            if (
                (cards.isVisible(id) || isConfirming(id) || entry.phase == Phase.Applying) &&
                    matches(id, entry)
            ) {
                onPrepare(id, entry.request)
            }
        }
    }

    // Subscribe only while the card is in use. Keep the outcome until the card itself is evicted,
    // even if it was unavailable when the receipt arrived and the next chat has no transcript yet.
    private fun watchReceipt(id: String, request: ConnectorConversationRequest) {
        if (request.prompt == null || id in receiptJobs) return
        val source = continuation.observeRecorded(request.threadId, id) ?: return
        receiptJobs[id] =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                source.collect { delivery ->
                    if (delivery == null) return@collect
                    receipts[id] = (receipts[id] ?: FollowupState.Idle).reconcile(delivery)
                    val entry = entries.value[id] ?: return@collect
                    // A confirmed batch still has to finish applying the user's choices.
                    if (entry.phase == Phase.Applying || !entry.canShowReceipt(id)) return@collect
                    put(id, withOutcome(entry, Phase.Applied, entry.followup.reconcile(delivery)))
                }
            }
    }

    fun hasReceipt(id: String) = id in receipts

    fun publishRecorded(id: String, entry: E): Boolean {
        if (!entry.canShowReceipt(id)) return false
        val prior = receipts[id] ?: entry.followup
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
            val outcome = (receipts[id] ?: entry.followup).reconcile(delivery)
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

    fun prune(id: String, retain: (E) -> Boolean) {
        if (cards.isVisible(id)) return
        val entry = entries.value[id] ?: return
        val keep =
            when {
                // Retain the receipt subscription until the paused read settles or is evicted.
                reads[id]?.paused == true -> true
                cards.hasJob(id) ||
                    cards.hasPending(id) ||
                    entry.phase == Phase.Reading ||
                    entry.phase == Phase.Applying ||
                    entry.followup == FollowupState.Sending -> return
                else -> {
                    val settled = put(id, entry)
                    receiptJobs.remove(id)?.cancel()
                    retain(settled)
                }
            }
        val evicted = cards.keyToEvict(id, keep) ?: return
        discardRead(evicted)
        receiptJobs.remove(evicted)?.cancel()
        receipts.remove(evicted)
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
