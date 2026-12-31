package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.continuousRetryDelayMillis
import ai.okou.android.api.isTransientHttpStatus
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterSeconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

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

/** Bounded retry for dependency reads owned by a workspace or operation scope. */
class ChatDependencyRetry {
    suspend fun <T> read(isCurrent: () -> Boolean, fetch: suspend () -> T): T {
        var failures = 0
        var retryIndex = 0
        while (true) {
            try {
                return fetch()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (!isCurrent() || failures >= ChatDependencyRetryCount) throw error
                val wait = dependencyRetryDelayMillis(error, retryIndex) ?: throw error
                failures++
                retryIndex = nextContinuousRetryIndex(retryIndex, error.retryAfterSeconds())
                delay(wait)
                if (!isCurrent()) throw error
            }
        }
    }
}
