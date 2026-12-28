package ai.okou.android.chat

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class ElicitationIssueCode {
    Required,
    InvalidBoolean,
    InvalidText,
    InvalidNumber,
    InvalidInteger,
    NumberTooSmall,
    NumberTooLarge,
    StringTooShort,
    StringTooLong,
    InvalidFormat,
    InvalidOption,
    InvalidOptionList,
    DuplicateOptions,
    TooFewOptions,
    SelectAtLeastOne,
    TooManyOptions,
}

data class ElicitationIssue(
    val code: ElicitationIssueCode,
    val limit: String? = null,
    val format: ElicitationStringFormat? = null,
    val required: Boolean = false,
)

data class ElicitationValidation(
    val content: JsonObject,
    val issues: Map<String, ElicitationIssue>,
)

fun initialElicitationDraft(schema: McpElicitationSchema): Map<String, JsonElement> = buildMap {
    for ((key, field) in schema.fields) {
        val value =
            when {
                field.kind is ElicitationFieldKind.Number ->
                    field.default?.let {
                        JsonPrimitive(formatElicitationNumber(it.toString().toDouble()))
                    }
                field.default != null -> field.default
                field.kind is ElicitationFieldKind.MultipleChoice -> JsonArray(emptyList())
                field.kind == ElicitationFieldKind.BooleanValue && key in schema.required ->
                    JsonPrimitive(false)
                else -> null
            }
        if (value != null) put(key, value)
    }
}

internal val ElicitationFieldKind.choiceOptions: List<McpElicitationOption>?
    get() =
        when (this) {
            is ElicitationFieldKind.SingleChoice -> options
            is ElicitationFieldKind.MultipleChoice -> options
            else -> null
        }

internal fun ElicitationFieldKind.answerLabel(raw: String): String =
    choiceOptions?.firstOrNull { it.value == raw }?.label ?: raw

fun validateElicitationDraft(
    schema: McpElicitationSchema,
    draft: Map<String, JsonElement>,
    writeIns: Map<String, String> = emptyMap(),
): ElicitationValidation {
    val issues = mutableMapOf<String, ElicitationIssue>()
    val content = mutableMapOf<String, JsonElement>()
    for ((key, field) in schema.fields) {
        val required = key in schema.required
        val kind = field.kind
        val typed = writeIns[key]?.trimElicitation()?.takeIf { it.isNotEmpty() }
        val extra = typed?.let { answer ->
            kind.choiceOptions?.firstOrNull { it.label == answer }?.value ?: answer
        }
        var raw = draft[key]
        if (extra != null) {
            val choice = JsonPrimitive(extra)
            if (kind is ElicitationFieldKind.SingleChoice) raw = choice
            if (kind is ElicitationFieldKind.MultipleChoice) {
                if (raw == null) raw = JsonArray(listOf(choice))
                else if (raw is JsonArray && choice !in raw) raw = JsonArray(raw + choice)
            }
        }
        if (raw == null) {
            if (required) issues[key] = ElicitationIssue(ElicitationIssueCode.Required)
            continue
        }
        val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content
        val number = if (kind is ElicitationFieldKind.Number) parseElicitationNumber(raw) else null
        if (kind is ElicitationFieldKind.Number && text?.trimElicitation() == "") {
            if (required) issues[key] = ElicitationIssue(ElicitationIssueCode.Required)
            continue
        }
        val issue =
            when (kind) {
                is ElicitationFieldKind.SingleChoice ->
                    when {
                        text == null -> ElicitationIssue(ElicitationIssueCode.InvalidText)
                        text.isEmpty() && !required -> continue
                        text != extra && kind.options.none { it.value == text } ->
                            ElicitationIssue(
                                ElicitationIssueCode.InvalidOption,
                                required = required,
                            )
                        else -> null
                    }
                is ElicitationFieldKind.MultipleChoice -> {
                    if (!required && raw is JsonArray && raw.isEmpty()) continue
                    validateOptions(kind, raw, required, extra)
                }
                ElicitationFieldKind.BooleanValue ->
                    if (raw != JsonPrimitive(true) && raw != JsonPrimitive(false))
                        ElicitationIssue(ElicitationIssueCode.InvalidBoolean)
                    else null
                is ElicitationFieldKind.Number -> validateNumber(kind, number)
                is ElicitationFieldKind.Text -> {
                    if (!required && text == "") continue
                    validateText(kind, text, required)
                }
            }
        if (issue != null) issues[key] = issue
        else
            content[key] =
                if (number == null) raw
                else Json.parseToJsonElement(formatElicitationNumber(number))
    }
    return ElicitationValidation(JsonObject(content), issues)
}

