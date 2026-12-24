package ai.okou.android

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.delay

@Composable
fun rememberExpiryClock(
    expiries: List<Instant>,
    now: () -> Instant = Clock.System::now,
): Instant {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentNow by rememberUpdatedState(now)
    var current by remember(expiries, lifecycle) { mutableStateOf(currentNow()) }
    if (expiries.isEmpty()) return current
    LaunchedEffect(expiries, lifecycle) {
        var refreshOnResume = !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (refreshOnResume) {
                current = currentNow()
            }
            refreshOnResume = true
            while (true) {
                val expiry = expiries.filter { it > current }.minOrNull() ?: break
                delay(minOf(1.minutes, expiry - current))
                current = currentNow()
            }
        }
    }
    return current
}

fun formatRemainingDuration(
    locale: Locale,
    remaining: Duration,
    width: MeasureFormat.FormatWidth = MeasureFormat.FormatWidth.WIDE,
): String {
    val wholeMinutes = remaining.inWholeMinutes
    val minutes = (wholeMinutes + if (remaining > wholeMinutes.minutes) 1 else 0).coerceAtLeast(1)
    val hours = minutes / 60
    val days = hours / 24
    val measures =
        when {
            days > 0 ->
                listOfNotNull(
                    Measure(days, MeasureUnit.DAY),
                    (hours % 24).takeIf { it > 0 }?.let { Measure(it, MeasureUnit.HOUR) },
                )
            hours > 0 ->
                listOfNotNull(
                    Measure(hours, MeasureUnit.HOUR),
                    (minutes % 60).takeIf { it > 0 }?.let { Measure(it, MeasureUnit.MINUTE) },
                )
            else -> listOf(Measure(minutes, MeasureUnit.MINUTE))
        }
    return MeasureFormat.getInstance(locale, width).formatMeasures(*measures.toTypedArray())
}
