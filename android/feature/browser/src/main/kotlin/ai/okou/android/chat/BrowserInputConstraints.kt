package ai.okou.android.chat

import ai.okou.android.chat.BrowserUserActionInputType as InputType
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Calendar

// Bound the exponent for BigDecimal arithmetic without counting leading zeros.
private val browserDecimal = Regex("-?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)(?:[eE][+-]?0*[0-9]{1,4})?")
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

// Blink's StepRange::AcceptableError permits 1 / 2^24 of a step for number inputs.
private val numberStepToleranceFraction = BigDecimal.ONE.divide(BigDecimal(1 shl 24))

internal fun BrowserUserActionControl.validBrowserNumber(value: String): Boolean {
    val number = decimal(value) ?: return false
    val minimum = decimal(min)
    val maximum = decimal(max)
    if (minimum != null && number < minimum || maximum != null && number > maximum) return false
    // Without min, HTML may use an unseen value attribute as its step base.
    if (minimum == null || step.equals("any", ignoreCase = true)) return true
    val increment = decimal(step)?.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
    val remainder = (number - minimum).remainder(increment)
    val tolerance = increment * numberStepToleranceFraction
    return remainder <= tolerance || increment - remainder <= tolerance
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

private const val MaxBrowserMonth = 9

private fun browserWeekStart(value: String): Long? {
    val parts = browserWeek.matchEntire(value)?.groupValues ?: return null
    val year = parts[1].toInt().takeIf { it in 1..MaxIsoYear } ?: return null
    val week = parts[2].toInt().takeIf { it in 1..53 } ?: return null
    return try {
        val calendar = isoCalendar()
        calendar.setWeekDate(year, week, Calendar.MONDAY)
        calendar.timeInMillis.takeIf { it <= MaxIsoEpochMillis }
    } catch (_: IllegalArgumentException) {
        null
    }
}

private data class BrowserLocalDateTime(
    val date: String,
    val epochMillis: Long,
    val time: IsoClockTime,
)

internal fun splitBrowserDateTime(value: String): Pair<String, String> {
    val separator = value.indexOfFirst { it == 'T' || it == ' ' }
    if (separator < 0) return value to ""
    return value.substring(0, separator) to value.substring(separator + 1)
}

private fun browserLocalDateTime(value: String): BrowserLocalDateTime? {
    val (date, timeText) = splitBrowserDateTime(value)
    val dateMillis = isoDateMillis(date) ?: return null
    val time = isoLocalTime(timeText) ?: return null
    val epochMillis = dateMillis + time.millisOfDay
    if (epochMillis > MaxIsoEpochMillis) return null
    return BrowserLocalDateTime(date, epochMillis, time)
}

private fun browserTemporalValue(type: InputType, value: String): BigDecimal? {
    return when (type) {
        InputType.DATE -> isoDateMillis(value)?.div(IsoMillisPerDay)?.toBigDecimal()
        InputType.TIME -> isoLocalTime(value)?.millisOfDay?.toBigDecimal()
        InputType.DATETIME_LOCAL -> browserLocalDateTime(value)?.epochMillis?.toBigDecimal()
        InputType.MONTH ->
            browserMonth.matchEntire(value)?.groupValues?.let { parts ->
                val year = parts[1].toLong()
                val month = parts[2].toInt()
                val maxMonth = if (year == MaxIsoYear.toLong()) MaxBrowserMonth else 12
                (year * 12 + month - 1).toBigDecimal().takeIf {
                    year in 1L..MaxIsoYear.toLong() && month in 1..maxMonth
                }
            }
        InputType.WEEK -> browserWeekStart(value)?.div(IsoMillisPerDay)?.toBigDecimal()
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
        InputType.TIME -> isoLocalTime(value)?.canonical() ?: value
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