private fun validateOptions(
    kind: ElicitationFieldKind.MultipleChoice,
    raw: JsonElement,
    required: Boolean,
    extra: String?,
): ElicitationIssue? {
    if (raw !is JsonArray || raw.any { it !is JsonPrimitive || !it.isString })
        return ElicitationIssue(ElicitationIssueCode.InvalidOptionList)
    val values = raw.map { (it as JsonPrimitive).content }
    return when {
        values.distinct().size < values.size ->
            ElicitationIssue(ElicitationIssueCode.DuplicateOptions)
        values.any { value -> value != extra && kind.options.none { it.value == value } } ->
            ElicitationIssue(ElicitationIssueCode.InvalidOption, required = required)
        kind.minItems != null && values.size < kind.minItems ->
            ElicitationIssue(ElicitationIssueCode.TooFewOptions, limit = kind.minItems.toString())
        required && kind.minItems == null && values.isEmpty() ->
            ElicitationIssue(ElicitationIssueCode.SelectAtLeastOne)
        kind.maxItems != null && values.size > kind.maxItems ->
            ElicitationIssue(ElicitationIssueCode.TooManyOptions, limit = kind.maxItems.toString())
        else -> null
    }
}

private fun validateNumber(kind: ElicitationFieldKind.Number, value: Double?): ElicitationIssue? =
    when {
        value == null -> ElicitationIssue(ElicitationIssueCode.InvalidNumber)
        kind.integer && value % 1.0 != 0.0 -> ElicitationIssue(ElicitationIssueCode.InvalidInteger)
        kind.minimum != null && value < kind.minimum ->
            ElicitationIssue(
                ElicitationIssueCode.NumberTooSmall,
                limit = formatElicitationNumber(kind.minimum),
            )
        kind.maximum != null && value > kind.maximum ->
            ElicitationIssue(
                ElicitationIssueCode.NumberTooLarge,
                limit = formatElicitationNumber(kind.maximum),
            )
        else -> null
    }

private fun validateText(
    kind: ElicitationFieldKind.Text,
    value: String?,
    required: Boolean,
): ElicitationIssue? {
    if (value == null) return ElicitationIssue(ElicitationIssueCode.InvalidText)
    val length = value.codePointCount(0, value.length)
    return when {
        length > ElicitationMaxTextLength ->
            ElicitationIssue(
                ElicitationIssueCode.StringTooLong,
                limit = ElicitationMaxTextLength.toString(),
            )
        required && kind.minLength == null && value.trimElicitation().isEmpty() ->
            ElicitationIssue(ElicitationIssueCode.Required)
        kind.minLength != null && length < kind.minLength ->
            ElicitationIssue(ElicitationIssueCode.StringTooShort, limit = kind.minLength.toString())
        kind.maxLength != null && length > kind.maxLength ->
            ElicitationIssue(ElicitationIssueCode.StringTooLong, limit = kind.maxLength.toString())
        kind.format != null && !kind.format.accepts(value) ->
            ElicitationIssue(ElicitationIssueCode.InvalidFormat, format = kind.format)
        else -> null
    }
}

