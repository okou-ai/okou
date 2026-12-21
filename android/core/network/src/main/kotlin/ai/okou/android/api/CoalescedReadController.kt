package ai.okou.android.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates one read at a time on the owner's dispatcher, coalescing overlapping invalidations,
 * enforcing active-job ownership, and stopping queued reruns on access loss.
 */
class CoalescedReadController(
    private val scope: CoroutineScope,
    private val canRead: () -> Boolean,
    private val onSessionFailure: (Exception, Job?) -> Unit,
    private val onFinish: () -> Unit = {},
) {
    constructor(
        scope: CoroutineScope,
        canRead: () -> Boolean,
        onSessionFailure: (Exception) -> Unit = {},
        onFinish: () -> Unit = {},
    ) : this(scope, canRead, { error, _ -> onSessionFailure(error) }, onFinish)

    private var job: Job? = null
    private var pending: (() -> Unit)? = null

    val running: Boolean
        get() = job != null

    fun isCurrent(callerJob: Job?): Boolean = callerJob != null && job === callerJob

    /** Re-evaluate the owner's current query once after an in-flight read completes. */
    fun invalidate(refresh: () -> Unit) {
        if (!canRead()) return
        if (running) pending = refresh else refresh()
    }

    fun cancel() {
        val retiring = job
        pending = null
        if (retiring == null) return
        job = null
        onFinish()
        retiring.cancel()
    }

    fun cancelUnless(callerJob: Job?) {
        pending = null
        if (job !== callerJob) cancel()
    }

    /** A null result means the owner's access check skipped this request. */
    fun <T : Any> start(
        onStart: () -> Unit = {},
        read: suspend () -> T?,
        onSuccess: (T) -> Unit,
        onFailure: (Exception, denied: Boolean) -> Unit = { _, _ -> },
        onForbidden: (() -> Unit)? = null,
        onNotFound: (() -> Unit)? = null,
        supersede: Boolean = false,
        retryDelay: (Exception, Int) -> Long? = { error, retries ->
            error.boundedApiRetryDelayMillis(retries)
        },
        isAccessDenied: (Exception) -> Boolean = Throwable::isAccessDeniedFailure,
    ) {
        if (!canRead()) return
        if (supersede) {
            val retiring = job
            job = null
            pending = null
            retiring?.cancel()
        } else if (running) {
            return
        }
        val next =
            scope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext[Job]
                fun current() = job === owner && canRead()

                try {
                    if (!current()) return@launch
                    onStart()
                    if (!current()) return@launch
                    var completed: T? = null
                    var settled = false
                    val error =
                        retryBoundedRead(canRead = ::current, retryDelay = retryDelay) {
                            try {
                                completed = read()
                                settled = true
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
                        val handle =
                            when ((error as? ApiFailure.Http)?.status) {
                                403 -> onForbidden
                                404 -> onNotFound
                                else -> null
                            }
                        if (handle != null) {
                            pending = null
                            handle()
                            return@launch
                        }
                        onSessionFailure(error, owner)
                        // Session handling can synchronously retire this read.
                        if (!current()) return@launch
                        val denied = isAccessDenied(error)
                        if (denied || error.isWorkspaceSessionFailure()) pending = null
                        onFailure(error, denied)
                        return@launch
                    }
                    val result = completed
                    if (settled && result != null && current()) onSuccess(result)
                } finally {
                    if (job === owner) {
                        val rerun = pending
                        pending = null
                        job = null
                        onFinish()
                        if (rerun != null && isActive && canRead()) rerun()
                    }
                }
            }
        job = next
        next.start()
    }
}
