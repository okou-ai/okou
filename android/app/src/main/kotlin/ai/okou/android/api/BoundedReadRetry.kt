package ai.okou.android.api

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal val continuousRetryDelays = listOf(3_000L, 3_000L, 6_000L, 12_000L, 24_000L, 48_000L)

internal fun Throwable.retryAfterSeconds(): Long? =
    when (this) {
        is ApiFailure.Http -> retryAfterSeconds
        is IOException -> retryAfter(httpRejection()?.retryAfter)
        else -> null
    }

internal fun retryAfterDelayMillis(seconds: Long?): Long? =
    seconds?.takeIf { it >= 0L }?.coerceAtMost(Long.MAX_VALUE / 1_000)?.times(1_000)

internal fun continuousRetryDelayMillis(retries: Int, retryAfterSeconds: Long? = null): Long =
    retryAfterDelayMillis(retryAfterSeconds)
        ?: continuousRetryDelays[retries.coerceAtMost(continuousRetryDelays.lastIndex)]

/**
 * The caller handles each attempt and returns an error when the read failed. A null result means
 * the caller finished or abandoned the read. Return the last error when retrying must stop.
 */
internal suspend fun <E : Throwable> retryBoundedRead(
    canRead: () -> Boolean,
    attempt: suspend () -> E?,
): E? =
    retryBoundedRead(
        canRead = canRead,
        retryDelay = { error, retries -> error.boundedApiRetryDelayMillis(retries) },
        attempt = attempt,
    )

internal suspend fun <E : Throwable> retryBoundedRead(
    canRead: () -> Boolean,
    retryDelay: (E, Int) -> Long?,
    attempt: suspend () -> E?,
): E? {
    var retries = 0
    if (!canRead()) return null
    while (true) {
        val error = attempt() ?: return null
        if (error is CancellationException) throw error
        val wait = retryDelay(error, retries) ?: return error
        if (!canRead()) return null
        delay(wait)
        currentCoroutineContext().ensureActive()
        if (!canRead()) return null
        retries++
    }
}

/** Reads a value with the shared retry budget, including a successful nullable value. */
internal suspend fun <T> readWithBoundedRetry(
    canRead: () -> Boolean,
    read: suspend () -> T,
): T {
    var completed: Result<T>? = null
    val failure =
        retryBoundedRead(canRead) {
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

/** Timing after the operation owner has decided that another attempt is eligible. */
internal fun boundedRetryDelayMillis(retries: Int, failure: Throwable? = null): Long? =
    boundedRetryDelayMillis(retries, retryAfterSeconds = failure?.retryAfterSeconds())

internal fun boundedRetryDelayMillis(retries: Int, retryAfterSeconds: Long?): Long? {
    val defaultDelay = finiteReadRetryDelays.getOrNull(retries) ?: return null
    return retryAfterDelayMillis(retryAfterSeconds) ?: defaultDelay
}

/** Timing for transient API failures on reads and writes that are safe to repeat. */
internal fun Throwable.boundedApiRetryDelayMillis(retries: Int): Long? =
    if (isTransientApiFailure()) boundedRetryDelayMillis(retries, this) else null

internal fun Throwable.isTransientApiFailure(): Boolean =
    when (this) {
        is ApiFailure.Network -> true
        is ApiFailure.Http -> isTransientHttpStatus(status)
        else -> false
    }

internal fun IOException.boundedTransportRetryDelayMillis(retries: Int): Long? {
    if (this is ResponseLimitExceeded) return null
    val rejection = httpRejection()
    if (rejection != null && !isTransientHttpStatus(rejection.status)) return null
    return boundedRetryDelayMillis(retries, this)
}

private fun isTransientHttpStatus(status: Int): Boolean =
    status == 408 || status == 429 || status in 500..599

internal fun Throwable.canRetryUnexecutedWrite(): Boolean =
    this is ApiFailure.Network && connectionFailed || this is ApiFailure.Http && status == 429

/** Timing for writes that failed before execution and are safe to repeat. */
internal fun Throwable.boundedUnexecutedWriteRetryDelayMillis(retries: Int): Long? =
    if (canRetryUnexecutedWrite()) boundedRetryDelayMillis(retries, this) else null

/** Tracks the shared bounded retry budget across one or more unexecuted write steps. */
internal class UnexecutedWriteRetryBudget {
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
internal suspend fun <T> retryUnexecutedWrite(
    canWrite: () -> Boolean = { true },
    awaitRetired: (suspend () -> Unit)? = null,
    write: suspend (retrying: Boolean) -> T,
): T = UnexecutedWriteRetryBudget().run(canWrite, awaitRetired, write)
