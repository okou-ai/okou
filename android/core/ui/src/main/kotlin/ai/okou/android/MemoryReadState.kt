package ai.okou.android

import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Pure value state machine for 10-minute memory-cached reads per
 * `android/design/shared/state-and-feedback.md` (§Catalog memory cache & §Content reads).
 */
data class MemoryReadState<out T>(
    val value: T? = null,
    val confirmedAt: TimeMark? = null,
    val initialReadStartedAt: TimeMark? = null,
    val refreshing: Boolean = false,
    val unavailable: Boolean = false,
    val refreshFailureOrder: Long? = null,
) {
    val isFresh: Boolean
        get() = confirmedAt.isFreshMemorySnapshot()

    val initialFailure: Boolean
        get() = value == null && unavailable

    /** Retain confirmed fresh data on destination entry; discard expired or failed states. */
    fun forEntry(): MemoryReadState<T> =
        if (value != null && isFresh) MemoryReadState(value = value, confirmedAt = confirmedAt)
        else MemoryReadState()

    /**
     * Begin a read: arm 250ms skeleton timing on cold reads or top progress on stale warm reads.
     */
    fun starting(clock: TimeSource, keepFailure: Boolean = false): MemoryReadState<T> =
        copy(
            unavailable = keepFailure && value != null && unavailable,
            refreshFailureOrder = if (keepFailure) refreshFailureOrder else null,
            refreshing = value != null && !isFresh,
            initialReadStartedAt = if (value == null) markContentReadStart(clock) else null,
        )

    fun succeeded(next: @UnsafeVariance T, clock: TimeSource): MemoryReadState<T> =
        MemoryReadState(value = next, confirmedAt = clock.markNow())

    /**
     * Record a terminal read failure. Access denial (or cold failure) evicts any snapshot and
     * clears confirmation time so reentry starts a fresh cold read; warm non-denial failures retain
     * visible data and record one pane-scoped Snackbar order.
     */
    fun failed(denied: Boolean, recordRefreshFailure: Boolean = true): MemoryReadState<T> =
        if (denied || value == null) MemoryReadState(unavailable = true)
        else
            MemoryReadState(
                value = value,
                confirmedAt = confirmedAt,
                unavailable = true,
                refreshFailureOrder = if (recordRefreshFailure) nextPaneFeedbackOrder() else null,
            )

    fun finished(): MemoryReadState<T> =
        if (refreshing || initialReadStartedAt != null) {
            copy(refreshing = false, initialReadStartedAt = null)
        } else this

    fun clearFeedback(): MemoryReadState<T> =
        if (refreshing || initialReadStartedAt != null || refreshFailureOrder != null) {
            copy(refreshing = false, initialReadStartedAt = null, refreshFailureOrder = null)
        } else this

    fun dismissRefreshFailure(order: Long): MemoryReadState<T> =
        if (refreshFailureOrder == order) copy(refreshFailureOrder = null) else this

    fun evicted(unavailable: Boolean = false): MemoryReadState<T> =
        MemoryReadState(unavailable = unavailable || (this.unavailable && value == null))
}
