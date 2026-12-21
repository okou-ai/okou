package ai.okou.android.updates

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

class UpdateInstaller(
    private val app: Application,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    // A process can die while staging or waiting for the foreground. Sweep only before this
    // process creates its first session. Android may still be installing a sealed session.
    private val installer by lazy {
        app.packageManager.packageInstaller.apply {
            for (session in mySessions) {
                if (session.appPackageName == app.packageName && !session.isSealed) {
                    abandonSession(session.sessionId)
                }
            }
        }
    }

    internal suspend fun install(
        apk: File,
        awaitForeground: suspend () -> Unit,
        confirm: (Intent) -> Unit,
    ): Int =
        withContext(io) {
            val size = apk.length()
            val params =
                SessionParams(SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setSize(size)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
            val id = installer.createSession(params)
            var finished = false
            try {
                observeResult(id, confirm) { sender ->
                        installer.openSession(id).use { session ->
                            // Allocating the session file can evict the source APK from cache.
                            apk.inputStream().use { input ->
                                session.openWrite("base.apk", 0, size).use { output ->
                                    input.copyTo(output)
                                    session.fsync(output)
                                }
                            }
                            withContext(Dispatchers.Main.immediate) { awaitForeground() }
                            // Android 9 and 10 verify the staged APK during this Binder call.
                            session.commit(sender)
                        }
                    }
                    .also { finished = true }
            } finally {
                if (!finished) installer.abandonSession(id)
            }
        }

    private suspend fun observeResult(
        id: Int,
        confirm: (Intent) -> Unit,
        submit: suspend (IntentSender) -> Unit,
    ): Int {
        // Android fills in the status and may send a confirmation before the terminal result.
        val action = "${app.packageName}.INSTALL_UPDATE.$id"
        val callback =
            PendingIntent.getBroadcast(
                app,
                id,
                Intent(action).setPackage(app.packageName),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE
                else 0,
            )
        val events = Channel<Intent>(Channel.UNLIMITED)
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    events.trySend(intent)
                }
            }
        ContextCompat.registerReceiver(
            app,
            receiver,
            IntentFilter(action),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        try {
            // Release the session handle before waiting for Android or the user.
            submit(callback.intentSender)
            while (true) {
                val event = events.receive()
                val status =
                    event.getIntExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE,
                    )
                if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) return status
                val intent =
                    IntentCompat.getParcelableExtra(event, Intent.EXTRA_INTENT, Intent::class.java)
                        ?: throw IOException("Missing installation confirmation")
                withContext(Dispatchers.Main.immediate) { confirm(intent) }
            }
        } finally {
            app.unregisterReceiver(receiver)
            callback.cancel()
        }
    }
}
