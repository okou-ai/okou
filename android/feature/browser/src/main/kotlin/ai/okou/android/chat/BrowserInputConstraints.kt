package ai.okou.android.chat

import ai.okou.android.chat.BrowserUserActionInputType as InputType
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

private val browserDecimal = Regex("-?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)(?:[eE][+-]?[0-9]{1,4})?")
private val browserDate = Regex("([0-9]{4,9})-([0-9]{2})-([0-9]{2})")
private val browserTime = Regex("([0-9]{2}):([0-9]{2})(?::([0-9]{2})(?:\\.([0-9]{1,3}))?)?")
private val browserMonth = Regex("([0-9]{4,9})-([0-9]{2})")
private val browserWeek = Regex("([0-9]{4,9})-W([0-9]{2})")
private val literalPattern = Regex("[A-Za-z0-9 _-]+")

internal val browserColor = Regex("#[0-9a-f]{6}")

private fun decimal(value: String?): BigDecimal? =
    value
        ?.takeIf { browserDecimal.matches(it) && it.toDoubleOrNull()?.isFinite() == true }
        ?.toBigDecimalOrNull()

private fun BigDecimal.onStep(base: BigDecimal, step: BigDecimal): Boolean =
    (this - base).remainder(step).signum() == 0

internal fun BrowserUserActionControl.validBrowserNumber(value: String): Boolean {
    val number = decimal(value) ?: return false
    val minimum = decimal(min)
    val maximum = decimal(max)
    if (minimum != null && number < minimum || maximum != null && number > maximum) return false
    // Without min, HTML may use an unseen value attribute as its step base.
    val increment = decimal(step)?.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
    return minimum == null ||
        step.equals("any", ignoreCase = true) ||
        number.onStep(minimum, increment)
}

internal fun BrowserUserActionControl.validBrowserText(value: String): Boolean {
    val minLen = minLength
    val maxLen = maxLength
    if (minLen != null && value.length < minLen || maxLen != null && value.length > maxLen) {
        return false
    }
    // HTML uses JavaScript UnicodeSets patterns. Only compare literals locally;
    // Chrome checks all other patterns and input types against the live control.
    val regex = pattern
    return regex == null || !literalPattern.matches(regex) || value == regex
}

private fun browserCalendar(): GregorianCalendar =
    GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
        gregorianChange = Date(Long.MIN_VALUE)
        firstDayOfWeek = Calendar.MONDAY
        minimalDaysInFirstWeek = 4
        isLenient = false
        clear()
    }

private const val MillisPerDay = 86_400_000L
// Chromium caps HTML temporal inputs at ECMAScript's Date ceiling: 275760-09-13T00:00:00.000Z.
private const val MaxBrowserYear = 275_760
private const val MaxBrowserMonth = 9
private const val MaxBrowserEpochMillis = 100_000_000L * MillisPerDay

