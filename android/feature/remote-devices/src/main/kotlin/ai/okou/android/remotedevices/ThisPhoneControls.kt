package ai.okou.android.remotedevices

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.settingsDetailsStacked
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.lifecycle.compose.collectAsStateWithLifecycle

// Only a local navigation key. Server operations always use an owned directory row.
internal const val ThisPhoneId = "local:this-phone"

internal fun phoneEntry(name: String) =
    RemoteDeviceItem(ThisPhoneId, name, accessAllowed = false, isAndroidHost = true)

internal fun RemoteDeviceItem.isThisPhone(localId: String?) =
    id == localId && canManage && isAndroidHost

@Composable
internal fun ThisPhone.displayState(missingId: String?): AndroidNodeHostState {
    val current by state.collectAsStateWithLifecycle()
    if (promoting) return AndroidNodeHostState(AndroidNodeHostStatus.Starting, current.hostId)
    if (
        current.hostId != null &&
            current.hostId == missingId &&
            (deadline == null || current.status == AndroidNodeHostStatus.Paused) &&
            !unlinkFailed
    )
        return current.copy(hostId = null)
    return current
}

@StringRes
internal fun AndroidNodeHostStatus.phoneLabel(): Int =
    when (this) {
        AndroidNodeHostStatus.Idle,
        AndroidNodeHostStatus.Error -> R.string.computers_status_offline
        AndroidNodeHostStatus.Starting,
        AndroidNodeHostStatus.Connecting -> R.string.phone_starting
        AndroidNodeHostStatus.Online -> R.string.computers_status_online
        AndroidNodeHostStatus.Offline -> R.string.phone_reconnecting
        AndroidNodeHostStatus.Paused -> R.string.phone_paused
        AndroidNodeHostStatus.Stopping -> R.string.phone_stopping
    }

@Composable
internal fun AndroidNodeHostState.dotColor() =
    if (status == AndroidNodeHostStatus.Online) LocalOkouColors.current.success
    else MaterialTheme.colorScheme.onSurfaceVariant

private enum class PhoneStartMode(@StringRes val description: Int) {
    Background(R.string.phone_background),
    InApp(R.string.phone_visible_only),
}

