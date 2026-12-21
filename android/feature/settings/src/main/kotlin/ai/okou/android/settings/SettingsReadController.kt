package ai.okou.android.settings

import ai.okou.android.markContentReadStart
import kotlin.time.TimeSource

internal fun <T> SettingsRead<T>.startingRead(
    clock: TimeSource,
    stale: Boolean,
    keepFailure: Boolean = false,
): SettingsRead<T> =
    copy(
        unavailable = keepFailure && value != null && unavailable,
        refreshFailure = if (keepFailure) refreshFailure else null,
        refreshing = value != null && stale,
        initialReadStartedAt = if (value == null) markContentReadStart(clock) else null,
    )

internal fun <T> SettingsRead<T>.failedRead(
    denied: Boolean,
    notice: () -> SettingsRefreshFailure? = ::SettingsRefreshFailure,
): SettingsRead<T> =
    if (denied || value == null) SettingsRead(unavailable = true)
    else SettingsRead(value, unavailable = true, readAt = readAt, refreshFailure = notice())
