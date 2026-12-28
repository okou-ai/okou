package ai.okou.android.chat

// Match ECMAScript String.trim. Kotlin whitespace differs for BOM and control characters.
fun Char.isWebWhitespace() =
    this in '\u0009'..'\u000d' ||
        this in '\u2000'..'\u200a' ||
        this in " \u00a0\u1680\u2028\u2029\u202f\u205f\u3000\ufeff"

fun String.trimJsWhitespace(): String = trim(Char::isWebWhitespace)
