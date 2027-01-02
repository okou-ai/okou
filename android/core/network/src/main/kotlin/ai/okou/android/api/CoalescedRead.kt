package ai.okou.android.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** A queued sync can follow an early failure without restarting an exhausted read. */
fun rerunWhileRetriesRemain(remainingRetries: Int): Boolean = remainingRetries > 0

/**
 * Runs one coalesced bounded-retry read at a time on a single-threaded caller scope (for example
 * `Dispatchers.Main` / `Dispatchers.Main.immediate`). Overlapping [refresh] calls queue at most one
 * trailing iteration inside the active coroutine, [join] attaches without queueing, [replace]
 * cancels and restarts without a transient [onFinish] flicker, and [cancel] stops the active burst.
 *
 * Workspace-session failures and access denials clear any queued trailing rerun so authorization
 * loss stops cleanly. By default, a queued refresh can follow a success or an early failure, but
 * the final failure settles the read. Override [rerunPendingOnFailure] only for distinct demand or
 * a stricter failure policy.
 */
class CoalescedRead<T : Any>(
    private val scope: CoroutineScope,
    private val canRead: () -> Boolean,
    private val read: suspend () -> T?,
    private val onSuccess: (T) -> Unit,
    private val onFailure: (Exception, denied: Boolean) -> Unit,
    private val onStart: () -> Unit = {},
    private val onFinish: () -> Unit = {},
    private val onSessionFailure: (Exception) -> Unit = {},
    private val isAccessDenied: (Exception) -> Boolean = Throwable::isAccessDeniedFailure,
    private val rerunPendingOnFailure: (remainingRetries: Int) -> Boolean =
        ::rerunWhileRetriesRemain,
    private val retryDelay: (Exception, Int) -> Long? = { error, retries ->
        error.boundedApiRetryDelayMillis(retries)
    },
) {
    private var job: Job? = null
    private var retryWait: Job? = null
    private var retryPause: CompletableDeferred<Unit>? = null

    /**
     * A refresh received since the last dispatch, available for transfer before a write cancels it.
     */
    var pending = false
        private set

    val running: Boolean
        get() = job != null

    fun refresh() {
        if (!canRead()) return
        if (running) {
            pending = true
            resumeRetry()
        } else start()
    }

    fun join() {
        if (!canRead()) return
        if (running) resumeRetry() else start()
    }

    /** Wait for outstanding reads, including coalesced updates, without starting a new request. */
    suspend fun awaitIdle() {
        while (running) job?.join()
    }

    /**
     * Consume queued demand when dispatch was delayed (e.g. waiting for a permit), or transfer it
     * to an operation that is about to cancel this read.
     */
    fun takePending(): Boolean = pending.also { pending = false }

    /** For the same resource, a scheduled retry can serve the new request at its original time. */
    fun replace(keepScheduledRetry: Boolean = false) {
        if (!canRead()) {
            cancel()
            return
        }
        if (keepScheduledRetry && job != null && retryWait === job) return resumeRetry()
        start()
    }

    /**
     * Cancel dispatched work, but hold a scheduled retry even if its delay expires while paused.
     * The next eligible [join], [refresh] or same-resource replacement resumes it. The owner must
     * [cancel] on exit to retire a held retry.
     */
    fun pause() {
        if (job == null || retryWait !== job) return cancel()
        if (retryPause == null) retryPause = CompletableDeferred()
    }

    private fun resumeRetry() {
        val pause = retryPause ?: return
        retryPause = null
        pause.complete(Unit)
    }

    /** A temporary pause can keep the existing delay. Eligibility is checked again when it ends. */
    fun cancel(keepScheduledRetry: Boolean = false) {
        val retiring = job
        pending = false
        if (retiring == null) return
        if (keepScheduledRetry && retryWait === retiring) return
        retiring.cancel()
        finish(retiring)
    }

    private fun start() {
        if (!scope.isActive) {
            cancel()
            return
        }
        pending = false
        val retiring = job
        val next =
            scope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext.job
                fun current(): Boolean = isActive && job === owner && canRead()
                try {
                    do {
                        pending = false
                        if (!current()) return@launch
                        onStart()
                        if (!current()) return@launch
                        var completed: T? = null
                        val error =
                            retryBoundedReadWithRemaining(
                                canRead = ::current,
                                retryDelay = retryDelay,
                                awaitRetry = { wait, _ ->
                                    retryWait = owner
                                    try {
                                        delay(wait)
                                        // A second pause can precede dispatch of the resumed job.
                                        while (true) {
                                            val pause = retryPause ?: break
                                            pause.await()
                                        }
                                    } finally {
                                        if (retryWait === owner) retryWait = null
                                    }
                                },
                            ) { remaining ->
                                pending = false
                                try {
                                    completed = read()
                                    null
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    ensureActive()
                                    if (pending && !rerunPendingOnFailure(remaining)) {
                                        pending = false
                                    }
                                    failure
                                }
                            }
                        ensureActive()
                        if (!current()) return@launch
                        if (error != null) {
                            val denied = isAccessDenied(error)
                            val sessionFailure = error.isWorkspaceSessionFailure()
                            if (denied || sessionFailure) {
                                pending = false
                            }
                            if (sessionFailure) {
                                onSessionFailure(error)
                                if (!current()) return@launch
                            }
                            if (!pending) {
                                onFailure(error, denied)
                            }
                        } else {
                            val result = completed
                            if (result != null) {
                                onSuccess(result)
                            }
                        }
                    } while (pending && current())
                } finally {
                    finish(owner)
                }
            }
        retryPause = null
        job = next
        next.invokeOnCompletion { finish(next) }
        retiring?.cancel()
        if (job === next) {
            next.start()
        }
    }

    private fun finish(owner: Job) {
        if (job === owner) {
            pending = false
            retryPause = null
            job = null
            onFinish()
        }
    }
}
