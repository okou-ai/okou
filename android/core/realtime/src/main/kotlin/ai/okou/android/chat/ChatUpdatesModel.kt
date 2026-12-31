package ai.okou.android.chat

import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterDeadline
import ai.okou.android.api.retryAfterSeconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Workspace subscription lifetime; confirmed resources own their independent trailing reads. */
class ChatUpdatesModel(
    private val service: RealtimeService,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val outputTarget: StateFlow<RunOutputTarget?>,
    private val onOutput: (RunOutputTarget, RunOutputSignal) -> Unit,
    private val onTransport: (RealtimePhase) -> Unit,
    private val foregroundChanged: (Boolean) -> Unit,
    private val clock: TimeSource,
    private val retryDelayMillis: (Exception, Int) -> Long?,
    private val invalidate: (ChatChanges) -> Unit,
) : RealtimeForegroundController, AutoCloseable {
    private val mutable = MutableStateFlow(RealtimePhase.Stopped)
    val phase = mutable.asStateFlow()
    private var foreground = false
    private var closed = false
    private var generation = 0L
    private var observation: Job? = null
    private var serverRetryAt: TimeMark? = null
    private val connection = Mutex()

    override fun foreground(value: Boolean) {
        if (closed || foreground == value) return
        foreground = value
        foregroundChanged(value)
        if (value) startObservation()
        else {
            generation++
            observation?.cancel()
            publishPhase(RealtimePhase.Stopped)
        }
    }

    private fun startObservation() {
        if (!authorized()) return
        val ticket = ++generation
        publishPhase(RealtimePhase.Connecting)
        invalidate(ChatChanges(resync = true))
        observation = scope.launch {
            connection.withLock { observeWhileCurrent(ticket) }
        }
    }

    private suspend fun observeWhileCurrent(ticket: Long) {
        var retryIndex = 0
        while (current(ticket)) {
            // Backgrounding cancels the wait, but the next foreground job inherits the deadline.
            serverRetryAt?.let {
                delay(-it.elapsedNow())
                if (!current(ticket)) return
                serverRetryAt = null
            }
            try {
                service.observeRealtime(
                    outputTarget,
                    { target, signal -> if (current(ticket)) onOutput(target, signal) },
                ) { next ->
                    if (!current(ticket)) return@observeRealtime
                    if (next.phase == RealtimePhase.Connected) retryIndex = 0
                    publishPhase(next.phase)
                    next.failure?.takeIf(Throwable::isWorkspaceSessionFailure)?.let(onFailure)
                    if (current(ticket) && next.changes != ChatChanges()) invalidate(next.changes)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Cleanup can outlast a foreground transition. Pass the deadline to the next
                // job under the connection lock even when this job can no longer publish.
                val retryDelay = retryDelayMillis(error, retryIndex)
                val retryAfter = retryDelay?.let { error.retryAfterSeconds() }
                serverRetryAt = clock.retryAfterDeadline(retryAfter)
                if (!current(ticket)) return
                publishPhase(RealtimePhase.Unavailable)
                if (error.isWorkspaceSessionFailure()) onFailure(error)
                if (retryDelay == null) return
                if (serverRetryAt == null) delay(retryDelay)
                retryIndex = nextContinuousRetryIndex(retryIndex, retryAfter)
            }
        }
    }

    private fun publishPhase(phase: RealtimePhase) {
        mutable.value = phase
        onTransport(phase)
    }

    private fun current(ticket: Long) =
        !closed && foreground && authorized() && generation == ticket

    override fun close() {
        closed = true
        generation++
        observation?.cancel()
        foregroundChanged(false)
        mutable.value = RealtimePhase.Stopped
    }
}
