package ai.okou.android.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Non-retryable client, auth, or version rejections that never executed on the server. */
fun Exception.definitivelyRejectedWrite(): Boolean =
    this is ApiFailure.Unauthenticated ||
        this is ApiFailure.UpdateRequired ||
        this is ApiFailure.Http &&
            status in 400..499 &&
            status != 408 &&
            status != 409 &&
            status != 429

/** Failures proving the write did not execute, including exhausted retryable rejections. */
fun Exception.writeDidNotExecute(): Boolean =
    canRetryUnexecutedWrite() || definitivelyRejectedWrite()

sealed interface CoalescedWriteAttempt<out T> {
    data class Confirmed<T>(val value: T) : CoalescedWriteAttempt<T>

    data object Superseded : CoalescedWriteAttempt<Nothing>

    data class Rejected(val error: Exception) : CoalescedWriteAttempt<Nothing>

    data class Unresolved(val error: Exception) : CoalescedWriteAttempt<Nothing>
}

/**
 * Runs one coalesced optimistic write under the shared bounded unexecuted-write retry budget.
 * Preempts retry backoff immediately when a newer intent supersedes the attempt, and returns null
 * when the write owner retires.
 */
suspend fun <T> attemptCoalescedWrite(
    canWrite: () -> Boolean,
    isSuperseded: () -> Boolean,
    awaitSuperseded: suspend () -> Unit,
    onError: (Exception) -> Unit = {},
    isDefinitivelyRejected: (Exception) -> Boolean = Exception::definitivelyRejectedWrite,
    send: suspend () -> T,
): CoalescedWriteAttempt<T>? {
    var retries = 0
    while (canWrite()) {
        try {
            val confirmed = send()
            currentCoroutineContext().ensureActive()
            return if (canWrite()) CoalescedWriteAttempt.Confirmed(confirmed) else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!canWrite()) return null
            onError(error)
            currentCoroutineContext().ensureActive()
            if (!canWrite()) return null
            val retryable = error.canRetryUnexecutedWrite()
            if (retryable && isSuperseded()) return CoalescedWriteAttempt.Superseded
            val wait = if (retryable) boundedRetryDelayMillis(retries++, error) else null
            if (wait == null) {
                return if (retryable || isDefinitivelyRejected(error)) {
                    CoalescedWriteAttempt.Rejected(error)
                } else {
                    CoalescedWriteAttempt.Unresolved(error)
                }
            }
            val superseded = withTimeoutOrNull(wait) { awaitSuperseded() }
            currentCoroutineContext().ensureActive()
            if (!canWrite()) return null
            if (superseded != null || isSuperseded()) return CoalescedWriteAttempt.Superseded
        }
    }
    return null
}
