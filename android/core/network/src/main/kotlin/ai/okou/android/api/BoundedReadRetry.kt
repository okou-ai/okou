package ai.okou.android.api

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

val continuousRetryDelays = listOf(3_000L, 3_000L, 6_000L, 12_000L, 24_000L, 48_000L)

fun Throwable.isUnauthenticatedFailure(): Boolean =
    this is ApiFailure.Unauthenticated || this is ApiFailure.Http && status == 401

fun Throwable.isAccessDeniedFailure(): Boolean =
    isUnauthenticatedFailure() || this is ApiFailure.Http && status == 403

fun Throwable.isWorkspaceSessionFailure(): Boolean =
    isUnauthenticatedFailure() || this is ApiFailure.UpdateRequired

fun Throwable.isAuthorizationLostFailure(): Boolean =
    isWorkspaceSessionFailure() || isAccessDeniedFailure()

fun Throwable.isAuthorizationLostOrNotFound(): Boolean =
    isAuthorizationLostFailure() || this is ApiFailure.Http && status == 404

fun ApiFailure.targetUnavailable(): Boolean =
    this is ApiFailure.Http && status in setOf(403, 404, 410)

fun Throwable.retryAfterSeconds(): Long? =
    when (this) {
        is ApiFailure.Http -> retryAfterSeconds
        is SignedTransferHttpException -> retryAfterSeconds
        is IOException -> retryAfter(httpRejection()?.retryAfter)
        else -> null
    }

fun retryAfterDelayMillis(seconds: Long?): Long? =
    seconds?.takeIf { it >= 0L }?.coerceAtMost(Long.MAX_VALUE / 1_000)?.times(1_000)

fun TimeSource.retryAfterDeadline(seconds: Long?): TimeMark? =
    retryAfterDelayMillis(seconds)?.let { markNow() + it.milliseconds }

fun continuousRetryDelayMillis(index: Int, retryAfterSeconds: Long? = null): Long =
    retryAfterDelayMillis(retryAfterSeconds)
        ?: continuousRetryDelays[index.coerceAtMost(continuousRetryDelays.lastIndex)]

fun nextContinuousRetryIndex(index: Int, retryAfterSeconds: Long?): Int =
    if (retryAfterSeconds != null && retryAfterSeconds >= 0L) index
    else (index + 1).coerceAtMost(continuousRetryDelays.lastIndex)

/** Await a scheduled retry delay that a manual user action can advance immediately. */
class InterruptibleRetryWait {
    private val pending = AtomicReference<CompletableDeferred<Unit>?>(null)

    fun advance(): Boolean = pending.get()?.complete(Unit) == true

    suspend fun await(waitMillis: Long, onWaiting: () -> Unit = {}) {
        val signal = CompletableDeferred<Unit>()
        pending.set(signal)
        try {
            onWaiting()
            withTimeoutOrNull(waitMillis) { signal.await() }
        } finally {
            pending.compareAndSet(signal, null)
        }
    }

    internal enum class WaitOutcome {
        TimedOut,
        Advanced,
        Backgrounded,
    }

    internal suspend fun awaitForeground(wait: Duration, foreground: Flow<Boolean>): WaitOutcome {
        if (!wait.isPositive()) {
            return if (foreground.first()) WaitOutcome.TimedOut else WaitOutcome.Backgrounded
        }
        val signal = CompletableDeferred<Unit>()
        pending.set(signal)
        return try {
            val backgrounded = AtomicBoolean(false)
            val completed =
                withTimeoutOrNull(wait) {
                    coroutineScope {
                        val backgroundWatcher =
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                foreground.first { !it }
                                backgrounded.set(true)
                                signal.complete(Unit)
                            }
                        signal.await()
                        backgroundWatcher.cancel()
                    }
                    true
                }
            when {
                backgrounded.get() -> WaitOutcome.Backgrounded
                completed == true -> WaitOutcome.Advanced
                else -> WaitOutcome.TimedOut
            }
        } finally {
            pending.compareAndSet(signal, null)
        }
    }
}

