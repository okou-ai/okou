package ai.okou.android.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class MarkdownTimeFormat(
    val locale: Locale,
    val timeZoneId: String,
    val pattern: String,
) {
    fun formatter(): SimpleDateFormat =
        SimpleDateFormat(pattern, locale).apply { timeZone = TimeZone.getTimeZone(timeZoneId) }
}

internal val LocalMarkdownTimeFormat = compositionLocalOf<MarkdownTimeFormat?> { null }

internal fun String.mayContainMarkdownTime(): Boolean = contains("<time", ignoreCase = true)

@Composable
internal fun rememberMarkdownTimeFormat(): MarkdownTimeFormat {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    var revision by remember { mutableIntStateOf(0) }
    LifecycleStartEffect(context) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    revision++
                }
            }
        val hourCycleObserver =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    revision++
                }
            }
        val filter =
            IntentFilter(Intent.ACTION_TIME_CHANGED).apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            // Both actions are protected broadcasts that only Android can send.
            ContextCompat.RECEIVER_EXPORTED,
        )
        val resolver = context.contentResolver
        resolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.TIME_12_24),
            false,
            hourCycleObserver,
        )
        revision++
        onStopOrDispose {
            resolver.unregisterContentObserver(hourCycleObserver)
            context.unregisterReceiver(receiver)
        }
    }
    return remember(context, locale, revision) { markdownTimeFormat(context, locale) }
}

internal fun markdownTimeFormat(
    context: Context,
    locale: Locale = context.resources.configuration.locales[0],
): MarkdownTimeFormat {
    val skeleton = if (DateFormat.is24HourFormat(context)) "yMMMdHmsz" else "yMMMdhmsz"
    return MarkdownTimeFormat(
        locale,
        TimeZone.getDefault().id,
        DateFormat.getBestDateTimePattern(locale, skeleton),
    )
}

internal fun SimpleDateFormat.formatMarkdownTime(epochMillis: Long): String =
    format(Date(epochMillis))
