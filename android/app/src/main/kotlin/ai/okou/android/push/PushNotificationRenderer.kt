package ai.okou.android.push

import ai.okou.android.MainActivity
import ai.okou.android.R
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object PushNotificationRenderer {
    const val CHANNEL_ID_CHAT_RUNS = "chat_runs"
    const val NOTIFICATION_ID_CHAT_RUN = 1

    const val EXTRA_USER_ID = "ai.okou.android.push.USER_ID"
    const val EXTRA_WORKSPACE_ID = "ai.okou.android.push.WORKSPACE_ID"
    const val EXTRA_THREAD_ID = "ai.okou.android.push.THREAD_ID"
    const val EXTRA_RUN_ID = "ai.okou.android.push.RUN_ID"
    const val EXTRA_STATUS = "ai.okou.android.push.STATUS"
    internal const val EXTRA_SESSION_ID = "ai.okou.android.push.SESSION_ID"
    internal const val EXTRA_INSTANCE_ID = "ai.okou.android.push.INSTANCE_ID"
    const val EXTRA_NOTIFICATION_ID = "ai.okou.android.push.NOTIFICATION_ID"

    fun ensureChatRunsChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel =
            NotificationChannel(
                    CHANNEL_ID_CHAT_RUNS,
                    ContextCompat.getString(context, R.string.push_channel_chat_runs_name),
                    NotificationManager.IMPORTANCE_HIGH,
                )
                .apply {
                    description =
                        ContextCompat.getString(
                            context,
                            R.string.push_channel_chat_runs_description,
                        )
                }
        manager.createNotificationChannel(channel)
    }

    fun canPostNotifications(context: Context): Boolean {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel =
                context
                    .getSystemService(NotificationManager::class.java)
                    ?.getNotificationChannel(CHANNEL_ID_CHAT_RUNS)
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }
        }
        return true
    }

    internal fun render(
        context: Context,
        payload: AndroidPushPayload,
        entry: ActiveChatNotification,
    ): Notification {
        val launchIntent =
            Intent(context, MainActivity::class.java).apply {
                // PendingIntent identity excludes extras. Keep the full notification tag distinct.
                data = Uri.fromParts("okou-notification", entry.tag, null)
                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_USER_ID, payload.userId)
                putExtra(EXTRA_WORKSPACE_ID, payload.workspaceId)
                putExtra(EXTRA_THREAD_ID, payload.threadId)
                putExtra(EXTRA_RUN_ID, payload.runId)
                putExtra(EXTRA_NOTIFICATION_ID, payload.notificationId)
            }
        val contentIntent =
            PendingIntent.getActivity(
                context,
                entry.tag.hashCode(),
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val extras =
            Bundle().apply {
                putString(EXTRA_USER_ID, payload.userId)
                putString(EXTRA_WORKSPACE_ID, payload.workspaceId)
                putString(EXTRA_THREAD_ID, payload.threadId)
                putString(EXTRA_RUN_ID, payload.runId)
                putString(EXTRA_SESSION_ID, entry.sessionId)
                putString(EXTRA_INSTANCE_ID, entry.instanceId)
                putString(EXTRA_STATUS, payload.status.wireValue)
                putString(EXTRA_NOTIFICATION_ID, payload.notificationId)
            }
        return NotificationCompat.Builder(context, CHANNEL_ID_CHAT_RUNS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.okou_notification_accent))
            .setContentTitle(payload.title)
            .setContentText(payload.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(payload.body))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setContentIntent(contentIntent)
            .addExtras(extras)
            .build()
    }
}