@Composable
internal fun PhoneActions(
    phone: ThisPhone,
    state: AndroidNodeHostState,
    model: RemoteDeviceDirectoryModel,
    enabled: Boolean,
) {
    val context = LocalContext.current
    var confirm by remember(phone, phone.deadline) { mutableStateOf<PhoneStartMode?>(null) }
    var requesting by remember(phone, phone.deadline) { mutableStateOf(false) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (requesting) {
                requesting = false
                if (granted) model.startPhone(PhoneServiceConnection(context))
                else phone.notificationDenied()
            }
        }
    fun start(mode: PhoneStartMode) {
        if (mode == PhoneStartMode.InApp) {
            model.startPhone(null)
        } else if (
            Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) {
            requesting = true
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else model.startPhone(PhoneServiceConnection(context))
    }

    fun requestStart(mode: PhoneStartMode) {
        // On first use the owner confirmed the slot before notification denial.
        // An existing link can instead disappear while the in-app option is visible.
        if (state.hostId == null && (mode == PhoneStartMode.Background || phone.hasSavedLink)) {
            confirm = mode
        } else start(mode)
    }

    val canStart = enabled && phone.activationEnabled && phone.prepared && !requesting
    val goOnline = { requestStart(PhoneStartMode.Background) }
    val status = state.status
    val paused = status == AndroidNodeHostStatus.Paused
    val active = status == AndroidNodeHostStatus.Online || status == AndroidNodeHostStatus.Offline
    when {
        phone.promoting ||
            status == AndroidNodeHostStatus.Starting ||
            status == AndroidNodeHostStatus.Connecting ->
            OkouActionButton(
                stringResource(UiR.string.settings_cancel),
                { phone.stop() },
                Modifier.fillMaxWidth(),
            )
        status == AndroidNodeHostStatus.Stopping ->
            OkouActionButton(
                stringResource(R.string.phone_stop),
                {},
                Modifier.fillMaxWidth(),
                enabled = false,
                pending = true,
            )
        paused || active -> {
            val primary: @Composable (Modifier) -> Unit = { modifier ->
                OkouActionButton(
                    stringResource(if (paused) R.string.phone_resume else R.string.phone_stop),
                    if (paused) goOnline else ({ phone.stop() }),
                    modifier,
                    enabled = !paused || canStart,
                )
            }
            val secondary: @Composable (Modifier) -> Unit = { modifier ->
                OkouActionButton(
                    stringResource(if (paused) R.string.phone_stop else R.string.phone_pause),
                    { if (paused) phone.stop() else phone.pause() },
                    modifier,
                    treatment = OkouActionTreatment.Outline,
                )
            }
            if (settingsDetailsStacked()) {
                primary(Modifier.fillMaxWidth())
                secondary(Modifier.fillMaxWidth())
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                ) {
                    primary(Modifier.weight(1f))
                    secondary(Modifier.weight(1f))
                }
            }
        }
        phone.notice == PhoneNotice.Storage ->
            OkouActionButton(
                stringResource(UiR.string.okou_retry),
                phone::prepare,
                Modifier.fillMaxWidth(),
                enabled,
            )
        !phone.unlinkFailed && phone.notice != PhoneNotice.Corrupt && phone.activationEnabled ->
            OkouActionButton(
                stringResource(R.string.phone_start),
                goOnline,
                Modifier.fillMaxWidth(),
                enabled = canStart,
            )
    }
    if (phone.notice == PhoneNotice.Background) {
        PhoneNote(R.string.phone_no_background)
        OkouActionButton(
            stringResource(R.string.phone_foreground),
            { requestStart(PhoneStartMode.InApp) },
            Modifier.fillMaxWidth(),
            enabled = canStart,
            treatment = OkouActionTreatment.Outline,
        )
    }
    confirm?.let { mode ->
        SettingsSheet(
            title = stringResource(R.string.phone_start_title),
            onDismiss = { confirm = null },
            actions = {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = stringResource(R.string.phone_start),
                    cancel = { confirm = null },
                    confirm = {
                        confirm = null
                        start(mode)
                    },
                    confirmEnabled = canStart,
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
                SettingsSheetDescription(stringResource(R.string.phone_first))
                if (phone.deadline == null) DurationOptions(phone.minutes, phone::chooseDuration)
                SettingsSheetDescription(stringResource(mode.description))
            }
        }
    }
}

@StringRes
private fun durationLabel(minutes: Int) =
    when (minutes) {
        30 -> R.string.phone_half_hour
        60 -> UiR.string.access_duration_hour
        else -> R.string.phone_four_hours
    }

@Composable
private fun DurationOptions(selected: Int?, onSelect: (Int) -> Unit) {
    SettingsGroup {
        Column(Modifier.selectableGroup()) {
            listOf(30, 60, 240).forEach { minutes ->
                if (minutes != 30) SettingsDivider(startInset = OkouListDefaults.RowEdge)
                OkouCheckRow(
                    stringResource(durationLabel(minutes)),
                    minutes == selected,
                    { onSelect(minutes) },
                )
            }
        }
    }
}

@StringRes
private fun phoneMessage(phone: ThisPhone, state: AndroidNodeHostState): Int? =
    when (phone.notice) {
        PhoneNotice.Storage -> R.string.phone_storage
        PhoneNotice.Corrupt -> R.string.phone_corrupt
        PhoneNotice.Expired -> R.string.phone_expired
        PhoneNotice.LeftApp -> R.string.phone_left_app
        PhoneNotice.Unlink -> R.string.phone_unlink_failed
        PhoneNotice.Background -> null
        null ->
            when (state.error) {
                AndroidNodeHostError.QuotaReached -> R.string.phone_limit
                is AndroidNodeHostError.UpgradeRequired -> R.string.phone_upgrade
                AndroidNodeHostError.Authentication -> R.string.phone_sign_in
                AndroidNodeHostError.PermissionDenied -> R.string.phone_denied
                AndroidNodeHostError.Network -> R.string.phone_network
                AndroidNodeHostError.LocalCleanup -> R.string.phone_cleanup_failed
                AndroidNodeHostError.ConnectionInvalid,
                AndroidNodeHostError.InvalidTransport,
                AndroidNodeHostError.Unavailable -> R.string.phone_failed
                null ->
                    when {
                        state.status == AndroidNodeHostStatus.Paused -> R.string.phone_pause_note
                        phone.deadline != null && !phone.promoting ->
                            if (phone.inBackgroundMode) R.string.phone_background
                            else R.string.phone_visible_only
                        !phone.activationEnabled -> R.string.phone_disabled
                        state.hostId == null && state.status == AndroidNodeHostStatus.Idle ->
                            R.string.phone_first
                        else -> null
                    }
            }
    }

