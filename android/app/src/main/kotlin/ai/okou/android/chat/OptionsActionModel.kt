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

    private data class Entry(
        val readStatus: OptionsReadStatus = OptionsReadStatus.Loading,
        val followup: FollowupState = FollowupState.Idle,
        val selectedOptionId: String? = null,
        val localConfirmed: ChatOptionsSelection? = null,
    )

    private val continuation = ChatActionContinuation(composer, history)
    private val entries = MutableStateFlow<Map<OptionsReceiptKey, Entry>>(emptyMap())
    private val jobs = ConversationCardTracker<OptionsReceiptKey>(scope)
    private var retired = false

    internal fun onChatChanges(changes: ChatChanges) {
        if (retired || !changes.resync) return
        for (key in jobs.visibleKeys) {
            if (!isSettled(key)) refreshStatus(key)
        }
    }

    internal fun currentCard(request: OptionsActionRequest): OptionsCardState {
        val key = request.receiptKey
        return project(request, currentEntry(key), transcriptReceipt(key, history.value))
    }

    internal fun observe(request: OptionsActionRequest): Flow<OptionsCardState> {
        val key = request.receiptKey
        val local = entries.map { it[key] ?: Entry() }.distinctUntilChanged()
        val recorded = history.map { transcriptReceipt(key, it) }.distinctUntilChanged()
        return combine(local, recorded) { entry, receipt -> project(request, entry, receipt) }
            .distinctUntilChanged()
    }

    internal fun activate(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (jobs.activate(key) && !isSettled(key)) refreshStatus(key)
    }

    internal fun deactivate(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (jobs.deactivate(key)) prune(key)
    }

    internal fun selectOption(request: OptionsActionRequest, optionId: String) {
        if (retired || request.payload.options.none { it.id == optionId }) return
        val key = request.receiptKey
        updateEntry(key) { entry ->
            if (project(request, entry, transcriptReceipt(key, history.value)).controlsDisabled) {
                entry
            } else {
                entry.copy(selectedOptionId = optionId)
            }
        }
    }

    internal fun confirm(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        val card = currentCard(request)
        if (card.controlsDisabled) return
        val option = card.selectedOption
        // A pending status read must not block or race with an explicit confirmation write.
        jobs.cancel(key)
        jobs.launchExclusive(
            key = key,
            onStarted = {
                updateEntry(key) { entry ->
                    if (!effectiveFollowup(key, entry).canSend) entry
                    else entry.copy(followup = FollowupState.Sending)
                }
            },
            onFinally = {
                if (!retired) {
                    updateEntry(key) { entry ->
                        if (entry.followup == FollowupState.Sending) {
                            entry.copy(followup = FollowupState.Idle)
                        } else {
                            entry
                        }
                    }
                    prune(key)
                }
            },
        ) {
            if (isSettled(key)) return@launchExclusive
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
                updateEntry(key) { entry ->
                    entry.copy(
                        readStatus = OptionsReadStatus.Pending,
                        followup = delivery.toFollowupState(),
                        localConfirmed = selection,
                    )
                }
                if (delivery == FollowupDelivery.Sent) onAccepted(key.threadId)
            } catch (error: ApiFailure) {
                handleFailure(key, error) { entry -> entry.copy(followup = FollowupState.Failed) }
            }
        }
    }

    internal fun clear() {
        retired = true
        entries.value = emptyMap()
        jobs.clear()
    }

    private fun refreshStatus(key: OptionsReceiptKey) {
        if (retired || isSettled(key) || currentEntry(key).followup == FollowupState.Sending) return
        jobs.launchCoalesced(
            key = key,
            shouldContinue = {
                !retired &&
                    jobs.isVisible(key) &&
                    !isSettled(key) &&
                    currentEntry(key).followup != FollowupState.Sending
            },
            onFinally = { if (!retired) prune(key) },
        ) {
            if (isSettled(key)) return@launchCoalesced
            try {
                val observed = composer.observeInput(key.threadId, key.requestId)
                if (retired || isSettled(key)) return@launchCoalesced
                val disposition = observed.disposition
                updateEntry(key) { entry ->
                    val followup = effectiveFollowup(key, entry)
                    if (followup.isReceipt || followup == FollowupState.Sending) {
                        entry
                    } else {
                        entry.copy(
                            readStatus = OptionsReadStatus.Pending,
                            followup = disposition?.toFollowupState() ?: entry.followup,
                        )
                    }
                }
            } catch (error: ApiFailure) {
                handleFailure(key, error) { entry ->
                    if (entry.followup == FollowupState.Sending) {
                        entry
                    } else {
                        val nextStatus =
                            if (error is ApiFailure.Http && error.status == 404) {
                                OptionsReadStatus.Unavailable
                            } else {
                                OptionsReadStatus.LoadFailed
                            }
                        entry.copy(readStatus = nextStatus)
                    }
                }
            }
        }
    }

    private suspend fun handleFailure(
        key: OptionsReceiptKey,
        error: ApiFailure,
        onRecoverable: (Entry) -> Entry,
    ) {
        currentCoroutineContext().ensureActive()
        if (retired || isSettled(key)) return
        if (error.isWorkspaceSessionFailure()) {
            updateEntry(key) { entry ->
                if (entry.followup == FollowupState.Sending)
                    entry.copy(followup = FollowupState.Idle)
                else entry
            }
            onSessionFailure(error)
            return
        }
        updateEntry(key) { entry ->
            if (effectiveFollowup(key, entry).isReceipt) entry else onRecoverable(entry)
        }
    }

    private fun project(
        request: OptionsActionRequest,
        entry: Entry,
        receipt: TranscriptReceipt,
    ): OptionsCardState {
        val followup = entry.followup.reconcile(receipt.delivery)
        val readStatus = if (followup.isReceipt) OptionsReadStatus.Pending else entry.readStatus
        val confirmedSelection =
            if (followup == FollowupState.Sent) receipt.selection ?: entry.localConfirmed else null
        val targetOptionId = confirmedSelection?.optionId ?: entry.selectedOptionId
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

    private fun currentEntry(key: OptionsReceiptKey): Entry = entries.value[key] ?: Entry()

    private fun effectiveFollowup(key: OptionsReceiptKey, entry: Entry): FollowupState =
        entry.followup.reconcile(transcriptReceipt(key, history.value).delivery)

    private fun isSettled(key: OptionsReceiptKey): Boolean =
        effectiveFollowup(key, currentEntry(key)).isReceipt

    private fun updateEntry(key: OptionsReceiptKey, transform: (Entry) -> Entry) {
        entries.update { current ->
            val existing = current[key] ?: Entry()
            val updated = transform(existing)
            if (updated == existing) current else current + (key to updated)
        }
    }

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
        if (jobs.isVisible(key) || jobs.hasJob(key) || key !in entries.value) return
        val evicted = jobs.keyToEvict(key, retain = true) ?: return
        entries.update { it - evicted }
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
