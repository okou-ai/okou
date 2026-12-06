package ai.okou.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

internal const val ContentReadFeedbackDelayMillis = 250L
private const val ContentReadFreshnessMillis = 10 * 60_000L

/** Keep replacement reads distinct even when the clock returns the same tick. */
internal fun markContentReadStart(timeSource: TimeSource = TimeSource.Monotonic): TimeMark =
    object : TimeMark by timeSource.markNow() {}

internal fun contentReadCacheIsStale(confirmedAt: Long, startedAt: Long): Boolean =
    confirmedAt < startedAt - ContentReadFreshnessMillis

@Composable
internal fun rememberPreparationSkeleton(
    preparing: Boolean,
    preparationScope: Any? = null,
): Boolean =
    rememberContentReadFeedbackAfter(
        ContentReadFeedbackDelayMillis.takeIf { preparing },
        preparationScope,
    )

@Composable
internal fun rememberContentReadSkeleton(
    startedAt: TimeMark?,
    readScope: Any? = startedAt,
): Boolean =
    rememberContentReadFeedbackAfter(
        ContentReadFeedbackDelayMillis.takeIf { startedAt != null },
        readScope = readScope,
        startedAt = startedAt,
    )

private data class ContentPresentationStart(
    val startedAt: TimeMark,
    val readScope: Any?,
    val feedbackScope: Any = Any(),
)

/**
 * Call while the destination is waiting for its first result. Preparation keeps its deadline until
 * the first read takes ownership. Pass a stable read scope when several prerequisites form one
 * presentation. Clearing or replacing an adopted scope ends its feedback.
 */
@Composable
internal fun rememberContentPresentationSkeleton(
    startedAt: TimeMark?,
    preparing: Boolean = false,
    readScope: Any? = startedAt,
): Boolean {
    var presentation by remember { mutableStateOf<ContentPresentationStart?>(null) }
    val retained = presentation?.takeIf { it.readScope == null || it.readScope == readScope }
    val next =
        when {
            retained == null -> {
                val start = startedAt ?: if (preparing) markContentReadStart() else null
                start?.let { ContentPresentationStart(it, readScope) }
            }
            retained.readScope == readScope -> retained
            else -> retained.copy(readScope = readScope)
        }
    if (presentation != next) {
        SideEffect { presentation = next }
    }
    return rememberContentReadSkeleton(next?.startedAt, next?.feedbackScope)
}

/**
 * A null delay ends the round. A new start changes the pending deadline within the current scope
 * while feedback that was already shown stays visible.
 */
@Composable
internal fun rememberContentReadFeedbackAfter(
    delayMillis: Long?,
    readScope: Any? = null,
    start: Boolean = true,
    startedAt: TimeMark? = null,
): Boolean {
    if (delayMillis == null) return false
    if (delayMillis == 0L) return true
    var visible by remember(readScope, delayMillis) { mutableStateOf(false) }
    if (visible) return true
    val remaining =
        remember(readScope, delayMillis, startedAt) {
            startedAt?.let {
                (delayMillis.milliseconds - it.elapsedNow()).inWholeMilliseconds.coerceAtLeast(0)
            } ?: delayMillis
        }
    if (remaining == 0L) {
        SideEffect { visible = true }
        return true
    }
    if (start) {
        LaunchedEffect(readScope, delayMillis, startedAt) {
            delay(remaining)
            visible = true
        }
    }
    return false
}