/**
 * The caller handles each attempt and returns an error when the read failed. A null result means
 * the caller finished or abandoned the read. Return the last error when retrying must stop.
 */
suspend fun <E : Throwable> retryBoundedRead(
    canRead: () -> Boolean,
    attempt: suspend () -> E?,
): E? =
    retryBoundedRead(
        canRead = canRead,
        retryDelay = { error, retries -> error.boundedApiRetryDelayMillis(retries) },
        attempt = attempt,
    )

suspend fun <E : Throwable> retryBoundedRead(
    canRead: () -> Boolean,
    retryDelay: (E, Int) -> Long?,
    awaitRetry: suspend (Long, E) -> Unit = { wait, _ -> delay(wait) },
    attempt: suspend () -> E?,
): E? =
    retryBoundedReadWithRemaining(
        canRead = canRead,
        retryDelay = retryDelay,
        awaitRetry = awaitRetry,
    ) { _ ->
        attempt()
    }

suspend fun <E : Throwable> retryBoundedReadWithRemaining(
    canRead: () -> Boolean,
    retryDelay: (E, Int) -> Long? = { error, retries -> error.boundedApiRetryDelayMillis(retries) },
    awaitRetry: suspend (Long, E) -> Unit = { wait, _ -> delay(wait) },
    attempt: suspend (remainingRetries: Int) -> E?,
): E? {
    var retries = 0
    if (!canRead()) return null
    while (true) {
        val remaining = (finiteReadRetryDelays.size - retries).coerceAtLeast(0)
        val error = attempt(remaining) ?: return null
        if (error is CancellationException) throw error
        val wait = retryDelay(error, retries) ?: return error
        if (!canRead()) return null
        awaitRetry(wait, error)
        currentCoroutineContext().ensureActive()
        if (!canRead()) return null
        retries++
    }
}

/** Reads a value with the shared retry budget, including a successful nullable value. */
suspend fun <T> readWithBoundedRetry(
    canRead: () -> Boolean,
    awaitRetry: suspend (Long, ApiFailure) -> Unit = { wait, _ -> delay(wait) },
    read: suspend () -> T,
): T {
    var completed: Result<T>? = null
    val failure =
        retryBoundedReadWithRemaining(canRead, awaitRetry = awaitRetry) {
            try {
                completed = Result.success(read())
                null
            } catch (error: ApiFailure) {
                error
            }
        }
    if (failure != null) throw failure
    return (completed ?: throw CancellationException("Read owner retired")).getOrThrow()
}

/**
 * Retries transient failures using the shared 3..48s foreground backoff while respecting
 * `Retry-After` without advancing exponential backoff or running retries in the background.
 */
suspend fun <T> retryContinuousForegroundRead(
    canRead: () -> Boolean,
    foreground: Flow<Boolean>,
    clock: TimeSource,
    onFailure: (Exception, retryable: Boolean) -> Boolean,
    retryWait: InterruptibleRetryWait? = null,
    read: suspend () -> T,
): T? {
    var backoffIndex = 0
    while (canRead()) {
        currentCoroutineContext().ensureActive()
        try {
            return read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!canRead()) return null
            val retryable = error.isTransientApiFailure()
            if (!onFailure(error, retryable) || !retryable) return null
            val retryAt = clock.retryAfterDeadline(error.retryAfterSeconds())
            backoffIndex =
                awaitContinuousForegroundRetry(backoffIndex, retryAt, foreground, retryWait)
            if (!canRead()) return null
        }
    }
    return null
}

/**
 * Waits for an eligible retry and returns its next backoff index. Backgrounding resets ordinary
 * backoff on return, but never shortens a server delay. The caller rechecks access before retrying.
 */
