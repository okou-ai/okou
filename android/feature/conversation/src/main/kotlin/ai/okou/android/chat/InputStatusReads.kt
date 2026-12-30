package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.api.targetUnavailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates per-request input status reads using [CoalescedRead] so resync bursts coalesce within
 * one bounded retry budget, temporary pauses can preserve scheduled waits, recoverable failure
 * publication waits for any queued follow-up read to settle, and recorded transcript receipts
 * cancel active or paused reads immediately.
 */
internal class InputStatusReads<K : Any, T : Any>(
    private val scope: CoroutineScope,
    private val history: StateFlow<ConversationUiState>,
    private val isVisible: (K) -> Boolean,
    private val isEligible: (K) -> Boolean,
    private val read: suspend (K) -> T?,
    private val onSuccess: (K, T) -> Unit,
    private val onFailure: (K, unavailable: Boolean) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val onFinish: (K) -> Unit,
) {
    private val reads = mutableMapOf<K, CoalescedRead<*>>()
    private var receiptWatcher: Job? = null

    fun isRunning(key: K): Boolean = reads[key]?.running == true

    private fun canRead(key: K): Boolean = isVisible(key) && isEligible(key)

    fun refresh(key: K) {
        if (!isEligible(key)) {
            cancel(key)
            return
        }
        if (!isVisible(key) || !scope.isActive) return
        val slot = reads[key]
        if (slot != null) {
            slot.refresh()
        } else {
            replace(key, { read(key) }) { onSuccess(key, it) }
        }
    }

    /** Switch this key to a new read with its own retry budget and the same receipt watcher. */
    fun <R : Any> replace(key: K, read: suspend () -> R?, onSuccess: (R) -> Unit) {
        val slot = createSlot(key, read, onSuccess)
        reads.put(key, slot)?.cancel()
        slot.refresh()
        if (slot.running) {
            ensureReceiptWatcher()
        } else {
            reads.remove(key, slot)
            stopReceiptWatcherIfIdle()
        }
    }

    fun cancel(key: K, keepScheduledRetry: Boolean = false) {
        reads[key]?.cancel(keepScheduledRetry = keepScheduledRetry && isEligible(key))
    }

    fun clear() {
        receiptWatcher?.cancel()
        receiptWatcher = null
        val active = reads.values.toList()
        reads.clear()
        active.forEach { it.cancel() }
    }

    private fun <R : Any> createSlot(
        key: K,
        read: suspend () -> R?,
        onSuccess: (R) -> Unit,
    ): CoalescedRead<R> {
        lateinit var slot: CoalescedRead<R>
        slot =
            CoalescedRead(
                scope = scope,
                canRead = { canRead(key) },
                read = read,
                onSuccess = onSuccess,
                onFailure = { error, denied ->
                    when {
                        error !is ApiFailure -> throw error
                        error.isWorkspaceSessionFailure() -> Unit
                        else -> onFailure(key, denied)
                    }
                },
                onFinish = {
                    if (reads.remove(key, slot)) {
                        onFinish(key)
                        stopReceiptWatcherIfIdle()
                    }
                },
                onSessionFailure = { error -> if (error is ApiFailure) onSessionFailure(error) },
                isAccessDenied = { it is ApiFailure && it.targetUnavailable() },
                rerunPendingOnFailure = ::rerunWhileRetriesRemain,
            )
        return slot
    }

    private fun ensureReceiptWatcher() {
        if (receiptWatcher?.isActive == true || !scope.isActive) return
        val watcher =
            scope.launch(start = CoroutineStart.LAZY) {
                history.collect {
                    for (key in reads.keys.toList()) {
                        if (!isEligible(key)) cancel(key)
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
