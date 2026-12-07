package ai.okou.android.push

import ai.okou.android.MainActivity
import ai.okou.android.R
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.LocaleManagerCompat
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
    const val EXTRA_NOTIFICATION_ID = "ai.okou.android.push.NOTIFICATION_ID"

    fun ensureChatRunsChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val localized = localizedContext(context)
        val channel =
            NotificationChannel(
                    CHANNEL_ID_CHAT_RUNS,
                    localized.getString(R.string.push_channel_chat_runs_name),
                    NotificationManager.IMPORTANCE_HIGH,
                )
                .apply {
                    description = localized.getString(R.string.push_channel_chat_runs_description)
                }
        manager.createNotificationChannel(channel)
    }

    private fun localizedContext(context: Context): Context {
        val appLocales =
            AppCompatDelegate.getApplicationLocales().takeUnless { it.isEmpty }
                ?: LocaleManagerCompat.getApplicationLocales(context)
        if (appLocales.isEmpty) return context
        val config =
            Configuration(context.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(appLocales.toLanguageTags()))
            }
        return context.createConfigurationContext(config)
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
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun showRunNotification(context: Context, payload: AndroidPushPayload): Boolean {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false

        ensureChatRunsChannel(context)

        val launchIntent =
            Intent(context, MainActivity::class.java).apply {
                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        val contentIntent =
            PendingIntent.getActivity(
                context,
                payload.notificationId.hashCode(),
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val extras =
            Bundle().apply {
                putString(EXTRA_USER_ID, payload.userId)
                putString(EXTRA_WORKSPACE_ID, payload.workspaceId)
                putString(EXTRA_THREAD_ID, payload.threadId)
                putString(EXTRA_RUN_ID, payload.runId)
                putString(EXTRA_STATUS, payload.status.wireValue)
                putString(EXTRA_NOTIFICATION_ID, payload.notificationId)
            }
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID_CHAT_RUNS)
                .setSmallIcon(R.drawable.ic_notification)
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
        return try {
            manager.notify(payload.notificationId, NOTIFICATION_ID_CHAT_RUN, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}
