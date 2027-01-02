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

fun OptionsActionModel?.textFor(threadId: String, enabled: Boolean): OptionsText? =
    when {
        !enabled -> null
        this == null -> OptionsText(threadId, hasModel = false)
        else -> textSnapshot(threadId)
    }

internal data class OptionsReceiptKey(val threadId: String, val requestId: String)

internal val OptionsActionRequest.receiptKey: OptionsReceiptKey
    get() = OptionsReceiptKey(threadId, requestId)

enum class OptionsReadStatus {
    Loading,
    Pending,
    Unavailable,
    LoadFailed,
}

data class OptionsCardState(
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

class OptionsActionModel(
    private val continuation: ConversationDocumentContinuation,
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

    private class ResolvedOptions(entry: Entry, receipt: TranscriptReceipt) {
        val followup = entry.followup.reconcile(receipt.delivery)
        val readStatus = if (followup.isReceipt) OptionsReadStatus.Pending else entry.readStatus
        val confirmed =
            if (followup == FollowupState.Sent) receipt.selection ?: entry.localConfirmed else null
        val optionId =
            if (followup.isFinalReceipt) null else confirmed?.optionId ?: entry.selectedOptionId
    }

    private val entries = MutableStateFlow<Map<OptionsReceiptKey, Entry>>(emptyMap())
    private val jobs = ConversationCardTracker<OptionsReceiptKey>(scope)
    private val resumed = VisibleConversationCards<OptionsReceiptKey>()
    private var retired = false
    private val statusReads =
        InputStatusReads<OptionsReceiptKey, ConversationInputObservation>(
            scope = scope,
            history = history,
            isVisible = resumed::contains,
            isEligible = ::canReadStatus,
            read = { key -> continuation.observeInput(key.threadId, key.requestId) },
            onSuccess = { key, observed ->
                updateEntry(key) { entry ->
                    entry.copy(
                        readStatus = OptionsReadStatus.Pending,
                        followup = observed.disposition ?: entry.followup,
                    )
                }
            },
            onFailure = { key, unavailable ->
                if (unavailable) {
                    updateEntry(key) { Entry(readStatus = OptionsReadStatus.Unavailable) }
                } else if (currentEntry(key).readStatus != OptionsReadStatus.Unavailable) {
                    updateEntry(key) { it.copy(readStatus = OptionsReadStatus.LoadFailed) }
                }
            },
            onSessionFailure = onSessionFailure,
            onFinish = { key -> if (!retired) prune(key) },
        )

    fun onChatChanges(changes: ChatChanges) {
        if (retired || !changes.resync) return
        for (key in resumed.keys) refreshStatus(key)
    }

    fun currentCard(request: OptionsActionRequest): OptionsCardState {
        val key = request.receiptKey
        return project(request, currentEntry(key), transcriptReceipt(key, history.value))
    }

    /** Take one passive snapshot for a copy, Find session or local share preview. */
    fun textSnapshot(threadId: String): OptionsText {
        val state = history.value
        val transcript =
            state.takeIf { it.thread?.id.equals(threadId, ignoreCase = true) }?.transcript
        val selected =
            transcript?.optionsSelections.orEmpty().mapValuesTo(mutableMapOf()) {
                it.value.optionId
            }
        val unavailable = mutableSetOf<String>()
        for ((key, entry) in entries.value) {
            if (!key.threadId.equals(threadId, ignoreCase = true)) continue
            val resolved = ResolvedOptions(entry, transcriptReceipt(key, state))
            if (resolved.readStatus == OptionsReadStatus.Unavailable) {
                unavailable.add(key.requestId)
            }
            // A local rejection or revocation can precede the removal of the recorded choice.
            val choice = resolved.optionId
            if (choice == null) selected.remove(key.requestId) else selected[key.requestId] = choice
        }
        return OptionsText(threadId, selected, unavailable)
    }

    fun observe(request: OptionsActionRequest): Flow<OptionsCardState> {
        val key = request.receiptKey
        val local = entries.map { it[key] ?: Entry() }.distinctUntilChanged()
        val recorded = history.map { transcriptReceipt(key, it) }.distinctUntilChanged()
        return combine(local, recorded) { entry, receipt -> project(request, entry, receipt) }
            .distinctUntilChanged()
    }

    internal fun mount(request: OptionsActionRequest) {
        jobs.activate(request.receiptKey)
    }

    internal fun unmount(request: OptionsActionRequest) {
        val key = request.receiptKey
        if (jobs.deactivate(key)) {
            statusReads.cancel(key)
            prune(key)
        }
    }

    fun activate(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (resumed.enter(key)) refreshStatus(key)
    }

    fun deactivate(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        resumed.leave(key)
        if (key !in resumed) statusReads.pause(key)
    }

    fun selectOption(request: OptionsActionRequest, optionId: String) {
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

    fun confirm(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        val card = currentCard(request)
        if (card.controlsDisabled) return
        val option = card.selectedOption
        // A pending status read must not block or race with an explicit confirmation write.
        statusReads.cancel(key)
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
                val delivery =
                    continuation.sendDocument(
                        threadId = key.threadId,
                        actionId = key.requestId,
                        prompt = prompt,
                        userMessage =
                            questionAnswerDocument(
                                prompt,
                                "${request.payload.title}\n${option.label}",
                            ),
                    )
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
                currentCoroutineContext().ensureActive()
                if (retired || isSettled(key)) return@launchExclusive
                if (error.isWorkspaceSessionFailure()) {
                    updateEntry(key) { it.copy(followup = FollowupState.Idle) }
                    onSessionFailure(error)
                } else {
                    updateEntry(key) { it.copy(followup = FollowupState.Failed) }
                }
            }
        }
    }

    fun clear() {
        retired = true
        entries.value = emptyMap()
        statusReads.clear()
        jobs.clear()
    }

    private fun canReadStatus(key: OptionsReceiptKey): Boolean =
        !retired && effectiveFollowup(key, currentEntry(key)).canSend

    private fun refreshStatus(key: OptionsReceiptKey) {
        statusReads.refresh(key)
    }

    private fun project(
        request: OptionsActionRequest,
        entry: Entry,
        receipt: TranscriptReceipt,
    ): OptionsCardState {
        val resolved = ResolvedOptions(entry, receipt)
        return OptionsCardState(
            readStatus = resolved.readStatus,
            followup = resolved.followup,
            selectedOption = request.payload.selectedOption(resolved.optionId),
            confirmedLabel = resolved.confirmed?.optionLabel,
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
        return TranscriptReceipt(
            delivery = transcript.inputReceipts[normalizedId],
            selection = transcript.optionsSelections[normalizedId],
        )
    }

    private fun prune(key: OptionsReceiptKey) {
        if (
            jobs.isVisible(key) ||
                jobs.hasJob(key) ||
                statusReads.isRunning(key) ||
                key !in entries.value
        ) {
            return
        }
        val evicted = jobs.keyToEvict(key, retain = true) ?: return
        entries.update { it - evicted }
    }
}
