package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.continuousRetryDelayMillis
import ai.okou.android.api.continuousRetryDelays
import ai.okou.android.api.isTransientHttpStatus
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

const val ChatDependencyRetryCount = 2
const val ChatDependencyRetryDelayMillis = 3_000L

fun chatReadRetryDelayMillis(error: Exception, retries: Int): Long? =
    when (error) {
        is ApiFailure.Network,
        is ApiFailure.IncompatibleResponse -> continuousRetryDelayMillis(retries)
        is ApiFailure.Http ->
            if (retryableChatReadStatus(error.status))
                continuousRetryDelayMillis(retries, error.retryAfterSeconds)
            else null
        // A fresh descriptor can replace a signed URL that expired or was removed.
        is SignedTransferHttpException ->
            if (error.status == 403 || error.status == 404 || retryableChatReadStatus(error.status))
                continuousRetryDelayMillis(retries, error.retryAfterSeconds)
            else null
        else -> null
    }

private fun retryableChatReadStatus(status: Int) = status == 410 || isTransientHttpStatus(status)

fun dependencyRetryDelayMillis(error: Exception, retries: Int): Long? =
    if (error is ApiFailure.IncompatibleResponse) null else chatReadRetryDelayMillis(error, retries)

/** A post-write verification can take over without waiting for an older read's retry timer. */
class ChatDependencyRetry(
    private val previousFailures: Int = 0,
    private val previousRetryIndex: Int = 0,
    private val waitBeforeReadMillis: Long? = null,
) {
    class Superseded : CancellationException("Read superseded by write verification")

    private val superseded = CompletableDeferred<Unit>()

    fun stopRetrying() {
        superseded.complete(Unit)
    }

    suspend fun <T> read(
        isCurrent: () -> Boolean,
        continuous: Boolean = false,
        onRetry: (failures: Int, retryIndex: Int, retryAfterMillis: Long?) -> Unit = { _, _, _ -> },
        fetch: suspend () -> T,
    ): T {
        var failures = previousFailures
        var retryIndex = previousRetryIndex
        if (waitBeforeReadMillis != null) {
            awaitRetry(waitBeforeReadMillis)
            if (!isCurrent()) throw CancellationException("Read no longer current")
        }
        while (true) {
            try {
                return fetch()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (!isCurrent() || !continuous && failures >= ChatDependencyRetryCount) throw error
                val wait = dependencyRetryDelayMillis(error, retryIndex) ?: throw error
                failures = (failures + 1).coerceAtMost(continuousRetryDelays.size)
                val retryAfter = error.retryAfterSeconds()
                retryIndex = nextContinuousRetryIndex(retryIndex, retryAfter)
                onRetry(failures, retryIndex, retryAfterDelayMillis(retryAfter))
                awaitRetry(wait)
                if (!isCurrent()) throw error
            }
        }
    }

    private suspend fun awaitRetry(waitMillis: Long) {
        if (withTimeoutOrNull(waitMillis) { superseded.await() } != null || superseded.isCompleted)
            throw Superseded()
    }
}
