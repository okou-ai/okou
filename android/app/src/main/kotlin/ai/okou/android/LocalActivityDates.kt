package ai.okou.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.icu.util.Calendar
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone as IcuTimeZone
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

internal enum class LocalActivityDay(@param:StringRes val label: Int) {
    Today(R.string.artifact_today),
    Yesterday(R.string.artifact_yesterday),
    Earlier(R.string.artifact_earlier),
}

internal class LocalActivityDates(
    nowMillis: Long,
    zone: TimeZone,
    private val formatTime: java.text.DateFormat,
    private val formatDate: java.text.DateFormat,
    private val formatMonthDay: java.text.DateFormat,
    private val todayLabel: String,
    private val yesterdayLabel: String,
) {
    val today: Long
    val yesterday: Long
    private val startOfYear: Long

    init {
        val calendar =
            GregorianCalendar(IcuTimeZone.getTimeZone(zone.id)).apply {
                timeInMillis = nowMillis
                // A local date begins at its first valid instant, even when midnight repeats or is
                // skipped.
                repeatedWallTimeOption = Calendar.WALLTIME_FIRST
                skippedWallTimeOption = Calendar.WALLTIME_NEXT_VALID
            }
        val localDay = calendar.get(Calendar.JULIAN_DAY)
        val firstDayOfYear = localDay - (calendar.get(Calendar.DAY_OF_YEAR) - 1)
        today = calendar.startOfDayMillis(localDay)
        yesterday = calendar.startOfDayMillis(localDay - 1)
        startOfYear = calendar.startOfDayMillis(firstDayOfYear)
        formatTime.timeZone = zone
        formatDate.timeZone = zone
        formatMonthDay.timeZone = zone
    }

    fun group(time: Long): LocalActivityDay =
        when {
            time >= today -> LocalActivityDay.Today
            time >= yesterday -> LocalActivityDay.Yesterday
            else -> LocalActivityDay.Earlier
        }

    fun timestamp(time: Long, showDay: Boolean): String {
        val value = Date(time)
        val day = group(time)
        if (day == LocalActivityDay.Earlier) {
            return if (time >= startOfYear) formatMonthDay.format(value)
            else formatDate.format(value)
        }
        val clock = formatTime.format(value)
        return if (showDay)
            "${if (day == LocalActivityDay.Today) todayLabel else yesterdayLabel} $clock"
        else clock
    }
}

@Composable
internal fun rememberLocalActivityDates(): LocalActivityDates {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    var calendarRevision by remember { mutableIntStateOf(0) }
    LifecycleStartEffect(context) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    calendarRevision++
                }
            }
        val filter =
            IntentFilter(Intent.ACTION_DATE_CHANGED).apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        calendarRevision++
        onStopOrDispose { context.unregisterReceiver(receiver) }
    }
    val todayLabel = stringResource(R.string.artifact_today)
    val yesterdayLabel = stringResource(R.string.artifact_yesterday)
    return remember(context, locale, calendarRevision, todayLabel, yesterdayLabel) {
        LocalActivityDates(
            nowMillis = System.currentTimeMillis(),
            zone = TimeZone.getDefault(),
            formatTime = DateFormat.getTimeFormat(context),
            formatDate = DateFormat.getMediumDateFormat(context),
            formatMonthDay =
                SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "MMMd"), locale),
            todayLabel = todayLabel,
            yesterdayLabel = yesterdayLabel,
        )
    }
}

private fun Calendar.startOfDayMillis(localDay: Int): Long {
    clear()
    set(Calendar.JULIAN_DAY, localDay)
    set(Calendar.MILLISECONDS_IN_DAY, 0)
    return timeInMillis
}
