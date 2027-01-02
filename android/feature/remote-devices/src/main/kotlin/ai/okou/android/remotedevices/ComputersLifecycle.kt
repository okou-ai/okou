package ai.okou.android.remotedevices

import ai.okou.android.LocalActivityDates
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.state.ComputersDirectoryState
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.time.Instant

@Composable
fun ComputersVisibilityLifecycle(
    model: RemoteDeviceDirectoryModel?,
    open: Boolean,
    directory: ComputersDirectoryState,
) {
    if (!open || model == null) return
    // Search or a restored selection may arrive before this installation has been identified.
    val selected = directory.deviceId
    val link =
        if (selected != null && selected != ThisPhoneId)
            model.phone?.link?.collectAsStateWithLifecycle()?.value
        else null
    LaunchedEffect(model, directory, selected, link?.savedId) {
        if (directory.deviceId != selected) return@LaunchedEffect
        if (selected != null && link != null)
            directory.deviceId = link.resolveRoute(selected, model.uiState.value)
        model.select(directory.deviceId)
    }
    if (!LocalDestinationInteractive.current) return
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

internal fun formatRemoteDeviceLastSeen(value: String?, dates: LocalActivityDates): String? =
    parseRemoteDeviceInstant(value)?.let { dates.timestamp(it.toEpochMilliseconds()) }

@DrawableRes
fun ComputerCatalogItem.iconResource(): Int =
    when {
        isAndroidHost -> UiR.drawable.okou_ic_smartphone
        sharedWithMe -> UiR.drawable.okou_ic_group
        else -> UiR.drawable.okou_ic_computer
    }

/**
 * iOS `ComputerStatus`: where the computer stands now. Null until its first check answers, when
 * there is nothing yet to say.
 */
@Composable
internal fun remoteDeviceStatusLine(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
    dates: LocalActivityDates,
): String? {
    if (device.sharedWithMe) return stringResource(R.string.computers_status_shared)
    val lastSeen =
        formatRemoteDeviceLastSeen(presence?.lastSeenAt ?: device.latestConnectionSeenAt, dates)
    return when (presence?.state) {
        RemoteDeviceHostLiveState.Online ->
            joinStatus(stringResource(R.string.computers_status_online), device.platform(presence))
        RemoteDeviceHostLiveState.Offline ->
            joinStatus(stringResource(R.string.computers_status_offline), lastSeen)
        RemoteDeviceHostLiveState.Checking ->
            lastSeen?.let { stringResource(R.string.computers_last_seen, it) }
        RemoteDeviceHostLiveState.Unavailable ->
            stringResource(R.string.computers_status_unavailable)
        null -> stringResource(R.string.computers_no_connection)
    }
}

/** A computer in one line of search results, where its access has no row of its own. */
@Composable
fun remoteDeviceSummaryText(
    device: RemoteDeviceItem,
    presence: RemoteDeviceHostPresence?,
    now: Instant,
    dates: LocalActivityDates,
): String =
    joinStatus(
        remoteDeviceStatusLine(device, presence, dates),
        device.displayedPolicy(now)?.let { remoteDeviceControlPolicyLabel(it, now, dates) },
    )

/** Show active access or a saved change while the effective policy is still unknown. */
@Composable
internal fun remoteDeviceActiveAccessText(
    device: RemoteDeviceItem,
    now: Instant,
    dates: LocalActivityDates,
): String? {
    val policy = device.displayedPolicy(now)
    return when {
        policy is RemoteDeviceControlPolicy.Allow ||
            policy is RemoteDeviceControlPolicy.Saved ||
            policy == RemoteDeviceControlPolicy.Partial ->
            joinStatus(
                stringResource(R.string.computers_agent_access),
                remoteDeviceControlPolicyLabel(policy, now, dates),
            )
        device.isForwardAccessAllowed(now) -> stringResource(R.string.computers_network_access)
        else -> null
    }
}

private fun joinStatus(vararg parts: String?): String =
    parts.filterNot { it.isNullOrEmpty() }.joinToString(" · ")

@StringRes
internal fun RemoteDeviceControlPolicy.Saved.label(): Int =
    when (this) {
        RemoteDeviceControlPolicy.Saved.Syncing -> R.string.computers_policy_syncing
        RemoteDeviceControlPolicy.Saved.Unconfirmed -> R.string.computers_policy_unconfirmed
    }

/** iOS `ChatComputer.Access.title`: the hour access ends, with its day when that is not today. */
@Composable
internal fun remoteDeviceControlPolicyLabel(
    policy: RemoteDeviceControlPolicy,
    now: Instant,
    dates: LocalActivityDates,
): String =
    when (policy) {
        is RemoteDeviceControlPolicy.Allow -> {
            val expiresAt = policy.expiresAt
            when {
                expiresAt == null -> stringResource(R.string.computers_policy_always_allowed)
                expiresAt <= now -> stringResource(UiR.string.access_expired)
                else -> {
                    val end = expiresAt.toEpochMilliseconds()
                    val day = dates.dayOf(end)
                    val time = dates.clockTime(end)
                    stringResource(
                        R.string.computers_policy_until,
                        if (day == dates.dayOf(now.toEpochMilliseconds())) time
                        else "${dates.dayLabel(day)} $time",
                    )
                }
            }
        }
        RemoteDeviceControlPolicy.Partial -> stringResource(R.string.computers_policy_active)
        is RemoteDeviceControlPolicy.Saved -> stringResource(policy.label())
        RemoteDeviceControlPolicy.Deny -> stringResource(R.string.computers_policy_blocked)
        RemoteDeviceControlPolicy.Ask -> stringResource(UiR.string.okou_access_ask_each_time)
    }

@StringRes
internal fun remoteDeviceDurationLabel(duration: RemoteDeviceDuration): Int =
    when (duration) {
        RemoteDeviceDuration.HOUR_1 -> UiR.string.okou_access_allow_hour
        RemoteDeviceDuration.HOURS_24 -> UiR.string.okou_access_allow_day
        RemoteDeviceDuration.DAYS_7 -> UiR.string.okou_access_allow_week
        RemoteDeviceDuration.DAYS_14 -> R.string.computers_policy_allow_14d
        RemoteDeviceDuration.DAYS_30 -> R.string.computers_policy_allow_30d
        RemoteDeviceDuration.ALWAYS -> UiR.string.okou_access_allow_always
    }

@StringRes
internal fun remoteDeviceFeedbackMessageRes(kind: RemoteDeviceFeedbackKind): Int =
    when (kind) {
        RemoteDeviceFeedbackKind.AccessLimit -> R.string.computers_feedback_access_limit
        RemoteDeviceFeedbackKind.RevocationPending -> R.string.computers_feedback_revocation_pending
        RemoteDeviceFeedbackKind.PolicySaveFailed -> R.string.computers_feedback_policy_failed
        RemoteDeviceFeedbackKind.SharingSaveFailed -> R.string.computers_feedback_sharing_failed
        RemoteDeviceFeedbackKind.RenameFailed -> UiR.string.chat_rename_save_failed
        RemoteDeviceFeedbackKind.DeleteFailed -> R.string.computers_feedback_delete_failed
        RemoteDeviceFeedbackKind.UpdateOffline -> R.string.computers_feedback_update_offline
        RemoteDeviceFeedbackKind.UpdateUnconfirmed -> R.string.computers_feedback_update_unconfirmed
    }
