package ai.okou.android.remotedevices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job

/** One visit to a computer. Only the terminal selection survives replacing an attempt. */
internal class ComputerViewerState {
    class Attempt(val mode: ComputerMode, val history: TerminalHistory)

    sealed class Page(val attempt: Attempt)

    class Verifying(attempt: Attempt) : Page(attempt)

    class Active(attempt: Attempt, val host: String, val fullscreen: Boolean = false) :
        Page(attempt)

    class Recovery(attempt: Attempt, val reason: ViewerFailure) : Page(attempt)

    private val mutable = MutableStateFlow<Page?>(null)
    val page = mutable.asStateFlow()
    private var connection: Job? = null

    fun open(mode: ComputerMode) {
        val history = page.value?.attempt?.history ?: TerminalHistory()
        replace(Verifying(Attempt(mode, history)))
    }

    fun close() = replace(null)

    fun back() {
        val live = page.value as? Active
        if (live != null && live.fullscreen) toggleFullscreen() else close()
    }

    fun toggleFullscreen() {
        val live = page.value as? Active ?: return
        if (live.attempt.mode == ComputerMode.Desktop) {
            mutable.value = Active(live.attempt, live.host, !live.fullscreen)
        }
    }

    // Workspace verification can open another activity before the viewer owns a connection.
    fun interrupt() {
        val live = page.value as? Active ?: return
        replace(Recovery(live.attempt, ViewerFailure.Disconnected))
    }

    private fun replace(next: Page?) {
        val old = connection
        connection = null
        mutable.value = next
        old?.cancel()
    }

    suspend fun connect(attempt: Attempt, run: suspend (acquired: (String) -> Unit) -> Unit) {
        val start = page.value as? Verifying ?: return
        if (start.attempt !== attempt) return
        val job = currentCoroutineContext().job
        connection = job
        val failure =
            try {
                run { host ->
                    job.ensureActive()
                    mutable.value = Active(attempt, host)
                }
                ViewerFailure.Disconnected
            } catch (cancelled: CancellationException) {
                job.ensureActive()
                ViewerFailure.Access
            } catch (error: SessionException) {
                error.failure
            } catch (_: LinkageError) {
                ViewerFailure.Unsupported
            } finally {
                if (connection === job) connection = null
            }
        job.ensureActive()
        mutable.value = Recovery(attempt, failure)
    }
}
