package ai.okou.android.settings

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.markContentReadStart
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One read at a time on the settings owner's dispatcher. The installed job is its revision. */
internal class SettingsReadController(
    private val scope: CoroutineScope,
    private val canRead: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val onFinish: () -> Unit,
) {
    private var job: Job? = null
    private var pending: (() -> Unit)? = null

    val running: Boolean
        get() = job != null

    /** Re-evaluate the owner's current query once after an in-flight read. */
    fun invalidate(refresh: () -> Unit) {
        if (!canRead()) return
        if (running) pending = refresh else refresh()
    }

    fun cancel() {
        val retiring = job ?: return
        job = null
        pending = null
        onFinish()
        retiring.cancel()
    }

    /** A null result means the owner's access check skipped this request. */
    fun <T : Any> start(
        onStart: () -> Unit,
        read: suspend () -> T?,
        onSuccess: (T) -> Unit,
        onFailure: (denied: Boolean) -> Unit,
        onForbidden: (() -> Unit)? = null,
        onNotFound: (() -> Unit)? = null,
    ) {
        if (running || !canRead()) return
        val next =
            scope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext[Job]
                fun current() = job === owner && canRead()

                try {
                    onStart()
                    val result =
                        try {
                            readWithBoundedRetry(::current, read)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            ensureActive()
                            if (!current()) return@launch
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
                            onSessionFailure(error)
                            // Session handling can synchronously retire this read.
                            if (!current()) return@launch
                            val denied = error.isAccessDeniedFailure()
                            if (denied) pending = null
                            onFailure(denied)
                            return@launch
                        }
                    ensureActive()
                    if (result != null && current()) onSuccess(result)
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

internal fun <T> SettingsRead<T>.startingRead(
    clock: TimeSource,
    stale: Boolean,
    keepFailure: Boolean = false,
): SettingsRead<T> =
    copy(
        unavailable = keepFailure && value != null && unavailable,
        refreshFailure = if (keepFailure) refreshFailure else null,
        refreshing = value != null && stale,
        initialReadStartedAt = if (value == null) markContentReadStart(clock) else null,
    )

internal fun <T> SettingsRead<T>.failedRead(
    denied: Boolean,
    notice: () -> SettingsRefreshFailure? = ::SettingsRefreshFailure,
): SettingsRead<T> =
    if (denied || value == null) SettingsRead(unavailable = true)
    else SettingsRead(value, unavailable = true, readAt = readAt, refreshFailure = notice())
