package ai.okou.android.chat

fun isChatId(value: String): Boolean {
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
