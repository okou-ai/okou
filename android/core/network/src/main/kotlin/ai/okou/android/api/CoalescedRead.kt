package ai.okou.android.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Single-slot coalesced read runner on the owner's dispatcher.
 *
 * Callers express concurrency intent explicitly via [refresh] (coalesce into at most one trailing
 * read), [join] (attach to an active read without queueing), [replace] (cancel and restart without
 * transient [onFinish] flicker), or [cancel].
 *
 * Slot ownership ([running] becoming false) settles before [onSessionFailure], [onFailure], or
 * [onSuccess], so eviction handlers can call [cancel] uniformly across all slots without passing
 * [Job] references across boundaries. [onFinish] runs after those settlement callbacks when no
 * replacement read started, avoiding intermediate [StateFlow] frames with cleared progress before
 * the result or error is published.
 */
class CoalescedRead<T : Any>(
    private val scope: CoroutineScope,
    private val canRead: () -> Boolean,
    private val onStart: () -> Unit = {},
    private val read: suspend () -> T?,
    private val onSuccess: (T) -> Unit,
    private val onFailure: (Exception, denied: Boolean) -> Unit = { _, _ -> },
    private val onSessionFailure: (Exception) -> Unit = {},
    private val onFinish: () -> Unit = {},
    private val retryDelay: (Exception, Int) -> Long? = { error, retries ->
        error.boundedApiRetryDelayMillis(retries)
    },
    private val isAccessDenied: (Exception) -> Boolean = Throwable::isAccessDeniedFailure,
) {
    private var job: Job? = null
    private var pending = false
    private var generation = 0L

    val running: Boolean
        get() = job != null

    /** Start if idle; otherwise coalesce into at most one trailing read after completion. */
    fun refresh() {
        if (!canRead()) return
        if (running) {
            pending = true
            return
        }
        launch(supersede = false)
    }

    /** Start if idle; otherwise join the active read without queueing a trailing read. */
    fun join() {
        if (!canRead() || running) return
        launch(supersede = false)
    }

    /** Cancel any active read and restart immediately without transient [onFinish] flicker. */
    fun replace() {
        if (!canRead()) return
        launch(supersede = true)
    }

    fun cancel() {
        val retiring = job
        pending = false
        if (retiring == null) return
        job = null
        onFinish()
        retiring.cancel()
    }

    private fun launch(supersede: Boolean) {
        if (!scope.isActive) {
            cancel()
            return
        }
        pending = false
        if (supersede) {
            val retiring = job
            job = null
            retiring?.cancel()
        }
        val myGeneration = ++generation
        val next =
            scope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext[Job]
                fun current() = job === owner && canRead()
                var retiredByOwner = false
                var finished = false

                try {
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
                        if (denied || error.isWorkspaceSessionFailure()) pending = false
                        retiredByOwner = true
                        job = null
                        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
                        if (!canRead()) {
                            if (generation == myGeneration) {
                                pending = false
                                finished = true
                                onFinish()
                            }
                            return@launch
                        }
                        onFailure(error, denied)
                        finished = true
                        if (generation == myGeneration) {
                            onFinish()
                            if (generation == myGeneration) {
                                val rerun = pending
                                pending = false
                                if (rerun && isActive && canRead()) {
                                    launch(supersede = false)
                                }
                            }
                        }
                        return@launch
                    }
                    val result = completed
                    retiredByOwner = true
                    job = null
                    if (result != null && canRead()) onSuccess(result)
                    finished = true
                    if (generation == myGeneration) {
                        onFinish()
                        if (generation == myGeneration) {
                            val rerun = pending
                            pending = false
                            if (rerun && isActive && canRead()) {
                                launch(supersede = false)
                            }
                        }
                    }
                } finally {
                    if (job === owner) {
                        pending = false
                        job = null
                        onFinish()
                    } else if (retiredByOwner && !finished && generation == myGeneration) {
                        pending = false
                        onFinish()
                    }
                }
            }
        job = next
        next.start()
    }
}