private val email =
    Regex(
        "(?:[A-Za-z0-9_'+-]+\\.)*[A-Za-z0-9_'+-]*[A-Za-z0-9_+-]@(?:[A-Za-z0-9][A-Za-z0-9-]*\\.)+[A-Za-z]{2,}",
    )
private val uriScheme = Regex("([A-Za-z][A-Za-z0-9+.-]*):(.*)", RegexOption.DOT_MATCHES_ALL)
private val isoDate = Regex("([0-9]{4})-([0-9]{2})-([0-9]{2})")
private const val IsoClock = "(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](?:\\.[0-9]+)?"
private const val IsoOffset = "Z|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9]"
private val isoDateTime = Regex("([0-9]{4}-[0-9]{2}-[0-9]{2})T($IsoClock)($IsoOffset)")

private fun ElicitationStringFormat.accepts(value: String): Boolean =
    when (this) {
        ElicitationStringFormat.Email -> email.matches(value)
        ElicitationStringFormat.Uri -> validElicitationUri(value)
        ElicitationStringFormat.Date -> validElicitationDate(value)
        ElicitationStringFormat.DateTime ->
            isoDateTime.matchEntire(value)?.let { validElicitationDate(it.groupValues[1]) } == true
    }

private const val ForbiddenOpaqueHostChars = "\u0000 <>[\\]^|"
private const val ForbiddenDomainExtraChars = "<>^|"

private fun validElicitationUri(value: String): Boolean {
    // Match Zod's url(): ECMAScript trim, then WHATWG C0/space trim and tab/newline removal.
    val trimmed = value.trimElicitation().trim { it <= ' ' }
    val normalized = trimmed.replace("\t", "").replace("\n", "").replace("\r", "")
    val parts = uriScheme.matchEntire(normalized) ?: return false
    val scheme = parts.groupValues[1].lowercase(Locale.ROOT)
    val target = parts.groupValues[2]
    return when (scheme) {
        "http",
        "https",
        "ftp",
        "ws",
        "wss" -> validNetworkElicitationTarget(target)
        "file" -> validFileElicitationTarget(target)
        else -> validNonSpecialElicitationTarget(target)
    }
}

private fun isSpecialSlash(ch: Char): Boolean = ch == '/' || ch == '\\'

private fun isWindowsDriveLetter(value: String): Boolean {
    if (value.length != 2) return false
    val drive = value[0]
    val separator = value[1]
    return (drive in 'A'..'Z' || drive in 'a'..'z') && (separator == ':' || separator == '|')
}

private fun validNetworkElicitationTarget(target: String): Boolean {
    val start = target.indexOfFirst { !isSpecialSlash(it) }
    if (start < 0) return false
    val authority = target.substring(start).takeWhile { it !in "/\\?#" }
    val hostPort = authority.substringAfterLast('@')
    return validHostAndPort(hostPort, ::validSpecialElicitationHost)
}

private fun validFileElicitationTarget(target: String): Boolean {
    if (target.length < 2 || !isSpecialSlash(target[0]) || !isSpecialSlash(target[1])) return true
    val authority = target.substring(2).takeWhile { it !in "/\\?#" }
    if (authority.isEmpty() || isWindowsDriveLetter(authority)) return true
    return validSpecialElicitationHost(authority)
}

private fun validNonSpecialElicitationTarget(target: String): Boolean {
    if (!target.startsWith("//")) return true
    val authority = target.substring(2).takeWhile { it !in "/?#" }
    if (authority.isEmpty()) return true
    val hostPort = authority.substringAfterLast('@')
    return validHostAndPort(hostPort, ::validOpaqueElicitationHost)
}

