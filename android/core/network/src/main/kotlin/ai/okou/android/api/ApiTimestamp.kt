package ai.okou.android.api

/**
 * Parses an ISO-8601 or SQL timestamp string into UTC epoch milliseconds, matching JS `Date.parse`
 * millisecond truncation. SQL timestamps without an explicit zone suffix are treated as UTC.
 *
 * Throws [ApiFailure.IncompatibleResponse] when [value] does not match a valid calendar timestamp.
 */
fun parseApiTimestampMillis(value: String): Long {
    val length = value.length
    requireTimestamp(length >= 19)
    val separator = value[10]
    requireTimestamp(
        value[4] == '-' &&
            value[7] == '-' &&
            (separator == 'T' || separator == ' ') &&
            value[13] == ':' &&
            value[16] == ':',
    )
    val year = parseDigits4(value, 0)
    val month = parseDigits2(value, 5)
    val day = parseDigits2(value, 8)
    requireTimestamp(year >= 1 && month in 1..12 && day in 1..daysInMonth(year, month))
    val hour = parseDigits2(value, 11)
    val minute = parseDigits2(value, 14)
    val second = parseDigits2(value, 17)
    requireTimestamp(hour in 0..23 && minute in 0..59 && second in 0..59)
    var index = 19
    var millis = 0
    if (index < length && value[index] == '.') {
        index++
        val fracStart = index
        while (index < length && value[index] in '0'..'9') index++
        val fracLength = index - fracStart
        requireTimestamp(fracLength > 0)
        val d0 = value[fracStart] - '0'
        val d1 = if (fracLength > 1) value[fracStart + 1] - '0' else 0
        val d2 = if (fracLength > 2) value[fracStart + 2] - '0' else 0
        millis = d0 * 100 + d1 * 10 + d2
    }
    var offsetMillis = 0L
    if (index < length) {
        when (val zoneChar = value[index]) {
            'Z' -> {
                index++
                requireTimestamp(index == length)
            }
            '+',
            '-' -> {
                val sign = if (zoneChar == '+') 1L else -1L
                val offsetHour: Int
                val offsetMinute: Int
                when (length - index) {
                    5 -> {
                        offsetHour = parseDigits2(value, index + 1)
                        offsetMinute = parseDigits2(value, index + 3)
                    }
                    6 -> {
                        requireTimestamp(value[index + 3] == ':')
                        offsetHour = parseDigits2(value, index + 1)
                        offsetMinute = parseDigits2(value, index + 4)
                    }
                    else -> throw ApiFailure.IncompatibleResponse()
                }
                requireTimestamp(offsetHour in 0..23 && offsetMinute in 0..59)
                offsetMillis = sign * (offsetHour * 3_600_000L + offsetMinute * 60_000L)
            }
            else -> throw ApiFailure.IncompatibleResponse()
        }
    }
    val epochDays = daysFromCivil(year, month, day)
    val secondOfDay = hour * 3_600L + minute * 60L + second
    return epochDays * 86_400_000L + secondOfDay * 1_000L + millis - offsetMillis
}

private fun requireTimestamp(condition: Boolean) {
    if (!condition) throw ApiFailure.IncompatibleResponse()
}

private fun asciiDigit(ch: Char): Int =
    if (ch in '0'..'9') ch - '0' else throw ApiFailure.IncompatibleResponse()

private fun parseDigits2(value: String, offset: Int): Int =
    asciiDigit(value[offset]) * 10 + asciiDigit(value[offset + 1])

private fun parseDigits4(value: String, offset: Int): Int =
    asciiDigit(value[offset]) * 1000 +
        asciiDigit(value[offset + 1]) * 100 +
        asciiDigit(value[offset + 2]) * 10 +
        asciiDigit(value[offset + 3])

private fun daysInMonth(year: Int, month: Int): Int =
    when (month) {
        1,
        3,
        5,
        7,
        8,
        10,
        12 -> 31
        4,
        6,
        9,
        11 -> 30
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        else -> 0
    }

private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val adjustedYear = if (month <= 2) year - 1 else year
    val era = if (adjustedYear >= 0) adjustedYear / 400 else (adjustedYear - 399) / 400
    val yearOfEra = adjustedYear - era * 400
    val dayOfYear = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era.toLong() * 146_097L + dayOfEra.toLong() - 719_468L
}
