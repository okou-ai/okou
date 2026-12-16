package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.BrowserAuthorizationRequest
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConversationWorkspaceRequest.Browser as BrowserRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

interface BrowserAuthorizationService {
    suspend fun browserRequest(token: String): BrowserAuthorizationRequest

    suspend fun allowBrowser(token: String)
}

class BrowserAuthorizationModel
internal constructor(
    private val service: BrowserAuthorizationService,
    composer: ChatComposerService,
    private val onAccepted: (String) -> Unit,
    private val onFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val history: StateFlow<ConversationUiState>? = null,
) {
    internal enum class ApprovalState {
        Reading,
        Ready,
        ReadFailed,
        Applying,
        ApplyFailed,
        Authorized,
        Canceled,
        Unavailable,
    }

    internal data class Entry(
        val approval: ApprovalState = ApprovalState.Reading,
        val browserId: String? = null,
        val followup: FollowupState = FollowupState.Idle,
        val reading: Boolean = approval == ApprovalState.Reading,
    )

    private val continuation = ChatActionContinuation(composer, history)
    private val inFlight = mutableMapOf<String, BrowserRequest>()
    private val mutable = MutableStateFlow<Map<BrowserRequest, Entry>>(emptyMap())
    private val cards = ConversationCardTracker<BrowserRequest>(scope)
    internal val state = mutable.asStateFlow()

    internal fun onChatChanges(changes: ChatChanges) {
        if (changes.resync) for (request in cards.visibleKeys) refresh(request)
    }

    internal fun currentEntry(request: BrowserRequest): Entry =
        reconcile(request, mutable.value[request] ?: Entry(), history?.value)

    internal fun observe(request: BrowserRequest): Flow<Entry> =
        mutable.observeEntry(request, Entry(), history) { entry, ui ->
            reconcile(request, entry, ui)
        }

    internal fun activate(request: BrowserRequest) {
        if (!cards.activate(request)) return
        refresh(request)
    }

    internal fun deactivate(request: BrowserRequest) {
        if (!cards.deactivate(request)) return
        val current = mutable.value[request]
        val readingOnly =
            current != null &&
                current.reading &&
                current.approval != ApprovalState.Applying &&
                current.followup != FollowupState.Sending &&
                inFlight[request.token] != request
        if (readingOnly) {
            cards.cancel(request)
            mutable.update { entries ->
                val latest = entries[request] ?: return@update entries
                if (!latest.reading) entries
                else entries + (request to latest.copy(reading = false))
            }
        }
        pruneInactive(request)
    }

    internal fun cancel(request: BrowserRequest) {
        val entry = mutable.value[request]?.let { reconcile(request, it, history?.value) } ?: return
        if (
            entry.reading ||
                (entry.approval != ApprovalState.Ready &&
                    entry.approval != ApprovalState.ApplyFailed)
        ) {
            return
        }
        put(request, entry.copy(approval = ApprovalState.Canceled, reading = false))
        pruneInactive(request)
    }

    internal fun allow(request: BrowserRequest) {
        val entry = mutable.value[request]?.let { reconcile(request, it, history?.value) } ?: return
        if (entry.reading) return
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
                        fail(request, entry, error, ApprovalState.ApplyFailed)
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

    private fun refresh(request: BrowserRequest) {
        val entry = mutable.value[request]
        if (
            cards.hasJob(request) ||
                entry?.reading == true ||
                entry?.approval == ApprovalState.Applying ||
                entry?.followup == FollowupState.Sending
        ) {
            cards.requestPending(request)
            return
        }
        read(request)
    }

    private fun read(request: BrowserRequest) {
        val raw = mutable.value[request]
        val previous = raw?.let { reconcile(request, it, history?.value) }
        if (previous != null && previous != raw) put(request, previous)
        val canRead =
            previous == null ||
                previous.approval == ApprovalState.Ready ||
                previous.approval == ApprovalState.ReadFailed ||
                previous.approval == ApprovalState.ApplyFailed ||
                previous.approval == ApprovalState.Authorized &&
                    request.prompt != null &&
                    previous.followup.canSend
        if (!canRead) return
        val preserveUsable =
            previous != null &&
                (previous.approval == ApprovalState.Ready ||
                    previous.approval == ApprovalState.ApplyFailed ||
                    previous.approval == ApprovalState.Authorized)
        cards.launchExclusive(
            key = request,
            onStarted = {
                put(
                    request,
                    if (preserveUsable) previous.copy(reading = true)
                    else
                        (previous ?: Entry()).copy(
                            approval = ApprovalState.Reading,
                            reading = true,
                        ),
                )
            },
            onFinally = {
                mutable.update { entries ->
                    val latest = entries[request] ?: return@update entries
                    if (!latest.reading) entries
                    else entries + (request to latest.copy(reading = false))
                }
                drainRefresh(request)
            },
        ) {
            try {
                val entry =
                    readWithBoundedRetry({ scope.isActive && cards.isVisible(request) }) {
                        readBrowserEntry(request, previous)
                    }
                ensureActive()
                put(request, entry ?: Entry(ApprovalState.Unavailable))
            } catch (error: ApiFailure) {
                ensureActive()
                val fallback = if (preserveUsable) previous.approval else ApprovalState.ReadFailed
                fail(request, previous ?: Entry(ApprovalState.Reading), error, fallback)
            }
        }
    }

    private fun drainRefresh(request: BrowserRequest) {
        if (cards.takePending(request) && cards.isVisible(request)) refresh(request)
        pruneInactive(request)
    }

    private suspend fun sendFollowup(request: BrowserRequest, id: String, prompt: String) {
        try {
            val delivery = continuation.send(request.threadId, id, prompt)
            put(request, Entry(ApprovalState.Authorized, id, delivery.toFollowupState()))
            if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
        } catch (error: ApiFailure) {
            put(
                request,
                reconcile(
                    request,
                    Entry(ApprovalState.Authorized, id, FollowupState.Failed),
                    history?.value,
                ),
            )
            if (error.isWorkspaceSessionFailure()) onFailure(error)
        }
    }

    private suspend fun readBrowserEntry(request: BrowserRequest, previous: Entry?): Entry? {
        val current =
            service.browserRequest(request.token).takeIf {
                it.chatThreadId.equals(request.threadId, ignoreCase = true) &&
                    (previous?.browserId == null || it.id == previous.browserId)
            } ?: return null
        if (current.completedAt == null) return Entry(ApprovalState.Ready, current.id)
        val recorded = request.prompt?.let { continuation.recorded(request.threadId, current.id) }
        if (recorded != null) {
            return Entry(ApprovalState.Authorized, current.id, recorded.toFollowupState())
        }
        if (!current.cloudBrowserEnabled) return null
        val followup =
            previous?.followup?.takeIf { it == FollowupState.Failed } ?: FollowupState.Idle
        return Entry(ApprovalState.Authorized, current.id, followup)
    }

    private fun reconcile(request: BrowserRequest, entry: Entry, ui: ConversationUiState?): Entry {
        val id = entry.browserId ?: return entry
        if (request.prompt == null || entry.approval == ApprovalState.Unavailable) return entry
        val next = entry.followup.reconcile(continuation.recorded(request.threadId, id, ui))
        return if (next == entry.followup) entry
        else entry.copy(approval = ApprovalState.Authorized, followup = next)
    }

    private fun fail(
        request: BrowserRequest,
        entry: Entry,
        error: ApiFailure,
        fallback: ApprovalState,
    ) {
        val settled = reconcile(request, entry, history?.value)
        val next =
            when {
                settled.followup.isReceipt -> settled.copy(reading = false)
                error.targetUnavailable() -> Entry(ApprovalState.Unavailable, entry.browserId)
                else -> entry.copy(approval = fallback, reading = false)
            }
        put(request, next)
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    private fun put(request: BrowserRequest, entry: Entry) {
        cards.markActive(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: BrowserRequest) {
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
