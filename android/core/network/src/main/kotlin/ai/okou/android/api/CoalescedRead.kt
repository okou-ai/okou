package ai.okou.android.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Runs one coalesced bounded-retry read at a time on a single-threaded caller scope (for example
 * `Dispatchers.Main` / `Dispatchers.Main.immediate`). Overlapping [refresh] calls queue at most one
 * trailing iteration inside the active coroutine, [join] attaches without queueing, [replace]
 * cancels and restarts without a transient [onFinish] flicker, and [cancel] stops the active burst.
 *
 * Workspace-session failures and access denials clear any queued trailing rerun so authorization
 * loss stops cleanly. Transient failures with a queued trailing rerun suppress [onFailure] until
 * the burst settles.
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
    private val retryDelay: (Exception, Int) -> Long? = { error, retries ->
        error.boundedApiRetryDelayMillis(retries)
    },
) {
    private var job: Job? = null
    private var pending = false

    val running: Boolean
        get() = job != null

    fun refresh() {
        if (!canRead()) return
        if (running) {
            pending = true
            return
        }
        start(supersede = false)
    }

    fun join() {
        if (!canRead() || running) return
        start(supersede = false)
    }

    fun replace() {
        if (!canRead()) return
        start(supersede = true)
    }

    fun cancel() {
        val retiring = job
        pending = false
        if (retiring == null) return
        job = null
        retiring.cancel()
        onFinish()
    }

    private fun start(supersede: Boolean) {
        if (!scope.isActive) {
            cancel()
            return
        }
        pending = false
        val retiring = if (supersede) job else null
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
                            retryBoundedRead(canRead = ::current, retryDelay = retryDelay) {
                                try {
                                    completed = read()
                                    null
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    ensureActive()
                                    failure
                                }
                            }
                        ensureActive()
                        if (!current()) return@launch
                        if (error != null) {
                            val denied = isAccessDenied(error)
                            if (denied || error.isWorkspaceSessionFailure()) {
                                pending = false
                            }
                            if (error.isWorkspaceSessionFailure()) {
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
            job = null
            onFinish()
        }
    }
}
