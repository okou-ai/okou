package ai.okou.android.remotedevices

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.text.format.DateFormat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal fun Context.phoneTime(deadline: Long): String =
    DateFormat.getTimeFormat(this)
        .format(Date(System.currentTimeMillis() + (deadline - SystemClock.elapsedRealtime())))

private const val CHANNEL = "phone-host"
private const val NOTIFICATION = 58321

/**
 * Binding belongs to a single user action. There is no process-global host or saved start intent.
 */
internal class PhoneServiceConnection(context: Context) : PhoneNotification, ServiceConnection {
    private val app = context.applicationContext
    private val intent = Intent(app, PhoneHostService::class.java)
    private val connected = CompletableDeferred<PhoneHostService?>()
    private var service: PhoneHostService? = null
    private var bound = false

    override val visible
        get() = service?.notificationsVisible() == true

    override suspend fun promote(phone: ThisPhone): Boolean {
        return try {
            bound = app.bindService(intent, this, Context.BIND_AUTO_CREATE)
            if (!bound) return false
            val target = withTimeoutOrNull(5000) { connected.await() } ?: return false
            if (!phone.owns(this) || !target.notificationsVisible()) return false
            // The app is still visible. Last-window loss cancels any outstanding bind.
            app.startService(intent) ?: return false
            service = target
            target.attach(this, phone)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        connected.complete((binder as PhoneHostService.LocalBinder).service)
    }

    override fun onServiceDisconnected(name: ComponentName) {
        connected.complete(null)
        service?.lost(this)
    }

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)

    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)

    override fun update(state: AndroidNodeHostState, deadline: Long) {
        service?.show(this, state, deadline)
    }

    override fun close() {
        service?.detach(this)
        service = null
        if (bound) {
            bound = false
            app.unbindService(this)
        }
    }
}

/** Intents can stop the matching session, never create or resume one. */
class PhoneHostService : Service() {
    internal inner class LocalBinder : Binder() {
        val service
            get() = this@PhoneHostService
    }

    private var owner: ThisPhone? = null
    private var connection: PhoneServiceConnection? = null
    private var stopAction: String? = null
    private val alarms by lazy { checkNotNull(getSystemService(AlarmManager::class.java)) }
    private val expiry = AlarmManager.OnAlarmListener { owner?.expireIfDue() }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    private val manager by lazy { checkNotNull(getSystemService(NotificationManager::class.java)) }
    private val notificationChanges =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // Blocking a channel skips deleteIntent. Recheck live settings for stale events.
                owner?.checkSession()
            }
        }

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                getString(R.string.phone_title),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        ContextCompat.registerReceiver(
            this,
            notificationChanges,
            IntentFilter(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                .apply {
                    addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    internal fun notificationsVisible(): Boolean =
        manager.areNotificationsEnabled() &&
            (manager.getNotificationChannel(CHANNEL)?.importance
                ?: NotificationManager.IMPORTANCE_NONE) != NotificationManager.IMPORTANCE_NONE

    internal fun attach(binding: PhoneServiceConnection, phone: ThisPhone) {
        check(owner == null)
        connection = binding
        owner = phone
        stopAction = UUID.randomUUID().toString()
        display(
            AndroidNodeHostState(status = AndroidNodeHostStatus.Starting),
            checkNotNull(phone.deadline),
        )
    }

    internal fun show(
        binding: PhoneServiceConnection,
        state: AndroidNodeHostState,
        deadline: Long,
    ) {
        if (connection !== binding) return
        if (!notificationsVisible()) {
            lost(binding)
            return
        }
        try {
            display(state, deadline)
        } catch (_: SecurityException) {
            lost(binding)
        } catch (_: IllegalStateException) {
            lost(binding)
        }
    }

    private fun display(state: AndroidNodeHostState, deadline: Long) {
        val starting =
            state.status == AndroidNodeHostStatus.Starting ||
                state.status == AndroidNodeHostStatus.Connecting
        val status =
            if (state.status == AndroidNodeHostStatus.Online && state.activeSessions > 0)
                R.string.phone_in_use
            else state.status.phoneLabel()
        val warning =
            getString(if (starting) R.string.phone_dismiss_cancel else R.string.phone_dismiss_stop)
        val stop =
            PendingIntent.getService(
                this,
                0,
                Intent(this, PhoneHostService::class.java).setAction(stopAction),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val notification =
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(UiR.drawable.okou_ic_smartphone)
                .setContentTitle(getString(R.string.phone_title) + " · " + getString(status))
                .setSubText(getString(R.string.phone_until, phoneTime(deadline)))
                .setContentText(warning)
                .setStyle(NotificationCompat.BigTextStyle().bigText(warning))
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setOngoing(true)
                // Android 14+ lets users dismiss even an ongoing foreground notification.
                .setDeleteIntent(stop)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(
                    0,
                    getString(if (starting) UiR.string.settings_cancel else R.string.phone_stop),
                    stop,
                )
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            notification.setContentIntent(
                PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE),
            )
        }
        startForeground(NOTIFICATION, notification.build())
        // Non-waking elapsed alarm complements coroutine delay, which uses uptime during deep
        // sleep.
        alarms.set(AlarmManager.ELAPSED_REALTIME, deadline, CHANNEL, expiry, null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (owner == null) stopSelf(startId)
        else if (stopAction != null && intent?.action == stopAction) owner?.stop()
        return START_NOT_STICKY
    }

    internal fun lost(binding: PhoneServiceConnection) {
        if (connection === binding) owner?.stop(PhoneNotice.Background)
    }

    internal fun detach(binding: PhoneServiceConnection) {
        if (connection !== binding) return
        connection = null
        owner = null
        stopAction = null
        alarms.cancel(expiry)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        unregisterReceiver(notificationChanges)
        connection?.let(::lost)
        super.onDestroy()
    }
}
