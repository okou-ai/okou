package ai.okou.android.remotedevices

import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.delay

@Composable
fun ComputersVisibilityLifecycle(model: RemoteDeviceDirectoryModel?, open: Boolean) {
    if (!open || model == null || !LocalDestinationInteractive.current) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            model.foregroundChanged(false)
        }
        onDispose {}
    }
    LifecycleResumeEffect(model) {
        model.foregroundChanged(true)
        onPauseOrDispose { model.foregroundChanged(false) }
    }
}

@Composable
fun rememberRemoteDeviceExpiryClock(
    expiries: List<Instant>,
    now: () -> Instant = Clock.System::now,
): Instant {
    if (expiries.isEmpty()) return now()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var current by remember(expiries, lifecycle) { mutableStateOf(now()) }
    LaunchedEffect(expiries, lifecycle) {
        var refreshOnResume = !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (refreshOnResume) {
                current = now()
            }
            refreshOnResume = true
            while (true) {
                val expiry = expiries.filter { it > current }.minOrNull() ?: break
                delay(minOf(1.minutes, expiry - current))
                current = now()
            }
        }
    }
    return current
}

fun formatRemoteDeviceDuration(locale: Locale, remaining: Duration): String {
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
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
        .formatMeasures(*measures.toTypedArray())
}

internal fun formatRemoteDeviceLastSeen(value: String?, dates: LocalActivityDates): String? =
    parseRemoteDeviceInstant(value)?.let { dates.timestamp(it.toEpochMilliseconds()) }

@Composable
fun remoteDeviceSummaryText(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
    now: Instant,
    dates: LocalActivityDates,
): String {
    val policyLabel = device.controlPolicy(now)?.let { remoteDeviceControlPolicyLabel(it, now) }
    val statusText =
        if (device.sharedWithMe) {
            stringResource(R.string.computers_status_shared)
        } else {
            when (presence?.state) {
                RemoteDeviceHostLiveState.Online -> stringResource(R.string.computers_status_online)
                RemoteDeviceHostLiveState.Offline ->
                    stringResource(R.string.computers_status_offline)
                RemoteDeviceHostLiveState.Checking,
                RemoteDeviceHostLiveState.Unavailable,
                null -> {
                    val lastSeen =
                        formatRemoteDeviceLastSeen(
                            presence?.lastSeenAt ?: device.latestConnectionSeenAt,
                            dates,
                        )
                    lastSeen?.let { stringResource(R.string.computers_last_seen, it) }
                }
            }
        }
    return listOfNotNull(statusText, policyLabel).joinToString(" · ")
}

@Composable
internal fun remoteDeviceControlPolicyLabel(
    policy: RemoteDeviceControlPolicy,
    now: Instant,
): String =
    when (policy) {
        is RemoteDeviceControlPolicy.Allow -> {
            val expiresAt = policy.expiresAt
            when {
                expiresAt == null -> stringResource(R.string.computers_policy_allow_always)
                expiresAt <= now -> stringResource(UiR.string.access_expired)
                else ->
                    stringResource(
                        R.string.computers_policy_allowed_remaining,
                        formatRemoteDeviceDuration(
                            LocalConfiguration.current.locales[0],
                            expiresAt - now,
                        ),
                    )
            }
        }
        RemoteDeviceControlPolicy.Partial -> stringResource(R.string.computers_policy_active)
        RemoteDeviceControlPolicy.Deny -> stringResource(R.string.computers_policy_blocked)
        RemoteDeviceControlPolicy.Ask -> stringResource(R.string.computers_policy_ask)
    }

@StringRes
internal fun remoteDeviceDurationLabel(duration: RemoteDeviceDuration): Int =
    when (duration) {
        RemoteDeviceDuration.HOUR_1 -> R.string.conversation_action_allow_hour
        RemoteDeviceDuration.HOURS_24 -> R.string.computers_policy_allow_24h
        RemoteDeviceDuration.DAYS_7 -> R.string.computers_policy_allow_7d
        RemoteDeviceDuration.DAYS_14 -> R.string.computers_policy_allow_14d
        RemoteDeviceDuration.DAYS_30 -> R.string.computers_policy_allow_30d
        RemoteDeviceDuration.ALWAYS -> R.string.computers_policy_allow_always
    }

@StringRes
internal fun remoteDeviceFeedbackMessageRes(kind: RemoteDeviceFeedbackKind): Int =
    when (kind) {
        RemoteDeviceFeedbackKind.AccessLimit -> R.string.computers_feedback_access_limit
        RemoteDeviceFeedbackKind.RevocationPending -> R.string.computers_feedback_revocation_pending
        RemoteDeviceFeedbackKind.PolicySaveFailed -> R.string.computers_feedback_policy_failed
        RemoteDeviceFeedbackKind.SharingSaveFailed -> R.string.computers_feedback_sharing_failed
        RemoteDeviceFeedbackKind.RenameFailed -> R.string.computers_feedback_rename_failed
        RemoteDeviceFeedbackKind.DeleteFailed -> R.string.computers_feedback_delete_failed
        RemoteDeviceFeedbackKind.UpdateOffline -> R.string.computers_feedback_update_offline
        RemoteDeviceFeedbackKind.UpdateUnconfirmed -> R.string.computers_feedback_update_unconfirmed
    }