private fun validHostAndPort(hostPort: String, validHost: (String) -> Boolean): Boolean {
    if (hostPort.isEmpty()) return false
    val (host, port) =
        if (hostPort.startsWith('[')) {
            val end = hostPort.indexOf(']')
            if (end < 0) return false
            val rest = hostPort.substring(end + 1)
            val parsedPort =
                when {
                    rest.isEmpty() -> null
                    rest.startsWith(':') -> rest.substring(1)
                    else -> return false
                }
            hostPort.substring(0, end + 1) to parsedPort
        } else {
            val colon = hostPort.indexOf(':')
            if (colon < 0) hostPort to null
            else hostPort.substring(0, colon) to hostPort.substring(colon + 1)
        }
    return (port == null || isValidElicitationPort(port)) && validHost(host)
}

private fun isValidElicitationPort(port: String): Boolean {
    var value = 0
    for (ch in port) {
        if (ch !in '0'..'9') return false
        value = value * 10 + (ch - '0')
        if (value > 65535) return false
    }
    return true
}

private fun validSpecialElicitationHost(host: String): Boolean {
    if (host.isEmpty() || '@' in host) return false
    val bracketed = host.startsWith('[')
    if (bracketed) {
        if (!host.endsWith(']')) return false
    } else if (':' in host) {
        return false
    }
    val canonical = "http://$host/".toHttpUrlOrNull()?.host ?: return false
    if (bracketed) return true
    return canonical.none { it in ForbiddenDomainExtraChars } &&
        validNetworkElicitationHost(canonical)
}

private fun validOpaqueElicitationHost(host: String): Boolean {
    if (host.isEmpty()) return false
    if (host.startsWith('[')) {
        return host.endsWith(']') && "http://$host/".toHttpUrlOrNull() != null
    }
    return host.none { it in ForbiddenOpaqueHostChars }
}

private fun validNetworkElicitationHost(host: String): Boolean {
    val parts = host.removeSuffix(".").split('.')
    val last = parts.last()
    // The Web URL parser interprets a numeric final host segment as IPv4.
    if (last.isEmpty() || (!last.all { it in '0'..'9' } && ipv4Number(last) == null)) return true
    if (parts.size > 4) return false
    val numbers = parts.map { ipv4Number(it) ?: return false }
    val lastLimit = 1L shl (8 * (5 - parts.size))
    return numbers.dropLast(1).all { it in 0..255 } && numbers.last() in 0 until lastLimit
}

private fun ipv4Number(value: String): Long? {
    if (value.isEmpty()) return null
    val (digits, radix) =
        when {
            value.startsWith("0x", ignoreCase = true) -> value.drop(2) to 16
            value.length > 1 && value.startsWith('0') -> value.drop(1) to 8
            else -> value to 10
        }
    if (digits.isEmpty()) return 0L
    if (digits.any { it.code > 127 || it.digitToIntOrNull(radix) == null }) return null
    // A valid but oversized number still makes this an IPv4 candidate.
    return digits.toLongOrNull(radix) ?: Long.MAX_VALUE
}

private fun validElicitationDate(value: String): Boolean {
    val match = isoDate.matchEntire(value) ?: return false
    val year = match.groupValues[1].toInt()
    val month = match.groupValues[2].toInt()
    val day = match.groupValues[3].toInt()
    val lastDay =
        when (month) {
            2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
            4,
            6,
            9,
            11 -> 30
            1,
            3,
            5,
            7,
            8,
            10,
            12 -> 31
            else -> 0
        }
    return day in 1..lastDay
}

fun composeElicitationDateTime(
    current: String,
    pickedDate: String?,
    pickedTime: String?,
    defaultDate: String,
    zone: TimeZone,
): String {
    val existing = isoDateTime.matchEntire(current)
    val date =
        pickedDate ?: current.substringBefore('T').takeIf(::validElicitationDate) ?: defaultDate
    val time = pickedTime ?: existing?.groupValues?.get(2) ?: "00:00:00"
    val wallClock =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
            calendar =
                GregorianCalendar(zone, Locale.ROOT).apply {
                    gregorianChange = Date(Long.MIN_VALUE)
                }
        }
    // A skipped wall time moves forward by the gap. Use the resolved time with its offset.
    val instant = checkNotNull(wallClock.parse("${date}T${time.take(8)}"))
    val local = wallClock.format(instant)
    val resolved =
        if (wallClock.calendar.get(Calendar.ERA) == GregorianCalendar.BC) {
            "0000" + local.drop(4)
        } else local
    wallClock.applyPattern("XXX")
    return "$resolved${time.drop(8)}${wallClock.format(instant)}"
}

