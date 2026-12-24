package ai.okou.android

import ai.okou.android.core.ui.R
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.icu.util.Calendar
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone as IcuTimeZone
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.IntState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
    val today: LocalCalendarDay
    val yesterday: LocalCalendarDay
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

    /** Use one lookup per pass over a list. Each lookup owns a mutable calendar. */
    fun dayLookup(): (Long) -> LocalCalendarDay = GregorianCalendar(calendarZone)::dayAt

    // Both lists supply newest-first rows, including any undated rows at the end.
    fun <T> groupByDay(items: List<T>, timeOf: (T) -> Long?): Map<LocalCalendarDay?, List<T>> {
        if (items.isEmpty()) return emptyMap()
        val dayOf = dayLookup()
        return items.groupBy { item -> timeOf(item)?.let(dayOf) }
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

    fun compactTimestamp(time: Long): String {
        val day = dayOf(time)
        return if (day == today) clockTime(time) else dateLabel(Date(time), day)
    }

    private fun dateLabel(value: Date, day: LocalCalendarDay): String =
        if (day.julianDay in currentYearDays) formatMonthDay.format(value)
        else formatDate.format(value)

    companion object {
        fun forContext(
            context: Context,
            nowMillis: Long = System.currentTimeMillis(),
            zone: TimeZone = TimeZone.getDefault(),
            locale: Locale =
                context.resources.configuration.locales.takeIf { !it.isEmpty }?.get(0)
                    ?: Locale.getDefault(),
            todayLabel: String = context.getString(R.string.artifact_today),
            yesterdayLabel: String = context.getString(R.string.artifact_yesterday),
        ): LocalActivityDates =
            LocalActivityDates(
                nowMillis = nowMillis,
                zone = zone,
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

val LocalSystemTimeFormatRevision = compositionLocalOf<IntState?> { null }

@Composable
fun rememberSystemTimeFormatRevisionState(): IntState {
    val context = LocalContext.current
    val revision = remember { mutableIntStateOf(0) }
    LifecycleStartEffect(context) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    revision.intValue++
                }
            }
        val hourCycleObserver =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    revision.intValue++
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
        val resolver = context.contentResolver
        resolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.TIME_12_24),
            false,
            hourCycleObserver,
        )
        revision.intValue++
        onStopOrDispose {
            resolver.unregisterContentObserver(hourCycleObserver)
            context.unregisterReceiver(receiver)
        }
    }
    return revision
}

@Composable
fun ProvideSystemTimeFormatRevision(content: @Composable () -> Unit) {
    val revision = LocalSystemTimeFormatRevision.current ?: rememberSystemTimeFormatRevisionState()
    CompositionLocalProvider(LocalSystemTimeFormatRevision provides revision, content = content)
}

@Composable
fun rememberSystemTimeFormatRevision(): Int =
    (LocalSystemTimeFormatRevision.current ?: rememberSystemTimeFormatRevisionState()).intValue

fun formatClockTime(
    context: Context,
    locale: Locale,
    epochMillis: Long,
    zone: TimeZone = TimeZone.getDefault(),
): String {
    val skeleton = if (DateFormat.is24HourFormat(context)) "Hm" else "hm"
    return formatLocalDateTime(locale, epochMillis, zone, skeleton)
}

private fun formatLocalDateTime(
    locale: Locale,
    epochMillis: Long,
    zone: TimeZone,
    skeleton: String,
): String =
    SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
        .apply { timeZone = zone }
        .format(Date(epochMillis))

@Composable
fun rememberShortDate(epochMillis: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val revision = rememberSystemTimeFormatRevision()
    return remember(locale, epochMillis, revision) {
        formatLocalDateTime(locale, epochMillis, TimeZone.getDefault(), "yMMMd")
    }
}

fun formatShortDateTime(
    context: Context,
    locale: Locale,
    epochMillis: Long,
    zone: TimeZone = TimeZone.getDefault(),
    includeYear: Boolean = true,
): String {
    val date = if (includeYear) "yMMMd" else "MMMd"
    val time = if (DateFormat.is24HourFormat(context)) "Hm" else "hm"
    return formatLocalDateTime(locale, epochMillis, zone, date + time)
}

@Composable
fun rememberShortDateTime(
    epochMillis: Long,
    zone: TimeZone? = null,
    includeYear: Boolean = true,
): String {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val revision = rememberSystemTimeFormatRevision()
    return remember(context, locale, epochMillis, zone, revision, includeYear) {
        formatShortDateTime(
            context,
            locale,
            epochMillis,
            zone ?: TimeZone.getDefault(),
            includeYear,
        )
    }
}

@Composable
fun rememberLocalActivityDates(): LocalActivityDates {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val calendarRevision = rememberSystemTimeFormatRevision()
    val todayLabel = stringResource(R.string.artifact_today)
    val yesterdayLabel = stringResource(R.string.artifact_yesterday)
    return remember(context, locale, calendarRevision, todayLabel, yesterdayLabel) {
        LocalActivityDates.forContext(
            context = context,
            locale = locale,
            todayLabel = todayLabel,
            yesterdayLabel = yesterdayLabel,
        )
    }
}

private fun Calendar.dayAt(time: Long): LocalCalendarDay {
    timeInMillis = time
    return LocalCalendarDay(get(Calendar.JULIAN_DAY))
}
