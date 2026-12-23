package ai.okou.android.chat

private val strictUuidPattern =
    Regex(
        "^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)$",
    )

fun isChatId(value: String): Boolean = isUuidHex(value)

fun isAutoDefaultModel(id: String?): Boolean = id == null || id == "auto" || id == "okou-1.0"

fun isUuidHex(value: String): Boolean {
    if (value.length != 36) return false
    for (index in 0 until 36) {
        val ch = value[index]
        if (index == 8 || index == 13 || index == 18 || index == 23) {
            if (ch != '-') return false
        } else if (ch !in '0'..'9' && ch !in 'a'..'f' && ch !in 'A'..'F') {
            return false
        }
    }
    return true
}

/** Validates RFC 9562 (versions 1-8), nil, and canonical lowercase max UUIDs. */
fun isStrictUuid(value: String?): Boolean = value != null && strictUuidPattern.matches(value)
