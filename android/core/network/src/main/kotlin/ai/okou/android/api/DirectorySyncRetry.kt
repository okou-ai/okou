package ai.okou.android.api

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transform

/** One serial workspace observer owns the retry wait for its current sync page. */
class DirectorySyncRetry(private val foreground: StateFlow<Boolean> = MutableStateFlow(true)) {
    private var waiting = false

    /** A parked retry covers this return. Its frontier decision cannot cover a later change. */
    fun <T> foregroundRefreshes(takeDecision: suspend () -> T): Flow<Unit> =
        foreground.transform { active ->
            if (!active) return@transform
            if (waiting) {
                val _ = takeDecision()
            } else emit(Unit)
        }

    suspend fun <T : Any> read(canRead: () -> Boolean, request: suspend () -> T): T? {
        var page: T? = null
        val failure =
            retryBoundedReadWithRemaining(
                canRead = canRead,
                awaitRetry = { wait, _ ->
                    waiting = true
                    try {
                        delay(wait)
                        foreground.first { it }
                    } finally {
                        waiting = false
                    }
                },
            ) {
                try {
                    page = request()
                    null
                } catch (error: ApiFailure) {
                    // A write can supersede a dispatched read. Still route its original failure.
                    if (!canRead()) throw error
                    error
                }
            }
        if (failure != null) throw failure
        return page
    }
}

/** Local readers cannot retry the workspace's settled failure. Keep the cause for diagnostics. */
class DirectorySyncFailure(cause: Exception) : Exception("Directory sync failed", cause)

fun Exception.forDirectoryReader(): Exception =
    if (
        isTransientApiFailure() ||
            this is SignedTransferHttpException && isTransientHttpStatus(status)
    )
        DirectorySyncFailure(this)
    else this