suspend fun awaitContinuousForegroundRetry(
    backoffIndex: Int,
    retryAt: TimeMark?,
    foreground: Flow<Boolean>,
    retryWait: InterruptibleRetryWait? = null,
): Int {
    var nextIndex =
        if (retryAt == null) nextContinuousRetryIndex(backoffIndex, null) else backoffIndex
    do {
        // Android handler timers stop during deep sleep. Recompute the remaining server delay
        // from elapsed time on every return to the foreground.
        val wait =
            retryAt?.let { -it.elapsedNow() }
                ?: continuousRetryDelayMillis(backoffIndex).milliseconds
        val paused =
            if (retryWait != null && retryAt == null) {
                when (retryWait.awaitForeground(wait, foreground)) {
                    InterruptibleRetryWait.WaitOutcome.Backgrounded -> true
                    InterruptibleRetryWait.WaitOutcome.Advanced -> {
                        nextIndex = 0
                        false
                    }
                    InterruptibleRetryWait.WaitOutcome.TimedOut -> false
                }
            } else {
                withTimeoutOrNull(wait) { foreground.first { !it } } != null
            }
        if (!paused && foreground.first()) break
        nextIndex = 0
        foreground.first { it }
    } while (retryAt != null)
    currentCoroutineContext().ensureActive()
    return nextIndex
}

/** Timing after the operation owner has decided that another attempt is eligible. */
fun boundedRetryDelayMillis(retries: Int, failure: Throwable? = null): Long? =
    boundedRetryDelayMillis(retries, retryAfterSeconds = failure?.retryAfterSeconds())

fun boundedRetryDelayMillis(retries: Int, retryAfterSeconds: Long?): Long? {
    val defaultDelay = finiteReadRetryDelays.getOrNull(retries) ?: return null
    return retryAfterDelayMillis(retryAfterSeconds) ?: defaultDelay
}

/** Timing for transient API failures on reads and writes that are safe to repeat. */
fun Throwable.boundedApiRetryDelayMillis(retries: Int): Long? =
    if (isTransientApiFailure()) boundedRetryDelayMillis(retries, this) else null

fun Throwable.isTransientApiFailure(): Boolean =
    when (this) {
        is ApiFailure.Network -> true
        is ApiFailure.Http -> isTransientHttpStatus(status)
        else -> false
    }

fun IOException.boundedTransportRetryDelayMillis(retries: Int): Long? {
    if (this is ResponseLimitExceeded) return null
    val status = (this as? SignedTransferHttpException)?.status ?: httpRejection()?.status
    if (status != null && !isTransientHttpStatus(status)) return null
    return boundedRetryDelayMillis(retries, this)
}

fun isTransientHttpStatus(status: Int): Boolean =
    status == 408 || status == 429 || status in 500..599

fun Throwable.canRetryUnexecutedWrite(): Boolean =
    this is ApiFailure.Network && connectionFailed || this is ApiFailure.Http && status == 429

/** Timing for writes that failed before execution and are safe to repeat. */
fun Throwable.boundedUnexecutedWriteRetryDelayMillis(retries: Int): Long? =
    if (canRetryUnexecutedWrite()) boundedRetryDelayMillis(retries, this) else null

/** Tracks the shared bounded retry budget across one or more unexecuted write steps. */
class UnexecutedWriteRetryBudget {
    private var retries = 0

    suspend fun <T> run(
        canWrite: () -> Boolean = { true },
        awaitRetired: (suspend () -> Unit)? = null,
        write: suspend (retrying: Boolean) -> T,
    ): T {
        var retrying = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!canWrite()) throw CancellationException("Write owner retired")
            try {
                return write(retrying)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (!canWrite()) throw CancellationException("Write owner retired")
                val wait = error.boundedUnexecutedWriteRetryDelayMillis(retries++) ?: throw error
                val retired =
                    if (awaitRetired == null) {
                        delay(wait)
                        null
                    } else {
                        withTimeoutOrNull(wait) { awaitRetired() }
                    }
                currentCoroutineContext().ensureActive()
                if (retired != null || !canWrite())
                    throw CancellationException("Write owner retired")
                retrying = true
            }
        }
    }
}

/** Repeats a write under the shared bounded budget only when failure proves non-execution. */
suspend fun <T> retryUnexecutedWrite(
    canWrite: () -> Boolean = { true },
    awaitRetired: (suspend () -> Unit)? = null,
    write: suspend (retrying: Boolean) -> T,
): T = UnexecutedWriteRetryBudget().run(canWrite, awaitRetired, write)
