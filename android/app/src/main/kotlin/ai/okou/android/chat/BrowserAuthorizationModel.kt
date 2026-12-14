package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.BrowserAuthorizationRequest
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConversationWorkspaceRequest.Browser as BrowserRequest
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
    recovered: Map<BrowserRequest, Entry> = emptyMap(),
    invalidations: Flow<ChatChanges> = emptyFlow(),
    private val history: StateFlow<ConversationUiState>? = null,
) : ViewModel() {
    internal enum class ApprovalState {
        Reading,
        Ready,
        ReadFailed,
        Applying,
        CheckingApproval,
        ApprovalUnconfirmed,
        RetryApply,
        Authorized,
        Canceled,
        Unavailable,
    }

    internal data class Entry(
        val approval: ApprovalState = ApprovalState.Reading,
        val browserId: String? = null,
        val followup: FollowupState = FollowupState.Idle,
    )

    private val continuation = ChatActionContinuation(composer, history)
    private val inFlight = mutableMapOf<String, BrowserRequest>()
    private val mutable = MutableStateFlow(recovered)
    private val visible = VisibleConversationCards<BrowserRequest>()
    private val refreshAgain = mutableSetOf<BrowserRequest>()
    private val recent = RecentConversationEntries<BrowserRequest>()
    internal val state = mutable.asStateFlow()

    init {
        for (request in recovered.keys) pruneInactive(request)
        viewModelScope.launch {
            invalidations.collect { if (it.resync) for (request in visible.keys) refresh(request) }
        }
    }

    internal fun currentEntry(request: BrowserRequest): Entry =
        reconcile(request, mutable.value[request] ?: Entry(), history?.value)

    internal fun observe(request: BrowserRequest): Flow<Entry> =
        mutable.observeEntry(request, Entry(), history) { entry, ui ->
            reconcile(request, entry, ui)
        }

    internal fun recoveryEntries(): Map<BrowserRequest, Entry> = buildMap {
        for ((request, entry) in mutable.value) {
            val approval =
                when (entry.approval) {
                    ApprovalState.Applying,
                    ApprovalState.CheckingApproval -> ApprovalState.ApprovalUnconfirmed
                    ApprovalState.ApprovalUnconfirmed,
                    ApprovalState.RetryApply,
                    ApprovalState.Authorized,
                    ApprovalState.Canceled -> entry.approval
                    else -> continue
                }
            val followup =
                when {
                    entry.followup.needsRecovery -> entry.followup.toRecovery()
                    approval == ApprovalState.Authorized && request.prompt != null -> continue
                    else -> FollowupState.Idle
                }
            put(request, entry.copy(approval = approval, followup = followup))
        }
    }

    internal fun activate(request: BrowserRequest) {
        if (!visible.enter(request)) return
        recent.remove(request)
        refresh(request)
    }

    internal fun deactivate(request: BrowserRequest) {
        visible.leave(request)
        pruneInactive(request)
    }

    internal fun cancel(request: BrowserRequest) {
        val entry = mutable.value[request] ?: return
        if (entry.approval != ApprovalState.Ready) return
        put(request, entry.copy(approval = ApprovalState.Canceled))
        pruneInactive(request)
    }

    internal fun checkApproval(request: BrowserRequest) {
        if (mutable.value[request]?.approval == ApprovalState.ApprovalUnconfirmed) read(request)
    }

    internal fun allow(request: BrowserRequest) {
        val entry = mutable.value[request] ?: return
        val id = entry.browserId ?: return
        val alreadyAuthorized =
            entry.approval == ApprovalState.Authorized && entry.followup == FollowupState.Ready
        if (
            !alreadyAuthorized &&
                entry.approval != ApprovalState.Ready &&
                entry.approval != ApprovalState.RetryApply
        )
            return
        if (inFlight.putIfAbsent(request.token, request) != null) return
        put(request, entry.copy(approval = ApprovalState.Applying))
        viewModelScope.launch {
            try {
                val before =
                    try {
                        readBrowser(request, id)
                    } catch (error: ApiFailure) {
                        fail(request, entry, error, ApprovalState.ReadFailed)
                        return@launch
                    }
                if (
                    before == null ||
                        before.completedAt == null && alreadyAuthorized ||
                        before.completedAt != null && !before.cloudBrowserEnabled
                ) {
                    put(request, Entry(ApprovalState.Unavailable, id))
                    return@launch
                }
                if (before.completedAt == null) {
                    try {
                        service.allowBrowser(request.token)
                    } catch (error: ApiFailure) {
                        if (error.definitivelyRejectedWrite() || error.canRetryUnexecutedWrite())
                            throw error
                        val after =
                            try {
                                readBrowser(request, id)
                            } catch (readError: ApiFailure) {
                                fail(request, entry, readError, ApprovalState.ApprovalUnconfirmed)
                                return@launch
                            }
                        if (
                            after == null || after.completedAt != null && !after.cloudBrowserEnabled
                        ) {
                            put(request, Entry(ApprovalState.Unavailable, id))
                            return@launch
                        }
                        if (after.completedAt == null) throw error
                    }
                }
                val prompt = request.prompt
                if (prompt == null) put(request, Entry(ApprovalState.Authorized, id))
                else {
                    put(request, Entry(ApprovalState.Authorized, id, FollowupState.Sending))
                    sendFollowup(request, id, prompt, recheck = false)
                }
            } catch (error: ApiFailure) {
                fail(request, entry, error, ApprovalState.RetryApply)
            } finally {
                inFlight.remove(request.token)
                drainRefresh(request)
            }
        }
    }

    private fun refresh(request: BrowserRequest) {
        val entry = mutable.value[request]
        when {
            entry?.approval == ApprovalState.Reading ||
                entry?.approval == ApprovalState.Applying ||
                entry?.approval == ApprovalState.CheckingApproval ||
                entry?.followup == FollowupState.Sending -> refreshAgain.add(request)
            entry?.followup == FollowupState.Unconfirmed -> resumeFollowup(request, entry)
            else -> read(request)
        }
    }

    private fun read(request: BrowserRequest) {
        val previous = mutable.value[request]
        val checkingApproval = previous?.approval == ApprovalState.ApprovalUnconfirmed
        val canRead =
            previous == null ||
                checkingApproval ||
                previous.approval == ApprovalState.Ready ||
                previous.approval == ApprovalState.ReadFailed ||
                previous.approval == ApprovalState.RetryApply ||
                previous.approval == ApprovalState.Authorized &&
                    previous.followup == FollowupState.Ready
        if (!canRead) return
        val reading =
            if (checkingApproval) ApprovalState.CheckingApproval else ApprovalState.Reading
        put(request, (previous ?: Entry(reading)).copy(approval = reading))
        viewModelScope.launch {
            try {
                val entry =
                    readWithBoundedRetry({ viewModelScope.isActive }) {
                        readBrowserEntry(request, previous)
                    }
                put(request, entry ?: Entry(ApprovalState.Unavailable))
                if (request in visible.keys && entry?.followup == FollowupState.Unconfirmed) {
                    resumeFollowup(request, entry)
                }
            } catch (error: ApiFailure) {
                fail(
                    request,
                    previous ?: Entry(reading),
                    error,
                    if (checkingApproval) ApprovalState.ApprovalUnconfirmed
                    else ApprovalState.ReadFailed,
                )
            } finally {
                drainRefresh(request)
            }
        }
    }

    private fun drainRefresh(request: BrowserRequest) {
        if (refreshAgain.remove(request) && request in visible.keys) refresh(request)
        pruneInactive(request)
    }

    private fun resumeFollowup(request: BrowserRequest, entry: Entry) {
        val id = entry.browserId ?: return
        val prompt = request.prompt ?: return
        if (inFlight.putIfAbsent(request.token, request) != null) return
        put(request, Entry(ApprovalState.Authorized, id, FollowupState.Sending))
        viewModelScope.launch {
            try {
                sendFollowup(request, id, prompt, recheck = true)
            } finally {
                inFlight.remove(request.token)
                drainRefresh(request)
            }
        }
    }

    private suspend fun sendFollowup(
        request: BrowserRequest,
        id: String,
        prompt: String,
        recheck: Boolean,
    ) {
        try {
            val delivery =
                continuation.sendAutomatically(
                    request.threadId,
                    id,
                    prompt,
                    visible,
                    request,
                    recheck,
                ) {
                    readBrowser(request, id)?.let {
                        it.completedAt != null && it.cloudBrowserEnabled
                    } == true
                }
            if (delivery == FollowupDelivery.PrerequisiteLost) {
                put(request, Entry(ApprovalState.Unavailable, id))
            } else {
                put(request, Entry(ApprovalState.Authorized, id, delivery.toFollowupState()))
                if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
            }
        } catch (error: ApiFailure) {
            fail(
                request,
                Entry(ApprovalState.Authorized, id, FollowupState.Unconfirmed),
                error,
                ApprovalState.Authorized,
            )
        }
    }

    private suspend fun readBrowser(request: BrowserRequest, expected: String?) =
        service.browserRequest(request.token).takeIf {
            it.chatThreadId.equals(request.threadId, ignoreCase = true) &&
                (expected == null || it.id == expected)
        }

    private suspend fun readBrowserEntry(request: BrowserRequest, previous: Entry?): Entry? {
        val current = readBrowser(request, previous?.browserId) ?: return null
        if (current.completedAt == null) return Entry(ApprovalState.Ready, current.id)
        val receipt = request.prompt?.let { continuation.receipt(request.threadId, current.id) }
        if (receipt != null) {
            return Entry(ApprovalState.Authorized, current.id, receipt.toFollowupState())
        }
        if (!current.cloudBrowserEnabled) return null
        val followup =
            when {
                request.prompt == null -> FollowupState.Idle
                previous?.approval == ApprovalState.ApprovalUnconfirmed -> FollowupState.Unconfirmed
                else -> FollowupState.Ready
            }
        return Entry(ApprovalState.Authorized, current.id, followup)
    }

    private fun reconcile(request: BrowserRequest, entry: Entry, ui: ConversationUiState?): Entry {
        val id = entry.browserId ?: return entry
        if (
            request.prompt == null ||
                entry.approval == ApprovalState.Unavailable ||
                entry.followup == FollowupState.Idle
        )
            return entry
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
        val next =
            if (error.targetUnavailable()) Entry(ApprovalState.Unavailable, entry.browserId)
            else entry.copy(approval = fallback)
        put(request, next)
        if (error.isWorkspaceSessionFailure()) onFailure(error)
    }

    private fun put(request: BrowserRequest, entry: Entry) {
        recent.remove(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: BrowserRequest) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        if (
            request in visible.keys ||
                request in refreshAgain ||
                inFlight[request.token] == request ||
                entry.followup.isPending
        )
            return
        val retain =
            when (entry.approval) {
                ApprovalState.Authorized,
                ApprovalState.Canceled,
                ApprovalState.Unavailable -> true
                // Reentry needs the browser ID for readback.
                ApprovalState.Ready,
                ApprovalState.ReadFailed -> entry.browserId != null
                else -> return
            }
        val evicted = recent.keyToEvict(request, retain) ?: return
        mutable.value = entries - evicted
    }
}
