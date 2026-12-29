package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.api.targetUnavailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

class BrowserAuthorizationModel(
    private val service: BrowserAuthorizationService,
    private val continuation: ConversationActionContinuation,
    private val onAccepted: (String) -> Unit,
    private val onFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
) {
    enum class ApprovalState {
        Reading,
        Ready,
        ReadFailed,
        Applying,
        ApplyFailed,
        Authorized,
        Canceled,
        Unavailable,
    }

    data class Entry(
        val approval: ApprovalState = ApprovalState.Reading,
        val browserId: String? = null,
        val followup: FollowupState = FollowupState.Idle,
        val reading: Boolean = approval == ApprovalState.Reading,
    )

    private val inFlight = mutableMapOf<String, BrowserAuthorizationTarget>()
    private val mutable = MutableStateFlow<Map<BrowserAuthorizationTarget, Entry>>(emptyMap())
    private val cards = ConversationCardTracker<BrowserAuthorizationTarget>(scope)
    private val reads = mutableMapOf<BrowserAuthorizationTarget, CoalescedRead<Entry>>()
    val state = mutable.asStateFlow()

    fun onChatChanges(changes: ChatChanges) {
        if (changes.resync) for (request in cards.visibleKeys) refresh(request)
    }

    fun currentEntry(request: BrowserAuthorizationTarget): Entry =
        reconcile(request, mutable.value[request] ?: Entry())

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(request: BrowserAuthorizationTarget): Flow<Entry> {
        val base = mutable.map { it[request] ?: Entry() }.distinctUntilChanged()
        val observedId =
            base
                .map { entry ->
                    entry.browserId?.takeIf {
                        request.prompt != null && entry.approval != ApprovalState.Unavailable
                    }
                }
                .distinctUntilChanged()
        return observedId
            .flatMapLatest { id ->
                val receipts = id?.let { continuation.observeRecorded(request.threadId, it) }
                if (receipts != null) {
                    combine(base, receipts) { entry, recorded ->
                        if (
                            entry.browserId == id &&
                                request.prompt != null &&
                                entry.approval != ApprovalState.Unavailable
                        ) {
                            reconcile(entry, recorded)
                        } else {
                            reconcile(request, entry)
                        }
                    }
                } else {
                    base.map { entry -> reconcile(request, entry) }
                }
            }
            .distinctUntilChanged()
    }

    fun activate(request: BrowserAuthorizationTarget) {
        if (!cards.activate(request)) return
        refresh(request)
    }

    fun deactivate(request: BrowserAuthorizationTarget) {
        if (!cards.deactivate(request)) return
        reads[request]?.cancel(keepScheduledRetry = true)
        stopReading(request)
        pruneInactive(request)
    }

    fun cancel(request: BrowserAuthorizationTarget) {
        val entry = mutable.value[request]?.let { reconcile(request, it) } ?: return
        if (
            reads[request]?.running == true ||
                (entry.approval != ApprovalState.Ready &&
                    entry.approval != ApprovalState.ApplyFailed)
        ) {
            return
        }
        put(request, entry.copy(approval = ApprovalState.Canceled, reading = false))
        pruneInactive(request)
    }

    fun allow(request: BrowserAuthorizationTarget) {
        val entry = mutable.value[request]?.let { reconcile(request, it) } ?: return
        if (reads[request]?.running == true) return
        val id = entry.browserId ?: return
        val continuing =
            entry.approval == ApprovalState.Authorized &&
                request.prompt != null &&
                entry.followup.canSend
        if (
            !continuing &&
                entry.approval != ApprovalState.Ready &&
                entry.approval != ApprovalState.ApplyFailed
        ) {
            return
        }
        if (inFlight.putIfAbsent(request.token, request) != null) return
        val started =
            cards.launchExclusive(
                key = request,
                onStarted = {
                    if (continuing) {
                        put(request, Entry(ApprovalState.Authorized, id, FollowupState.Sending))
                    } else {
                        put(request, entry.copy(approval = ApprovalState.Applying))
                    }
                },
                onFinally = {
                    inFlight.remove(request.token)
                    drainRefresh(request)
                },
            ) {
                if (!continuing) {
                    try {
                        service.allowBrowser(request.token)
                    } catch (error: ApiFailure) {
                        fail(request, error, entry.copy(approval = ApprovalState.ApplyFailed))
                        return@launchExclusive
                    }
                }
                val prompt = request.prompt
                if (prompt == null) {
                    put(request, Entry(ApprovalState.Authorized, id))
                } else {
                    put(request, Entry(ApprovalState.Authorized, id, FollowupState.Sending))
                    sendFollowup(request, id, prompt)
                }
            }
        if (!started) inFlight.remove(request.token)
    }

    private fun refresh(request: BrowserAuthorizationTarget) {
        if (cards.hasJob(request)) {
            cards.requestPending(request)
            return
        }
        val raw = mutable.value[request]
        if (raw != null && !raw.reading) {
            val settled = reconcile(request, raw)
            if (settled != raw) put(request, settled)
        }
        if (!canRead(request)) return
        val read = reads.getOrPut(request) { createRead(request) }
        // A retry survives the pause, but its presentation may have been pruned.
        if (read.running && raw?.reading != true) startReading(request)
        read.refresh()
    }

    private fun canRead(request: BrowserAuthorizationTarget): Boolean {
        if (!cards.isVisible(request) || cards.hasJob(request)) return false
        val entry = mutable.value[request] ?: return true
        return when (entry.approval) {
            ApprovalState.Reading,
            ApprovalState.Ready,
            ApprovalState.ReadFailed,
            ApprovalState.ApplyFailed -> true
            ApprovalState.Authorized -> request.prompt != null && entry.followup.canSend
            else -> false
        }
    }

    private fun startReading(request: BrowserAuthorizationTarget) {
        val entry = mutable.value[request]
        put(
            request,
            if (entry == null || entry.approval == ApprovalState.ReadFailed) Entry()
            else entry.copy(reading = true),
        )
    }

    private fun stopReading(request: BrowserAuthorizationTarget) {
        val entry = mutable.value[request]
        if (entry?.reading == true) put(request, entry.copy(reading = false))
    }

    private fun createRead(request: BrowserAuthorizationTarget) =
        CoalescedRead(
            scope = scope,
            canRead = { canRead(request) },
            rerunPendingOnFailure = ::rerunWhileRetriesRemain,
            onStart = { startReading(request) },
            read = {
                val previous = currentEntry(request)
                if (previous.followup.isReceipt) null
                else readBrowserEntry(request, previous) ?: Entry(ApprovalState.Unavailable)
            },
            onSuccess = { put(request, reconcile(request, it)) },
            onFailure = { error, _ ->
                if (error !is ApiFailure) throw error
                val entry = mutable.value.getValue(request)
                val fallback =
                    if (entry.approval == ApprovalState.Reading) Entry(ApprovalState.ReadFailed)
                    else entry.copy(reading = false)
                fail(request, error, fallback)
            },
            isAccessDenied = { it is ApiFailure && it.targetUnavailable() },
            onFinish = {
                reads.remove(request)
                if (cards.isVisible(request)) stopReading(request)
            },
        )

    private fun drainRefresh(request: BrowserAuthorizationTarget) {
        if (cards.takePending(request) && cards.isVisible(request)) refresh(request)
        pruneInactive(request)
    }

    private suspend fun sendFollowup(
        request: BrowserAuthorizationTarget,
        id: String,
        prompt: String,
    ) {
        try {
            val delivery = continuation.send(request.threadId, id, prompt)
            put(request, Entry(ApprovalState.Authorized, id, delivery.toFollowupState()))
            if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
        } catch (error: ApiFailure) {
            if (error.isWorkspaceSessionFailure()) {
                clearAccessLost(request, error)
            } else {
                put(
                    request,
                    reconcile(request, Entry(ApprovalState.Authorized, id, FollowupState.Failed)),
                )
            }
        }
    }

    private suspend fun readBrowserEntry(
        request: BrowserAuthorizationTarget,
        previous: Entry,
    ): Entry? {
        val current =
            service.browserRequest(request.token).takeIf {
                it.chatThreadId.equals(request.threadId, ignoreCase = true) &&
                    (previous.browserId == null || it.id == previous.browserId)
            } ?: return null
        if (current.completedAt == null) return Entry(ApprovalState.Ready, current.id)
        val recorded = request.prompt?.let { continuation.recorded(request.threadId, current.id) }
        if (recorded != null) {
            return Entry(ApprovalState.Authorized, current.id, recorded.toFollowupState())
        }
        if (!current.cloudBrowserEnabled) return null
        val followup = previous.followup.takeIf { it == FollowupState.Failed } ?: FollowupState.Idle
        return Entry(ApprovalState.Authorized, current.id, followup)
    }

    private fun reconcile(request: BrowserAuthorizationTarget, entry: Entry): Entry {
        val id = entry.browserId ?: return entry
        if (request.prompt == null || entry.approval == ApprovalState.Unavailable) return entry
        return reconcile(entry, continuation.recorded(request.threadId, id))
    }

    private fun reconcile(entry: Entry, recorded: FollowupDelivery?): Entry {
        val next = entry.followup.reconcile(recorded)
        return if (next == entry.followup) entry
        else entry.copy(approval = ApprovalState.Authorized, followup = next)
    }

    private fun fail(request: BrowserAuthorizationTarget, error: ApiFailure, fallback: Entry) {
        if (error.isWorkspaceSessionFailure() || error.targetUnavailable()) {
            clearAccessLost(request, error)
        } else {
            put(request, reconcile(request, fallback))
        }
    }

    private fun clearAccessLost(request: BrowserAuthorizationTarget, error: ApiFailure) {
        cards.clearPending(request)
        val followup = currentEntry(request).followup
        put(
            request,
            if (followup.isReceipt) Entry(ApprovalState.Authorized, followup = followup)
            else Entry(ApprovalState.Unavailable),
        )
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    private fun put(request: BrowserAuthorizationTarget, entry: Entry) {
        cards.markActive(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: BrowserAuthorizationTarget) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        if (
            cards.isVisible(request) ||
                cards.hasJob(request) ||
                cards.hasPending(request) ||
                inFlight[request.token] == request ||
                entry.followup == FollowupState.Sending
        ) {
            return
        }
        val retain =
            when (entry.approval) {
                ApprovalState.Authorized,
                ApprovalState.Canceled,
                ApprovalState.Unavailable -> true
                ApprovalState.Ready,
                ApprovalState.ReadFailed,
                ApprovalState.ApplyFailed -> entry.browserId != null
                ApprovalState.Reading -> false
                ApprovalState.Applying -> return
            }
        val evicted = cards.keyToEvict(request, retain) ?: return
        mutable.update { it - evicted }
    }
}
