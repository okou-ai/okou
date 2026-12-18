package ai.okou.android.artifacts

/**
 * Decodes a bounded UTF-8 text payload. Returns `null` when any NUL byte (`0x00`) is present,
 * preserving binary-file rejection across remote, local, and ZIP text previews. When [truncated] is
 * true, trims any incomplete trailing multi-byte UTF-8 sequence before decoding and removes a
 * leading UTF-8 BOM.
 */
fun decodeBoundedUtf8Text(bytes: ByteArray, truncated: Boolean): String? {
    if (bytes.any { it == 0.toByte() }) return null
    val validLength = if (truncated) completeUtf8PrefixLength(bytes) else bytes.size
    if (validLength == 0) return ""
    return String(bytes, 0, validLength, Charsets.UTF_8).removePrefix("\uFEFF")
}

internal fun completeUtf8PrefixLength(bytes: ByteArray): Int {
    val len = bytes.size
    if (len == 0) return 0
    var continuationCount = 0
    var index = len - 1
    while (index >= 0 && continuationCount < 3 && (bytes[index].toInt() and 0xC0) == 0x80) {
        continuationCount++
        index--
    }
    if (index < 0) return len
    val lead = bytes[index].toInt() and 0xFF
    val expectedLength =
        when {
            lead and 0x80 == 0 -> 1
            lead in 0xC2..0xDF -> 2
            lead in 0xE0..0xEF -> 3
            lead in 0xF0..0xF4 -> 4
            else -> return len
        }
    val available = len - index
    return if (available < expectedLength) index else len
}
