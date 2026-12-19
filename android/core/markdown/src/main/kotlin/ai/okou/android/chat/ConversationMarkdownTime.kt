package ai.okou.android.chat

import ai.okou.android.rememberSystemTimeFormatRevision
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class MarkdownTimeFormat(
    val locale: Locale,
    val timeZoneId: String,
    val pattern: String,
) {
    fun formatter(): SimpleDateFormat =
        SimpleDateFormat(pattern, locale).apply { timeZone = TimeZone.getTimeZone(timeZoneId) }
}

val LocalMarkdownTimeFormat = compositionLocalOf<MarkdownTimeFormat?> { null }

fun String.mayContainMarkdownTime(): Boolean = contains("<time", ignoreCase = true)

@Composable
fun rememberMarkdownTimeFormat(): MarkdownTimeFormat {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val revision = rememberSystemTimeFormatRevision()
    return remember(context, locale, revision) { markdownTimeFormat(context, locale) }
}

fun markdownTimeFormat(
    context: Context,
    locale: Locale = context.resources.configuration.locales[0],
): MarkdownTimeFormat {
    val skeleton = if (DateFormat.is24HourFormat(context)) "yMMMdHmsz" else "yMMMdhmsz"
    return MarkdownTimeFormat(
        locale,
        TimeZone.getDefault().id,
        DateFormat.getBestDateTimePattern(locale, skeleton),
    )
}

fun SimpleDateFormat.formatMarkdownTime(epochMillis: Long): String = format(Date(epochMillis))