@Composable
private fun PhoneNote(@StringRes text: Int) {
    Text(
        stringResource(text),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun PhoneConnection(
    phone: ThisPhone,
    state: AndroidNodeHostState,
    enabled: Boolean,
    onUnlink: () -> Unit,
    onRetryUnlink: () -> Unit,
) {
    val time = phone.deadline
    val title = stringResource(if (time == null) R.string.phone_duration else R.string.phone_cutoff)
    var choosing by remember(phone, time) { mutableStateOf(false) }
    val editable =
        enabled &&
            phone.activationEnabled &&
            !phone.promoting &&
            state.status != AndroidNodeHostStatus.Stopping
    SettingsSection(stringResource(R.string.computers_connection_details)) {
        SettingsGroup {
            SettingsRow(
                title = title,
                leading = { SettingsIcon(UiR.drawable.okou_ic_hourglass) },
                value =
                    if (time == null) stringResource(durationLabel(phone.minutes))
                    else LocalContext.current.phoneTime(time),
                onClick = if (editable) ({ choosing = true }) else null,
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.phone_count),
                leading = { SettingsIcon(UiR.drawable.okou_ic_link) },
                value = state.activeSessions.toString(),
            )
        }
        Column(
            Modifier.padding(horizontal = OkouListDefaults.RowEdge),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            phoneMessage(phone, state)?.let { PhoneNote(it) }
            when {
                phone.unlinkFailed && state.status != AndroidNodeHostStatus.Stopping ->
                    OkouActionButton(
                        stringResource(UiR.string.okou_retry),
                        onRetryUnlink,
                        enabled = enabled,
                        treatment = OkouActionTreatment.Outline,
                    )
                phone.notice == PhoneNotice.Corrupt ->
                    OkouActionButton(
                        stringResource(R.string.phone_unlink),
                        onUnlink,
                        enabled = enabled,
                        treatment = OkouActionTreatment.Outline,
                    )
                state.hostId != null &&
                    time == null &&
                    state.status != AndroidNodeHostStatus.Stopping -> SlotNote(enabled, onUnlink)
            }
        }
    }
    if (choosing && editable) {
        SettingsSheet(title = title, onDismiss = { choosing = false }) {
            if (time != null) SettingsSheetDescription(stringResource(R.string.phone_from_now))
            DurationOptions(if (time == null) phone.minutes else null) {
                choosing = false
                phone.chooseDuration(it)
            }
        }
    }
}

@Composable
private fun SlotNote(enabled: Boolean, onUnlink: () -> Unit) {
    val label = stringResource(R.string.phone_unlink)
    val note = stringResource(R.string.phone_slot, label)
    val start = note.indexOf(label)
    val style =
        TextLinkStyles(
            SpanStyle(MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline),
        )
    Text(
        buildAnnotatedString {
            append(note)
            if (enabled)
                addLink(
                    LinkAnnotation.Clickable("unlink", style) { onUnlink() },
                    start,
                    start + label.length,
                )
        },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
internal fun PhoneSystem(showAccessNotice: Boolean) {
    if (showAccessNotice) {
        SettingsSection(stringResource(R.string.computers_agent_access)) {
            SettingsGroup {
                Text(
                    stringResource(R.string.phone_handlers),
                    Modifier.fillMaxWidth().padding(OkouListDefaults.RowEdge),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    SettingsGroup {
        SettingsRow(
            title = stringResource(R.string.computers_system),
            leading = { SettingsIcon(UiR.drawable.okou_ic_smartphone) },
            value =
                stringResource(
                    R.string.computers_software_version,
                    "Android",
                    Build.VERSION.RELEASE,
                ),
        )
    }
}
