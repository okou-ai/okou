package ai.okou.android.settings

import ai.okou.android.rememberShortDateTime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
fun rememberSubscriptionResetTime(value: String?): String? {
    val time = remember(value) { parseQuotaResetAt(value)?.toEpochMilliseconds() }
    return time?.let { rememberShortDateTime(it) }
}
