package ai.okou.android

import ai.okou.android.core.ui.R
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.icu.util.Calendar
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone as IcuTimeZone
import android.text.format.DateFormat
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

data class LocalCalendarDay(val julianDay: Int)

class LocalActivityDates(
    nowMillis: Long,
    zone: TimeZone,
    private val formatTime: java.text.DateFormat,
    private val formatDate: java.text.DateFormat,
    private val formatMonthDay: java.text.DateFormat,
    private val todayLabel: String,
    private val yesterdayLabel: String,
) {
    private val calendarZone = IcuTimeZone.getTimeZone(zone.id)
    private val today: LocalCalendarDay
    private val yesterday: LocalCalendarDay
    private val currentYearDays: IntRange

    init {
        val calendar = GregorianCalendar(calendarZone)
        today = calendar.dayAt(nowMillis)
        yesterday = LocalCalendarDay(today.julianDay - 1)
        val firstDayOfYear = today.julianDay - calendar.get(Calendar.DAY_OF_YEAR) + 1
        currentYearDays =
            firstDayOfYear until firstDayOfYear + calendar.getActualMaximum(Calendar.DAY_OF_YEAR)
        formatTime.timeZone = zone
        formatDate.timeZone = zone
        formatMonthDay.timeZone = zone
    }

    fun dayOf(time: Long): LocalCalendarDay = GregorianCalendar(calendarZone).dayAt(time)

    // Both lists supply newest-first rows, including any undated rows at the end.
    fun <T> groupByDay(items: List<T>, timeOf: (T) -> Long?): Map<LocalCalendarDay?, List<T>> {
        if (items.isEmpty()) return emptyMap()
        val calendar = GregorianCalendar(calendarZone)
        return items.groupBy { item -> timeOf(item)?.let(calendar::dayAt) }
    }

    fun dayLabel(day: LocalCalendarDay): String =
        when (day) {
            today -> todayLabel
            yesterday -> yesterdayLabel
            else -> {
                val calendar =
                    GregorianCalendar(calendarZone).apply {
                        // Format the first valid instant when local midnight repeats or is skipped.
                        repeatedWallTimeOption = Calendar.WALLTIME_FIRST
                        skippedWallTimeOption = Calendar.WALLTIME_NEXT_VALID
                        clear()
                        set(Calendar.JULIAN_DAY, day.julianDay)
                        set(Calendar.MILLISECONDS_IN_DAY, 0)
                    }
                dateLabel(Date(calendar.timeInMillis), day)
            }
        }

    fun clockTime(time: Long): String = formatTime.format(Date(time))

    fun timestamp(time: Long): String {
        val day = dayOf(time)
        val value = Date(time)
        return when (day) {
            today -> "$todayLabel ${formatTime.format(value)}"
            yesterday -> "$yesterdayLabel ${formatTime.format(value)}"
            else -> dateLabel(value, day)
        }
    }

    private fun dateLabel(value: Date, day: LocalCalendarDay): String =
        if (day.julianDay in currentYearDays) formatMonthDay.format(value)
        else formatDate.format(value)
}

@Composable
fun rememberLocalActivityDates(): LocalActivityDates {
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
            formatDate =
                SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "yMMMd"), locale),
            formatMonthDay =
                SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "MMMd"), locale),
            todayLabel = todayLabel,
            yesterdayLabel = yesterdayLabel,
        )
    }
}

private fun Calendar.dayAt(time: Long): LocalCalendarDay {
    timeInMillis = time
    return LocalCalendarDay(get(Calendar.JULIAN_DAY))
}