internal fun browserDateMillis(value: String): Long? {
    val parts = browserDate.matchEntire(value)?.groupValues ?: return null
    val year = parts[1].toInt().takeIf { it in 1..MaxBrowserYear } ?: return null
    return try {
        val calendar = browserCalendar()
        calendar.set(year, parts[2].toInt() - 1, parts[3].toInt())
        calendar.timeInMillis.takeIf { it <= MaxBrowserEpochMillis }
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun browserDateFromMillis(millis: Long): String =
    browserCalendar()
        .apply { timeInMillis = millis }
        .run {
            String.format(
                Locale.ROOT,
                "%04d-%02d-%02d",
                get(Calendar.YEAR),
                get(Calendar.MONTH) + 1,
                get(Calendar.DAY_OF_MONTH),
            )
        }

internal data class BrowserClockTime(
    val hour: Int,
    val minute: Int,
    val second: Int,
    val millis: Int,
) {
    val millisOfDay
        get() = ((hour * 60 + minute) * 60 + second) * 1000 + millis

    fun canonical(): String = buildString {
        append(String.format(Locale.ROOT, "%02d:%02d", hour, minute))
        if (second != 0 || millis != 0) append(String.format(Locale.ROOT, ":%02d", second))
        if (millis != 0) append(String.format(Locale.ROOT, ".%03d", millis).trimEnd('0'))
    }
}

internal fun browserLocalTime(value: String): BrowserClockTime? {
    val parts = browserTime.matchEntire(value)?.groupValues ?: return null
    val hour = parts[1].toInt()
    val minute = parts[2].toInt()
    val second = parts[3].toIntOrNull() ?: 0
    if (hour > 23 || minute > 59 || second > 59) return null
    return BrowserClockTime(hour, minute, second, parts[4].padEnd(3, '0').toInt())
}

private fun browserWeekStart(value: String): Long? {
    val parts = browserWeek.matchEntire(value)?.groupValues ?: return null
    val year = parts[1].toInt().takeIf { it in 1..MaxBrowserYear } ?: return null
    val week = parts[2].toInt().takeIf { it in 1..53 } ?: return null
    return try {
        val calendar = browserCalendar()
        calendar.setWeekDate(year, week, Calendar.MONDAY)
        calendar.timeInMillis.takeIf { it <= MaxBrowserEpochMillis }
    } catch (_: IllegalArgumentException) {
        null
    }
}

private data class BrowserLocalDateTime(
    val date: String,
    val epochMillis: Long,
    val time: BrowserClockTime,
)

internal fun splitBrowserDateTime(value: String): Pair<String, String> {
    val separator = value.indexOfFirst { it == 'T' || it == ' ' }
    if (separator < 0) return value to ""
    return value.substring(0, separator) to value.substring(separator + 1)
}

private fun browserLocalDateTime(value: String): BrowserLocalDateTime? {
    val (date, timeText) = splitBrowserDateTime(value)
    val dateMillis = browserDateMillis(date) ?: return null
    val time = browserLocalTime(timeText) ?: return null
    val epochMillis = dateMillis + time.millisOfDay
    if (epochMillis > MaxBrowserEpochMillis) return null
    return BrowserLocalDateTime(date, epochMillis, time)
}

private fun browserTemporalValue(type: InputType, value: String): BigDecimal? {
    return when (type) {
        InputType.DATE -> browserDateMillis(value)?.div(MillisPerDay)?.toBigDecimal()
        InputType.TIME -> browserLocalTime(value)?.millisOfDay?.toBigDecimal()
        InputType.DATETIME_LOCAL -> browserLocalDateTime(value)?.epochMillis?.toBigDecimal()
        InputType.MONTH ->
            browserMonth.matchEntire(value)?.groupValues?.let { parts ->
                val year = parts[1].toLong()
                val month = parts[2].toInt()
                val maxMonth = if (year == MaxBrowserYear.toLong()) MaxBrowserMonth else 12
                (year * 12 + month - 1).toBigDecimal().takeIf {
                    year in 1L..MaxBrowserYear.toLong() && month in 1..maxMonth
                }
            }
        InputType.WEEK -> browserWeekStart(value)?.div(MillisPerDay)?.toBigDecimal()
        else -> null
    }
}

private fun BigDecimal.roundPositiveToInt(): BigDecimal =
    when {
        this <= BigDecimal.ONE -> BigDecimal.ONE
        scale() <= 0 -> this
        else -> setScale(0, RoundingMode.HALF_UP)
    }

internal fun BrowserUserActionControl.validBrowserDateTime(value: String): Boolean {
    val time = browserTemporalValue(inputType, value) ?: return false
    val minimum = min?.let { browserTemporalValue(inputType, it) }
    val maximum = max?.let { browserTemporalValue(inputType, it) }
    if (inputType == InputType.TIME && minimum != null && maximum != null && minimum > maximum) {
        if (time < minimum && time > maximum) return false
    } else if (minimum != null && time < minimum || maximum != null && time > maximum) {
        return false
    }
    if (minimum == null || step.equals("any", ignoreCase = true)) return true
    val increment = decimal(step)?.takeIf { it.signum() > 0 }
    val duration =
        when (inputType) {
            InputType.TIME,
            InputType.DATETIME_LOCAL ->
                increment?.scaleByPowerOfTen(3)?.roundPositiveToInt() ?: BigDecimal(60_000)
            InputType.WEEK -> (increment?.roundPositiveToInt() ?: BigDecimal.ONE) * BigDecimal(7)
            else -> increment?.roundPositiveToInt() ?: BigDecimal.ONE
        }
    return time.onStep(minimum, duration)
}

internal fun BrowserUserActionControl.browserDateTimeWireValue(value: String): String {
    if (value.isEmpty()) return value
    return when (inputType) {
        InputType.TIME -> browserLocalTime(value)?.canonical() ?: value
        InputType.DATETIME_LOCAL ->
            browserLocalDateTime(value)?.let { "${it.date}T${it.time.canonical()}" } ?: value
        else -> value
    }
}

internal class BrowserRange(control: BrowserUserActionControl) {
    private val minimum = decimal(control.min) ?: BigDecimal.ZERO
    private val maximum = (decimal(control.max) ?: BigDecimal(100)).max(minimum)
    private val span = maximum - minimum
    private val step =
        if (control.step.equals("any", ignoreCase = true)) null
        else decimal(control.step)?.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
    // A range without min can use its original value attribute as the step base.
    private val base = decimal(control.min) ?: decimal(control.rangeValue) ?: minimum

    fun canonical(value: String): String? {
        val parsed = decimal(value.takeIf { it.length <= 128 }) ?: return null
        if (parsed < minimum || parsed > maximum || (step != null && !parsed.onStep(base, step))) {
            return null
        }
        return format(parsed)
    }

    fun fraction(value: String): Float {
        val parsed = decimal(value) ?: return 0f
        if (span.signum() == 0) return 0f
        return (parsed - minimum).divide(span, 9, RoundingMode.HALF_UP).toFloat().coerceIn(0f, 1f)
    }

    fun at(fraction: Float): String {
        val point = minimum + span * fraction.toString().toBigDecimal()
        val snapped =
            if (step == null) point
            else {
                val minimumIndex = (minimum - base).divide(step, 0, RoundingMode.CEILING)
                val maximumIndex = (maximum - base).divide(step, 0, RoundingMode.FLOOR)
                val index =
                    (point - base + step * BigDecimal("0.5")).divide(step, 0, RoundingMode.FLOOR)
                if (minimumIndex <= maximumIndex)
                    base + step * index.coerceIn(minimumIndex, maximumIndex)
                else minimum
            }
        return format(snapped)
    }

    private fun format(value: BigDecimal): String {
        val number = value.round(java.math.MathContext.DECIMAL64).stripTrailingZeros()
        if (number.signum() == 0) return "0"
        val magnitude = number.precision() - number.scale() - 1
        return if (magnitude in -6..20) number.toPlainString()
        else number.toString().replace('E', 'e')
    }
}
