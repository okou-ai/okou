package ai.okou.android.remotedevices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job

/** User choices outlive the stream. Grants, input and samples belong to a single attempt. */
internal class DesktopPreferences(val privacy: PrivacyPreference = PrivacyPreference()) {
    var control = true
    var resolution = CaptureLimit.FullHd
}

/** A confirmed choice survives closing the viewer, within this workspace and computer only. */
internal class PrivacyPreference {
    @Volatile var style = PrivacyStyle.Off
}

internal enum class ComputerSessionOrigin {
    Catalog,
    Detail,
}

internal class ComputerViewerState {
    class Attempt(
        val deviceId: String,
        val mode: ComputerMode,
        val origin: ComputerSessionOrigin,
        val history: TerminalHistory,
        val desktop: DesktopPreferences,
    )

    sealed class Page(val attempt: Attempt)

    class Verifying(attempt: Attempt) : Page(attempt)

    class Active(attempt: Attempt, val host: String, val fullscreen: Boolean = false) :
        Page(attempt)

    class Recovery(
        attempt: Attempt,
        val reason: ViewerFailure,
        val replacedBy: DesktopController? = null,
    ) : Page(attempt)

    private val mutable = MutableStateFlow<Page?>(null)
    private val privacyScreens = mutableMapOf<String, PrivacyPreference>()
    val page = mutable.asStateFlow()
    private var connection: Job? = null

    fun open(
        deviceId: String,
        mode: ComputerMode,
        origin: ComputerSessionOrigin = ComputerSessionOrigin.Detail,
        limit: CaptureLimit? = null,
    ) {
        val previous = page.value?.attempt?.takeIf { it.deviceId == deviceId }
        val history = previous?.history ?: TerminalHistory()
        val desktop =
            previous?.desktop
                ?: DesktopPreferences(privacyScreens.getOrPut(deviceId, ::PrivacyPreference))
        if (limit != null) desktop.resolution = limit
        replace(Verifying(Attempt(deviceId, mode, origin, history, desktop)))
    }

    fun close() = replace(null)

    fun retire(attempt: Attempt) {
        if (page.value?.attempt === attempt) replace(null)
    }

    fun fail(attempt: Attempt, reason: ViewerFailure) {
        val current = page.value ?: return
        if (current.attempt === attempt && current !is Recovery) {
            replace(Recovery(attempt, reason))
        }
    }

    fun owns(attempt: Attempt, host: String? = null): Boolean =
        when (val current = page.value) {
            is Verifying -> current.attempt === attempt
            is Active -> current.attempt === attempt && (host == null || current.host == host)
            is Recovery -> false
            null -> false
        }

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
        var replacedBy: DesktopController? = null
        val failure =
            try {
                run { host ->
                    job.ensureActive()
                    val current = mutable.value
                    if (current !is Verifying || current.attempt !== attempt) {
                        throw CancellationException("Viewer attempt is no longer active")
                    }
                    mutable.value = Active(attempt, host)
                }
                ViewerFailure.Disconnected
            } catch (cancelled: CancellationException) {
                job.ensureActive()
                ViewerFailure.Access
            } catch (error: SessionException) {
                replacedBy = error.replacedBy
                error.failure
            } catch (_: LinkageError) {
                ViewerFailure.Unsupported
            } finally {
                if (connection === job) connection = null
            }
        job.ensureActive()
        val current = mutable.value
        if (current?.attempt === attempt && current !is Recovery) {
            mutable.value = Recovery(attempt, failure, replacedBy)
        }
    }
}
