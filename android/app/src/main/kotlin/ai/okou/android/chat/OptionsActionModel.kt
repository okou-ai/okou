package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.targetUnavailable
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

internal fun OptionsActionModel?.textFor(threadId: String, enabled: Boolean): OptionsText? =
    when {
        !enabled -> null
        this == null -> OptionsText(threadId, hasModel = false)
        else -> textSnapshot(threadId)
    }

// A share must omit cards without a visible choice, even while ChatForms is unavailable.
internal fun OptionsActionModel?.shareTextFor(
    threadId: String,
    enabled: Boolean,
    cards: Map<String, List<ShareCard?>>,
): ShareOptions =
    ShareOptions(cards, textFor(threadId, enabled) ?: OptionsText(threadId, hasModel = false))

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
        for (key in jobs.visibleKeys) refreshStatus(key)
    }

    internal fun currentCard(request: OptionsActionRequest): OptionsCardState {
        val key = request.receiptKey
        return project(request, currentEntry(key), transcriptReceipt(key, history.value))
    }

    /** Take one passive snapshot for a copy, Find session or local share preview. */
    internal fun textSnapshot(threadId: String): OptionsText {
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
            val receipt = transcriptReceipt(key, state)
            val followup = entry.followup.reconcile(receipt.delivery)
            if (entry.readStatus == OptionsReadStatus.Unavailable && !followup.isReceipt) {
                unavailable.add(key.requestId)
            }
            // A rejection or revocation can arrive before history catches up. With no local
            // choice, the card shows the first option even if history still has a selection.
            val choice =
                entry.confirmedSelection(followup, receipt)?.optionId ?: entry.selectedOptionId
            if (choice == null) selected.remove(key.requestId) else selected[key.requestId] = choice
        }
        return OptionsText(threadId, selected, unavailable)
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
        if (jobs.activate(key)) refreshStatus(key)
    }

    internal fun deactivate(request: OptionsActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (jobs.deactivate(key)) {
            if (currentEntry(key).followup.canSend) jobs.cancel(key)
            prune(key)
        }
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

    internal fun clear() {
        retired = true
        entries.value = emptyMap()
        jobs.clear()
    }

    private fun refreshStatus(key: OptionsReceiptKey) {
        fun canRead() =
            !retired && jobs.isVisible(key) && effectiveFollowup(key, currentEntry(key)).canSend

        if (!canRead()) return
        jobs.launchCoalesced(
            key = key,
            shouldContinue = ::canRead,
            onFinally = { if (!retired) prune(key) },
        ) {
            try {
                val observed =
                    readWithBoundedRetry(::canRead) {
                        composer.observeInput(key.threadId, key.requestId)
                    }
                currentCoroutineContext().ensureActive()
                if (!canRead()) return@launchCoalesced
                updateEntry(key) { entry ->
                    entry.copy(
                        readStatus = OptionsReadStatus.Pending,
                        followup = observed.disposition?.toFollowupState() ?: entry.followup,
                    )
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (!canRead()) return@launchCoalesced
                when {
                    error.isWorkspaceSessionFailure() -> onSessionFailure(error)
                    error.targetUnavailable() -> {
                        jobs.clearPending(key)
                        updateEntry(key) { Entry(readStatus = OptionsReadStatus.Unavailable) }
                    }
                    currentEntry(key).readStatus != OptionsReadStatus.Unavailable -> {
                        updateEntry(key) { it.copy(readStatus = OptionsReadStatus.LoadFailed) }
                    }
                }
            }
        }
    }

    private fun Entry.confirmedSelection(followup: FollowupState, receipt: TranscriptReceipt) =
        if (followup == FollowupState.Sent) receipt.selection ?: localConfirmed else null

    private fun project(
        request: OptionsActionRequest,
        entry: Entry,
        receipt: TranscriptReceipt,
    ): OptionsCardState {
        val followup = entry.followup.reconcile(receipt.delivery)
        val readStatus = if (followup.isReceipt) OptionsReadStatus.Pending else entry.readStatus
        val confirmedSelection = entry.confirmedSelection(followup, receipt)
        val targetOptionId = confirmedSelection?.optionId ?: entry.selectedOptionId
        val selectedOption = request.payload.selectedOption(targetOptionId)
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
        return TranscriptReceipt(
            delivery = transcript.inputReceipts[normalizedId],
            selection = transcript.optionsSelections[normalizedId],
        )
    }

    private fun prune(key: OptionsReceiptKey) {
        if (jobs.isVisible(key) || jobs.hasJob(key) || key !in entries.value) return
        val evicted = jobs.keyToEvict(key, retain = true) ?: return
        entries.update { it - evicted }
    }
}
