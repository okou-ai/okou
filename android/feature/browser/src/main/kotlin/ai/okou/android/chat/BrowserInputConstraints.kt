package ai.okou.android.chat

import ai.okou.android.chat.BrowserUserActionInputType as InputType
import java.math.BigDecimal
import java.math.MathContext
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

// Blink parses numbers to 18 digits (including fractional leading zeros), flushes exponents below
// -1023 to zero, and serializes range values to 15 significant digits with ties away from zero.
private const val BlinkDecimalMaxDigits = 18
private const val BlinkDecimalMinExponent = -1023
private val rangePrecision = MathContext(15, RoundingMode.HALF_UP)
private val rangeStepToleranceScale = BigDecimal(1 shl 24)
private val maxCheckedRangeSteps = BigDecimal(1L shl 53)

private fun blinkDecimal(value: String?): BigDecimal? {
    if (
        value == null ||
            !browserDecimal.matches(value) ||
            value.toDoubleOrNull()?.isFinite() != true
    ) {
        return null
    }
    var index = 0
    val negative = value[index] == '-'
    if (negative) index++
    val exponentIndex = value.indexOfAny(charArrayOf('e', 'E'), index)
    val mantissaEnd = if (exponentIndex >= 0) exponentIndex else value.length
    var accumulator = 0L
    var digits = 0
    var exponent = 0
    var seenDot = false
    while (index < mantissaEnd) {
        val ch = value[index++]
        if (ch == '.') {
            seenDot = true
            continue
        }
        if (!seenDot && digits == 0 && ch == '0') continue
        if (digits < BlinkDecimalMaxDigits) {
            accumulator = accumulator * 10L + (ch - '0')
            digits++
            if (seenDot) exponent--
        } else if (!seenDot) {
            exponent++
        }
    }
    if (exponentIndex >= 0) {
        exponent += value.substring(exponentIndex + 1).toInt()
    }
    if (accumulator == 0L || exponent < BlinkDecimalMinExponent) return BigDecimal.ZERO
    return BigDecimal.valueOf(if (negative) -accumulator else accumulator, -exponent)
}

internal class BrowserRange(control: BrowserUserActionControl) {
    private val minimum = blinkDecimal(control.min) ?: BigDecimal.ZERO
    private val maximum = (blinkDecimal(control.max) ?: BigDecimal(100)).max(minimum)
    private val span = maximum - minimum
    private val step =
        if (control.step.equals("any", ignoreCase = true)) null
        else blinkDecimal(control.step)?.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
    // A range without min uses its original HTML value attribute (or 0) as the step base.
    private val base = blinkDecimal(control.min) ?: blinkDecimal(control.rangeStepBase) ?: minimum

    fun canonical(value: String): String? {
        val parsed = decimal(value.takeIf { it.length <= 128 }) ?: return null
        if (parsed < minimum || parsed > maximum) return null
        val stop = snap(clamp(parsed)) ?: return null
        val rounded = stop.round(rangePrecision)
        // A typed value must name the exact stop or its browser representation.
        if (parsed.compareTo(stop) != 0 && parsed.compareTo(rounded) != 0) return null
        val serialized = format(rounded)
        val wire =
            if (step == null) {
                val reparsed = blinkDecimal(serialized) ?: return null
                if (reparsed < minimum || reparsed > maximum) return null
                sanitize(reparsed)
            } else {
                serialized
            }
        val readback = blinkDecimal(wire) ?: return null
        if (readback < minimum || readback > maximum) return null
        if (sanitize(readback) != wire || !validStep(readback)) return null
        return wire
    }

    // Blink checks the serialized value within step / 2^24, up to 2^53 steps from the base.
    private fun validStep(value: BigDecimal): Boolean {
        if (step == null) return true
        val offset = (value - base).abs()
        if (offset > step * maxCheckedRangeSteps) return true
        val remainder = offset.remainder(step)
        return remainder.min(step - remainder) * rangeStepToleranceScale <= step
    }

    fun fraction(value: String): Float {
        val parsed = decimal(value) ?: return 0f
        if (span.signum() == 0) return 0f
        return (parsed - minimum).divide(span, 9, RoundingMode.HALF_UP).toFloat().coerceIn(0f, 1f)
    }

    fun at(fraction: Float): String {
        val point = minimum + span * fraction.toString().toBigDecimal()
        val candidate = sanitize(point)
        return blinkDecimal(candidate)?.let(::sanitize) ?: candidate
    }

    private fun sanitize(point: BigDecimal): String =
        format((snap(clamp(point)) ?: minimum).round(rangePrecision))

    private fun clamp(point: BigDecimal): BigDecimal =
        when {
            point <= minimum -> minimum
            point > maximum -> maximum
            else -> point
        }

    private fun snap(point: BigDecimal): BigDecimal? {
        if (step == null) return point
        val minimumIndex = (minimum - base).divide(step, 0, RoundingMode.CEILING)
        val maximumIndex = (maximum - base).divide(step, 0, RoundingMode.FLOOR)
        if (minimumIndex > maximumIndex) return null
        val index =
            (point - base + step * BigDecimal("0.5"))
                .divide(step, 0, RoundingMode.FLOOR)
                .coerceIn(minimumIndex, maximumIndex)
        return if (index.signum() == 0) base else base + step * index
    }

    private fun format(value: BigDecimal): String {
        val positiveExponent = value.scale() < 0
        val number = value.stripTrailingZeros()
        if (number.signum() == 0) return "0"
        val magnitude = number.precision() - number.scale() - 1
        return if (!positiveExponent && magnitude in -6..20) number.toPlainString()
        else number.toString().replace('E', 'e')
    }
}
