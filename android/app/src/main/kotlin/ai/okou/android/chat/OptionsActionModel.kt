package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

internal data class OptionsReceiptKey(val threadId: String, val requestId: String)

internal val OptionsActionRequest.receiptKey: OptionsReceiptKey
    get() = OptionsReceiptKey(threadId, requestId)

internal enum class OptionsReadStatus {
    Loading,
    Pending,
    Unavailable,
    LoadFailed,
}

internal data class OptionsCardState(
    val readStatus: OptionsReadStatus,
    val followup: FollowupState,
    val selectedOption: ChatOptionsOption,
    val confirmedLabel: String?,
) {
    val isSettled: Boolean
        get() = followup.isReceipt

    val isUnavailable: Boolean
        get() = readStatus == OptionsReadStatus.Unavailable && !isSettled

    val isSubmitting: Boolean
        get() = followup == FollowupState.Sending

    val controlsDisabled: Boolean
        get() =
            isSubmitting || isSettled || isUnavailable || readStatus == OptionsReadStatus.Loading
}

class OptionsActionModel
internal constructor(
    private val composer: ChatComposerService,
    private val history: StateFlow<ConversationUiState>,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
) {
    private data class TranscriptReceipt(
        val delivery: FollowupDelivery?,
        val selection: ChatOptionsSelection?,
    )

    private data class State(
        val readStatuses: Map<OptionsReceiptKey, OptionsReadStatus> = emptyMap(),
        val entries: Map<OptionsReceiptKey, FollowupState> = emptyMap(),
        val selectedOptions: Map<OptionsReceiptKey, String> = emptyMap(),
        val localConfirmed: Map<OptionsReceiptKey, ChatOptionsSelection> = emptyMap(),
    )

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable = MutableStateFlow(State())
    private val state = mutable.asStateFlow()
    private val reads = ConversationCardTracker<OptionsReceiptKey>(scope)
    private val submissions = ConversationCardTracker<OptionsReceiptKey>(scope)
    private var retired = false

    internal fun onChatChanges(changes: ChatChanges) {
        if (retired || !changes.resync) return
        for (key in reads.visibleKeys) {
            if (!reconcileRecorded(key)) refreshStatus(key)
        }
    }

    internal fun currentCard(request: OptionsActionRequest): OptionsCardState =
        project(request, state.value, transcriptReceipt(request.receiptKey, history.value))

    internal fun observe(request: OptionsActionRequest): Flow<OptionsCardState> {
        val key = request.receiptKey
        val recorded = history.map { transcriptReceipt(key, it) }.distinctUntilChanged()
        return combine(state, recorded) { current, receipt -> project(request, current, receipt) }
            .distinctUntilChanged()
    }

    internal fun activate(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (reads.activate(key) && !reconcileRecorded(key)) {
            refreshStatus(key)
        }
    }

    internal fun deactivate(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (reads.deactivate(key)) prune(key)
    }

    internal fun selectOption(request: OptionsActionRequest, optionId: String) {
        if (retired) return
        if (request.payload.options.none { it.id == optionId }) return
        val key = request.receiptKey
        mutable.update { current ->
            val card = project(request, current, transcriptReceipt(key, history.value))
            if (card.controlsDisabled) current
            else current.copy(selectedOptions = current.selectedOptions + (key to optionId))
        }
    }

    internal fun confirm(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        val card = currentCard(request)
        if (card.controlsDisabled) return
        val option = card.selectedOption
        submissions.launchExclusive(
            key = key,
            onStarted = {
                mutable.update { current ->
                    val entry = effectiveEntry(key, current, transcriptReceipt(key, history.value))
                    if (!entry.canSend) current
                    else current.copy(entries = current.entries + (key to FollowupState.Sending))
                }
            },
            onFinally = {
                if (!retired) {
                    if (state.value.entries[key] == FollowupState.Sending) {
                        mutable.update { current ->
                            if (current.entries[key] == FollowupState.Sending) {
                                current.copy(
                                    entries = current.entries + (key to FollowupState.Idle),
                                )
                            } else {
                                current
                            }
                        }
                    }
                    prune(key)
                }
            },
        ) {
            if (reconcileRecorded(key)) return@launchExclusive
            val prompt =
                formatChatOptionsSelectionMessage(
                    requestId = key.requestId,
                    title = request.payload.title,
                    optionId = option.id,
                    optionLabel = option.label,
                )
            try {
                val delivery = continuation.send(key.threadId, key.requestId, prompt)
                val selection =
                    if (delivery == FollowupDelivery.Sent) {
                        ChatOptionsSelection(key.requestId, option.id, option.label)
                    } else {
                        null
                    }
                mutable.update { current ->
                    current.copy(
                        readStatuses = current.readStatuses + (key to OptionsReadStatus.Pending),
                        entries = current.entries + (key to delivery.toFollowupState()),
                        localConfirmed =
                            if (selection != null) current.localConfirmed + (key to selection)
                            else current.localConfirmed - key,
                    )
                }
                if (delivery == FollowupDelivery.Sent) onAccepted(key.threadId)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (!reconcileRecorded(key)) {
                    if (error.isWorkspaceSessionFailure()) {
                        mutable.update { current ->
                            if (current.entries[key] == FollowupState.Sending) {
                                current.copy(
                                    entries = current.entries + (key to FollowupState.Idle),
                                )
                            } else {
                                current
                            }
                        }
                    } else {
                        mutable.update { current ->
                            current.copy(entries = current.entries + (key to FollowupState.Failed))
                        }
                    }
                }
                if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
            }
        }
    }

    internal fun clear() {
        retired = true
        mutable.value = State()
        reads.clear()
        submissions.clear()
    }

    private fun refreshStatus(key: OptionsReceiptKey) {
        if (retired || submissions.hasJob(key)) return
        val currentEntry = effectiveEntry(key, state.value, transcriptReceipt(key, history.value))
        if (currentEntry.isReceipt || currentEntry == FollowupState.Sending) return
        reads.launchCoalesced(
            key = key,
            shouldContinue = { !retired && reads.isVisible(key) && !submissions.hasJob(key) },
            onFinally = { if (!retired) prune(key) },
        ) {
            if (reconcileRecorded(key) || submissions.hasJob(key)) return@launchCoalesced
            try {
                val observed = composer.observeInput(key.threadId, key.requestId)
                if (retired || reconcileRecorded(key) || submissions.hasJob(key)) {
                    return@launchCoalesced
                }
                val disposition = observed.disposition
                mutable.update { current ->
                    val entry = effectiveEntry(key, current, transcriptReceipt(key, history.value))
                    if (entry.isReceipt || entry == FollowupState.Sending) {
                        current
                    } else if (disposition != null) {
                        current.copy(
                            readStatuses =
                                current.readStatuses + (key to OptionsReadStatus.Pending),
                            entries = current.entries + (key to disposition.toFollowupState()),
                        )
                    } else {
                        current.copy(
                            readStatuses =
                                current.readStatuses + (key to OptionsReadStatus.Pending),
                        )
                    }
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (retired || reconcileRecorded(key) || submissions.hasJob(key)) {
                    return@launchCoalesced
                }
                if (error.isWorkspaceSessionFailure()) {
                    onSessionFailure(error)
                    return@launchCoalesced
                }
                val nextStatus =
                    if (error is ApiFailure.Http && error.status == 404) {
                        OptionsReadStatus.Unavailable
                    } else {
                        OptionsReadStatus.LoadFailed
                    }
                mutable.update { current ->
                    val entry = effectiveEntry(key, current, transcriptReceipt(key, history.value))
                    if (entry.isReceipt || entry == FollowupState.Sending) {
                        current
                    } else {
                        current.copy(readStatuses = current.readStatuses + (key to nextStatus))
                    }
                }
            }
        }
    }

    private fun reconcileRecorded(key: OptionsReceiptKey): Boolean {
        val receipt = transcriptReceipt(key, history.value)
        val entry = effectiveEntry(key, state.value, receipt)
        if (!entry.isReceipt) return false
        mutable.update { current ->
            val updatedEntries =
                if (current.entries[key] == entry) current.entries
                else current.entries + (key to entry)
            val updatedStatuses =
                if (current.readStatuses[key] == OptionsReadStatus.Pending) current.readStatuses
                else current.readStatuses + (key to OptionsReadStatus.Pending)
            val updatedSelections =
                if (entry == FollowupState.Sent && receipt.selection != null) {
                    current.localConfirmed + (key to receipt.selection)
                } else {
                    current.localConfirmed
                }
            current.copy(
                readStatuses = updatedStatuses,
                entries = updatedEntries,
                localConfirmed = updatedSelections,
            )
        }
        return true
    }

    private fun project(
        request: OptionsActionRequest,
        current: State,
        receipt: TranscriptReceipt,
    ): OptionsCardState {
        val key = request.receiptKey
        val followup = effectiveEntry(key, current, receipt)
        val readStatus =
            when {
                followup.isReceipt -> OptionsReadStatus.Pending
                else -> current.readStatuses[key] ?: OptionsReadStatus.Loading
            }
        val confirmedSelection =
            if (followup == FollowupState.Sent) {
                receipt.selection ?: current.localConfirmed[key]
            } else {
                null
            }
        val targetOptionId = confirmedSelection?.optionId ?: current.selectedOptions[key]
        val selectedOption =
            targetOptionId?.let { id -> request.payload.options.firstOrNull { it.id == id } }
                ?: request.payload.options.first()
        return OptionsCardState(
            readStatus = readStatus,
            followup = followup,
            selectedOption = selectedOption,
            confirmedLabel = confirmedSelection?.optionLabel,
        )
    }

    private fun effectiveEntry(
        key: OptionsReceiptKey,
        current: State,
        receipt: TranscriptReceipt,
    ): FollowupState = (current.entries[key] ?: FollowupState.Idle).reconcile(receipt.delivery)

    private fun transcriptReceipt(
        key: OptionsReceiptKey,
        uiState: ConversationUiState?,
    ): TranscriptReceipt {
        val transcript =
            uiState?.takeIf { it.thread?.id.equals(key.threadId, ignoreCase = true) }?.transcript
                ?: return TranscriptReceipt(delivery = null, selection = null)
        val normalizedId = key.requestId.lowercase(Locale.ROOT)
        val delivery =
            transcript.inputReceipts[key.requestId] ?: transcript.inputReceipts[normalizedId]
        val selection =
            transcript.optionsSelections[key.requestId]
                ?: transcript.optionsSelections[normalizedId]
        return TranscriptReceipt(delivery = delivery, selection = selection)
    }

    private fun prune(key: OptionsReceiptKey) {
        if (reads.isVisible(key) || reads.hasJob(key) || submissions.hasJob(key)) return
        val current = state.value
        val hasRetained =
            key in current.readStatuses ||
                key in current.entries ||
                key in current.selectedOptions ||
                key in current.localConfirmed
        if (!hasRetained) return
        val evicted = reads.keyToEvict(key, retain = true) ?: return
        mutable.update { existing ->
            existing.copy(
                readStatuses = existing.readStatuses - evicted,
                entries = existing.entries - evicted,
                selectedOptions = existing.selectedOptions - evicted,
                localConfirmed = existing.localConfirmed - evicted,
            )
        }
    }
}

private fun TextDisposition.toFollowupState(): FollowupState =
    when (this) {
        TextDisposition.Rejected -> FollowupState.Rejected
        TextDisposition.Revoked -> FollowupState.Revoked
        TextDisposition.Accepted,
        TextDisposition.Queued,
        TextDisposition.Consumed,
        TextDisposition.Completed,
        TextDisposition.Failed,
        TextDisposition.Cancelled -> FollowupState.Sent
    }