private val decimal = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
private val hex = Regex("0[xX][0-9a-fA-F]+")
private val binary = Regex("0[bB][01]+")
private val octal = Regex("0[oO][0-7]+")

private fun parseElicitationNumber(raw: JsonElement): Double? {
    val text = (raw as? JsonPrimitive)?.content?.trimElicitation() ?: return null
    val value =
        when {
            decimal.matches(text) -> text.toDoubleOrNull()
            hex.matches(text) -> BigInteger(text.substring(2), 16).toDouble()
            binary.matches(text) -> BigInteger(text.substring(2), 2).toDouble()
            octal.matches(text) -> BigInteger(text.substring(2), 8).toDouble()
            else -> null
        }
    return value?.takeIf(Double::isFinite)
}

fun formatElicitationNumber(value: Double): String {
    if (value == 0.0) return "0"
    val exact = BigDecimal(value)
    // Pick the shortest decimal that round-trips to the Web client's IEEE-754 number.
    val shortest =
        (1..17)
            .firstNotNullOfOrNull { precision ->
                exact.round(MathContext(precision, RoundingMode.HALF_EVEN)).takeIf {
                    it.toDouble() == value
                }
            }
            ?.stripTrailingZeros() ?: BigDecimal.valueOf(value).stripTrailingZeros()
    val exponent = shortest.precision() - shortest.scale() - 1
    if (exponent in -6..20) return shortest.toPlainString()
    val mantissa = shortest.movePointLeft(exponent).toPlainString()
    val sign = if (exponent >= 0) "+" else ""
    return "${mantissa}e$sign$exponent"
}

sealed class ElicitationResponse(val action: String) {
    class Accept(val content: JsonObject) : ElicitationResponse("accept")

    data object Decline : ElicitationResponse("decline")

    data object Cancel : ElicitationResponse("cancel")
}

/** The chat event carries the same human-readable summary and JSON as the Web response. */
fun formatElicitationIntentMessage(
    request: ElicitationActionRequest,
    response: ElicitationResponse,
): String {
    val payload = request.payload
    val subject =
        collapseElicitationText(payload.title ?: payload.source.orEmpty()).ifEmpty {
            "form request"
        }
    val wire =
        mutableMapOf<String, JsonElement>(
            "elicitationId" to JsonPrimitive(request.requestId),
            "action" to JsonPrimitive(response.action),
        )
    val summary =
        when (response) {
            ElicitationResponse.Decline -> "Declined \"$subject\"."
            ElicitationResponse.Cancel -> "Canceled \"$subject\"."
            is ElicitationResponse.Accept -> {
                val content = response.content
                wire["content"] = content
                val details =
                    content.entries.joinToString("; ") { (key, value) ->
                        val field = payload.schema.fields.getValue(key)
                        val display = collapseElicitationText(summarizeField(field.kind, value))
                        if (content.size == 1) display
                        else "${collapseElicitationText(field.title ?: key)}: $display"
                    }
                val suffix = if (content.isEmpty()) "" else ": $details"
                "Submitted response for \"$subject\"$suffix."
            }
        }
    val fence = "\u0060\u0060\u0060"
    return "$summary\n\n${fence}json\n${JsonObject(wire)}\n$fence"
}

private fun collapseElicitationText(value: String) =
    value.replace(elicitationWhitespace, " ").trim(' ')

private fun summarizeField(kind: ElicitationFieldKind, value: JsonElement): String =
    if (value is JsonArray)
        value.joinToString(", ") { kind.answerLabel((it as JsonPrimitive).content) }
    else kind.answerLabel((value as JsonPrimitive).content)
