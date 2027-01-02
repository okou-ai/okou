package ai.okou.android.api

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest

/** One serial workspace observer owns the retry wait for its current sync page. */
class DirectorySyncRetry(private val foreground: StateFlow<Boolean> = MutableStateFlow(true)) {
    // Only the refresh collector observes foreground. A second subscription could resume the
    // request before this collector has decided whether the same return needs a new refresh.
    private var waiting: MutableStateFlow<Boolean>? = null

    /** A parked retry covers this return. Its frontier decision cannot cover a later change. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun <T> foregroundRefreshes(takeDecision: suspend () -> T): Flow<Unit> =
        foreground.transformLatest { active ->
            val retry = waiting
            retry?.value = active
            if (!active) return@transformLatest
            if (retry != null) {
                // A slow frontier must not block the next pause or resume.
                val _ = takeDecision()
            } else emit(Unit)
        }

    suspend fun <T : Any> read(canRead: () -> Boolean, request: suspend () -> T): T? {
        var page: T? = null
        val failure =
            retryBoundedReadWithRemaining(
                canRead = canRead,
                awaitRetry = { wait, _ ->
                    val ready = MutableStateFlow(foreground.value)
                    waiting = ready
                    try {
                        delay(wait)
                        ready.first { it && foreground.value }
                    } finally {
                        waiting = null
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
