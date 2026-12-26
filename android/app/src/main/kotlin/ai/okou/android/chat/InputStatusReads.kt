package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.targetUnavailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates per-request input status reads using [CoalescedRead] so resync bursts coalesce across
 * retry delays, recoverable failure publication waits for any queued follow-up read to settle, and
 * recorded transcript receipts cancel active reads immediately.
 */
internal class InputStatusReads<K : Any>(
    private val scope: CoroutineScope,
    private val history: StateFlow<ConversationUiState>,
    private val canRead: (K) -> Boolean,
    private val read: suspend (K) -> ConversationInputObservation,
    private val onSuccess: (K, ConversationInputObservation) -> Unit,
    private val onFailure: (K, unavailable: Boolean) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val onFinish: (K) -> Unit,
) {
    private val reads = mutableMapOf<K, CoalescedRead<ConversationInputObservation>>()
    private var receiptWatcher: Job? = null

    fun isRunning(key: K): Boolean = reads[key]?.running == true

    fun refresh(key: K) {
        if (!canRead(key) || !scope.isActive) return
        val slot = reads.getOrPut(key) { createSlot(key) }
        slot.refresh()
        if (slot.running) {
            ensureReceiptWatcher()
        } else {
            if (reads[key] === slot) reads.remove(key)
            stopReceiptWatcherIfIdle()
        }
    }

    fun cancel(key: K) {
        val slot = reads.remove(key) ?: return
        slot.cancel()
        stopReceiptWatcherIfIdle()
    }

    fun clear() {
        receiptWatcher?.cancel()
        receiptWatcher = null
        val active = reads.values.toList()
        reads.clear()
        active.forEach { it.cancel() }
    }

    private fun createSlot(key: K): CoalescedRead<ConversationInputObservation> {
        lateinit var slot: CoalescedRead<ConversationInputObservation>
        slot =
            CoalescedRead(
                scope = scope,
                canRead = { canRead(key) },
                read = { read(key) },
                onSuccess = { observed -> onSuccess(key, observed) },
                onFailure = { error, denied ->
                    when {
                        error !is ApiFailure -> throw error
                        error.isWorkspaceSessionFailure() -> Unit
                        else -> onFailure(key, denied)
                    }
                },
                onFinish = {
                    if (reads[key] === slot) reads.remove(key)
                    onFinish(key)
                    stopReceiptWatcherIfIdle()
                },
                onSessionFailure = { error -> if (error is ApiFailure) onSessionFailure(error) },
                isAccessDenied = { it is ApiFailure && it.targetUnavailable() },
            )
        return slot
    }

    private fun ensureReceiptWatcher() {
        if (receiptWatcher?.isActive == true || !scope.isActive) return
        val watcher =
            scope.launch(start = CoroutineStart.LAZY) {
                history.collect {
                    for (key in reads.keys.toList()) {
                        if (!canRead(key)) cancel(key)
                    }
                }
            }
        receiptWatcher = watcher
        watcher.start()
    }

    private fun stopReceiptWatcherIfIdle() {
        if (reads.isEmpty()) {
            receiptWatcher?.cancel()
            receiptWatcher = null
        }
    }
}
