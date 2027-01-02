package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.nextPaneFeedbackOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal sealed interface MarkAllRead {
    data object Writing : MarkAllRead

    class Confirming(val retry: Retry? = null) : MarkAllRead

    sealed class Feedback : MarkAllRead {
        val order = nextPaneFeedbackOrder()
    }

    class WriteFailed : Feedback()

    class Retry : Feedback()
}

internal fun MarkAllRead?.withoutRetryRequest(): MarkAllRead? =
    (this as? MarkAllRead.Confirming)?.retry ?: this

/** Owns read transactions and their receipts. The list model schedules and publishes indicators. */
internal class ChatReadMutationOwner(
    private val service: ChatReadMutationService,
    private val mutable: ChatListStatePublisher,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val requireCurrent: suspend () -> Unit,
    private val remoteAccessVerified: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val onNotificationsMayBeRead: ((Long) -> Unit)?,
    private val visibleListVisit: () -> Long?,
    private val invalidateIndicators: () -> Unit,
    private val indicatorsReading: () -> Boolean,
    private val readIndicatorsAfterWrite: suspend ((String) -> Boolean) -> Unit,
    private val readCoordinator: ChatReadCoordinator,
    private val readDetail: suspend (String) -> ThreadDetail?,
) {
    private val indicatorReadReceipts = mutableMapOf<String, ChatTimestamp>()
    private val readConfirmations = mutableMapOf<String, ReadConfirmation>()

    class ReadConfirmation(
        val intent: ChatReadIntent,
        val receiptCoversIntent: Boolean,
        val rejected: Boolean = false,
        val alreadySatisfied: Boolean = false,
        var unconfirmedInverse: ChatReadIntent? = null,
    ) {
        var restorableIntent: ChatReadIntent? = intent
        var confirmedByReadback = false

        val confirmed: Boolean
            get() = receiptCoversIntent || confirmedByReadback
    }

    fun markAllRead(reconcile: () -> Unit) {
        if (!current() || !remoteAccessVerified()) return
        val state = mutable.value
        if (!state.canMarkAllRead()) return
        val visit = visibleListVisit()
        mutable.value = state.copy(markAllRead = MarkAllRead.Writing)
        scope.launch {
            var result: MarkAllRead? = null
            try {
                requireCurrent()
                service.markAllRead()
                requireCurrent()
                onNotificationsMayBeRead?.invoke(0L)
                result = MarkAllRead.Confirming()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrent()
                if (error.isWorkspaceSessionFailure()) onFailure(error)
                result = MarkAllRead.WriteFailed()
            } finally {
                if (current()) {
                    mutable.value =
                        mutable.value.copy(
                            markAllRead =
                                result.takeIf { visit != null && visit == visibleListVisit() },
                        )
                    // A lost response still needs reconciliation. The write owns its error.
                    reconcile()
                }
            }
        }
    }

    val needsUnreadRetry: Boolean
        get() = (mutable.value.markAllRead as? MarkAllRead.Confirming)?.retry != null

    fun retryUnreadConfirmation(offer: MarkAllRead.Retry): Boolean {
        val state = mutable.value
        if (!current() || !remoteAccessVerified() || state.markAllRead !== offer) return false
        mutable.value = state.copy(markAllRead = MarkAllRead.Confirming(offer))
        return true
    }

    fun dismissMarkAllReadFeedback(feedback: MarkAllRead.Feedback) {
        val state = mutable.value
        if (current() && state.markAllRead === feedback) {
            mutable.value = state.copy(markAllRead = null)
        }
    }

    fun nextUndo(threadId: String, action: ChatRowAction, fromConversation: Boolean): ChatRowUndo =
        ChatRowUndo(threadId, action, ++undoSequence, fromConversation = fromConversation)

    fun submit(
        threadId: String,
        action: ChatRowAction,
        undoRequest: ChatRowUndo?,
        fromConversation: Boolean,
    ) {
        val state = mutable.value
        val conversationId = threadId.takeIf { fromConversation }
        val undo =
            if (
                undoRequest == null &&
                    action == ChatRowAction.MarkRead &&
                    state.filter == ChatListFilter.Unread
            )
                nextUndo(threadId, action, fromConversation)
            else null
        val intent = ChatReadIntent(action, state.displayUnreadAt?.get(threadId), undoRequest)
        val write = readCoordinator.beginManualWrite(threadId)
        val pending =
            state.copy(
                pendingRowActions = state.pendingRowActions + (threadId to action),
                readIntents = state.readIntents + (threadId to intent),
            )
        mutable.value =
            if (undoRequest == null) pending
            else
                pending.withUndo(fromConversation, undoRequest.copy(phase = ChatUndoPhase.Applying))
        // A new visit can start while the unread write waits for the old acknowledgement.
        if (action == ChatRowAction.MarkUnread && undoRequest == null)
            readCoordinator.markUnread(threadId)
        scope.launch {
            try {
                var confirmation: ReadConfirmation? = null
                try {
                    if (action == ChatRowAction.MarkUnread)
                        readCoordinator.awaitSubmission(threadId)
                    requireCurrent()
                    if (undoRequest != null) {
                        val latest = mutable.value
                        val earlier = readConfirmations[threadId]?.restorableIntent
                        val beforeInverse = latest.discardReadIntent(threadId, intent, earlier)
                        if (!beforeInverse.undoApplies(undoRequest)) {
                            if (beforeInverse !== latest) mutable.value = beforeInverse
                            if (beforeInverse.hasConfirmedUnread(threadId))
                                dismissRowUndo(undoRequest)
                            else failRowUndo(undoRequest)
                            return@launch
                        }
                        // Undo is conditional on its target still being valid.
                        readCoordinator.markUnread(threadId)
                    }
                    confirmation = writeReadIntent(threadId, intent, conversationId)
                } finally {
                    write.close()
                    if (undoRequest == null && current()) releasePending(threadId, confirmation)
                }
                requireCurrent()
                if (
                    undoRequest != null &&
                        (confirmation.rejected || confirmation.receiptCoversIntent)
                ) {
                    if (
                        confirmation.receiptCoversIntent ||
                            mutable.value.hasConfirmedUnread(threadId)
                    )
                        dismissRowUndo(undoRequest)
                    else failRowUndo(undoRequest)
                    invalidateIndicators()
                    return@launch
                }
                if (
                    undo != null &&
                        confirmation.receiptCoversIntent &&
                        !confirmation.alreadySatisfied
                )
                    offerUndo(undo)
                readIndicatorsAfterWrite { it == threadId && !confirmation.receiptCoversIntent }
                requireCurrent()
                // Keep tracking a lost response for late confirmation. A later rejection
                // must not restore this projection after verification failed.
                if (!confirmation.confirmed) confirmation.restorableIntent = null
                val unconfirmed =
                    !confirmation.confirmed &&
                        !confirmation.rejected &&
                        readConfirmations[threadId] === confirmation &&
                        mutable.value.readIntents[threadId] === confirmation.intent
                if (unconfirmed) {
                    mutable.value =
                        mutable.value.discardReadIntent(threadId, confirmation.intent, null)
                }
                if (undoRequest != null) {
                    if (confirmation.confirmed) dismissRowUndo(undoRequest)
                    else if (unconfirmed) failRowUndo(undoRequest)
                } else if (unconfirmed) {
                    mutable.value =
                        mutable.value.withRowFailure(
                            ChatRowActionFailure(action, conversationId = conversationId),
                        )
                }
            } finally {
                if (undoRequest != null && current()) releasePending(threadId)
            }
        }
    }

    private fun releasePending(threadId: String, confirmation: ReadConfirmation? = null) {
        val confirmedUnread =
            confirmation?.receiptCoversIntent == true &&
                confirmation.intent.action == ChatRowAction.MarkUnread
        mutable.publish(
            mutable.value.releasePendingRowAction(threadId),
            if (confirmedUnread) setOf(threadId) else emptySet(),
        )
    }

    private suspend fun writeReadIntent(
        threadId: String,
        intent: ChatReadIntent,
        conversationId: String? = null,
    ): ReadConfirmation {
        val reportFailure = intent.undoRequest == null
        var alreadySatisfied = false
        suspend fun writeRead(): Boolean {
            requireCurrent()
            val receipt =
                if (intent.action == ChatRowAction.MarkUnread) service.markUnread(threadId)
                else service.markRead(threadId)
            return intent.matchesReadCursor(receipt.lastReadAt)
        }
        val received =
            try {
                ChatWriteRetries().run { retrying ->
                    // The server can still show the old value while an inverse is unconfirmed.
                    if (
                        retrying && readConfirmations[threadId].unconfirmedInverseOf(intent) == null
                    ) {
                        requireCurrent()
                        alreadySatisfied =
                            readThreadForConfirmation(threadId)?.let {
                                intent.matchesReadCursor(it.lastReadAt)
                            } == true
                    }
                    // Preflight can stop the retry. The subsequent indicator read owns the display.
                    alreadySatisfied || writeRead()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrent()
                if (error.isWorkspaceSessionFailure()) onFailure(error)
                requireCurrent()
                val connectionFailed = error is ApiFailure.Network && error.connectionFailed
                if (error.writeDidNotExecute()) {
                    val state = mutable.value
                    val earlier = readConfirmations[threadId]?.restorableIntent
                    val rolledBack = state.discardReadIntent(threadId, intent, earlier)
                    mutable.value =
                        if (reportFailure)
                            rolledBack.withRowFailure(
                                ChatRowActionFailure(
                                    intent.action,
                                    connectionFailed = connectionFailed,
                                    conversationId = conversationId,
                                ),
                            )
                        else rolledBack
                    return ReadConfirmation(
                        intent,
                        receiptCoversIntent = false,
                        rejected = true,
                    )
                }
                false
            }
        requireCurrent()
        if (received && intent.action == ChatRowAction.MarkRead) {
            onNotificationsMayBeRead?.invoke(0L)
        }
        val unconfirmedInverse =
            if (!received) readConfirmations[threadId].unconfirmedInverseOf(intent) else null
        // Both responses were lost. The newer read changes the dot, but it cannot
        // settle the earlier unread write or enable its previous Undo.
        val projected =
            if (unconfirmedInverse?.action == ChatRowAction.MarkUnread) {
                ChatReadIntent(intent.action, intent.through, verifyingUnread = true).also {
                    mutable.value = mutable.value.discardReadIntent(threadId, intent, it)
                }
            } else intent
        return ReadConfirmation(
                projected,
                received,
                alreadySatisfied = alreadySatisfied,
                unconfirmedInverse = unconfirmedInverse,
            )
            .also { readConfirmations[threadId] = it }
    }

    private fun ReadConfirmation?.unconfirmedInverseOf(intent: ChatReadIntent): ChatReadIntent? =
        this?.takeUnless { it.receiptCoversIntent || it.intent.action == intent.action }?.intent

    private fun ChatReadIntent.matchesReadCursor(lastReadAt: String?): Boolean =
        if (action == ChatRowAction.MarkUnread) lastReadAt == null
        else lastReadAt?.let { covers(chatTimestamp(it)) } == true

    private fun ChatReadIntent.covers(watermark: ChatTimestamp): Boolean =
        through?.let { watermark >= chatTimestamp(it) } ?: true

    private suspend fun readThreadForConfirmation(threadId: String): ThreadDetail? =
        try {
            readDetail(threadId).also { requireCurrent() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            requireCurrent()
            if (error.isWorkspaceSessionFailure()) onFailure(error)
            requireCurrent()
            null
        }

    private var undoSequence = 0L
    private var latestOfferedListUndo = 0L
    private var latestOfferedConversationUndo = 0L
    private var listUndoClearedThrough = 0L

    fun undoRowAction(undo: ChatRowUndo, submit: (ChatRowUndo) -> Boolean): Boolean {
        val state = mutable.value
        if (
            !current() ||
                state.activeUndo(undo.fromConversation) !== undo ||
                undo.phase != ChatUndoPhase.Offered ||
                state.isUndoBlocked(undo)
        )
            return false
        if (!submit(undo)) failRowUndo(undo)
        return true
    }

    internal fun dismissRowUndo(undo: ChatRowUndo) {
        val state = mutable.value
        if (current() && state.activeUndo(undo.fromConversation)?.sequence == undo.sequence)
            mutable.value = state.withUndo(undo.fromConversation, null)
    }

    fun failRowUndo(undo: ChatRowUndo) {
        if (!current()) return
        val state = mutable.value
        val remainingUndo =
            state.activeUndo(undo.fromConversation)?.takeUnless { it.sequence == undo.sequence }
        val failure =
            ChatRowActionFailure(
                undo.inverse,
                conversationId = undo.threadId.takeIf { undo.fromConversation },
                fromUndo = true,
            )
        mutable.value =
            state
                .withUndo(undo.fromConversation, remainingUndo)
                .copy(rowActionFailures = state.rowActionFailures + failure)
    }

    internal fun clearListRowUndo() {
        // Commands from the previous list visit may still finish.
        listUndoClearedThrough = undoSequence
        mutable.value.rowUndo?.let(::dismissRowUndo)
    }

    fun offerUndo(candidate: ChatRowUndo) {
        if (!current()) return
        val state = mutable.value
        val latestOfferedUndo =
            if (candidate.fromConversation) latestOfferedConversationUndo else latestOfferedListUndo
        if (
            candidate.sequence > latestOfferedUndo &&
                (candidate.fromConversation || candidate.sequence > listUndoClearedThrough) &&
                state.undoApplies(candidate)
        ) {
            if (candidate.fromConversation) latestOfferedConversationUndo = candidate.sequence
            else latestOfferedListUndo = candidate.sequence
            mutable.value = state.withUndo(candidate.fromConversation, candidate)
        }
    }

    fun projectAutomaticRead(
        threadId: String,
        boundary: HistoryReadBoundary?,
    ): (() -> Unit)? {
        val through = boundary?.watermark ?: return null
        val state = mutable.value
        val intent = ChatReadIntent(ChatRowAction.MarkRead, through)
        mutable.value =
            state.copy(automaticReadIntents = state.automaticReadIntents + (threadId to intent))
        return {
            val latest = mutable.value
            if (latest.automaticReadIntents[threadId] === intent) {
                mutable.value =
                    latest.copy(automaticReadIntents = latest.automaticReadIntents - threadId)
            }
        }
    }

    suspend fun acknowledgeDisplayedRead(
        threadId: String,
        boundary: HistoryReadBoundary?,
    ): Boolean {
        if (boundary == null) return false
        val unreadAt = mutable.value.displayUnreadAt?.get(threadId)
        // Wait for the newer history to be displayed when indicators are already ahead of it.
        if (unreadAt != null && unreadAt > boundary.watermark) return false
        return markReadWithReceipt(threadId, boundary.eventId)
    }

    suspend fun markReadWithReceipt(
        threadId: String,
        throughEventId: String? = null,
    ): Boolean {
        requireCurrent()
        val previous = readConfirmations[threadId]
        val lastReadAt = service.markRead(threadId, throughEventId).lastReadAt
        requireCurrent()
        if (throughEventId != null && readCoordinator.receiptOverlapsNewerEvent(threadId))
            return false
        val watermark = lastReadAt?.let(::chatTimestamp) ?: return false
        var state = mutable.value
        val undo = previous?.intent?.undoRequest
        if (previous != null && undo != null && readConfirmations[threadId] === previous) {
            // A newly confirmed read supersedes the earlier unread Undo for this chat.
            readConfirmations.remove(threadId)
            state = state.discardReadIntent(threadId, previous.intent, null)
            if (state.activeUndo(undo.fromConversation)?.sequence == undo.sequence) {
                state = state.withUndo(undo.fromConversation, null)
            }
        }
        // The current indicator request can still return unread evidence from before this receipt.
        if (indicatorsReading()) {
            val previousWatermark = indicatorReadReceipts[threadId]
            if (previousWatermark == null || watermark > previousWatermark)
                indicatorReadReceipts[threadId] = watermark
        }
        val indicators = state.indicators
        val saved = state.cachedUnread
        mutable.value =
            if (indicators != null) {
                state.copy(indicators = indicators.acknowledgeUnread(threadId, watermark))
            } else if (saved != null) {
                val unreadAt = saved.unreadAt.acknowledgeUnread(threadId, watermark)
                state.copy(cachedUnread = saved.copy(unreadAt = unreadAt))
            } else state
        onNotificationsMayBeRead?.invoke(0L)
        return true
    }

    private fun Indicators.acknowledgeUnread(
        threadId: String,
        watermark: ChatTimestamp,
    ): Indicators {
        val remainingUnread = unreadAt.acknowledgeUnread(threadId, watermark)
        if (remainingUnread === unreadAt) return this
        val remainingThreads =
            if (threads[threadId] == IndicatorsThreadsValue.UNREAD) threads - threadId else threads
        return copy(threads = remainingThreads, unreadAt = remainingUnread)
    }

    private fun Map<String, String>.acknowledgeUnread(
        threadId: String,
        watermark: ChatTimestamp,
    ): Map<String, String> {
        val unread = this[threadId] ?: return this
        return if (chatTimestamp(unread) <= watermark) this - threadId else this
    }

    /** A read can settle only operations that preceded its dispatch. */
    class IndicatorRead(
        val rows: Map<String, ReadConfirmation>,
        private val bulk: MarkAllRead?,
    ) {
        fun confirmed(state: ChatListUiState): ChatListUiState {
            if (bulk !is MarkAllRead.Confirming && bulk !is MarkAllRead.Retry) return state
            // A retry can be requested or interrupted while this read is in flight.
            return if (state.markAllRead.withoutRetryRequest() === bulk.withoutRetryRequest())
                state.copy(markAllRead = null)
            else state
        }

        fun failed(state: ChatListUiState, failures: Int): ChatListUiState {
            if (bulk !is MarkAllRead.Confirming || state.markAllRead !== bulk) return state
            if (bulk.retry == null && state.indicatorsPhase != ChatReadPhase.Failed && failures < 3)
                return state
            return state.copy(markAllRead = MarkAllRead.Retry())
        }
    }

    fun beginIndicatorRead(): IndicatorRead {
        indicatorReadReceipts.clear()
        return IndicatorRead(readConfirmations.toMap(), mutable.value.markAllRead)
    }

    fun finishIndicatorRead() {
        indicatorReadReceipts.clear()
    }

    suspend fun verifyCursors(
        eligible: Map<String, ReadConfirmation>,
        result: Indicators,
        verifyInvalidatedCursors: Boolean,
        verifyRead: ((String) -> Boolean)?,
    ): Map<String, ThreadDetail>? {
        var checkedCursors: MutableMap<String, ThreadDetail>? = null
        if (verifyInvalidatedCursors || verifyRead != null) {
            for ((id, confirmation) in eligible) {
                if (
                    confirmation.receiptCoversIntent ||
                        (!verifyInvalidatedCursors && verifyRead?.invoke(id) != true) ||
                        readConfirmations[id] !== confirmation
                )
                    continue
                if (
                    confirmation.intent.action == ChatRowAction.MarkUnread &&
                        confirmation.unconfirmedInverse == null &&
                        id in result.unreadAt
                )
                    continue
                val detail = readThreadForConfirmation(id) ?: continue
                val cursors =
                    checkedCursors
                        ?: mutableMapOf<String, ThreadDetail>().also {
                            checkedCursors = it
                        }
                cursors[id] = detail
            }
        }
        return checkedCursors
    }

    data class ReconciledIndicators(
        val indicators: Indicators,
        val settled: Set<String>,
        val confirmedUnread: Set<String>,
    )

    fun reconcileIndicators(
        eligible: Map<String, ReadConfirmation>,
        result: Indicators,
        checkedCursors: Map<String, ThreadDetail>?,
    ): ReconciledIndicators {
        var reconciled =
            indicatorReadReceipts.entries.fold(result) { status, (id, watermark) ->
                status.acknowledgeUnread(id, watermark)
            }
        val settled = mutableSetOf<String>()
        val confirmedUnread = mutableSetOf<String>()
        val visible = mutable.value.readIntents
        fun confirm(id: String, intent: ChatReadIntent) {
            if (visible[id] === intent) settled.add(id)
            if (intent.action == ChatRowAction.MarkUnread) confirmedUnread.add(id)
        }
        for ((id, confirmation) in eligible) {
            if (readConfirmations[id] !== confirmation) continue
            val inverse = confirmation.unconfirmedInverse
            val observedUnread =
                confirmation.intent.action == ChatRowAction.MarkUnread &&
                    inverse == null &&
                    id in result.unreadAt
            // A bounded indicator result can miss a chat. Read the cursor itself when
            // needed, but wait for different evidence if an inverse may still be
            // pending.
            val cursorConfirmed =
                checkedCursors?.get(id)?.let { detail ->
                    val cursor = detail.lastReadAt
                    if (inverse == null) {
                        val matches = confirmation.intent.matchesReadCursor(cursor)
                        if (matches && cursor != null)
                            reconciled = reconciled.acknowledgeUnread(id, chatTimestamp(cursor))
                        matches
                    } else {
                        if (inverse.matchesReadCursor(cursor)) {
                            confirm(id, inverse)
                            confirmation.unconfirmedInverse = null
                        }
                        false
                    }
                } == true
            val confirmed =
                confirmation.receiptCoversIntent ||
                    observedUnread ||
                    cursorConfirmed ||
                    (confirmation.intent.action == ChatRowAction.MarkRead &&
                        indicatorReadReceipts[id]?.let {
                            confirmation.intent.covers(it)
                        } == true)
            confirmation.confirmedByReadback = confirmed && !confirmation.receiptCoversIntent
            if (!confirmed) continue
            confirm(id, confirmation.intent)
            readConfirmations.remove(id)
        }
        return ReconciledIndicators(reconciled, settled, confirmedUnread)
    }
}

private fun ChatListUiState.discardReadIntent(
    threadId: String,
    intent: ChatReadIntent,
    previous: ChatReadIntent?,
): ChatListUiState {
    if (readIntents[threadId] !== intent) return this
    return copy(
        readIntents =
            if (previous == null) readIntents - threadId else readIntents + (threadId to previous),
    )
}

private fun ChatListUiState.hasConfirmedUnread(threadId: String): Boolean =
    displayUnreadAt?.containsKey(threadId) == true &&
        isUnread(threadId) &&
        threads.any { it.id == threadId && it.hidden != true && it.muted != true }
