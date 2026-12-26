package ai.okou.android.remotedevices

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class PhoneNotice {
    Expired,
    Background,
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
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) : AutoCloseable {
    internal val state = host.state
    internal val folders
        get() = host.folders

    private val mutableLink = MutableStateFlow<PhoneLink>(PhoneLink.Loading)
    internal val link = mutableLink.asStateFlow()

    // A failed or invalidated read cannot change the last confirmed association.
    internal fun confirmDirectory(devices: List<RemoteDeviceItem>) {
        val previous = link.value
        val confirmed = previous.confirmedBy(devices)
        mutableLink.value = confirmed
        // Retire only the session that used the removed slot. A later start from Removed
        // already has consent for a new slot, even if the directory is still empty.
        if (
            previous is PhoneLink.Linked &&
                confirmed is PhoneLink.Removed &&
                deadline != null &&
                state.value.hostId == previous.id
        ) {
            stop()
        }
    }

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

    // Pausing releases the notification but keeps this session's choice.
    internal var backgroundTipDismissed by mutableStateOf(false)

    private var preparing = false
    private var startup: Job? = null
    private var expiry: Job? = null
    private var notification: PhoneNotification? = null

    internal fun prepare() {
        checkSession()
        if (preparing || (link.value != PhoneLink.Loading && link.value != PhoneLink.ReadFailed))
            return
        notice = null
        preparing = true
        host.launchControl { folders?.refresh() }
        host.launchControl {
            try {
                host.restoreLink()
                mutableLink.value =
                    state.value.hostId?.let { PhoneLink.Linked(it) } ?: PhoneLink.Unlinked
            } catch (_: CorruptAndroidHostIdentityException) {
                mutableLink.value = PhoneLink.Corrupt
            } catch (_: IOException) {
                mutableLink.value = PhoneLink.ReadFailed
                return@launchControl
            } finally {
                preparing = false
            }
            try {
                state.collect { current ->
                    if (current != state.value) return@collect
                    // A stopped or failed session still owns a slot once registration succeeded.
                    val id = current.hostId
                    if (id != null && id != link.value.savedId)
                        mutableLink.value = PhoneLink.Linked(id)
                    if (promoting || expireIfDue()) return@collect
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
        folders?.session?.deadline = time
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
            link.value.canStart &&
                (deadline == null || state.value.status == AndroidNodeHostStatus.Paused)
        ) {
            notice = PhoneNotice.Background
        }
    }

    internal fun start(background: PhoneNotification?) {
        val target = link.value
        if (!target.canStart || promoting || expireIfDue()) return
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
            val visible = background == null || background.promote(this@ThisPhone)
            if (!visible || link.value != target) {
                if (resuming) {
                    promoting = false
                    releaseNotification()
                } else finish()
                if (!visible) notice = PhoneNotice.Background
                return@launchControl
            }
            if (expireIfDue()) return@launchControl
            inBackgroundMode = background != null
            folders?.activate(checkNotNull(deadline))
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
        folders?.deactivate()
        expiry?.cancel()
        deadline = null
        backgroundTipDismissed = false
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
        folders?.deactivate()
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
        val target = link.value
        if (!target.canUnlink && !target.retryUnlink) return
        startup?.cancel()
        finish()
        notice = null
        host.launchControl {
            host.unlink()
            val result = state.value
            when {
                result.error == AndroidNodeHostError.LocalCleanup ->
                    mutableLink.value = PhoneLink.CleanupRequired
                result.status == AndroidNodeHostStatus.Idle ->
                    mutableLink.value = PhoneLink.Unlinked
                else -> {
                    if (target is PhoneLink.Linked) {
                        mutableLink.compareAndSet(target, target.copy(unlinkFailed = true))
                    }
                    return@launchControl
                }
            }
            onRemoved(target.linkedId)
        }
    }

    override fun close() = host.close()
}
