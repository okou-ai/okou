package ai.okou.android.remotedevices

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

internal enum class PhoneNotice {
    Storage,
    Corrupt,
    Expired,
    Background,
    Unlink,
    LeftApp,
}

internal interface PhoneNotification : AutoCloseable {
    val visible: Boolean

    suspend fun promote(phone: ThisPhone): Boolean

    fun update(state: AndroidNodeHostState, deadline: Long)
}

/** One session per signed-in workspace. Views and the notification only send user actions. */
class ThisPhone(
    private val host: AndroidNodeHostController,
    internal val activationEnabled: Boolean,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) : AutoCloseable {
    internal val state = host.state
    internal val hasSavedLink: Boolean
        get() = state.value.hostId != null

    internal val available: Boolean
        get() =
            (prepared && (activationEnabled || hasSavedLink)) ||
                state.value.error == AndroidNodeHostError.LocalCleanup ||
                notice == PhoneNotice.Storage ||
                notice == PhoneNotice.Corrupt

    internal val unlinkFailed: Boolean
        get() =
            notice == PhoneNotice.Unlink || state.value.error == AndroidNodeHostError.LocalCleanup

    internal var prepared by mutableStateOf(false)
        private set

    internal var minutes by mutableStateOf(60)
        private set

    internal var deadline by mutableStateOf<Long?>(null)
        private set

    internal var notice by mutableStateOf<PhoneNotice?>(null)
        private set

    internal var promoting by mutableStateOf(false)
        private set

    internal var inBackgroundMode by mutableStateOf(false)
        private set

    private var preparing = false
    private var startup: Job? = null
    private var expiry: Job? = null
    private var notification: PhoneNotification? = null

    internal fun prepare() {
        checkSession()
        if (prepared || preparing) return
        notice = null
        preparing = true
        host.launchControl {
            try {
                host.restoreLink()
            } catch (_: CorruptAndroidHostIdentityException) {
                notice = PhoneNotice.Corrupt
            } catch (_: IOException) {
                notice = PhoneNotice.Storage
                return@launchControl
            } finally {
                preparing = false
            }
            prepared = true
            try {
                state.collect { current ->
                    if (promoting || current != state.value || expireIfDue()) return@collect
                    if (current.status == AndroidNodeHostStatus.Error) finish()
                    deadline?.let { notification?.update(current, it) }
                }
            } finally {
                finish()
            }
        }
    }

    internal fun chooseDuration(duration: Int) {
        if (duration !in listOf(30, 60, 240)) return
        if (deadline == null) minutes = duration
        else if (!expireIfDue()) {
            schedule(duration)
            notification?.update(state.value, checkNotNull(deadline))
        }
    }

    private fun schedule(duration: Int) {
        val time = elapsed() + duration * 60_000L
        deadline = time
        expiry?.cancel()
        expiry = host.launchControl {
            delay(time - elapsed())
            expireIfDue()
        }
    }

    internal fun expireIfDue(): Boolean {
        val time = deadline ?: return false
        if (elapsed() < time) return false
        stop(PhoneNotice.Expired)
        return true
    }

    internal fun checkSession() {
        if (!expireIfDue() && inBackgroundMode && notification?.visible != true) {
            stop(PhoneNotice.Background)
        }
    }

    internal fun notificationDenied() {
        if (
            activationEnabled &&
                (deadline == null || state.value.status == AndroidNodeHostStatus.Paused)
        ) {
            notice = PhoneNotice.Background
        }
    }

    internal fun start(background: PhoneNotification?) {
        if (!activationEnabled || !prepared || promoting || expireIfDue()) return
        if (unlinkFailed || notice == PhoneNotice.Corrupt) return
        if (
            state.value.status !in
                listOf(
                    AndroidNodeHostStatus.Idle,
                    AndroidNodeHostStatus.Error,
                    AndroidNodeHostStatus.Paused,
                )
        )
            return
        notice = null
        val resuming = deadline != null
        if (!resuming) schedule(minutes)
        promoting = true
        notification = background
        startup = host.launchControl {
            if (background != null && !background.promote(this@ThisPhone)) {
                if (resuming) {
                    promoting = false
                    releaseNotification()
                } else finish()
                notice = PhoneNotice.Background
                return@launchControl
            }
            if (expireIfDue()) return@launchControl
            inBackgroundMode = background != null
            host.start()
            promoting = false
            if (state.value.status == AndroidNodeHostStatus.Error) finish()
        }
    }

    internal fun owns(connection: PhoneNotification): Boolean = notification === connection

    private fun releaseNotification() {
        val old = notification
        notification = null
        inBackgroundMode = false
        old?.close()
    }

    private fun finish() {
        expiry?.cancel()
        deadline = null
        promoting = false
        releaseNotification()
    }

    internal fun stop(reason: PhoneNotice? = null) {
        startup?.cancel()
        finish()
        notice = reason
        host.launchControl { host.stop() }
    }

    internal fun pause() {
        if (promoting || expireIfDue()) return
        releaseNotification()
        host.launchControl { host.pause() }
    }

    fun onBackgrounded() {
        if (inBackgroundMode) {
            checkSession()
        } else if (
            promoting ||
                (deadline != null &&
                    state.value.status != AndroidNodeHostStatus.Paused &&
                    state.value.status != AndroidNodeHostStatus.Stopping)
        ) {
            stop(PhoneNotice.LeftApp)
        }
    }

    internal fun unlink(onRemoved: (String?) -> Unit) {
        if (state.value.status == AndroidNodeHostStatus.Stopping) return
        val id = state.value.hostId
        startup?.cancel()
        finish()
        notice = null
        host.launchControl {
            host.unlink()
            val result = state.value
            if (
                result.status == AndroidNodeHostStatus.Idle ||
                    result.error == AndroidNodeHostError.LocalCleanup
            ) {
                onRemoved(id)
            } else notice = PhoneNotice.Unlink
        }
    }

    override fun close() = host.close()
}
