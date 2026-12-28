package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.writeDidNotExecute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Owns read transactions and their receipts. The list model schedules and publishes indicators. */
internal class ChatReadMutationOwner(
    private val service: ChatReadMutationService,
    private val mutable: MutableStateFlow<ChatListUiState>,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val requireCurrent: suspend () -> Unit,
    private val remoteAccessVerified: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val onNotificationsMayBeRead: ((Long) -> Unit)?,
    private val invalidateIndicators: () -> Unit,
    private val restartIndicatorsAfterBulkRead: () -> Unit,
    private val indicatorsReading: () -> Boolean,
    private val readIndicatorsAfterWrite: suspend ((String) -> Boolean) -> Unit,
    private val automaticReadSubmission: (String) -> Job?,
    private val stopAutomaticRead: (String) -> Unit,
    private val readDetail: suspend (String) -> ThreadDetail?,
) {
    private val readWrites = mutableMapOf<String, Job>()
    private val indicatorReadReceipts = mutableMapOf<String, ChatTimestamp>()
    private val readConfirmations = mutableMapOf<String, ReadConfirmation>()

    class ReadConfirmation(
        val intent: ChatReadIntent,
        val receiptCoversIntent: Boolean,
        val projectedIntent: ChatReadIntent? = null,
        val rejected: Boolean = false,
        val alreadySatisfied: Boolean = false,
        var unconfirmedInverse: ChatReadIntent? = null,
    ) {
        var confirmedByReadback = false

        val confirmed: Boolean
            get() = receiptCoversIntent || confirmedByReadback
    }

    fun markAllRead() {
        if (!current() || !remoteAccessVerified()) return
        val state = mutable.value
        if (!state.canMarkAllRead()) return
        mutable.value = state.copy(markingAllRead = true)
        scope.launch {
            try {
                requireCurrent()
                service.markAllRead()
                requireCurrent()
                onNotificationsMayBeRead?.invoke(0L)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrent()
                onFailure(error)
                if (current()) {
                    val latest = mutable.value
                    mutable.value =
                        latest.copy(
                            markAllReadFailures =
                                latest.markAllReadFailures + ChatMarkAllReadFailure(),
                        )
                }
            } finally {
                if (current()) {
                    // The workspace command returns no per-chat receipts, even after a lost
                    // response.
                    restartIndicatorsAfterBulkRead()
                    mutable.value = mutable.value.copy(markingAllRead = false)
                }
            }
        }
    }

    fun dismissMarkAllReadFailure(failure: ChatMarkAllReadFailure) {
        val state = mutable.value
        if (current() && state.markAllReadFailures.any { it === failure })
            mutable.value =
                state.copy(
                    markAllReadFailures = state.markAllReadFailures.filterNot { it === failure },
                )
    }

    fun beginReadBarrier(threadId: String): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { readWrites[threadId] = it }

    fun finishReadBarrier(threadId: String, write: CompletableDeferred<Unit>) {
        readWrites.remove(threadId)
        write.complete(Unit)
    }

    fun precedingWrite(threadId: String): Job? = readWrites[threadId]

    fun undoStillApplicable(undo: ChatRowUndo): Boolean = mutable.value.undoTarget(undo) != null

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
        val acknowledgement =
            if (action == ChatRowAction.MarkUnread) automaticReadSubmission(threadId) else null
        val intent = ChatReadIntent(action, state.displayUnreadAt?.get(threadId), undoRequest)
        val priorProjection = state.readIntents[threadId]
        val write = beginReadBarrier(threadId)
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
        if (action == ChatRowAction.MarkUnread && undoRequest == null) stopAutomaticRead(threadId)
        scope.launch {
            try {
                val confirmation =
                    try {
                        acknowledgement?.join()
                        requireCurrent()
                        if (undoRequest != null) {
                            val latest = mutable.value
                            val earlier =
                                readConfirmations[threadId]?.projectedIntent?.takeIf {
                                    it === priorProjection
                                }
                            val beforeInverse = latest.discardReadIntent(threadId, intent, earlier)
                            if (beforeInverse.undoTarget(undoRequest) == null) {
                                if (beforeInverse !== latest) mutable.value = beforeInverse
                                if (beforeInverse.hasConfirmedUnread(threadId))
                                    dismissRowUndo(undoRequest)
                                else failRowUndo(undoRequest)
                                return@launch
                            }
                            // Undo is conditional on its target still being valid.
                            stopAutomaticRead(threadId)
                        }
                        writeReadIntent(threadId, intent, conversationId, priorProjection)
                    } finally {
                        finishReadBarrier(threadId, write)
                        if (undoRequest == null && current()) releasePending(threadId)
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
                if (undoRequest == null && confirmation.receiptCoversIntent) {
                    if (action == ChatRowAction.MarkUnread) {
                        mutable.value = mutable.value.retireReversedUndo(setOf(threadId))
                    } else if (undo != null && !confirmation.alreadySatisfied) offerUndo(undo)
                }
                readIndicatorsAfterWrite { it == threadId && !confirmation.receiptCoversIntent }
                requireCurrent()
                val unconfirmed =
                    !confirmation.confirmed &&
                        !confirmation.rejected &&
                        readConfirmations[threadId] === confirmation &&
                        mutable.value.readIntents[threadId] === confirmation.intent
                if (unconfirmed) {
                    mutable.value =
                        mutable.value
                            .discardReadIntent(threadId, confirmation.intent, null)
                            .pruneInvalidUndo(threadId)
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

    private fun releasePending(threadId: String) {
        mutable.value = mutable.value.releasePendingRowAction(threadId)
    }

    private suspend fun writeReadIntent(
        threadId: String,
        intent: ChatReadIntent,
        conversationId: String? = null,
        priorProjection: ChatReadIntent? = null,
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
                if (error !is ApiFailure.Http || error.status != 404) onFailure(error)
                requireCurrent()
                val connectionFailed = error is ApiFailure.Network && error.connectionFailed
                if (error.writeDidNotExecute()) {
                    val state = mutable.value
                    val earlier =
                        readConfirmations[threadId]?.projectedIntent?.takeIf {
                            it === priorProjection
                        }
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
        // A write awaiting confirmation can leave an earlier projection visible until readback.
        val projectedIntent = mutable.value.readIntents[threadId]
        val unconfirmedInverse =
            if (!received) readConfirmations[threadId].unconfirmedInverseOf(intent) else null
        return ReadConfirmation(
                intent,
                received,
                projectedIntent,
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
        if (state.undoTarget(undo) == null || !submit(undo)) failRowUndo(undo)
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
                state.undoTarget(candidate) != null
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

    fun beginIndicatorRead(): Map<String, ReadConfirmation> {
        indicatorReadReceipts.clear()
        // Responses can only settle writes that finished before this request.
        return readConfirmations.toMap()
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

    data class ReconciledIndicators(val indicators: Indicators, val settledVisible: Set<String>)

    fun reconcileIndicators(
        eligible: Map<String, ReadConfirmation>,
        result: Indicators,
        checkedCursors: Map<String, ThreadDetail>?,
        state: ChatListUiState,
    ): ReconciledIndicators {
        var reconciled =
            indicatorReadReceipts.entries.fold(result) { status, (id, watermark) ->
                status.acknowledgeUnread(id, watermark)
            }
        val settledVisible = mutableSetOf<String>()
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
                        if (inverse.matchesReadCursor(cursor))
                            confirmation.unconfirmedInverse = null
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
            val projectedIntent = confirmation.projectedIntent
            if (projectedIntent != null && state.readIntents[id] === projectedIntent) {
                settledVisible.add(id)
            }
            readConfirmations.remove(id)
        }
        return ReconciledIndicators(reconciled, settledVisible)
    }
}

private fun ChatListUiState.activeUndo(fromConversation: Boolean): ChatRowUndo? =
    if (fromConversation) conversationUndo else rowUndo

internal fun ChatListUiState.withUndo(
    fromConversation: Boolean,
    undo: ChatRowUndo?,
): ChatListUiState = if (fromConversation) copy(conversationUndo = undo) else copy(rowUndo = undo)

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

private fun ChatListUiState.undoTarget(undo: ChatRowUndo): ConfirmedChat? =
    threads
        .firstOrNull { it.id == undo.threadId && it.hidden != true }
        ?.takeIf { thread ->
            when (undo.action) {
                ChatRowAction.Archive -> thread.archived
                ChatRowAction.Unarchive -> !thread.archived
                ChatRowAction.MarkRead -> !isUnread(thread.id) && thread.muted != true
                else -> error("Chat action cannot be undone")
            }
        }

private fun ChatListUiState.hasConfirmedUnread(threadId: String): Boolean =
    displayUnreadAt?.containsKey(threadId) == true &&
        isUnread(threadId) &&
        threads.any { it.id == threadId && it.hidden != true && it.muted != true }

// After a lost Mark Unread response, the inverse is still projected during verification.
// Keep the original offer disabled until the inverse is confirmed or rolls back.
internal fun ChatListUiState.isUndoBlocked(undo: ChatRowUndo) =
    undo.threadId in pendingRowActions || readIntents[undo.threadId]?.action == undo.inverse

// A read cursor can confirm Mark Unread even when the bounded indicators omit this chat.
internal fun ChatListUiState.retireReversedUndo(confirmedReads: Set<String>) = removeOfferedUndo {
    it.threadId in confirmedReads && readIntents[it.threadId]?.action == it.inverse
}

internal fun ChatListUiState.releasePendingRowAction(threadId: String) =
    copy(pendingRowActions = pendingRowActions - threadId).pruneInvalidUndo(threadId)

internal fun ChatListUiState.pruneInvalidUndo(threadId: String? = null) = removeOfferedUndo {
    (threadId == null || it.threadId == threadId) && !isUndoBlocked(it) && undoTarget(it) == null
}

private fun ChatListUiState.removeOfferedUndo(
    shouldRemove: (ChatRowUndo) -> Boolean,
): ChatListUiState {
    val list = rowUndo?.takeUnless { it.phase == ChatUndoPhase.Offered && shouldRemove(it) }
    val conversation = conversationUndo?.takeUnless {
        it.phase == ChatUndoPhase.Offered && shouldRemove(it)
    }
    return if (list === rowUndo && conversation === conversationUndo) this
    else copy(rowUndo = list, conversationUndo = conversation)
}
